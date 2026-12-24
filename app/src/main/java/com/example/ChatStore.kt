package com.example

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Локальное хранилище чатов в context.filesDir:
 * - chats_index.json: список чатов, id закреплённого чата и настройки дневника каждого чата
 * - chats/<chatId>/messages.json: история сообщений чата
 * - chats/<chatId>/diaries/<type>/...: иерархические дневники (удаляются вместе с чатом)
 */
class ChatStore(context: Context, private val diaryStorage: DiaryStorage) {

    private val indexFile = File(context.filesDir, INDEX_FILE_NAME)
    private val chatsRootDir = File(context.filesDir, DiaryStorage.CHATS_DIR_NAME)
    private val storeMutex = Mutex()

    data class ChatsIndex(
        val chats: List<ChatSession>,
        val pinnedChatId: String
    )

    private val backupIndexFile = File(context.filesDir, "$INDEX_FILE_NAME.bak")

    private data class IndexReadResult(
        val index: ChatsIndex,
        val readFailed: Boolean = false
    )

    private fun sanitizeChatId(chatId: String): String {
        val clean = chatId.trim()
        require(
            clean.isNotEmpty() &&
                !clean.contains('\u0000') &&
                !clean.contains('/') &&
                !clean.contains('\\') &&
                !clean.contains("..")
        ) { "Invalid chatId: $chatId" }
        val rootCanonical = runCatching { chatsRootDir.canonicalFile }.getOrElse { chatsRootDir.absoluteFile }
        val candidate = File(rootCanonical, clean)
        val candCanonical = runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
        val rootPrefix = rootCanonical.path.let { if (it.endsWith(File.separator)) it else it + File.separator }
        require(candCanonical.path.startsWith(rootPrefix)) { "chatId escapes chats root: $chatId" }
        return clean
    }

    private fun chatDir(chatId: String): File = File(chatsRootDir, sanitizeChatId(chatId))
    private fun messagesFile(chatId: String): File = File(chatDir(chatId), MESSAGES_FILE_NAME)

