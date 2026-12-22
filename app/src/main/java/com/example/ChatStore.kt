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

    private fun chatDir(chatId: String): File = File(chatsRootDir, chatId)
    private fun messagesFile(chatId: String): File = File(chatDir(chatId), MESSAGES_FILE_NAME)

    suspend fun loadOrInitIndex(defaultTitle: String): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
        val loaded = readIndexInternal()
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
        diaryEnabled: Boolean? = null
    ): ChatsIndex = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val current = readIndexInternal()
            val updated = current.chats.map { session ->
                if (session.id == chatId) {
                    session.copy(
                        diaryEnabled = diaryEnabled ?: session.diaryEnabled,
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

    private fun readIndexInternal(): ChatsIndex {
        if (!indexFile.exists()) return ChatsIndex(emptyList(), "")
        return try {
            val root = JSONObject(indexFile.readText(Charsets.UTF_8))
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
                            diaryWriteMode = DiaryWriteMode.fromId(obj.optString("diaryWriteMode", "")),
                            diaryReadType = DiaryType.fromId(obj.optString("diaryReadType", "")),
                            systemRolePrompt = obj.optString("systemRolePrompt", "")
                        )
                    )
                }
            }
            ChatsIndex(chats, pinned)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read chats index", e)
            ChatsIndex(emptyList(), "")
        }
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
                            put("diaryWriteMode", session.diaryWriteMode.id)
                            put("diaryReadType", session.diaryReadType.id)
                            put("systemRolePrompt", session.systemRolePrompt)
                        }
                    )
                }
            })
        }
        try {
            writeAtomicTextFile(indexFile, root.toString())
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
