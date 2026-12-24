package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EmptyOutputAndAuditTest {

    private data class RecordedCall(
        val role: LlmTaskRole,
        val systemInstruction: String,
        val userMessage: String,
        val maxOutputTokens: Int?,
        val forceRecreateSession: Boolean
    )

    private class CallFakeLlmEngine(
        private val handler: suspend (RecordedCall) -> LlmCallResult
    ) : LocalLlmEngine {
        val calls = mutableListOf<RecordedCall>()

        override fun isReady(): Boolean = true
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
            return when (
                val res = generateCallForTask(
                    role, systemInstruction, userMessage, temperature, topK, topP, maxOutputTokens, forceRecreateSession, onPartialText
                )
            ) {
                is LlmCallResult.Success -> Result.success(
                    LocalLlmManager.LlmGenerationResult(res.text, res.metrics, false)
                )
                is LlmCallResult.Cancelled -> Result.success(
                    LocalLlmManager.LlmGenerationResult("", LocalLlmManager.LlmMetrics(0, 1, 0.0, 0), true)
                )
                is LlmCallResult.EmptyOutput -> Result.failure(Exception("EmptyOutput"))
                is LlmCallResult.Error -> Result.failure(Exception(res.message, res.cause))
            }
        }

        override suspend fun generateCallForTask(
            role: LlmTaskRole,
            systemInstruction: String,
            userMessage: String,
            temperature: Double,
            topK: Int,
            topP: Double,
            maxOutputTokens: Int?,
            forceRecreateSession: Boolean,
            onPartialText: suspend (String) -> Unit
        ): LlmCallResult {
            val rec = RecordedCall(role, systemInstruction, userMessage, maxOutputTokens, forceRecreateSession)
            calls.add(rec)
            return handler(rec)
        }
    }

    private fun bigDoc(text: String, name: String = "report.txt"): AttachedFileDraft =
        AttachedFileDraft(
            id = "doc_1",
            fileName = name,
            extension = name.substringAfterLast('.', "txt"),
            extractedText = text,
            sizeBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
        )

    @Test
    fun `sanitizer neutralizes EOS turn markers and detects meaningful chunks`() {
        val dirty = "Код шаблона: <end_of_turn> <|im_end|> <|eot_id|> </s> <eos> <|start_header_id|>user\u200B"
        val clean = ResponseSanitizer.sanitizeChunkForLlmInput(dirty)
        assertFalse(clean.contains("<end_of_turn>"))
        assertFalse(clean.contains("<|im_end|>"))
        assertFalse(clean.contains("<|eot_id|>"))
        assertFalse(clean.contains("</s>"))
        assertFalse(clean.contains("<eos>"))
        assertFalse(clean.contains('\u200B'))
        assertTrue(clean.contains("‹end_of_turn›"))

        val borderOnly = "+-------+-------+\n| --- | === |\n+-------+-------+\n│ │ │\n"
        assertFalse(ResponseSanitizer.isMeaningfulChunk(borderOnly))
        assertFalse(ResponseSanitizer.isMeaningfulChunk("Короткая строка"))
        assertTrue(
            ResponseSanitizer.isMeaningfulChunk(
                "Отчёт по проекту Альфа за декабрь 2026 года содержит таблицу показателей выручки."
            )
        )
    }

    @Test
    fun `parseStatusCode extracts runtime codes 8 and 13`() {
        assertEquals(8, LocalLlmManager.parseStatusCode("INVALID_ARGUMENT: Status Code: 8 context exceeded"))
        assertEquals(13, LocalLlmManager.parseStatusCode("INTERNAL: Status Code 13 session crashed"))
        assertEquals(null, LocalLlmManager.parseStatusCode("No numeric code here"))
    }

    @Test
    fun `runner retries Map on EmptyOutput with recreated session and boosted output budget`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val content = buildString {
            repeat(18) { idx ->
                appendLine("Раздел $idx. Описание архитектуры системы хранения данных, таблиц учёта и контрольных метрик за 2026 год. Код модуля mod_$idx работает стабильно и без сбоев.")
            }
            repeat(120) {
                appendLine("Дополнительная строка отчёта с данными по продажам и параметрами конфигурации узлов кластера.")
            }
        }

        var mapCallNum = 0
        val fake = CallFakeLlmEngine { call ->
            when (call.role) {
                LlmTaskRole.DOCUMENT_MAP -> {
                    mapCallNum++
                    if (mapCallNum == 1) {
                        LlmCallResult.EmptyOutput(rawLength = 0, finishReason = "empty_eos")
                    } else {
                        LlmCallResult.Success("Краткая выжимка части: модуль, 2026, таблицы учёта.", "stop")
                    }
                }
                LlmTaskRole.DOCUMENT_REDUCE -> LlmCallResult.Success("Объединённая сводка документа.", "stop")
                else -> LlmCallResult.Success("Итоговый ответ по документу готов.", "stop")
            }
        }

        val runner = SafeDocumentRunner(storage, fake)
        val res = runner.run(
            systemInstruction = "Ты помощник.",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(bigDoc(content)),
            userQuery = "Суммируй весь файл целиком"
        ).getOrThrow()

        assertEquals(1, res.retriedSteps)
        assertEquals(0, res.emptyAfterRetryChunks)
        assertNotNull(res.analysisSummaryBadge)
        assertTrue(res.analysisSummaryBadge!!.contains("повторов: 1"))
        val firstMap = fake.calls[0]
        val secondMap = fake.calls[1]
        assertFalse(firstMap.forceRecreateSession)
        assertTrue(secondMap.forceRecreateSession)
        assertTrue(
            "Retry output budget should grow within limits: first=${firstMap.maxOutputTokens} second=${secondMap.maxOutputTokens}",
            (secondMap.maxOutputTokens ?: 0) >= (firstMap.maxOutputTokens ?: 0)
        )
    }

    @Test
    fun `runner retries on Status Code 13 and recreates session`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        var attempts = 0
        val fake = CallFakeLlmEngine { call ->
            attempts++
            if (attempts == 1) {
                LlmCallResult.Error(code = 13, message = "Status Code: 13 runtime error")
            } else {
                assertTrue("Retry after code 13 must recreate session", call.forceRecreateSession)
                LlmCallResult.Success("Восстановленный ответ после пересоздания сессии.", "stop")
            }
        }

        val runner = SafeDocumentRunner(storage, fake)
        val res = runner.run(
            systemInstruction = "Ты помощник.",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(bigDoc("Короткий документ с важным фактом про релиз 2027-01-15 и бюджет 50000.")),
            userQuery = "О чём этот документ?"
        ).getOrThrow()

        assertEquals(2, attempts)
        assertEquals(1, res.retriedSteps)
        assertTrue(res.text.contains("Восстановленный ответ"))
    }

    @Test
    fun `runner marks unread chunk explicitly when Map returns EmptyOutput twice`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)
        val content = buildString {
            repeat(180) { i ->
                appendLine("Строка номер $i: подробные сведения о модуле обработки таблиц, версии v$i.1 и результатах тестирования за декабрь 2026 года.")
            }
        }

        var mapAttemptsForFirst = 0
        val fake = CallFakeLlmEngine { call ->
            when (call.role) {
                LlmTaskRole.DOCUMENT_MAP -> {
                    mapAttemptsForFirst++
                    if (mapAttemptsForFirst <= 2) {
                        LlmCallResult.EmptyOutput(rawLength = 2, finishReason = "empty_eos")
                    } else {
                        LlmCallResult.Success("Данные остальных разделов извлечены.", "stop")
                    }
                }
                LlmTaskRole.DOCUMENT_REDUCE -> LlmCallResult.Success("Сводка с учётом маркера.", "stop")
                else -> LlmCallResult.Success("Финальный ответ пользователю.", "stop")
            }
        }

        val runner = SafeDocumentRunner(storage, fake)
        val res = runner.run(
            systemInstruction = "Ты помощник.",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(bigDoc(content)),
            userQuery = "Суммируй весь файл целиком"
        ).getOrThrow()

        assertTrue(res.emptyAfterRetryChunks >= 1)
        assertTrue(res.failedChunkMarkers.any { it.contains("пустой ответ модели") })
        assertTrue("Final answer must warn user about unread chunk", res.text.contains("Часть документа не удалось прочитать"))
        assertTrue(res.analysisSummaryBadge.orEmpty().contains("не прочитано: 1"))
    }

    @Test
    fun `runner returns failure on Final EmptyOutput and propagates Cancelled explicitly`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = DiaryStorage(context)

        val emptyFinal = CallFakeLlmEngine {
            LlmCallResult.EmptyOutput(rawLength = 0, finishReason = "empty_eos")
        }
        val errResult = SafeDocumentRunner(storage, emptyFinal).run(
            systemInstruction = "Ты помощник.",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Привет"
        )
        assertTrue("Final EmptyOutput must return failure, never empty string", errResult.isFailure)
        assertEquals(2, emptyFinal.calls.size)

        val cancelledEngine = CallFakeLlmEngine { LlmCallResult.Cancelled }
        val cancelResult = SafeDocumentRunner(storage, cancelledEngine).run(
            systemInstruction = "Ты помощник.",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Привет"
        ).getOrThrow()
        assertTrue(cancelResult.wasCancelled)
    }

    @Test
    fun `precompressor preserves repeated table rows`() {
        val tableDoc = (1..5).joinToString("\n") {
            "Статус | Активен | 100"
        } + "\nКонец отчёта с дополнительным описанием."
        val compressed = DocumentPreCompressor.compress(tableDoc, "status.csv", "csv")
        val keptRows = compressed.text.lines().count { it.contains("Активен") }
        assertTrue("Table rows must not be stripped as repeated headers, kept=$keptRows", keptRows >= 4)
    }
}
