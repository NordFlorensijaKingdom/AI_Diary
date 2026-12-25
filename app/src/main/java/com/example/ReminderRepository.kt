package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong

/**
 * Глобальное атомарное JSON-хранилище напоминаний в filesDir (независимое от chatId).
 * Ленивое: не читает диск до первого явного обращения.
 */
class ReminderRepository(private val rootDir: File) {

    constructor(context: Context) : this(context.filesDir)

    private val mutex = Mutex()
    private val dataFile = File(rootDir, FILE_NAME)
    private val backupFile = File(rootDir, BACKUP_FILE_NAME)
    private val readCounter = AtomicLong(0L)
    @Volatile
    private var loadedFromDisk = false
    @Volatile
    private var lastPrimaryReadCorrupt = false

    private val _reminders = MutableStateFlow<List<ReminderItem>>(emptyList())
    val remindersFlow: StateFlow<List<ReminderItem>> = _reminders.asStateFlow()

    fun getReadCount(): Long = readCounter.get()

    suspend fun getAll(): List<ReminderItem> {
        readCounter.incrementAndGet()
        return ensureLoadedLocked()
    }

    suspend fun getActive(): List<ReminderItem> {
        readCounter.incrementAndGet()
        return ensureLoadedLocked().filter { it.isEnabled }
    }

    suspend fun getById(id: String): ReminderItem? {
        readCounter.incrementAndGet()
        return ensureLoadedLocked().firstOrNull { it.id == id }
    }

