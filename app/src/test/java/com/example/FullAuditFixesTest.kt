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
import java.io.File
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FullAuditFixesTest {

    @Test
    fun `chatStore and diaryStorage reject path traversal chatIds`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val chatStore = ChatStore(context, diaryStorage)

        val badIds = listOf("../escape", "a/b", "a\\b", "", "   ", "bad..id")
        for (bad in badIds) {
            val storageFailed = runCatching { diaryStorage.diaryDirFor(bad, DiaryType.FAST) }.isFailure
            assertTrue("Expected DiaryStorage to reject '$bad'", storageFailed)
            assertFalse("hasAnyDiaryData should be false for '$bad'", diaryStorage.hasAnyDiaryData(bad))

            val storeFailed = runCatching { chatStore.readMessages(bad) }.isFailure
            assertTrue("Expected ChatStore to reject '$bad'", storeFailed)
        }
    }

    @Test
    fun `chatStore recovers from backup when index is corrupted and quarantines double corruption`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = context.filesDir
        val indexFile = File(filesDir, "chats_index.json")
        val backupFile = File(filesDir, "chats_index.json.bak")
        val diaryStorage = DiaryStorage(context)
        val chatStore = ChatStore(context, diaryStorage)

        // Clean slate for test
        indexFile.delete()
        backupFile.delete()
        filesDir.listFiles()?.filter { it.name.startsWith("chats_index.json.corrupt.") }?.forEach { it.delete() }

        val initial = chatStore.loadOrInitIndex("Основной")
        val created = chatStore.createChat("Рабочий чат")
        assertTrue(backupFile.exists())

        // Corrupt main index only -> must recover from .bak
        indexFile.writeText("{not valid json", Charsets.UTF_8)
        val recovered = chatStore.loadOrInitIndex("Фоллбек")
        assertTrue(recovered.chats.any { it.id == created.id && it.title == "Рабочий чат" })

        // Corrupt both -> must quarantine corrupt file and recover chat folders from disk
        indexFile.writeText("BROKEN_MAIN", Charsets.UTF_8)
        backupFile.writeText("BROKEN_BAK", Charsets.UTF_8)
        val recoveredFromDisk = chatStore.loadOrInitIndex("Новый")
        val quarantineExists = filesDir.listFiles()?.any { it.name.startsWith("chats_index.json.corrupt.") } == true
        assertTrue("Expected corrupt index quarantine copy", quarantineExists)
        assertTrue("Expected disk chat folder recovery", recoveredFromDisk.chats.any { it.id == created.id })
        assertTrue(recoveredFromDisk.chats.any { it.id == initial.chats.first().id })

        // Cleanup
        filesDir.listFiles()?.filter { it.name.startsWith("chats_index.json.corrupt.") }?.forEach { it.delete() }
    }

    @Test
    fun `moveClusterToFile rejects path traversal targets`() {
        val dir = java.nio.file.Files.createTempDirectory("diary_test_").toFile()
        try {
            val mgr = ClusterStorageManager()
            val result = mgr.moveClusterToFile(
                diaryDir = dir,
                type = DiaryType.SMART,
                clusterId = "C01",
                targetFilePath = "../escape.txt"
            )
            assertTrue("Expected failure on path traversal target", result.isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `saveManualTxtFile clearing a shard removes it from manifest tsv and bm25`() {
        val dir = java.nio.file.Files.createTempDirectory("diary_manual_clear_").toFile()
        try {
            val mgr = ClusterStorageManager()
            val applier = MemoryPatchApplier(mgr)
            val payload = MemoryOpsPayload(
                ops = listOf(
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Проект Вега",
                        topic = "work",
                        facts = listOf("Релиз запланирован на май"),
                        importance = FactImportance.HIGH,
                        confidence = 0.95
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Покупки",
                        topic = "life",
                        facts = listOf("Купить кофе"),
                        importance = FactImportance.MEDIUM,
                        confidence = 0.95
                    ),
                    MemoryOp(
                        op = MemoryOpType.NEW,
                        title = "Спорт",
                        topic = "health",
                        facts = listOf("Пробежка утром"),
                        importance = FactImportance.MEDIUM,
                        confidence = 0.95
                    )
                )
            )
            val outcome = applier.apply(
                diaryDir = dir,
                mode = DiaryType.SMART_EXTENDED,
                payload = payload,
                recentMessages = listOf(ChatMessage(sender = Sender.USER, text = "Проект Вега Покупки Спорт")),
                messagesDelta = 2,
                promptEstimatedTokens = 100,
                usedRetry = false
            )
            val firstEntry = outcome.manifest.entries.first()
            val removedFile = firstEntry.filePath
            val removedId = firstEntry.clusterId

            val saveRes = mgr.saveManualTxtFile(dir, DiaryType.SMART_EXTENDED, removedFile, "")
            assertTrue(saveRes.isSuccess)
            val updatedManifest = saveRes.getOrThrow()
            assertFalse(updatedManifest.entries.any { it.filePath == removedFile })
            val tsv = mgr.tsvIndexFile(dir).readText(Charsets.UTF_8)
            assertFalse("Removed cluster should not stay in TSV index", tsv.contains(removedId))
            val bm25 = mgr.bm25IndexFile(dir).readText(Charsets.UTF_8)
            assertFalse("Removed cluster should not stay in BM25 docLengths", bm25.contains("\"$removedId\""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `responseSanitizer preserves ordinary html tags while neutralizing eos turn tokens`() {
        val raw = "Цена <b>100</b> <div>90</div> <end_of_turn> <|im_end|> </s> ok"
        val cleaned = ResponseSanitizer.sanitizeChunkForLlmInput(raw)
        assertTrue("Expected <b> preserved: $cleaned", cleaned.contains("<b>"))
        assertTrue("Expected <div> preserved: $cleaned", cleaned.contains("<div>"))
        assertFalse("Expected </s> neutralized: $cleaned", cleaned.contains("</s>"))
        assertFalse("Expected <end_of_turn> neutralized: $cleaned", cleaned.contains("<end_of_turn>"))
        assertFalse("Expected <|im_end|> neutralized: $cleaned", cleaned.contains("<|im_end|>"))
    }

    @Test
    fun `memoryOpsParser skips unknown op and does not split single fact string on commas`() {
        val json = """
            {
              "ops": [
                {"op": "UNKNOWN_OP", "facts": ["ignored"]},
                {"op": "NEW", "title": "Бюджет", "facts": "Аренда 50000, питание 25000; связь 1000", "tags": "финансы,дом"}
              ]
            }
        """.trimIndent()
        val parsed = MemoryOpsJsonParser.parse(json).getOrThrow()
        assertEquals(1, parsed.ops.size)
        val op = parsed.ops.first()
        assertEquals(MemoryOpType.NEW, op.op)
        assertEquals(listOf("Аренда 50000, питание 25000; связь 1000"), op.facts)
        assertEquals(listOf("финансы", "дом"), op.tags)
    }

    @Test
    fun `memoryPatchApplier appends date even when text contains plus 20 percent`() {
        val dir = java.nio.file.Files.createTempDirectory("diary_date_regex_").toFile()
        try {
            val mgr = ClusterStorageManager()
            val applier = MemoryPatchApplier(mgr)
            val outcome = applier.apply(
                diaryDir = dir,
                mode = DiaryType.DETAILED,
                payload = MemoryOpsPayload(
                    ops = listOf(
                        MemoryOp(
                            op = MemoryOpType.NEW,
                            title = "Продажи",
                            facts = listOf("Рост выручки (+20%)"),
                            importance = FactImportance.HIGH,
                            confidence = 0.96,
                            datePeriod = "2026-12"
                        )
                    )
                ),
                recentMessages = listOf(ChatMessage(sender = Sender.USER, text = "Рост выручки (+20%)")),
                messagesDelta = 2,
                promptEstimatedTokens = 80,
                usedRetry = false
            )
            val cluster = mgr.hydrateAllClusters(dir, DiaryType.DETAILED, outcome.manifest).first()
            assertTrue(
                "Expected (+2026-12) date suffix appended despite (+20%): ${cluster.lines}",
                cluster.lines.any { it.contains("(+2026-12)") }
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `diaryIndexer deletes stale bm25 file when disabled and skips rebuild on empty dirty set`() {
        val dir = java.nio.file.Files.createTempDirectory("diary_indexer_test_").toFile()
        try {
            val mgr = ClusterStorageManager()
            val indexer = mgr.indexer
            val bm25 = mgr.bm25IndexFile(dir)
            bm25.writeText("{\"stale\":true}", Charsets.UTF_8)

            val smallManifest = DiaryManifestData(
                version = 3,
                mode = DiaryType.FAST,
                processedMessages = 2,
                updatedAtIso = "2026-12-23",
                entries = emptyList()
            )
            indexer.writeAllIndexArtifacts(
                diaryDir = dir,
                type = DiaryType.FAST,
                manifest = smallManifest,
                changedClusters = emptyList(),
                dirtyClusterIds = emptySet(),
                forceFullBm25 = false
            )
            assertFalse("Stale index.json should be removed when BM25 is disabled", bm25.exists())

            // When BM25 IS enabled and already exists with empty dirtyClusterIds and forceFullBm25=false, do not rewrite
            val sentinel = "{\"sentinel\":123}"
            bm25.writeText(sentinel, Charsets.UTF_8)
            indexer.writeAllIndexArtifacts(
                diaryDir = dir,
                type = DiaryType.SMART_EXTENDED,
                manifest = smallManifest.copy(mode = DiaryType.SMART_EXTENDED),
                changedClusters = emptyList(),
                dirtyClusterIds = emptySet(),
                forceFullBm25 = false
            )
            assertEquals("index.json must not be rebuilt when dirtyClusterIds is empty", sentinel, bm25.readText(Charsets.UTF_8))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `streamingUiBuffer throttles using default monotonic clock`() {
        val buf = StreamingUiBuffer(flushIntervalMs = 2_000L)
        buf.append("Привет")
        assertTrue(buf.takeIfDue(force = false) != null)
        buf.append(" мир")
        assertEquals(null, buf.takeIfDue(force = false))
        assertEquals("Привет мир", buf.takeIfDue(force = true)?.rawText)
    }

    @Test
    fun `reminderRepository findByIdOrTitle matches 8-char id prefix and guards short titles`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rem_find_test_").toFile()
        try {
            val repo = ReminderRepository(dir)
            val fullId = "abcdef12-3456-7890-abcd-ef1234567890"
            repo.add(
                ReminderItem(
                    id = fullId,
                    title = "Сдать отчёт",
                    triggerAtMillis = 1_800_000_000_000L,
                    isEnabled = true
                )
            )
            repo.add(
                ReminderItem(
                    id = "short-title-id",
                    title = "ок",
                    triggerAtMillis = 1_800_000_000_000L,
                    isEnabled = true
                )
            )

            // 8-char prefix (same as formatForPrompt id.take(8)) resolves the reminder
            val byPrefix = repo.findByIdOrTitle(id = fullId.take(8).uppercase(), titleQuery = null)
            assertEquals(fullId, byPrefix?.id)

            // Short title "ок" must NOT accidentally reverse-match "купить молоко"
            val falsePositive = repo.findByIdOrTitle(id = null, titleQuery = "купить молоко")
            assertEquals(null, falsePositive)

            // Long enough title (>= 3 chars) still matches via reverse containment
            val matched = repo.findByIdOrTitle(id = null, titleQuery = "пожалуйста сдать отчёт завтра")
            assertEquals(fullId, matched?.id)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reminderActionParser preserves apostrophes with trailing comma and handles delete without datetime`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rem_parser_audit_").toFile()
        try {
            val repo = ReminderRepository(dir)
            val utc = java.util.TimeZone.getTimeZone("UTC")
            val now = java.util.Calendar.getInstance(utc).apply {
                clear()
                set(2026, java.util.Calendar.DECEMBER, 24, 10, 0, 0)
            }.timeInMillis

            val createWithApostropheAndTrailingComma = """
                Готово!
                ```json
                {"action":"create","datetime":"2026-12-25T15:00","title":"Mom's birthday","note":"Don't forget cake",}
                ```
            """.trimIndent()
            val createRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = createWithApostropheAndTrailingComma,
                sourceChatId = "c1",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, createRes.appliedCount)
            val created = repo.getAll().single()
            assertEquals("Mom's birthday", created.title)
            assertEquals("Don't forget cake", created.note)

            // Bare fallback delete JSON without datetime (using target field)
            val bareDelete = """Удалил напоминание {"action":"delete","target":"Mom's birthday"}"""
            val deleteRes = ReminderActionParser.applyFromRawResponse(
                rawResponseText = bareDelete,
                sourceChatId = "c1",
                repository = repo,
                nowMillis = now,
                timeZone = utc
            )
            assertEquals(1, deleteRes.appliedCount)
            assertTrue(repo.getAll().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `reminderReceiver does not reschedule disabled recurring reminder on stale broadcast`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = ReminderRepository.getInstance(context)
        val id = "stale_recurring_${System.nanoTime()}"
        val originalTrigger = System.currentTimeMillis() - 60_000L
        val item = ReminderItem(
            id = id,
            title = "Ежедневная зарядка",
            triggerAtMillis = originalTrigger,
            recurrence = RecurrenceRule.DAILY,
            isEnabled = false
        )
        repo.add(item)
        try {
            val receiver = ReminderReceiver()
            val intent = android.content.Intent(context, ReminderReceiver::class.java).apply {
                action = ReminderScheduler.ACTION_FIRE_REMINDER
                putExtra(ReminderScheduler.EXTRA_REMINDER_ID, id)
                putExtra(ReminderScheduler.EXTRA_SCHEDULED_AT_MILLIS, originalTrigger)
            }
            receiver.onReceive(context, intent)
            kotlinx.coroutines.delay(250L)

            val after = repo.getById(id)
            assertFalse("Disabled recurring reminder must stay disabled", after?.isEnabled ?: true)
            assertEquals("Trigger time must not advance for disabled reminder", originalTrigger, after?.triggerAtMillis)
        } finally {
            repo.delete(id)
        }
    }

    @Test
    fun `clusterStorageManager buildManifestEntry preserves updatedAtMillis date`() {
        val mgr = ClusterStorageManager()
        val oldDateMillis = java.util.Calendar.getInstance(java.util.TimeZone.getDefault()).apply {
            clear()
            set(2024, java.util.Calendar.MARCH, 15, 12, 0, 0)
        }.timeInMillis
        val cluster = DiaryCluster(
            id = "C01",
            title = "Архивная тема",
            lines = listOf("Факт из 2024 года"),
            updatedAtMillis = oldDateMillis
        )
        val entry = mgr.buildManifestEntry(cluster, "shards/shard_001.txt")
        assertEquals("2024-03-15", entry.updatedAtIso)
        assertEquals(oldDateMillis, entry.updatedAtMillis)
    }

    @Test
    fun `chatStore persists remindersEnabled and defaults true for legacy index`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = context.filesDir
        val indexFile = File(filesDir, "chats_index.json")
        val backupFile = File(filesDir, "chats_index.json.bak")
        val diaryStorage = DiaryStorage(context)
        val chatStore = ChatStore(context, diaryStorage)

        // Legacy index without remindersEnabled field -> defaults to true
        indexFile.writeText(
            """
            {
              "pinnedChatId": "legacy-1",
              "chats": [
                {
                  "id": "legacy-1",
                  "title": "Старый чат",
                  "createdAtMillis": 1700000000000,
                  "updatedAtMillis": 1700000000000
                }
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        backupFile.delete()
        val loadedLegacy = chatStore.loadOrInitIndex("Основной")
        assertTrue(loadedLegacy.chats.first { it.id == "legacy-1" }.remindersEnabled)

        // Disable remindersEnabled -> persisted across reload
        chatStore.updateChatDiarySettings(chatId = "legacy-1", remindersEnabled = false)
        val reloaded = chatStore.loadOrInitIndex("Основной")
        assertFalse(reloaded.chats.first { it.id == "legacy-1" }.remindersEnabled)

        // Re-enable -> persisted across reload
        chatStore.updateChatDiarySettings(chatId = "legacy-1", remindersEnabled = true)
        val reloadedAgain = chatStore.loadOrInitIndex("Основной")
        assertTrue(reloadedAgain.chats.first { it.id == "legacy-1" }.remindersEnabled)
    }

    @Test
    fun `reminderActionParser treats json null fields as absent instead of literal null`() {
        val parsed = ReminderActionParser.parsePayload(
            """{"action":"UPDATE","id":null,"matchTitle":null,"target":null,"title":null,"datetime":null,"note":null}"""
        )
        assertNull(parsed.errorReason)
        val cmd = parsed.command
        assertNotNull(cmd)
        assertEquals(ReminderActionType.UPDATE, cmd!!.action)
        assertNull(cmd.id)
        assertNull(cmd.matchTitle)
        assertNull(cmd.title)
        assertNull(cmd.datetimeRaw)
        assertNull(cmd.note)
    }

    @Test
    fun `memoryOpsParser handles json null fields and ignores prose brackets before object`() {
        val raw = """
            Смотрите пункт [1] ниже:
            {"ops":[{"op":"NEW","title":null,"date_period":null,"tags":["работа",null,""],"facts":["План утверждён"]}]}
        """.trimIndent()
        val payload = MemoryOpsJsonParser.parse(raw).getOrThrow()
        assertEquals(1, payload.ops.size)
        val op = payload.ops.first()
        assertNull(op.title)
        assertNull(op.datePeriod)
        assertEquals(listOf("работа"), op.tags)
        assertEquals(listOf("План утверждён"), op.facts)
    }

    @Test
    fun `computeNextTriggerMillis fast forwards daily and weekly beyond ten thousand days`() {
        val tz = TimeZone.getTimeZone("UTC")
        val base = Calendar.getInstance(tz).apply {
            set(1990, Calendar.JANUARY, 1, 9, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val now = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 24, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val nextDaily = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = base,
            recurrence = RecurrenceRule.DAILY,
            intervalValue = 1,
            afterMillis = now,
            timeZone = tz
        )
        assertNotNull("Expected non-null DAILY trigger after >13,000 days", nextDaily)
        assertTrue(nextDaily!! > now)

        val nextWeekly = ReminderTimeUtils.computeNextTriggerMillis(
            baseMillis = base,
            recurrence = RecurrenceRule.WEEKLY,
            intervalValue = 1,
            afterMillis = now,
            timeZone = tz
        )
        assertNotNull("Expected non-null WEEKLY trigger after >13,000 days", nextWeekly)
        assertTrue(nextWeekly!! > now)
    }

    @Test
    fun `diaryIndexer deletes stale bm25 when fast mode drops below three clusters`() {
        val dir = java.nio.file.Files.createTempDirectory("diary_indexer_two_entries_").toFile()
        try {
            val mgr = ClusterStorageManager()
            val indexer = mgr.indexer
            val bm25 = mgr.bm25IndexFile(dir)
            bm25.writeText("{\"stale\":true}", Charsets.UTF_8)

            val twoEntryManifest = DiaryManifestData(
                version = 3,
                mode = DiaryType.FAST,
                processedMessages = 6,
                updatedAtIso = "2026-12-24",
                entries = listOf(
                    ManifestClusterEntry("C01", "memory_diary.txt", "work", "Тема 1", emptyList(), emptyList(), 32, ClusterTier.HOT, 1L, "2026-12-24", 1),
                    ManifestClusterEntry("C02", "memory_diary.txt", "life", "Тема 2", emptyList(), emptyList(), 32, ClusterTier.HOT, 2L, "2026-12-24", 1)
                )
            )
            indexer.writeAllIndexArtifacts(
                diaryDir = dir,
                type = DiaryType.FAST,
                manifest = twoEntryManifest,
                changedClusters = emptyList(),
                dirtyClusterIds = emptySet(),
                forceFullBm25 = false
            )
            assertFalse("Stale index.json must be deleted when entries drop below 3 in FAST mode", bm25.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `contextDeduplicator does not drop longer word based on 3-char stem match`() {
        val memory = "[C01] Разработка\n- Кодирование данных работает"
        val recent = listOf(ChatMessage(sender = Sender.USER, text = "Код данных работает"))
        val result = ContextDeduplicator.deduplicate(memory, recent)
        assertTrue(
            "Expected line with 'Кодирование' not to be dropped by 3-char stem 'код': ${result.text}",
            result.text.contains("Кодирование")
        )
    }

    @Test
    fun `buildChatSystemInstruction omits diary and reminder blocks when disabled for static and custom roles`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val nowPrompt = "2026-12-24 14:35 (чт, UTC+06:00)"

        val staticNoDiaryNoRem = diaryStorage.buildChatSystemInstruction(
            rolePrompt = "",
            currentDateTimePrompt = nowPrompt,
            includeReminderInstructions = false,
            includeDiaryInstructions = false
        )
        assertTrue(staticNoDiaryNoRem.contains("Сейчас: $nowPrompt."))
        assertFalse(staticNoDiaryNoRem.contains("памяти", ignoreCase = true))
        assertFalse(staticNoDiaryNoRem.contains("[ПАМЯТЬ]"))
        assertFalse(staticNoDiaryNoRem.contains("[/ПАМЯТЬ]"))
        assertFalse(staticNoDiaryNoRem.contains("[#IDX]"))
        assertFalse(staticNoDiaryNoRem.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertFalse(staticNoDiaryNoRem.contains("<reminder_action>"))

        val customNoDiaryNoRem = diaryStorage.buildChatSystemInstruction(
            rolePrompt = "Ты — краткий переводчик.",
            currentDateTimePrompt = nowPrompt,
            includeReminderInstructions = false,
            includeDiaryInstructions = false
        )
        assertTrue(customNoDiaryNoRem.contains("Ты — краткий переводчик."))
        assertTrue(customNoDiaryNoRem.contains("Сейчас: $nowPrompt."))
        assertFalse(customNoDiaryNoRem.contains("памяти", ignoreCase = true))
        assertFalse(customNoDiaryNoRem.contains("[ПАМЯТЬ]"))
        assertFalse(customNoDiaryNoRem.contains("[/ПАМЯТЬ]"))
        assertFalse(customNoDiaryNoRem.contains("[#IDX]"))
        assertFalse(customNoDiaryNoRem.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertFalse(customNoDiaryNoRem.contains("<reminder_action>"))

        val withBothEnabled = diaryStorage.buildChatSystemInstruction(
            rolePrompt = "",
            currentDateTimePrompt = nowPrompt,
            includeReminderInstructions = true,
            includeDiaryInstructions = true
        )
        assertTrue(withBothEnabled.contains("[ПАМЯТЬ]"))
        assertTrue(withBothEnabled.contains("[#IDX]"))
        assertTrue(withBothEnabled.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(withBothEnabled.contains("<reminder_action>"))

        val diaryOnly = diaryStorage.buildChatSystemInstruction(
            rolePrompt = "",
            currentDateTimePrompt = nowPrompt,
            includeReminderInstructions = false,
            includeDiaryInstructions = true
        )
        assertTrue(diaryOnly.contains("памяти", ignoreCase = true))
        assertTrue(diaryOnly.contains("[ПАМЯТЬ]"))
        assertTrue(diaryOnly.contains("[#IDX]"))
        assertFalse(diaryOnly.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertFalse(diaryOnly.contains("<reminder_action>"))

        val remindersOnly = diaryStorage.buildChatSystemInstruction(
            rolePrompt = "",
            currentDateTimePrompt = nowPrompt,
            includeReminderInstructions = true,
            includeDiaryInstructions = false
        )
        assertFalse(remindersOnly.contains("памяти", ignoreCase = true))
        assertFalse(remindersOnly.contains("[ПАМЯТЬ]"))
        assertFalse(remindersOnly.contains("[#IDX]"))
        assertTrue(remindersOnly.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(remindersOnly.contains("<reminder_action>"))

        // All 4 combinations must produce strictly distinct prompt lengths/contents
        assertTrue(staticNoDiaryNoRem.length < diaryOnly.length)
        assertTrue(diaryOnly.length < withBothEnabled.length)
        assertTrue(staticNoDiaryNoRem.length < remindersOnly.length)
        assertTrue(remindersOnly.length < withBothEnabled.length)
    }

    @Test
    fun `safeDocumentRunner gates diary markers and reminder fallback text on feature toggles`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val rawTagOnly = "<reminder_action>{\"action\":\"create\",\"datetime\":\"2026-12-25T09:00\",\"title\":\"Тест\"}</reminder_action>"
        val fakeEngine = object : LocalLlmEngine {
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
            ): Result<LocalLlmManager.LlmGenerationResult> = Result.failure(UnsupportedOperationException())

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
            ): LlmCallResult = LlmCallResult.Success(
                text = "",
                rawOutput = rawTagOnly,
                metrics = LocalLlmManager.LlmMetrics(10L, 20L, 10.0, 5)
            )
        }
        val runner = SafeDocumentRunner(diaryStorage = diaryStorage, llmEngine = fakeEngine)

        val intent = runner.detectQueryIntent("Кратко перескажи файл")
        val mapNoDiary = runner.buildMapSystemPrompt(intent, includeDiaryInstructions = false)
        val reduceNoDiary = runner.buildReduceSystemPrompt(intent, includeDiaryInstructions = false)
        assertFalse(mapNoDiary.contains("[ПАМЯТЬ]"))
        assertFalse(mapNoDiary.contains("[#IDX]"))
        assertFalse(reduceNoDiary.contains("[ПАМЯТЬ]"))
        assertFalse(reduceNoDiary.contains("[#IDX]"))

        val mapWithDiary = runner.buildMapSystemPrompt(intent, includeDiaryInstructions = true)
        val reduceWithDiary = runner.buildReduceSystemPrompt(intent, includeDiaryInstructions = true)
        assertTrue(mapWithDiary.contains("[ПАМЯТЬ]"))
        assertTrue(reduceWithDiary.contains("[ПАМЯТЬ]"))

        val disabledResult = runner.run(
            systemInstruction = "Системная инструкция",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Привет",
            includeDiaryInstructions = false,
            remindersEnabled = false
        )
        assertTrue("Tag-only output must fail as empty when remindersEnabled=false", disabledResult.isFailure)

        val enabledResult = runner.run(
            systemInstruction = "Системная инструкция",
            recentMessages = emptyList(),
            memoryBlock = "",
            attachments = emptyList(),
            userQuery = "Привет",
            includeDiaryInstructions = false,
            remindersEnabled = true
        )
        assertTrue(enabledResult.isSuccess)
        assertEquals("Готово, обрабатываю напоминание.", enabledResult.getOrNull()?.text)
    }

    @Test
    fun `reminderRepository deleteInactive removes only disabled items and preserves valid backup`() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rem_repo_inactive_").toFile()
        try {
            val repo = ReminderRepository(dir)
            val now = System.currentTimeMillis()
            repo.add(ReminderItem(id = "active-1", title = "Активное 1", triggerAtMillis = now + 60_000L, isEnabled = true))
            repo.add(ReminderItem(id = "inactive-1", title = "Выключенное 1", triggerAtMillis = now + 120_000L, isEnabled = false))
            repo.add(ReminderItem(id = "inactive-2", title = "Выключенное 2", triggerAtMillis = now + 180_000L, isEnabled = false))

            val removedIds = repo.deleteInactive()
            assertEquals(setOf("inactive-1", "inactive-2"), removedIds.toSet())
            val remaining = repo.getAll()
            assertEquals(listOf("active-1"), remaining.map { it.id })

            // Verify backup safety when primary JSON is corrupt on reload
            val primaryFile = File(dir, ReminderRepository.FILE_NAME)
            val backupFile = File(dir, "reminders.json.bak")
            assertTrue(backupFile.exists())
            val validBackupText = backupFile.readText(Charsets.UTF_8)
            primaryFile.writeText("{corrupted-json", Charsets.UTF_8)

            val freshRepo = ReminderRepository(dir)
            val recovered = freshRepo.getAll()
            assertTrue(recovered.isNotEmpty())
            // Saving a new reminder must NOT overwrite the valid backup with "{corrupted-json"
            freshRepo.add(ReminderItem(id = "active-2", title = "Активное 2", triggerAtMillis = now + 240_000L, isEnabled = true))
            assertEquals(validBackupText, backupFile.readText(Charsets.UTF_8))
        } finally {
            dir.deleteRecursively()
        }
    }
}
