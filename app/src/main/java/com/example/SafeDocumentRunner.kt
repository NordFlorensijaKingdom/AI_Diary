package com.example

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Безопасный исполнитель запросов с большими документами (до 500 000 символов)
 * в рамках жёсткого лимита сессии 4096 токенов LiteRT-LM (без Status Code: 8).
 *
 * Гарантии надёжности:
 * - Явная модель результатов `LlmCallResult` (`Success`, `EmptyOutput`, `Cancelled`, `Error`).
 * - Валидация очищенных чанков до вызова LLM (`SkippedEmptyChunk`).
 * - Экранирование внутритекстовых маркеров конца хода / спецтокенов (`sanitizeChunkForLlmInput`).
 * - Защита бюджета `maxOutputTokens` перед каждым вызовом (сначала урезается лишний контекст/перекрытие).
 * - 1 ретрай при `EmptyOutput` или сбое рантайма (`Status Code 13`) с упрощённым промптом,
 *   увеличенным в пределах бюджета `maxOutputTokens` и пересозданием сессии.
 * - Явные маркеры `[чанк X/N: пустой ответ модели]` и предупреждение пользователю вместо тихого пропуска.
 */
class SafeDocumentRunner private constructor(
    private val diaryStorage: DiaryStorage,
    private val dispatchCall: suspend (
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        maxOutputTokens: Int?,
        forceRecreateSession: Boolean,
        reuseSessionGroup: String?,
        historyTurns: List<ChatTurn>,
        memoryContext: String,
        fallbackUserMessage: String?,
        onPartialThinking: suspend (String) -> Unit,
        onPartialText: suspend (String) -> Unit
    ) -> LlmCallResult,
    private val onReleaseSession: () -> Unit = {},
    private val getMaxNumTokens: () -> Int = { TokenEstimator.MAX_CONTEXT_TOKENS },
    private val getThinkingEnabled: () -> Boolean = { false },
    private val alreadySanitizedStream: Boolean = false
) {

    constructor(
        diaryStorage: DiaryStorage,
        generate: suspend (
            systemInstruction: String,
            userMessage: String,
            onPartialText: suspend (String) -> Unit
        ) -> Result<LocalLlmManager.LlmGenerationResult>
    ) : this(
        diaryStorage = diaryStorage,
        dispatchCall = { _, systemInstruction, userMessage, _, _, _, _, memoryContext, fallbackUserMessage, _, onPartialText ->
            val effectiveSys = if (memoryContext.isNotBlank()) {
                "$systemInstruction\n\nФакты из памяти:\n$memoryContext"
            } else {
                systemInstruction
            }
            generate(effectiveSys, fallbackUserMessage ?: userMessage, onPartialText).fold(
                onSuccess = { gen ->
                    when {
                        gen.wasCancelled -> LlmCallResult.Cancelled
                        gen.text.isBlank() -> LlmCallResult.EmptyOutput(
                            rawLength = gen.text.length,
                            finishReason = "empty_eos",
                            metrics = gen.metrics
                        )
                        else -> LlmCallResult.Success(
                            text = gen.text,
                            finishReason = "stop",
                            metrics = gen.metrics,
                            rawLength = gen.text.length,
                            thinkingText = gen.thinkingText
                        )
                    }
                },
                onFailure = { err ->
                    LlmCallResult.Error(
                        code = LocalLlmManager.parseStatusCode(err.localizedMessage.orEmpty()),
                        message = err.localizedMessage ?: err.javaClass.simpleName,
                        cause = err
                    )
                }
            )
        }
    )

    constructor(
        diaryStorage: DiaryStorage,
        llmEngine: LocalLlmEngine
    ) : this(
        diaryStorage = diaryStorage,
        dispatchCall = { role, systemInstruction, userMessage, maxOutputTokens, forceRecreateSession, reuseSessionGroup, historyTurns, memoryContext, fallbackUserMessage, onPartialThinking, onPartialText ->
            llmEngine.generateCallForTaskWithTurns(
                role = role,
                systemInstruction = systemInstruction,
                userMessage = userMessage,
                historyTurns = historyTurns,
                memoryContext = memoryContext,
                fallbackUserMessage = fallbackUserMessage,
                maxOutputTokens = maxOutputTokens,
                forceRecreateSession = forceRecreateSession,
                reuseSessionGroup = reuseSessionGroup,
                onPartialThinking = onPartialThinking,
                onPartialText = onPartialText
            )
        },
        onReleaseSession = { llmEngine.releaseReusableSession() },
        getMaxNumTokens = { llmEngine.getEffectiveMaxNumTokens() },
        getThinkingEnabled = { llmEngine.getActiveEffectiveThinking() },
        alreadySanitizedStream = llmEngine is LocalLlmManager
    )

    enum class StepStatus(val logName: String) {
        OK("OK"),
        RETRIED_OK("RetriedOk"),
        SKIPPED_EMPTY_CHUNK("SkippedEmptyChunk"),
        EMPTY_AFTER_RETRY("EmptyAfterRetry"),
        ERROR("Error"),
        CANCELLED("Cancelled")
    }

    data class DocumentProcessingProgress(
        val stageLabel: String,
        val currentPart: Int,
        val totalParts: Int,
        val detailMessage: String
    )

    data class SafeRunResult(
        val text: String,
        val metrics: LocalLlmManager.LlmMetrics,
        val wasCancelled: Boolean,
        val usedMapReduce: Boolean,
        val chunkCount: Int,
        val peakEstimatedInputTokens: Int,
        val excludedHistoryForFit: Boolean,
        val reduceRounds: Int = 0,
        val chunksBeforeFilter: Int = chunkCount,
        val chunksAfterFilter: Int = chunkCount,
        val llmCallCount: Int = if (usedMapReduce) chunkCount + reduceRounds + 1 else 1,
        val preCompressMs: Long = 0L,
        val usedSelectiveMap: Boolean = false,
        val dedupSavedTokens: Int = 0,
        val dedupDroppedLines: Int = 0,
        val dedupDroppedClusters: Int = 0,
        val skippedEmptyChunks: Int = 0,
        val emptyAfterRetryChunks: Int = 0,
        val retriedSteps: Int = 0,
        val failedChunkMarkers: List<String> = emptyList(),
        val analysisSummaryBadge: String? = null,
        val thinkingText: String = "",
        val rawText: String = text,
        val rawLength: Int = rawText.length
    )

    internal data class QueryIntent(
        val isBrief: Boolean,
        val isDetailedCodeOrAudit: Boolean,
        val isFullDocumentSweep: Boolean
    )

    internal data class PreparedAttachmentsBundle(
        val text: String,
        val preCompressMs: Long,
        val removedNoiseLines: Int,
        val sectionCount: Int,
        val skeletonText: String,
        val fileNamesHeader: String
    )

    private data class CallExecutionOutcome(
        val result: LlmCallResult,
        val retryCount: Int,
        val finalEstTokens: Int,
        val finalMaxOutputTokens: Int,
        val elapsedMs: Long,
        val status: StepStatus
    )

    suspend fun run(
        systemInstruction: String,
        recentMessages: List<ChatMessage>,
        memoryBlock: String,
        attachments: List<AttachedFileDraft>,
        userQuery: String,
        includeDiaryInstructions: Boolean = true,
        remindersEnabled: Boolean = true,
        onProgress: suspend (DocumentProcessingProgress?) -> Unit = {},
        onPartialThinking: suspend (String) -> Unit = {},
        onPartialText: suspend (String) -> Unit = {}
    ): Result<SafeRunResult> = withContext(Dispatchers.Default) {
        val totalStartNs = System.nanoTime()
        var peakInputTokens = 0
        var retriedSteps = 0
        var skippedEmptyChunks = 0
        var emptyAfterRetryChunks = 0
        val failedChunkMarkers = mutableListOf<String>()

        val sanitizedStreamPartial: suspend (String) -> Unit = { partial ->
            if (partial.isNotEmpty()) {
                if (alreadySanitizedStream) {
                    onPartialText(partial)
                } else {
                    val parsed = ResponseSanitizer.splitThinkingAndAnswer(partial, isStreaming = true)
                    if (parsed.thinkingText.isNotEmpty()) {
                        onPartialThinking(parsed.thinkingText)
                    }
                    onPartialText(parsed.answerText)
                }
            }
        }

        // --- Обычный чат без вложений (с дедупликацией и динамическим бюджетом контекста) ---
        if (attachments.isEmpty()) {
            val activeMaxNumTokens = getMaxNumTokens()
            val rawReserveForInput = if (getThinkingEnabled()) {
                TokenEstimator.DEFAULT_RESERVE_OUTPUT_TOKENS
            } else {
                TokenEstimator.SIMPLE_MAX_OUTPUT_CAP
            }
            val reserveForInput = TokenEstimator.effectiveReserveOutputTokens(
                maxNumTokens = activeMaxNumTokens,
                requestedReserve = rawReserveForInput
            )
            val dedup = ContextDeduplicator.deduplicate(memoryBlock, recentMessages)
            val allocated = PromptBudgetAllocator.allocateDirectChat(
                systemInstruction = systemInstruction,
                memoryText = dedup.text,
                recentMessages = recentMessages,
                newUserMessage = userQuery,
                reserveOutputTokens = reserveForInput,
                maxMemoryTokens = DiaryStorage.MEMORY_READ_BUDGET_TOKENS,
                maxNumTokens = activeMaxNumTokens
            )
            peakInputTokens = allocated.estimatedInputTokens
            val directMaxOut = computeDynamicChatMaxOut(peakInputTokens)
            Log.d(
                TAG,
                "directBudget maxCtx=$activeMaxNumTokens thinking=${getThinkingEnabled()} estTokens=$peakInputTokens " +
                    "maxOut=$directMaxOut trimmed=${allocated.wasTrimmed} " +
                    "histIncluded=${allocated.includedHistoryCount} histDropped=${allocated.droppedHistoryCount} " +
                    "dedupSavedTok=${dedup.savedEstimatedTokens} dedupDroppedLines=${dedup.droppedLineCount} " +
                    "dedupDroppedClusters=${dedup.droppedClusterCount}"
            )
            val finalFallbackSys = buildFallbackFinalSystemPrompt(allocated.systemInstruction)
            val outcome = executeWithRetry(
                stage = "Final",
                chunkIndex = "direct",
                role = LlmTaskRole.CHAT_FINAL,
                systemInstruction = allocated.systemInstruction,
                fallbackSystemInstruction = finalFallbackSys,
                userMessage = allocated.currentTurnMessage,
                desiredMaxOutputTokens = directMaxOut,
                historyTurns = allocated.historyTurns,
                memoryContext = allocated.memoryContext,
                fallbackUserMessage = allocated.userMessage,
                onPartialThinking = onPartialThinking,
                onPartialText = sanitizedStreamPartial,
                stageType = TokenEstimator.PromptStage.DIRECT,
                precomputedEstTokens = peakInputTokens
            )
            retriedSteps += outcome.retryCount
            val totalMs = elapsedMsSince(totalStartNs)
            return@withContext when (val call = outcome.result) {
                is LlmCallResult.Cancelled -> Result.success(
                    SafeRunResult(
                        text = "",
                        metrics = LocalLlmManager.LlmMetrics(0L, totalMs, 0.0, 0),
                        wasCancelled = true,
                        usedMapReduce = false,
                        chunkCount = 0,
                        peakEstimatedInputTokens = peakInputTokens,
                        excludedHistoryForFit = allocated.droppedHistoryCount > 0,
                        llmCallCount = 1 + outcome.retryCount,
                        dedupSavedTokens = dedup.savedEstimatedTokens,
                        dedupDroppedLines = dedup.droppedLineCount,
                        dedupDroppedClusters = dedup.droppedClusterCount,
                        retriedSteps = retriedSteps,
                        analysisSummaryBadge = buildSummaryBadge(0, retriedSteps, 0)
                    )
                )
                is LlmCallResult.EmptyOutput -> Result.failure(
                    Exception("Модель вернула пустой ответ. Попробуйте переформулировать запрос.")
                )
                is LlmCallResult.Error -> Result.failure(
                    Exception(formatErrorMessage(call), call.cause)
                )
                is LlmCallResult.Success -> {
                    val untouchedRaw = call.rawOutput.ifEmpty { call.text }
                    val parsed = ResponseSanitizer.splitThinkingAndAnswer(untouchedRaw, isStreaming = false)
                    val hasReminderActions = remindersEnabled && ReminderActionParser.hasActionCandidate(untouchedRaw)
                    val clean = if (parsed.answerText.isBlank() && hasReminderActions) {
                        "Готово, обрабатываю напоминание."
                    } else {
                        parsed.answerText
                    }
                    val finalThinking = mergeThinkingTexts(call.thinkingText, parsed.thinkingText)
                    if (clean.isBlank()) {
                        Result.failure(Exception("Ответ модели после очистки служебных тегов оказался пуст."))
                    } else {
                        Result.success(
                            SafeRunResult(
                                text = clean,
                                metrics = call.metrics.copy(totalMs = totalMs),
                                wasCancelled = false,
                                usedMapReduce = false,
                                chunkCount = 0,
                                peakEstimatedInputTokens = peakInputTokens,
                                excludedHistoryForFit = allocated.droppedHistoryCount > 0,
                                llmCallCount = 1 + outcome.retryCount,
                                dedupSavedTokens = dedup.savedEstimatedTokens,
                                dedupDroppedLines = dedup.droppedLineCount,
                                dedupDroppedClusters = dedup.droppedClusterCount,
                                retriedSteps = retriedSteps,
                                analysisSummaryBadge = buildSummaryBadge(0, retriedSteps, 0),
                                thinkingText = finalThinking,
                                rawText = untouchedRaw,
                                rawLength = maxOf(call.rawLength, untouchedRaw.length)
                            )
                        )
                    }
                }
            }
        }

        // --- Запрос с вложениями (единый аккуратный пайплайн без режимов и подмены модели) ---
        val bundle = prepareCompressedAttachments(attachments)
        val combinedAttachmentsText = ResponseSanitizer.sanitizeChunkForLlmInput(bundle.text)
        if (!ResponseSanitizer.isMeaningfulChunk(combinedAttachmentsText, minMeaningfulChars = 1)) {
            onProgress(null)
            return@withContext Result.failure(
                Exception("В прикреплённых файлах не обнаружено читаемого текста.")
            )
        }

        val attachmentFileNames = attachments.map { it.fileName }
        val dedupWithAttachments = ContextDeduplicator.deduplicate(memoryBlock, recentMessages)
        val fullDirectPrompt = diaryStorage.buildChatUserMessage(
            recentMessages = recentMessages,
            newUserMessage = userQuery,
            memoryBlock = dedupWithAttachments.text,
            attachmentsBlock = combinedAttachmentsText,
            attachmentNames = attachmentFileNames
        )
        val fullDirectTokens = TokenEstimator.estimatePromptInputTokens(
            systemInstruction = systemInstruction,
            userMessage = fullDirectPrompt,
            stage = TokenEstimator.PromptStage.DIRECT
        )

        // Вариант 1: всё помещается в бюджет вместе с историей и дедуплицированной памятью
        val activeMaxCtx = getMaxNumTokens()
        val directInputCeiling = TokenEstimator.maxDirectInputTokensFor(activeMaxCtx)
        if (fullDirectTokens <= directInputCeiling) {
            peakInputTokens = fullDirectTokens
            val maxOut = computeDynamicChatMaxOut(fullDirectTokens)
            onProgress(null)
            val outcome = executeWithRetry(
                stage = "Final",
                chunkIndex = "direct_attach",
                role = LlmTaskRole.CHAT_FINAL,
                systemInstruction = systemInstruction,
                fallbackSystemInstruction = buildFallbackFinalSystemPrompt(systemInstruction),
                userMessage = fullDirectPrompt,
                desiredMaxOutputTokens = maxOut,
                reuseSessionGroup = null,
                onPartialThinking = onPartialThinking,
                onPartialText = sanitizedStreamPartial,
                stageType = TokenEstimator.PromptStage.DIRECT,
                precomputedEstTokens = fullDirectTokens
            )
            retriedSteps += outcome.retryCount
            val totalMs = elapsedMsSince(totalStartNs)
            val ttftMs = (outcome.result as? LlmCallResult.Success)?.metrics?.ttftMs ?: 0L
            val totalCalls = 1 + outcome.retryCount
            logRunStats(
                extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                preCompressMs = bundle.preCompressMs,
                chunksBeforeFilter = 1,
                chunksAfterFilter = 1,
                reduceRounds = 0,
                llmCallCount = totalCalls,
                peakTokens = peakInputTokens,
                ttftMs = ttftMs,
                avgChunkMs = totalMs,
                usedMapReduce = false,
                usedSelectiveMap = false,
                totalMs = totalMs,
                statusCode8 = (outcome.result as? LlmCallResult.Error)?.code == 8,
                removedNoiseLines = bundle.removedNoiseLines
            )
            return@withContext wrapFinalCallResult(
                outcome = outcome,
                totalMs = totalMs,
                usedMapReduce = false,
                chunkCount = 1,
                peakInputTokens = peakInputTokens,
                excludedHistoryForFit = false,
                reduceRounds = 0,
                chunksBeforeFilter = 1,
                chunksAfterFilter = 1,
                llmCallCount = totalCalls,
                preCompressMs = bundle.preCompressMs,
                usedSelectiveMap = false,
                dedupResult = dedupWithAttachments,
                skippedEmptyChunks = skippedEmptyChunks,
                emptyAfterRetryChunks = emptyAfterRetryChunks,
                retriedSteps = retriedSteps,
                failedChunkMarkers = failedChunkMarkers,
                ttftMs = ttftMs,
                avgChunkMs = 0L,
                remindersEnabled = remindersEnabled
            )
        }

        // Вариант 2: убираем длинный хвост истории и сжимаем память для прямого запроса
        val compactMemory = extractSanitizedMemoryForFinal(memoryBlock)
        val compactDirectPrompt = diaryStorage.buildChatUserMessage(
            recentMessages = emptyList(),
            newUserMessage = userQuery,
            memoryBlock = compactMemory,
            attachmentsBlock = combinedAttachmentsText,
            attachmentNames = attachmentFileNames
        )
        val compactDirectTokens = TokenEstimator.estimatePromptInputTokens(
            systemInstruction = systemInstruction,
            userMessage = compactDirectPrompt,
            stage = TokenEstimator.PromptStage.DIRECT
        )

        if (compactDirectTokens <= directInputCeiling) {
            peakInputTokens = compactDirectTokens
            val maxOut = computeDynamicChatMaxOut(compactDirectTokens)
            onProgress(
                DocumentProcessingProgress(
                    stageLabel = "Финал",
                    currentPart = 1,
                    totalParts = 1,
                    detailMessage = "Формирую ответ…"
                )
            )
            val outcome = executeWithRetry(
                stage = "Final",
                chunkIndex = "compact_attach",
                role = LlmTaskRole.CHAT_FINAL,
                systemInstruction = systemInstruction,
                fallbackSystemInstruction = buildFallbackFinalSystemPrompt(systemInstruction),
                userMessage = compactDirectPrompt,
                desiredMaxOutputTokens = maxOut,
                reuseSessionGroup = null,
                onPartialThinking = onPartialThinking,
                onPartialText = sanitizedStreamPartial,
                stageType = TokenEstimator.PromptStage.DIRECT,
                precomputedEstTokens = compactDirectTokens
            )
            onProgress(null)
            retriedSteps += outcome.retryCount
            val totalMs = elapsedMsSince(totalStartNs)
            val ttftMs = (outcome.result as? LlmCallResult.Success)?.metrics?.ttftMs ?: 0L
            val totalCalls = 1 + outcome.retryCount
            logRunStats(
                extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                preCompressMs = bundle.preCompressMs,
                chunksBeforeFilter = 1,
                chunksAfterFilter = 1,
                reduceRounds = 0,
                llmCallCount = totalCalls,
                peakTokens = peakInputTokens,
                ttftMs = ttftMs,
                avgChunkMs = totalMs,
                usedMapReduce = false,
                usedSelectiveMap = false,
                totalMs = totalMs,
                statusCode8 = (outcome.result as? LlmCallResult.Error)?.code == 8,
                removedNoiseLines = bundle.removedNoiseLines
            )
            return@withContext wrapFinalCallResult(
                outcome = outcome,
                totalMs = totalMs,
                usedMapReduce = false,
                chunkCount = 1,
                peakInputTokens = peakInputTokens,
                excludedHistoryForFit = true,
                reduceRounds = 0,
                chunksBeforeFilter = 1,
                chunksAfterFilter = 1,
                llmCallCount = totalCalls,
                preCompressMs = bundle.preCompressMs,
                usedSelectiveMap = false,
                dedupResult = null,
                skippedEmptyChunks = skippedEmptyChunks,
                emptyAfterRetryChunks = emptyAfterRetryChunks,
                retriedSteps = retriedSteps,
                failedChunkMarkers = failedChunkMarkers,
                ttftMs = ttftMs,
                avgChunkMs = 0L,
                remindersEnabled = remindersEnabled
            )
        }

        // Вариант 3: единый аккуратный Map-Reduce пайплайн
        val intent = detectQueryIntent(userQuery)
        val mapSystemPrompt = buildMapSystemPrompt(intent, includeDiaryInstructions = includeDiaryInstructions)
        val effectiveReserve = effectiveMapReserveTokens(intent)
        val maxMapSummaryChars = effectiveMaxMapSummaryChars(intent)
        val safeShortQuery = ResponseSanitizer.sanitizeChunkForLlmInput(userQuery.take(260))
        val fixedMapOverhead = TokenEstimator.estimateTokens(mapSystemPrompt) +
            TokenEstimator.estimateTokens(safeShortQuery) +
            TokenEstimator.estimateTokens(bundle.fileNamesHeader) +
            TokenEstimator.frameOverheadTokens(TokenEstimator.PromptStage.MAP) +
            96
        val maxChunkUpperCap = when {
            activeMaxCtx <= 1024 -> (activeMaxCtx - 240).coerceAtLeast(192)
            activeMaxCtx < 3072 -> (activeMaxCtx - 420).coerceAtLeast(320)
            activeMaxCtx <= TokenEstimator.MAX_CONTEXT_TOKENS -> 3150
            else -> (activeMaxCtx - 946).coerceIn(3150, 5600)
        }
        val minChunkFloor = minOf(900, (activeMaxCtx * 0.35).toInt().coerceAtLeast(140))
        val maxChunkTokens = (TokenEstimator.maxMapInputTokensForReserve(effectiveReserve, activeMaxCtx) - fixedMapOverhead)
            .coerceIn(minChunkFloor, maxChunkUpperCap.coerceAtLeast(minChunkFloor))

        val allChunks = chunkTextByBoundaries(
            text = combinedAttachmentsText,
            maxChunkTokens = maxChunkTokens,
            overlapTokens = DEFAULT_OVERLAP_TOKENS,
            overlapCharsOverride = DEFAULT_OVERLAP_CHARS
        )
        val selectiveBudgetTokens = if (allChunks.size >= 4) {
            (allChunks.size - 1) * maxChunkTokens
        } else {
            Int.MAX_VALUE
        }
        val selectedIndices = selectChunkIndicesForQuery(
            chunks = allChunks,
            userQuery = userQuery,
            intent = intent,
            maxTotalTokens = selectiveBudgetTokens
        )
        val usedSelectiveMap = selectedIndices.size < allChunks.size
        val selectedChunks = selectedIndices.map { it to allChunks[it] }

        val mapSummaries = mutableListOf<String>()
        val mapChunkTimesMs = mutableListOf<Long>()
        var reduceRoundsCompleted = 0
        var llmCallCount = 0

        try {
            // --- Этап MAP (без памяти дневника / #IDX / истории, с переиспользованием активной сессии в рамках бюджета) ---
            for ((seqPos, entry) in selectedChunks.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (origIndex, rawChunkText) = entry
                val stepNum = seqPos + 1
                val origPartNum = origIndex + 1
                val chunkLabel = "$stepNum/${selectedChunks.size}(#$origPartNum/${allChunks.size})"
                val cleanChunk = ResponseSanitizer.sanitizeChunkForLlmInput(rawChunkText).trim()

                // Валидация осмысленности чанка ДО вызова LiteRT-LM
                if (!ResponseSanitizer.isMeaningfulChunk(cleanChunk)) {
                    skippedEmptyChunks++
                    logStepDiagnostic(
                        stage = "Map",
                        chunkIndex = chunkLabel,
                        charsIn = cleanChunk.length,
                        estTokens = 0,
                        maxOutputTokens = 0,
                        elapsedMs = 0L,
                        rawLength = 0,
                        finishReason = "skipped_non_meaningful",
                        status = StepStatus.SKIPPED_EMPTY_CHUNK,
                        retryCount = 0
                    )
                    continue
                }

                onProgress(
                    DocumentProcessingProgress(
                        stageLabel = "Map",
                        currentPart = stepNum,
                        totalParts = selectedChunks.size,
                        detailMessage = if (usedSelectiveMap) {
                            "Читаю подходящие части: $stepNum из ${selectedChunks.size}"
                        } else {
                            "Читаю часть $stepNum из ${selectedChunks.size}"
                        }
                    )
                )

                val preparedChunk = trimChunkForOutputReserve(
                    systemPrompt = mapSystemPrompt,
                    partNum = origPartNum,
                    totalParts = allChunks.size,
                    chunkText = cleanChunk,
                    userQuery = safeShortQuery,
                    intent = intent,
                    desiredOutputTokens = effectiveReserve,
                    fileNamesHeader = bundle.fileNamesHeader
                )
                val mapUserPrompt = preparedChunk.userPrompt
                val estTokens = preparedChunk.estimatedInputTokens
                peakInputTokens = max(peakInputTokens, estTokens)

                val outcome = executeWithRetry(
                    stage = "Map",
                    chunkIndex = chunkLabel,
                    role = LlmTaskRole.DOCUMENT_MAP,
                    systemInstruction = mapSystemPrompt,
                    fallbackSystemInstruction = SIMPLE_MAP_SYSTEM_PROMPT,
                    userMessage = mapUserPrompt,
                    desiredMaxOutputTokens = preparedChunk.maxOutputTokens,
                    reuseSessionGroup = MAP_SESSION_GROUP,
                    onPartialThinking = {},
                    onPartialText = {},
                    stageType = TokenEstimator.PromptStage.MAP,
                    precomputedEstTokens = estTokens
                )
                mapChunkTimesMs.add(outcome.elapsedMs)
                llmCallCount += 1 + outcome.retryCount
                retriedSteps += outcome.retryCount

                when (val call = outcome.result) {
                    is LlmCallResult.Cancelled -> {
                        onProgress(null)
                        val totalMs = elapsedMsSince(totalStartNs)
                        val avgChunk = mapChunkTimesMs.averageOrZero()
                        return@withContext Result.success(
                            SafeRunResult(
                                text = "",
                                metrics = LocalLlmManager.LlmMetrics(0L, totalMs, 0.0, 0),
                                wasCancelled = true,
                                usedMapReduce = true,
                                chunkCount = allChunks.size,
                                peakEstimatedInputTokens = peakInputTokens,
                                excludedHistoryForFit = true,
                                reduceRounds = reduceRoundsCompleted,
                                chunksBeforeFilter = allChunks.size,
                                chunksAfterFilter = selectedChunks.size,
                                llmCallCount = llmCallCount,
                                preCompressMs = bundle.preCompressMs,
                                usedSelectiveMap = usedSelectiveMap,
                                skippedEmptyChunks = skippedEmptyChunks,
                                emptyAfterRetryChunks = emptyAfterRetryChunks,
                                retriedSteps = retriedSteps,
                                failedChunkMarkers = failedChunkMarkers.toList(),
                                analysisSummaryBadge = buildSummaryBadge(
                                    chunksBeforeFilter = allChunks.size,
                                    chunksAfterFilter = selectedChunks.size,
                                    llmCallCount = llmCallCount,
                                    ttftMs = 0L,
                                    avgChunkMs = avgChunk,
                                    totalMs = totalMs,
                                    skippedEmptyChunks = skippedEmptyChunks,
                                    retriedSteps = retriedSteps,
                                    emptyAfterRetryChunks = emptyAfterRetryChunks,
                                    includePerfMetrics = true
                                )
                            )
                        )
                    }
                    is LlmCallResult.Error -> {
                        val totalMs = elapsedMsSince(totalStartNs)
                        logRunStats(
                            extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                            preCompressMs = bundle.preCompressMs,
                            chunksBeforeFilter = allChunks.size,
                            chunksAfterFilter = selectedChunks.size,
                            reduceRounds = reduceRoundsCompleted,
                            llmCallCount = llmCallCount,
                            peakTokens = peakInputTokens,
                            ttftMs = 0L,
                            avgChunkMs = mapChunkTimesMs.averageOrZero(),
                            usedMapReduce = true,
                            usedSelectiveMap = usedSelectiveMap,
                            totalMs = totalMs,
                            statusCode8 = call.code == 8,
                            removedNoiseLines = bundle.removedNoiseLines
                        )
                        onProgress(null)
                        return@withContext Result.failure(Exception(formatErrorMessage(call), call.cause))
                    }
                    is LlmCallResult.EmptyOutput -> {
                        emptyAfterRetryChunks++
                        val marker = "[чанк $origPartNum/${allChunks.size}: пустой ответ модели]"
                        failedChunkMarkers.add(marker)
                        mapSummaries.add(marker)
                    }
                    is LlmCallResult.Success -> {
                        val summary = ResponseSanitizer.sanitizeAssistantOutput(call.text, isStreaming = false)
                            .trim()
                            .take(maxMapSummaryChars)
                        if (summary.isNotEmpty()) {
                            mapSummaries.add("[Часть $origPartNum/${allChunks.size}]\n$summary")
                        } else {
                            emptyAfterRetryChunks++
                            val marker = "[чанк $origPartNum/${allChunks.size}: пустой ответ модели]"
                            failedChunkMarkers.add(marker)
                            mapSummaries.add(marker)
                        }
                    }
                }
            }

            // Если абсолютно все выбранные чанки были пустыми / нечитаемыми
            if (mapSummaries.isEmpty()) {
                onProgress(null)
                return@withContext Result.failure(
                    Exception("В выбранных фрагментах документа не найдено осмысленного текста (пропущено пустых чанков: $skippedEmptyChunks).")
                )
            }

            // --- Этап REDUCE (пропускается, если выжимки уже помещаются в Финал) ---
            var reducedNotes: List<String> = mapSummaries
            var reduceRound = 1
            val maxReducePasses = MAX_REDUCE_ROUNDS
            val reduceSystemPrompt = buildReduceSystemPrompt(intent, includeDiaryInstructions = includeDiaryInstructions)
            val finalSkeleton = bundle.skeletonText
            val maxReduceUpperCap = when {
                activeMaxCtx <= 1024 -> (activeMaxCtx - 240).coerceAtLeast(192)
                activeMaxCtx < 3072 -> (activeMaxCtx - 420).coerceAtLeast(320)
                activeMaxCtx <= TokenEstimator.MAX_CONTEXT_TOKENS -> 3150
                else -> (activeMaxCtx - 1024).coerceIn(3150, 5400)
            }
            val minReduceFloor = minOf(900, (activeMaxCtx * 0.35).toInt().coerceAtLeast(140))
            val maxReduceBatchInput = (TokenEstimator.maxReduceInputTokensFor(activeMaxCtx) -
                TokenEstimator.estimateTokens(reduceSystemPrompt) -
                TokenEstimator.estimateTokens(safeShortQuery) -
                TokenEstimator.frameOverheadTokens(TokenEstimator.PromptStage.REDUCE) -
                96).coerceIn(minReduceFloor, maxReduceUpperCap.coerceAtLeast(minReduceFloor))

            while (reducedNotes.isNotEmpty() &&
                !fitsFinalAnswerBudget(
                    systemInstruction = systemInstruction,
                    compactMemory = compactMemory,
                    notes = reducedNotes,
                    userQuery = userQuery,
                    fileNamesHeader = bundle.fileNamesHeader,
                    documentSkeleton = finalSkeleton
                )
            ) {
                currentCoroutineContext().ensureActive()
                val batches = groupNotesIntoBatches(reducedNotes, maxReduceBatchInput)
                val nextNotes = mutableListOf<String>()
                reduceRoundsCompleted = reduceRound

                for (bIdx in batches.indices) {
                    currentCoroutineContext().ensureActive()
                    val partNum = bIdx + 1
                    val reduceLabel = "R$reduceRound:$partNum/${batches.size}"
                    onProgress(
                        DocumentProcessingProgress(
                            stageLabel = "Reduce",
                            currentPart = partNum,
                            totalParts = batches.size,
                            detailMessage = "Объединяю заметки: шаг $reduceRound · часть $partNum из ${batches.size}"
                        )
                    )

                    val reduceUserPrompt = buildReduceUserPrompt(
                        batchNum = partNum,
                        totalBatches = batches.size,
                        notesBatch = batches[bIdx],
                        userQuery = safeShortQuery,
                        fileNamesHeader = bundle.fileNamesHeader
                    )
                    val estTokens = TokenEstimator.estimatePromptInputTokens(
                        systemInstruction = reduceSystemPrompt,
                        userMessage = reduceUserPrompt,
                        stage = TokenEstimator.PromptStage.REDUCE
                    )
                    val safeReduceOut = computeSafeOutputTokens(
                        estInputTokens = estTokens,
                        desiredOutputTokens = TokenEstimator.REDUCE_RESERVE_OUTPUT_TOKENS
                    )
                    peakInputTokens = max(peakInputTokens, estTokens)

                    val outcome = executeWithRetry(
                        stage = "Reduce",
                        chunkIndex = reduceLabel,
                        role = LlmTaskRole.DOCUMENT_REDUCE,
                        systemInstruction = reduceSystemPrompt,
                        fallbackSystemInstruction = SIMPLE_REDUCE_SYSTEM_PROMPT,
                        userMessage = reduceUserPrompt,
                        desiredMaxOutputTokens = safeReduceOut,
                        reuseSessionGroup = REDUCE_SESSION_GROUP,
                        onPartialThinking = {},
                        onPartialText = {},
                        stageType = TokenEstimator.PromptStage.REDUCE,
                        precomputedEstTokens = estTokens
                    )
                    llmCallCount += 1 + outcome.retryCount
                    retriedSteps += outcome.retryCount

                    when (val call = outcome.result) {
                        is LlmCallResult.Cancelled -> {
                            onProgress(null)
                            val totalMs = elapsedMsSince(totalStartNs)
                            return@withContext Result.success(
                                SafeRunResult(
                                    text = "",
                                    metrics = LocalLlmManager.LlmMetrics(0L, totalMs, 0.0, 0),
                                    wasCancelled = true,
                                    usedMapReduce = true,
                                    chunkCount = allChunks.size,
                                    peakEstimatedInputTokens = peakInputTokens,
                                    excludedHistoryForFit = true,
                                    reduceRounds = reduceRoundsCompleted,
                                    chunksBeforeFilter = allChunks.size,
                                    chunksAfterFilter = selectedChunks.size,
                                    llmCallCount = llmCallCount,
                                    preCompressMs = bundle.preCompressMs,
                                    usedSelectiveMap = usedSelectiveMap,
                                    skippedEmptyChunks = skippedEmptyChunks,
                                    emptyAfterRetryChunks = emptyAfterRetryChunks,
                                    retriedSteps = retriedSteps,
                                    failedChunkMarkers = failedChunkMarkers.toList(),
                                    analysisSummaryBadge = buildSummaryBadge(
                                        chunksBeforeFilter = allChunks.size,
                                        chunksAfterFilter = selectedChunks.size,
                                        llmCallCount = llmCallCount,
                                        ttftMs = 0L,
                                        avgChunkMs = mapChunkTimesMs.averageOrZero(),
                                        totalMs = totalMs,
                                        skippedEmptyChunks = skippedEmptyChunks,
                                        retriedSteps = retriedSteps,
                                        emptyAfterRetryChunks = emptyAfterRetryChunks,
                                        includePerfMetrics = true
                                    )
                                )
                            )
                        }
                        is LlmCallResult.Error -> {
                            val totalMs = elapsedMsSince(totalStartNs)
                            logRunStats(
                                extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                                preCompressMs = bundle.preCompressMs,
                                chunksBeforeFilter = allChunks.size,
                                chunksAfterFilter = selectedChunks.size,
                                reduceRounds = reduceRoundsCompleted,
                                llmCallCount = llmCallCount,
                                peakTokens = peakInputTokens,
                                ttftMs = 0L,
                                avgChunkMs = mapChunkTimesMs.averageOrZero(),
                                usedMapReduce = true,
                                usedSelectiveMap = usedSelectiveMap,
                                totalMs = totalMs,
                                statusCode8 = call.code == 8,
                                removedNoiseLines = bundle.removedNoiseLines
                            )
                            onProgress(null)
                            return@withContext Result.failure(Exception(formatErrorMessage(call), call.cause))
                        }
                        is LlmCallResult.EmptyOutput -> {
                            emptyAfterRetryChunks++
                            val marker = "[сводка $partNum/${batches.size}: пустой ответ модели]"
                            failedChunkMarkers.add(marker)
                            val batchFallback = PromptBudgetAllocator.trimToTokenBudget(
                                batches[bIdx].joinToString("\n"),
                                280
                            )
                            nextNotes.add(if (batchFallback.isNotBlank()) "$marker\n$batchFallback" else marker)
                        }
                        is LlmCallResult.Success -> {
                            val merged = ResponseSanitizer.sanitizeAssistantOutput(call.text, isStreaming = false)
                                .trim()
                                .take(MAX_REDUCE_OUTPUT_CHARS)
                            if (merged.isNotEmpty()) {
                                nextNotes.add(merged)
                            } else {
                                emptyAfterRetryChunks++
                                val marker = "[сводка $partNum/${batches.size}: пустой ответ модели]"
                                failedChunkMarkers.add(marker)
                                nextNotes.add(marker)
                            }
                        }
                    }
                }

                // Защита от зацикливания, если модель слабо уплотнила заметки
                val prevTotalLen = reducedNotes.sumOf { it.length }
                val nextTotalLen = nextNotes.sumOf { it.length }
                reducedNotes = if (nextNotes.isEmpty()) {
                    emptyList()
                } else if (nextTotalLen >= (prevTotalLen * 0.9).toInt() && nextNotes.size == 1) {
                    val budgetTokens = max(300, directInputCeiling - 500)
                    listOf(PromptBudgetAllocator.trimToTokenBudget(nextNotes.first(), budgetTokens))
                } else {
                    nextNotes
                }
                reduceRound++
                if (reduceRound > maxReducePasses) {
                    val safeFinal = fitFinalPromptWithinBudget(
                        systemInstruction = systemInstruction,
                        compactMemory = compactMemory,
                        notes = reducedNotes,
                        userQuery = userQuery,
                        fileNamesHeader = bundle.fileNamesHeader,
                        documentSkeleton = finalSkeleton
                    )
                    reducedNotes = listOf(safeFinal.second)
                    break
                }
            }

            // --- Финальный ответ пользователю (с памятью дневника и стримингом) ---
            currentCoroutineContext().ensureActive()
            onProgress(
                DocumentProcessingProgress(
                    stageLabel = "Финал",
                    currentPart = 1,
                    totalParts = 1,
                    detailMessage = "Формирую ответ…"
                )
            )

            val (safeMemoryForFinal, safeReducedSummary) = fitFinalPromptWithinBudget(
                systemInstruction = systemInstruction,
                compactMemory = compactMemory,
                notes = reducedNotes,
                userQuery = userQuery,
                fileNamesHeader = bundle.fileNamesHeader,
                documentSkeleton = finalSkeleton
            )
            val safeFinalQuery = PromptBudgetAllocator.trimToTokenBudget(
                userQuery.trim(),
                (directInputCeiling * 0.45).toInt().coerceAtLeast(180)
            )
            val finalPrompt = buildFinalUserPrompt(
                compactMemory = safeMemoryForFinal,
                synthesizedNotes = safeReducedSummary,
                userQuery = safeFinalQuery,
                fileNamesHeader = bundle.fileNamesHeader,
                documentSkeleton = finalSkeleton
            )
            val finalEst = TokenEstimator.estimatePromptInputTokens(
                systemInstruction = systemInstruction,
                userMessage = finalPrompt,
                stage = TokenEstimator.PromptStage.FINAL
            )
            val finalMaxOut = computeDynamicChatMaxOut(finalEst)
            peakInputTokens = max(peakInputTokens, finalEst)

            val finalOutcome = executeWithRetry(
                stage = "Final",
                chunkIndex = "final",
                role = LlmTaskRole.CHAT_FINAL,
                systemInstruction = systemInstruction,
                fallbackSystemInstruction = buildFallbackFinalSystemPrompt(systemInstruction),
                userMessage = finalPrompt,
                desiredMaxOutputTokens = finalMaxOut,
                reuseSessionGroup = null,
                onPartialThinking = onPartialThinking,
                onPartialText = sanitizedStreamPartial,
                stageType = TokenEstimator.PromptStage.FINAL,
                precomputedEstTokens = finalEst
            )
            llmCallCount += 1 + finalOutcome.retryCount
            retriedSteps += finalOutcome.retryCount
            onProgress(null)

            val totalMs = elapsedMsSince(totalStartNs)
            val ttftMs = (finalOutcome.result as? LlmCallResult.Success)?.metrics?.ttftMs ?: 0L
            val avgChunkMs = mapChunkTimesMs.averageOrZero()
            logRunStats(
                extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                preCompressMs = bundle.preCompressMs,
                chunksBeforeFilter = allChunks.size,
                chunksAfterFilter = selectedChunks.size,
                reduceRounds = reduceRoundsCompleted,
                llmCallCount = llmCallCount,
                peakTokens = peakInputTokens,
                ttftMs = ttftMs,
                avgChunkMs = avgChunkMs,
                usedMapReduce = true,
                usedSelectiveMap = usedSelectiveMap,
                totalMs = totalMs,
                statusCode8 = (finalOutcome.result as? LlmCallResult.Error)?.code == 8,
                removedNoiseLines = bundle.removedNoiseLines
            )

            wrapFinalCallResult(
                outcome = finalOutcome,
                totalMs = totalMs,
                usedMapReduce = true,
                chunkCount = allChunks.size,
                peakInputTokens = peakInputTokens,
                excludedHistoryForFit = true,
                reduceRounds = reduceRoundsCompleted,
                chunksBeforeFilter = allChunks.size,
                chunksAfterFilter = selectedChunks.size,
                llmCallCount = llmCallCount,
                preCompressMs = bundle.preCompressMs,
                usedSelectiveMap = usedSelectiveMap,
                dedupResult = null,
                skippedEmptyChunks = skippedEmptyChunks,
                emptyAfterRetryChunks = emptyAfterRetryChunks,
                retriedSteps = retriedSteps,
                failedChunkMarkers = failedChunkMarkers,
                ttftMs = ttftMs,
                avgChunkMs = avgChunkMs,
                remindersEnabled = remindersEnabled
            )
        } catch (c: CancellationException) {
            onProgress(null)
            throw c
        } catch (e: Exception) {
            onProgress(null)
            logRunStats(
                extractTotalMs = attachments.sumOf { it.extractionTimeMs },
                preCompressMs = bundle.preCompressMs,
                chunksBeforeFilter = allChunks.size,
                chunksAfterFilter = selectedChunks.size,
                reduceRounds = reduceRoundsCompleted,
                llmCallCount = llmCallCount,
                peakTokens = peakInputTokens,
                ttftMs = 0L,
                avgChunkMs = mapChunkTimesMs.averageOrZero(),
                usedMapReduce = true,
                usedSelectiveMap = usedSelectiveMap,
                totalMs = elapsedMsSince(totalStartNs),
                statusCode8 = isStatusCode8(e),
                removedNoiseLines = bundle.removedNoiseLines
            )
            Result.failure(e)
        } finally {
            onReleaseSession()
        }
    }

    private suspend fun executeWithRetry(
        stage: String,
        chunkIndex: String,
        role: LlmTaskRole,
        systemInstruction: String,
        fallbackSystemInstruction: String,
        userMessage: String,
        desiredMaxOutputTokens: Int,
        reuseSessionGroup: String? = null,
        historyTurns: List<ChatTurn> = emptyList(),
        memoryContext: String = "",
        fallbackUserMessage: String? = null,
        onPartialThinking: suspend (String) -> Unit = {},
        onPartialText: suspend (String) -> Unit,
        stageType: TokenEstimator.PromptStage = TokenEstimator.PromptStage.FINAL,
        precomputedEstTokens: Int? = null
    ): CallExecutionOutcome {
        val estFirst = precomputedEstTokens
            ?: TokenEstimator.estimatePromptInputTokens(systemInstruction, fallbackUserMessage ?: userMessage, stageType)
        val firstMaxOut = computeSafeOutputTokens(estFirst, desiredMaxOutputTokens)
        val firstStartNs = System.nanoTime()
        val firstResult = dispatchCall(
            role,
            systemInstruction,
            userMessage,
            firstMaxOut,
            false,
            reuseSessionGroup,
            historyTurns,
            memoryContext,
            fallbackUserMessage,
            onPartialThinking,
            onPartialText
        )
        val firstElapsedMs = elapsedMsSince(firstStartNs)

        val shouldRetry = when (firstResult) {
            is LlmCallResult.EmptyOutput -> true
            is LlmCallResult.Error -> firstResult.code == STATUS_CODE_RUNTIME_FAILURE
            is LlmCallResult.Success, is LlmCallResult.Cancelled -> false
        }

        if (!shouldRetry) {
            val (rawLen, finishReason, status) = when (firstResult) {
                is LlmCallResult.Success -> Triple(firstResult.rawLength, firstResult.finishReason ?: "stop", StepStatus.OK)
                is LlmCallResult.Cancelled -> Triple(0, "cancelled", StepStatus.CANCELLED)
                is LlmCallResult.Error -> Triple(0, "error_${firstResult.code ?: "unknown"}", StepStatus.ERROR)
                is LlmCallResult.EmptyOutput -> Triple(firstResult.rawLength, firstResult.finishReason ?: "empty", StepStatus.EMPTY_AFTER_RETRY)
            }
            logStepDiagnostic(
                stage = stage,
                chunkIndex = chunkIndex,
                charsIn = userMessage.length,
                estTokens = estFirst,
                maxOutputTokens = firstMaxOut,
                elapsedMs = firstElapsedMs,
                rawLength = rawLen,
                finishReason = finishReason,
                status = status,
                retryCount = 0
            )
            return CallExecutionOutcome(
                result = firstResult,
                retryCount = 0,
                finalEstTokens = estFirst,
                finalMaxOutputTokens = firstMaxOut,
                elapsedMs = firstElapsedMs,
                status = status
            )
        }

        // Логируем первую неудачную попытку перед ретраем
        val firstReason = when (firstResult) {
            is LlmCallResult.EmptyOutput -> firstResult.finishReason ?: "empty_eos"
            is LlmCallResult.Error -> "error_${firstResult.code ?: "runtime"}"
            else -> "retry"
        }
        val firstRawLen = (firstResult as? LlmCallResult.EmptyOutput)?.rawLength ?: 0
        logStepDiagnostic(
            stage = stage,
            chunkIndex = chunkIndex,
            charsIn = userMessage.length,
            estTokens = estFirst,
            maxOutputTokens = firstMaxOut,
            elapsedMs = firstElapsedMs,
            rawLength = firstRawLen,
            finishReason = firstReason,
            status = StepStatus.EMPTY_AFTER_RETRY,
            retryCount = 0
        )

        // 1 ретрай: упрощённый системный промпт + увеличенный в пределах бюджета maxOutputTokens + пересоздание сессии
        val activeMaxNumTokens = getMaxNumTokens()
        val safeTemplateTokens = TokenEstimator.effectiveSafetyTemplateTokens(activeMaxNumTokens)
        val canKeepHistoryOnRetry = firstResult is LlmCallResult.EmptyOutput && historyTurns.isNotEmpty()
        val fallbackSysTokens = TokenEstimator.estimateTokens(fallbackSystemInstruction)
        val retryHistoryTurns = if (canKeepHistoryOnRetry) historyTurns else emptyList()
        val retryUserForEst = if (canKeepHistoryOnRetry) (fallbackUserMessage ?: userMessage) else userMessage
        val retryEst = TokenEstimator.estimatePromptInputTokens(fallbackSystemInstruction, retryUserForEst, stageType)
        val increasedDesiredOut = (firstMaxOut + RETRY_OUTPUT_BOOST_TOKENS)
            .coerceAtMost(activeMaxNumTokens / 2)
        val retryMaxOut = computeSafeOutputTokens(retryEst, increasedDesiredOut)
        val keepHistoryFits = canKeepHistoryOnRetry &&
            (retryEst + retryMaxOut + safeTemplateTokens <= activeMaxNumTokens)
        val finalRetryHistoryTurns = if (keepHistoryFits) retryHistoryTurns else emptyList()
        val baseRetryUserMessage = userMessage
        val baseRetryEst = if (keepHistoryFits) {
            retryEst
        } else {
            TokenEstimator.estimatePromptInputTokens(fallbackSystemInstruction, baseRetryUserMessage, stageType)
        }
        val baseRetryMaxOut = computeSafeOutputTokens(baseRetryEst, increasedDesiredOut)
        val retryUserMessage = if (baseRetryEst + baseRetryMaxOut + safeTemplateTokens > activeMaxNumTokens) {
            val allowedUserTokens = (activeMaxNumTokens -
                fallbackSysTokens -
                baseRetryMaxOut -
                safeTemplateTokens -
                TokenEstimator.frameOverheadTokens(stageType) - 24).coerceAtLeast(180)
            PromptBudgetAllocator.trimToTokenBudget(baseRetryUserMessage, allowedUserTokens)
        } else {
            baseRetryUserMessage
        }
        val finalRetryEst = if (retryUserMessage === baseRetryUserMessage) {
            baseRetryEst
        } else {
            TokenEstimator.estimatePromptInputTokens(fallbackSystemInstruction, retryUserMessage, stageType)
        }
        val finalRetryMaxOut = computeSafeOutputTokens(finalRetryEst, baseRetryMaxOut)
        val retryFallbackUserMessage = when {
            keepHistoryFits && retryUserMessage === baseRetryUserMessage -> fallbackUserMessage
            retryUserMessage === baseRetryUserMessage && finalRetryHistoryTurns.isEmpty() -> retryUserMessage
            else -> retryUserMessage
        }

        val retryStartNs = System.nanoTime()
        val retryResult = dispatchCall(
            role,
            fallbackSystemInstruction,
            retryUserMessage,
            finalRetryMaxOut,
            true,
            null,
            finalRetryHistoryTurns,
            memoryContext,
            retryFallbackUserMessage,
            onPartialThinking,
            onPartialText
        )
        val retryElapsedMs = elapsedMsSince(retryStartNs)

        val (retryRawLen, retryFinish, retryStatus) = when (retryResult) {
            is LlmCallResult.Success -> Triple(retryResult.rawLength, retryResult.finishReason ?: "stop", StepStatus.RETRIED_OK)
            is LlmCallResult.EmptyOutput -> Triple(retryResult.rawLength, retryResult.finishReason ?: "empty_eos", StepStatus.EMPTY_AFTER_RETRY)
            is LlmCallResult.Cancelled -> Triple(0, "cancelled", StepStatus.CANCELLED)
            is LlmCallResult.Error -> Triple(0, "error_${retryResult.code ?: "unknown"}", StepStatus.ERROR)
        }
        logStepDiagnostic(
            stage = stage,
            chunkIndex = chunkIndex,
            charsIn = retryUserMessage.length,
            estTokens = finalRetryEst,
            maxOutputTokens = finalRetryMaxOut,
            elapsedMs = retryElapsedMs,
            rawLength = retryRawLen,
            finishReason = retryFinish,
            status = retryStatus,
            retryCount = 1
        )

        return CallExecutionOutcome(
            result = retryResult,
            retryCount = 1,
            finalEstTokens = finalRetryEst,
            finalMaxOutputTokens = finalRetryMaxOut,
            elapsedMs = firstElapsedMs + retryElapsedMs,
            status = retryStatus
        )
    }

    private fun wrapFinalCallResult(
        outcome: CallExecutionOutcome,
        totalMs: Long,
        usedMapReduce: Boolean,
        chunkCount: Int,
        peakInputTokens: Int,
        excludedHistoryForFit: Boolean,
        reduceRounds: Int,
        chunksBeforeFilter: Int,
        chunksAfterFilter: Int,
        llmCallCount: Int,
        preCompressMs: Long,
        usedSelectiveMap: Boolean,
        dedupResult: DeduplicationResult?,
        skippedEmptyChunks: Int,
        emptyAfterRetryChunks: Int,
        retriedSteps: Int,
        failedChunkMarkers: List<String>,
        ttftMs: Long,
        avgChunkMs: Long,
        remindersEnabled: Boolean = true
    ): Result<SafeRunResult> {
        val summaryBadge = buildSummaryBadge(
            chunksBeforeFilter = chunksBeforeFilter,
            chunksAfterFilter = chunksAfterFilter,
            llmCallCount = llmCallCount,
            ttftMs = ttftMs,
            avgChunkMs = avgChunkMs,
            totalMs = totalMs,
            skippedEmptyChunks = skippedEmptyChunks,
            retriedSteps = retriedSteps,
            emptyAfterRetryChunks = emptyAfterRetryChunks,
            includePerfMetrics = true
        )
        return when (val call = outcome.result) {
            is LlmCallResult.Cancelled -> Result.success(
                SafeRunResult(
                    text = "",
                    metrics = LocalLlmManager.LlmMetrics(0L, totalMs, 0.0, 0),
                    wasCancelled = true,
                    usedMapReduce = usedMapReduce,
                    chunkCount = chunkCount,
                    peakEstimatedInputTokens = peakInputTokens,
                    excludedHistoryForFit = excludedHistoryForFit,
                    reduceRounds = reduceRounds,
                    chunksBeforeFilter = chunksBeforeFilter,
                    chunksAfterFilter = chunksAfterFilter,
                    llmCallCount = llmCallCount,
                    preCompressMs = preCompressMs,
                    usedSelectiveMap = usedSelectiveMap,
                    dedupSavedTokens = dedupResult?.savedEstimatedTokens ?: 0,
                    dedupDroppedLines = dedupResult?.droppedLineCount ?: 0,
                    dedupDroppedClusters = dedupResult?.droppedClusterCount ?: 0,
                    skippedEmptyChunks = skippedEmptyChunks,
                    emptyAfterRetryChunks = emptyAfterRetryChunks,
                    retriedSteps = retriedSteps,
                    failedChunkMarkers = failedChunkMarkers.toList(),
                    analysisSummaryBadge = summaryBadge
                )
            )
            is LlmCallResult.EmptyOutput -> Result.failure(
                Exception("Модель вернула пустой ответ после повторной попытки.")
            )
            is LlmCallResult.Error -> Result.failure(
                Exception(formatErrorMessage(call), call.cause)
            )
            is LlmCallResult.Success -> {
                val untouchedRaw = call.rawOutput.ifEmpty { call.text }
                val parsed = ResponseSanitizer.splitThinkingAndAnswer(untouchedRaw, isStreaming = false)
                val hasReminderActions = remindersEnabled && ReminderActionParser.hasActionCandidate(untouchedRaw)
                val cleaned = if (parsed.answerText.isBlank() && hasReminderActions) {
                    "Готово, обрабатываю напоминание."
                } else {
                    parsed.answerText
                }
                val finalThinking = mergeThinkingTexts(call.thinkingText, parsed.thinkingText)
                if (cleaned.isBlank()) {
                    Result.failure(
                        Exception("Финальный ответ модели после очистки служебных тегов оказался пуст.")
                    )
                } else {
                    val finalWithWarning = if (emptyAfterRetryChunks > 0) {
                        "⚠️ Часть документа не удалось прочитать ($emptyAfterRetryChunks).\n\n$cleaned"
                    } else {
                        cleaned
                    }
                    Result.success(
                        SafeRunResult(
                            text = finalWithWarning,
                            metrics = call.metrics.copy(totalMs = totalMs),
                            wasCancelled = false,
                            usedMapReduce = usedMapReduce,
                            chunkCount = chunkCount,
                            peakEstimatedInputTokens = peakInputTokens,
                            excludedHistoryForFit = excludedHistoryForFit,
                            reduceRounds = reduceRounds,
                            chunksBeforeFilter = chunksBeforeFilter,
                            chunksAfterFilter = chunksAfterFilter,
                            llmCallCount = llmCallCount,
                            preCompressMs = preCompressMs,
                            usedSelectiveMap = usedSelectiveMap,
                            dedupSavedTokens = dedupResult?.savedEstimatedTokens ?: 0,
                            dedupDroppedLines = dedupResult?.droppedLineCount ?: 0,
                            dedupDroppedClusters = dedupResult?.droppedClusterCount ?: 0,
                            skippedEmptyChunks = skippedEmptyChunks,
                            emptyAfterRetryChunks = emptyAfterRetryChunks,
                            retriedSteps = retriedSteps,
                            failedChunkMarkers = failedChunkMarkers.toList(),
                            analysisSummaryBadge = summaryBadge,
                            thinkingText = finalThinking,
                            rawText = untouchedRaw,
                            rawLength = maxOf(call.rawLength, untouchedRaw.length)
                        )
                    )
                }
            }
        }
    }

    private data class PreparedMapPrompt(
        val userPrompt: String,
        val maxOutputTokens: Int,
        val estimatedInputTokens: Int
    )

    private fun trimChunkForOutputReserve(
        systemPrompt: String,
        partNum: Int,
        totalParts: Int,
        chunkText: String,
        userQuery: String,
        intent: QueryIntent,
        desiredOutputTokens: Int,
        fileNamesHeader: String = ""
    ): PreparedMapPrompt {
        val activeMaxCtx = getMaxNumTokens()
        var currentChunk = chunkText
        var prompt = buildMapUserPrompt(
            partNum = partNum,
            totalParts = totalParts,
            chunkText = currentChunk,
            userQuery = userQuery,
            intent = intent,
            fileNamesHeader = fileNamesHeader
        )
        var est = TokenEstimator.estimatePromptInputTokens(
            systemInstruction = systemPrompt,
            userMessage = prompt,
            stage = TokenEstimator.PromptStage.MAP
        )
        val maxAllowedInput = TokenEstimator.maxMapInputTokensForReserve(desiredOutputTokens, activeMaxCtx)
        if (est > maxAllowedInput) {
            val overhead = (est - TokenEstimator.estimateTokens(currentChunk)).coerceAtLeast(120)
            val allowedChunkTokens = (maxAllowedInput - overhead - 16).coerceAtLeast(240)
            currentChunk = PromptBudgetAllocator.trimToTokenBudget(currentChunk, allowedChunkTokens)
            prompt = buildMapUserPrompt(
                partNum = partNum,
                totalParts = totalParts,
                chunkText = currentChunk,
                userQuery = userQuery,
                intent = intent,
                fileNamesHeader = fileNamesHeader
            )
            est = TokenEstimator.estimatePromptInputTokens(
                systemInstruction = systemPrompt,
                userMessage = prompt,
                stage = TokenEstimator.PromptStage.MAP
            )
        }
        val safeOut = computeSafeOutputTokens(est, desiredOutputTokens)
        return PreparedMapPrompt(
            userPrompt = prompt,
            maxOutputTokens = safeOut,
            estimatedInputTokens = est
        )
    }

    private fun computeDynamicChatMaxOut(estInputTokens: Int): Int {
        val dynamic = TokenEstimator.computeDynamicMaxOutputTokens(
            maxNumTokens = getMaxNumTokens(),
            estInputTokens = estInputTokens,
            thinkingEnabled = getThinkingEnabled()
        )
        return computeSafeOutputTokens(estInputTokens, dynamic)
    }

    private fun computeSafeOutputTokens(estInputTokens: Int, desiredOutputTokens: Int): Int {
        val maxCtx = getMaxNumTokens()
        val safeTemplate = TokenEstimator.effectiveSafetyTemplateTokens(maxCtx)
        val available = maxCtx - estInputTokens - safeTemplate
        return minOf(desiredOutputTokens, available).coerceAtLeast(MIN_SAFE_OUTPUT_TOKENS)
    }

    private fun mergeThinkingTexts(channelThought: String, inlineThought: String): String {
        val ch = channelThought.trim()
        val inl = inlineThought.trim()
        return when {
            ch.isNotEmpty() && inl.isNotEmpty() && ch != inl -> "$ch\n\n$inl"
            ch.isNotEmpty() -> ch
            else -> inl
        }
    }

    private fun buildSummaryBadge(
        skippedEmptyChunks: Int,
        retriedSteps: Int,
        emptyAfterRetryChunks: Int
    ): String? = buildSummaryBadge(
        chunksBeforeFilter = 0,
        chunksAfterFilter = 0,
        llmCallCount = 0,
        ttftMs = 0L,
        avgChunkMs = 0L,
        totalMs = 0L,
        skippedEmptyChunks = skippedEmptyChunks,
        retriedSteps = retriedSteps,
        emptyAfterRetryChunks = emptyAfterRetryChunks,
        includePerfMetrics = false
    )

    internal fun buildSummaryBadge(
        chunksBeforeFilter: Int,
        chunksAfterFilter: Int,
        llmCallCount: Int,
        ttftMs: Long,
        avgChunkMs: Long,
        totalMs: Long,
        skippedEmptyChunks: Int,
        retriedSteps: Int,
        emptyAfterRetryChunks: Int,
        includePerfMetrics: Boolean
    ): String? {
        if (!includePerfMetrics && skippedEmptyChunks == 0 && retriedSteps == 0 && emptyAfterRetryChunks == 0) {
            return null
        }
        val parts = mutableListOf<String>()
        if (includePerfMetrics) {
            parts.add("Частей: $chunksAfterFilter")
            parts.add("Время: ${formatDurationCompact(totalMs)}")
        }
        if (skippedEmptyChunks > 0) parts.add("пропущено пустых частей: $skippedEmptyChunks")
        if (retriedSteps > 0) parts.add("повторов: $retriedSteps")
        if (emptyAfterRetryChunks > 0) parts.add("не прочитано: $emptyAfterRetryChunks")
        return parts.joinToString(" · ")
    }

    private fun formatDurationCompact(ms: Long): String {
        return if (ms >= 1000L) {
            String.format(java.util.Locale.US, "%.1fс", ms / 1000.0)
        } else {
            "${ms.coerceAtLeast(1L)}мс"
        }
    }

    private fun List<Long>.averageOrZero(): Long =
        if (isEmpty()) 0L else (sum() / size).coerceAtLeast(1L)

    private fun formatErrorMessage(err: LlmCallResult.Error): String =
        if (err.code != null) "${err.message} (код ${err.code})" else err.message

    private fun logStepDiagnostic(
        stage: String,
        chunkIndex: String,
        charsIn: Int,
        estTokens: Int,
        maxOutputTokens: Int,
        elapsedMs: Long,
        rawLength: Int,
        finishReason: String,
        status: StepStatus,
        retryCount: Int
    ) {
        Log.d(
            TAG,
            "step=$stage chunkIndex=$chunkIndex charsIn=$charsIn estTokens=$estTokens " +
                "maxOutputTokens=$maxOutputTokens elapsedMs=$elapsedMs rawLength=$rawLength " +
                "finishReason=$finishReason status=${status.logName} retryCount=$retryCount"
        )
        val diagMessage = "step=$stage chunk=$chunkIndex in=${charsIn}ch (~${estTokens}t) " +
            "maxOut=$maxOutputTokens elapsed=${elapsedMs}ms raw=${rawLength}ch " +
            "reason=$finishReason status=${status.logName} retries=$retryCount"
        when (status) {
            StepStatus.ERROR,
            StepStatus.EMPTY_AFTER_RETRY -> DiagnosticsLogStore.error(TAG, diagMessage)
            StepStatus.RETRIED_OK,
            StepStatus.SKIPPED_EMPTY_CHUNK,
            StepStatus.CANCELLED -> DiagnosticsLogStore.warn(TAG, diagMessage)
            StepStatus.OK -> {
                // Не засоряем панель «Диагностика» десятками промежуточных Map/Reduce шагов при штатном выполнении
                if (stage == "Final") {
                    DiagnosticsLogStore.info(TAG, diagMessage)
                }
            }
        }
    }

    internal fun prepareCompressedAttachments(
        attachments: List<AttachedFileDraft>,
        collapseDuplicateTableRows: Boolean = true
    ): PreparedAttachmentsBundle {
        val sb = StringBuilder()
        val allSections = mutableListOf<DocumentSection>()
        var totalPreMs = 0L
        var totalNoise = 0
        for (doc in attachments) {
            val ext = doc.extension.ifBlank { doc.fileName.substringAfterLast('.', "").lowercase() }
            val compressed = DocumentPreCompressor.compress(
                rawText = doc.extractedText,
                fileName = doc.fileName,
                extension = ext,
                collapseDuplicateTableRows = collapseDuplicateTableRows
            )
            totalPreMs += compressed.elapsedMs
            totalNoise += compressed.removedNoiseLines
            allSections.addAll(compressed.sections)
            sb.appendLine("--- Файл: ${doc.fileName} (${doc.charCount} симв. -> ${compressed.compressedChars} симв.) ---")
            if (compressed.sections.size in 2..16 && compressed.compressedChars >= INLINE_TOC_MIN_CHARS) {
                sb.appendLine("Оглавление: ${compressed.sections.joinToString(" | ") { it.title.take(36) }}")
            }
            sb.appendLine(compressed.text.ifBlank { doc.extractedText.trim() })
            sb.appendLine()
        }
        val rawSkeleton = if (allSections.size >= 2) {
            DocumentPreCompressor.buildDocumentSkeleton(allSections, maxEntries = 10)
        } else {
            ""
        }
        val boundedSkeleton = if (rawSkeleton.isNotBlank()) {
            PromptBudgetAllocator.trimToTokenBudget(rawSkeleton, MAX_FINAL_SKELETON_TOKENS)
        } else {
            ""
        }
        return PreparedAttachmentsBundle(
            text = sb.toString().trim(),
            preCompressMs = totalPreMs,
            removedNoiseLines = totalNoise,
            sectionCount = allSections.size,
            skeletonText = boundedSkeleton,
            fileNamesHeader = attachments.joinToString(", ") { it.fileName }
        )
    }

    internal fun buildFullAttachmentsText(
        attachments: List<AttachedFileDraft>
    ): String = prepareCompressedAttachments(attachments).text

    internal fun extractSanitizedMemoryForFinal(memoryBlock: String): String {
        if (memoryBlock.isBlank()) return ""
        val sanitized = ResponseSanitizer.sanitizeMemoryForPrompt(memoryBlock)
        if (sanitized.isBlank()) return ""
        val compactLines = sanitized.lines()
            .filter { line ->
                val t = line.trim()
                t.startsWith("#IDX") || (t.startsWith("C") && t.contains("|"))
            }
            .take(12)
        return if (compactLines.isNotEmpty()) {
            compactLines.joinToString("\n")
        } else {
            sanitized.take(360)
        }
    }

    internal fun chunkTextByBoundaries(
        text: String,
        maxChunkTokens: Int,
        overlapTokens: Int = 55,
        overlapCharsOverride: Int? = null
    ): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (TokenEstimator.estimateTokens(clean) <= maxChunkTokens) {
            return listOf(clean)
        }

        val chunks = mutableListOf<String>()
        var start = 0
        val totalLen = clean.length
        // Адаптируем стартовое окно под реальную долю кириллицы/ASCII, чтобы не делать лишних итераций сжатия
        val sampleCharsPerToken = estimateCharsPerToken(clean.take(2048))
        val initialWindowChars = (maxChunkTokens * sampleCharsPerToken * 1.15).toInt().coerceAtLeast(600)
        val overlapCharsTarget = when {
            overlapCharsOverride != null -> overlapCharsOverride.coerceIn(0, initialWindowChars / 4)
            overlapTokens <= 0 -> 0
            else -> (overlapTokens * sampleCharsPerToken).toInt().coerceIn(0, initialWindowChars / 4)
        }

        while (start < totalLen) {
            var candidateEnd = min(totalLen, start + initialWindowChars)
            if (candidateEnd < totalLen) {
                candidateEnd = snapToBestBoundary(clean, start, candidateEnd)
            }

            // Гарантируем, что оценка токенов чанка строго <= maxChunkTokens (без повторного substring)
            var curSlice = clean.substring(start, candidateEnd)
            var curTokens = TokenEstimator.estimateTokens(curSlice)
            while (candidateEnd > start + 140 && curTokens > maxChunkTokens) {
                val excessRatio = (maxChunkTokens.toDouble() / curTokens.toDouble()).coerceIn(0.25, 0.94)
                val shrunkLen = ((candidateEnd - start) * excessRatio * 0.95).toInt().coerceAtLeast(140)
                val target = min(candidateEnd - 1, start + shrunkLen)
                candidateEnd = snapToBestBoundary(clean, start, target)
                curSlice = clean.substring(start, candidateEnd)
                curTokens = TokenEstimator.estimateTokens(curSlice)
            }

            if (candidateEnd <= start) {
                candidateEnd = min(totalLen, start + 256)
                curSlice = clean.substring(start, candidateEnd)
            }

            val slice = curSlice.trim()
            if (slice.isNotEmpty()) {
                chunks.add(slice)
            }

            if (candidateEnd >= totalLen) break

            if (overlapCharsTarget <= 0) {
                start = candidateEnd
            } else {
                val rawNextStart = (candidateEnd - overlapCharsTarget).coerceAtLeast(start + 1)
                val nextStart = snapOverlapStart(clean, rawNextStart, candidateEnd)
                start = if (nextStart > start && nextStart < candidateEnd) nextStart else candidateEnd
            }
        }

        return chunks
    }

    private fun estimateCharsPerToken(sample: String): Double {
        if (sample.isEmpty()) return 2.4
        val est = TokenEstimator.estimateTokens(sample).coerceAtLeast(1)
        return (sample.length.toDouble() / est.toDouble()).coerceIn(1.5, 4.0)
    }

    private fun snapToBestBoundary(text: String, start: Int, candidateEnd: Int): Int {
        val searchFloor = start + ((candidateEnd - start) * 0.65).toInt()
        if (searchFloor >= candidateEnd) return candidateEnd

        val fileBreak = lastIndexOfInRange(text, "\n--- Файл:", searchFloor, candidateEnd)
        val sheetBreak = lastIndexOfInRange(text, "\n[Лист", searchFloor, candidateEnd)
        val fileOrSheetBreak = max(fileBreak, sheetBreak)
        if (fileOrSheetBreak > searchFloor) return fileOrSheetBreak

        val paraBreak = lastIndexOfInRange(text, "\n\n", searchFloor, candidateEnd)
        if (paraBreak > searchFloor) return paraBreak

        val lineBreak = lastIndexOfCharInRange(text, '\n', searchFloor, candidateEnd)
        if (lineBreak > searchFloor) return lineBreak

        val spaceBreak = lastIndexOfCharInRange(text, ' ', searchFloor, candidateEnd)
        if (spaceBreak > searchFloor) return spaceBreak

        return candidateEnd
    }

    private fun lastIndexOfInRange(text: String, needle: String, fromIndex: Int, endExclusive: Int): Int {
        val maxStart = endExclusive - needle.length
        if (maxStart <= fromIndex) return -1
        for (i in maxStart downTo fromIndex + 1) {
            if (text.regionMatches(i, needle, 0, needle.length)) return i
        }
        return -1
    }

    private fun lastIndexOfCharInRange(text: String, ch: Char, fromIndex: Int, endExclusive: Int): Int {
        for (i in (endExclusive - 1) downTo fromIndex + 1) {
            if (text[i] == ch) return i
        }
        return -1
    }

    private fun snapOverlapStart(text: String, rawStart: Int, end: Int): Int {
        val para = text.indexOf("\n\n", rawStart)
        if (para in rawStart until end - 60) return para + 2
        val nl = text.indexOf('\n', rawStart)
        if (nl in rawStart until end - 40) return nl + 1
        val sp = text.indexOf(' ', rawStart)
        if (sp in rawStart until end - 20) return sp + 1
        return rawStart
    }

    private fun fitsFinalAnswerBudget(
        systemInstruction: String,
        compactMemory: String,
        notes: List<String>,
        userQuery: String,
        fileNamesHeader: String = "",
        documentSkeleton: String = ""
    ): Boolean {
        val combined = notes.joinToString("\n\n")
        val prompt = buildFinalUserPrompt(
            compactMemory = compactMemory,
            synthesizedNotes = combined,
            userQuery = userQuery,
            fileNamesHeader = fileNamesHeader,
            documentSkeleton = documentSkeleton
        )
        return TokenEstimator.fitsWithinBudget(
            systemInstruction = systemInstruction,
            userMessage = prompt,
            reserveOutputTokens = TokenEstimator.DEFAULT_RESERVE_OUTPUT_TOKENS,
            maxNumTokens = getMaxNumTokens(),
            stage = TokenEstimator.PromptStage.FINAL
        )
    }

    private fun fitFinalPromptWithinBudget(
        systemInstruction: String,
        compactMemory: String,
        notes: List<String>,
        userQuery: String,
        fileNamesHeader: String = "",
        documentSkeleton: String = ""
    ): Pair<String, String> {
        val activeMaxCtx = getMaxNumTokens()
        val maxDirectInput = TokenEstimator.maxDirectInputTokensFor(activeMaxCtx)
        var mem = compactMemory
        val safeQuery = PromptBudgetAllocator.trimToTokenBudget(
            userQuery.trim(),
            (maxDirectInput * 0.45).toInt().coerceAtLeast(180)
        )
        var summary = notes.joinToString("\n\n")
        if (TokenEstimator.fitsWithinBudget(
                systemInstruction = systemInstruction,
                userMessage = buildFinalUserPrompt(mem, summary, safeQuery, fileNamesHeader, documentSkeleton),
                maxNumTokens = activeMaxCtx,
                stage = TokenEstimator.PromptStage.FINAL
            )
        ) {
            return mem to summary
        }

        // Сначала сжимаем компактную память, если суммарный промпт всё ещё перегружен
        if (mem.isNotBlank()) {
            mem = PromptBudgetAllocator.trimToTokenBudget(mem, 160)
        }
        val sb = StringBuilder(summary)
        while (sb.length > 160 && !TokenEstimator.fitsWithinBudget(
                systemInstruction = systemInstruction,
                userMessage = buildFinalUserPrompt(mem, sb.toString(), safeQuery, fileNamesHeader, documentSkeleton),
                maxNumTokens = activeMaxCtx,
                stage = TokenEstimator.PromptStage.FINAL
            )
        ) {
            var nextLen = (sb.length * 0.85).toInt().coerceAtLeast(140)
            // Не разрываем суррогатные пары UTF-16 и по возможности режем по границе строки/пробела
            if (nextLen in 1 until sb.length && Character.isLowSurrogate(sb[nextLen])) {
                nextLen--
            }
            val snapFloor = (nextLen * 0.90).toInt().coerceAtLeast(140)
            var snapped = nextLen
            for (i in nextLen downTo snapFloor) {
                val ch = sb[i - 1]
                if (ch == '\n' || ch == ' ') {
                    snapped = i
                    break
                }
            }
            sb.setLength(snapped.coerceAtLeast(1))
        }
        summary = sb.toString().trim()
        if (!TokenEstimator.fitsWithinBudget(
                systemInstruction = systemInstruction,
                userMessage = buildFinalUserPrompt(mem, summary, safeQuery, fileNamesHeader, documentSkeleton),
                maxNumTokens = activeMaxCtx,
                stage = TokenEstimator.PromptStage.FINAL
            )
        ) {
            mem = ""
            val allowedSummaryTokens = (maxDirectInput -
                TokenEstimator.estimateTokens(systemInstruction) -
                TokenEstimator.estimateTokens(safeQuery) -
                TokenEstimator.estimateTokens(documentSkeleton) -
                TokenEstimator.frameOverheadTokens(TokenEstimator.PromptStage.FINAL) - 48).coerceAtLeast(64)
            summary = PromptBudgetAllocator.trimToTokenBudget(summary, allowedSummaryTokens)
        }
        return mem to summary
    }

    private fun groupNotesIntoBatches(notes: List<String>, maxBatchTokens: Int): List<List<String>> {
        val batches = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentTokens = 0

        for (note in notes) {
            val t = TokenEstimator.estimateTokens(note) + 12
            if (current.isNotEmpty() && currentTokens + t > maxBatchTokens) {
                batches.add(current)
                current = mutableListOf()
                currentTokens = 0
            }
            current.add(note)
            currentTokens += t
        }
        if (current.isNotEmpty()) {
            batches.add(current)
        }
        return batches
    }

    internal fun selectChunkIndicesForQuery(
        chunks: List<String>,
        userQuery: String,
        intent: QueryIntent,
        maxTotalTokens: Int = Int.MAX_VALUE
    ): List<Int> {
        if (intent.isFullDocumentSweep || chunks.size < 4) {
            return chunks.indices.toList()
        }
        val queryLemmas = DiarySearchEngine.extractNormalizedTokens(userQuery)
            .filterNot { it in STOP_QUERY_LEMMAS }
            .toSet()
        val exactSignals = DiarySearchEngine.extractExactSignals(userQuery)
        if (queryLemmas.isEmpty() && exactSignals.isEmpty()) {
            return chunks.indices.toList()
        }

        val scored = chunks.mapIndexed { idx, chunk ->
            val chunkLow = chunk.lowercase()
            val chunkLemmas = DiarySearchEngine.extractNormalizedTokens(chunk).toSet()
            val headerLines = chunk.lineSequence().take(4).joinToString(" ").lowercase()
            var score = 0.0
            exactSignals.forEach { sig ->
                val s = sig.lowercase()
                if (chunkLow.contains(s)) score += 5.0
                if (headerLines.contains(s)) score += 3.0
            }
            queryLemmas.forEach { q ->
                if (chunkLemmas.any { it == q || (q.length >= 4 && it.startsWith(q)) }) {
                    score += 2.0
                }
                if (headerLines.contains(q)) {
                    score += 2.5
                }
            }
            idx to score
        }

        val maxScore = scored.maxOfOrNull { it.second } ?: 0.0
        if (maxScore < 2.0) {
            return chunks.indices.toList()
        }

        val targetK = (chunks.size * 0.4).toInt().coerceIn(2, 4).coerceAtMost(chunks.size)
        val coreEntries = scored
            .filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(targetK)
        val corePicked = coreEntries.map { it.first }.toSortedSet()

        if (corePicked.isEmpty()) {
            return chunks.indices.toList()
        }

        // Добавляем соседей по убыванию релевантности ядра с контролем суммарного токенового бюджета
        val chunkTokenCache = IntArray(chunks.size) { -1 }
        fun tokensOf(i: Int): Int {
            var cached = chunkTokenCache[i]
            if (cached < 0) {
                cached = TokenEstimator.estimateTokens(chunks[i])
                chunkTokenCache[i] = cached
            }
            return cached
        }

        val withNeighbors = corePicked.toMutableSet()
        var runningTokens = withNeighbors.sumOf { tokensOf(it) }
        val maxSelectiveChunks = (chunks.size - 1).coerceAtLeast(corePicked.size)

        for ((idx, _) in coreEntries) {
            val candidates = intArrayOf(idx - 1, idx + 1)
            for (cand in candidates) {
                if (cand !in chunks.indices || cand in withNeighbors) continue
                if (withNeighbors.size >= maxSelectiveChunks) break
                val candTokens = tokensOf(cand)
                if (runningTokens + candTokens <= maxTotalTokens) {
                    withNeighbors.add(cand)
                    runningTokens += candTokens
                }
            }
        }
        return withNeighbors.sorted()
    }

    internal fun detectQueryIntent(userQuery: String): QueryIntent {
        val q = userQuery.lowercase()
        val isDetailedCode = DETAILED_CODE_KEYWORDS.any { containsNonNegatedKeyword(q, it) }
        val hasExplicitFullSweep = EXPLICIT_FULL_SWEEP_KEYWORDS.any { containsNonNegatedKeyword(q, it) }
        val hasSoftFullSweep = SOFT_FULL_SWEEP_KEYWORDS.any { containsNonNegatedKeyword(q, it) }
        val hasTargetedCue = TARGETED_QUERY_KEYWORDS.any { q.contains(it) } ||
            DiarySearchEngine.extractExactSignals(userQuery).isNotEmpty()
        val isFullSweep = hasExplicitFullSweep || (hasSoftFullSweep && !hasTargetedCue)
        val isBrief = !isDetailedCode && BRIEF_QUERY_KEYWORDS.any { containsNonNegatedKeyword(q, it) }
        return QueryIntent(
            isBrief = isBrief,
            isDetailedCodeOrAudit = isDetailedCode,
            isFullDocumentSweep = isFullSweep
        )
    }

    private fun containsNonNegatedKeyword(lowerQuery: String, keyword: String): Boolean {
        var searchFrom = 0
        while (searchFrom < lowerQuery.length) {
            val idx = lowerQuery.indexOf(keyword, startIndex = searchFrom)
            if (idx < 0) return false
            val clauseStart = findClauseBoundaryBefore(lowerQuery, idx)
            val clausePrefix = lowerQuery.substring(clauseStart, idx)
            val nearStart = (idx - 20).coerceAtLeast(clauseStart)
            val nearPrefix = lowerQuery.substring(nearStart, idx)
            val isNegated = NEGATION_PREFIX_REGEX.containsMatchIn(nearPrefix) ||
                CLAUSE_NEGATION_REGEX.containsMatchIn(clausePrefix.trimStart())
            if (!isNegated) return true
            searchFrom = idx + keyword.length
        }
        return false
    }

    private fun findClauseBoundaryBefore(text: String, endIndex: Int): Int {
        for (i in (endIndex - 1) downTo 0) {
            when (text[i]) {
                ',', ';', '.', '!', '?', '\n', '—' -> return i + 1
            }
        }
        return 0
    }

    internal fun effectiveMapReserveTokens(intent: QueryIntent): Int =
        if (intent.isBrief) 160 else DEFAULT_MAP_RESERVE_OUTPUT_TOKENS

    private fun effectiveMaxMapSummaryChars(intent: QueryIntent): Int =
        if (intent.isBrief) 520 else if (intent.isDetailedCodeOrAudit) 760 else MAX_MAP_SUMMARY_CHARS

    private fun buildFallbackFinalSystemPrompt(systemInstruction: String): String {
        val timeMarkerIdx = systemInstruction.lastIndexOf(DiaryStorage.CURRENT_TIME_MARKER)
        val reminderMarkerIdx = systemInstruction.indexOf(DiaryStorage.REMINDER_ACTION_MARKER)
        val suffixStart = listOf(timeMarkerIdx, reminderMarkerIdx).filter { it >= 0 }.minOrNull() ?: -1
        return if (suffixStart >= 0) {
            SIMPLE_FINAL_SYSTEM_PROMPT + "\n" + systemInstruction.substring(suffixStart).trim()
        } else {
            SIMPLE_FINAL_SYSTEM_PROMPT
        }
    }

    internal fun buildMapSystemPrompt(
        intent: QueryIntent,
        includeDiaryInstructions: Boolean = true
    ): String {
        val formatRule = if (intent.isBrief) {
            "Телеграфно (4–5 строк): сущности | числа/даты | разделы/листы | суть."
        } else {
            "Сбалансировано (5–7 строк): заголовки разделов/листов | ключевые числа и даты | модули/решения/связи."
        }
        val diaryGuard = if (includeDiaryInstructions) " Не выводи [ПАМЯТЬ] или [#IDX]." else ""
        return "Ты — экстрактор фактов из фрагмента прикреплённого файла. $formatRule$diaryGuard"
    }

    private fun buildMapUserPrompt(
        partNum: Int,
        totalParts: Int,
        chunkText: String,
        userQuery: String,
        intent: QueryIntent,
        fileNamesHeader: String = ""
    ): String {
        val limitHint = if (intent.isBrief) "4–5 строк" else "5–7 строк"
        return buildString {
            if (fileNamesHeader.isNotBlank()) {
                appendLine("Файл: $fileNamesHeader")
            }
            appendLine("Запрос: ${userQuery.take(260)}")
            appendLine("Фрагмент прикреплённого файла ($partNum/$totalParts):")
            appendLine(chunkText)
            append("Выжимка ($limitHint):")
        }
    }

    internal fun buildReduceSystemPrompt(
        intent: QueryIntent,
        includeDiaryInstructions: Boolean = true
    ): String {
        val styleHint = if (intent.isBrief) {
            "Объедини кратко без дублей, сохранив ключевые цифры, даты и названия разделов."
        } else {
            "Объедини без повторов, сохранив имена функций/модулей, числа, даты и связи между разделами."
        }
        val diaryGuard = if (includeDiaryInstructions) " Не выводи теги [ПАМЯТЬ] или [#IDX]." else ""
        return "Ты — модуль консолидации выжимок прикреплённого файла. $styleHint$diaryGuard"
    }

    private fun buildReduceUserPrompt(
        batchNum: Int,
        totalBatches: Int,
        notesBatch: List<String>,
        userQuery: String,
        fileNamesHeader: String = ""
    ): String {
        return buildString {
            if (fileNamesHeader.isNotBlank()) {
                appendLine("Файл: $fileNamesHeader")
            }
            appendLine("Запрос пользователя: ${userQuery.take(260)}")
            appendLine("Выжимки частей файла (батч $batchNum/$totalBatches):")
            appendLine(notesBatch.joinToString("\n\n"))
            append("Единая компактная сводка без дублей:")
        }
    }

    private fun buildFinalUserPrompt(
        compactMemory: String,
        synthesizedNotes: String,
        userQuery: String,
        fileNamesHeader: String = "",
        documentSkeleton: String = ""
    ): String {
        return buildString {
            if (compactMemory.isNotBlank()) {
                appendLine("Контекст памяти пользователя (служебно, не цитируй служебные метки в ответе):")
                appendLine(compactMemory)
                appendLine()
            }
            if (fileNamesHeader.isNotBlank()) {
                appendLine("Прикреплённый файл (текст расшифрован): $fileNamesHeader")
                appendLine("Когда пользователь пишет «что в файле?», «в файле», «этот документ» — он имеет в виду именно этот файл.")
            }
            if (documentSkeleton.isNotBlank()) {
                appendLine("[СТРУКТУРА ФАЙЛА]")
                appendLine(documentSkeleton)
                appendLine("[/СТРУКТУРА ФАЙЛА]")
            }
            appendLine("[СВОДКА ПО ДОКУМЕНТУ]")
            appendLine(synthesizedNotes)
            appendLine("[/СВОДКА ПО ДОКУМЕНТУ]")
            appendLine()
            append("Запрос: ${userQuery.trim()}")
        }
    }

    private fun isStatusCode8(error: Throwable): Boolean =
        LocalLlmManager.parseStatusCode(error.localizedMessage.orEmpty()) == 8

    private fun elapsedMsSince(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)

    private fun logRunStats(
        extractTotalMs: Long,
        preCompressMs: Long,
        chunksBeforeFilter: Int,
        chunksAfterFilter: Int,
        reduceRounds: Int,
        llmCallCount: Int,
        peakTokens: Int,
        ttftMs: Long,
        avgChunkMs: Long,
        usedMapReduce: Boolean,
        usedSelectiveMap: Boolean,
        totalMs: Long,
        statusCode8: Boolean,
        removedNoiseLines: Int = 0
    ) {
        Log.d(
            TAG,
            "runSummary extractMs=$extractTotalMs " +
                "preCompressMs=$preCompressMs removedNoise=$removedNoiseLines " +
                "chunksBefore=$chunksBeforeFilter chunksAfter=$chunksAfterFilter reduceRounds=$reduceRounds " +
                "llmCalls=$llmCallCount ttftMs=$ttftMs avgChunkMs=$avgChunkMs peakEstimatedInputTokens=$peakTokens " +
                "usedMapReduce=$usedMapReduce selectiveMap=$usedSelectiveMap totalMs=$totalMs " +
                "statusCode8=$statusCode8"
        )
    }

    companion object {
        private const val TAG = "SafeDocumentRunner"
        private const val MAP_SESSION_GROUP = "doc_map_series"
        private const val REDUCE_SESSION_GROUP = "doc_reduce_series"
        private const val DEFAULT_OVERLAP_TOKENS = 55
        private const val DEFAULT_OVERLAP_CHARS = 100
        private const val DEFAULT_MAP_RESERVE_OUTPUT_TOKENS = 200
        private const val MAX_MAP_SUMMARY_CHARS = 680
        private const val MAX_REDUCE_OUTPUT_CHARS = 1_550
        private const val MAX_REDUCE_ROUNDS = 2
        private const val MIN_SAFE_OUTPUT_TOKENS = 80
        private const val RETRY_OUTPUT_BOOST_TOKENS = 160
        private const val STATUS_CODE_RUNTIME_FAILURE = 13

        private const val INLINE_TOC_MIN_CHARS = 6_000
        private const val MAX_FINAL_SKELETON_TOKENS = 180
        private const val SIMPLE_MAP_SYSTEM_PROMPT =
            "Кратко перечисли основные факты, имена, даты и числа из фрагмента файла ниже на русском языке."
        private const val SIMPLE_REDUCE_SYSTEM_PROMPT =
            "Объедини заметки по файлу ниже в один краткий связный список без повторов."
        private const val SIMPLE_FINAL_SYSTEM_PROMPT =
            "Отвечай на русском языке кратко, точно и по делу."

        private val NEGATION_PREFIX_REGEX = Regex("""(?<![а-яёa-z])(?:не|без|не\s+надо|не\s+нужно|вместо)\s+$""")
        private val CLAUSE_NEGATION_REGEX = Regex("""^(?:не|без|не\s+надо|не\s+нужно|вместо)\s+""")

        private val BRIEF_QUERY_KEYWORDS = listOf(
            "кратко", "перескаж", "что в файле", "о чём файл", "о чем файл",
            "суть", "резюме", "тезис", "коротко", "в двух словах", "обзор"
        )
        private val EXPLICIT_FULL_SWEEP_KEYWORDS = listOf(
            "суммир", "итог", "весь файл", "полн", "целиком", "аудит", "все раздел"
        )
        private val SOFT_FULL_SWEEP_KEYWORDS = listOf(
            "перескаж", "что в файле", "о чём файл", "о чем файл", "обзор", "резюме"
        )
        private val TARGETED_QUERY_KEYWORDS = listOf(
            "найд", "поищ", "где ", "какое значен", "какое число", "укажи ",
            "только ", "конкретн", "параметр ", "выпиши ", "цитату ", "цитата "
        )
        private val FULL_SWEEP_KEYWORDS = EXPLICIT_FULL_SWEEP_KEYWORDS + SOFT_FULL_SWEEP_KEYWORDS
        private val DETAILED_CODE_KEYWORDS = listOf(
            "код", "функци", "класс", "метод", "модул", "архитектур",
            "ошибк", "баг", "реализац", "подробн", "деталь", "блок", "листинг", "формул"
        )
        private val STOP_QUERY_LEMMAS = setOf(
            "файл", "документ", "расскаж", "покаж", "найд", "какой", "какая", "какие", "здесь", "там", "где", "как", "что", "для", "про"
        )
    }
}