    suspend fun refreshFromDisk(): List<ReminderItem> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val loaded = readFromDiskInternal()
            loadedFromDisk = true
            _reminders.value = loaded
            loaded
        }
    }

    suspend fun add(item: ReminderItem): ReminderItem = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = ensureLoadedInternal().toMutableList()
            current.removeAll { it.id == item.id }
            current.add(item)
            val sorted = current.sortedBy { it.triggerAtMillis }
            persistInternal(sorted)
            item
        }
    }

    suspend fun update(item: ReminderItem): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = ensureLoadedInternal().toMutableList()
            val idx = current.indexOfFirst { it.id == item.id }
            if (idx < 0) return@withContext false
            current[idx] = item
            persistInternal(current.sortedBy { it.triggerAtMillis })
            true
        }
    }

    suspend fun delete(id: String): Boolean = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = ensureLoadedInternal().toMutableList()
            val removed = current.removeAll { it.id == id }
            if (removed) {
                persistInternal(current.sortedBy { it.triggerAtMillis })
            }
            removed
        }
    }

    suspend fun deleteInactive(): List<String> = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = ensureLoadedInternal()
            val removedIds = current.filter { !it.isEnabled }.map { it.id }
            if (removedIds.isNotEmpty()) {
                val remaining = current.filter { it.isEnabled }.sortedBy { it.triggerAtMillis }
                persistInternal(remaining)
            }
            removedIds
        }
    }

    suspend fun toggleEnabled(id: String, enabled: Boolean): ReminderItem? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val current = ensureLoadedInternal().toMutableList()
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return@withContext null
            val updated = current[idx].copy(isEnabled = enabled)
            current[idx] = updated
            persistInternal(current.sortedBy { it.triggerAtMillis })
            updated
        }
    }

    suspend fun findByIdOrTitle(id: String?, titleQuery: String?): ReminderItem? {
        readCounter.incrementAndGet()
        val list = ensureLoadedLocked()
        val normalizedId = id?.trim().orEmpty()
        if (normalizedId.isNotEmpty()) {
            list.firstOrNull { it.id.equals(normalizedId, ignoreCase = true) }?.let { return it }
            if (normalizedId.length >= 6) {
                val prefixMatches = list.filter { it.id.startsWith(normalizedId, ignoreCase = true) }
                if (prefixMatches.size == 1) return prefixMatches.first()
            }
        }
        val query = titleQuery?.trim()?.lowercase().orEmpty()
        if (query.isEmpty()) return null
        return list.firstOrNull { it.title.trim().lowercase() == query }
            ?: list.firstOrNull { it.title.lowercase().contains(query) }
            ?: list.firstOrNull {
                val t = it.title.trim().lowercase()
                t.length >= 3 && query.contains(t)
            }
    }

    /**
     * Формирует компактную сводку активных напоминаний для одноразового включения в промпт
     * ТОЛЬКО при явном запросе пользователя о планах/календаре.
     */
    suspend fun formatForPrompt(
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        maxItems: Int = MAX_PROMPT_ITEMS
    ): String {
        val active = getActive()
        if (active.isEmpty()) return ""
        val relevant = active
            .sortedBy { it.triggerAtMillis }
            .filter { it.recurrence != RecurrenceRule.ONCE || it.triggerAtMillis >= nowMillis - 3_600_000L }
            .take(maxItems.coerceAtLeast(1))
        if (relevant.isEmpty()) return ""
        return buildString {
            relevant.forEach { item ->
                val dt = ReminderTimeUtils.formatShortDateTime(item.triggerAtMillis, timeZone)
                val rec = if (item.recurrence != RecurrenceRule.ONCE) " [${item.recurrenceBadge()}]" else ""
                val notePart = if (item.note.isNotBlank()) " — ${item.note.take(80)}" else ""
                appendLine("- $dt$rec: ${item.title}$notePart (id=${item.id.take(8)})")
            }
        }.trimEnd()
    }

    private suspend fun ensureLoadedLocked(): List<ReminderItem> = mutex.withLock {
        withContext(Dispatchers.IO) {
            ensureLoadedInternal()
        }
    }

    private fun ensureLoadedInternal(): List<ReminderItem> {
        if (!loadedFromDisk) {
            val loaded = readFromDiskInternal()
            loadedFromDisk = true
            _reminders.value = loaded
            return loaded
        }
        return _reminders.value
    }

    private fun persistInternal(items: List<ReminderItem>) {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
        val json = serializeReminders(items)
        if (!lastPrimaryReadCorrupt && dataFile.exists() && dataFile.length() > 0L) {
            runCatching { dataFile.copyTo(backupFile, overwrite = true) }
        }
        writeAtomicTextFile(dataFile, json)
        lastPrimaryReadCorrupt = false
        loadedFromDisk = true
        _reminders.value = items
    }

    private fun readFromDiskInternal(): List<ReminderItem> {
        if (dataFile.exists()) {
            val primary = runCatching { deserializeReminders(dataFile.readText(Charsets.UTF_8)) }
                .onFailure {
                    DiagnosticsLogStore.warn(
                        DIAG_TAG,
                        "Повреждён $FILE_NAME, пробуем резервную копию: ${it.localizedMessage}"
                    )
                }
                .getOrNull()
            if (primary != null) {
                lastPrimaryReadCorrupt = false
                return primary.sortedBy { it.triggerAtMillis }
            }
            lastPrimaryReadCorrupt = true
        } else {
            lastPrimaryReadCorrupt = false
        }
        if (backupFile.exists()) {
            val restored = runCatching { deserializeReminders(backupFile.readText(Charsets.UTF_8)) }
                .onFailure {
                    DiagnosticsLogStore.error(
                        DIAG_TAG,
                        "Не удалось прочитать резервную копию $BACKUP_FILE_NAME: ${it.localizedMessage}"
                    )
                }
                .getOrNull()
            if (restored != null) {
                DiagnosticsLogStore.info(DIAG_TAG, "Напоминания восстановлены из $BACKUP_FILE_NAME")
                return restored.sortedBy { it.triggerAtMillis }
            }
        }
        return emptyList()
    }

    companion object {
        const val FILE_NAME = "reminders.json"
        private const val BACKUP_FILE_NAME = "reminders.json.bak"
        private const val MAX_PROMPT_ITEMS = 20
        private const val DIAG_TAG = "ReminderRepository"

        @Volatile
        private var cachedInstance: ReminderRepository? = null

        @Volatile
        private var cachedRootPath: String? = null

        /**
         * Глобальный экземпляр репозитория на директорию filesDir приложения.
         * Обеспечивает общий кэш между UI (ChatViewModel) и фоновыми Receiver'ами.
         */
        fun getInstance(context: Context): ReminderRepository {
            val filesDir = context.applicationContext.filesDir
            val targetPath = filesDir.absolutePath
            val existing = cachedInstance
            if (existing != null && cachedRootPath == targetPath) {
                return existing
            }
            return synchronized(this) {
                val rechecked = cachedInstance
                if (rechecked != null && cachedRootPath == targetPath) {
                    rechecked
                } else {
                    ReminderRepository(filesDir).also {
                        cachedInstance = it
                        cachedRootPath = targetPath
                    }
                }
            }
        }

        internal fun serializeReminders(items: List<ReminderItem>): String {
            val arr = JSONArray()
            items.forEach { item ->
                val obj = JSONObject()
                obj.put("id", item.id)
                obj.put("title", item.title)
                obj.put("note", item.note)
                obj.put("triggerAtMillis", item.triggerAtMillis)
                obj.put("recurrence", item.recurrence.id)
                obj.put("intervalValue", item.intervalValue.coerceAtLeast(1))
                obj.put("isEnabled", item.isEnabled)
                obj.put("createdAtMillis", item.createdAtMillis)
                if (!item.sourceChatId.isNullOrBlank()) {
                    obj.put("sourceChatId", item.sourceChatId)
                }
                arr.put(obj)
            }
            return arr.toString(2)
        }

        internal fun deserializeReminders(rawJson: String): List<ReminderItem> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return emptyList()
            val arr = JSONArray(trimmed)
            val result = mutableListOf<ReminderItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val title = obj.optString("title").trim()
                val triggerAt = obj.optLong("triggerAtMillis", 0L)
                if (id.isEmpty() || title.isEmpty() || triggerAt <= 0L) continue
                val rawSource = if (obj.isNull("sourceChatId")) null else obj.optString("sourceChatId").trim().ifEmpty { null }
                result.add(
                    ReminderItem(
                        id = id,
                        title = title,
                        note = obj.optString("note", "").trim(),
                        triggerAtMillis = triggerAt,
                        recurrence = RecurrenceRule.fromId(obj.optString("recurrence", "ONCE")),
                        intervalValue = obj.optInt("intervalValue", 1).coerceAtLeast(1),
                        isEnabled = obj.optBoolean("isEnabled", true),
                        createdAtMillis = obj.optLong("createdAtMillis", triggerAt),
                        sourceChatId = rawSource
                    )
                )
            }
            return result
        }
    }
}
