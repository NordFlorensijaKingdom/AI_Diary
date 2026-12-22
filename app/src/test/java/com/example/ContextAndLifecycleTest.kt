package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ContextAndLifecycleTest {

    private fun msg(sender: Sender, text: String): ChatMessage = ChatMessage(
        sender = sender,
        text = text
    )

    private class FakeLlmEngine(
        var ready: Boolean = true,
        private val responseProvider: suspend (LlmTaskRole, String, String) -> Result<LocalLlmManager.LlmGenerationResult>
    ) : LocalLlmEngine {
        val callCount = AtomicInteger(0)

        override fun isReady(): Boolean = ready

        override fun cancelGeneration() = Unit

        override fun selectModelForTask(role: LlmTaskRole): String? = "fake.litertlm"

        override suspend fun generateForTask(
            role: LlmTaskRole,
            systemInstruction: String,
            userMessage: String,
            temperature: Double,
            topK: Int,
            topP: Double,
            maxOutputTokens: Int?,
            forceRecreateSession: Boolean,
            onPartialText: suspend (String) -> Unit
        ): Result<LocalLlmManager.LlmGenerationResult> {
            callCount.incrementAndGet()
            return responseProvider(role, systemInstruction, userMessage)
        }
    }

    @Test
    fun `deduplicator drops fully covered lines and preserves uncovered details`() {
        val memory = """
            [C01 | Проект Альфа | hot]
            SUMMARY:
              Проект Альфа использует Kotlin и Compose.
            - Проект Альфа использует Kotlin и Compose.
            - Проект Альфа релиз намечен на 2027-03-15 с лимитом 4096 токенов.
            - [Альфа | статус: бета | связи: C03]
        """.trimIndent()

        val tail = listOf(
            msg(Sender.USER, "Напомни про Проект Альфа"),
            msg(Sender.ASSISTANT, "Проект Альфа использует Kotlin и Compose.")
        )

        val result = ContextDeduplicator.deduplicate(memory, tail)
        assertTrue(result.droppedLineCount >= 2)
        assertEquals(1, result.keptClusterCount)
        assertEquals(0, result.droppedClusterCount)
        assertTrue("Expected date to survive dedup: ${result.text}", result.text.contains("2027-03-15"))
        assertTrue("Expected limit to survive dedup: ${result.text}", result.text.contains("4096"))
        assertTrue("Expected attribute value to survive dedup: ${result.text}", result.text.contains("бета"))
        assertTrue("Expected link C03 to survive dedup: ${result.text}", result.text.contains("C03"))
        assertFalse(
            "Fully repeated summary/fact should be dropped: ${result.text}",
            result.text.contains("SUMMARY:")
        )
    }

    @Test
    fun `deduplicator emits compact link pointer when prose is covered but link is missing`() {
        val memory = """
            [C02 | Архитектура | связи: C04]
            - Архитектура использует шарды памяти.
        """.trimIndent()

        val tail = listOf(
            msg(Sender.USER, "Какая у нас архитектура?"),
            msg(Sender.ASSISTANT, "Архитектура использует шарды памяти.")
        )

        val result = ContextDeduplicator.deduplicate(memory, tail)
        assertEquals(1, result.keptClusterCount)
        assertEquals(0, result.droppedClusterCount)
        assertTrue("Expected compact link hint: ${result.text}", result.text.contains("C04"))
        assertTrue("Expected header preserved: ${result.text}", result.text.contains("[C02"))
    }

    @Test
    fun `deduplicator leaves memory untouched when tail is empty`() {
        val memory = """
            [C01 | Бюджет]
            - Лимит 150000 рублей.
        """.trimIndent()

        val result = ContextDeduplicator.deduplicate(memory, emptyList())
        assertEquals(0, result.droppedLineCount)
        assertEquals(0, result.droppedClusterCount)
        assertTrue(result.text.contains("150000"))
    }

    @Test
    fun `budget allocator guarantees hard limit below 4096 and keeps newest history`() {
        val hugeSystem = "Инструкция роли ассистента для анализа сложных документов. ".repeat(40)
        val hugeMemory = (1..25).joinToString("\n") { i ->
            "[C${i.toString().padStart(2, '0')} | Тема $i]\n- Подробный факт номер $i про проект, бюджет ${i * 1000} рублей и дату 2026-12-${(i % 28 + 1).toString().padStart(2, '0')}."
        }
        val history = (1..6).map { i ->
            val marker = "MSG_MARKER_$i"
            msg(
                if (i % 2 == 1) Sender.USER else Sender.ASSISTANT,
                "$marker " + "Кириллица и код val x$i = $i; описание раздела. ".repeat(120)
            )
        }
        val query = "Короткий контрольный вопрос: что в последнем сообщении?"

        val allocated = PromptBudgetAllocator.allocateDirectChat(
            systemInstruction = hugeSystem,
            memoryText = hugeMemory,
            recentMessages = history,
            newUserMessage = query
        )

        assertTrue("Prompt should be trimmed", allocated.wasTrimmed)
        assertTrue(
            "Estimated input (${allocated.estimatedInputTokens}) must be <= maxDirectInputTokens (${TokenEstimator.maxDirectInputTokens})",
            allocated.estimatedInputTokens <= TokenEstimator.maxDirectInputTokens
        )
        assertTrue(
            "TokenEstimator cross-check failed",
            TokenEstimator.estimatePromptInputTokens(allocated.systemInstruction, allocated.userMessage) <=
                TokenEstimator.maxDirectInputTokens
        )
        assertTrue("Current user query must survive", allocated.userMessage.contains(query))
        assertTrue(
            "System instruction must be capped",
            TokenEstimator.estimateTokens(allocated.systemInstruction) <= 430
        )
        assertTrue(
            "If any history kept, newest marker should be present",
            allocated.includedHistoryCount == 0 || allocated.userMessage.contains("MSG_MARKER_6")
        )
        assertTrue("Oldest messages should be dropped", allocated.droppedHistoryCount > 0)
    }

    @Test
    fun `consolidation prompt clamps massive messages within safe token budget`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val chatId = "test_budget_${System.nanoTime()}"
        try {
            val massiveHistory = (1..6).map { i ->
                msg(
                    if (i % 2 == 1) Sender.USER else Sender.ASSISTANT,
                    "Очень длинный фрагмент текста с кириллицей и параметрами id=$i. ".repeat(260)
                )
            }
            val prompt = storage.buildConsolidationPrompt(
                chatId = chatId,
                primaryType = DiaryType.SMART,
                recentMessages = massiveHistory
            )
            assertTrue(
                "Consolidation prompt (${prompt.estimatedTokens}) exceeded safe cap 2900",
                prompt.estimatedTokens <= 2900
            )
            assertTrue(
                "Re-estimated consolidation prompt exceeded safe cap 2900",
                TokenEstimator.estimatePromptInputTokens(prompt.systemInstruction, prompt.userPrompt) <= 2900
            )
        } finally {
            storage.clearChatDiary(chatId, DiaryType.SMART)
        }
    }

    @Test
    fun `worker waits for foreground idle and invokes onSkipped when not ready or cancelled`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val chatId = "test_worker_skip_${System.nanoTime()}"

        val fakeNotReady = FakeLlmEngine(ready = false) { _, _, _ ->
            Result.failure(IllegalStateException("should not run"))
        }
        val workerNotReady = DiaryBackgroundWorker(storage, fakeNotReady)
        try {
            val skippedReason = CompletableDeferred<String>()
            val enqueued = workerNotReady.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = chatId,
                    readType = DiaryType.SMART,
                    writeMode = DiaryWriteMode.USED_ONLY,
                    dialogMessages = listOf(msg(Sender.USER, "Привет")),
                    messagesDelta = 2,
                    isAuto = true,
                    canProceed = { true },
                    onStarted = {},
                    onSuccess = { _, _, _, _ -> },
                    onFailure = { _, _, _ -> },
                    onSkipped = { _, reason, _ -> skippedReason.complete(reason) }
                )
            )
            assertTrue(enqueued)
            assertEquals("model_not_ready", withTimeout(5_000) { skippedReason.await() })
            assertEquals(0, fakeNotReady.callCount.get())
        } finally {
            workerNotReady.shutdown()
        }

        // Wait while foreground is busy, then execute exactly once with exact delta
        val busy = AtomicBoolean(true)
        val startedDuringBusy = AtomicBoolean(false)
        val successDelta = CompletableDeferred<Int>()
        val fakeReady = FakeLlmEngine(ready = true) { _, _, _ ->
            if (busy.get()) startedDuringBusy.set(true)
            Result.success(
                LocalLlmManager.LlmGenerationResult(
                    text = """{"ops":[{"op":"SKIP","reason":"test"}]}""",
                    metrics = LocalLlmManager.LlmMetrics(10, 20, 50.0, 12)
                )
            )
        }
        val worker = DiaryBackgroundWorker(storage, fakeReady)
        try {
            worker.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = chatId,
                    readType = DiaryType.SMART,
                    writeMode = DiaryWriteMode.USED_ONLY,
                    dialogMessages = listOf(msg(Sender.USER, "Запомни что проект называется Вега")),
                    messagesDelta = 4,
                    isAuto = true,
                    canProceed = { true },
                    isForegroundBusy = { busy.get() },
                    onStarted = {},
                    onSuccess = { _, _, delta, _ -> successDelta.complete(delta) },
                    onFailure = { _, err, _ -> successDelta.completeExceptionally(AssertionError(err)) },
                    onSkipped = { _, reason, _ -> successDelta.completeExceptionally(AssertionError("Skipped: $reason")) }
                )
            )
            delay(500)
            assertEquals("LLM must not run while foreground is busy", 0, fakeReady.callCount.get())
            busy.set(false)
            assertEquals(4, withTimeout(5_000) { successDelta.await() })
            assertFalse(startedDuringBusy.get())
            assertEquals(1, fakeReady.callCount.get())
        } finally {
            worker.shutdown()
            storage.clearChatDiary(chatId, DiaryType.SMART)
        }
    }

    @Test
    fun `worker coalesces follow-up task and skips disk write if canProceed turns false`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val chatId = "test_worker_coalesce_${System.nanoTime()}"

        val firstEntered = CompletableDeferred<Unit>()
        val allowFirstFinish = CompletableDeferred<Unit>()
        val canProceedFlag = AtomicBoolean(true)
        val skippedAfterLlm = CompletableDeferred<String>()
        val secondSucceeded = CompletableDeferred<Int>()
        val runIndex = AtomicInteger(0)

        val fakeEngine = FakeLlmEngine(ready = true) { _, _, _ ->
            val idx = runIndex.incrementAndGet()
            if (idx == 1) {
                firstEntered.complete(Unit)
                allowFirstFinish.await()
                Result.success(
                    LocalLlmManager.LlmGenerationResult(
                        text = """{"ops":[{"op":"NEW","topic":"Не должно записаться","facts":["секрет"]}]}""",
                        metrics = LocalLlmManager.LlmMetrics(5, 10, 40.0, 10)
                    )
                )
            } else {
                Result.success(
                    LocalLlmManager.LlmGenerationResult(
                        text = """{"ops":[{"op":"SKIP","reason":"noop"}]}""",
                        metrics = LocalLlmManager.LlmMetrics(5, 10, 40.0, 10)
                    )
                )
            }
        }

        val worker = DiaryBackgroundWorker(storage, fakeEngine)
        try {
            worker.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = chatId,
                    readType = DiaryType.SMART,
                    writeMode = DiaryWriteMode.USED_ONLY,
                    dialogMessages = listOf(msg(Sender.USER, "Первый снимок")),
                    messagesDelta = 2,
                    isAuto = true,
                    canProceed = { canProceedFlag.get() },
                    onStarted = {},
                    onSuccess = { _, _, _, _ -> skippedAfterLlm.completeExceptionally(AssertionError("First should not succeed")) },
                    onFailure = { _, err, _ -> skippedAfterLlm.completeExceptionally(AssertionError(err)) },
                    onSkipped = { _, reason, _ -> skippedAfterLlm.complete(reason) }
                )
            )
            withTimeout(5_000) { firstEntered.await() }

            // Enqueue follow-up while first is running
            worker.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = chatId,
                    readType = DiaryType.SMART,
                    writeMode = DiaryWriteMode.USED_ONLY,
                    dialogMessages = listOf(msg(Sender.USER, "Второй снимок")),
                    messagesDelta = 6,
                    isAuto = true,
                    canProceed = { true },
                    onStarted = {},
                    onSuccess = { _, _, delta, _ -> secondSucceeded.complete(delta) },
                    onFailure = { _, err, _ -> secondSucceeded.completeExceptionally(AssertionError(err)) },
                    onSkipped = { _, reason, _ -> secondSucceeded.completeExceptionally(AssertionError("Follow-up skipped: $reason")) }
                )
            )

            // Cancel first task before it returns from LLM
            canProceedFlag.set(false)
            allowFirstFinish.complete(Unit)

            assertEquals("cancelled_after_first_gen", withTimeout(5_000) { skippedAfterLlm.await() })
            assertEquals(6, withTimeout(5_000) { secondSucceeded.await() })
            val loaded = storage.read(chatId, DiaryType.SMART)
            assertFalse(
                "Cancelled first task must not write to disk",
                loaded.content.contains("Не должно записаться")
            )
        } finally {
            worker.shutdown()
            storage.clearChatDiary(chatId, DiaryType.SMART)
        }
    }
}
