package com.example

import java.io.File

/**
 * Инкрементальный и полный индексатор двухслойной памяти.
 *
 * Отвечает за синхронизацию:
 * - `manifest.json`
 * - `memory_index.tsv` (`cluster_id | file_path | topic | entities | aliases | links | updated_at | fact_count | tier`)
 * - `memory_index.txt` (компактный #IDX для человека)
 * - `index.json` (инвертированный индекс BM25 по леммам, сущностям, тегам и фактам)
 *
 * При обычном обновлении переиндексирует ТОЛЬКО затронутые кластеры/шарды (без полного сканирования всех `.txt`).
 */
class DiaryIndexer(
    private val storageManager: ClusterStorageManager
) {

    data class ReindexReport(
        val clusterCount: Int,
        val shardCount: Int,
        val indexSizeBytes: Long,
        val elapsedMs: Long,
        val incremental: Boolean
    )

    fun writeAllIndexArtifacts(
        diaryDir: File,
        type: DiaryType,
        manifest: DiaryManifestData,
        changedClusters: List<DiaryCluster>,
        dirtyClusterIds: Set<String>,
        forceFullBm25: Boolean = false
    ): Long {
        storageManager.writeAtomicText(storageManager.manifestFile(diaryDir), DiaryManifest.toJson(manifest))
        storageManager.writeAtomicText(storageManager.tsvIndexFile(diaryDir), DiaryManifest.toTsv(manifest))
        if (!storageManager.isSingleFileMode(type)) {
            storageManager.writeAtomicText(
                storageManager.textIndexFile(diaryDir),
                DiaryManifest.serializeCompactTextIndex(manifest)
            )
        }

        val bm25File = storageManager.bm25IndexFile(diaryDir)
        val shouldBuildBm25 = type.usesInvertedIndex || manifest.entries.size >= 3
        if (shouldBuildBm25) {
            if (forceFullBm25 || !bm25File.exists()) {
                val allLoaded = if (changedClusters.size == manifest.entries.size) {
                    changedClusters
                } else {
                    storageManager.hydrateAllClusters(diaryDir, type, manifest)
                }
                DiaryCodec.writeInvertedIndex(bm25File, allLoaded)
            } else if (dirtyClusterIds.isNotEmpty()) {
                // Инкрементальное обновление BM25 строго по затронутым кластерам
                val dirtySet = dirtyClusterIds.map { it.uppercase() }.toSet()
                val validIds = manifest.entries.map { it.clusterId.uppercase() }.toSet()
                val subsetToIndex = changedClusters.filter { it.id.uppercase() in dirtySet }
                DiaryCodec.updateInvertedIndexIncremental(
                    indexFile = bm25File,
                    clusters = subsetToIndex,
                    dirtyClusterIds = dirtySet,
                    validClusterIds = validIds
                )
            }
        } else if (bm25File.exists()) {
            if (forceFullBm25 && manifest.entries.isNotEmpty()) {
                val allLoaded = if (changedClusters.size == manifest.entries.size) {
                    changedClusters
                } else {
                    storageManager.hydrateAllClusters(diaryDir, type, manifest)
                }
                DiaryCodec.writeInvertedIndex(bm25File, allLoaded)
            } else {
                storageManager.deleteFileLocked(bm25File)
            }
        }
        return totalIndexSizeBytes(diaryDir)
    }

    /**
     * Полная переиндексация всех `.txt`-шардов в каталоге дневника (вызывается по кнопке «Переиндексировать»).
     */
    fun reindexAll(diaryDir: File, type: DiaryType): ReindexReport {
        val startNs = System.nanoTime()
        if (!diaryDir.exists()) {
            return ReindexReport(0, 0, 0L, 0L, incremental = false)
        }

        val existingManifest = storageManager.loadManifest(diaryDir, type)
        val discoveredClusters = LinkedHashMap<String, DiaryCluster>()
        val shardPaths = linkedSetOf<String>()
        var recoveredProcessedMessages = existingManifest.processedMessages

        // Восстанавливаем счётчик обработанных сообщений из #META текстового индекса и резервных файлов,
        // даже если manifest.json отсутствует или повреждён
        listOf(
            storageManager.textIndexFile(diaryDir),
            storageManager.singleDiaryFile(diaryDir),
            storageManager.legacyDiaryFile(diaryDir)
        ).forEach { metaFile ->
            if (metaFile.exists() && metaFile.isFile) {
                val metaDoc = runCatching { DiaryCodec.parseIndexOnly(metaFile, type) }.getOrNull()
                if (metaDoc != null && metaDoc.processedMessages > recoveredProcessedMessages) {
                    recoveredProcessedMessages = metaDoc.processedMessages
                }
            }
        }

        diaryDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
            .forEach { file ->
                val rel = file.relativeTo(diaryDir).invariantSeparatorsPath
                if (rel.startsWith("${ClusterStorageManager.LOGS_DIR_NAME}/") ||
                    rel == ClusterStorageManager.MEMORY_INDEX_FILE_NAME ||
                    (rel == ClusterStorageManager.LEGACY_DIARY_FILE_NAME &&
                        (!storageManager.isSingleFileMode(type) || storageManager.singleDiaryFile(diaryDir).exists()))
                ) {
                    return@forEach
                }
                val text = storageManager.readFileTextLocked(file)
                if (text.isBlank()) return@forEach
                val doc = DiaryCodec.parseDocument(text, type)
                if (doc.processedMessages > recoveredProcessedMessages) {
                    recoveredProcessedMessages = doc.processedMessages
                }
                if (doc.clusters.isNotEmpty()) {
                    shardPaths.add(rel)
                    doc.clusters.forEach { cluster ->
                        if (cluster.lines.isNotEmpty() || cluster.summaryLines.isNotEmpty()) {
                            val key = cluster.id.uppercase()
                            val existing = discoveredClusters[key]
                            if (existing != null && existing.shardFileName != rel) {
                                DiagnosticsLogStore.warn(
                                    "DiaryIndexer",
                                    "Дубликат clusterId=$key в шардах ${existing.shardFileName} и $rel"
                                )
                            }
                            discoveredClusters[key] = cluster.copy(
                                shardFileName = rel
                            )
                        }
                    }
                }
            }

        val oldById = existingManifest.entries.associateBy { it.clusterId.uppercase() }
        val rebuiltEntries = discoveredClusters.values.map { cluster ->
            val old = oldById[cluster.id.uppercase()]
            val filePath = cluster.shardFileName ?: old?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
            storageManager.buildManifestEntry(
                cluster = cluster.copy(tier = old?.tier ?: cluster.tier),
                filePath = filePath
            )
        }.sortedWith(
            compareBy<ManifestClusterEntry> { entry ->
                entry.clusterId.removePrefix("C").removePrefix("c").toIntOrNull() ?: Int.MAX_VALUE
            }.thenBy { it.clusterId }
        )

        val rebuiltManifest = DiaryManifestData(
            version = 3,
            mode = type,
            processedMessages = recoveredProcessedMessages,
            updatedAtIso = DiaryCodec.todayIso(),
            entries = rebuiltEntries
        )

        val idxSize = writeAllIndexArtifacts(
            diaryDir = diaryDir,
            type = type,
            manifest = rebuiltManifest,
            changedClusters = discoveredClusters.values.toList(),
            dirtyClusterIds = emptySet(),
            forceFullBm25 = true
        )

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        return ReindexReport(
            clusterCount = rebuiltEntries.size,
            shardCount = shardPaths.count { it != ClusterStorageManager.MEMORY_DIARY_FILE_NAME },
            indexSizeBytes = idxSize,
            elapsedMs = elapsedMs,
            incremental = false
        )
    }

    fun totalIndexSizeBytes(diaryDir: File): Long {
        if (!diaryDir.exists()) return 0L
        return listOf(
            storageManager.manifestFile(diaryDir),
            storageManager.tsvIndexFile(diaryDir),
            storageManager.textIndexFile(diaryDir),
            storageManager.bm25IndexFile(diaryDir)
        ).filter { it.exists() && it.isFile }.sumOf { it.length() }
    }
}
