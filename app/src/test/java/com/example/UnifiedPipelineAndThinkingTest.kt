package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UnifiedPipelineAndThinkingTest {

    @Test
    fun `gemma4Detector matches Gemma 4 variants and rejects other models`() {
        val positive = listOf(
            "gemma-4-E4B-it.litertlm",
            "/data/user/0/com.example/files/models/gemma-4-12B-it.litertlm",
            "gemma4-e2b-it.litertlm",
            "gemma4e4b.litertlm",
            "gemma_4_it.litertlm",
            "gemma-4.litertlm"
        )
        positive.forEach { name ->
            assertTrue("Expected Gemma 4 match for $name", Gemma4ModelDetector.isGemma4(name))
        }

        val negative = listOf(
            null,
            "",
            "gemma-3-4b-it.litertlm",
            "gemma-2-2b-it.litertlm",
            "gemma-40b.litertlm",
            "qwen2.5-1.5b-instruct.litertlm",
            "/storage/gemma-4/qwen3-1.7b.litertlm"
        )
        negative.forEach { name ->
            assertFalse("Expected non-Gemma-4 for $name", Gemma4ModelDetector.isGemma4(name))
        }
    }

    @Test
    fun `uiState isGemma4ModelActive depends strictly on ready Gemma 4 model`() {
        val gemmaReady = ChatUiState(
            modelState = ModelState.Ready("gemma-4-E4B-it.litertlm", "/models/gemma-4-E4B-it.litertlm", 1024L)
        )
        val qwenReady = ChatUiState(
            modelState = ModelState.Ready("Qwen3-1.7B-Q4.litertlm", "/models/Qwen3-1.7B-Q4.litertlm", 1024L)
        )
        val notSelected = ChatUiState(modelState = ModelState.NotSelected)

        assertTrue(gemmaReady.isGemma4ModelActive)
        assertFalse(qwenReady.isGemma4ModelActive)
        assertFalse(notSelected.isGemma4ModelActive)
    }

    @Test
    fun `splitThinkingAndAnswer isolates Gemma 4 channels and inline thought tags`() {
        val channelTagged = "<|channel>thought\nСначала проверю даты и бюджет.\n<channel|>Итог: релиз 15 января."
        val parsedChannel = ResponseSanitizer.splitThinkingAndAnswer(channelTagged, isStreaming = false)
        assertEquals("Сначала проверю даты и бюджет.", parsedChannel.thinkingText)
        assertEquals("Итог: релиз 15 января.", parsedChannel.answerText)
        assertEquals("Итог: релиз 15 января.", ResponseSanitizer.sanitizeAssistantOutput(channelTagged, false))

        val thinkTagged = "<think>Шаг 1: сложить числа.</think>\nОтвет: 42."
        val parsedThink = ResponseSanitizer.splitThinkingAndAnswer(thinkTagged, isStreaming = false)
        assertEquals("Шаг 1: сложить числа.", parsedThink.thinkingText)
        assertEquals("Ответ: 42.", parsedThink.answerText)

        val thoughtTagged = "<thought>Проверяю ограничения.</thought>Готово."
        val parsedThought = ResponseSanitizer.splitThinkingAndAnswer(thoughtTagged, isStreaming = false)
        assertEquals("Проверяю ограничения.", parsedThought.thinkingText)
        assertEquals("Готово.", parsedThought.answerText)

        val streamingUnclosed = "<|channel>thought\nДумаю над ответом"
        val parsedStreaming = ResponseSanitizer.splitThinkingAndAnswer(streamingUnclosed, isStreaming = true)
        assertEquals("Думаю над ответом", parsedStreaming.thinkingText)
        assertEquals("", parsedStreaming.answerText)

        val streamingPartialTag = "Готовый ответ<|chan"
        val parsedPartial = ResponseSanitizer.splitThinkingAndAnswer(streamingPartialTag, isStreaming = true)
        assertEquals("Готовый ответ", parsedPartial.answerText)
    }

    @Test
    fun `safeDocumentRunner uses unified pipeline without mode badge and propagates thinkingText`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val doc = AttachedFileDraft(
            fileName = "quarterly_report.xlsx",
            extension = "xlsx",
            sizeBytes = 2048L,
            extractedText = "Лист Итоги\nВыручка: 120 млн руб.\nРасходы: 80 млн руб.\nПрибыль: 40 млн руб.",
            extractionTimeMs = 4L
        )
        var capturedFinalPrompt = ""
        val streamedThoughts = mutableListOf<String>()
        val fakeEngine = object : LocalLlmEngine {
            override fun isReady(): Boolean = true
            override fun cancelGeneration() = Unit
            override fun selectModelForTask(role: LlmTaskRole): String? = "/models/gemma-4-E4B-it.litertlm"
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
            ): Result<LocalLlmManager.LlmGenerationResult> = Result.success(
                LocalLlmManager.LlmGenerationResult("Прибыль 40 млн руб.", LocalLlmManager.LlmMetrics(5L, 10L, 50.0, 5))
            )

            override suspend fun generateCallForTaskWithThinking(
                role: LlmTaskRole,
                systemInstruction: String,
                userMessage: String,
                temperature: Double,
                topK: Int,
                topP: Double,
                maxOutputTokens: Int?,
                forceRecreateSession: Boolean,
                reuseSessionGroup: String?,
                onPartialThinking: suspend (String) -> Unit,
                onPartialText: suspend (String) -> Unit
            ): LlmCallResult {
                capturedFinalPrompt = userMessage
                onPartialThinking("Вычитаю расходы 80 из выручки 120.")
                onPartialText("Прибыль составила 40 млн руб.")
                return LlmCallResult.Success(
                    text = "Прибыль составила 40 млн руб.",
                    finishReason = "stop",
                    thinkingText = "Вычитаю расходы 80 из выручки 120."
                )
            }
        }

        val runner = SafeDocumentRunner(storage, fakeEngine)
        val result = runner.run(
            systemInstruction = storage.buildChatSystemInstruction(),
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(doc),
            userQuery = "Что в файле?",
            onPartialThinking = { streamedThoughts.add(it) }
        ).getOrThrow()

        assertTrue("Expected filename framing in prompt", capturedFinalPrompt.contains("quarterly_report.xlsx"))
        assertEquals("Вычитаю расходы 80 из выручки 120.", result.thinkingText)
        assertTrue(streamedThoughts.any { it.contains("Вычитаю расходы") })
        val badge = result.analysisSummaryBadge
        assertNotNull(badge)
        assertFalse("Badge must not mention legacy reading mode", badge!!.contains("Режим:"))
        assertFalse(badge.contains("Базовый"))
        assertFalse(badge.contains("Быстрый"))
        assertFalse(badge.contains("Точный"))
    }

    @Test
    fun `chatStore persists and restores thinkingText on assistant message`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val store = ChatStore(context, storage)
        val session = store.createChat("Тест размышлений")
        val msg = ChatMessage(
            sender = Sender.ASSISTANT,
            text = "Итоговый ответ.",
            thinkingText = "Краткая цепочка рассуждений."
        )
        store.writeMessages(session.id, listOf(msg))
        val loaded = store.readMessages(session.id)
        assertEquals(1, loaded.size)
        assertEquals("Итоговый ответ.", loaded.first().text)
        assertEquals("Краткая цепочка рассуждений.", loaded.first().thinkingText)
    }

    @Test
    fun `localLlmManager selectModelForTask returns null when unloaded without substitution`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = LocalLlmManager(context)
        assertNull(manager.selectModelForTask(LlmTaskRole.DOCUMENT_MAP))
        assertNull(manager.selectModelForTask(LlmTaskRole.DOCUMENT_REDUCE))
        assertNull(manager.selectModelForTask(LlmTaskRole.CHAT_FINAL))
        assertFalse(manager.isThinkingEnabled())
        manager.setThinkingEnabled(true)
        assertFalse("Thinking must stay disabled when no Gemma 4 model is loaded", manager.isThinkingEnabled())
    }
}
