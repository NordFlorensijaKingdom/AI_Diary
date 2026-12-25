package com.example

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuditRegressionFixesTest {

    @Test
    fun loopGuardDetectsShortInlineRepeatsInsideUnclosedThink() {
        val raw = "<think>Так, давайте подумаем. hmm hmm hmm hmm hmm hmm"
        val detected = GenerationLoopGuard.detectLoop(raw)
        assertNotNull("Expected short_inline_repeat to fire inside unclosed <think>", detected)
        assertEquals("short_inline_repeat", detected!!.reason)
        assertTrue(detected.truncatedRawText.length < raw.length)
    }

    @Test
    fun loopGuardDetectsShortCyrillicInlineRepeats() {
        val raw = "Ответ: конечно, да, да, да, да, да, да"
        val detected = GenerationLoopGuard.detectLoop(raw)
        assertNotNull(detected)
        assertEquals("short_inline_repeat", detected!!.reason)
    }

    @Test
    fun loopGuardDetectsRepeatingNumberedListItems() {
        val raw = """
            <think>
            1. Проверю условие задачи ещё раз
            2. Проверю условие задачи ещё раз
            3. Проверю условие задачи ещё раз
        """.trimIndent()
        val detected = GenerationLoopGuard.detectLoop(raw)
        assertNotNull(detected)
        assertEquals("repeated_line", detected!!.reason)
        assertFalse(detected.truncatedRawText.contains("3. Проверю"))
    }

    @Test
    fun loopGuardIgnoresNormalMarkdownDividersAndProse() {
        val normal = "Заголовок\n---\nЭто обычный осмысленный текст ответа без зацикливаний и повторов."
        assertNull(GenerationLoopGuard.detectLoop(normal))
        val dots = "Подождите секунду, сейчас проверю........"
        assertNull(GenerationLoopGuard.detectLoop(dots))
    }

    @Test
    fun sanitizerIgnoresOrphanCloseThinkInsideInlineAndFencedCode() {
        val inline = "Тег `</think>` закрывает блок размышлений в DeepSeek-R1."
        val parsedInline = ResponseSanitizer.splitThinkingAndAnswer(inline, isStreaming = false)
        assertEquals("", parsedInline.thinkingText)
        assertEquals(inline, parsedInline.answerText)

        val fenced = """
            Вот пример:
            ```xml
            <think>черновик</think>
            </think>
            ```
            Используйте это аккуратно.
        """.trimIndent()
        val stripped = ResponseSanitizer.stripThoughtBlocks(fenced)
        assertTrue("Expected answer text after fenced block to survive", stripped.contains("Используйте это аккуратно."))

        val realOrphan = "Сначала подумаю про вопрос\n</think>\nПривет! Всё готово."
        val parsedReal = ResponseSanitizer.splitThinkingAndAnswer(realOrphan, isStreaming = false)
        assertEquals("Сначала подумаю про вопрос", parsedReal.thinkingText)
        assertEquals("Привет! Всё готово.", parsedReal.answerText)
    }

    @Test
    fun sanitizerStripsTrailingInlineReminderAfterFencedExample() {
        val raw = "Пример кода: `</think>`.\n<reminder_action>{\"action\":\"create\",\"datetime\":\"2026-12-26T10:00\",\"title\":\"Тест\"}</reminder_action>"
        val details = ResponseSanitizer.extractReminderActionDetails(raw)
        assertTrue(details.tagFound)
        assertEquals(1, details.completePayloads.size)
    }

    @Test
    fun deepSeekProfileDoesNotForceExtraContextThinkingToggle() {
        val deepSeek = ModelProfileResolver.resolve("DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm")
        assertFalse(deepSeek.supportsExtraContextThinkingToggle)
        assertTrue(deepSeek.preferInlineSystemPrompt)
        assertTrue(deepSeek.hasInlineThinkTags)
    }

    @Test
    fun safeDocumentRunnerPreservesHistoryOnEmptyOutputRetryWhenBudgetAllows() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val storage = DiaryStorage(context)
        val capturedTurns = mutableListOf<List<ChatTurn>>()
        val callCount = AtomicInteger(0)
        val fakeEngine = object : LocalLlmEngine {
            override fun isReady(): Boolean = true
            override fun cancelGeneration() = Unit
            override fun selectModelForTask(role: LlmTaskRole): String = "test.litertlm"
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
            ): Result<LocalLlmManager.LlmGenerationResult> = Result.failure(IllegalStateException("unused"))

            override suspend fun generateCallForTaskWithTurns(
                role: LlmTaskRole,
                systemInstruction: String,
                userMessage: String,
                historyTurns: List<ChatTurn>,
                memoryContext: String,
                fallbackUserMessage: String?,
                temperature: Double,
                topK: Int,
                topP: Double,
                maxOutputTokens: Int?,
                forceRecreateSession: Boolean,
                reuseSessionGroup: String?,
                onPartialThinking: suspend (String) -> Unit,
                onPartialText: suspend (String) -> Unit
            ): LlmCallResult {
                capturedTurns.add(historyTurns)
                return if (callCount.getAndIncrement() == 0) {
                    LlmCallResult.EmptyOutput(rawLength = 0, finishReason = "empty_eos")
                } else {
                    LlmCallResult.Success(text = "Ответ с сохранённой историей")
                }
            }
        }
        val runner = SafeDocumentRunner(diaryStorage = storage, llmEngine = fakeEngine)
        val result = runner.run(
            systemInstruction = "Отвечай по-русски.",
            recentMessages = listOf(
                ChatMessage(sender = Sender.USER, text = "Меня зовут Алексей."),
                ChatMessage(sender = Sender.ASSISTANT, text = "Приятно познакомиться, Алексей!")
            ),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Как меня зовут?"
        )
        assertTrue(result.isSuccess)
        assertEquals(2, capturedTurns.size)
        assertTrue("First call should include historyTurns", capturedTurns[0].isNotEmpty())
        assertTrue("Retry on EmptyOutput within budget should preserve historyTurns", capturedTurns[1].isNotEmpty())
    }

    @Test
    fun diaryWorkerSkipsJsonRetryWhenEngineRequestsSkip() = runBlocking {
        val calls = AtomicInteger(0)
        val fakeEngine = object : LocalLlmEngine {
            override fun isReady(): Boolean = true
            override fun cancelGeneration() = Unit
            override fun selectModelForTask(role: LlmTaskRole): String = "DeepSeek-R1-Distill-Qwen-7B.litertlm"
            override fun shouldSkipDiaryRetry(): Boolean = true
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
                calls.incrementAndGet()
                return Result.success(
                    LocalLlmManager.LlmGenerationResult(
                        text = "не json совсем",
                        metrics = LocalLlmManager.LlmMetrics(10L, 20L, 10.0, 5)
                    )
                )
            }
        }
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val storage = DiaryStorage(context)
        val worker = DiaryBackgroundWorker(storage, fakeEngine)
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        try {
            worker.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = "audit-test-chat",
                    readType = DiaryType.FAST,
                    writeMode = DiaryWriteMode.USED_ONLY,
                    dialogMessages = listOf(ChatMessage(sender = Sender.USER, text = "Привет")),
                    isAuto = true,
                    canProceed = { true },
                    onStarted = {},
                    onSuccess = { _, _, _, _ -> done.complete(true) },
                    onFailure = { _, _, _ -> done.complete(true) },
                    onSkipped = { _, _, _ -> done.complete(true) }
                )
            )
            kotlinx.coroutines.withTimeout(5_000L) { done.await() }
            assertEquals("Expected no second JSON retry call when shouldSkipDiaryRetry() is true", 1, calls.get())
        } finally {
            worker.shutdown()
        }
    }
}
