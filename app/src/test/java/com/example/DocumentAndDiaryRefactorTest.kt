package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocumentAndDiaryRefactorTest {

    private class FakeEngine(
        private val maxCtx: Int,
        private val handler: suspend (
            role: LlmTaskRole,
            systemInstruction: String,
            userMessage: String,
            maxOutputTokens: Int?,
            onPartialText: suspend (String) -> Unit
        ) -> Result<LocalLlmManager.LlmGenerationResult>
    ) : LocalLlmEngine {
        override fun isReady(): Boolean = true
        override fun cancelGeneration() = Unit
        override fun selectModelForTask(role: LlmTaskRole): String? = "fake-gemma-4"
        override fun getEffectiveMaxNumTokens(): Int = maxCtx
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
        ): Result<LocalLlmManager.LlmGenerationResult> =
            handler(role, systemInstruction, userMessage, maxOutputTokens, onPartialText)
    }

    @Test
    fun `round trip serialize parse reindex and queryBm25 indexes entities aliases summaryLines and uppercase IDs`() {
        val dir = Files.createTempDirectory("diary_roundtrip_test").toFile()
        try {
            val storage = ClusterStorageManager()
            val indexer = DiaryIndexer(storage)
            val bm25File = File(dir, ClusterStorageManager.BM25_INDEX_FILE_NAME)

            val cluster = DiaryCluster(
                id = "c07",
                title = "Платёжный контур",
                domainTag = "payments",
                relations = listOf("C02"),
                entities = listOf("ZephyrPay", "KafkaCluster"),
                aliases = listOf("зефирпей", "очередь_платежей"),
                summaryLines = listOf("- [W:HIGH] Резкий переход на EventLedgerX в декабре"),
                lines = listOf(
                    "- Сервис обрабатывает 1200 транзакций в секунду",
                    "- Использует ретраи каждые 15 секунд"
                ),
                keywords = listOf("платежи", "ретраи"),
                shardFileName = "topics/payments.txt"
            )

            // 1. Проверка writeInvertedIndex напрямую: нижний регистр ID -> верхний, поля entities/aliases/summaryLines индексируются
            DiaryCodec.writeInvertedIndex(bm25File, listOf(cluster))
            assertEquals(listOf("C07"), DiaryCodec.queryBm25(bm25File, "ZephyrPay", topK = 3))
            assertEquals(listOf("C07"), DiaryCodec.queryBm25(bm25File, "зефирпей", topK = 3))
            assertEquals(listOf("C07"), DiaryCodec.queryBm25(bm25File, "EventLedgerX", topK = 3))

            // 2. Round-trip serialize -> parse -> reindexAll (с удалённым/повреждённым manifest.json)
            val doc = DiaryDocument(
                mode = DiaryType.SMART,
                processedMessages = 42,
                updatedDate = "2026-12-20",
                clusters = listOf(cluster.copy(id = "C07"))
            )
            val serialized = DiaryCodec.serializeFullDocument(doc, includeBodies = true)
            val parsed = DiaryCodec.parseDocument(serialized, DiaryType.SMART)
            assertEquals(42, parsed.processedMessages)
            assertEquals(1, parsed.clusters.size)
            assertTrue(parsed.clusters.first().entities.contains("ZephyrPay"))
            assertTrue(parsed.clusters.first().aliases.contains("зефирпей"))
            assertTrue(parsed.clusters.first().summaryLines.any { it.contains("EventLedgerX") })

            val shardFile = File(dir, "topics/payments.txt")
            shardFile.parentFile?.mkdirs()
            shardFile.writeText(
                "#META v=1 mode=smart msgs=42/100 updated=2026-12-20\n\n" +
                    DiaryCodec.serializeClusterBlock(parsed.clusters.first()),
                Charsets.UTF_8
            )
            // Имитируем повреждённый manifest.json и отдельный memory_index.txt с msgs=57
            File(dir, ClusterStorageManager.MANIFEST_FILE_NAME).writeText("{corrupted-json", Charsets.UTF_8)
            File(dir, ClusterStorageManager.MEMORY_INDEX_FILE_NAME).writeText(
                "#META v=3 mode=smart msgs=57/∞ updated=2026-12-21\n#IDX\n- C07 | payments | ~90t | платежи | file=topics/payments.txt",
                Charsets.UTF_8
            )

            val report = indexer.reindexAll(dir, DiaryType.SMART)
            assertEquals(1, report.clusterCount)
            val rebuiltManifest = storage.loadManifest(dir, DiaryType.SMART)
            assertEquals(57, rebuiltManifest.processedMessages)
            assertEquals(listOf("C07"), DiaryCodec.queryBm25(bm25File, "KafkaCluster", topK = 3))
            assertEquals(listOf("C07"), DiaryCodec.queryBm25(bm25File, "EventLedgerX", topK = 3))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `manifest fromTsv restores updatedAtMillis from ISO date and falls back to 0L on invalid date`() {
        val tsv = """
            cluster_id	file_path	topic	entities	aliases	links	updated_at	fact_count	tier
            C01	topics/work.txt	work	PostgreSQL	pg	C02	2026-12-15	4	hot
            C02	topics/bad.txt	misc	Note	n		not-a-date	2	warm
        """.trimIndent()

        val entries = DiaryManifest.fromTsv(tsv, DiaryType.SMART)
        assertEquals(2, entries.size)
        assertTrue("Expected restored millis > 0 for valid ISO date", entries[0].updatedAtMillis > 0L)
        assertEquals(0L, entries[1].updatedAtMillis)
    }

    @Test
    fun `parseDocument plain text fallback avoids overwriting existing C01`() {
        val raw = """
            #META v=1 mode=smart msgs=5/100 updated=2026-12-20
            #IDX
            - C01 | existing | ~40t | проект, база | shard=topics/existing.txt
            Просто плоская строка без заголовка кластера
        """.trimIndent()

        val parsed = DiaryCodec.parseDocument(raw, DiaryType.SMART)
        val ids = parsed.clusters.map { it.id }.toSet()
        assertTrue("Expected C01 to remain intact", "C01" in ids)
        assertTrue("Expected fallback cluster to use free ID C02", "C02" in ids)
        val fallback = parsed.clusters.first { it.id == "C02" }
        assertTrue(fallback.lines.any { it.contains("плоская строка") })
    }

    @Test
    fun `parseIndexOnly supports both shard and file attributes without polluting keywords`() {
        val tmp = File.createTempFile("idx_parse_test", ".txt")
        try {
            tmp.writeText(
                """
                #META v=3 mode=smart msgs=12/∞ updated=2026-12-20
                #IDX
                - C01 | work | ~100t | котлин, compose | shard=topics/work.txt
                - C02 | finance | ~80t | бюджет, план | file=topics/finance.txt | tier=hot | facts=3 | date=2026-12-20 | ent=Банк | links=C01
                [C01] Заголовок
                - тело
                """.trimIndent(),
                Charsets.UTF_8
            )
            val parsed = DiaryCodec.parseIndexOnly(tmp, DiaryType.SMART)
            assertEquals(12, parsed.processedMessages)
            assertEquals(2, parsed.clusters.size)
            assertEquals("topics/work.txt", parsed.clusters[0].shardFileName)
            assertEquals(listOf("котлин", "compose"), parsed.clusters[0].keywords)
            assertEquals("topics/finance.txt", parsed.clusters[1].shardFileName)
            assertEquals(listOf("бюджет", "план"), parsed.clusters[1].keywords)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun `mergeClusterLines preserves all HIGH items in SMART_FAST and compacts long lines without wiping attributes`() {
        val initialLines = (1..14).map { i -> "- [W:HIGH] Критичный факт $i" } + listOf(
            "- [W:LOW] Мелкий факт A",
            "- [W:LOW] Мелкий факт B"
        )
        val smartFastDoc = DiaryDocument(
            mode = DiaryType.SMART_FAST,
            processedMessages = 10,
            updatedDate = "2026-12-20",
            clusters = listOf(DiaryCluster(id = "C01", title = "Тест", lines = initialLines))
        )
        val fastUpdated = DiaryCodec.applyPatch(
            doc = smartFastDoc,
            ops = listOf(
                DiaryPatchOp(
                    clusterId = "C01",
                    title = null,
                    domainTag = null,
                    relations = emptyList(),
                    replaceFacts = emptyList(),
                    mergeFacts = listOf("[W:LOW] Новый мелкий факт C"),
                    dropOutdatedFacts = emptyList()
                )
            ),
            mode = DiaryType.SMART_FAST,
            processedMessagesDelta = 1
        )
        val highCount = fastUpdated.clusters.first().lines.count { it.contains("[W:HIGH]") }
        assertEquals("SMART_FAST must not drop any [W:HIGH] lines", 14, highCount)

        // Проверка сохранения [W:HIGH] и связи:Cxx при REPLACE и компактного слияния >220 символов
        val longOld = "- [W:HIGH] Архитектура: старт системы; сегмент 1 " + "деталь ".repeat(14) +
            "; связи:C05; финальный модуль обработки данных " + "проверка ".repeat(14)
        val smartDoc = DiaryDocument(
            mode = DiaryType.SMART,
            processedMessages = 5,
            updatedDate = "2026-12-20",
            clusters = listOf(DiaryCluster(id = "C01", title = "Архитектура", lines = listOf(longOld)))
        )
        val mergedDoc = DiaryCodec.applyPatch(
            doc = smartDoc,
            ops = listOf(
                DiaryPatchOp(
                    clusterId = "C01",
                    title = null,
                    domainTag = null,
                    relations = emptyList(),
                    replaceFacts = emptyList(),
                    mergeFacts = listOf("Архитектура: добавлен кеш Redis"),
                    dropOutdatedFacts = emptyList()
                )
            ),
            mode = DiaryType.SMART,
            processedMessagesDelta = 1
        )
        val mergedLine = mergedDoc.clusters.first().lines.first()
        assertTrue("Expected [W:HIGH] preserved on long merge", mergedLine.contains("[W:HIGH]"))
        assertTrue("Expected связи:C05 preserved on long merge", mergedLine.contains("связи:C05"))
        assertTrue("Expected new fact present on long merge", mergedLine.contains("Redis"))

        val replacedDoc = DiaryCodec.applyPatch(
            doc = smartDoc,
            ops = listOf(
                DiaryPatchOp(
                    clusterId = "C01",
                    title = null,
                    domainTag = null,
                    relations = emptyList(),
                    replaceFacts = listOf("Архитектура: переход на Kotlin Multiplatform"),
                    mergeFacts = emptyList(),
                    dropOutdatedFacts = emptyList()
                )
            ),
            mode = DiaryType.SMART,
            processedMessagesDelta = 1
        )
        val replacedLine = replacedDoc.clusters.first().lines.first()
        assertTrue("Expected [W:HIGH] preserved on REPLACE", replacedLine.contains("[W:HIGH]"))
        assertTrue("Expected связи:C05 preserved on REPLACE", replacedLine.contains("связи:C05"))
    }

    @Test
    fun `resolveSafeFile blocks traversal null byte and directory prefix collision`() {
        val root = Files.createTempDirectory("safe_path_test").toFile()
        try {
            val fastDir = File(root, "fast").apply { mkdirs() }
            val evilSibling = File(root, "fast_evil").apply { mkdirs() }
            File(evilSibling, "secret.txt").writeText("top secret")

            val storage = ClusterStorageManager()
            assertNull(storage.resolveSafeFile(fastDir, "../fast_evil/secret.txt"))
            assertNull(storage.resolveSafeFile(fastDir, "topics/ok.txt\u0000.jpg"))
            assertNull(storage.resolveSafeFile(fastDir, "/etc/passwd"))
            val valid = storage.resolveSafeFile(fastDir, "topics/work.txt")
            assertNotNull(valid)
            assertTrue(valid!!.path.startsWith(fastDir.canonicalPath + File.separator))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `diaryStorage formatAttachmentsForPrompt and buildChatUserMessage respect budgets`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        val largeAttachment = AttachedFileDraft(
            fileName = "big.txt",
            extension = "txt",
            sizeBytes = 5000L,
            extractedText = "Тестовая строка документа. ".repeat(120),
            extractionTimeMs = 2L
        )
        val maxChars = 240
        val formatted = diaryStorage.formatAttachmentsForPrompt(listOf(largeAttachment), maxTotalChars = maxChars)
        assertTrue(
            "Expected formatted length (${formatted.length}) <= maxChars ($maxChars)",
            formatted.length <= maxChars
        )

        val longMsg = diaryStorage.buildChatUserMessage(
            recentMessages = (1..6).map { ChatMessage(sender = Sender.USER, text = "История сообщение $it ".repeat(20)) },
            newUserMessage = "Найди итог",
            memoryBlock = "C01 | тема | факты ".repeat(30),
            attachmentsBlock = "Данные файла ".repeat(80),
            attachmentNames = listOf("report.txt"),
            maxTotalTokens = 260
        )
        assertTrue(longMsg.contains("Запрос: Найди итог"))
        assertTrue(
            "Expected built message tokens (${TokenEstimator.estimateTokens(longMsg)}) <= 260",
            TokenEstimator.estimateTokens(longMsg) <= 260
        )
    }

    @Test
    fun `safeDocumentRunner adapts to 4096 6144 8192 and handles negation queries with selective Map`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)

        // Проверка detectQueryIntent на отрицания и точечные запросы
        val probeRunner = SafeDocumentRunner(diaryStorage) { _, _, _ ->
            Result.success(
                LocalLlmManager.LlmGenerationResult("", LocalLlmManager.LlmMetrics(1L, 1L, 1.0, 0), false)
            )
        }
        val negatedIntent = probeRunner.detectQueryIntent("Не пересказывай весь файл, найди значение QuantumGate_998")
        assertFalse("Negated 'не пересказывай' must not force full-document sweep", negatedIntent.isFullDocumentSweep)

        val softTargetedIntent = probeRunner.detectQueryIntent("Сделай краткое резюме только где указан параметр QuantumGate_998")
        assertFalse("Targeted query with exact signal must not force full-document sweep", softTargetedIntent.isFullDocumentSweep)

        val explicitFullIntent = probeRunner.detectQueryIntent("Суммируй весь файл целиком")
        assertTrue("Explicit full-sweep query must enable full scan", explicitFullIntent.isFullDocumentSweep)

        // Проверка ограничения соседних чанков по бюджету токенов
        val syntheticChunks = (1..6).map { i ->
            if (i == 3) "Заголовок QuantumGate_998 " + "x".repeat(400) else "Раздел $i " + "y".repeat(400)
        }
        val limitedSelection = probeRunner.selectChunkIndicesForQuery(
            chunks = syntheticChunks,
            userQuery = "Найди QuantumGate_998",
            intent = negatedIntent,
            maxTotalTokens = TokenEstimator.estimateTokens(syntheticChunks[2]) + 10
        )
        assertTrue("Neighbor expansion must respect maxTotalTokens", limitedSelection.size < syntheticChunks.size)
        assertTrue(limitedSelection.contains(2))

        // Проверка работы SafeDocumentRunner на окнах 4096, 6144 и 8192
        val docText = buildString {
            for (i in 1..6) {
                appendLine("## Раздел $i: Модуль_$i")
                if (i == 4) {
                    appendLine("Уникальный параметр QuantumGate_998 установлен в 42 мс.")
                }
                appendLine("Подробное описание обработки блока номер $i. ".repeat(140))
                appendLine()
            }
        }
        val attachment = AttachedFileDraft(
            fileName = "spec.txt",
            extension = "txt",
            sizeBytes = docText.toByteArray().size.toLong(),
            extractedText = docText,
            extractionTimeMs = 5L
        )

        val chunksByWindow = mutableMapOf<Int, Int>()
        for (window in TokenEstimator.MAX_NUM_TOKENS_OPTIONS) {
            var peakEst = 0
            val engine = FakeEngine(maxCtx = window) { _, sys, usr, _, _ ->
                val stage = when {
                    usr.contains("[СВОДКА ПО ДОКУМЕНТУ]") -> TokenEstimator.PromptStage.FINAL
                    usr.contains("Фрагмент прикреплённого файла") -> TokenEstimator.PromptStage.MAP
                    usr.contains("Выжимки частей файла") -> TokenEstimator.PromptStage.REDUCE
                    else -> TokenEstimator.PromptStage.DIRECT
                }
                val est = TokenEstimator.estimatePromptInputTokens(sys, usr, stage)
                if (est > peakEst) peakEst = est
                assertTrue("Window $window exceeded: est=$est", est <= window)
                val reply = if (stage == TokenEstimator.PromptStage.FINAL) {
                    "QuantumGate_998 = 42 мс"
                } else {
                    "- Выжимка блока с параметрами."
                }
                Result.success(
                    LocalLlmManager.LlmGenerationResult(
                        text = reply,
                        metrics = LocalLlmManager.LlmMetrics(8L, 16L, 40.0, 12),
                        wasCancelled = false
                    )
                )
            }
            val runner = SafeDocumentRunner(diaryStorage, engine)
            val res = runner.run(
                systemInstruction = diaryStorage.buildChatSystemInstruction(),
                recentMessages = emptyList(),
                memoryBlock = "",
                attachments = listOf(attachment),
                userQuery = "Не пересказывай весь файл, найди значение QuantumGate_998"
            ).getOrThrow()

            chunksByWindow[window] = res.chunksBeforeFilter
            assertTrue("Expected peakEst <= $window, was $peakEst", peakEst <= window)
            if (res.usedMapReduce) {
                assertTrue("Expected selective Map for negation query at $window", res.usedSelectiveMap)
            }
        }
        assertTrue(
            "Expected larger context window (8192) to produce <= chunks than 4096 ($chunksByWindow)",
            chunksByWindow[8192]!! <= chunksByWindow[4096]!!
        )
    }

    @Test
    fun `tokenEstimator differentiates frameOverhead by stage and normalizes unknown maxNumTokens`() {
        assertEquals(TokenEstimator.MAX_CONTEXT_TOKENS, TokenEstimator.normalizeMaxNumTokens(-100))
        assertEquals(TokenEstimator.MAX_CONTEXT_TOKENS, TokenEstimator.normalizeMaxNumTokens(12345))
        assertEquals(6144, TokenEstimator.normalizeMaxNumTokens(6144))
        assertEquals(8192, TokenEstimator.normalizeMaxNumTokens(8192))

        val mapOverhead = TokenEstimator.frameOverheadTokens(TokenEstimator.PromptStage.MAP)
        val finalOverhead = TokenEstimator.frameOverheadTokens(TokenEstimator.PromptStage.FINAL)
        assertTrue("Expected FINAL frame overhead > MAP frame overhead", finalOverhead > mapOverhead)

        val mapBudget4k = TokenEstimator.maxMapInputTokensForReserve(200, 4096)
        val mapBudget8k = TokenEstimator.maxMapInputTokensForReserve(200, 8192)
        assertEquals(mapBudget4k + 4096, mapBudget8k)
    }
}
