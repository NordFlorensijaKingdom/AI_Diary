package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class PreparedMemoryBlock(
    val memoryText: String,
    val loadedClusterIds: List<String>,
    val loadedClusterCount: Int,
    val charCount: Int,
    val fromCache: Boolean,
    val prepTimeMs: Long,
    val searchTimeMs: Long = 0L
)

data class ConsolidationPromptData(
    val systemInstruction: String,
    val userPrompt: String,
    val estimatedTokens: Int
)

data class ConsolidationOutcome(
    val state: DiaryState,
    val report: DiaryConsolidationReport
)

private data class CachedMemoryBlock(
    val versionStamp: Long,
    val clusterIdsKey: String,
    val memoryText: String,
    val loadedClusterIds: List<String>
)

/**
 * Управляет всеми 8 типами иерархических многофайловых дневников для каждого чата:
 * filesDir/chats/<chatId>/diaries/<diaryType.id>/
 *   - manifest.json (реестр маршрутов кластеров: ID -> .txt-файл, связи, tier, токены)
 *   - memory_index.txt (компактный #IDX для быстрого планирования чтения/записи)
 *   - memory_diary.txt (единый файл для Быстрый / Умный быстрый)
 *   - topics/<topic_slug>.txt, shards/shard_NNN.txt, archive/cold_YYYY.txt (для старших режимов)
 *   - index.json (инвертированный индекс BM25)
 *   - last_report.json / logs/fallback_tail.log (отчёты и безопасный откат)
 */
class DiaryStorage(context: Context) {

    private val chatsRootDir: File = File(context.filesDir, CHATS_DIR_NAME)
    private val legacyDiaryFile: File = File(context.filesDir, DIARY_FILE_NAME)

    val storageManager = ClusterStorageManager()
    val patchApplier = MemoryPatchApplier(storageManager)