    suspend fun loadOrInitIndex(defaultTitle: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
        val loadedResult = readIndexResult()
        val loaded = loadedResult.index
        if (loaded.chats.isNotEmpty()) {
            val validPinned = if (loaded.chats.any { it.id == loaded.pinnedChatId }) {
                loaded.pinnedChatId
            } else {
                loaded.chats.first().id
            }
            val refreshed = loaded.chats.map { enrichSession(it) }
            if (validPinned != loaded.pinnedChatId) {
                writeIndexInternal(refreshed, validPinned)
            }
            return@withContext ChatsIndex(refreshed, validPinned)
        }

        if (loadedResult.readFailed) {
            if (indexFile.exists()) {
                val quarantine = File(indexFile.parentFile, "$INDEX_FILE_NAME.corrupt.${System.currentTimeMillis()}")
                runCatching { indexFile.copyTo(quarantine, overwrite = true) }
                Log.w(TAG, "Preserved corrupt chats index at ${quarantine.name}")
            }
            val recovered = recoverSessionsFromDisk()
            if (recovered.isNotEmpty()) {
                val pinned = recovered.first().id
                writeIndexInternal(recovered, pinned)
                return@withContext ChatsIndex(recovered.map { enrichSession(it) }, pinned)
            }
        }

        val firstChat = ChatSession(
            id = UUID.randomUUID().toString(),
            title = defaultTitle,
            createdAtMillis = System.currentTimeMillis(),
            updatedAtMillis = System.currentTimeMillis()
        )
        chatDir(firstChat.id).mkdirs()

        val legacyDiary = diaryStorage.consumeLegacyDiaryIfExists()
        if (!legacyDiary.isNullOrBlank()) {
            diaryStorage.writeRaw(firstChat.id, DiaryType.FAST, legacyDiary)
        }

        val enriched = enrichSession(firstChat)
        writeIndexInternal(listOf(enriched), enriched.id)
        ChatsIndex(listOf(enriched), enriched.id)
        }
    }

    suspend fun createChat(title: String): ChatSession = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val now = System.currentTimeMillis()
            val session = ChatSession(
                id = UUID.randomUUID().toString(),
                title = title.trim().ifEmpty { "Новый чат" },
                createdAtMillis = now,
                updatedAtMillis = now
            )
            chatDir(session.id).mkdirs()
            val updatedList = listOf(session) + current.chats
            val pinned = current.pinnedChatId.ifBlank { session.id }
            writeIndexInternal(updatedList, pinned)
            session
        }
    }

    suspend fun renameChat(chatId: String, newTitle: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val cleanTitle = newTitle.trim()
            val updated = current.chats.map { session ->
                if (session.id == chatId && cleanTitle.isNotEmpty()) {
                    session.copy(title = cleanTitle)
                } else {
                    session
                }
            }
            writeIndexInternal(updated, current.pinnedChatId)
            ChatsIndex(updated.map { enrichSession(it) }, current.pinnedChatId)
        }
    }

    suspend fun updateChatDiarySettings(
        chatId: String,
        writeMode: DiaryWriteMode? = null,
        readType: DiaryType? = null,
        diaryEnabled: Boolean? = null,
        remindersEnabled: Boolean? = null
    ): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val updated = current.chats.map { session ->
                if (session.id == chatId) {
                    session.copy(
                        diaryEnabled = diaryEnabled ?: session.diaryEnabled,
                        remindersEnabled = remindersEnabled ?: session.remindersEnabled,
                        diaryWriteMode = writeMode ?: session.diaryWriteMode,
                        diaryReadType = readType ?: session.diaryReadType
                    )
                } else {
                    session
                }
            }
            writeIndexInternal(updated, current.pinnedChatId)
            ChatsIndex(updated.map { enrichSession(it) }, current.pinnedChatId)
        }
    }

    suspend fun updateChatRolePrompt(
        chatId: String,
        rolePrompt: String
    ): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val cleanRole = rolePrompt.trim()
            val updated = current.chats.map { session ->
                if (session.id == chatId) {
                    session.copy(systemRolePrompt = cleanRole)
                } else {
                    session
                }
            }
            writeIndexInternal(updated, current.pinnedChatId)
            ChatsIndex(updated.map { enrichSession(it) }, current.pinnedChatId)
        }
    }

    suspend fun setPinnedChat(chatId: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val validPinned = if (current.chats.any { it.id == chatId }) chatId else current.pinnedChatId
            writeIndexInternal(current.chats, validPinned)
            ChatsIndex(current.chats.map { enrichSession(it) }, validPinned)
        }
    }

    suspend fun deleteChat(chatId: String, fallbackDefaultTitle: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            runCatching { chatDir(chatId).deleteRecursively() }

            val remaining = current.chats.filterNot { it.id == chatId }
            if (remaining.isEmpty()) {
                val replacement = ChatSession(
                    id = UUID.randomUUID().toString(),
                    title = fallbackDefaultTitle,
                    createdAtMillis = System.currentTimeMillis(),
                    updatedAtMillis = System.currentTimeMillis()
                )
                chatDir(replacement.id).mkdirs()
                writeIndexInternal(listOf(replacement), replacement.id)
                return@withLock ChatsIndex(listOf(replacement), replacement.id)
            }

            val newPinned = if (current.pinnedChatId == chatId) {
                remaining.first().id
            } else {
                current.pinnedChatId
            }
            writeIndexInternal(remaining, newPinned)
            ChatsIndex(remaining.map { enrichSession(it) }, newPinned)
        }
    }

    suspend fun readMessages(chatId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val file = messagesFile(chatId)
            if (!file.exists()) return@withLock emptyList()
            try {
                val array = JSONArray(file.readText(Charsets.UTF_8))
                buildList {
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val sender = runCatching {
                            Sender.valueOf(obj.optString("sender", Sender.USER.name))
                        }.getOrDefault(Sender.USER)
                        val attachArray = obj.optJSONArray("attachmentNames")
                        val attachments = if (attachArray != null) {
                            List(attachArray.length()) { idx -> attachArray.optString(idx, "") }
                                .filter { it.isNotBlank() }
                        } else {
                            emptyList()
                        }
                        val metaArray = obj.optJSONArray("attachmentMetas")
                        val attachmentMetas = if (metaArray != null) {
                            buildList {
                                for (mIdx in 0 until metaArray.length()) {
                                    val mObj = metaArray.optJSONObject(mIdx) ?: continue
                                    val name = mObj.optString("fileName", "")
                                    if (name.isNotBlank()) {
                                        add(
                                            AttachmentMeta(
                                                fileName = name,
                                                sizeBytes = mObj.optLong("sizeBytes", 0L),
                                                charCount = mObj.optInt("charCount", 0)
                                            )
                                        )
                                    }
                                }
                            }
                        } else {
                            attachments.map { AttachmentMeta(fileName = it) }
                        }
                        add(
                            ChatMessage(
                                id = obj.optString("id", UUID.randomUUID().toString()),
                                sender = sender,
                                text = obj.optString("text", ""),
                                attachmentNames = attachments,
                                attachmentMetas = attachmentMetas,
                                analysisSummary = obj.optString("analysisSummary", ""),
                                thinkingText = obj.optString("thinkingText", ""),
                                timestampMillis = obj.optLong("timestamp", System.currentTimeMillis())
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read messages for chat=$chatId", e)
                emptyList()
            }
        }
    }

    suspend fun writeMessages(chatId: String, messages: List<ChatMessage>): Unit = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            try {
                val dir = chatDir(chatId)
                if (!dir.exists()) dir.mkdirs()
                val array = JSONArray()
                for (msg in messages) {
                    array.put(
                        JSONObject().apply {
                            put("id", msg.id)
                            put("sender", msg.sender.name)
                            put("text", msg.text)
                            if (msg.attachmentNames.isNotEmpty()) {
                                put("attachmentNames", JSONArray(msg.attachmentNames))
                            }
                            if (msg.attachmentMetas.isNotEmpty()) {
                                put(
                                    "attachmentMetas",
                                    JSONArray().apply {
                                        msg.attachmentMetas.forEach { meta ->
                                            put(
                                                JSONObject().apply {
                                                    put("fileName", meta.fileName)
                                                    put("sizeBytes", meta.sizeBytes)
                                                    put("charCount", meta.charCount)
                                                }
                                            )
                                        }
                                    }
                                )
                            }
                            if (msg.analysisSummary.isNotBlank()) {
                                put("analysisSummary", msg.analysisSummary)
                            }
                            if (msg.thinkingText.isNotBlank()) {
                                put("thinkingText", msg.thinkingText)
                            }
                            put("timestamp", msg.timestampMillis)
                        }
                    )
                }
                writeAtomicTextFile(messagesFile(chatId), array.toString())

                val current = readIndexInternal()
                val updated = current.chats.map { session ->
                    if (session.id == chatId) {
                        session.copy(
                            updatedAtMillis = System.currentTimeMillis(),
                            messageCount = messages.count { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }
                        )
                    } else {
                        session
                    }
                }
                writeIndexInternal(updated, current.pinnedChatId)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write messages for chat=$chatId", e)
            }
        }
    }

    suspend fun refreshSessionMeta(chatId: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val enriched = current.chats.map { session ->
                if (session.id == chatId) enrichSession(session) else session
            }
            ChatsIndex(enriched, current.pinnedChatId)
        }
    }

    private fun enrichSession(session: ChatSession): ChatSession {
        val hasDiary = diaryStorage.hasAnyDiaryData(session.id)
        return session.copy(hasDiary = hasDiary)
    }

    private fun readIndexInternal(): ChatsIndex = readIndexResult().index

    private fun readIndexResult(): IndexReadResult {
        if (!indexFile.exists() && !backupIndexFile.exists()) {
            return IndexReadResult(ChatsIndex(emptyList(), ""), readFailed = false)
        }
        val mainParse = if (indexFile.exists()) parseIndexFile(indexFile) else null
        if (mainParse != null) {
            return IndexReadResult(mainParse, readFailed = false)
        }
        val bakParse = if (backupIndexFile.exists()) parseIndexFile(backupIndexFile) else null
        if (bakParse != null) {
            Log.w(TAG, "Recovered chats index from backup file")
            return IndexReadResult(bakParse, readFailed = false)
        }
        Log.w(TAG, "Both chats_index.json and backup failed to parse")
        return IndexReadResult(ChatsIndex(emptyList(), ""), readFailed = true)
    }

    private fun parseIndexFile(file: File): ChatsIndex? {
        return try {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val pinned = root.optString("pinnedChatId", "")
            val array = root.optJSONArray("chats") ?: JSONArray()
            val chats = buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                    add(
                        ChatSession(
                            id = id,
                            title = obj.optString("title", "Новый чат"),
                            createdAtMillis = obj.optLong("createdAt", System.currentTimeMillis()),
                            updatedAtMillis = obj.optLong("updatedAt", System.currentTimeMillis()),
                            messageCount = obj.optInt("messageCount", 0),
                            diaryEnabled = obj.optBoolean("diaryEnabled", true),
                            remindersEnabled = obj.optBoolean("remindersEnabled", true),
                            diaryWriteMode = DiaryWriteMode.fromId(obj.optString("diaryWriteMode", "")),
                            diaryReadType = DiaryType.fromId(obj.optString("diaryReadType", "")),
                            systemRolePrompt = obj.optString("systemRolePrompt", "")
                        )
                    )
                }
            }
            ChatsIndex(chats, pinned)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read chats index from ${file.name}", e)
            null
        }
    }

    private fun recoverSessionsFromDisk(): List<ChatSession> {
        val dirs = chatsRootDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        val now = System.currentTimeMillis()
        return dirs.mapNotNull { dir ->
            val id = runCatching { sanitizeChatId(dir.name) }.getOrNull() ?: return@mapNotNull null
            val lastMod = dir.lastModified().takeIf { it > 0L } ?: now
            ChatSession(
                id = id,
                title = "Восстановленный чат",
                createdAtMillis = lastMod,
                updatedAtMillis = lastMod
            )
        }.sortedByDescending { it.updatedAtMillis }
    }

    private fun writeIndexInternal(chats: List<ChatSession>, pinnedChatId: String) {
        val root = JSONObject().apply {
            put("pinnedChatId", pinnedChatId)
            put("chats", JSONArray().apply {
                chats.forEach { session ->
                    put(
                        JSONObject().apply {
                            put("id", session.id)
                            put("title", session.title)
                            put("createdAt", session.createdAtMillis)
                            put("updatedAt", session.updatedAtMillis)
                            put("messageCount", session.messageCount)
                            put("diaryEnabled", session.diaryEnabled)
                            put("remindersEnabled", session.remindersEnabled)
                            put("diaryWriteMode", session.diaryWriteMode.id)
                            put("diaryReadType", session.diaryReadType.id)
                            put("systemRolePrompt", session.systemRolePrompt)
                        }
                    )
                }
            })
        }
        try {
            val serialized = root.toString()
            writeAtomicTextFile(indexFile, serialized)
            writeAtomicTextFile(backupIndexFile, serialized)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write chats index", e)
        }
    }

    companion object {
        private const val TAG = "ChatStore"
        private const val INDEX_FILE_NAME = "chats_index.json"
        private const val MESSAGES_FILE_NAME = "messages.json"
    }
}
