package com.example

import java.io.File

/**
 * Применяет строгий JSON-контракт `MemoryOpsPayload` к многофайловому хранилищу кластеров:
 * - политика по режимам дневника (FAST..SMART_UNLIMITED, DETAILED)
 * - фильтрация по `confidence`, `importance` и защита от выдумок (анти-дрейф по лексическим основам)
 * - дедупликация перед `NEW -> MERGE` по всему индексу независимо от файла
 * - двусторонние межфайловые `LINK`, `MERGE`, `REPLACE`, `SKIP`
 */
class MemoryPatchApplier(
    private val storageManager: ClusterStorageManager
) {

    data class ApplyOutcome(
        val manifest: DiaryManifestData,
        val report: DiaryConsolidationReport,
        val touchedFiles: List<String>,
        val dirtyClusterIds: Set<String> = emptySet()
    )

    fun confidenceThresholdFor(mode: DiaryType): Double = when (mode) {
        DiaryType.FAST -> 0.72
        DiaryType.SMART_FAST -> 0.68
        DiaryType.SMART, DiaryType.SMART_EXTENDED -> 0.58
        DiaryType.SMART_ULTRA_WIDE, DiaryType.SMART_DETAILED, DiaryType.SMART_UNLIMITED -> 0.54
        DiaryType.DETAILED -> 0.0 // фильтрация отключена
    }

    fun apply(
        diaryDir: File,
        mode: DiaryType,
        payload: MemoryOpsPayload,
        recentMessages: List<ChatMessage>,
        messagesDelta: Int,
        promptEstimatedTokens: Int = 0,
        usedRetry: Boolean = false
    ): ApplyOutcome {
        val currentManifest = storageManager.loadManifest(diaryDir, mode)
        val workingClusters = LinkedHashMap<String, DiaryCluster>()
        val manifestEntries = currentManifest.entries.associateBy { it.clusterId }.toMutableMap()
        val dirtyClusterIds = linkedSetOf<String>()

        fun getOrLoadCluster(id: String): DiaryCluster? {
            workingClusters[id]?.let { return it }
            val loaded = storageManager.readClusterById(diaryDir, mode, currentManifest, id)
                ?: manifestEntries[id]?.let { entry ->
                    DiaryCluster(
                        id = entry.clusterId,
                        title = entry.title,
                        domainTag = entry.topic,
                        relations = entry.links,
                        lines = emptyList(),
                        keywords = entry.tags,
                        shardFileName = entry.filePath,
                        tier = entry.tier,
                        updatedAtMillis = entry.updatedAtMillis
                    )
                }
            if (loaded != null) workingClusters[id] = loaded
            return loaded
        }

        val recentCorpus = recentMessages
            .filter { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }
            .joinToString("\n") { msg ->
                val filesPrefix = if (msg.attachmentNames.isNotEmpty()) {
                    msg.attachmentNames.joinToString(" ") + " "
                } else {
                    ""
                }
                filesPrefix + msg.text
            }
        val explicitDetailRequest = hasExplicitSaveRequest(recentCorpus)
        val corpusStems = extractStems(recentCorpus)

        val confThreshold = confidenceThresholdFor(mode)
        val dateStamp = DiaryCodec.monthIso()

        var mergeCount = 0
        var newCount = 0
        var linkCount = 0
        var replaceCount = 0
        var skipCount = 0
        var dedupNewToMergeCount = 0
        var droppedConfidenceCount = 0
        var droppedImportanceCount = 0

        var nextNumericId = (manifestEntries.keys.mapNotNull {
            it.removePrefix("C").toIntOrNull()
        }.maxOrNull() ?: 0) + 1

        fun registerEntryInWorkingManifest(cluster: DiaryCluster, filePath: String) {
            val existingEntry = manifestEntries[cluster.id]
            val built = storageManager.buildManifestEntry(cluster, filePath)
            manifestEntries[cluster.id] = built.copy(
                tier = existingEntry?.tier ?: cluster.tier
            )
        }

        fun applyBidirectionalLinks(sourceId: String, targets: List<String>): Int {
            var applied = 0
            val source = getOrLoadCluster(sourceId) ?: return 0
            val addedToSource = mutableListOf<String>()

            targets.filter { it != sourceId && it in manifestEntries }.distinct().forEach { targetId ->
                val target = getOrLoadCluster(targetId) ?: return@forEach
                val sourceNeeds = targetId !in source.relations
                val targetNeeds = sourceId !in target.relations

                if (sourceNeeds) addedToSource.add(targetId)
                if (targetNeeds) {
                    val updatedTarget = target.copy(
                        relations = (target.relations + sourceId).distinct(),
                        updatedAtMillis = System.currentTimeMillis()
                    )
                    workingClusters[targetId] = updatedTarget
                    val targetPath = updatedTarget.shardFileName ?: manifestEntries[targetId]?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                    registerEntryInWorkingManifest(updatedTarget, targetPath)
                    dirtyClusterIds.add(targetId)
                }
                if (sourceNeeds || targetNeeds) applied++
            }

            if (addedToSource.isNotEmpty()) {
                val updatedSource = source.copy(
                    relations = (source.relations + addedToSource).distinct(),
                    updatedAtMillis = System.currentTimeMillis()
                )
                workingClusters[sourceId] = updatedSource
                val srcPath = updatedSource.shardFileName ?: manifestEntries[sourceId]?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                registerEntryInWorkingManifest(updatedSource, srcPath)
                dirtyClusterIds.add(sourceId)
            }
            return applied
        }

        for (rawOp in payload.ops) {
            // 1. Обработка SKIP (в режиме DETAILED не отбрасываем содержательные сообщения)
            if (rawOp.op == MemoryOpType.SKIP) {
                if (mode == DiaryType.DETAILED && rawOp.facts.isNotEmpty()) {
                    // В режиме Подробная отключаем SKIP при наличии фактов -> записываем как MERGE
                } else {
                    skipCount++
                    continue
                }
            }

            // 2. Фильтрация по confidence (кроме DETAILED)
            if (mode != DiaryType.DETAILED && rawOp.confidence < confThreshold) {
                droppedConfidenceCount++
                continue
            }

            // 3. Фильтрация по importance согласно правилам режима дневника
            val importanceOk = when (mode) {
                DiaryType.FAST, DiaryType.SMART_FAST -> rawOp.importance != FactImportance.LOW
                DiaryType.SMART, DiaryType.SMART_EXTENDED ->
                    rawOp.importance != FactImportance.LOW || explicitDetailRequest || rawOp.op == MemoryOpType.LINK
                DiaryType.SMART_ULTRA_WIDE, DiaryType.SMART_DETAILED, DiaryType.SMART_UNLIMITED -> true
                DiaryType.DETAILED -> true
            }
            if (!importanceOk) {
                droppedImportanceCount++
                continue
            }

            // 4. Анти-дрейф: проверка, что факты опираются на свежий диалог (для NEW/MERGE/REPLACE)
            val effectiveOp = if (rawOp.op == MemoryOpType.SKIP && mode == DiaryType.DETAILED) {
                rawOp.copy(op = MemoryOpType.MERGE)
            } else {
                rawOp
            }

            val isFactOp = effectiveOp.op == MemoryOpType.NEW ||
                effectiveOp.op == MemoryOpType.MERGE ||
                effectiveOp.op == MemoryOpType.REPLACE

            val groundedFacts = if (isFactOp && corpusStems.isNotEmpty() && mode != DiaryType.DETAILED) {
                effectiveOp.facts.filter { fact -> isFactGroundedInDialog(fact, corpusStems, effectiveOp.confidence) }
            } else {
                effectiveOp.facts
            }

            if (isFactOp && groundedFacts.isEmpty() && effectiveOp.links.isEmpty()) {
                if (effectiveOp.facts.isNotEmpty()) {
                    droppedConfidenceCount++
                }
                continue
            }

            when (effectiveOp.op) {
                MemoryOpType.SKIP -> skipCount++

                MemoryOpType.LINK -> {
                    val sourceId = effectiveOp.clusterId
                    if (sourceId != null && sourceId in manifestEntries) {
                        val linked = applyBidirectionalLinks(sourceId, effectiveOp.links)
                        if (linked > 0) linkCount++
                    }
                }

                MemoryOpType.REPLACE -> {
                    val targetId = resolveTargetClusterId(effectiveOp, manifestEntries.values)
                    if (targetId != null) {
                        val existing = getOrLoadCluster(targetId)
                        if (existing != null) {
                            val updated = applyReplaceToCluster(
                                cluster = existing,
                                replaceTarget = effectiveOp.replaceTarget,
                                newFacts = groundedFacts,
                                newEntities = effectiveOp.entities,
                                newAliases = effectiveOp.aliases,
                                datePeriod = effectiveOp.datePeriod ?: dateStamp,
                                importance = effectiveOp.importance,
                                mode = mode,
                                links = effectiveOp.links
                            )
                            workingClusters[targetId] = updated
                            val path = updated.shardFileName ?: manifestEntries[targetId]?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                            registerEntryInWorkingManifest(updated, path)
                            dirtyClusterIds.add(targetId)
                            replaceCount++
                            if (effectiveOp.links.isNotEmpty()) {
                                if (applyBidirectionalLinks(targetId, effectiveOp.links) > 0) linkCount++
                            }
                        }
                    }
                }

                MemoryOpType.MERGE -> {
                    val targetId = resolveTargetClusterId(effectiveOp, manifestEntries.values)
                    if (targetId != null) {
                        val existing = getOrLoadCluster(targetId)
                        if (existing != null) {
                            val updated = applyMergeToCluster(
                                cluster = existing,
                                newFacts = groundedFacts,
                                newTags = effectiveOp.tags,
                                newEntities = effectiveOp.entities,
                                newAliases = effectiveOp.aliases,
                                datePeriod = effectiveOp.datePeriod ?: dateStamp,
                                importance = effectiveOp.importance,
                                mode = mode,
                                links = effectiveOp.links
                            )
                            workingClusters[targetId] = updated
                            val path = updated.shardFileName ?: manifestEntries[targetId]?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                            registerEntryInWorkingManifest(updated, path)
                            dirtyClusterIds.add(targetId)
                            mergeCount++
                            if (effectiveOp.links.isNotEmpty()) {
                                if (applyBidirectionalLinks(targetId, effectiveOp.links) > 0) linkCount++
                            }
                        }
                    } else if (groundedFacts.isNotEmpty() &&
                        !((mode == DiaryType.FAST || mode == DiaryType.SMART_FAST) && manifestEntries.size >= FAST_MODE_MAX_CLUSTERS)
                    ) {
                        // Если MERGE ссылался на несуществующий кластер — создаём новый через общую логику дедупликации
                        val newCluster = createNewCluster(
                            nextNumericId = nextNumericId++,
                            op = effectiveOp,
                            facts = groundedFacts,
                            datePeriod = effectiveOp.datePeriod ?: dateStamp,
                            mode = mode,
                            diaryDir = diaryDir,
                            currentEntries = manifestEntries.values.toList(),
                            processedMessages = currentManifest.processedMessages
                        )
                        workingClusters[newCluster.id] = newCluster
                        registerEntryInWorkingManifest(
                            newCluster,
                            newCluster.shardFileName ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                        )
                        dirtyClusterIds.add(newCluster.id)
                        newCount++
                        if (effectiveOp.links.isNotEmpty()) {
                            if (applyBidirectionalLinks(newCluster.id, effectiveOp.links) > 0) linkCount++
                        }
                    }
                }

                MemoryOpType.NEW -> {
                    // Проверяем схожесть со ВСЕМИ существующими кластерами по индексу (независимо от файла!)
                    val duplicateClusterId = findSimilarClusterInIndex(effectiveOp, manifestEntries.values)
                    val fastCapReached = (mode == DiaryType.FAST || mode == DiaryType.SMART_FAST) &&
                        manifestEntries.size >= FAST_MODE_MAX_CLUSTERS

                    val resolvedMergeId = duplicateClusterId ?: if (fastCapReached) {
                        manifestEntries.values.maxByOrNull { it.updatedAtMillis }?.clusterId
                    } else null

                    if (resolvedMergeId != null) {
                        val existing = getOrLoadCluster(resolvedMergeId)
                        if (existing != null) {
                            val updated = applyMergeToCluster(
                                cluster = existing,
                                newFacts = groundedFacts,
                                newTags = effectiveOp.tags,
                                newEntities = effectiveOp.entities,
                                newAliases = effectiveOp.aliases,
                                datePeriod = effectiveOp.datePeriod ?: dateStamp,
                                importance = effectiveOp.importance,
                                mode = mode,
                                links = effectiveOp.links
                            )
                            workingClusters[resolvedMergeId] = updated
                            val path = updated.shardFileName ?: manifestEntries[resolvedMergeId]?.filePath ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                            registerEntryInWorkingManifest(updated, path)
                            dirtyClusterIds.add(resolvedMergeId)
                            mergeCount++
                            dedupNewToMergeCount++
                            if (effectiveOp.links.isNotEmpty()) {
                                if (applyBidirectionalLinks(resolvedMergeId, effectiveOp.links) > 0) linkCount++
                            }
                        }
                    } else if (groundedFacts.isNotEmpty()) {
                        val newCluster = createNewCluster(
                            nextNumericId = nextNumericId++,
                            op = effectiveOp,
                            facts = groundedFacts,
                            datePeriod = effectiveOp.datePeriod ?: dateStamp,
                            mode = mode,
                            diaryDir = diaryDir,
                            currentEntries = manifestEntries.values.toList(),
                            processedMessages = currentManifest.processedMessages
                        )
                        workingClusters[newCluster.id] = newCluster
                        registerEntryInWorkingManifest(
                            newCluster,
                            newCluster.shardFileName ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                        )
                        dirtyClusterIds.add(newCluster.id)
                        newCount++
                        if (effectiveOp.links.isNotEmpty()) {
                            if (applyBidirectionalLinks(newCluster.id, effectiveOp.links) > 0) linkCount++
                        }
                    }
                }
            }
        }

        // Режим «Подробная»: если все операции оказались пустыми/пропущенными, гарантируем хронологическую запись
        if (mode == DiaryType.DETAILED && dirtyClusterIds.isEmpty()) {
            val validRecent = recentMessages
                .filter {
                    (it.sender == Sender.USER || it.sender == Sender.ASSISTANT) &&
                        (it.text.isNotBlank() || it.attachmentNames.isNotEmpty())
                }
                .takeLast(DiaryStorage.MAX_CONTEXT_MESSAGES)
            if (validRecent.isNotEmpty()) {
                val digestFacts = validRecent.map { msg ->
                    val role = if (msg.sender == Sender.USER) "U" else "A"
                    val filesPart = if (msg.attachmentNames.isNotEmpty()) {
                        "[Файлы: ${msg.attachmentNames.joinToString(", ")}] "
                    } else ""
                    "[$role $dateStamp] $filesPart${msg.text.replace('\n', ' ').trim().take(200)}"
                }
                val chronoEntry = manifestEntries.values.firstOrNull {
                    it.topic.equals("хронология", ignoreCase = true) || it.title.contains("Хронология", ignoreCase = true)
                }
                if (chronoEntry != null) {
                    val existing = getOrLoadCluster(chronoEntry.clusterId)
                    if (existing != null) {
                        val updated = applyMergeToCluster(
                            cluster = existing,
                            newFacts = digestFacts,
                            newTags = listOf("хронология"),
                            datePeriod = dateStamp,
                            importance = FactImportance.MEDIUM,
                            mode = mode
                        )
                        workingClusters[existing.id] = updated
                        registerEntryInWorkingManifest(updated, existing.shardFileName ?: chronoEntry.filePath)
                        dirtyClusterIds.add(existing.id)
                        mergeCount++
                    }
                } else {
                    val created = createNewCluster(
                        nextNumericId = nextNumericId++,
                        op = MemoryOp(
                            op = MemoryOpType.NEW,
                            title = "Хронология реплик",
                            topic = "хронология",
                            tags = listOf("хронология"),
                            facts = digestFacts,
                            importance = FactImportance.MEDIUM,
                            confidence = 1.0
                        ),
                        facts = digestFacts,
                        datePeriod = dateStamp,
                        mode = mode,
                        diaryDir = diaryDir,
                        currentEntries = manifestEntries.values.toList(),
                        processedMessages = currentManifest.processedMessages
                    )
                    workingClusters[created.id] = created
                    registerEntryInWorkingManifest(
                        created,
                        created.shardFileName ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                    )
                    dirtyClusterIds.add(created.id)
                    newCount++
                }
            }
        }

        val nextProcessedMessages = currentManifest.processedMessages + messagesDelta
        val baseManifestWithProcessed = currentManifest.copy(
            mode = mode,
            processedMessages = nextProcessedMessages,
            entries = manifestEntries.values.toList()
        )

        val (savedManifest, touchedFiles) = storageManager.persistClusterUpdates(
            diaryDir = diaryDir,
            type = mode,
            processedMessages = nextProcessedMessages,
            updatedClustersById = workingClusters,
            existingManifest = baseManifestWithProcessed,
            dirtyClusterIds = dirtyClusterIds
        )

        val report = DiaryConsolidationReport(
            mergeCount = mergeCount,
            newCount = newCount,
            linkCount = linkCount,
            replaceCount = replaceCount,
            skipCount = skipCount,
            deduplicatedNewToMergeCount = dedupNewToMergeCount,
            droppedByConfidenceCount = droppedConfidenceCount,
            droppedByImportanceCount = droppedImportanceCount,
            touchedFilesCount = touchedFiles.size,
            touchedFilePaths = touchedFiles,
            promptEstimatedTokens = promptEstimatedTokens,
            usedRetry = usedRetry,
            fallbackLogged = false,
            timestampMillis = System.currentTimeMillis()
        )

        return ApplyOutcome(
            manifest = savedManifest,
            report = report,
            touchedFiles = touchedFiles,
            dirtyClusterIds = dirtyClusterIds.toSet()
        )
    }

    /**
     * Поиск схожего кластера среди ВСЕХ записей индекса (во всех .txt-файлах) для дедупликации `NEW -> MERGE`.
     */
    internal fun findSimilarClusterInIndex(
        op: MemoryOp,
        entries: Collection<ManifestClusterEntry>
    ): String? {
        if (entries.isEmpty()) return null
        val opTitleNorm = op.title.orEmpty().trim().lowercase()
        val opTopicNorm = op.topic.orEmpty().trim().lowercase()
        val opStems = extractStems(listOfNotNull(op.title, op.topic).joinToString(" ") + " " + op.tags.joinToString(" "))

        var bestMatchId: String? = null
        var bestScore = 0.0

        for (entry in entries) {
            val eTitleNorm = entry.title.trim().lowercase()
            val eTopicNorm = entry.topic.trim().lowercase()

            if (opTitleNorm.isNotEmpty() && eTitleNorm == opTitleNorm) {
                return entry.clusterId
            }
            if (opTopicNorm.isNotEmpty() &&
                !opTopicNorm.equals("general", ignoreCase = true) &&
                !opTopicNorm.equals("общее", ignoreCase = true) &&
                eTopicNorm == opTopicNorm
            ) {
                val entryTitleStems = extractStems(entry.title)
                val opTitleStems = extractStems(op.title.orEmpty())
                if (opTitleStems.isEmpty() || stemOverlap(opTitleStems, entryTitleStems) >= 0.4) {
                    return entry.clusterId
                }
            }

            if (opStems.isNotEmpty()) {
                val entryStems = extractStems(entry.title + " " + entry.topic + " " + entry.tags.joinToString(" "))
                val score = stemOverlap(opStems, entryStems)
                if (score >= 0.55 && score > bestScore) {
                    bestScore = score
                    bestMatchId = entry.clusterId
                }
            }
        }
        return bestMatchId
    }

    private fun resolveTargetClusterId(
        op: MemoryOp,
        entries: Collection<ManifestClusterEntry>
    ): String? {
        op.clusterId?.let { explicit ->
            if (entries.any { it.clusterId.equals(explicit, ignoreCase = true) }) {
                return entries.first { it.clusterId.equals(explicit, ignoreCase = true) }.clusterId
            }
        }
        return findSimilarClusterInIndex(op, entries)
    }

    private fun createNewCluster(
        nextNumericId: Int,
        op: MemoryOp,
        facts: List<String>,
        datePeriod: String,
        mode: DiaryType,
        diaryDir: File,
        currentEntries: List<ManifestClusterEntry>,
        processedMessages: Int
    ): DiaryCluster {
        val newId = String.format(java.util.Locale.US, "C%02d", nextNumericId)
        val cleanTitle = op.title?.takeIf { it.isNotBlank() } ?: "Заметки $newId"
        val cleanTopic = op.topic?.takeIf { it.isNotBlank() } ?: DiaryCodec.inferDomain(cleanTitle)
        val formattedLines = facts
            .map { formatAtomicFact(it, cleanTitle, mode, op.importance, datePeriod, op.links) }
            .distinct()
        val keywords = (op.tags + DiaryCodec.extractKeywords(cleanTitle, formattedLines))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)
        val entities = (op.entities + DiaryCodec.extractEntities(cleanTitle, formattedLines))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(10)
        val aliases = (op.aliases + keywords)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val summaryLines = DiaryCodec.buildSummaryLines(formattedLines)

        val snapshotManifest = DiaryManifestData(
            mode = mode,
            processedMessages = processedMessages,
            entries = currentEntries
        )
        val chosenFile = storageManager.chooseTargetFilePath(
            diaryDir = diaryDir,
            type = mode,
            topic = cleanTopic,
            requestedShard = op.targetShard,
            existingManifest = snapshotManifest
        )
        return DiaryCluster(
            id = newId,
            title = cleanTitle,
            domainTag = cleanTopic,
            relations = op.links.filter { it != newId }.distinct(),
            lines = formattedLines,
            keywords = keywords,
            shardFileName = chosenFile,
            tier = ClusterTier.HOT,
            updatedAtMillis = System.currentTimeMillis(),
            summaryLines = summaryLines,
            entities = entities,
            aliases = aliases
        )
    }

    private fun applyMergeToCluster(
        cluster: DiaryCluster,
        newFacts: List<String>,
        newTags: List<String>,
        newEntities: List<String> = emptyList(),
        newAliases: List<String> = emptyList(),
        datePeriod: String,
        importance: FactImportance,
        mode: DiaryType,
        links: List<String> = emptyList()
    ): DiaryCluster {
        val result = cluster.lines.map { if (it.startsWith("- ")) it else "- $it" }.toMutableList()
        val mergedLinks = (cluster.relations + links).filter { it != cluster.id }.distinct()
        for (rawFact in newFacts) {
            val formatted = formatAtomicFact(rawFact, cluster.title, mode, importance, datePeriod, mergedLinks)
            val factStems = extractStems(rawFact)
            val incomingKey = extractFactAttributeKey(rawFact)
            val matchIdx = result.indexOfFirst { line ->
                val existingKey = extractFactAttributeKey(line)
                val sameKey = incomingKey != null && existingKey != null && existingKey.equals(incomingKey, ignoreCase = true)
                sameKey || stemOverlap(factStems, extractStems(line)) >= 0.65
            }
            if (matchIdx >= 0) {
                val old = result[matchIdx]
                if (!old.equals(formatted, ignoreCase = true)) {
                    val prevSnippet = compactPrevSnippet(old)
                    result[matchIdx] = if (mode == DiaryType.FAST || mode == DiaryType.SMART_FAST) {
                        formatted
                    } else if (prevSnippet.isNotEmpty() && !formatted.contains("[prev:", ignoreCase = true)) {
                        "$formatted [prev: $prevSnippet]"
                    } else {
                        formatted
                    }
                }
            } else {
                result.add(formatted)
            }
        }

        val cappedLines = when (mode) {
            DiaryType.FAST -> result.takeLast(14)
            DiaryType.SMART_FAST -> {
                val high = result.filter { it.contains("[W:HIGH]") }
                val other = result.filterNot { it.contains("[W:HIGH]") }
                val allowedOther = (12 - high.size).coerceIn(0, 6)
                (high.takeLast(12) + other.takeLast(allowedOther)).take(12)
            }
            else -> result
        }
        val mergedKeywords = (cluster.keywords + newTags + DiaryCodec.extractKeywords(cluster.title, cappedLines))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(6)
        val mergedEntities = (cluster.entities + newEntities + DiaryCodec.extractEntities(cluster.title, cappedLines))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(10)
        val mergedAliases = (cluster.aliases + newAliases + mergedKeywords)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val updatedSummary = DiaryCodec.buildSummaryLines(cappedLines)

        return cluster.copy(
            lines = cappedLines,
            keywords = mergedKeywords,
            relations = mergedLinks,
            summaryLines = updatedSummary,
            entities = mergedEntities,
            aliases = mergedAliases,
            updatedAtMillis = System.currentTimeMillis()
        )
    }

    private fun applyReplaceToCluster(
        cluster: DiaryCluster,
        replaceTarget: String?,
        newFacts: List<String>,
        newEntities: List<String> = emptyList(),
        newAliases: List<String> = emptyList(),
        datePeriod: String,
        importance: FactImportance,
        mode: DiaryType,
        links: List<String> = emptyList()
    ): DiaryCluster {
        val result = cluster.lines.map { if (it.startsWith("- ")) it else "- $it" }.toMutableList()
        val targetStems = extractStems(replaceTarget.orEmpty())
        val mergedLinks = (cluster.relations + links).filter { it != cluster.id }.distinct()

        for (rawFact in newFacts) {
            val formatted = formatAtomicFact(rawFact, cluster.title, mode, importance, datePeriod, mergedLinks)
            val factStems = extractStems(rawFact)
            val incomingKey = extractFactAttributeKey(rawFact)
            val matchIdx = result.indexOfFirst { line ->
                val lineStems = extractStems(line)
                val existingKey = extractFactAttributeKey(line)
                (targetStems.isNotEmpty() && stemOverlap(targetStems, lineStems) >= 0.45) ||
                    (incomingKey != null && existingKey != null && existingKey.equals(incomingKey, ignoreCase = true)) ||
                    stemOverlap(factStems, lineStems) >= 0.50
            }
            if (matchIdx >= 0) {
                val old = result[matchIdx]
                val prevSnippet = compactPrevSnippet(old)
                result[matchIdx] = if (prevSnippet.isNotEmpty() && mode != DiaryType.FAST && !formatted.contains("[prev:", ignoreCase = true)) {
                    "$formatted [prev: $prevSnippet]"
                } else {
                    formatted
                }
            } else {
                result.add(formatted)
            }
        }

        val mergedKeywords = DiaryCodec.extractKeywords(cluster.title, result)
        val mergedEntities = (cluster.entities + newEntities + DiaryCodec.extractEntities(cluster.title, result))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(10)
        val mergedAliases = (cluster.aliases + newAliases + mergedKeywords)
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val updatedSummary = DiaryCodec.buildSummaryLines(result)

        return cluster.copy(
            lines = result,
            keywords = mergedKeywords,
            relations = mergedLinks,
            summaryLines = updatedSummary,
            entities = mergedEntities,
            aliases = mergedAliases,
            updatedAtMillis = System.currentTimeMillis()
        )
    }

    /**
     * Атомарное сжатие факта в канонический вид:
     * `[сущность | атрибут: значение | период/дата | связи]`
     * (без потери исходного значения и без дублирования дат/связей).
     */
    private fun formatAtomicFact(
        rawFact: String,
        defaultEntity: String,
        mode: DiaryType,
        importance: FactImportance,
        datePeriod: String,
        links: List<String>
    ): String {
        val clean = rawFact.trim().removePrefix("- ").trim()
        if (clean.isEmpty()) return "- "
        val alreadyAtomic = clean.startsWith("[") && clean.contains("|") && clean.contains("]")
        val linkPart = links.take(3).joinToString(",")

        val canonicalBody = if (alreadyAtomic) {
            clean
        } else if (clean.contains(":") && mode != DiaryType.FAST) {
            val attr = clean.substringBefore(":").trim().take(36)
            val value = clean.substringAfter(":").trim()
            val entity = defaultEntity.trim().take(32).ifEmpty { "Факт" }
            val parts = mutableListOf(entity, "$attr: $value", datePeriod)
            if (linkPart.isNotEmpty()) parts.add("связи:$linkPart")
            "[${parts.joinToString(" | ")}]"
        } else {
            clean
        }

        return when (mode) {
            DiaryType.FAST -> "- ${clean.take(120)}"
            DiaryType.SMART_FAST -> {
                val cleanNoWeight = canonicalBody.removePrefix("[W:HIGH]").removePrefix("[W:LOW]").removePrefix("[W:MED]").trim()
                val tag = if (importance == FactImportance.HIGH) "[W:HIGH]" else "[W:MED]"
                "- $tag ${cleanNoWeight.take(150)}"
            }
            DiaryType.SMART, DiaryType.SMART_EXTENDED -> {
                if (importance == FactImportance.LOW) {
                    "- [T] ${clean.take(90)}"
                } else if (alreadyAtomic || canonicalBody.startsWith("[")) {
                    "- ${canonicalBody.take(220)}"
                } else if (importance == FactImportance.HIGH && !DATE_SUFFIX_REGEX.containsMatchIn(clean)) {
                    "- $clean (+$datePeriod)"
                } else {
                    "- ${clean.take(180)}"
                }
            }
            DiaryType.SMART_ULTRA_WIDE, DiaryType.SMART_DETAILED, DiaryType.SMART_UNLIMITED -> {
                when (importance) {
                    FactImportance.LOW -> "- [T: ${clean.take(72)}]"
                    FactImportance.MEDIUM -> "- ${canonicalBody.take(220)}"
                    FactImportance.HIGH -> if (canonicalBody.startsWith("[") || DATE_SUFFIX_REGEX.containsMatchIn(clean)) {
                        "- ${canonicalBody.take(240)}"
                    } else {
                        "- $clean (+$datePeriod)"
                    }
                }
            }
            DiaryType.DETAILED -> {
                if (canonicalBody.startsWith("[") || DATE_SUFFIX_REGEX.containsMatchIn(clean)) "- $canonicalBody" else "- $clean (+$datePeriod)"
            }
        }
    }

    private fun extractFactAttributeKey(line: String): String? {
        val clean = line.trim().removePrefix("- ").trim()
            .removePrefix("[W:HIGH]").removePrefix("[W:MED]").removePrefix("[W:LOW]")
            .removePrefix("[HIGH]").removePrefix("[MED]").removePrefix("[LOW]")
            .trim()
            .substringBefore("[prev:").trim()
        if (clean.startsWith("[") && clean.contains("|")) {
            val segments = clean.removePrefix("[").substringBefore("]").split("|").map { it.trim() }
            val attrSeg = segments.firstOrNull { it.contains(":") && !it.startsWith("связи:", ignoreCase = true) }
            if (attrSeg != null) {
                return attrSeg.substringBefore(":").trim().lowercase().takeIf { it.length >= 2 }
            }
        }
        return if (clean.contains(":")) {
            clean.substringBefore(":").trim().lowercase().takeIf { it.length in 2..40 && !it.startsWith("http") }
        } else {
            null
        }
    }

    private fun compactPrevSnippet(oldLine: String): String {
        val stripped = oldLine.trim()
            .removePrefix("- ")
            .removePrefix("[W:HIGH]").removePrefix("[W:MED]").removePrefix("[W:LOW]")
            .removePrefix("[HIGH]").removePrefix("[MED]").removePrefix("[LOW]")
            .substringBefore("[prev:")
            .trim()
            .removeSurrounding("[", "]")
            .trim()
        return stripped.take(64).trimEnd(',', ';', '|', ' ')
    }

    private fun isFactGroundedInDialog(
        fact: String,
        dialogStems: Set<String>,
        confidence: Double
    ): Boolean {
        val trimmed = fact.trim().lowercase()
        if (trimmed.isEmpty()) return false
        if (FORBIDDEN_TEMPLATE_ECHOES.any { trimmed.contains(it) }) return false
        if (confidence >= 0.92) return true
        val factStems = extractStems(trimmed)
        if (factStems.isEmpty()) return true
        return factStems.any { it in dialogStems }
    }

    private fun hasExplicitSaveRequest(text: String): Boolean {
        val low = text.lowercase()
        return low.contains("запомни") ||
            low.contains("сохрани в дневник") ||
            low.contains("запиши") ||
            low.contains("подробно")
    }

    private fun extractStems(text: String): Set<String> {
        return DiaryCodec.tokenize(text)
            .map { token -> if (token.length > 4) token.take(4) else token }
            .toSet()
    }

    private fun stemOverlap(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        return inter.toDouble() / minOf(a.size, b.size).toDouble()
    }

    companion object {
        private const val FAST_MODE_MAX_CLUSTERS = 8
        private val DATE_SUFFIX_REGEX = Regex("""\(\+20\d{2}(?:-\d{2})?(?:-\d{2})?\)""")
        private val FORBIDDEN_TEMPLATE_ECHOES = setOf(
            "новый или уточнённый факт",
            "название темы",
            "краткий факт без приветствий",
            "пример факта"
        )
    }
}
