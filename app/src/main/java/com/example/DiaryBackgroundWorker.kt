package com.example

import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Выделенный фоновый воркер для контекстно-зависимой консолидации дневника памяти строго ПОСЛЕ
 * завершения ответа пользователю.
 *
 * Особенности:
 * - Не конкурирует с активной генерацией ответа пользователю (`isForegroundBusy`).
 * - Использует `LocalLlmEngine` с ролью `LlmTaskRole.DIARY_CONSOLIDATION`.
 * - Посылает модели только дельту свежих сообщений (включая ответы по файлам) + компактный `#IDX` + затронутые кластеры.
 * - При повторном сбое JSON безопасно пишет хвост в `logs/fallback_tail.log`, не ломая `.txt`-файлы кластеров.
 */
class DiaryBackgroundWorker(
    private val diaryStorage: DiaryStorage,
    private val llmEngine: LocalLlmEngine
) {

    data class UpdateTask(
        val chatId: String,
        val readType: DiaryType,
        val writeMode: DiaryWriteMode,
        val dialogMessages: List<ChatMessage>,
        val messagesDelta: Int = dialogMessages.takeLast(DiaryStorage.MAX_CONTEXT_MESSAGES).size,
        val isAuto: Boolean,
        val canProceed: () -> Boolean,
        val isForegroundBusy: () -> Boolean = { false },
        val onStarted: (String) -> Unit,
        val onSuccess: (chatId: String, updated: DiaryState, processedDelta: Int, isAuto: Boolean) -> Unit,
        val onFailure: (chatId: String, errorMessage: String, isAuto: Boolean) -> Unit,
        val onSkipped: (chatId: String, reason: String, isAuto: Boolean) -> Unit = { _, _, _ -> }
    )

    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taskQueue = Channel<UpdateTask>(capacity = Channel.UNLIMITED)
    private val activeTaskKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val pendingFollowUpByKey = ConcurrentHashMap<String, UpdateTask>()

    init {
        workerScope.launch {
            for (task in taskQueue) {
                val key = taskKey(task.chatId, task.readType)
                val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                try {
                    executeTask(task)
                } finally {
                    if (prevPriority != null) {
                        runCatching { Process.setThreadPriority(prevPriority) }
                    }
                    val followUp = pendingFollowUpByKey.remove(key)
                    if (followUp != null) {
                        val reSent = taskQueue.trySend(followUp).isSuccess
                        if (!reSent) {
                            activeTaskKeys.remove(key)
                            followUp.onSkipped(followUp.chatId, "queue_closed", followUp.isAuto)
                        }
                    } else {
                        activeTaskKeys.remove(key)
                    }
                }
            }
        }
    }

    @Volatile private var interruptedForModelSwitch: Boolean = false
    @Volatile private var interruptedForForeground: Boolean = false

    private fun taskKey(chatId: String, readType: DiaryType): String = "$chatId:${readType.id}"

    /**
     * Прерывает ожидание и очищает отложенные задачи при смене модели,
     * чтобы переключение модели не блокировалось фоновой консолидацией дневника.
     */
    fun requestInterruptForModelSwitch() {
        interruptedForModelSwitch = true
        val dropped = pendingFollowUpByKey.values.toList()
        pendingFollowUpByKey.clear()
        dropped.forEach { task ->
            activeTaskKeys.remove(taskKey(task.chatId, task.readType))
            task.onSkipped(task.chatId, "model_switch", task.isAuto)
        }
    }

    /**
     * Сигнализирует фоновому воркеру уступить ресурсы новому сообщению пользователя
     * (не запуская новых вызовов консолидации и ретраев во время ответа в чате).
     */
    fun requestInterruptForForeground() {
        interruptedForForeground = true
    }

    fun clearForegroundInterrupt() {
        interruptedForForeground = false
    }

    fun clearModelSwitchInterrupt() {
        interruptedForModelSwitch = false
        interruptedForForeground = false
    }

    fun enqueue(task: UpdateTask): Boolean {
        interruptedForModelSwitch = false
        interruptedForForeground = false
        val key = taskKey(task.chatId, task.readType)
        if (!activeTaskKeys.add(key)) {
            // Не теряем повторное обновление: сохраняем свежий снимок в очередь добора
            pendingFollowUpByKey[key] = task
            return true
        }
        val sent = taskQueue.trySend(task).isSuccess
        if (!sent) {
            activeTaskKeys.remove(key)
            pendingFollowUpByKey.remove(key)
        }
        return sent
    }

    private suspend fun executeTask(task: UpdateTask) {
        if (!task.canProceed()) {
            task.onSkipped(task.chatId, "cancelled_before_start", task.isAuto)
            return
        }
        if (task.dialogMessages.isEmpty()) {
            task.onSkipped(task.chatId, "empty_messages", task.isAuto)
            return
        }
        if (!llmEngine.isReady()) {
            task.onSkipped(task.chatId, "model_not_ready", task.isAuto)
            return
        }

        // Ждём завершения активного ответа пользователю / Map-Reduce / загрузки модели,
        // чтобы никогда не конкурировать с тяжёлым передним планом за CPU/NPU и RAM.
        var waitTicks = 0
        while (!interruptedForModelSwitch && !interruptedForForeground && task.isForegroundBusy() && task.canProceed() && llmEngine.isReady()) {
            if (waitTicks >= MAX_WAIT_TICKS) {
                // Не врываемся в занятый engineMutex: откладываем задачу с сохранением счётчика
                task.onSkipped(task.chatId, "deferred_busy", task.isAuto)
                return
            }
            delay(WAIT_POLL_MS)
            waitTicks++
        }
        if (interruptedForModelSwitch || interruptedForForeground || !task.canProceed()) {
            task.onSkipped(
                task.chatId,
                when {
                    interruptedForModelSwitch -> "model_switch"
                    interruptedForForeground -> "deferred_busy"
                    else -> "cancelled_while_waiting"
                },
                task.isAuto
            )
            return
        }
        if (!llmEngine.isReady()) {
            task.onSkipped(task.chatId, "model_unloaded", task.isAuto)
            return
        }

        val startNs = System.nanoTime()
        task.onStarted(task.chatId)

        try {
            val promptData = diaryStorage.buildConsolidationPrompt(
                chatId = task.chatId,
                primaryType = task.readType,
                recentMessages = task.dialogMessages
            )

            // Повторная проверка перед захватом engineMutex (если пользователь успел отправить сообщение или начать смену модели)
            if (interruptedForModelSwitch || interruptedForForeground || task.isForegroundBusy()) {
                task.onSkipped(task.chatId, if (interruptedForModelSwitch) "model_switch" else "deferred_busy", task.isAuto)
                return
            }
            if (!task.canProceed() || !llmEngine.isReady()) {
                task.onSkipped(task.chatId, "cancelled_before_llm", task.isAuto)
                return
            }

            val firstGen = llmEngine.generateForTask(
                role = LlmTaskRole.DIARY_CONSOLIDATION,
                systemInstruction = promptData.systemInstruction,
                userMessage = promptData.userPrompt,
                temperature = 0.15,
                topK = 24,
                topP = 0.85
            )

            if (!task.canProceed()) {
                task.onSkipped(task.chatId, "cancelled_after_first_gen", task.isAuto)
                return
            }

            firstGen.fold(
                onSuccess = { gen ->
                    var usedRetry = false
                    var parsedResult = MemoryOpsJsonParser.parse(gen.text)
                    var rawFinalText = gen.text
                    var finalMetrics = gen.metrics

                    if (parsedResult.isFailure &&
                        !interruptedForModelSwitch &&
                        !interruptedForForeground &&
                        !llmEngine.shouldSkipDiaryRetry() &&
                        task.canProceed() &&
                        llmEngine.isReady() &&
                        !task.isForegroundBusy()
                    ) {
                        usedRetry = true
                        val retryPrompt = diaryStorage.buildStrictJsonRetryPrompt(
                            invalidOutput = gen.text,
                            recentMessages = task.dialogMessages
                        )
                        val retryGen = llmEngine.generateForTask(
                            role = LlmTaskRole.DIARY_CONSOLIDATION,
                            systemInstruction = promptData.systemInstruction,
                            userMessage = retryPrompt,
                            temperature = 0.05,
                            topK = 16,
                            topP = 0.8
                        )
                        retryGen.onSuccess { rGen ->
                            rawFinalText = rGen.text
                            finalMetrics = rGen.metrics
                            parsedResult = MemoryOpsJsonParser.parse(rGen.text)
                        }
                    }

                    if (!task.canProceed()) {
                        task.onSkipped(task.chatId, "cancelled_before_commit", task.isAuto)
                        return
                    }

                    if (parsedResult.isSuccess) {
                        val deltaMsgs = task.messagesDelta.coerceAtLeast(1)
                        val writeResult = withContext(NonCancellable) {
                            if (!task.canProceed()) return@withContext null
                            diaryStorage.applyConsolidationOps(
                                chatId = task.chatId,
                                writeMode = task.writeMode,
                                readType = task.readType,
                                payload = parsedResult.getOrThrow(),
                                recentMessages = task.dialogMessages,
                                messagesDelta = deltaMsgs,
                                promptEstimatedTokens = promptData.estimatedTokens,
                                usedRetry = usedRetry
                            )
                        }
                        if (writeResult == null) {
                            task.onSkipped(task.chatId, "cancelled_before_write", task.isAuto)
                            return
                        }
                        writeResult.fold(
                            onSuccess = { outcome ->
                                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                                val r = outcome.report
                                Log.d(
                                    TAG,
                                    "bgDiaryConsolidate chat=${task.chatId.take(6)} auto=${task.isAuto} " +
                                        "MERGE=${r.mergeCount} NEW=${r.newCount} LINK=${r.linkCount} " +
                                        "REPLACE=${r.replaceCount} SKIP=${r.skipCount} dedup=${r.deduplicatedNewToMergeCount} " +
                                        "droppedConf=${r.droppedByConfidenceCount} files=${r.touchedFilesCount} " +
                                        "promptTok=${r.promptEstimatedTokens} retry=${r.usedRetry} delta=$deltaMsgs " +
                                        "ttft=${finalMetrics.ttftMs}ms tokPerSec=${"%.2f".format(finalMetrics.tokensPerSec)} totalMs=${elapsedMs}ms"
                                )
                                task.onSuccess(task.chatId, outcome.state, deltaMsgs, task.isAuto)
                            },
                            onFailure = { writeErr ->
                                task.onFailure(
                                    task.chatId,
                                    writeErr.localizedMessage ?: "Ошибка записи дневника",
                                    task.isAuto
                                )
                            }
                        )
                    } else {
                        val errReason = parsedResult.exceptionOrNull()?.localizedMessage
                            ?: "Не удалось распознать ответ модели"
                        Log.w(TAG, "bgDiaryFallback chat=${task.chatId.take(6)} reason=$errReason")
                        val fallbackState = withContext(NonCancellable) {
                            if (!task.canProceed()) return@withContext null
                            diaryStorage.applyConsolidationFallback(
                                chatId = task.chatId,
                                readType = task.readType,
                                rawOutput = rawFinalText,
                                reason = errReason,
                                promptEstimatedTokens = promptData.estimatedTokens,
                                usedRetry = usedRetry
                            )
                        }
                        if (fallbackState == null) {
                            task.onSkipped(task.chatId, "cancelled_before_fallback", task.isAuto)
                            return
                        }
                        task.onSuccess(task.chatId, fallbackState, task.messagesDelta.coerceAtLeast(1), task.isAuto)
                    }
                },
                onFailure = {
                    task.onFailure(
                        task.chatId,
                        "Не удалось обновить дневник. Попробуйте позже.",
                        task.isAuto
                    )
                }
            )
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "bgDiaryWorkerError chat=${task.chatId.take(6)}: ${e.javaClass.simpleName}: ${e.localizedMessage}")
            task.onFailure(
                task.chatId,
                "Не удалось обновить дневник. Попробуйте позже.",
                task.isAuto
            )
        }
    }

    fun cancelPendingForChat(chatId: String) {
        val prefix = "$chatId:"
        pendingFollowUpByKey.keys.filter { it.startsWith(prefix) }.forEach { key ->
            pendingFollowUpByKey.remove(key)?.let { task ->
                task.onSkipped(task.chatId, "cancelled_by_user", task.isAuto)
            }
        }
    }

    fun shutdown() {
        pendingFollowUpByKey.values.forEach { task ->
            task.onSkipped(task.chatId, "worker_shutdown", task.isAuto)
        }
        pendingFollowUpByKey.clear()
        taskQueue.close()
        workerScope.cancel()
    }

    companion object {
        private const val TAG = "AiDiaryPerf"
        private const val WAIT_POLL_MS = 350L
        private const val MAX_WAIT_TICKS = 170 // ~60 сек ожидания, затем мягкий defer без захвата engineMutex
    }
}
