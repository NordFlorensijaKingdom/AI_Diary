package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiFileMemoryTest {

    private lateinit var context: Context
    private lateinit var storage: DiaryStorage
    private lateinit var manager: ClusterStorageManager
    private lateinit var applier: MemoryPatchApplier

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, DiaryStorage.CHATS_DIR_NAME).deleteRecursively()
        storage = DiaryStorage(context)
        manager = ClusterStorageManager(shardMaxBytes = 12_000, shardMaxTokens = 1_400, shardMaxClusters = 3)
        applier = MemoryPatchApplier(manager)
    }

    @Test
    fun `json parser handles fences and cross-file link payload`() {
        val raw = """
            Вот результат анализа:
            ```json
            {
              "ops": [
                {
                  "op": "NEW",
                  "title": "Интеграция 1С",
                  "topic": "work_1c",
                  "tags": ["1с", "обмен", "api"],
                  "target_shard": "topics/work_1c.txt",
                  "links": ["C02"],
                  "facts": ["Настроен REST-обмен с 1С каждые 15 минут"],
                  "importance": "high",
                  "confidence": 0.92,
                  "date_period": "2026-12"
                },
                {
                  "op": "LINK",
                  "cluster_id": "C01",
                  "links": ["C02"],
                  "importance": "medium",
                  "confidence": 0.9
                },
                {
                  "op": "SKIP",
                  "skip_reason": "приветствие"
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = MemoryOpsJsonParser.parse(raw)
        assertTrue(parsed.isSuccess)
        val ops = parsed.getOrThrow().ops
        assertEquals(3, ops.size)
        assertEquals(MemoryOpType.NEW, ops[0].op)
        assertEquals("topics/work_1c.txt", ops[0].targetShard)
        assertEquals(FactImportance.HIGH, ops[0].importance)
        assertEquals(MemoryOpType.LINK, ops[1].op)
        assertEquals(listOf("C02"), ops[1].links)
        assertEquals(MemoryOpType.SKIP, ops[2].op)
    }

    @Test
    fun `multi-file placement cross-file link and token-budgeted read resolver`() {
        val dir = storage.diaryDirFor("chat_multi", DiaryType.SMART_EXTENDED)
        val recent = listOf(
            ChatMessage(sender = Sender.USER, text = "Разрабатываю интеграцию 1С и мобильного приложения AI Diary на Kotlin."),
            ChatMessage(sender = Sender.ASSISTANT, text = "Хорошо, свяжем серверную выгрузку 1С с клиентом AI Diary.")
        )

        val initialPayload = MemoryOpsPayload(
            ops = listOf(
                MemoryOp(
                    op = MemoryOpType.NEW,
                    title = "Интеграция 1С",
                    topic = "work_1c",
                    tags = listOf("1с", "интеграция", "rest"),
                    targetShard = "topics/work_1c.txt",
                    facts = listOf("Обмен с 1С идёт через REST API каждые 15 минут"),
                    importance = FactImportance.HIGH,
                    confidence = 0.93
                ),
                MemoryOp(
                    op = MemoryOpType.NEW,
                    title = "AI Diary Kotlin",
                    topic = "общее",
                    tags = listOf("kotlin", "diary", "compose"),
                    targetShard = "shards/shard_001.txt",
                    links = listOf("C01"),
                    facts = listOf("Клиент AI Diary написан на Kotlin и Jetpack Compose"),
                    importance = FactImportance.HIGH,
                    confidence = 0.95
                )
            )
        )

        val outcome = applier.apply(
            diaryDir = dir,
            mode = DiaryType.SMART_EXTENDED,
            payload = initialPayload,
            recentMessages = recent,
            messagesDelta = 2,
            promptEstimatedTokens = 420
        )

        assertEquals(2, outcome.report.newCount)
        assertTrue(File(dir, "topics/work_1c.txt").exists())
        assertTrue(File(dir, "shards/shard_001.txt").exists())
        assertTrue(File(dir, ClusterStorageManager.MANIFEST_FILE_NAME).exists())
        assertTrue(File(dir, ClusterStorageManager.MEMORY_INDEX_FILE_NAME).exists())

        // Двусторонняя связь между C01 (topics/work_1c.txt) и C02 (shards/shard_001.txt)
        val c1 = outcome.manifest.entries.first { it.clusterId == "C01" }
        val c2 = outcome.manifest.entries.first { it.clusterId == "C02" }
        assertEquals("topics/work_1c.txt", c1.filePath)
        assertEquals("shards/shard_001.txt", c2.filePath)
        assertTrue("C01 должен ссылаться на C02", "C02" in c1.links)
        assertTrue("C02 должен ссылаться на C01", "C01" in c2.links)

        // Read/Link Resolver должен подгрузить C01 и связанный с ним C02 из другого файла в бюджете токенов
        val resolved = manager.resolveContextWithinBudget(
            diaryDir = dir,
            type = DiaryType.SMART_EXTENDED,
            query = "Как работает REST API в 1С?",
            maxMemoryTokens = 650
        )
        assertTrue("Ожидалась загрузка C01", "C01" in resolved.loadedClusterIds)
        assertTrue("Ожидалась подгрузка связанного C02", "C02" in resolved.loadedClusterIds)
        assertTrue(resolved.estimatedTokens <= 650)
        assertTrue(resolved.memoryText.contains("REST API"))
    }

    @Test
    fun `deduplication converts NEW into MERGE across shards and moveClusterToFile preserves links`() {
        val dir = storage.diaryDirFor("chat_dedup", DiaryType.SMART_EXTENDED)
        val setupRecent = listOf(
            ChatMessage(sender = Sender.USER, text = "Проект 1С работает на УТ 11, а бэкап хранится на сервере."),
            ChatMessage(sender = Sender.ASSISTANT, text = "Запомнил конфигурацию УТ 11 и бэкап.")
        )

        applier.apply(
            diaryDir = dir,
            mode = DiaryType.SMART_EXTENDED,
            payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Проект 1С",
                        topic = "work_1c",
                        tags = listOf("1с", "ут11"),
                        targetShard = "topics/work_1c.txt",
                        facts = listOf("Используется конфигурация 1С УТ 11"),
                        importance = FactImportance.HIGH,
                        confidence = 0.9
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Сервер бэкапов",
                        topic = "infra",
                        tags = listOf("бэкап", "сервер"),
                        targetShard = "shards/shard_001.txt",
                        links = listOf("C01"),
                        facts = listOf("Ночной бэкап базы выполняется в 02:00"),
                        importance = FactImportance.MEDIUM,
                        confidence = 0.88
                    )
                )
            ),
            recentMessages = setupRecent,
            messagesDelta = 2
        )

        // Модель пытается создать NEW с похожей темой, но дедупликатор должен превратить NEW -> MERGE в C01
        val secondRecent = listOf(
            ChatMessage(sender = Sender.USER, text = "В 1С обновили платформу до 8.3.25."),
            ChatMessage(sender = Sender.ASSISTANT, text = "Отлично, зафиксирую версию платформы 8.3.25.")
        )
        val secondOutcome = applier.apply(
            diaryDir = dir,
            mode = DiaryType.SMART_EXTENDED,
            payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Проект 1С",
                        topic = "work_1c",
                        tags = listOf("1с", "платформа"),
                        targetShard = "shards/shard_099.txt",
                        facts = listOf("Платформа 1С обновлена до 8.3.25"),
                        importance = FactImportance.HIGH,
                        confidence = 0.92
                    )
                )
            ),
            recentMessages = secondRecent,
            messagesDelta = 2
        )

        assertEquals(0, secondOutcome.report.newCount)
        assertEquals(1, secondOutcome.report.mergeCount)
        assertEquals(1, secondOutcome.report.deduplicatedNewToMergeCount)
        assertEquals(2, secondOutcome.manifest.entries.size)
        assertFalse(File(dir, "shards/shard_099.txt").exists())

        val c1Updated = manager.readClusterById(dir, DiaryType.SMART_EXTENDED, secondOutcome.manifest, "C01")
        assertNotNull(c1Updated)
        assertTrue(c1Updated!!.lines.any { it.contains("8.3.25") })

        // Перенос кластера C02 в архивный шард с сохранением ID и двусторонней связи с C01
        val moveResult = manager.moveClusterToFile(
            diaryDir = dir,
            type = DiaryType.SMART_EXTENDED,
            clusterId = "C02",
            targetFilePath = "archive/cold_2026.txt",
            newTier = ClusterTier.ARCHIVED
        )
        assertTrue(moveResult.isSuccess)
        val afterMoveManifest = moveResult.getOrThrow()
        val movedC2 = afterMoveManifest.entries.first { it.clusterId == "C02" }
        assertEquals("archive/cold_2026.txt", movedC2.filePath)
        assertEquals(ClusterTier.ARCHIVED, movedC2.tier)
        assertTrue("C01" in movedC2.links)
        assertFalse(File(dir, "shards/shard_001.txt").exists())
        assertTrue(File(dir, "archive/cold_2026.txt").exists())

        val integrity = manager.verifyIntegrity(dir, DiaryType.SMART_EXTENDED, repair = true)
        assertTrue(integrity.brokenLinksFound.isEmpty())
        assertTrue(integrity.missingFiles.isEmpty())
        assertEquals(2, integrity.checkedClusters)
    }

    @Test
    fun `fast mode uses single file and filters low importance and low confidence`() {
        val dir = storage.diaryDirFor("chat_fast", DiaryType.FAST)
        val recent = listOf(
            ChatMessage(sender = Sender.USER, text = "Меня зовут Алексей, я пью кофе по утрам и работаю над проектом Альфа.")
        )
        val outcome = applier.apply(
            diaryDir = dir,
            mode = DiaryType.FAST,
            payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Профиль",
                        topic = "profile",
                        facts = listOf("Пользователя зовут Алексей, работает над проектом Альфа"),
                        importance = FactImportance.HIGH,
                        confidence = 0.91
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Привычки",
                        topic = "habits",
                        facts = listOf("Пьёт кофе по утрам"),
                        importance = FactImportance.LOW,
                        confidence = 0.85
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Выдумка",
                        topic = "other",
                        facts = listOf("Любит марсианскую архитектуру"),
                        importance = FactImportance.HIGH,
                        confidence = 0.35
                    )
                )
            ),
            recentMessages = recent,
            messagesDelta = 1
        )

        assertEquals(1, outcome.report.newCount)
        assertEquals(1, outcome.report.droppedByImportanceCount)
        assertEquals(1, outcome.report.droppedByConfidenceCount)
        assertTrue(File(dir, ClusterStorageManager.MEMORY_DIARY_FILE_NAME).exists())
        assertEquals(1, outcome.manifest.entries.size)
        assertEquals(ClusterStorageManager.MEMORY_DIARY_FILE_NAME, outcome.manifest.entries.first().filePath)
    }

    @Test
    fun `detailed mode keeps chronology when skip returned and prompt fits budget`() = runTest {
        val dir = storage.diaryDirFor("chat_detailed", DiaryType.DETAILED)
        val recent = listOf(
            ChatMessage(sender = Sender.USER, text = "Сегодня протестировали сборку 1.4.2 на Pixel."),
            ChatMessage(sender = Sender.ASSISTANT, text = "Принято, фиксирую результаты теста сборки 1.4.2.")
        )

        val outcome = applier.apply(
            diaryDir = dir,
            mode = DiaryType.DETAILED,
            payload = MemoryOpsPayload(
                ops = listOf(MemoryOp(op = MemoryOpType.SKIP, skipReason = "тест пропуска"))
            ),
            recentMessages = recent,
            messagesDelta = 2
        )

        assertEquals(1, outcome.manifest.entries.size)
        val loaded = manager.readClusterById(dir, DiaryType.DETAILED, outcome.manifest, outcome.manifest.entries.first().clusterId)
        assertNotNull(loaded)
        assertTrue(loaded!!.lines.any { it.contains("1.4.2") })

        val prompt = storage.buildConsolidationPrompt("chat_detailed", DiaryType.DETAILED, recent)
        assertTrue("Промпт должен укладываться в жёсткий бюджет < 3200 токенов", prompt.estimatedTokens <= 3_200)

        val fallbackState = storage.applyConsolidationFallback(
            chatId = "chat_detailed",
            readType = DiaryType.DETAILED,
            rawOutput = "broken output without json",
            reason = "test fallback",
            promptEstimatedTokens = prompt.estimatedTokens,
            usedRetry = true
        )
        assertTrue(File(dir, "logs/fallback_tail.log").exists())
        assertTrue(fallbackState.lastConsolidationReport?.fallbackLogged == true)
        assertEquals(1, fallbackState.clusterCount)
    }

    @Test
    fun `two-layer tsv index, 2-hop links graph search, atomic REPLACE with prev history, and reindexAll`() {
        val dir = storage.diaryDirFor("chat_v3_engine", DiaryType.SMART_ULTRA_WIDE)
        val recent = listOf(
            ChatMessage(sender = Sender.USER, text = "Обсудили проект Orion, сервер PostgreSQL 15 на узле Alpha и бюджет 120000."),
            ChatMessage(sender = Sender.ASSISTANT, text = "Свяжем кластеры Orion, PostgreSQL и Бюджет.")
        )

        val outcome1 = applier.apply(
            diaryDir = dir,
            mode = DiaryType.SMART_ULTRA_WIDE,
            payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Проект Orion",
                        topic = "orion",
                        tags = listOf("orion", "релиз"),
                        entities = listOf("Orion", "PostgreSQL"),
                        aliases = listOf("орион"),
                        targetShard = "topics/orion.txt",
                        facts = listOf("БД: PostgreSQL 15", "Дедлайн: 2026-12-30"),
                        importance = FactImportance.HIGH,
                        confidence = 0.95,
                        datePeriod = "2026-12"
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Сервер Alpha",
                        topic = "infra",
                        tags = listOf("сервер", "alpha"),
                        entities = listOf("Alpha"),
                        targetShard = "topics/infra.txt",
                        links = listOf("C01"),
                        facts = listOf("RAM: 64 ГБ", "Локация: ЦОД-2"),
                        importance = FactImportance.HIGH,
                        confidence = 0.94,
                        datePeriod = "2026-12"
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Бюджет проекта",
                        topic = "finance",
                        tags = listOf("бюджет", "оплата"),
                        entities = listOf("120000"),
                        targetShard = "topics/finance.txt",
                        links = listOf("C02"),
                        facts = listOf("Лимит: 120000 руб"),
                        importance = FactImportance.HIGH,
                        confidence = 0.93,
                        datePeriod = "2026-12"
                    )
                )
            ),
            recentMessages = recent,
            messagesDelta = 2
        )

        val tsvFile = manager.tsvIndexFile(dir)
        assertTrue("Expected memory_index.tsv to exist", tsvFile.exists())
        val tsvEntries = DiaryManifest.readTsvFile(tsvFile, DiaryType.SMART_ULTRA_WIDE)
        assertEquals(3, tsvEntries.size)
        assertTrue(tsvEntries.first().entities.contains("Orion"))

        // 2-hop graph traversal: запрос по "орион" -> C01 (hop 0) -> C02 (hop 1) -> C03 (hop 2)
        val search = DiarySearchEngine.search(
            entries = outcome1.manifest.entries,
            bm25IndexFile = manager.bm25IndexFile(dir),
            query = "орион 2026-12-30",
            maxPrimary = 1,
            maxGraphHops = 2,
            maxLinked = 3
        )
        assertEquals(listOf("C01"), search.primaryIds)
        assertTrue("C02 should be reached at hop 1", "C02" in search.linkedIds)
        assertTrue("C03 should be reached at hop 2", "C03" in search.linkedIds)
        assertEquals(1, search.hopByClusterId["C02"])
        assertEquals(2, search.hopByClusterId["C03"])

        // REPLACE с сохранением компактной истории [prev: ...]
        val replaceRecent = listOf(
            ChatMessage(sender = Sender.USER, text = "Переехали в Orion на PostgreSQL 16.")
        )
        val outcome2 = applier.apply(
            diaryDir = dir,
            mode = DiaryType.SMART_ULTRA_WIDE,
            payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.REPLACE,
                        clusterId = "C01",
                        replaceTarget = "БД",
                        facts = listOf("БД: PostgreSQL 16"),
                        importance = FactImportance.HIGH,
                        confidence = 0.96,
                        datePeriod = "2026-12"
                    )
                )
            ),
            recentMessages = replaceRecent,
            messagesDelta = 1
        )
        val updatedC1 = manager.readClusterById(dir, DiaryType.SMART_ULTRA_WIDE, outcome2.manifest, "C01")
        assertNotNull(updatedC1)
        assertTrue("Expected PostgreSQL 16 in C01", updatedC1!!.lines.any { it.contains("PostgreSQL 16") })
        assertTrue("Expected [prev: ...] history in replaced line", updatedC1.lines.any { it.contains("[prev:") && it.contains("PostgreSQL 15") })
        assertTrue("Expected SUMMARY block inside persisted .txt", File(dir, "topics/orion.txt").readText().contains("SUMMARY:"))

        // Удаляем manifest.json и проверяем восстановление через reindexAll
        manager.manifestFile(dir).delete()
        val reindexReport = manager.reindexAll(dir, DiaryType.SMART_ULTRA_WIDE)
        assertEquals(3, reindexReport.clusterCount)
        assertEquals(3, reindexReport.shardCount)
        assertTrue(manager.manifestFile(dir).exists())
        assertTrue(reindexReport.indexSizeBytes > 0L)
    }
}

