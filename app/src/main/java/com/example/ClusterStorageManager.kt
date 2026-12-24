package com.example

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ResolvedClusterContext(
    val memoryText: String,
    val loadedClusterIds: List<String>,
    val loadedFiles: List<String>,
    val estimatedTokens: Int,
    val searchTimeMs: Long = 0L,
    val hopByClusterId: Map<String, Int> = emptyMap()
)

/**
 * Управляет многофайловым хранением кластеров (реестр `manifest.json`, `#IDX` в `memory_index.txt`,
 * единый `memory_diary.txt` для малых режимов и `topics/<slug>.txt`, `shards/shard_NNN.txt`, `archive/cold_YYYY.txt`
 * для старших режимов), атомарной записью по пути, сплитом переполненных шардов и
 * кросс-файловым резолвером связей с соблюдением бюджета токенов.
 */
class ClusterStorageManager(
    private val shardMaxBytes: Int = DEFAULT_SHARD_MAX_BYTES,
    private val shardMaxTokens: Int = DEFAULT_SHARD_MAX_TOKENS,
    private val shardMaxClusters: Int = DEFAULT_SHARD_MAX_CLUSTERS
) {

    private val lockStripes = Array(64) { ReentrantLock() }
    private val dirLockStripes = Array(32) { ReentrantLock() }
    val indexer = DiaryIndexer(this)

    private fun lockFor(file: File): ReentrantLock {
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return lockStripes[key.hashCode() and 0x3F]
    }

    private fun dirLockFor(dir: File): ReentrantLock {
        val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        return dirLockStripes[key.hashCode() and 0x1F]
    }

    fun <T> withDiaryDirLock(diaryDir: File, block: () -> T): T =
        dirLockFor(diaryDir).withLock(block)

    fun writeAtomicText(file: File, content: String) {
        val lock = lockFor(file)
        lock.withLock {
            writeAtomicTextFile(file, content)
        }
    }

    fun readFileTextLocked(file: File): String {
        if (!file.exists() || !file.isFile) return ""
        val lock = lockFor(file)
        return lock.withLock {
            if (!file.exists()) "" else file.readText(Charsets.UTF_8)
        }
    }

    fun deleteFileLocked(file: File) {
        val lock = lockFor(file)
        lock.withLock {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    fun isSingleFileMode(type: DiaryType): Boolean =
        type == DiaryType.FAST || type == DiaryType.SMART_FAST

    fun manifestFile(diaryDir: File): File = File(diaryDir, MANIFEST_FILE_NAME)
    fun tsvIndexFile(diaryDir: File): File = File(diaryDir, TSV_INDEX_FILE_NAME)
    fun textIndexFile(diaryDir: File): File = File(diaryDir, MEMORY_INDEX_FILE_NAME)
    fun singleDiaryFile(diaryDir: File): File = File(diaryDir, MEMORY_DIARY_FILE_NAME)
    fun legacyDiaryFile(diaryDir: File): File = File(diaryDir, LEGACY_DIARY_FILE_NAME)
    fun bm25IndexFile(diaryDir: File): File = File(diaryDir, BM25_INDEX_FILE_NAME)
    fun fallbackLogFile(diaryDir: File): File = File(File(diaryDir, LOGS_DIR_NAME), FALLBACK_LOG_FILE_NAME)

    fun reindexAll(diaryDir: File, type: DiaryType): DiaryIndexer.ReindexReport =
        indexer.reindexAll(diaryDir, type)

    fun indexSizeBytes(diaryDir: File): Long =
        indexer.totalIndexSizeBytes(diaryDir)

    fun loadManifest(diaryDir: File, type: DiaryType): DiaryManifestData {
        val mf = manifestFile(diaryDir)
        val existing = DiaryManifest.readManifestFile(mf, type)
        if (existing != null) return existing

        val tsvEntries = DiaryManifest.readTsvFile(tsvIndexFile(diaryDir), type)
        if (tsvEntries.isNotEmpty()) {
            var recoveredMsgs = 0
            listOf(textIndexFile(diaryDir), singleDiaryFile(diaryDir), legacyDiaryFile(diaryDir)).forEach { metaFile ->
                if (metaFile.exists() && metaFile.isFile) {
                    val metaDoc = runCatching { DiaryCodec.parseIndexOnly(metaFile, type) }.getOrNull()
                    if (metaDoc != null && metaDoc.processedMessages > recoveredMsgs) {
                        recoveredMsgs = metaDoc.processedMessages
                    }
                }
            }
            return DiaryManifestData(
                version = 3,
                mode = type,
                processedMessages = recoveredMsgs,
                updatedAtIso = tsvEntries.maxOfOrNull { it.updatedAtIso } ?: DiaryCodec.todayIso(),
                entries = tsvEntries
            )
        }

        // Миграция с legacy diary.txt / memory_diary.txt / shard_*.txt без manifest.json
        val mainCandidate = when {
            singleDiaryFile(diaryDir).exists() -> singleDiaryFile(diaryDir)
            textIndexFile(diaryDir).exists() -> textIndexFile(diaryDir)
            legacyDiaryFile(diaryDir).exists() -> legacyDiaryFile(diaryDir)
            else -> null
        } ?: return DiaryManifestData(mode = type)

        val parsedDoc = DiaryCodec.parseDocument(readFileTextLocked(mainCandidate), type)
        val hydrated = parsedDoc.clusters.map { cluster ->
            if (cluster.lines.isNotEmpty()) {
                val defaultRel = if (isSingleFileMode(type)) MEMORY_DIARY_FILE_NAME else (cluster.shardFileName ?: "$SHARDS_DIR_NAME/shard_001.txt")
                cluster.copy(shardFileName = defaultRel)
            } else {
                val file = locateExistingClusterFile(diaryDir, cluster)
                if (file != null) {
                    val subDoc = DiaryCodec.parseDocument(readFileTextLocked(file), type)
                    val found = subDoc.clusters.firstOrNull { it.id == cluster.id }
                    val rel = relativePath(diaryDir, file)
                    (found ?: cluster).copy(shardFileName = rel)
                } else {
                    cluster.copy(shardFileName = MEMORY_DIARY_FILE_NAME)
                }
            }
        }
        val entries = hydrated.map { buildManifestEntry(it, it.shardFileName ?: defaultPathForCluster(diaryDir, type, it, emptyMap())) }
        return DiaryManifestData(
            version = 3,
            mode = type,
            processedMessages = parsedDoc.processedMessages,
            updatedAtIso = parsedDoc.updatedDate,
            entries = entries
        )
    }

    fun readClusterById(
        diaryDir: File,
        type: DiaryType,
        manifest: DiaryManifestData,
        clusterId: String
    ): DiaryCluster? {
        val entry = manifest.entries.firstOrNull { it.clusterId.equals(clusterId, ignoreCase = true) }
            ?: return null
        val file = resolveSafeFile(diaryDir, entry.filePath) ?: return null
        if (!file.exists()) return null

        val raw = readFileTextLocked(file)
        val parsed = DiaryCodec.parseDocument(raw, type)
        val block = parsed.clusters.firstOrNull { it.id.equals(clusterId, ignoreCase = true) } ?: return null
        return block.copy(
            domainTag = entry.topic.ifBlank { block.domainTag },
            keywords = if (entry.tags.isNotEmpty()) entry.tags else block.keywords,
            entities = if (block.entities.isNotEmpty()) block.entities else entry.entities,
            aliases = if (block.aliases.isNotEmpty()) block.aliases else entry.aliases,
            relations = (block.relations + entry.links).distinct(),
            shardFileName = entry.filePath,
            tier = entry.tier,
            updatedAtMillis = entry.updatedAtMillis
        )
    }

    fun hydrateAllClusters(diaryDir: File, type: DiaryType, manifest: DiaryManifestData): List<DiaryCluster> {
        val fileCache = HashMap<String, DiaryDocument>()
        return manifest.entries.mapNotNull { entry ->
            val file = resolveSafeFile(diaryDir, entry.filePath) ?: return@mapNotNull null
            if (!file.exists()) return@mapNotNull null
            val doc = fileCache.getOrPut(entry.filePath) {
                DiaryCodec.parseDocument(readFileTextLocked(file), type)
            }
            val found = doc.clusters.firstOrNull { it.id.equals(entry.clusterId, ignoreCase = true) }
                ?: return@mapNotNull null
            found.copy(
                domainTag = entry.topic.ifBlank { found.domainTag },
                keywords = if (entry.tags.isNotEmpty()) entry.tags else found.keywords,
                entities = if (found.entities.isNotEmpty()) found.entities else entry.entities,
                aliases = if (found.aliases.isNotEmpty()) found.aliases else entry.aliases,
                relations = (found.relations + entry.links).distinct(),
                shardFileName = entry.filePath,
                tier = entry.tier,
                updatedAtMillis = entry.updatedAtMillis
            )
        }
    }

    fun chooseTargetFilePath(
        diaryDir: File,
        type: DiaryType,
        topic: String,
        requestedShard: String?,
        existingManifest: DiaryManifestData
    ): String {
        if (isSingleFileMode(type)) {
            return MEMORY_DIARY_FILE_NAME
        }

        val sanitizedRequested = requestedShard
            ?.trim()
            ?.replace('\\', '/')
            ?.takeIf {
                it.endsWith(".txt", ignoreCase = true) &&
                    !it.contains("..") &&
                    !it.startsWith("/") &&
                    (it.startsWith("$TOPICS_DIR_NAME/") ||
                        it.startsWith("$SHARDS_DIR_NAME/") ||
                        it.startsWith("$ARCHIVE_DIR_NAME/"))
            }
        if (sanitizedRequested != null) {
            return ensureNonOverflowShard(sanitizedRequested, existingManifest, diaryDir)
        }

        if (type == DiaryType.DETAILED) {
            val activeShard = existingManifest.entries
                .map { it.filePath }
                .filter { it.startsWith("$SHARDS_DIR_NAME/") }
                .distinct()
                .maxOrNull()
                ?: "$SHARDS_DIR_NAME/shard_001.txt"
            return ensureNonOverflowShard(activeShard, existingManifest, diaryDir)
        }

        val cleanTopic = topic.trim()
        if (cleanTopic.isNotEmpty() && !cleanTopic.equals("general", ignoreCase = true) && !cleanTopic.equals("общее", ignoreCase = true)) {
            val slug = DiaryManifest.sanitizeTopicSlug(cleanTopic)
            val baseTopicFile = "$TOPICS_DIR_NAME/$slug.txt"
            return ensureNonOverflowShard(baseTopicFile, existingManifest, diaryDir)
        }

        val latestGeneralShard = existingManifest.entries
            .map { it.filePath }
            .filter { it.startsWith("$SHARDS_DIR_NAME/") }
            .distinct()
            .maxOrNull()
            ?: "$SHARDS_DIR_NAME/shard_001.txt"
        return ensureNonOverflowShard(latestGeneralShard, existingManifest, diaryDir)
    }

    private fun ensureNonOverflowShard(
        candidatePath: String,
        manifest: DiaryManifestData,
        diaryDir: File
    ): String {
        val entriesInCandidate = manifest.entries.filter { it.filePath == candidatePath }
        val file = resolveSafeFile(diaryDir, candidatePath)
        val bytes = if (file != null && file.exists()) file.length().toInt() else 0
        val tokens = entriesInCandidate.sumOf { it.approxTokens }
        val overloaded = entriesInCandidate.size >= shardMaxClusters ||
            (entriesInCandidate.isNotEmpty() && (bytes >= shardMaxBytes || tokens >= shardMaxTokens))
        if (!overloaded) return candidatePath

        val prefix = candidatePath.removeSuffix(".txt")
        val existingNumbers = manifest.entries.mapNotNull { entry ->
            if (entry.filePath == candidatePath) 1
            else if (entry.filePath.startsWith("${prefix}_") && entry.filePath.endsWith(".txt")) {
                entry.filePath.removePrefix("${prefix}_").removeSuffix(".txt").toIntOrNull()
            } else null
        }
        val nextIdx = (existingNumbers.maxOrNull() ?: 1) + 1
        return if (candidatePath.startsWith("$SHARDS_DIR_NAME/shard_")) {
            val shardNums = manifest.entries
                .mapNotNull {
                    it.filePath.removePrefix("$SHARDS_DIR_NAME/shard_").removeSuffix(".txt").toIntOrNull()
                }
            val nextShard = (shardNums.maxOrNull() ?: 1) + 1
            "$SHARDS_DIR_NAME/shard_%03d.txt".format(nextShard)
        } else {
            "${prefix}_%02d.txt".format(nextIdx)
        }
    }

    /**
     * Записывает только изменённые кластеры/файлы атомарно, выполняет сплит переполненных шардов
     * и обновляет `manifest.json`, `memory_index.txt`, `diary.txt` (превью/совместимость) и `index.json`.
     */
    fun persistClusterUpdates(
        diaryDir: File,
        type: DiaryType,
        processedMessages: Int,
        updatedClustersById: Map<String, DiaryCluster>,
        existingManifest: DiaryManifestData,
        dirtyClusterIds: Set<String>
    ): Pair<DiaryManifestData, List<String>> = dirLockFor(diaryDir).withLock {
        diaryDir.mkdirs()

        // Собираем полный набор кластеров (читаем из файлов только то, чего ещё нет в updatedClustersById и нужно для переписи затронутых файлов)
        val mergedClusters = linkedMapOf<String, DiaryCluster>()
        val targetFileById = linkedMapOf<String, String>()

        existingManifest.entries.forEach { entry ->
            targetFileById[entry.clusterId] = if (isSingleFileMode(type)) MEMORY_DIARY_FILE_NAME else entry.filePath
        }
        updatedClustersById.forEach { (id, cluster) ->
            mergedClusters[id] = cluster
            targetFileById[id] = if (isSingleFileMode(type)) {
                MEMORY_DIARY_FILE_NAME
            } else {
                cluster.shardFileName ?: targetFileById[id] ?: "$SHARDS_DIR_NAME/shard_001.txt"
            }
        }

        // Определяем файлы, которые реально затронуты (включая старые файлы перемещённых кластеров)
        val dirtyFiles = linkedSetOf<String>()
        dirtyClusterIds.forEach { id ->
            val oldPath = existingManifest.entries.firstOrNull { it.clusterId == id }?.filePath
            val newPath = targetFileById[id]
            if (!oldPath.isNullOrBlank()) dirtyFiles.add(oldPath)
            if (!newPath.isNullOrBlank()) dirtyFiles.add(newPath)
        }

        // Дочитываем только те недостающие кластеры, которые делят .txt-файл с изменённым кластером
        existingManifest.entries.forEach { entry ->
            val effectiveFile = targetFileById[entry.clusterId] ?: entry.filePath
            if (entry.clusterId !in mergedClusters && (effectiveFile in dirtyFiles || isSingleFileMode(type))) {
                readClusterById(diaryDir, type, existingManifest, entry.clusterId)?.let {
                    mergedClusters[entry.clusterId] = it
                }
            }
        }

        // Проверяем необходимость сплита шардов и холодной архивации без потери ID и связей
        val splitResult = splitOversizedFilesIfNeeded(
            diaryDir = diaryDir,
            type = type,
            existingManifest = existingManifest,
            inMemoryClusters = mergedClusters,
            targetFileById = targetFileById,
            dirtyFiles = dirtyFiles
        )

        // Группируем кластеры по конечным файлам и атомарно перезаписываем только затронутые .txt-файлы
        val affectedFilesWritten = mutableListOf<String>()
        val clustersByFinalFile = splitResult.allEntries.groupBy { it.filePath }

        if (isSingleFileMode(type)) {
            val singleList = splitResult.allEntries.mapNotNull { entry ->
                mergedClusters[entry.clusterId] ?: readClusterById(diaryDir, type, existingManifest, entry.clusterId)
            }
            val singleDoc = DiaryDocument(
                mode = type,
                processedMessages = processedMessages,
                updatedDate = DiaryCodec.todayIso(),
                clusters = singleList
            )
            val fullText = DiaryCodec.serializeFullDocument(singleDoc, includeBodies = true)
            val mainFile = singleDiaryFile(diaryDir)
            writeAtomicText(mainFile, fullText)
            // Поддерживаем обратную совместимость с diary.txt
            writeAtomicText(legacyDiaryFile(diaryDir), fullText)
            affectedFilesWritten.add(MEMORY_DIARY_FILE_NAME)
        } else {
            dirtyFiles.forEach { relPath ->
                val targetFile = resolveSafeFile(diaryDir, relPath) ?: return@forEach
                val entriesHere = clustersByFinalFile[relPath].orEmpty()
                if (entriesHere.isEmpty()) {
                    deleteFileLocked(targetFile)
                } else {
                    val blocks = entriesHere.mapNotNull { entry ->
                        val cluster = mergedClusters[entry.clusterId]
                            ?: readClusterById(diaryDir, type, existingManifest, entry.clusterId)
                        cluster?.let { DiaryCodec.serializeClusterBlock(it) }
                    }
                    if (blocks.isEmpty()) {
                        deleteFileLocked(targetFile)
                    } else {
                        val header = "#FILE path=$relPath mode=${type.id} updated=${DiaryCodec.todayIso()}\n\n"
                        writeAtomicText(targetFile, header + blocks.joinToString("\n\n"))
                        affectedFilesWritten.add(relPath)
                    }
                }
            }
        }

        val nextManifest = DiaryManifestData(
            version = 3,
            mode = type,
            processedMessages = processedMessages,
            updatedAtIso = DiaryCodec.todayIso(),
            entries = splitResult.allEntries
        )

        val changedForIndex = if (dirtyClusterIds.isNotEmpty()) {
            dirtyClusterIds.mapNotNull { id ->
                mergedClusters[id] ?: mergedClusters.values.firstOrNull { it.id.equals(id, ignoreCase = true) }
            }
        } else {
            mergedClusters.values.toList()
        }

        indexer.writeAllIndexArtifacts(
            diaryDir = diaryDir,
            type = type,
            manifest = nextManifest,
            changedClusters = changedForIndex,
            dirtyClusterIds = dirtyClusterIds,
            forceFullBm25 = dirtyClusterIds.isEmpty() && !bm25IndexFile(diaryDir).exists()
        )

        if (!isSingleFileMode(type)) {
            val indexText = DiaryManifest.serializeCompactTextIndex(nextManifest)
            affectedFilesWritten.add(MEMORY_INDEX_FILE_NAME)
            // Компактный совместимый diary.txt: #IDX + превью последних 2 HOT кластеров
            val hotPreview = nextManifest.entries.takeLast(2).mapNotNull { entry ->
                mergedClusters[entry.clusterId] ?: readClusterById(diaryDir, type, nextManifest, entry.clusterId)
            }
            val previewText = buildString {
                append(indexText)
                hotPreview.forEach { c ->
                    if (c.lines.isNotEmpty()) {
                        appendLine()
                        appendLine()
                        append(DiaryCodec.serializeClusterBlock(c))
                    }
                }
            }.trim()
            writeAtomicText(legacyDiaryFile(diaryDir), previewText)
        }

        return@withLock nextManifest to affectedFilesWritten.distinct()
    }

    private data class SplitOutcome(
        val allEntries: List<ManifestClusterEntry>
    )

    private fun splitOversizedFilesIfNeeded(
        diaryDir: File,
        type: DiaryType,
        existingManifest: DiaryManifestData,
        inMemoryClusters: MutableMap<String, DiaryCluster>,
        targetFileById: MutableMap<String, String>,
        dirtyFiles: MutableSet<String>
    ): SplitOutcome {
        val allIds = (existingManifest.entries.map { it.clusterId } + inMemoryClusters.keys).distinct()
        val updatedEntries = LinkedHashMap<String, ManifestClusterEntry>()

        // Изначально строим ManifestClusterEntry для каждого кластера
        allIds.forEach { id ->
            val memCluster = inMemoryClusters[id]
            val oldEntry = existingManifest.entries.firstOrNull { it.clusterId == id }
            val filePath = targetFileById[id] ?: oldEntry?.filePath ?: MEMORY_DIARY_FILE_NAME
            val entry = if (memCluster != null) {
                buildManifestEntry(memCluster, filePath)
            } else {
                oldEntry?.copy(filePath = filePath) ?: return@forEach
            }
            updatedEntries[id] = entry
        }

        if (!isSingleFileMode(type)) {
            // 1. Авто-сплит файлов, превысивших порог по числу кластеров, байтам или токенам
            val snapshotGroups = updatedEntries.values.groupBy { it.filePath }
            snapshotGroups.forEach { (filePath, group) ->
                if (group.size <= 1) return@forEach
                val approxBytes = group.sumOf { (it.approxTokens * 3) + 64 }
                val approxTokens = group.sumOf { it.approxTokens }
                val needsSplit = group.size > shardMaxClusters || approxBytes > shardMaxBytes || approxTokens > shardMaxTokens
                if (!needsSplit) return@forEach

                // Подгружаем все кластеры этого файла перед сплитом
                group.forEach { entry ->
                    if (entry.clusterId !in inMemoryClusters) {
                        readClusterById(diaryDir, type, existingManifest, entry.clusterId)?.let {
                            inMemoryClusters[entry.clusterId] = it
                        }
                    }
                }
                dirtyFiles.add(filePath)

                // Оставляем первые shardMaxClusters-1 (или свежие), остальные выносим в новый пронумерованный шард
                val ordered = group.sortedBy { it.updatedAtMillis }
                val keepCount = (shardMaxClusters / 2).coerceAtLeast(1)
                val overflow = ordered.dropLast(keepCount)
                val nextFile = allocateNextSplitFile(filePath, updatedEntries.values.map { it.filePath }.toSet())
                dirtyFiles.add(nextFile)

                overflow.forEach { entry ->
                    val movedTier = if (type == DiaryType.SMART_ULTRA_WIDE || type == DiaryType.SMART_UNLIMITED || type == DiaryType.SMART_DETAILED) {
                        ClusterTier.WARM
                    } else {
                        entry.tier
                    }
                    updatedEntries[entry.clusterId] = entry.copy(filePath = nextFile, tier = movedTier)
                    inMemoryClusters[entry.clusterId]?.let { c ->
                        inMemoryClusters[entry.clusterId] = c.copy(shardFileName = nextFile, tier = movedTier)
                    }
                }
            }

            // 2. Архивация старых холодных узлов в archive/cold_YYYY.txt в старших режимах
            if ((type == DiaryType.SMART_ULTRA_WIDE || type == DiaryType.SMART_DETAILED || type == DiaryType.SMART_UNLIMITED) &&
                updatedEntries.size > HOT_ACTIVE_CLUSTER_CAP
            ) {
                val activeNonArchived = updatedEntries.values
                    .filter { it.tier != ClusterTier.ARCHIVED && !it.filePath.startsWith("$ARCHIVE_DIR_NAME/") }
                    .sortedBy { it.updatedAtMillis }
                val excess = activeNonArchived.size - HOT_ACTIVE_CLUSTER_CAP
                if (excess > 0) {
                    val archiveYear = DiaryCodec.todayIso().take(4)
                    val archivePath = "$ARCHIVE_DIR_NAME/cold_$archiveYear.txt"
                    dirtyFiles.add(archivePath)
                    activeNonArchived.take(excess).forEach { entry ->
                        dirtyFiles.add(entry.filePath)
                        if (entry.clusterId !in inMemoryClusters) {
                            readClusterById(diaryDir, type, existingManifest, entry.clusterId)?.let {
                                inMemoryClusters[entry.clusterId] = it
                            }
                        }
                        updatedEntries[entry.clusterId] = entry.copy(
                            filePath = archivePath,
                            tier = ClusterTier.ARCHIVED
                        )
                        inMemoryClusters[entry.clusterId]?.let { c ->
                            inMemoryClusters[entry.clusterId] = c.copy(shardFileName = archivePath, tier = ClusterTier.ARCHIVED)
                        }
                    }
                }
            }
        }

        return SplitOutcome(allEntries = updatedEntries.values.toList())
    }

    private fun allocateNextSplitFile(basePath: String, existingPaths: Set<String>): String {
        if (basePath.startsWith("$SHARDS_DIR_NAME/shard_")) {
            val maxNum = existingPaths.mapNotNull {
                it.removePrefix("$SHARDS_DIR_NAME/shard_").removeSuffix(".txt").toIntOrNull()
            }.maxOrNull() ?: 1
            return "$SHARDS_DIR_NAME/shard_%03d.txt".format(maxNum + 1)
        }
        val baseStem = basePath.removeSuffix(".txt").replace(Regex("""_\d{2,3}$"""), "")
        var idx = 2
        while (true) {
            val candidate = "${baseStem}_%02d.txt".format(idx)
            if (candidate !in existingPaths) return candidate
            idx++
        }
    }

    /**
     * Переносит кластер между файлами (например, из `topics/work_1c.txt` в `archive/cold_2025.txt`)
     * атомарно, сохраняя ID и двусторонние связи.
     */
    fun moveClusterToFile(
        diaryDir: File,
        type: DiaryType,
        clusterId: String,
        targetFilePath: String,
        newTier: ClusterTier = ClusterTier.WARM
    ): Result<DiaryManifestData> {
        if (isSingleFileMode(type)) {
            return Result.failure(IllegalStateException("В однофайловом режиме перенос между шардами не требуется"))
        }
        val safeTarget = resolveSafeFile(diaryDir, targetFilePath)
            ?: return Result.failure(IllegalArgumentException("Некорректный путь к целевому файлу: $targetFilePath"))
        val normalizedTarget = relativePath(diaryDir, safeTarget)

        return withDiaryDirLock(diaryDir) {
            val manifest = loadManifest(diaryDir, type)
            val entry = manifest.entries.firstOrNull { it.clusterId.equals(clusterId, ignoreCase = true) }
                ?: return@withDiaryDirLock Result.failure(IllegalArgumentException("Кластер $clusterId не найден"))
            if (entry.filePath == normalizedTarget && entry.tier == newTier) {
                return@withDiaryDirLock Result.success(manifest)
            }

            val cluster = readClusterById(diaryDir, type, manifest, entry.clusterId)
                ?: return@withDiaryDirLock Result.failure(IllegalStateException("Не удалось прочитать тело кластера ${entry.clusterId}"))

            val movedCluster = cluster.copy(
                shardFileName = normalizedTarget,
                tier = newTier,
                updatedAtMillis = System.currentTimeMillis()
            )
            val (updatedManifest, _) = persistClusterUpdates(
                diaryDir = diaryDir,
                type = type,
                processedMessages = manifest.processedMessages,
                updatedClustersById = mapOf(movedCluster.id to movedCluster),
                existingManifest = manifest,
                dirtyClusterIds = setOf(movedCluster.id)
            )
            Result.success(updatedManifest)
        }
    }

    /**
     * Read / Link Resolver:
     * 1) Быстрый поиск по индексу (`manifest.json` / `memory_index.tsv` + `index.json`) через `DiarySearchEngine`.
     * 2) Подгрузка 1–3 лучших кластеров + связанные узлы по графу `links` на 1–2 шага.
     * 3) Двухуровневая выдача: сначала компактный паспорт `SUMMARY`, затем релевантные детали `FACTS` в рамках бюджета.
     */
    fun resolveContextWithinBudget(
        diaryDir: File,
        type: DiaryType,
        query: String,
        maxMemoryTokens: Int = DEFAULT_MEMORY_READ_BUDGET_TOKENS,
        maxPrimary: Int = 3,
        maxGraphHops: Int = 2,
        precomputedSearch: DiarySearchEngine.SearchResult? = null
    ): ResolvedClusterContext {
        val manifest = loadManifest(diaryDir, type)
        if (manifest.entries.isEmpty()) {
            return ResolvedClusterContext("", emptyList(), emptyList(), 0, searchTimeMs = 0L)
        }

        val searchResult = precomputedSearch ?: DiarySearchEngine.search(
            entries = manifest.entries,
            bm25IndexFile = bm25IndexFile(diaryDir),
            query = query,
            maxPrimary = maxPrimary,
            maxGraphHops = maxGraphHops,
            maxLinked = 3
        )
        val queryLemmas = DiarySearchEngine.extractNormalizedTokens(query).toSet()
        val exactSignals = DiarySearchEngine.extractExactSignals(query)

        val loadedPrimary = searchResult.primaryIds.mapNotNull { id -> readClusterById(diaryDir, type, manifest, id) }
        val loadedLinked = searchResult.linkedIds.mapNotNull { id -> readClusterById(diaryDir, type, manifest, id) }

        val sb = StringBuilder()
        val loadedIds = mutableListOf<String>()
        val loadedFiles = linkedSetOf<String>()
        val seenLines = HashSet<String>()

        fun remainingBudgetTokens(): Int {
            val used = TokenEstimator.estimateTokens(sb.toString())
            return (maxMemoryTokens - used).coerceAtLeast(0)
        }

        // 1. Сначала ключевые узлы: паспорт SUMMARY + приоритетные FACTS под запрос
        for (cluster in loadedPrimary) {
            val rem = remainingBudgetTokens()
            if (loadedIds.isNotEmpty() && rem < 64) break
            val entry = manifest.entries.firstOrNull { it.clusterId.equals(cluster.id, ignoreCase = true) }
            val fileLabel = entry?.filePath ?: cluster.shardFileName ?: MEMORY_DIARY_FILE_NAME
            val formatted = formatClusterWithinTokens(
                cluster = cluster,
                filePath = fileLabel,
                maxTokens = rem.coerceAtLeast(160),
                seenLines = seenLines,
                preferFull = true,
                queryLemmas = queryLemmas,
                exactSignals = exactSignals,
                hopDistance = 0
            )
            if (formatted.isNotBlank()) {
                if (sb.isNotEmpty()) sb.appendLine()
                sb.appendLine(formatted)
                loadedIds.add(cluster.id)
                loadedFiles.add(fileLabel)
            }
        }

        // 2. Связанные узлы по графу links (1–2 шага, включая другие .txt-шарды)
        for (linked in loadedLinked) {
            val rem = remainingBudgetTokens()
            if (rem < 28) break
            val entry = manifest.entries.firstOrNull { it.clusterId.equals(linked.id, ignoreCase = true) }
            val fileLabel = entry?.filePath ?: linked.shardFileName ?: MEMORY_DIARY_FILE_NAME
            val hop = searchResult.hopByClusterId[linked.id.uppercase()] ?: 1
            val formatted = if (rem >= 85) {
                formatClusterWithinTokens(
                    cluster = linked,
                    filePath = fileLabel,
                    maxTokens = rem,
                    seenLines = seenLines,
                    preferFull = false,
                    queryLemmas = queryLemmas,
                    exactSignals = exactSignals,
                    hopDistance = hop
                )
            } else {
                val summaryLine = linked.effectiveSummaryLines().firstOrNull()
                    ?: linked.lines.firstOrNull()?.take(90)
                    ?: linked.keywords.take(4).joinToString(", ")
                "[${linked.id} | hop=$hop | $fileLabel] ${linked.title}: $summaryLine"
            }
            if (formatted.isNotBlank() && TokenEstimator.estimateTokens(sb.toString() + "\n" + formatted) <= maxMemoryTokens) {
                if (sb.isNotEmpty()) sb.appendLine()
                sb.appendLine(formatted)
                loadedIds.add(linked.id)
                loadedFiles.add(fileLabel)
            }
        }

        val finalText = sb.toString().trim()
        return ResolvedClusterContext(
            memoryText = finalText,
            loadedClusterIds = loadedIds,
            loadedFiles = loadedFiles.toList(),
            estimatedTokens = TokenEstimator.estimateTokens(finalText),
            searchTimeMs = searchResult.searchTimeMs,
            hopByClusterId = searchResult.hopByClusterId
        )
    }

    private fun formatClusterWithinTokens(
        cluster: DiaryCluster,
        filePath: String,
        maxTokens: Int,
        seenLines: MutableSet<String>,
        preferFull: Boolean,
        queryLemmas: Set<String> = emptySet(),
        exactSignals: Set<String> = emptySet(),
        hopDistance: Int = 0
    ): String {
        val hopTag = if (hopDistance > 0) " | hop=$hopDistance" else ""
        val header = "[${cluster.id}$hopTag | $filePath] ${cluster.title}"
        val sb = StringBuilder(header)

        // Сначала компактный паспорт SUMMARY (для быстрого охвата контекста)
        val summaryLines = cluster.effectiveSummaryLines()
        if (summaryLines.isNotEmpty() && (cluster.lines.size >= 4 || !preferFull)) {
            val summaryHeader = "SUMMARY:"
            if (TokenEstimator.estimateTokens("$sb\n$summaryHeader") <= maxTokens) {
                sb.append('\n').append(summaryHeader)
                for (s in summaryLines) {
                    val norm = s.trim()
                    if (norm.isEmpty()) continue
                    val candidate = "$sb\n  $norm"
                    if (TokenEstimator.estimateTokens(candidate) <= maxTokens) {
                        sb.append("\n  ").append(norm)
                    } else {
                        break
                    }
                }
            }
        }

        val orderedLines = cluster.lines.sortedByDescending { line ->
            val low = line.lowercase()
            var score = 0
            if (exactSignals.any { low.contains(it.lowercase()) }) score += 10
            if (queryLemmas.isNotEmpty()) {
                val lineLemmas = DiarySearchEngine.extractNormalizedTokens(line)
                score += lineLemmas.count { l -> queryLemmas.any { ql -> l == ql || (ql.length >= 4 && l.startsWith(ql)) } } * 3
            }
            if (line.contains("[W:HIGH]", ignoreCase = true) || line.contains("[HIGH]", ignoreCase = true)) score += 2
            if (!preferFull && line.contains("[W:LOW]", ignoreCase = true)) score -= 2
            score
        }

        for (line in orderedLines) {
            val normalized = line.trim().let { if (it.startsWith("- ")) it else "- $it" }
            if (!seenLines.add(normalized.lowercase())) continue
            val candidate = "$sb\n$normalized"
            if (TokenEstimator.estimateTokens(candidate) <= maxTokens) {
                sb.append('\n').append(normalized)
            } else if (sb.lines().size == 1) {
                val room = (maxTokens - TokenEstimator.estimateTokens(sb.toString()) - 4).coerceAtLeast(0)
                if (room >= 12) {
                    val clipped = PromptBudgetAllocator.trimToTokenBudget(normalized, room)
                    if (clipped.isNotBlank()) sb.append('\n').append(clipped)
                }
                break
            } else {
                break
            }
        }
        return sb.toString()
    }

    fun selectRelevantClusterIds(
        diaryDir: File,
        type: DiaryType,
        manifest: DiaryManifestData,
        query: String,
        maxPrimary: Int = 3
    ): List<String> {
        if (manifest.entries.isEmpty()) return emptyList()
        if (manifest.entries.size <= maxPrimary) return manifest.entries.map { it.clusterId }
        val res = DiarySearchEngine.search(
            entries = manifest.entries,
            bm25IndexFile = bm25IndexFile(diaryDir),
            query = query,
            maxPrimary = maxPrimary,
            maxGraphHops = 0,
            maxLinked = 0
        )
        return res.primaryIds
    }

    /**
     * Проверяет (и при repair=true чинит) целостность реестра, наличие `.txt`-файлов и двусторонность связей `links`.
     */
    fun verifyIntegrity(
        diaryDir: File,
        type: DiaryType,
        repair: Boolean = false
    ): IntegrityReport = withDiaryDirLock(diaryDir) {
        val manifest = loadManifest(diaryDir, type)
        val allIds = manifest.entries.map { it.clusterId }.toSet()
        val missingFiles = mutableListOf<String>()
        val brokenLinks = mutableListOf<String>()
        var asymmetricCount = 0

        val clustersById = LinkedHashMap<String, DiaryCluster>()
        manifest.entries.forEach { entry ->
            val file = resolveSafeFile(diaryDir, entry.filePath)
            if (file == null || !file.exists()) {
                missingFiles.add("${entry.clusterId} -> ${entry.filePath}")
            } else {
                val loaded = readClusterById(diaryDir, type, manifest, entry.clusterId)
                if (loaded == null) {
                    missingFiles.add("${entry.clusterId} (нет блока в ${entry.filePath})")
                } else {
                    clustersById[entry.clusterId] = loaded
                }
            }
        }

        val entryById = manifest.entries.associateBy { it.clusterId }
        val dirtyRepairIds = linkedSetOf<String>()

        manifest.entries.forEach { entry ->
            val validTargets = mutableListOf<String>()
            entry.links.forEach { targetId ->
                if (targetId == entry.clusterId) return@forEach
                if (targetId !in allIds || targetId !in clustersById) {
                    brokenLinks.add("${entry.clusterId} -> $targetId")
                } else {
                    validTargets.add(targetId)
                    val targetEntry = entryById[targetId]
                    if (targetEntry != null && entry.clusterId !in targetEntry.links) {
                        asymmetricCount++
                        if (repair) {
                            val targetCluster = clustersById[targetId]
                            if (targetCluster != null) {
                                clustersById[targetId] = targetCluster.copy(
                                    relations = (targetCluster.relations + entry.clusterId).distinct()
                                )
                                dirtyRepairIds.add(targetId)
                            }
                        }
                    }
                }
            }
            if (repair && validTargets.size != entry.links.size) {
                clustersById[entry.clusterId]?.let { cur ->
                    clustersById[entry.clusterId] = cur.copy(relations = validTargets.distinct())
                    dirtyRepairIds.add(entry.clusterId)
                }
            }
        }

        if (repair && dirtyRepairIds.isNotEmpty()) {
            val repairedMap = dirtyRepairIds.mapNotNull { id -> clustersById[id]?.let { id to it } }.toMap()
            persistClusterUpdates(
                diaryDir = diaryDir,
                type = type,
                processedMessages = manifest.processedMessages,
                updatedClustersById = repairedMap,
                existingManifest = manifest,
                dirtyClusterIds = dirtyRepairIds
            )
        }

        val checkedFilesCount = manifest.entries.map { it.filePath }.distinct().size
        return@withDiaryDirLock IntegrityReport(
            checkedClusters = manifest.entries.size,
            checkedFiles = checkedFilesCount,
            brokenLinksFound = brokenLinks.distinct(),
            asymmetricLinksRepaired = asymmetricCount,
            missingFiles = missingFiles.distinct(),
            repaired = repair && dirtyRepairIds.isNotEmpty()
        )
    }

    fun listDiaryFiles(diaryDir: File, type: DiaryType): List<DiaryFileInfo> {
        if (!diaryDir.exists()) return emptyList()
        val manifest = loadManifest(diaryDir, type)
        val countsByPath = manifest.entries.groupingBy { it.filePath }.eachCount()

        val result = mutableListOf<DiaryFileInfo>()
        diaryDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("txt", ignoreCase = true) }
            .forEach { file ->
                val rel = relativePath(diaryDir, file)
                // Не дублируем legacy diary.txt, если есть memory_diary.txt
                if (rel == LEGACY_DIARY_FILE_NAME && singleDiaryFile(diaryDir).exists()) return@forEach
                result.add(
                    DiaryFileInfo(
                        relativePath = rel,
                        sizeBytes = file.length(),
                        clusterCount = countsByPath[rel] ?: 0,
                        isIndex = rel == MEMORY_INDEX_FILE_NAME || rel == LEGACY_DIARY_FILE_NAME
                    )
                )
            }

        return result.sortedWith(
            compareByDescending<DiaryFileInfo> { it.isIndex }
                .thenBy { it.relativePath }
        )
    }

    fun readRelativeTxtFile(diaryDir: File, relativePath: String): String {
        val file = resolveSafeFile(diaryDir, relativePath) ?: return ""
        return readFileTextLocked(file)
    }

    /**
     * Ручное сохранение отредактированного пользователем .txt-файла с синхронизацией реестра и индекса.
     */
    fun saveManualTxtFile(
        diaryDir: File,
        type: DiaryType,
        relativePath: String,
        newContent: String
    ): Result<DiaryManifestData> {
        val file = resolveSafeFile(diaryDir, relativePath)
            ?: return Result.failure(IllegalArgumentException("Некорректный путь к файлу: $relativePath"))

        return try {
            withDiaryDirLock(diaryDir) {
                val clean = newContent.trim()
                if (relativePath == MEMORY_INDEX_FILE_NAME) {
                    writeAtomicText(file, clean)
                    return@withDiaryDirLock Result.success(loadManifest(diaryDir, type))
                }

                if (clean.isEmpty()) {
                    deleteFileLocked(file)
                    val manifest = loadManifest(diaryDir, type)
                    val removedIds = manifest.entries
                        .filter { it.filePath == relativePath }
                        .map { it.clusterId }
                        .toSet()
                    val remainingEntries = manifest.entries.filterNot { it.filePath == relativePath }
                    val updatedManifest = manifest.copy(
                        updatedAtIso = DiaryCodec.todayIso(),
                        entries = remainingEntries
                    )
                    indexer.writeAllIndexArtifacts(
                        diaryDir = diaryDir,
                        type = type,
                        manifest = updatedManifest,
                        changedClusters = emptyList(),
                        dirtyClusterIds = removedIds,
                        forceFullBm25 = removedIds.isEmpty()
                    )
                    return@withDiaryDirLock Result.success(updatedManifest)
                }

                val parsedDoc = DiaryCodec.parseDocument(clean, type)
                val currentManifest = loadManifest(diaryDir, type)
                val editedClusters = parsedDoc.clusters.associate { c ->
                    c.id to c.copy(shardFileName = relativePath, updatedAtMillis = System.currentTimeMillis())
                }
                val cleanedOld = currentManifest.copy(
                    entries = currentManifest.entries.filterNot { it.filePath == relativePath && it.clusterId !in editedClusters }
                )
                val (nextManifest, _) = persistClusterUpdates(
                    diaryDir = diaryDir,
                    type = type,
                    processedMessages = maxOf(currentManifest.processedMessages, parsedDoc.processedMessages),
                    updatedClustersById = editedClusters,
                    existingManifest = cleanedOld,
                    dirtyClusterIds = editedClusters.keys
                )
                Result.success(nextManifest)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun buildExportBundle(diaryDir: File, type: DiaryType): String {
        val files = listDiaryFiles(diaryDir, type)
        if (files.isEmpty()) return ""
        return buildString {
            appendLine("=== AI DIARY EXPORT (${type.title}) · ${DiaryCodec.todayIso()} ===")
            appendLine()
            files.forEach { info ->
                appendLine("=== FILE: ${info.relativePath} (${info.sizeBytes} bytes, ${info.clusterCount} clusters) ===")
                appendLine(readRelativeTxtFile(diaryDir, info.relativePath).trim())
                appendLine()
            }
        }.trim()
    }

    fun appendFallbackTailLog(diaryDir: File, rawLlmOutput: String, reason: String) {
        val logFile = fallbackLogFile(diaryDir)
        val lock = lockFor(logFile)
        lock.withLock {
            logFile.parentFile?.mkdirs()
            val prev = if (logFile.exists()) logFile.readText(Charsets.UTF_8) else ""
            val entry = "[${DiaryCodec.todayIso()} @ ${System.currentTimeMillis()}] $reason\n${rawLlmOutput.take(600)}\n---"
            val combined = listOf(prev.trim(), entry).filter { it.isNotEmpty() }.joinToString("\n\n")
            // Храним компактный хвост последних записей
            val bounded = if (combined.length > 16_000) combined.takeLast(16_000) else combined
            logFile.writeText(bounded, Charsets.UTF_8)
        }
    }

    fun clearDiary(diaryDir: File) = dirLockFor(diaryDir).withLock {
        if (!diaryDir.exists()) return@withLock
        diaryDir.walkBottomUp()
            .filter { it.isFile }
            .forEach { deleteFileLocked(it) }
        runCatching { diaryDir.deleteRecursively() }
    }

    fun buildManifestEntry(cluster: DiaryCluster, filePath: String): ManifestClusterEntry {
        val tags = cluster.keywords.ifEmpty { DiaryCodec.extractKeywords(cluster.title, cluster.lines) }.take(6)
        val entities = cluster.entities
            .ifEmpty { DiaryCodec.extractEntities(cluster.title, cluster.lines) }
            .distinct()
            .take(10)
        val aliases = cluster.aliases
            .ifEmpty { tags }
            .distinct()
            .take(8)
        return ManifestClusterEntry(
            clusterId = cluster.id,
            filePath = filePath,
            topic = cluster.domainTag.ifBlank { DiaryCodec.inferDomain(cluster.title) },
            title = cluster.title,
            tags = tags,
            links = cluster.relations.filter { it != cluster.id }.distinct(),
            approxTokens = TokenEstimator.estimateTokens(DiaryCodec.serializeClusterBlock(cluster)),
            tier = cluster.tier,
            updatedAtMillis = cluster.updatedAtMillis,
            updatedAtIso = if (cluster.updatedAtMillis > 0L) {
                java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                    .format(java.util.Date(cluster.updatedAtMillis))
            } else {
                DiaryCodec.todayIso()
            },
            factCount = cluster.lines.size,
            entities = entities,
            aliases = aliases
        )
    }

    private fun defaultPathForCluster(
        diaryDir: File,
        type: DiaryType,
        cluster: DiaryCluster,
        existingByPath: Map<String, List<ManifestClusterEntry>>
    ): String {
        if (isSingleFileMode(type)) return MEMORY_DIARY_FILE_NAME
        if (cluster.shardFileName != null) return cluster.shardFileName
        return "$SHARDS_DIR_NAME/shard_001.txt"
    }

    private fun locateExistingClusterFile(diaryDir: File, cluster: DiaryCluster): File? {
        cluster.shardFileName?.let { rel ->
            resolveSafeFile(diaryDir, rel)?.takeIf { it.exists() }?.let { return it }
        }
        diaryDir.walkTopDown()
            .filter { file ->
                if (!file.isFile || !file.extension.equals("txt", ignoreCase = true)) return@filter false
                val rel = runCatching { file.relativeTo(diaryDir).invariantSeparatorsPath }.getOrDefault("")
                !rel.startsWith("$LOGS_DIR_NAME/")
            }
            .forEach { file ->
                if (readFileTextLocked(file).contains("[${cluster.id}]")) return file
            }
        return null
    }

    internal fun resolveSafeFile(diaryDir: File, relativePath: String): File? {
        val clean = relativePath.trim().replace('\\', '/')
        if (clean.isEmpty() || clean.contains('\u0000') || clean.startsWith("/") || clean.contains("..")) return null
        val dirCanonical = runCatching { diaryDir.canonicalFile }.getOrElse { diaryDir.absoluteFile }
        val candidate = File(dirCanonical, clean)
        val candCanonical = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        val dirPath = dirCanonical.path
        val dirPrefix = if (dirPath.endsWith(File.separator)) dirPath else dirPath + File.separator
        return if (candCanonical.path == dirPath || candCanonical.path.startsWith(dirPrefix)) {
            candCanonical
        } else {
            null
        }
    }

    private fun relativePath(root: File, file: File): String {
        val rootPath = runCatching { root.canonicalFile }.getOrElse { root.absoluteFile }
        val filePath = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile }
        return filePath.relativeTo(rootPath).invariantSeparatorsPath
    }

    companion object {
        const val MANIFEST_FILE_NAME = "manifest.json"
        const val TSV_INDEX_FILE_NAME = "memory_index.tsv"
        const val MEMORY_INDEX_FILE_NAME = "memory_index.txt"
        const val MEMORY_DIARY_FILE_NAME = "memory_diary.txt"
        const val LEGACY_DIARY_FILE_NAME = "diary.txt"
        const val BM25_INDEX_FILE_NAME = "index.json"
        const val TOPICS_DIR_NAME = "topics"
        const val SHARDS_DIR_NAME = "shards"
        const val ARCHIVE_DIR_NAME = "archive"
        const val LOGS_DIR_NAME = "logs"
        const val FALLBACK_LOG_FILE_NAME = "fallback_tail.log"

        private const val DEFAULT_SHARD_MAX_BYTES = 14_000
        private const val DEFAULT_SHARD_MAX_TOKENS = 1_500
        private const val DEFAULT_SHARD_MAX_CLUSTERS = 4
        private const val HOT_ACTIVE_CLUSTER_CAP = 18
        private const val DEFAULT_MEMORY_READ_BUDGET_TOKENS = 1_050
    }
}

internal fun writeAtomicTextFile(file: File, content: String) {
    file.parentFile?.mkdirs()
    val tmpFile = File(file.parentFile, "${file.name}.tmp.${UUID.randomUUID()}")
    try {
        FileOutputStream(tmpFile).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        if (!tmpFile.renameTo(file)) {
            DiagnosticsLogStore.warn(
                "ClusterStorage",
                "Атомарное переименование ${tmpFile.name} -> ${file.name} не удалось; используется резервное копирование"
            )
            tmpFile.copyTo(file, overwrite = true)
            tmpFile.delete()
        }
    } finally {
        if (tmpFile.exists()) {
            tmpFile.delete()
        }
    }
}