    // Кэш собранного блока памяти между ходами при неизменном наборе кластеров и версии дневника
    private val assembledMemoryCache = object : LinkedHashMap<String, CachedMemoryBlock>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMemoryBlock>?): Boolean {
            return size > MAX_ASSEMBLED_CACHE
        }
    }

    private fun sanitizeChatId(chatId: String): String {
        val clean = chatId.trim()
        require(
            clean.isNotEmpty() &&
                !clean.contains('\u0000') &&
                !clean.contains('/') &&
                !clean.contains('\\') &&
                !clean.contains("..")
        ) { "Invalid chatId: $chatId" }
        val rootCanonical = runCatching { chatsRootDir.canonicalFile }.getOrElse { chatsRootDir.absoluteFile }
        val candidate = File(rootCanonical, clean)
        val candCanonical = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        require(candCanonical.path.startsWith(rootPrefix)) { "chatId escapes chats root: $chatId" }
        return clean
    }

    fun diaryDirFor(chatId: String, type: DiaryType): File =
        File(File(File(chatsRootDir, sanitizeChatId(chatId)), DIARIES_DIR_NAME), type.id)

    fun diaryFileFor(chatId: String, type: DiaryType = DiaryType.FAST): File {
        val dir = diaryDirFor(chatId, type)
        val multi = storageManager.singleDiaryFile(dir)
        val legacy = File(dir, DIARY_FILE_NAME)
        return when {
            storageManager.isSingleFileMode(type) && multi.exists() -> multi
            !storageManager.isSingleFileMode(type) && storageManager.textIndexFile(dir).exists() ->
                storageManager.textIndexFile(dir)
            else -> legacy
        }
    }

    fun filePathFor(chatId: String, type: DiaryType = DiaryType.FAST): String =
        diaryFileFor(chatId, type).absolutePath

    fun hasAnyDiaryData(chatId: String): Boolean {
        val safeId = runCatching { sanitizeChatId(chatId) }.getOrNull() ?: return false
        val chatDiariesDir = File(File(chatsRootDir, safeId), DIARIES_DIR_NAME)
        if (!chatDiariesDir.exists()) return false
        return DiaryType.entries.any { type ->
            val dir = diaryDirFor(safeId, type)
            storageManager.manifestFile(dir).exists() ||
                storageManager.singleDiaryFile(dir).exists() ||
                storageManager.textIndexFile(dir).exists() ||
                storageManager.legacyDiaryFile(dir).exists()
        }
    }

    suspend fun read(
        chatId: String,
        type: DiaryType,
        preferredSelectedFile: String? = null
    ): DiaryState = withContext(Dispatchers.IO) {
        if (chatId.isBlank()) return@withContext DiaryState(diaryType = type)
        val dir = diaryDirFor(chatId, type)
        val mainFile = diaryFileFor(chatId, type)
        try {
            val manifest = storageManager.loadManifest(dir, type)
            val lastReport = readLastReport(dir)
            buildDiaryState(
                chatId = chatId,
                type = type,
                dir = dir,
                mainFile = mainFile,
                manifest = manifest,
                lastReport = lastReport,
                preloadedClusters = null,
                preferredSelectedFile = preferredSelectedFile
            )
        } catch (_: Exception) {
            DiaryState(
                chatId = chatId,
                diaryType = type,
                content = "",
                lastUpdatedMillis = 0L,
                filePath = mainFile.absolutePath
            )
        }
    }

    private fun buildDiaryState(
        chatId: String,
        type: DiaryType,
        dir: File,
        mainFile: File,
        manifest: DiaryManifestData,
        lastReport: DiaryConsolidationReport?,
        preloadedClusters: List<DiaryCluster>?,
        preferredSelectedFile: String?
    ): DiaryState {
        val files = storageManager.listDiaryFiles(dir, type)
        if (manifest.entries.isEmpty() && files.isEmpty()) {
            return DiaryState(
                chatId = chatId,
                diaryType = type,
                content = "",
                lastUpdatedMillis = 0L,
                filePath = mainFile.absolutePath,
                lastConsolidationReport = lastReport
            )
        }

        val hydratedClusters = preloadedClusters ?: storageManager.hydrateAllClusters(dir, type, manifest)
        val displayDoc = DiaryDocument(
            mode = type,
            processedMessages = manifest.processedMessages,
            updatedDate = manifest.updatedAtIso,
            clusters = hydratedClusters
        )
        val displayText = if (hydratedClusters.isNotEmpty()) {
            DiaryCodec.serializeFullDocument(displayDoc, includeBodies = true)
        } else {
            storageManager.readFileTextLocked(mainFile)
        }

        val chosenFile = preferredSelectedFile
            ?.takeIf { candidate -> files.any { it.relativePath == candidate } }
            ?: files.firstOrNull { !it.isIndex }?.relativePath
            ?: files.firstOrNull()?.relativePath

        val selectedContent = if (chosenFile != null) {
            storageManager.readRelativeTxtFile(dir, chosenFile)
        } else {
            ""
        }

        val shardCount = files.count {
            !it.isIndex && (
                it.relativePath.startsWith("${ClusterStorageManager.TOPICS_DIR_NAME}/") ||
                    it.relativePath.startsWith("${ClusterStorageManager.SHARDS_DIR_NAME}/") ||
                    it.relativePath.startsWith("${ClusterStorageManager.ARCHIVE_DIR_NAME}/")
                )
        }

        val updatedStamp = listOfNotNull(
            storageManager.manifestFile(dir).takeIf { it.exists() }?.lastModified(),
            mainFile.takeIf { it.exists() }?.lastModified()
        ).maxOrNull() ?: 0L

        return DiaryState(
            chatId = chatId,
            diaryType = type,
            content = displayText,
            lastUpdatedMillis = updatedStamp,
            filePath = mainFile.absolutePath,
            clusterCount = manifest.entries.size,
            shardCount = shardCount,
            totalIndexedMessages = manifest.processedMessages,
            clusters = manifest.entries,
            files = files,
            selectedFilePath = chosenFile,
            selectedFileContent = selectedContent,
            lastConsolidationReport = lastReport,
            indexSizeBytes = storageManager.indexSizeBytes(dir),
            lastTouchedFilesCount = lastReport?.touchedFilesCount ?: 0
        )
    }

    suspend fun writeRaw(chatId: String, type: DiaryType, rawContent: String): Result<DiaryState> =
        withContext(Dispatchers.IO) {
            try {
                val dir = diaryDirFor(chatId, type)
                val trimmed = rawContent.trim()
                if (trimmed.isEmpty()) {
                    storageManager.clearDiary(dir)
                    invalidateLruFor(chatId, type)
                    return@withContext Result.success(
                        DiaryState(
                            chatId = chatId,
                            diaryType = type,
                            content = "",
                            lastUpdatedMillis = 0L,
                            filePath = diaryFileFor(chatId, type).absolutePath
                        )
                    )
                }

                val parsed = DiaryCodec.parseDocument(trimmed, type)
                    .copy(mode = type, updatedDate = DiaryCodec.todayIso())
                val existingManifest = storageManager.loadManifest(dir, type)
                val updatedMap = LinkedHashMap<String, DiaryCluster>()
                parsed.clusters.forEach { c ->
                    val targetPath = c.shardFileName ?: storageManager.chooseTargetFilePath(
                        diaryDir = dir,
                        type = type,
                        topic = c.domainTag.ifBlank { DiaryCodec.inferDomain(c.title) },
                        requestedShard = null,
                        existingManifest = existingManifest
                    )
                    updatedMap[c.id] = c.copy(shardFileName = targetPath)
                }
                val (savedManifest, _) = storageManager.persistClusterUpdates(
                    diaryDir = dir,
                    type = type,
                    processedMessages = parsed.processedMessages,
                    updatedClustersById = updatedMap,
                    existingManifest = existingManifest,
                    dirtyClusterIds = updatedMap.keys
                )
                invalidateCachesFor(chatId, type, dirtyClusterIds = updatedMap.keys)
                val inMemory = if (savedManifest.entries.all { it.clusterId in updatedMap }) {
                    savedManifest.entries.mapNotNull { entry -> updatedMap[entry.clusterId] }
                } else {
                    null
                }
                Result.success(
                    buildDiaryState(
                        chatId = chatId,
                        type = type,
                        dir = dir,
                        mainFile = diaryFileFor(chatId, type),
                        manifest = savedManifest,
                        lastReport = readLastReport(dir),
                        preloadedClusters = inMemory,
                        preferredSelectedFile = null
                    )
                )
            } catch (e: Exception) {
                Result.failure(
                    Exception("Не удалось сохранить дневник: ${e.localizedMessage ?: e.javaClass.simpleName}")
                )
            }
        }

    /**
     * Быстрый этап чтения ДО вызова LLM:
     * 1) Читает компактный manifest.json / #IDX без полной загрузки всех `.txt`.
     * 2) Подгружает 1–2 релевантных кластера + связанные по ID узлы из любых файлов.
     * 3) Строго соблюдает бюджет токенов (~1050 токенов памяти под лимит 4096).
     */
    suspend fun prepareMemoryBlock(
        chatId: String,
        type: DiaryType,
        userQuery: String
    ): PreparedMemoryBlock = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val dir = diaryDirFor(chatId, type)
        val manifest = storageManager.loadManifest(dir, type)

        if (manifest.entries.isEmpty()) {
            val fallbackRaw = storageManager.readFileTextLocked(diaryFileFor(chatId, type)).trim()
            val boundedFallback = trimTextToTokenBudget(fallbackRaw, MEMORY_READ_BUDGET_TOKENS)
            val prepMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            return@withContext PreparedMemoryBlock(
                memoryText = boundedFallback,
                loadedClusterIds = emptyList(),
                loadedClusterCount = 0,
                charCount = boundedFallback.length,
                fromCache = false,
                prepTimeMs = prepMs
            )
        }

        val mf = storageManager.manifestFile(dir)
        val mainFile = diaryFileFor(chatId, type)
        val maxPrimary = type.maxReadClusters.coerceIn(2, 3)

        // Один вызов поисковика вместо двух: переиспользуем результат и для ключа кэша, и для сборки контекста
        val searchResult = DiarySearchEngine.search(
            entries = manifest.entries,
            bm25IndexFile = storageManager.bm25IndexFile(dir),
            query = userQuery,
            maxPrimary = maxPrimary,
            maxGraphHops = 2,
            maxLinked = 3
        )
        val selectedIds = (searchResult.primaryIds + searchResult.linkedIds).distinct()
        val selectedIdsUpper = selectedIds.map { it.uppercase() }.toSet()
        val clusterIdsKey = selectedIds.joinToString(",")

        val shardStamp = manifest.entries
            .filter { it.clusterId.uppercase() in selectedIdsUpper }
            .map { it.filePath }
            .distinct()
            .fold(0L) { acc, rel ->
                val f = storageManager.resolveSafeFile(dir, rel)
                if (f != null && f.exists()) ((acc * 31L) xor (f.lastModified() * 13L + f.length())) else acc
            }
        val versionStamp = ((mf.lastModified() * 31L) xor mf.length()) xor
            ((mainFile.lastModified() * 17L) xor mainFile.length()) xor shardStamp

        val cacheKey = "$chatId:${type.id}"

        synchronized(assembledMemoryCache) {
            val cached = assembledMemoryCache[cacheKey]
            if (cached != null && cached.versionStamp == versionStamp && cached.clusterIdsKey == clusterIdsKey) {
                val prepMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                return@withContext PreparedMemoryBlock(
                    memoryText = cached.memoryText,
                    loadedClusterIds = cached.loadedClusterIds,
                    loadedClusterCount = cached.loadedClusterIds.size,
                    charCount = cached.memoryText.length,
                    fromCache = true,
                    prepTimeMs = prepMs,
                    searchTimeMs = searchResult.searchTimeMs
                )
            }
        }

        val resolved = storageManager.resolveContextWithinBudget(
            diaryDir = dir,
            type = type,
            query = userQuery,
            maxMemoryTokens = MEMORY_READ_BUDGET_TOKENS,
            maxPrimary = maxPrimary,
            maxGraphHops = 2,
            precomputedSearch = searchResult
        )

        synchronized(assembledMemoryCache) {
            assembledMemoryCache[cacheKey] = CachedMemoryBlock(
                versionStamp = versionStamp,
                clusterIdsKey = clusterIdsKey,
                memoryText = resolved.memoryText,
                loadedClusterIds = resolved.loadedClusterIds
            )
        }

        val prepMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        PreparedMemoryBlock(
            memoryText = resolved.memoryText,
            loadedClusterIds = resolved.loadedClusterIds,
            loadedClusterCount = resolved.loadedClusterIds.size,
            charCount = resolved.memoryText.length,
            fromCache = false,
            prepTimeMs = prepMs,
            searchTimeMs = resolved.searchTimeMs
        )
    }

    suspend fun readContextForPrompt(
        chatId: String,
        type: DiaryType,
        userQuery: String
    ): String = prepareMemoryBlock(chatId, type, userQuery).memoryText

    /**
     * Строит строгий JSON-промпт для фоновой консолидации памяти раз в N сообщений
     * (только дельта последних сообщений + компактный `#IDX` с путями к файлам + затронутые кластеры),
     * гарантированно укладываясь в безопасный бюджет под 4096 токенов.
     */
    suspend fun buildConsolidationPrompt(
        chatId: String,
        primaryType: DiaryType,
        recentMessages: List<ChatMessage>
    ): ConsolidationPromptData = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, primaryType)
        val manifest = storageManager.loadManifest(dir, primaryType)
        val validMessages = recentMessages
            .filter {
                (it.sender == Sender.USER || it.sender == Sender.ASSISTANT) &&
                    (it.text.isNotBlank() || it.attachmentNames.isNotEmpty())
            }
            .takeLast(MAX_CONTEXT_MESSAGES)

        val hasAttachmentsInDelta = validMessages.any { it.attachmentNames.isNotEmpty() }
        val deltaQuery = validMessages.joinToString(" ") { msg ->
            buildString {
                if (msg.attachmentNames.isNotEmpty()) {
                    append(msg.attachmentNames.joinToString(" "))
                    append(' ')
                }
                append(msg.text)
            }
        }
        val touchedIds = storageManager.selectRelevantClusterIds(
            diaryDir = dir,
            type = primaryType,
            manifest = manifest,
            query = deltaQuery,
            maxPrimary = 2
        ).toMutableList()
        val firstLinked = touchedIds.firstOrNull()?.let { pid ->
            manifest.entries.firstOrNull { it.clusterId == pid }?.links?.firstOrNull()
        }
        if (firstLinked != null && firstLinked !in touchedIds) {
            touchedIds.add(firstLinked)
        }

        val touchedClusters = touchedIds.mapNotNull { id ->
            storageManager.readClusterById(dir, primaryType, manifest, id)
        }

        val systemInstruction = buildConsolidationSystemInstruction(primaryType)
        val sysTokens = TokenEstimator.estimateTokens(systemInstruction)
        val availableUserTokens = (CONSOLIDATION_MAX_INPUT_TOKENS - sysTokens - 48).coerceAtLeast(900)

        // 1. Сначала компактные свежие сообщения (жёстко ограничиваем, чтобы не выходить за CONSOLIDATION_MAX_INPUT_TOKENS)
        val perMessageSnippetCap = if (hasAttachmentsInDelta) 720 else 420
        val rawMessagesSection = buildString {
            appendLine("=== СВЕЖИЕ СООБЩЕНИЯ ===")
            validMessages.forEach { msg ->
                val role = if (msg.sender == Sender.USER) "U" else "A"
                val cleanBody = ResponseSanitizer
                    .sanitizeAssistantOutput(msg.text, isStreaming = false)
                    .replace('\n', ' ')
                    .trim()
                    .take(perMessageSnippetCap)
                if (msg.attachmentNames.isNotEmpty()) {
                    val filesLabel = msg.attachmentNames.joinToString(", ")
                    appendLine("$role [Файлы: $filesLabel]: $cleanBody")
                } else {
                    appendLine("$role: $cleanBody")
                }
            }
        }.trim()
        val maxMessagesTokens = (availableUserTokens - 260).coerceAtLeast(320)
        val messagesSection = trimTextToTokenBudget(rawMessagesSection, maxMessagesTokens)
        val msgTokens = TokenEstimator.estimateTokens(messagesSection)

        var remainingTokens = (availableUserTokens - msgTokens - 48).coerceAtLeast(0)

        // 2. Компактный индекс #IDX с именами файлов и тегами тем
        val indexHeader = "=== ИНДЕКС КЛАСТЕРОВ (${primaryType.title}) ===\n"
        val indexRaw = if (manifest.entries.isEmpty()) {
            "(дневник пуст — создай первый кластер C01)"
        } else {
            DiaryManifest.serializeCompactTextIndex(manifest)
        }
        val indexBudget = (remainingTokens * 0.55).toInt().coerceAtMost(remainingTokens)
        val boundedIndex = if (indexBudget >= 48) {
            trimTextToTokenBudget(indexRaw, indexBudget)
        } else {
            "(индекс сокращён под лимит контекста)"
        }
        remainingTokens = (remainingTokens - TokenEstimator.estimateTokens(indexHeader + boundedIndex)).coerceAtLeast(0)

        // 3. Тела только затронутых кластеров (если остались токены)
        val touchedSection = buildString {
            if (touchedClusters.isNotEmpty() && remainingTokens >= 80) {
                appendLine("=== ЗАТРОНУТЫЕ КЛАСТЕРЫ ===")
                for (cluster in touchedClusters) {
                    val fileLabel = manifest.entries.firstOrNull { it.clusterId == cluster.id }?.filePath
                        ?: cluster.shardFileName
                        ?: ClusterStorageManager.MEMORY_DIARY_FILE_NAME
                    val block = "[${cluster.id} | файл: $fileLabel] ${cluster.title}\n" +
                        cluster.lines.take(8).joinToString("\n")
                    if (TokenEstimator.estimateTokens(toString() + "\n" + block) <= remainingTokens) {
                        appendLine(block)
                        appendLine()
                    }
                }
            }
        }.trim()

        val userPrompt = buildString {
            appendLine(indexHeader.trimEnd())
            appendLine(boundedIndex)
            if (touchedSection.isNotEmpty()) {
                appendLine()
                appendLine(touchedSection)
            }
            appendLine()
            appendLine(messagesSection)
            appendLine()
            append("Верни ТОЛЬКО валидный JSON по схеме {\"ops\": [...]}.")
        }.trim()

        val estimatedTotal = TokenEstimator.estimatePromptInputTokens(systemInstruction, userPrompt)
        ConsolidationPromptData(
            systemInstruction = systemInstruction,
            userPrompt = userPrompt,
            estimatedTokens = estimatedTotal
        )
    }

    fun buildStrictJsonRetryPrompt(
        invalidOutput: String,
        recentMessages: List<ChatMessage>
    ): String {
        val tailDialog = recentMessages
            .filter { (it.sender == Sender.USER || it.sender == Sender.ASSISTANT) && it.text.isNotBlank() }
            .takeLast(3)
            .joinToString("\n") { msg ->
                val who = if (msg.sender == Sender.USER) "U" else "A"
                "$who: ${msg.text.replace('\n', ' ').trim().take(240)}"
            }
        return """
            Предыдущий ответ не является корректным JSON (${invalidOutput.replace('\n', ' ').take(120)}).
            Верни СТРОГО только один JSON-объект без Markdown-блоков ``` и пояснений:
            {"ops":[{"op":"SKIP","skip_reason":"нет новых фактов"}]}
            или с операциями MERGE / NEW / LINK / REPLACE.
            Фрагмент диалога:
            $tailDialog
        """.trimIndent()
    }

    fun buildConsolidationSystemInstruction(primaryType: DiaryType): String {
        val singleFileHint = if (storageManager.isSingleFileMode(primaryType)) {
            "Режим однофайловый (memory_diary.txt): все кластеры в одном файле, target_shard не требуется, избегай NEW если тему можно объединить в MERGE."
        } else {
            "Режим многофайловый: можно указывать осмысленный topic и target_shard (например topics/<slug>.txt или shards/shard_001.txt) и связывать кластеры в разных файлах через LINK."
        }
        val importancePolicy = when (primaryType) {
            DiaryType.FAST, DiaryType.SMART_FAST ->
                "Пиши ультра-сжатые тезисы; мелкие факты (importance=\"low\") пропускай (SKIP)."
            DiaryType.DETAILED ->
                "НЕ пропускай содержательные реплики; фиксируй хронологию, факты и детали максимально подробно."
            DiaryType.SMART, DiaryType.SMART_EXTENDED ->
                "important(high) пиши подробно с датами и связями, medium — кратко, low пропускай (кроме прямого запроса «запомни»)."
            DiaryType.SMART_ULTRA_WIDE, DiaryType.SMART_DETAILED, DiaryType.SMART_UNLIMITED ->
                "important(high) пиши подробно с датами/связями, medium — кратко, low — минимальным тегом; устаревшее обновляй через REPLACE."
        }
        return """
            Ты — аналитический движок памяти (режим: ${primaryType.title}).
            Оцени свежие сообщения относительно индекса кластеров и верни ТОЛЬКО валидный JSON без пояснений:
            {
              "ops": [
                {
                  "op": "SKIP | MERGE | LINK | NEW | REPLACE",
                  "cluster_id": "C01",
                  "title": "Название темы",
                  "topic": "work_1c",
                  "tags": ["тег1", "тег2"],
                  "entities": ["1С", "PostgreSQL"],
                  "aliases": ["1c", "пг"],
                  "target_shard": "topics/work_1c.txt",
                  "links": ["C03"],
                  "replace_target": "старый факт",
                  "facts": ["[сущность | атрибут: значение | 2026-12 | связи:C03]"],
                  "importance": "low | medium | high",
                  "confidence": 0.85,
                  "date_period": "2026-12",
                  "skip_reason": "причина для SKIP"
                }
              ]
            }
            $singleFileHint
            $importancePolicy
            Правила:
            - Формат каждого факта — атомарный и плотный: "[сущность | атрибут: значение | период/дата | связи]" без воды и повторов.
            - Если новых устойчивых фактов нет (приветствия, болтовня, уточнение без новой сути) -> верни [{"op":"SKIP","skip_reason":"..."}].
            - Учитывай прикреплённые файлы ([Файлы: ...]) и ответы ассистента о них: ключевые выводы, тему документа, модули, числа и решения фиксируй в дневнике.
            - Не дублируй существующие в #IDX темы через NEW — используй MERGE по cluster_id. При смене значения используй REPLACE.
            - Не выдумывай факты: опирайся только на свежие сообщения; язык — русский (термины допустимы как в тексте).
        """.trimIndent()
    }

    suspend fun applyConsolidationOps(
        chatId: String,
        writeMode: DiaryWriteMode,
        readType: DiaryType,
        payload: MemoryOpsPayload,
        recentMessages: List<ChatMessage>,
        messagesDelta: Int,
        promptEstimatedTokens: Int,
        usedRetry: Boolean
    ): Result<ConsolidationOutcome> = withContext(Dispatchers.IO) {
        try {
            val targetTypes = if (writeMode == DiaryWriteMode.ALL) {
                DiaryType.entries
            } else {
                listOf(readType)
            }

            var primaryReport: DiaryConsolidationReport? = null
            var primaryManifest: DiaryManifestData? = null
            var primaryFailure: Throwable? = null
            val nonPrimaryFailures = mutableListOf<String>()
            targetTypes.forEach { type ->
                try {
                    val dir = diaryDirFor(chatId, type)
                    val payloadForType = if (type == readType || writeMode != DiaryWriteMode.ALL) {
                        payload
                    } else {
                        // Не навязываем числовой cluster_id из основного дневника другому типу, чтобы избежать перезаписи несвязанной темы
                        payload.copy(
                            ops = payload.ops.map { op ->
                                if (op.op == MemoryOpType.NEW || op.clusterId == null) op else op.copy(clusterId = null)
                            }
                        )
                    }
                    val outcome = storageManager.withDiaryDirLock(dir) {
                        patchApplier.apply(
                            diaryDir = dir,
                            mode = type,
                            payload = payloadForType,
                            recentMessages = recentMessages,
                            messagesDelta = messagesDelta,
                            promptEstimatedTokens = promptEstimatedTokens,
                            usedRetry = usedRetry
                        )
                    }
                    if (type == readType || writeMode != DiaryWriteMode.ALL) {
                        saveLastReport(dir, outcome.report)
                    }
                    invalidateCachesFor(chatId, type, dirtyClusterIds = outcome.dirtyClusterIds)
                    if (type == readType || primaryReport == null) {
                        primaryReport = outcome.report
                        primaryManifest = outcome.manifest
                    }
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (e: Exception) {
                    if (type == readType || writeMode != DiaryWriteMode.ALL) {
                        primaryFailure = e
                    } else {
                        nonPrimaryFailures.add("${type.id}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
            primaryFailure?.let {
                return@withContext Result.failure(it)
            }
            if (nonPrimaryFailures.isNotEmpty()) {
                DiagnosticsLogStore.warn(
                    "DiaryStorage",
                    "Частичные ошибки при обновлении ALL-дневников: ${nonPrimaryFailures.joinToString("; ")}"
                )
            }

            val finalReport = primaryReport ?: DiaryConsolidationReport(
                promptEstimatedTokens = promptEstimatedTokens,
                usedRetry = usedRetry
            )
            val readDir = diaryDirFor(chatId, readType)
            val finalState = buildDiaryState(
                chatId = chatId,
                type = readType,
                dir = readDir,
                mainFile = diaryFileFor(chatId, readType),
                manifest = primaryManifest ?: storageManager.loadManifest(readDir, readType),
                lastReport = finalReport,
                preloadedClusters = null,
                preferredSelectedFile = null
            )
            Result.success(
                ConsolidationOutcome(
                    state = finalState,
                    report = finalReport
                )
            )
        } catch (e: Exception) {
            Result.failure(
                Exception("Ошибка консолидации дневников: ${e.localizedMessage ?: e.javaClass.simpleName}")
            )
        }
    }

    suspend fun applyConsolidationFallback(
        chatId: String,
        readType: DiaryType,
        rawOutput: String,
        reason: String,
        promptEstimatedTokens: Int,
        usedRetry: Boolean
    ): DiaryState = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, readType)
        storageManager.appendFallbackTailLog(dir, rawOutput, reason)
        val fallbackReport = DiaryConsolidationReport(
            promptEstimatedTokens = promptEstimatedTokens,
            usedRetry = usedRetry,
            fallbackLogged = true,
            timestampMillis = System.currentTimeMillis()
        )
        saveLastReport(dir, fallbackReport)
        read(chatId, readType)
    }

    suspend fun verifyDiaryIntegrity(
        chatId: String,
        type: DiaryType,
        repair: Boolean = true
    ): IntegrityReport = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, type)
        val report = storageManager.verifyIntegrity(dir, type, repair = repair)
        if (report.repaired) {
            invalidateLruFor(chatId, type)
        }
        report
    }

    suspend fun reindexDiary(
        chatId: String,
        type: DiaryType
    ): DiaryIndexer.ReindexReport = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, type)
        val report = storageManager.reindexAll(dir, type)
        invalidateLruFor(chatId, type)
        report
    }

    suspend fun readDiaryFile(
        chatId: String,
        type: DiaryType,
        relativePath: String
    ): String = withContext(Dispatchers.IO) {
        storageManager.readRelativeTxtFile(diaryDirFor(chatId, type), relativePath)
    }

    suspend fun saveManualDiaryFile(
        chatId: String,
        type: DiaryType,
        relativePath: String,
        newContent: String
    ): Result<DiaryState> = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, type)
        storageManager.saveManualTxtFile(dir, type, relativePath, newContent).map {
            invalidateLruFor(chatId, type)
            read(chatId, type, preferredSelectedFile = relativePath)
        }
    }

    suspend fun moveClusterToFile(
        chatId: String,
        type: DiaryType,
        clusterId: String,
        targetFilePath: String,
        newTier: ClusterTier = ClusterTier.WARM
    ): Result<DiaryState> = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, type)
        storageManager.moveClusterToFile(dir, type, clusterId, targetFilePath, newTier).map {
            invalidateLruFor(chatId, type)
            read(chatId, type, preferredSelectedFile = targetFilePath)
        }
    }

    suspend fun exportDiaryBundle(chatId: String, type: DiaryType): String = withContext(Dispatchers.IO) {
        storageManager.buildExportBundle(diaryDirFor(chatId, type), type)
    }

    suspend fun clearChatDiary(chatId: String, type: DiaryType): DiaryState = withContext(Dispatchers.IO) {
        val dir = diaryDirFor(chatId, type)
        storageManager.clearDiary(dir)
        invalidateLruFor(chatId, type)
        read(chatId, type)
    }

    /**
     * Обратная совместимость: если в `patchResponse` пришёл JSON-контракт — делегирует в `patchApplier`,
     * иначе разбирает текстовый формат `[PATCH Cxx]`.
     */
    @JvmOverloads
    suspend fun applyPatchToTargets(
        chatId: String,
        writeMode: DiaryWriteMode,
        readType: DiaryType,
        patchResponse: String,
        recentMessages: List<ChatMessage>,
        messagesDelta: Int,
        promptEstimatedTokens: Int = 0,
        usedRetry: Boolean = false
    ): Result<DiaryState> {
        val resolvedPromptTokens = if (promptEstimatedTokens > 0) {
            promptEstimatedTokens
        } else {
            TokenEstimator.estimateTokens(patchResponse)
        }
        val jsonParsed = MemoryOpsJsonParser.parse(patchResponse)
        if (jsonParsed.isSuccess) {
            return applyConsolidationOps(
                chatId = chatId,
                writeMode = writeMode,
                readType = readType,
                payload = jsonParsed.getOrThrow(),
                recentMessages = recentMessages,
                messagesDelta = messagesDelta,
                promptEstimatedTokens = resolvedPromptTokens,
                usedRetry = usedRetry
            ).map { it.state }
        }

        return withContext(Dispatchers.IO) {
            try {
                val ops = DiaryCodec.parsePatchOperations(patchResponse)
                val targetTypes = if (writeMode == DiaryWriteMode.ALL) {
                    DiaryType.entries
                } else {
                    listOf(readType)
                }

                targetTypes.forEach { type ->
                    val dir = diaryDirFor(chatId, type)
                    storageManager.withDiaryDirLock(dir) {
                        val manifest = storageManager.loadManifest(dir, type)
                        val existingClusters = storageManager.hydrateAllClusters(dir, type, manifest)
                        val existingDoc = DiaryDocument(
                            mode = type,
                            processedMessages = manifest.processedMessages,
                            updatedDate = manifest.updatedAtIso,
                            clusters = existingClusters
                        )
                        val patchResult = if (ops.isNotEmpty()) {
                            DiaryCodec.applyPatchWithDirtyIds(existingDoc, ops, type, messagesDelta)
                        } else {
                            DiaryPatchResult(
                                document = existingDoc.copy(
                                    mode = type,
                                    processedMessages = existingDoc.processedMessages + messagesDelta,
                                    updatedDate = DiaryCodec.todayIso()
                                ),
                                dirtyClusterIds = emptySet()
                            )
                        }

                        val updatedMap = patchResult.document.clusters.associate { cluster ->
                            val targetPath = cluster.shardFileName ?: storageManager.chooseTargetFilePath(
                                diaryDir = dir,
                                type = type,
                                topic = cluster.domainTag.ifBlank { DiaryCodec.inferDomain(cluster.title) },
                                requestedShard = null,
                                existingManifest = manifest
                            )
                            cluster.id to cluster.copy(shardFileName = targetPath)
                        }
                        storageManager.persistClusterUpdates(
                            diaryDir = dir,
                            type = type,
                            processedMessages = patchResult.document.processedMessages,
                            updatedClustersById = updatedMap,
                            existingManifest = manifest,
                            dirtyClusterIds = patchResult.dirtyClusterIds
                        )
                    }
                    invalidateLruFor(chatId, type)
                }
                Result.success(read(chatId, readType))
            } catch (e: Exception) {
                Result.failure(
                    Exception("Ошибка обновления дневников: ${e.localizedMessage ?: e.javaClass.simpleName}")
                )
            }
        }
    }

    suspend fun buildPatchPrompt(
        chatId: String,
        primaryType: DiaryType,
        recentMessages: List<ChatMessage>
    ): String = buildConsolidationPrompt(chatId, primaryType, recentMessages).userPrompt

    fun buildDiaryPatchSystemInstruction(primaryType: DiaryType): String =
        buildConsolidationSystemInstruction(primaryType)

    /**
     * Максимально статичный системный промпт (для переиспользования KV-префикса локальной модели):
     * содержит только фиксированные инструкции и статичную роль чата.
     */
    fun buildChatSystemInstruction(
        rolePrompt: String = "",
        attachedFileNames: List<String> = emptyList(),
        currentDateTimePrompt: String? = null,
        includeReminderInstructions: Boolean = false,
        explicitTargetDateTimeHint: String? = null,
        includeDiaryInstructions: Boolean = true,
        promptProfile: SystemPromptProfile = SystemPromptProfile.STANDARD,
        appendNoThinkHint: Boolean = false,
        preferDirectAnswerHint: Boolean = false
    ): String {
        val cleanRole = rolePrompt.trim()
        val isCompact = promptProfile != SystemPromptProfile.STANDARD
        val fileHint = if (attachedFileNames.isNotEmpty()) {
            val joined = attachedFileNames.distinct().take(if (isCompact) 3 else 5).joinToString(", ")
            if (isCompact) {
                "\nПрикреплённые файлы: $joined."
            } else {
                "\nПрикреплённые файлы: $joined. Вопросы про файл, документ или таблицу относятся к их расшифрованному тексту; не выводи метку [СВОДКА ПО ДОКУМЕНТУ]."
            }
        } else {
            ""
        }
        val dateHint = if (!currentDateTimePrompt.isNullOrBlank()) {
            "\n$CURRENT_TIME_MARKER $currentDateTimePrompt."
        } else {
            ""
        }
        val reminderHint = if (includeReminderInstructions && !currentDateTimePrompt.isNullOrBlank()) {
            val block = if (isCompact) {
                buildCompactReminderInstructionBlock(currentDateTimePrompt, explicitTargetDateTimeHint)
            } else {
                buildReminderInstructionBlock(currentDateTimePrompt, explicitTargetDateTimeHint)
            }
            "\n$block"
        } else {
            ""
        }
        val directHint = if (preferDirectAnswerHint && !appendNoThinkHint) {
            "\nОтвечай сразу кратким итоговым ответом без длинных рассуждений."
        } else {
            ""
        }
        val noThinkSuffix = if (appendNoThinkHint) "\n/no_think" else directHint
        return if (cleanRole.isNotEmpty()) {
            val languageRule = if (isCompact) {
                "Отвечай по-русски, кратко и естественно."
            } else {
                "Отвечай на русском языке ясно, естественно и по делу."
            }
            val diaryRule = if (includeDiaryInstructions) {
                if (isCompact) {
                    " Учитывай факты памяти; не выводи [ПАМЯТЬ], [#IDX]."
                } else {
                    " Учитывай контекст памяти при его наличии; не выводи служебные метки [ПАМЯТЬ], [/ПАМЯТЬ] и [#IDX]."
                }
            } else {
                ""
            }
            "$cleanRole\n$languageRule$diaryRule$fileHint$dateHint$reminderHint$noThinkSuffix"
        } else {
            val basePrompt = when (promptProfile) {
                SystemPromptProfile.STANDARD ->
                    if (includeDiaryInstructions) STATIC_SYSTEM_PROMPT else STATIC_SYSTEM_PROMPT_NO_DIARY
                SystemPromptProfile.COMPACT ->
                    if (includeDiaryInstructions) COMPACT_SYSTEM_PROMPT else COMPACT_SYSTEM_PROMPT_NO_DIARY
                SystemPromptProfile.REASONING_COMPACT ->
                    if (includeDiaryInstructions) REASONING_SYSTEM_PROMPT else REASONING_SYSTEM_PROMPT_NO_DIARY
            }
            basePrompt + fileHint + dateHint + reminderHint + noThinkSuffix
        }
    }

    fun formatAttachmentsForPrompt(
        attachments: List<AttachedFileDraft>,
        maxTotalChars: Int = MAX_ATTACHMENTS_PROMPT_CHARS
    ): String {
        if (attachments.isEmpty() || maxTotalChars <= 0) return ""
        val truncationFooter = "\n[...содержимое сокращено под лимит контекста...]"
        val sb = StringBuilder()
        var remaining = maxTotalChars
        for (doc in attachments) {
            if (remaining <= 80) break
            val header = "--- Файл: ${doc.fileName} ---\n"
            val bodyBudget = (remaining - header.length - 2).coerceAtLeast(0)
            if (bodyBudget <= 0) break
            val cleanBody = doc.extractedText.trim()
            val body = if (cleanBody.length > bodyBudget) {
                val contentBudget = (bodyBudget - truncationFooter.length).coerceAtLeast(0)
                if (contentBudget > 0) {
                    cleanBody.take(contentBudget).trimEnd() + truncationFooter
                } else {
                    cleanBody.take(bodyBudget).trimEnd()
                }
            } else {
                cleanBody
            }
            sb.append(header)
            sb.appendLine(body)
            sb.appendLine()
            remaining -= header.length + body.length + 2
        }
        return sb.toString().trim()
    }

    @JvmOverloads
    fun buildChatUserMessage(
        recentMessages: List<ChatMessage>,
        newUserMessage: String,
        memoryBlock: String = "",
        attachmentsBlock: String = "",
        attachmentNames: List<String> = emptyList(),
        maxTotalTokens: Int? = null
    ): String {
        var validHistory = recentMessages
            .filter { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }
            .takeLast(MAX_CONTEXT_MESSAGES)

        var cleanMemory = ResponseSanitizer.sanitizeMemoryForPrompt(memoryBlock)
        var cleanAttachments = attachmentsBlock.trim()
        val cleanRequest = newUserMessage.trim()
        if (validHistory.isEmpty() && cleanMemory.isEmpty() && cleanAttachments.isEmpty()) {
            return if (maxTotalTokens != null && maxTotalTokens > 0) {
                trimTextToTokenBudget(cleanRequest, maxTotalTokens)
            } else {
                cleanRequest
            }
        }

        fun assemble(mem: String, hist: List<ChatMessage>, attach: String): String {
            val sb = StringBuilder()
            if (mem.isNotEmpty()) {
                sb.appendLine("Факты из памяти:")
                sb.appendLine(mem)
                sb.appendLine()
            }
            if (hist.isNotEmpty()) {
                sb.appendLine("Предыдущие сообщения:")
                for (msg in hist) {
                    val cleanMsgText = if (msg.sender == Sender.ASSISTANT) {
                        ResponseSanitizer.sanitizeAssistantForHistory(msg.text)
                    } else {
                        msg.text.trim()
                    }
                    if (cleanMsgText.isEmpty() && msg.attachmentNames.isEmpty()) continue
                    val role = if (msg.sender == Sender.USER) "Пользователь" else "Помощник"
                    val filesTag = if (msg.attachmentNames.isNotEmpty()) {
                        "[Файлы: ${msg.attachmentNames.joinToString(", ")}] "
                    } else ""
                    sb.appendLine("$role: $filesTag$cleanMsgText".trimEnd())
                }
                sb.appendLine()
            }
            if (attach.isNotEmpty()) {
                val namesLabel = attachmentNames.distinct().take(6).joinToString(", ")
                if (namesLabel.isNotEmpty()) {
                    sb.appendLine("Файлы ($namesLabel):")
                } else {
                    sb.appendLine("Файлы:")
                }
                sb.appendLine(attach)
                sb.appendLine()
            }
            if (attach.isNotEmpty() || mem.isNotEmpty()) {
                sb.append("Запрос: $cleanRequest")
            } else {
                sb.append(cleanRequest)
            }
            return sb.toString().trim()
        }

        var assembled = assemble(cleanMemory, validHistory, cleanAttachments)
        if (maxTotalTokens == null || maxTotalTokens <= 0 || TokenEstimator.estimateTokens(assembled) <= maxTotalTokens) {
            return assembled
        }

        // Учитывая служебные обёртки, последовательно урезаем старую историю, затем память, затем вложения
        while (validHistory.isNotEmpty() && TokenEstimator.estimateTokens(assembled) > maxTotalTokens) {
            validHistory = validHistory.drop(1)
            assembled = assemble(cleanMemory, validHistory, cleanAttachments)
        }
        if (cleanMemory.isNotEmpty() && TokenEstimator.estimateTokens(assembled) > maxTotalTokens) {
            val wrapperTokens = TokenEstimator.estimateTokens(assemble("x", validHistory, cleanAttachments))
            val allowedMemoryTokens = (maxTotalTokens - wrapperTokens - 8).coerceAtLeast(0)
            cleanMemory = if (allowedMemoryTokens >= 16) {
                trimTextToTokenBudget(cleanMemory, allowedMemoryTokens)
            } else {
                ""
            }
            assembled = assemble(cleanMemory, validHistory, cleanAttachments)
        }
        if (cleanAttachments.isNotEmpty() && TokenEstimator.estimateTokens(assembled) > maxTotalTokens) {
            val wrapperTokens = TokenEstimator.estimateTokens(assemble(cleanMemory, validHistory, "x"))
            val allowedAttachTokens = (maxTotalTokens - wrapperTokens - 8).coerceAtLeast(0)
            cleanAttachments = if (allowedAttachTokens >= 16) {
                trimTextToTokenBudget(cleanAttachments, allowedAttachTokens)
            } else {
                ""
            }
            assembled = assemble(cleanMemory, validHistory, cleanAttachments)
        }
        if (cleanMemory.isNotEmpty() && TokenEstimator.estimateTokens(assembled) > maxTotalTokens) {
            cleanMemory = ""
            assembled = assemble("", validHistory, cleanAttachments)
        }
        return assembled
    }

    suspend fun consumeLegacyDiaryIfExists(): String? = withContext(Dispatchers.IO) {
        try {
            if (!legacyDiaryFile.exists() || !legacyDiaryFile.isFile) return@withContext null
            val content = legacyDiaryFile.readText(Charsets.UTF_8).trim()
            legacyDiaryFile.delete()
            content.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun trimTextToTokenBudget(text: String, maxTokens: Int): String {
        if (text.isBlank() || maxTokens <= 0) return ""
        if (TokenEstimator.estimateTokens(text) <= maxTokens) return text
        val lines = text.lines()
        val sb = StringBuilder()
        for (line in lines) {
            val cand = if (sb.isEmpty()) line else "$sb\n$line"
            if (TokenEstimator.estimateTokens(cand) <= maxTokens) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            } else {
                break
            }
        }
        if (sb.isNotEmpty()) return sb.toString()

        // Если даже одна строка не помещается — безопасно урезаем её с точной проверкой TokenEstimator
        var end = (maxTokens * 1.75).toInt().coerceIn(1, text.length)
        var candidate = text.take(end)
        while (end > 1 && TokenEstimator.estimateTokens(candidate) > maxTokens) {
            end = (end * 0.8).toInt().coerceAtLeast(1)
            candidate = text.take(end)
        }
        return candidate.trimEnd()
    }

    private fun saveLastReport(diaryDir: File, report: DiaryConsolidationReport) {
        val json = JSONObject().apply {
            put("mergeCount", report.mergeCount)
            put("newCount", report.newCount)
            put("linkCount", report.linkCount)
            put("replaceCount", report.replaceCount)
            put("skipCount", report.skipCount)
            put("deduplicatedNewToMergeCount", report.deduplicatedNewToMergeCount)
            put("droppedByConfidenceCount", report.droppedByConfidenceCount)
            put("droppedByImportanceCount", report.droppedByImportanceCount)
            put("touchedFilesCount", report.touchedFilesCount)
            put("touchedFilePaths", JSONArray(report.touchedFilePaths))
            put("promptEstimatedTokens", report.promptEstimatedTokens)
            put("usedRetry", report.usedRetry)
            put("fallbackLogged", report.fallbackLogged)
            put("timestampMillis", report.timestampMillis)
        }.toString(2)
        storageManager.writeAtomicText(File(diaryDir, LAST_REPORT_FILE_NAME), json)
    }

    private fun readLastReport(diaryDir: File): DiaryConsolidationReport? {
        val file = File(diaryDir, LAST_REPORT_FILE_NAME)
        val raw = storageManager.readFileTextLocked(file)
        if (raw.isBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("touchedFilePaths") ?: JSONArray()
            val paths = List(arr.length()) { idx -> arr.optString(idx, "") }.filter { it.isNotBlank() }
            DiaryConsolidationReport(
                mergeCount = obj.optInt("mergeCount", 0),
                newCount = obj.optInt("newCount", 0),
                linkCount = obj.optInt("linkCount", 0),
                replaceCount = obj.optInt("replaceCount", 0),
                skipCount = obj.optInt("skipCount", 0),
                deduplicatedNewToMergeCount = obj.optInt("deduplicatedNewToMergeCount", 0),
                droppedByConfidenceCount = obj.optInt("droppedByConfidenceCount", 0),
                droppedByImportanceCount = obj.optInt("droppedByImportanceCount", 0),
                touchedFilesCount = obj.optInt("touchedFilesCount", paths.size),
                touchedFilePaths = paths,
                promptEstimatedTokens = obj.optInt("promptEstimatedTokens", 0),
                usedRetry = obj.optBoolean("usedRetry", false),
                fallbackLogged = obj.optBoolean("fallbackLogged", false),
                timestampMillis = obj.optLong("timestampMillis", 0L)
            )
        }.getOrNull()
    }

    private fun invalidateLruFor(chatId: String, type: DiaryType) {
        invalidateCachesFor(chatId, type, dirtyClusterIds = null)
    }

    private fun invalidateCachesFor(
        chatId: String,
        type: DiaryType,
        dirtyClusterIds: Set<String>?
    ) {
        val cacheKey = "$chatId:${type.id}"
        synchronized(assembledMemoryCache) {
            if (dirtyClusterIds == null) {
                assembledMemoryCache.remove(cacheKey)
                return
            }
            if (dirtyClusterIds.isEmpty()) return
            val cached = assembledMemoryCache[cacheKey] ?: return
            val dirtyUpper = dirtyClusterIds.map { it.uppercase() }.toSet()
            val intersectsLoaded = cached.loadedClusterIds.any { it.uppercase() in dirtyUpper }
            if (intersectsLoaded || cached.loadedClusterIds.isEmpty()) {
                assembledMemoryCache.remove(cacheKey)
            }
        }
    }

    companion object {
        const val CHATS_DIR_NAME = "chats"
        const val DIARIES_DIR_NAME = "diaries"
        const val DIARY_FILE_NAME = "diary.txt"
        const val TOPICS_DIR_NAME = "topics"
        const val SHARDS_DIR_NAME = "shards"
        const val INDEX_FILE_NAME = "index.json"
        const val LAST_REPORT_FILE_NAME = "last_report.json"
        const val MAX_CONTEXT_MESSAGES = 6
        internal const val MEMORY_READ_BUDGET_TOKENS = 1_050
        private const val CONSOLIDATION_MAX_INPUT_TOKENS = 2_900
        private const val MAX_ASSEMBLED_CACHE = 24
        private const val MAX_ATTACHMENTS_PROMPT_CHARS = 8_000
        const val CURRENT_TIME_MARKER = "Сейчас:"
        const val REMINDER_ACTION_MARKER = "У тебя есть встроенная система напоминаний через приложение."

        fun buildReminderInstructionBlock(
            currentDateTimePrompt: String,
            explicitTargetDateTimeHint: String? = null
        ): String {
            val explicitHintPart = if (!explicitTargetDateTimeHint.isNullOrBlank()) {
                " $explicitTargetDateTimeHint"
            } else {
                ""
            }
            return "$REMINDER_ACTION_MARKER Не говори, что не можешь ставить напоминания. " +
                "Текущее локальное время устройства: $currentDateTimePrompt. " +
                """Добавь в конец ответа скрытый тег: <reminder_action>{"action":"create","datetime":"YYYY-MM-DDTHH:mm","title":"...","note":"...","recurrence":"ONCE"}</reminder_action> """ +
                "Поле datetime указывай строго в локальном времени устройства (без Z и без UTC-сдвига). " +
                "В формате YYYY-MM-DDTHH:mm: HH — часы, mm — минуты. «через N минут» прибавляет N ТОЛЬКО к минутам mm (не к часам HH; при mm >= 60 переноси +1 в HH). «через N часов» прибавляет N к часам HH. " +
                "Отсчитывай «через N минут/часов», «сегодня», «завтра» от указанного времени$explicitHintPart " +
                "(допустимые recurrence: ONCE, DAILY, WEEKLY, MONTHLY, YEARLY; action: create, update, delete; для update/delete укажи id или matchTitle)."
        }

        fun buildCompactReminderInstructionBlock(
            currentDateTimePrompt: String,
            explicitTargetDateTimeHint: String? = null
        ): String {
            val explicitHintPart = if (!explicitTargetDateTimeHint.isNullOrBlank()) {
                " $explicitTargetDateTimeHint"
            } else {
                ""
            }
            return "$REMINDER_ACTION_MARKER Время: $currentDateTimePrompt. " +
                """В конец ответа добавь тег: <reminder_action>{"action":"create","datetime":"YYYY-MM-DDTHH:mm","title":"...","note":"","recurrence":"ONCE"}</reminder_action> """ +
                "datetime — локальное время (без UTC/Z).$explicitHintPart " +
                "(action: create|update|delete; recurrence: ONCE|DAILY|WEEKLY|MONTHLY|YEARLY)."
        }

        private const val STATIC_SYSTEM_PROMPT =
            "Ты — дружелюбный и точный помощник. Отвечай на русском языке естественно и по делу, при необходимости используй Markdown. " +
                "Учитывай переданный контекст памяти и беседы; не выводи служебные метки [ПАМЯТЬ], [/ПАМЯТЬ], [#IDX]."

        private const val STATIC_SYSTEM_PROMPT_NO_DIARY =
            "Ты — дружелюбный и точный помощник. Отвечай на русском языке естественно и по делу, при необходимости используй Markdown."

        private const val COMPACT_SYSTEM_PROMPT =
            "Ты помощник. Отвечай по-русски кратко и естественно. " +
                "Учитывай память при наличии; не выводи [ПАМЯТЬ], [#IDX]."

        private const val COMPACT_SYSTEM_PROMPT_NO_DIARY =
            "Ты помощник. Отвечай по-русски кратко и естественно."

        private const val REASONING_SYSTEM_PROMPT =
            "Отвечай по-русски точно и по делу. Учитывай память; не выводи [ПАМЯТЬ], [#IDX]."

        private const val REASONING_SYSTEM_PROMPT_NO_DIARY =
            "Отвечай по-русски точно и по делу."
    }
}
