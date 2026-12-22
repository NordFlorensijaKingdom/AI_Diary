package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentPipelineTest {

    @Test
    fun `extractFromBytes enforces 500k cap with warning on large table and list txt`() {
        val sb = StringBuilder(525_000)
        sb.appendLine("# Квартальный реестр операций")
        var idx = 1
        while (sb.length < 512_000) {
            sb.appendLine("Строка $idx | Подразделение-${idx % 12} | План: ${idx * 15} | Факт: ${idx * 14} | - Пункт списка $idx")
            idx++
        }

        val result = DocumentTextExtractor.extractFromBytes(
            fileName = "reestr_500k.txt",
            bytes = sb.toString().toByteArray(Charsets.UTF_8)
        ).getOrThrow()

        assertTrue("Expected originalCharCount > 500000, was ${result.originalCharCount}", result.originalCharCount > 500_000)
        assertTrue("Expected wasTruncated=true", result.wasTruncated)
        assertTrue("Expected length <= 500000, was ${result.text.length}", result.text.length <= DocumentTextExtractor.MAX_EXTRACTED_CHARS)
        assertNotNull("Expected user warning on truncation", result.warning)
        assertTrue(result.warning!!.contains("500000"))
    }

    @Test
    fun `extractFromBytes parses xlsx sharedStrings and trims empty tails`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("xl/workbook.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <workbook><sheets><sheet name="Продажи" sheetId="1"/></sheets></workbook>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("xl/sharedStrings.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <sst><si><t>Товар</t></si><si><t>Сумма</t></si><si><t>Ноутбук</t></si></sst>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <worksheet><sheetData>
                  <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c><c r="H1"><v></v></c></row>
                  <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>125000</v></c></row>
                </sheetData></worksheet>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }

        val doc = DocumentTextExtractor.extractFromBytes("report.xlsx", baos.toByteArray()).getOrThrow()
        assertTrue(doc.text.contains("[Продажи]"))
        assertTrue(doc.text.contains("Товар | Сумма"))
        assertTrue(doc.text.contains("Ноутбук | 125000"))
    }

    @Test
    fun `extractFromBytes parses docx paragraphs headings lists and tables`() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                """<?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Итоги года</w:t></w:r></w:p>
                    <w:p><w:pPr><w:numPr/></w:pPr><w:r><w:t>Выполнено 42 задачи</w:t></w:r></w:p>
                    <w:tbl><w:tr>
                      <w:tc><w:p><w:r><w:t>Модуль</w:t></w:r></w:p></w:tc>
                      <w:tc><w:p><w:r><w:t>Статус</w:t></w:r></w:p></w:tc>
                    </w:tr></w:tbl>
                  </w:body>
                </w:document>"""
                    .toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }

        val doc = DocumentTextExtractor.extractFromBytes("summary.docx", baos.toByteArray()).getOrThrow()
        assertTrue(doc.text.contains("## Итоги года"))
        assertTrue(doc.text.contains("- Выполнено 42 задачи"))
        assertTrue(doc.text.contains("Модуль | Статус"))
    }

    @Test
    fun `safeDocumentRunner processes 500k char table and list without exceeding 4096 tokens`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        val largeTable = buildString(500_500) {
            appendLine("[Лист Отчёт]")
            var i = 1
            while (length < 499_800) {
                appendLine("$i | Клиент-$i | Статус: Активен | Сумма: ${i * 100} | Комментарий по договору и плану работ")
                i++
            }
        }
        val attachment = AttachedFileDraft(
            fileName = "big_table_500k.xlsx",
            extension = "xlsx",
            sizeBytes = largeTable.toByteArray().size.toLong(),
            extractedText = largeTable.take(DocumentTextExtractor.MAX_EXTRACTED_CHARS),
            extractionTimeMs = 12L
        )

        var maxObservedTokens = 0
        var llmCalls = 0
        val progressEvents = mutableListOf<SafeDocumentRunner.DocumentProcessingProgress>()

        val runner = SafeDocumentRunner(diaryStorage) { sys, usr, onPartial ->
            llmCalls++
            val est = TokenEstimator.estimatePromptInputTokens(sys, usr)
            if (est > maxObservedTokens) maxObservedTokens = est
            if (est > TokenEstimator.MAX_CONTEXT_TOKENS) {
                return@SafeDocumentRunner Result.failure(
                    IllegalStateException("Status Code: 8 - Input token count ($est) exceeds 4096")
                )
            }
            val reply = if (usr.contains("[СВОДКА ПО ДОКУМЕНТУ]")) {
                val finalAnswer = "Сводный анализ завершён: обработан реестр без переполнения контекста."
                onPartial("Сводный анализ ")
                onPartial(finalAnswer)
                finalAnswer
            } else if (usr.contains("Фрагмент ")) {
                "- Батч #$llmCalls: обработан список клиентов, статусы Активен и суммы по договорам.\n" +
                    "- Зафиксированы ключевые показатели отчёта, комментарии по работам и контрольные значения."
            } else {
                "Выжимка батча #$llmCalls: ключевые показатели сохранены."
            }
            Result.success(
                LocalLlmManager.LlmGenerationResult(
                    text = reply,
                    metrics = LocalLlmManager.LlmMetrics(ttftMs = 15L, totalMs = 30L, tokensPerSec = 45.0, generatedTokens = 16),
                    wasCancelled = false
                )
            )
        }

        val streamedChunks = mutableListOf<String>()
        val res = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(),
            recentMessages = listOf(ChatMessage(sender = Sender.USER, text = "Предыдущее сообщение")),
            memoryBlock = "#IDX\nC01|Работа|t:таблицы",
            attachments = listOf(attachment),
            userQuery = "Суммируй основные итоги таблицы",
            onProgress = { p -> if (p != null) progressEvents.add(p) },
            onPartialText = { partial -> streamedChunks.add(partial) }
        ).getOrThrow()

        assertTrue("Expected Map-Reduce path for 500K doc", res.usedMapReduce)
        assertTrue("Expected many chunks (> 50), got ${res.chunkCount}", res.chunkCount > 50)
        assertTrue("Expected excludedHistoryForFit=true", res.excludedHistoryForFit)
        assertFalse("Expected not cancelled", res.wasCancelled)
        assertTrue("Expected peak tokens <= 4096, was $maxObservedTokens", maxObservedTokens <= TokenEstimator.MAX_CONTEXT_TOKENS)
        assertTrue("Expected Map & Reduce & Финал stages", progressEvents.any { it.stageLabel == "Map" } && progressEvents.any { it.stageLabel == "Reduce" } && progressEvents.any { it.stageLabel == "Финал" })
        assertTrue("Expected final streaming callbacks", streamedChunks.size >= 2)
        assertEquals("Сводный анализ завершён: обработан реестр без переполнения контекста.", res.text)
    }

    @Test
    fun `safeDocumentRunner trims history before switching to Map-Reduce on medium file`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        val longHistory = (1..8).map { idx ->
            ChatMessage(
                sender = if (idx % 2 == 0) Sender.ASSISTANT else Sender.USER,
                text = "Длинный исторический контекст номер $idx " + "слово ".repeat(180)
            )
        }
        val mediumDoc = AttachedFileDraft(
            fileName = "medium.txt",
            extension = "txt",
            sizeBytes = 2400L,
            extractedText = "Пункт отчёта. ".repeat(120),
            extractionTimeMs = 4L
        )

        val runner = SafeDocumentRunner(diaryStorage) { sys, usr, onPartial ->
            val est = TokenEstimator.estimatePromptInputTokens(sys, usr)
            assertTrue("Prompt exceeds budget: $est", est <= TokenEstimator.MAX_CONTEXT_TOKENS)
            onPartial("Готово")
            Result.success(
                LocalLlmManager.LlmGenerationResult(
                    text = "Готово",
                    metrics = LocalLlmManager.LlmMetrics(10L, 20L, 30.0, 4),
                    wasCancelled = false
                )
            )
        }

        val res = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(),
            recentMessages = longHistory,
            memoryBlock = "#IDX\nC01|Отчёты|t:итоги",
            attachments = listOf(mediumDoc),
            userQuery = "Кратко резюмируй документ"
        ).getOrThrow()

        assertFalse("Expected direct call without Map-Reduce", res.usedMapReduce)
        assertTrue("Expected history to be excluded so document fits directly", res.excludedHistoryForFit)
        assertEquals(1, res.chunkCount)
    }

    @Test
    fun `safeDocumentRunner splits 38500 char doc into 4 to 8 chunks, skips Reduce and isolates Map from diary`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        val mixedScenario = buildString(39_000) {
            appendLine("# Сценарий защиты лабораторных работ ЛР4-ЛР7")
            var block = 1
            while (length < 38_480) {
                appendLine("## Модуль $block: Обработчик данных и маршрутизация памяти")
                appendLine("Функция processBatch_$block принимает параметры config и state, проверяет контрольные суммы и сохраняет результат в локальный индекс. Порог задержки: ${block * 12} мс.")
                appendLine("fun calculateMetrics_$block(items: List<Int>): Double { return items.sum().toDouble() / (items.size.coerceAtLeast(1)) }")
                appendLine()
                block++
            }
        }.take(38_480)

        val attachment = AttachedFileDraft(
            fileName = "Сценарий_защиты_ЛР4_5_6_7_100проц_кода.docx",
            extension = "docx",
            sizeBytes = mixedScenario.toByteArray().size.toLong(),
            extractedText = mixedScenario,
            extractionTimeMs = 15L
        )

        val mapUserPrompts = mutableListOf<String>()
        var finalUserPrompt: String? = null
        val progressEvents = mutableListOf<SafeDocumentRunner.DocumentProcessingProgress>()

        val runner = SafeDocumentRunner(diaryStorage) { sys, usr, onPartial ->
            val est = TokenEstimator.estimatePromptInputTokens(sys, usr)
            assertTrue("Prompt exceeds 4096 budget: $est", est <= TokenEstimator.MAX_CONTEXT_TOKENS)
            val reply = if (usr.contains("[СВОДКА ПО ДОКУМЕНТУ]")) {
                finalUserPrompt = usr
                val ans = "Краткий разбор документа: описаны модули обработки данных и функции расчёта метрик."
                onPartial(ans)
                ans
            } else {
                mapUserPrompts.add(usr)
                "- Модуль обработки batch, расчёт метрик, пороги задержки."
            }
            Result.success(
                LocalLlmManager.LlmGenerationResult(
                    text = reply,
                    metrics = LocalLlmManager.LlmMetrics(12L, 25L, 42.0, 20),
                    wasCancelled = false
                )
            )
        }

        val res = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(),
            recentMessages = emptyList(),
            memoryBlock = "[ПАМЯТЬ]\n#IDX\nC01|Проект|t:тест\n- [W:HIGH] Важный факт пользователя [E:проект]\n[/ПАМЯТЬ]",
            attachments = listOf(attachment),
            userQuery = "Кратко перескажи что в файле",
            onProgress = { p -> if (p != null) progressEvents.add(p) }
        ).getOrThrow()

        assertTrue("Expected Map-Reduce path", res.usedMapReduce)
        assertTrue("Expected 4..8 chunks for 38480 chars, got ${res.chunkCount}", res.chunkCount in 4..8)
        assertEquals("Expected 0 Reduce rounds when Map summaries fit Final", 0, res.reduceRounds)
        mapUserPrompts.forEach { prompt ->
            assertFalse("Map must NOT contain #IDX", prompt.contains("#IDX"))
            assertFalse("Map must NOT contain [ПАМЯТЬ]", prompt.contains("[ПАМЯТЬ]", ignoreCase = true))
            assertFalse("Map must NOT contain cluster details", prompt.contains("Важный факт пользователя"))
        }
        val capturedFinalPrompt = requireNotNull(finalUserPrompt) { "Expected Final prompt" }
        assertTrue("Final should include sanitized memory", capturedFinalPrompt.contains("C01|Проект"))
        assertFalse("Final memory should strip [W:HIGH]", capturedFinalPrompt.contains("[W:HIGH]"))
        assertTrue(progressEvents.any { it.detailMessage.contains("· этап Map") })
        assertTrue(progressEvents.any { it.detailMessage == "Этап Финал · формирую ответ" })
    }

    @Test
    fun `responseSanitizer strips leaked memory blocks in streaming and final modes`() {
        assertEquals("", ResponseSanitizer.sanitizeAssistantOutput("[пам", isStreaming = true))
        assertEquals("", ResponseSanitizer.sanitizeAssistantOutput("[ПАМЯТЬ #IDX", isStreaming = true))

        val leaked = """
            [Память]
            - C01|Работа: тест
            [/Память]

            Вот краткий ответ по вашему файлу.
        """.trimIndent()
        val cleaned = ResponseSanitizer.sanitizeAssistantOutput(leaked, isStreaming = false)
        assertFalse(cleaned.contains("Память", ignoreCase = true))
        assertFalse(cleaned.contains("C01|Работа"))
        assertEquals("Вот краткий ответ по вашему файлу.", cleaned)
    }

    @Test
    fun `consolidation prompt and patch applier preserve answers about attached files`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val chatId = "test_file_consolidation"
        diaryStorage.clearChatDiary(chatId, DiaryType.SMART)

        val msgs = listOf(
            ChatMessage(
                sender = Sender.USER,
                text = "Кратко объясни архитектуру этого отчёта",
                attachmentNames = listOf("architecture_notes.docx"),
                attachmentMetas = listOf(AttachmentMeta("architecture_notes.docx", 4096L, 3500))
            ),
            ChatMessage(
                sender = Sender.ASSISTANT,
                text = "Документ описывает модуль PaymentGateway с ретраями каждые 30 секунд и базой PostgreSQL."
            )
        )

        val promptData = diaryStorage.buildConsolidationPrompt(chatId, DiaryType.SMART, msgs)
        assertTrue(promptData.userPrompt.contains("[Файлы: architecture_notes.docx]"))
        assertTrue(promptData.userPrompt.contains("PaymentGateway"))

        val payload = MemoryOpsPayload(
            ops = listOf(
                MemoryOp(
                    op = MemoryOpType.NEW,
                    title = "Модуль PaymentGateway",
                    topic = "payment_gateway",
                    tags = listOf("платежи", "postgresql"),
                    facts = listOf("Из architecture_notes.docx: PaymentGateway делает ретраи каждые 30 секунд и использует PostgreSQL"),
                    importance = FactImportance.HIGH,
                    confidence = 0.9
                )
            )
        )

        val outcome = diaryStorage.applyConsolidationOps(
            chatId = chatId,
            writeMode = DiaryWriteMode.USED_ONLY,
            readType = DiaryType.SMART,
            payload = payload,
            recentMessages = msgs,
            messagesDelta = 2,
            promptEstimatedTokens = promptData.estimatedTokens,
            usedRetry = false
        ).getOrThrow()

        assertEquals(1, outcome.report.newCount)
        assertTrue(outcome.state.content.contains("PaymentGateway"))
        diaryStorage.clearChatDiary(chatId, DiaryType.SMART)
    }

    @Test
    fun `documentPreCompressor removes repeated headers dividers page counters and builds TOC`() {
        val raw = buildString {
            appendLine("# Введение")
            appendLine("Конфиденциальный отчёт компании")
            appendLine("====================")
            appendLine("Стр. 1 из 5")
            appendLine("Описание архитектуры системы.")
            appendLine()
            appendLine()
            appendLine()
            appendLine("Конфиденциальный отчёт компании")
            appendLine("--------------------")
            appendLine("Стр. 2 из 5")
            appendLine("## Таблица продаж")
            appendLine("Товар   |   Цена   |   |   ")
            appendLine("Ноутбук | 125000   |   |   ")
            appendLine("Конфиденциальный отчёт компании")
            appendLine("Стр. 3 из 5")
            appendLine("Итог: 125000 руб.")
        }

        val compressed = DocumentPreCompressor.compress(raw, "report.txt", "txt")
        assertTrue("Expected compressed length < original", compressed.compressedChars < compressed.originalChars)
        assertTrue("Expected noise lines removed", compressed.removedNoiseLines >= 5)
        assertFalse(compressed.text.contains("===================="))
        assertFalse(compressed.text.contains("Стр. 2 из 5"))
        assertFalse(compressed.text.contains("Конфиденциальный отчёт компании"))
        assertTrue(compressed.text.contains("Товар\tЦена"))
        assertTrue(compressed.text.contains("Ноутбук\t125000"))
        assertEquals(2, compressed.sections.size)
    }

    @Test
    fun `safeDocumentRunner uses selective Map for targeted query and scans all on full-sweep query`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        val multiSectionDoc = buildString {
            for (i in 1..6) {
                appendLine("## Раздел $i: Модуль_${i}")
                if (i == 4) {
                    appendLine("Уникальный параметр QuantumGate_998 установлен в 42 мс для резервного кластера.")
                }
                appendLine("Стандартное описание блока обработки данных номер $i. ".repeat(140))
                appendLine()
            }
        }
        val attachment = AttachedFileDraft(
            fileName = "architecture.txt",
            extension = "txt",
            sizeBytes = multiSectionDoc.toByteArray().size.toLong(),
            extractedText = multiSectionDoc,
            extractionTimeMs = 5L
        )

        val runner = SafeDocumentRunner(diaryStorage) { _, usr, _ ->
            val reply = if (usr.contains("[СВОДКА ПО ДОКУМЕНТУ]")) {
                "QuantumGate_998 = 42 мс"
            } else {
                "- Выжимка части: найдено описание блока."
            }
            Result.success(
                LocalLlmManager.LlmGenerationResult(
                    text = reply,
                    metrics = LocalLlmManager.LlmMetrics(10L, 20L, 40.0, 12),
                    wasCancelled = false
                )
            )
        }

        val selectiveRes = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(),
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(attachment),
            userQuery = "Какое значение у параметра QuantumGate_998?"
        ).getOrThrow()

        assertTrue("Expected selective Map to engage", selectiveRes.usedSelectiveMap)
        assertTrue(
            "Expected fewer filtered chunks (${selectiveRes.chunksAfterFilter}) than total (${selectiveRes.chunksBeforeFilter})",
            selectiveRes.chunksAfterFilter < selectiveRes.chunksBeforeFilter
        )
        assertTrue(selectiveRes.llmCallCount < selectiveRes.chunksBeforeFilter + 1)

        val fullRes = runner.run(
            systemInstruction = diaryStorage.buildChatSystemInstruction(),
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = listOf(attachment),
            userQuery = "Суммируй весь файл целиком"
        ).getOrThrow()

        assertFalse("Expected full-sweep query to disable selective Map", fullRes.usedSelectiveMap)
        assertEquals(fullRes.chunksBeforeFilter, fullRes.chunksAfterFilter)
    }

    @Test
    fun `modelWeightClassifier distinguishes light medium and heavy local models and builds routing plan`() {
        val gb = 1024L * 1024L * 1024L
        val qwenLight = InstalledModelInfo("/models/Qwen3-1.7B-Q4.litertlm", "Qwen3-1.7B-Q4.litertlm", (1.15 * gb).toLong())
        val gemmaMid = InstalledModelInfo("/models/gemma-3-4b-it-int4.litertlm", "gemma-3-4b-it-int4.litertlm", (2.5 * gb).toLong())
        val gemmaHeavy = InstalledModelInfo("/models/gemma-4-E4B-it.litertlm", "gemma-4-E4B-it.litertlm", (3.66 * gb).toLong())

        val cLight = ModelWeightClassifier.classify(qwenLight)
        val cMid = ModelWeightClassifier.classify(gemmaMid)
        val cHeavy = ModelWeightClassifier.classify(gemmaHeavy)

        assertEquals(ModelWeightTier.LIGHT, cLight.tier)
        assertEquals(ModelWeightTier.MEDIUM, cMid.tier)
        assertEquals(ModelWeightTier.HEAVY, cHeavy.tier)
        assertEquals(4, cLight.quantBits)

        val plan = ModelWeightClassifier.buildRoutingPlan(
            installed = listOf(qwenLight, gemmaHeavy),
            loadedPath = gemmaHeavy.path
        )
        assertEquals(qwenLight.path, plan.mapModelPath)
        assertEquals(qwenLight.path, plan.reduceModelPath)
        assertEquals(gemmaHeavy.path, plan.finalModelPath)
    }
}

