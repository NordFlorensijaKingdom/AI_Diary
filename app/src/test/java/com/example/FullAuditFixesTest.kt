package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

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
}
