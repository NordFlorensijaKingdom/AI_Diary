package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Роли задач для маршрутизации локального инференса (позволяет в будущем
 * назначать лёгкую модель для Map/Reduce/Consolidation и основную для финала).
 */
enum class LlmTaskRole {
    CHAT_FINAL,
    DOCUMENT_MAP,
    DOCUMENT_REDUCE,
    DIARY_CONSOLIDATION
}

/**
 * Защита от повторного вызова нативного `cancelProcess()` в одном кадре/событии.
 * Блокирует реентрантный вызов и повторные попытки в окне дедупликации (по умолчанию 350 мс).
 */
class CancelProcessGuard(
    private val dedupWindowMs: Long = DEFAULT_DEDUP_WINDOW_MS,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val lock = Any()
    private var inFlight = false
    private var lastAttemptMs = -1L
    private var lastConversationId: Int? = null

    fun tryAcquire(conversationId: Int? = null): Boolean = synchronized(lock) {
        val now = clockMs()
        if (inFlight) return false
        if (lastAttemptMs >= 0L &&
            conversationId == lastConversationId &&
            (now - lastAttemptMs) in 0 until dedupWindowMs
        ) {
            return false
        }
        inFlight = true
        lastAttemptMs = now
        lastConversationId = conversationId
        true
    }

    fun release() = synchronized(lock) {
        inFlight = false
    }

    fun reset() = synchronized(lock) {
        inFlight = false
        lastAttemptMs = -1L
        lastConversationId = null
    }

    companion object {
        const val DEFAULT_DEDUP_WINDOW_MS = 350L
    }
}

/**
 * Явная модель результата вызова LLM (исключает подмену ошибок, отмен и пустых ответов строкой "").
 */
sealed class LlmCallResult {
    data class Success(
        val text: String,
        val finishReason: String? = null,
        val metrics: LocalLlmManager.LlmMetrics = LocalLlmManager.LlmMetrics(0L, 1L, 0.0, 0),
        val rawLength: Int = text.length,
        val thinkingText: String = "",
        val rawOutput: String = text
    ) : LlmCallResult()

    data class EmptyOutput(
        val rawLength: Int,
        val finishReason: String?,
        val metrics: LocalLlmManager.LlmMetrics = LocalLlmManager.LlmMetrics(0L, 1L, 0.0, 0)
    ) : LlmCallResult()

    data object Cancelled : LlmCallResult()

    data class Error(
        val code: Int?,
        val message: String,
        val cause: Throwable? = null
    ) : LlmCallResult()
}

interface LocalLlmEngine {
    fun isReady(): Boolean
    fun cancelGeneration()
    fun selectModelForTask(role: LlmTaskRole): String?
    suspend fun generateForTask(
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        onPartialText: suspend (String) -> Unit = {}
    ): Result<LocalLlmManager.LlmGenerationResult>

    suspend fun generateCallForTask(
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        onPartialText: suspend (String) -> Unit = {}
    ): LlmCallResult {
        return generateForTask(
            role = role,
            systemInstruction = systemInstruction,
            userMessage = userMessage,
            temperature = temperature,
            topK = topK,
            topP = topP,
            maxOutputTokens = maxOutputTokens,
            forceRecreateSession = forceRecreateSession,
            onPartialText = onPartialText
        ).fold(
            onSuccess = { gen ->
                when {
                    gen.wasCancelled -> LlmCallResult.Cancelled
                    gen.text.isBlank() -> LlmCallResult.EmptyOutput(
                        rawLength = gen.text.length,
                        finishReason = "empty_eos",
                        metrics = gen.metrics
                    )
                    else -> LlmCallResult.Success(
                        text = gen.text,
                        finishReason = "stop",
                        metrics = gen.metrics,
                        rawLength = maxOf(gen.rawOutput.length, gen.text.length),
                        thinkingText = gen.thinkingText,
                        rawOutput = gen.rawOutput
                    )
                }
            },
            onFailure = { err ->
                LlmCallResult.Error(
                    code = LocalLlmManager.parseStatusCode(err.localizedMessage.orEmpty()),
                    message = err.localizedMessage ?: err.javaClass.simpleName,
                    cause = err
                )
            }
        )
    }

    fun setThinkingEnabled(enabled: Boolean) = Unit

    fun syncThinkingForLoadedModel(enabled: Boolean) = Unit

    fun isThinkingEnabled(): Boolean = false

    fun getEffectiveMaxNumTokens(): Int = TokenEstimator.MAX_CONTEXT_TOKENS

    fun getActiveEffectiveThinking(): Boolean = isThinkingEnabled()

    fun releaseReusableSession() = Unit

    suspend fun generateCallForTaskWithSession(
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        reuseSessionGroup: String? = null,
        onPartialText: suspend (String) -> Unit = {}
    ): LlmCallResult = generateCallForTask(
        role = role,
        systemInstruction = systemInstruction,
        userMessage = userMessage,
        temperature = temperature,
        topK = topK,
        topP = topP,
        maxOutputTokens = maxOutputTokens,
        forceRecreateSession = forceRecreateSession,
        onPartialText = onPartialText
    )

    suspend fun generateCallForTaskWithThinking(
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        reuseSessionGroup: String? = null,
        onPartialThinking: suspend (String) -> Unit = {},
        onPartialText: suspend (String) -> Unit = {}
    ): LlmCallResult = generateCallForTaskWithSession(
        role = role,
        systemInstruction = systemInstruction,
        userMessage = userMessage,
        temperature = temperature,
        topK = topK,
        topP = topP,
        maxOutputTokens = maxOutputTokens,
        forceRecreateSession = forceRecreateSession,
        reuseSessionGroup = reuseSessionGroup,
        onPartialText = onPartialText
    )
}

/**
 * Управляет локальным движком Google LiteRT-LM (com.google.ai.edge.litertlm.*).
 * Копирует выбранные .litertlm файлы во внутреннюю папку приложения (filesDir/models)
 * для надёжного хранения и быстрого переключения между моделями.
 */
class LocalLlmManager(private val context: Context) : LocalLlmEngine {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val engineMutex = Mutex()
    private val nativeStateLock = Any()
    private val modelsDirPath: File
        get() = File(context.filesDir, MODELS_DIR_NAME)
    private val modelsDir: File
        get() = modelsDirPath.apply { mkdirs() }

    @Volatile private var engine: Engine? = null
    @Volatile private var loadedModelPath: String? = null
    private val perfStatsByPath = java.util.concurrent.ConcurrentHashMap<String, ModelPerfStats>()
    @Volatile private var activeConversation: Conversation? = null
    @Volatile private var activeSessionKey: String? = null
    @Volatile private var activeSessionUsedTokens: Int = 0
    @Volatile private var desiredThinkingEnabled: Boolean = false
    @Volatile private var thinkingEnabled: Boolean = false
    @Volatile private var loadedWithBackendPref: LlmBackendPreference? = null
    @Volatile private var loadedWithMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS
    @Volatile private var lastRequestedMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS
    @Volatile private var lastContextFallbackReason: String? = null
    @Volatile private var requestedBackendName: String = LlmBackendPreference.AUTO.label
    @Volatile private var actualBackendName: String = BACKEND_CPU
    @Volatile private var isBackendFallback: Boolean = false
    @Volatile private var lastGpuFallbackReason: String? = null
    @Volatile private var lastNpuStatus: String = DiagnosticsLogStore.NPU_STATUS_UNAVAILABLE
    @Volatile private var lastEngineLoadTimeMs: Long = 0L
    @Volatile private var pendingFreshLoad: Boolean = false
    @Volatile private var cancelRequested: Boolean = false
    @Volatile private var isClosed: Boolean = false
    @Volatile private var pendingSessionReset: Boolean = false
    @Volatile private var activeStreamBuffer: StreamingUiBuffer? = null
    private val cancelGuard = CancelProcessGuard()

    /**
     * Снимок текущего незавершённого буфера стриминга (используется при нажатии «Стоп»,
     * чтобы не потерять последние символы внутри окна троттлинга 2000 мс).
     */
    fun getActiveStreamSnapshot(): RawStreamSnapshot? =
        activeStreamBuffer?.snapshotFinal()?.takeIf { it.rawLength > 0 }

    fun getLoadedModelPath(): String? = loadedModelPath

    fun getBackendPreference(): LlmBackendPreference =
        LlmBackendPreference.fromId(prefs.getString(KEY_BACKEND_PREFERENCE, LlmBackendPreference.AUTO.id))

    fun setBackendPreference(preference: LlmBackendPreference) {
        prefs.edit().putString(KEY_BACKEND_PREFERENCE, preference.id).apply()
    }

    @Volatile
    private var cachedStreamRenderMode: StreamRenderMode =
        StreamRenderMode.fromId(prefs.getString(KEY_STREAM_RENDER_MODE, StreamRenderMode.BALANCED.id))

    fun getStreamRenderMode(): StreamRenderMode = cachedStreamRenderMode

    fun setStreamRenderMode(mode: StreamRenderMode) {
        cachedStreamRenderMode = mode
        prefs.edit().putString(KEY_STREAM_RENDER_MODE, mode.id).apply()
    }

    fun getMaxNumTokensPreference(): Int =
        TokenEstimator.normalizeMaxNumTokens(
            prefs.getInt(KEY_MAX_NUM_TOKENS, TokenEstimator.MAX_CONTEXT_TOKENS)
        )

    fun setMaxNumTokensPreference(maxNumTokens: Int) {
        val normalized = TokenEstimator.normalizeMaxNumTokens(maxNumTokens)
        prefs.edit().putInt(KEY_MAX_NUM_TOKENS, normalized).apply()
    }

    override fun getEffectiveMaxNumTokens(): Int =
        if (isReady()) loadedWithMaxNumTokens else getMaxNumTokensPreference()

    fun getLastRequestedMaxNumTokens(): Int = lastRequestedMaxNumTokens

    fun getLastContextFallbackReason(): String? = lastContextFallbackReason

    override fun getActiveEffectiveThinking(): Boolean = isThinkingEnabled()

    fun getActiveBackendName(): String = if (isReady()) actualBackendName else ""

    fun isActiveBackendFallback(): Boolean = isReady() && isBackendFallback

    fun getLastGpuFallbackReason(): String? = lastGpuFallbackReason

    fun getLastNpuStatus(): String = lastNpuStatus

    override fun isThinkingEnabled(): Boolean =
        thinkingEnabled && Gemma4ModelDetector.isGemma4(loadedModelPath)

    override fun syncThinkingForLoadedModel(enabled: Boolean) {
        synchronized(nativeStateLock) {
            desiredThinkingEnabled = enabled
            thinkingEnabled = enabled && Gemma4ModelDetector.isGemma4(loadedModelPath)
        }
    }

    override fun setThinkingEnabled(enabled: Boolean) {
        val modelReady = isReady()
        val prevEffective: Boolean
        val nextEffective: Boolean
        synchronized(nativeStateLock) {
            desiredThinkingEnabled = enabled
            prevEffective = thinkingEnabled && Gemma4ModelDetector.isGemma4(loadedModelPath)
            nextEffective = enabled && Gemma4ModelDetector.isGemma4(loadedModelPath)
            thinkingEnabled = nextEffective
        }
        // Не сбрасываем Session во время загрузки/смены модели или если состояние не изменилось
        if (!modelReady || prevEffective == nextEffective) return

        DiagnosticsLogStore.info(
            DIAG_TAG,
            "Режим Gemma 4 переключён: ${if (nextEffective) "thinking" else "simple"} — сброс активной Session"
        )
        if (engineMutex.tryLock()) {
            val existing: Conversation?
            try {
                existing = synchronized(nativeStateLock) {
                    pendingSessionReset = false
                    val conv = activeConversation
                    activeConversation = null
                    activeSessionKey = null
                    activeSessionUsedTokens = 0
                    conv
                }
                runCatching { existing?.close() }
            } finally {
                engineMutex.unlock()
            }
        } else {
            // Движок занят активным декодированием — откладываем нативный close до захвата engineMutex
            synchronized(nativeStateLock) {
                pendingSessionReset = true
                activeSessionKey = null
                activeSessionUsedTokens = 0
            }
        }
    }

    fun isEngineBusy(): Boolean = engineMutex.isLocked

    data class SavedModelInfo(
        val path: String,
        val displayName: String,
        val sizeBytes: Long
    )

    data class LlmMetrics(
        val ttftMs: Long,
        val totalMs: Long,
        val tokensPerSec: Double,
        val generatedTokens: Int
    )

    data class LlmGenerationResult(
        val text: String,
        val metrics: LlmMetrics,
        val wasCancelled: Boolean = false,
        val thinkingText: String = "",
        val rawOutput: String = text
    )

    private data class FinalParsedOutcome(
        val thinking: String,
        val answer: String,
        val hasUnclosedThought: Boolean,
        val unclosedFallbackApplied: Boolean
    )

    fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun getSavedModelInfo(): SavedModelInfo? {
        val path = prefs.getString(KEY_MODEL_PATH, null) ?: return null
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() == 0L) return null
        val name = prefs.getString(KEY_MODEL_NAME, file.name) ?: file.name
        return SavedModelInfo(path = path, displayName = name, sizeBytes = file.length())
    }

    fun isInAppStorage(path: String): Boolean {
        return runCatching {
            File(path).canonicalPath.startsWith(modelsDirPath.canonicalPath + File.separator)
        }.getOrDefault(false)
    }

    private fun isUnderFilesDir(path: String): Boolean {
        return runCatching {
            File(path).canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator)
        }.getOrDefault(false)
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun listInstalledModels(): List<InstalledModelInfo> {
        return try {
            modelsDir.listFiles()
                ?.filter { it.isFile && it.length() > 0L && it.name.endsWith(LITERTLM_EXTENSION, ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.map { file ->
                    InstalledModelInfo(
                        path = file.absolutePath,
                        fileName = file.name,
                        sizeBytes = file.length()
                    )
                }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    data class DeleteModelResult(
        val deleted: Boolean,
        val wasLoaded: Boolean
    )

    fun cleanupStaleTempFiles() {
        runCatching {
            modelsDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".tmp", ignoreCase = true) }
                ?.forEach { it.delete() }
        }
    }

    suspend fun releaseIfIdle(): Boolean = withContext(Dispatchers.IO) {
        if (!engineMutex.tryLock()) return@withContext false
        try {
            if (activeConversation != null || engine == null) return@withContext false
            closeInternal()
            true
        } finally {
            engineMutex.unlock()
        }
    }

    /**
     * Гарантированно отменяет активный диалог и закрывает текущий Engine/Session
     * с освобождением ссылок до инициализации другой модели.
     */
    suspend fun unloadModel(): Boolean = withContext(Dispatchers.IO) {
        cancelGeneration()
        engineMutex.withLock {
            val hadEngine = engine != null || activeConversation != null
            closeInternal()
            if (hadEngine) {
                System.gc()
            }
            hadEngine
        }
    }

    fun getPerfStatsSnapshot(): Map<String, ModelPerfStats> = HashMap(perfStatsByPath)

    suspend fun deleteInstalledModel(modelPath: String): Result<DeleteModelResult> = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            try {
                val target = File(modelPath)
                if (!isInAppStorage(modelPath) || !target.exists()) {
                    return@withLock Result.success(DeleteModelResult(deleted = false, wasLoaded = false))
                }
                val wasLoaded = loadedModelPath == target.absolutePath
                if (wasLoaded) {
                    closeInternal()
                    prefs.edit().remove(KEY_MODEL_PATH).remove(KEY_MODEL_NAME).apply()
                }
                val deleted = target.delete()
                if (!deleted) {
                    return@withLock Result.failure(
                        Exception("Не удалось удалить файл «${target.name}». Попробуйте перезапустить приложение.")
                    )
                }
                perfStatsByPath.remove(target.absolutePath)
                Result.success(DeleteModelResult(deleted = true, wasLoaded = wasLoaded))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    fun saveModelPath(path: String, displayName: String = File(path).name) {
        prefs.edit()
            .putString(KEY_MODEL_PATH, path)
            .putString(KEY_MODEL_NAME, displayName)
            .apply()
    }

    fun resolveSizeBytes(uri: Uri): Long {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else -1L
                } else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    /**
     * Копирует выбранную пользователем модель (.litertlm) по SAF Uri в папку приложения filesDir/models.
     * Не требует разрешения MANAGE_EXTERNAL_STORAGE.
     */
    suspend fun copyUriToAppStorage(
        uri: Uri,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<SavedModelInfo> = withContext(Dispatchers.IO) {
        val rawName = resolveDisplayName(uri)
        val safeName = sanitizeModelFileName(rawName)
        val totalBytes = resolveSizeBytes(uri)
        val destFile = File(modelsDir, safeName)

        if (destFile.exists() && destFile.isFile && destFile.canRead() &&
            totalBytes > 0L && destFile.length() == totalBytes &&
            uriMatchesFileFingerprint(uri, destFile, totalBytes)
        ) {
            onProgress(totalBytes, totalBytes)
            return@withContext Result.success(
                SavedModelInfo(
                    path = destFile.absolutePath,
                    displayName = destFile.name,
                    sizeBytes = destFile.length()
                )
            )
        }

        val requiredBytes = if (totalBytes > 0L) totalBytes else 0L
        if (requiredBytes > 0L && modelsDir.usableSpace < requiredBytes + MIN_FREE_MARGIN_BYTES) {
            return@withContext Result.failure(
                Exception("Недостаточно свободной памяти для копирования $safeName (${formatBytes(requiredBytes)}).")
            )
        }

        val tempFile = File(modelsDir, "$safeName.tmp")
        try {
            if (tempFile.exists()) tempFile.delete()
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(Exception("Не удалось открыть выбранный файл «$rawName»."))

            var copied = 0L
            var lastReported = 0L
            inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied - lastReported >= PROGRESS_STEP_BYTES || (totalBytes > 0L && copied >= totalBytes)) {
                            lastReported = copied
                            onProgress(copied, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (copied == 0L) {
                tempFile.delete()
                return@withContext Result.failure(Exception("Выбранный файл модели пуст (0 байт)."))
            }

            if (destFile.exists() && loadedModelPath == destFile.absolutePath) {
                engineMutex.withLock { closeInternal() }
            }
            if (!tempFile.renameTo(destFile)) {
                val backupFile = File(modelsDir, "$safeName.bak")
                if (backupFile.exists()) backupFile.delete()
                val backedUp = destFile.exists() && destFile.renameTo(backupFile)
                if (!tempFile.renameTo(destFile)) {
                    if (backedUp) backupFile.renameTo(destFile)
                    tempFile.delete()
                    return@withContext Result.failure(Exception("Не удалось сохранить файл модели в папку приложения."))
                }
                if (backedUp) backupFile.delete()
            }

            onProgress(destFile.length(), destFile.length())
            Result.success(
                SavedModelInfo(
                    path = destFile.absolutePath,
                    displayName = destFile.name,
                    sizeBytes = destFile.length()
                )
            )
        } catch (_: OutOfMemoryError) {
            runCatching { tempFile.delete() }
            Result.failure(Exception("Недостаточно памяти во время копирования модели."))
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            Result.failure(Exception("Ошибка копирования модели: ${e.localizedMessage ?: e.javaClass.simpleName}"))
        }
    }

    /**
     * Копирует файл модели с внешнего пути (например, из Download) в папку приложения filesDir/models.
     */
    suspend fun copyFileToAppStorage(
        sourceFile: File,
        onProgress: (copiedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<SavedModelInfo> = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || !sourceFile.isFile || !sourceFile.canRead()) {
            return@withContext Result.failure(Exception("Нет доступа к файлу:\n${sourceFile.absolutePath}"))
        }
        if (isInAppStorage(sourceFile.absolutePath)) {
            return@withContext Result.success(
                SavedModelInfo(
                    path = sourceFile.absolutePath,
                    displayName = sourceFile.name,
                    sizeBytes = sourceFile.length()
                )
            )
        }

        val safeName = sanitizeModelFileName(sourceFile.name)
        val totalBytes = sourceFile.length()
        val destFile = File(modelsDir, safeName)

        if (destFile.exists() && destFile.isFile && destFile.canRead() &&
            totalBytes > 0L && destFile.length() == totalBytes &&
            filesMatchFingerprint(sourceFile, destFile, totalBytes)
        ) {
            onProgress(totalBytes, totalBytes)
            return@withContext Result.success(
                SavedModelInfo(
                    path = destFile.absolutePath,
                    displayName = destFile.name,
                    sizeBytes = destFile.length()
                )
            )
        }

        if (modelsDir.usableSpace < totalBytes + MIN_FREE_MARGIN_BYTES) {
            return@withContext Result.failure(
                Exception("Недостаточно свободной памяти для копирования $safeName (${formatBytes(totalBytes)}).")
            )
        }

        val tempFile = File(modelsDir, "$safeName.tmp")
        try {
            if (tempFile.exists()) tempFile.delete()
            var copied = 0L
            var lastReported = 0L
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (copied - lastReported >= PROGRESS_STEP_BYTES || copied >= totalBytes) {
                            lastReported = copied
                            onProgress(copied, totalBytes)
                        }
                    }
                    output.flush()
                }
            }

            if (destFile.exists() && loadedModelPath == destFile.absolutePath) {
                engineMutex.withLock { closeInternal() }
            }
            if (!tempFile.renameTo(destFile)) {
                val backupFile = File(modelsDir, "$safeName.bak")
                if (backupFile.exists()) backupFile.delete()
                val backedUp = destFile.exists() && destFile.renameTo(backupFile)
                if (!tempFile.renameTo(destFile)) {
                    if (backedUp) backupFile.renameTo(destFile)
                    tempFile.delete()
                    return@withContext Result.failure(Exception("Не удалось сохранить модель в папку приложения."))
                }
                if (backedUp) backupFile.delete()
            }

            onProgress(destFile.length(), destFile.length())
            Result.success(
                SavedModelInfo(
                    path = destFile.absolutePath,
                    displayName = destFile.name,
                    sizeBytes = destFile.length()
                )
            )
        } catch (_: OutOfMemoryError) {
            runCatching { tempFile.delete() }
            Result.failure(Exception("Недостаточно памяти во время копирования модели."))
        } catch (e: Exception) {
            runCatching { tempFile.delete() }
            Result.failure(Exception("Ошибка копирования модели: ${e.localizedMessage ?: e.javaClass.simpleName}"))
        }
    }

    private fun sanitizeModelFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[^\w.\-() ]+"""), "_")
            .trim()
            .ifEmpty { DEFAULT_MODEL_FILE_NAME }
        return if (base.endsWith(LITERTLM_EXTENSION, ignoreCase = true)) {
            base
        } else {
            "$base$LITERTLM_EXTENSION"
        }
    }

    /**
     * Ищет доступные файлы моделей .litertlm в папке /storage/emulated/0/Download
     * (и во вложенных подпапках глубиной 1).
     */
    suspend fun findModelsInDownloads(): List<File> = withContext(Dispatchers.IO) {
        if (!hasStoragePermission()) return@withContext emptyList()
        try {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            if (!downloadsDir.exists() || !downloadsDir.isDirectory) {
                return@withContext emptyList()
            }
            val found = mutableListOf<File>()
            downloadsDir.listFiles()?.forEach { entry ->
                if (entry.isFile && entry.name.endsWith(LITERTLM_EXTENSION, ignoreCase = true) && entry.canRead()) {
                    found.add(entry)
                } else if (entry.isDirectory) {
                    entry.listFiles()?.forEach { nested ->
                        if (nested.isFile && nested.name.endsWith(LITERTLM_EXTENSION, ignoreCase = true) && nested.canRead()) {
                            found.add(nested)
                        }
                    }
                }
            }
            found.sortedByDescending { it.lastModified() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun resolveDisplayName(uri: Uri): String {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: DEFAULT_MODEL_FILE_NAME
        } catch (_: Exception) {
            DEFAULT_MODEL_FILE_NAME
        }
    }

    /**
     * Инициализирует LiteRT-LM Engine по пути к .litertlm файлу на Dispatchers.IO.
     */
    suspend fun loadModel(modelPath: String, forceReload: Boolean = false): Result<SavedModelInfo> = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            try {
                if (!isInAppStorage(modelPath) && !hasStoragePermission() && !isUnderFilesDir(modelPath)) {
                    return@withLock Result.failure(
                        Exception("Требуется разрешение на доступ к файлам или скопируйте модель в папку приложения.")
                    )
                }

                val file = File(modelPath)
                if (!file.exists() || !file.isFile) {
                    return@withLock Result.failure(
                        Exception("Файл модели не найден по пути:\n$modelPath")
                    )
                }
                if (!file.canRead()) {
                    return@withLock Result.failure(
                        Exception("Нет прав на чтение файла модели. Предоставьте доступ ко всем файлам в настройках.")
                    )
                }
                if (file.length() == 0L) {
                    return@withLock Result.failure(Exception("Выбранный файл модели пуст (0 байт)."))
                }

                if (isClosed) {
                    return@withLock Result.failure(Exception("Менеджер моделей уже закрыт."))
                }
                val targetAbsPath = file.absolutePath
                val backendPref = getBackendPreference()
                val targetMaxNumTokens = getMaxNumTokensPreference()
                if (!forceReload &&
                    engine != null &&
                    loadedModelPath == targetAbsPath &&
                    loadedWithBackendPref == backendPref &&
                    loadedWithMaxNumTokens == targetMaxNumTokens
                ) {
                    return@withLock Result.success(
                        SavedModelInfo(
                            path = targetAbsPath,
                            displayName = file.name,
                            sizeBytes = file.length()
                        )
                    )
                }

                // Гарантированно закрываем предыдущий Engine/Session и даём системе шанс освободить ОЗУ
                // до инициализации новой модели (никогда не держим две тяжёлые модели одновременно).
                val hadPreviousEngine = engine != null || activeConversation != null
                closeInternal()
                if (hadPreviousEngine) {
                    kotlinx.coroutines.delay(120L)
                }

                // Лёгкая проверка NPU-библиотек без попытки слепого запуска NPU-ветки
                val npuCheck = NpuLibraryStatus.check(context)
                lastNpuStatus = npuCheck.statusLine

                // Выделенная папка кеша LiteRT-LM (чтобы не конфликтовать со старыми версиями)
                val cacheDir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
                val loadStartNs = System.nanoTime()
                val requestedMaxNumTokens = targetMaxNumTokens
                var actualMaxNumTokens = targetMaxNumTokens
                var contextFallbackReason: String? = null
                requestedBackendName = backendPref.label
                lastGpuFallbackReason = null
                lastRequestedMaxNumTokens = requestedMaxNumTokens
                lastContextFallbackReason = null
                var resolvedBackendName = BACKEND_CPU
                var fallbackUsed = false
                var gpuFailureReason: String? = null

                val heavyGpuBlock = ModelWeightClassifier.gpuBlockReason(
                    path = targetAbsPath,
                    fileName = file.name,
                    sizeBytes = file.length()
                )

                val newEngine = when {
                    backendPref == LlmBackendPreference.CPU -> {
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "Engine init: ${file.name} (backend=CPU, ${npuCheck.statusLine}, requestedMaxNumTokens=$requestedMaxNumTokens)"
                        )
                        val (cpuEngine, effectiveTokens, fallbackReason) = initCpuWithFallback(
                            modelPath = targetAbsPath,
                            fileName = file.name,
                            cacheDir = cacheDir,
                            requestedMaxNumTokens = requestedMaxNumTokens
                        )
                        actualMaxNumTokens = effectiveTokens
                        if (fallbackReason != null) contextFallbackReason = fallbackReason
                        cpuEngine
                    }
                    heavyGpuBlock != null -> {
                        // Для тяжёлых моделей (например, gemma-4-12B-it) блокируем GPU до нативной инициализации
                        fallbackUsed = true
                        resolvedBackendName = BACKEND_CPU
                        gpuFailureReason = heavyGpuBlock
                        DiagnosticsLogStore.warn(
                            DIAG_TAG,
                            "Engine init: ${file.name} · $heavyGpuBlock · ${npuCheck.statusLine} · requestedMaxNumTokens=$requestedMaxNumTokens"
                        )
                        val (cpuEngine, effectiveTokens, fallbackReason) = initCpuWithFallback(
                            modelPath = targetAbsPath,
                            fileName = file.name,
                            cacheDir = cacheDir,
                            requestedMaxNumTokens = requestedMaxNumTokens
                        )
                        actualMaxNumTokens = effectiveTokens
                        if (fallbackReason != null) contextFallbackReason = fallbackReason
                        cpuEngine
                    }
                    else -> {
                        // Без NPU-библиотек не тратим время на NPU-фолбэк: сразу запускаем выбранный GPU-режим
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "Engine init: ${file.name} (requested=$requestedBackendName, target=GPU, ${npuCheck.statusLine}, requestedMaxNumTokens=$requestedMaxNumTokens)"
                        )
                        try {
                            val gpuEngine = buildAndInitializeEngine(targetAbsPath, cacheDir, Backend.GPU(), requestedMaxNumTokens)
                            resolvedBackendName = BACKEND_GPU
                            gpuEngine
                        } catch (gpuError: Throwable) {
                            if (gpuError is CancellationException) throw gpuError
                            val gpuErrMsg = formatInitError(gpuError)
                            if (requestedMaxNumTokens > TokenEstimator.MAX_CONTEXT_TOKENS) {
                                DiagnosticsLogStore.warn(
                                    DIAG_TAG,
                                    "GPU init failed for ${file.name} при requestedMaxNumTokens=$requestedMaxNumTokens ($gpuErrMsg) — " +
                                        "безопасный откат на maxNumTokens=${TokenEstimator.MAX_CONTEXT_TOKENS} (GPU)"
                                )
                                delay(120L)
                                try {
                                    val gpu4096Engine = buildAndInitializeEngine(
                                        targetAbsPath,
                                        cacheDir,
                                        Backend.GPU(),
                                        TokenEstimator.MAX_CONTEXT_TOKENS
                                    )
                                    actualMaxNumTokens = TokenEstimator.MAX_CONTEXT_TOKENS
                                    resolvedBackendName = BACKEND_GPU
                                    contextFallbackReason =
                                        "GPU init failed при maxNumTokens=$requestedMaxNumTokens: $gpuErrMsg — откат на ${TokenEstimator.MAX_CONTEXT_TOKENS}"
                                    setMaxNumTokensPreference(TokenEstimator.MAX_CONTEXT_TOKENS)
                                    DiagnosticsLogStore.warn(
                                        DIAG_TAG,
                                        "Context fallback applied: requestedMaxNumTokens=$requestedMaxNumTokens -> " +
                                            "actualMaxNumTokens=$actualMaxNumTokens · contextFallbackReason=$contextFallbackReason"
                                    )
                                    gpu4096Engine
                                } catch (gpu4096Error: Throwable) {
                                    if (gpu4096Error is CancellationException) throw gpu4096Error
                                    val gpu4096ErrMsg = formatInitError(gpu4096Error)
                                    actualMaxNumTokens = TokenEstimator.MAX_CONTEXT_TOKENS
                                    fallbackUsed = true
                                    resolvedBackendName = BACKEND_CPU
                                    gpuFailureReason = gpu4096ErrMsg
                                    contextFallbackReason =
                                        "GPU init failed при maxNumTokens=$requestedMaxNumTokens ($gpuErrMsg) и при " +
                                            "${TokenEstimator.MAX_CONTEXT_TOKENS} ($gpu4096ErrMsg) — откат на ${TokenEstimator.MAX_CONTEXT_TOKENS} + CPU"
                                    DiagnosticsLogStore.warn(
                                        DIAG_TAG,
                                        "GPU init failed for ${file.name} и на ${TokenEstimator.MAX_CONTEXT_TOKENS} — безопасный откат на CPU: " +
                                            "contextFallbackReason=$contextFallbackReason"
                                    )
                                    delay(120L)
                                    val cpuEngine = buildAndInitializeEngine(
                                        targetAbsPath,
                                        cacheDir,
                                        Backend.CPU(),
                                        TokenEstimator.MAX_CONTEXT_TOKENS
                                    )
                                    setMaxNumTokensPreference(TokenEstimator.MAX_CONTEXT_TOKENS)
                                    cpuEngine
                                }
                            } else {
                                gpuFailureReason = gpuErrMsg
                                DiagnosticsLogStore.warn(
                                    DIAG_TAG,
                                    "GPU init failed for ${file.name} — безопасный откат на CPU: $gpuFailureReason"
                                )
                                delay(120L)
                                fallbackUsed = true
                                resolvedBackendName = BACKEND_CPU
                                buildAndInitializeEngine(
                                    targetAbsPath,
                                    cacheDir,
                                    Backend.CPU(),
                                    TokenEstimator.MAX_CONTEXT_TOKENS
                                )
                            }
                        }
                    }
                }
                val loadElapsedMs = ((System.nanoTime() - loadStartNs) / 1_000_000L).coerceAtLeast(1L)

                synchronized(nativeStateLock) {
                    engine = newEngine
                    loadedModelPath = targetAbsPath
                    loadedWithBackendPref = backendPref
                    loadedWithMaxNumTokens = actualMaxNumTokens
                    lastRequestedMaxNumTokens = requestedMaxNumTokens
                    lastContextFallbackReason = contextFallbackReason
                    actualBackendName = resolvedBackendName
                    isBackendFallback = fallbackUsed
                    lastGpuFallbackReason = gpuFailureReason
                    lastEngineLoadTimeMs = loadElapsedMs
                    pendingFreshLoad = true
                    thinkingEnabled = desiredThinkingEnabled && Gemma4ModelDetector.isGemma4(targetAbsPath)
                }
                DiagnosticsLogStore.info(
                    DIAG_TAG,
                    "Engine ready: ${file.name} · actualPrimaryBackend=$actualBackendName" +
                        (if (isBackendFallback) " (fallback)" else "") +
                        " · requestedMaxNumTokens=$requestedMaxNumTokens · actualMaxNumTokens=$actualMaxNumTokens" +
                        (if (!contextFallbackReason.isNullOrBlank()) " · contextFallbackReason=$contextFallbackReason" else "") +
                        " · ${npuCheck.statusLine} · loadTimeMs=$loadElapsedMs"
                )
                saveModelPath(targetAbsPath, file.name)

                Result.success(
                    SavedModelInfo(
                        path = targetAbsPath,
                        displayName = file.name,
                        sizeBytes = file.length()
                    )
                )
            } catch (oom: OutOfMemoryError) {
                closeInternal()
                DiagnosticsLogStore.error(DIAG_TAG, "Engine init OOM: ${File(modelPath).name}")
                Result.failure(
                    Exception("Недостаточно оперативной памяти для загрузки модели. Попробуйте более лёгкую модель или размер контекста 4096.")
                )
            } catch (e: LinkageError) {
                closeInternal()
                val msg = e.localizedMessage ?: e.javaClass.simpleName
                DiagnosticsLogStore.error(DIAG_TAG, "Engine init LinkageError: $msg")
                Result.failure(
                    Exception("Эта модель не поддерживается на текущем устройстве. Подробности доступны в «Диагностике».")
                )
            } catch (e: Exception) {
                closeInternal()
                val rawMessage = e.localizedMessage ?: e.javaClass.simpleName
                val code = parseStatusCode(rawMessage)
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "Engine init error${code?.let { " (Status Code $it)" } ?: ""}: $rawMessage · path=$modelPath"
                )
                val diagnosticMessage = if (
                    rawMessage.contains("tflite_weights", ignoreCase = true) ||
                    rawMessage.contains("tf_lite_embedder", ignoreCase = true)
                ) {
                    "Не удалось открыть файл модели. Возможно, он скачался не полностью, повреждён или несовместим с этой версией приложения. Подробности доступны в «Диагностике»."
                } else {
                    "Не удалось запустить модель. Подробности доступны в «Диагностике»."
                }
                Result.failure(Exception(diagnosticMessage))
            }
        }
    }

    private fun formatInitError(error: Throwable): String {
        val raw = error.localizedMessage ?: error.javaClass.simpleName
        val code = parseStatusCode(raw)
        return if (code != null) "$raw (Status Code $code)" else raw
    }

    private fun buildAndInitializeEngine(
        modelPath: String,
        cacheDir: File,
        backend: Backend,
        maxNumTokens: Int
    ): Engine {
        val engineConfig = EngineConfig(
            modelPath = modelPath,
            backend = backend,
            cacheDir = cacheDir.absolutePath,
            maxNumTokens = maxNumTokens
        )
        val candidate = Engine(engineConfig)
        return try {
            candidate.initialize()
            candidate
        } catch (t: Throwable) {
            runCatching { candidate.close() }
            throw t
        }
    }

    override fun cancelGeneration() {
        cancelGeneration(caller = "LocalLlmEngine.cancelGeneration", reason = "interface_cancel", jobId = null)
    }

    fun cancelGeneration(caller: String, reason: String, jobId: Long? = null) {
        val conv = synchronized(nativeStateLock) {
            cancelRequested = true
            activeConversation
        }
        if (conv == null) {
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "cancelGeneration queued (no active session yet) · caller=$caller · reason=$reason · jobId=${jobId ?: "none"}"
            )
            return
        }
        invokeCancelProcessSafely(conv, source = caller, reason = reason, jobId = jobId)
    }

    private fun invokeCancelProcessSafely(
        conversation: Conversation?,
        source: String,
        reason: String = "unspecified",
        jobId: Long? = null
    ) {
        cancelRequested = true
        val convId = conversation?.let { System.identityHashCode(it) }
        if (!cancelGuard.tryAcquire(convId)) {
            return
        }
        try {
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Запрошена отмена генерации (cancelProcess) · caller=$source · reason=$reason · jobId=${jobId ?: "none"} · sessionId=${convId ?: "none"}"
            )
            runCatching { conversation?.cancelProcess() }
        } finally {
            cancelGuard.release()
        }
    }

    private suspend fun initCpuWithFallback(
        modelPath: String,
        fileName: String,
        cacheDir: File,
        requestedMaxNumTokens: Int
    ): Triple<Engine, Int, String?> {
        return try {
            Triple(
                buildAndInitializeEngine(modelPath, cacheDir, Backend.CPU(), requestedMaxNumTokens),
                requestedMaxNumTokens,
                null
            )
        } catch (cpuError: Throwable) {
            if (cpuError is CancellationException ||
                cpuError is LinkageError ||
                requestedMaxNumTokens <= TokenEstimator.MAX_CONTEXT_TOKENS
            ) {
                throw cpuError
            }
            val cpuErrMsg = formatInitError(cpuError)
            val fallbackTokens = TokenEstimator.MAX_CONTEXT_TOKENS
            val fallbackReason =
                "CPU init failed при maxNumTokens=$requestedMaxNumTokens: $cpuErrMsg — откат на $fallbackTokens"
            setMaxNumTokensPreference(fallbackTokens)
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "CPU init failed for $fileName с requestedMaxNumTokens=$requestedMaxNumTokens — " +
                    "безопасный откат на actualMaxNumTokens=$fallbackTokens · contextFallbackReason=$fallbackReason"
            )
            delay(120L)
            Triple(
                buildAndInitializeEngine(modelPath, cacheDir, Backend.CPU(), fallbackTokens),
                fallbackTokens,
                fallbackReason
            )
        }
    }

    /**
     * Выполняет запрос через новый Conversation (статичная systemInstruction + компактный запрос)
     * с потоковым посимвольным выводом ответа, поддержкой прерывания и замером TTFT / токенов/сек.
     */
    suspend fun generateCallWithMetrics(
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        reuseSessionGroup: String? = null,
        allowThinking: Boolean = true,
        roleLabel: String = LlmTaskRole.CHAT_FINAL.name,
        enableStreamingFlush: Boolean = true,
        onPartialThinking: suspend (String) -> Unit = {},
        onPartialText: suspend (String) -> Unit = {}
    ): LlmCallResult = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            if (isClosed || !kotlinx.coroutines.currentCoroutineContext().isActive) {
                return@withLock LlmCallResult.Cancelled
            }
            val activeEngine = synchronized(nativeStateLock) { engine }
                ?: return@withLock LlmCallResult.Error(
                    code = null,
                    message = "Модель LiteRT-LM ещё не загружена"
                )

            val isGemma4 = Gemma4ModelDetector.isGemma4(loadedModelPath)
            val effectiveThinking = isGemma4 && allowThinking && thinkingEnabled
            val thinkingConfig = if (isGemma4) {
                ThinkingConfig(enableThinking = effectiveThinking)
            } else {
                null
            }

            val promptBreakdown = withContext(Dispatchers.Default) {
                TokenEstimator.estimatePromptBreakdown(systemInstruction, userMessage)
            }
            val estPromptTokens = promptBreakdown.estInputTokens
            val requestSessionKey = if (reuseSessionGroup != null) {
                "${loadedModelPath.orEmpty()}|$reuseSessionGroup|${sha256Hex(systemInstruction)}|$temperature|$topK|$topP|$effectiveThinking"
            } else {
                null
            }

            val activeMaxNumTokens = loadedWithMaxNumTokens
            val projectedNewTurnTokens = maxOutputTokens ?: TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = activeMaxNumTokens,
                estInputTokens = estPromptTokens,
                thinkingEnabled = effectiveThinking
            )
            var conversation: Conversation? = null
            var reusedExisting = false
            var baseUsedTokens = 0
            val conversationToClose: Conversation? = synchronized(nativeStateLock) {
                val resetRequested = pendingSessionReset
                pendingSessionReset = false
                val existing = activeConversation
                val canReuse = !resetRequested &&
                    !forceRecreateSession &&
                    requestSessionKey != null &&
                    existing != null &&
                    activeSessionKey == requestSessionKey &&
                    (activeSessionUsedTokens + estPromptTokens + projectedNewTurnTokens + TokenEstimator.SAFETY_TEMPLATE_TOKENS <= activeMaxNumTokens)

                if (canReuse) {
                    conversation = existing
                    reusedExisting = true
                    baseUsedTokens = activeSessionUsedTokens
                    null
                } else {
                    activeConversation = null
                    activeSessionKey = null
                    activeSessionUsedTokens = 0
                    existing
                }
            }
            if (conversationToClose != null) {
                runCatching { conversationToClose.close() }
            }

            val effectiveInputTokens = if (reusedExisting) baseUsedTokens + estPromptTokens else estPromptTokens
            val dynamicMaxOut = TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = activeMaxNumTokens,
                estInputTokens = effectiveInputTokens,
                thinkingEnabled = effectiveThinking
            )
            val maxSafeOutput = (activeMaxNumTokens - effectiveInputTokens - TokenEstimator.SAFETY_TEMPLATE_TOKENS)
                .coerceAtLeast(64)
            val effectiveMaxOutput = if (maxOutputTokens == null) {
                minOf(dynamicMaxOut, maxSafeOutput)
            } else {
                maxOutputTokens.coerceIn(64, maxSafeOutput)
            }
            if (effectiveInputTokens > activeMaxNumTokens - TokenEstimator.SAFETY_MARGIN_TOKENS) {
                android.util.Log.w(
                    "AiDiaryPerf",
                    "Prompt near/over context ceiling before LiteRT-LM call: estTokens=$effectiveInputTokens reused=$reusedExisting limit=$activeMaxNumTokens maxOut=$effectiveMaxOutput"
                )
            }

            val activeModelId = DiagnosticsLogStore.shortenModelId(loadedModelPath.orEmpty())
            val reqBackend = requestedBackendName
            val actBackend = actualBackendName
            val fallbackFlag = isBackendFallback
            val fallbackReasonSnapshot = lastGpuFallbackReason
            val reqMaxNumTokensSnapshot = lastRequestedMaxNumTokens
            val contextFallbackReasonSnapshot = lastContextFallbackReason
            val npuStatusSnapshot = lastNpuStatus
            val thinkingForRecord: Boolean? = if (isGemma4) effectiveThinking else null
            val (callLoadTimeMs, isLoadTimeCached) = synchronized(nativeStateLock) {
                val fresh = pendingFreshLoad
                pendingFreshLoad = false
                lastEngineLoadTimeMs to !fresh
            }
            val effectiveStreamingFlush = enableStreamingFlush && roleLabel == LlmTaskRole.CHAT_FINAL.name
            val renderMode = if (effectiveStreamingFlush) cachedStreamRenderMode else StreamRenderMode.FULL
            val flushInterval = resolveEffectiveFlushIntervalMs(
                enableStreamingFlush = effectiveStreamingFlush,
                renderMode = renderMode,
                actualBackend = actBackend
            )
            val bufferIntervalMs = flushInterval ?: STREAM_UI_FLUSH_INTERVAL_MS
            val streamBuffer = StreamingUiBuffer(flushIntervalMs = bufferIntervalMs)
            if (effectiveStreamingFlush) {
                activeStreamBuffer = streamBuffer
            }
            var recordedMetrics = false
            fun emitMetrics(
                ttftMs: Long,
                totalMs: Long,
                tokPerSec: Double,
                rawLen: Int,
                status: InferenceRunStatus,
                thoughtChars: Int = 0,
                answerChars: Int = 0,
                stopReason: String = ""
            ) {
                if (recordedMetrics) return
                recordedMetrics = true
                DiagnosticsLogStore.recordMetrics(
                    InferenceMetricsRecord(
                        id = System.nanoTime(),
                        timestampMillis = System.currentTimeMillis(),
                        modelId = activeModelId,
                        requestedBackend = reqBackend,
                        actualBackend = actBackend,
                        isFallback = fallbackFlag,
                        thinkingEnabled = thinkingForRecord,
                        loadTimeMs = callLoadTimeMs,
                        ttftMs = ttftMs,
                        totalTimeMs = totalMs,
                        approxTokensPerSec = tokPerSec,
                        rawOutputLength = rawLen,
                        status = status,
                        roleLabel = roleLabel,
                        systemPromptChars = promptBreakdown.systemPromptChars,
                        estSystemTokens = promptBreakdown.estSystemTokens,
                        userContextChars = promptBreakdown.userContextChars,
                        estUserContextTokens = promptBreakdown.estUserContextTokens,
                        estInputTokens = promptBreakdown.estInputTokens,
                        fallbackReason = fallbackReasonSnapshot,
                        actualPrimaryBackend = actBackend,
                        npuStatus = npuStatusSnapshot,
                        uiFlushCount = streamBuffer.uiFlushCount,
                        thoughtChars = thoughtChars,
                        answerChars = answerChars,
                        effectiveMaxOut = effectiveMaxOutput,
                        stopReason = stopReason,
                        maxNumTokens = activeMaxNumTokens,
                        isLoadTimeCached = isLoadTimeCached,
                        requestedMaxNumTokens = reqMaxNumTokensSnapshot,
                        actualMaxNumTokens = activeMaxNumTokens,
                        contextFallbackReason = contextFallbackReasonSnapshot
                    )
                )
            }

            cancelRequested = false
            cancelGuard.reset()
            val startNs = System.nanoTime()
            var firstTokenNs = 0L
            var chunkCount = 0
            var lastEmittedThinking = ""
            var lastEmittedAnswer = ""
            var keepConversationAlive = false
            val flushMutex = Mutex()

            suspend fun flushBufferedUi(force: Boolean) {
                if (!effectiveStreamingFlush) {
                    return
                }
                if (!force && (cancelRequested || isClosed || !streamBuffer.hasPendingChanges())) {
                    return
                }
                val targetContext = if (force) NonCancellable + Dispatchers.Default else Dispatchers.Default
                withContext(targetContext) {
                    flushMutex.withLock {
                        val snap = streamBuffer.takeIfDue(force = force) ?: return@withLock
                        val parsed = ResponseSanitizer.splitThinkingAndAnswer(
                            rawText = snap.rawText,
                            isStreaming = !force
                        )
                        val combinedThinking = combineThinkingTexts(
                            channelThought = snap.channelThought,
                            inlineThought = parsed.thinkingText,
                            isStreaming = !force
                        )
                        val sanitizedAnswer = parsed.answerText
                        var emittedAny = false
                        if (combinedThinking != lastEmittedThinking) {
                            lastEmittedThinking = combinedThinking
                            onPartialThinking(combinedThinking)
                            emittedAny = true
                        }
                        if (sanitizedAnswer != lastEmittedAnswer) {
                            lastEmittedAnswer = sanitizedAnswer
                            onPartialText(sanitizedAnswer)
                            emittedAny = true
                        }
                        if (emittedAny) {
                            streamBuffer.markUiFlushed()
                        }
                    }
                }
            }

            try {
                val currentConversation = conversation ?: run {
                    val conversationConfig = ConversationConfig(
                        systemInstruction = Contents.of(systemInstruction),
                        samplerConfig = SamplerConfig(
                            topK = topK,
                            topP = topP,
                            temperature = temperature
                        ),
                        thinkingConfig = thinkingConfig
                    )
                    activeEngine.createConversation(conversationConfig).also { created ->
                        synchronized(nativeStateLock) {
                            activeConversation = created
                            activeSessionKey = requestSessionKey
                            activeSessionUsedTokens = 0
                        }
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "Session created ($roleLabel): $activeModelId · sessionId=${System.identityHashCode(created)} · backend=$actBackend" +
                                (if (fallbackFlag) " (fallback)" else "") +
                                " · renderMode=${renderMode.id} · flushIntervalMs=${flushInterval ?: -1}" +
                                " · requestedMaxNumTokens=$reqMaxNumTokensSnapshot · actualMaxNumTokens=$activeMaxNumTokens" +
                                " · sys=${promptBreakdown.systemPromptChars}ch (~${promptBreakdown.estSystemTokens}t)" +
                                " · user=${promptBreakdown.userContextChars}ch (~${promptBreakdown.estUserContextTokens}t)" +
                                " · estInput=${promptBreakdown.estInputTokens}t · effectiveMaxOut=$effectiveMaxOutput" +
                                (thinkingForRecord?.let { " · mode=${if (it) "thinking" else "simple"}" } ?: "")
                        )
                    }
                }
                if (cancelRequested || isClosed) {
                    return@withContext LlmCallResult.Cancelled
                }
                if (reusedExisting) {
                    DiagnosticsLogStore.info(
                        DIAG_TAG,
                        "Session reused ($roleLabel): sessionId=${System.identityHashCode(conversation)} · baseTokens=$baseUsedTokens" +
                            " · sys=${promptBreakdown.systemPromptChars}ch (~${promptBreakdown.estSystemTokens}t)" +
                            " · user=${promptBreakdown.userContextChars}ch (~${promptBreakdown.estUserContextTokens}t)" +
                            " · estInput=${promptBreakdown.estInputTokens}t"
                    )
                }
                conversation = currentConversation

                var rawFinishReason: String? = null
                try {
                    coroutineScope {
                        // Режим отрисовки UI при стриминге (строго для UI-ответа CHAT_FINAL):
                        // BALANCED / GPU — гарантированный интервал 2000 мс + финальный flush;
                        // FULL — без промежуточных обновлений, только финальный flush;
                        // BEAUTIFUL (на CPU) — посимвольный вывод.
                        val flushPerChunk = effectiveStreamingFlush && flushInterval == 0L
                        val flusherJob = if (effectiveStreamingFlush && flushInterval != null && flushInterval > 0L) {
                            launch(Dispatchers.Default) {
                                while (isActive && !cancelRequested && !isClosed) {
                                    delay(flushInterval)
                                    flushBufferedUi(force = false)
                                }
                            }
                        } else {
                            null
                        }
                        try {
                            currentConversation.sendMessageAsync(
                                text = userMessage,
                                maxOutputToken = effectiveMaxOutput,
                                thinkingConfig = thinkingConfig
                            ).collect { chunk ->
                                if (cancelRequested || !currentCoroutineContext().isActive || isClosed) {
                                    invokeCancelProcessSafely(
                                        conversation = currentConversation,
                                        source = "streamCollect",
                                        reason = when {
                                            isClosed -> "manager_closed"
                                            cancelRequested -> "cancel_requested"
                                            else -> "coroutine_inactive"
                                        }
                                    )
                                    throw CancellationException("Generation cancelled")
                                }

                                val chunkFinish = chunk.finishReason?.trim()
                                if (!chunkFinish.isNullOrEmpty()) {
                                    rawFinishReason = chunkFinish
                                }

                                val channelThoughtPiece = extractThoughtChannelText(chunk.channels)
                                val piece = chunk.toString()
                                if (channelThoughtPiece.isNotEmpty() || piece.isNotEmpty()) {
                                    if (firstTokenNs == 0L) {
                                        firstTokenNs = System.nanoTime()
                                    }
                                    chunkCount++
                                    // O(1) запись в потокобезопасный буфер без парсинга тегов и без обновления UI на каждый токен
                                    streamBuffer.append(
                                        rawPiece = piece,
                                        channelThoughtPiece = channelThoughtPiece
                                    )
                                    if (flushPerChunk) {
                                        flushBufferedUi(force = false)
                                    }
                                }
                            }
                        } finally {
                            if (flusherJob != null) {
                                flusherJob.cancel()
                                withTimeoutOrNull(250L) { flusherJob.join() }
                            }
                        }
                    }
                } finally {
                    // Мгновенный финальный сброс буфера (при завершении, ошибке или отмене)
                    if (effectiveStreamingFlush) {
                        runCatching { flushBufferedUi(force = true) }
                    }
                }

                val endNs = System.nanoTime()
                val finalSnap = streamBuffer.snapshotFinal()
                val rawTextUntouched = finalSnap.rawText
                val rawLength = finalSnap.rawLength
                val hasReminderCandidate = ReminderActionParser.hasActionCandidate(rawTextUntouched)
                val (finalThinking, answer, hasUnclosedThought, unclosedFallbackApplied) =
                    withContext(Dispatchers.Default) {
                        val parsedFinal = ResponseSanitizer.splitThinkingAndAnswer(
                            rawText = rawTextUntouched,
                            isStreaming = false
                        )
                        val combinedThinking = combineThinkingTexts(
                            channelThought = finalSnap.channelThought,
                            inlineThought = parsedFinal.thinkingText,
                            isStreaming = false
                        )
                        FinalParsedOutcome(
                            thinking = combinedThinking,
                            answer = parsedFinal.answerText.trim(),
                            hasUnclosedThought = parsedFinal.hasUnclosedThought,
                            unclosedFallbackApplied = parsedFinal.unclosedFallbackApplied
                        )
                    }
                val thoughtChars = finalThinking.length
                val diagAnswerChars = if (unclosedFallbackApplied) 0 else answer.length
                val hitOutputCap = chunkCount >= (effectiveMaxOutput - 2).coerceAtLeast(1)
                val normalizedRawReason = rawFinishReason?.takeIf { it.isNotBlank() }
                val finishReason = when {
                    cancelRequested || isClosed -> "cancelled"
                    !hasUnclosedThought && answer.isEmpty() && !hasReminderCandidate -> normalizedRawReason ?: "empty_eos"
                    hasUnclosedThought -> {
                        if (normalizedRawReason != null && !normalizedRawReason.equals("stop", ignoreCase = true)) {
                            normalizedRawReason
                        } else if (hitOutputCap) {
                            "max_tokens (unclosed_thought)"
                        } else {
                            "unclosed_thought"
                        }
                    }
                    hitOutputCap && (normalizedRawReason == null || normalizedRawReason.equals("stop", ignoreCase = true)) -> "max_tokens"
                    normalizedRawReason != null -> normalizedRawReason
                    else -> "stop"
                }

                val built = buildGenerationResult(
                    text = answer,
                    startNs = startNs,
                    firstTokenNs = firstTokenNs,
                    endNs = endNs,
                    chunkCount = chunkCount,
                    wasCancelled = cancelRequested || isClosed
                ).copy(thinkingText = finalThinking)

                if (requestSessionKey != null && !cancelRequested && !isClosed && answer.isNotEmpty()) {
                    keepConversationAlive = true
                    synchronized(nativeStateLock) {
                        if (activeConversation === currentConversation) {
                            activeSessionKey = requestSessionKey
                            activeSessionUsedTokens = baseUsedTokens + estPromptTokens + built.metrics.generatedTokens
                        }
                    }
                }

                when {
                    cancelRequested || isClosed -> {
                        emitMetrics(
                            ttftMs = built.metrics.ttftMs,
                            totalMs = built.metrics.totalMs,
                            tokPerSec = built.metrics.tokensPerSec,
                            rawLen = rawLength,
                            status = InferenceRunStatus.CANCELLED,
                            thoughtChars = thoughtChars,
                            answerChars = diagAnswerChars,
                            stopReason = finishReason
                        )
                        DiagnosticsLogStore.warn(
                            DIAG_TAG,
                            "Generation cancelled ($roleLabel, rawLen=$rawLength, thoughtChars=$thoughtChars, answerChars=$diagAnswerChars, stopReason=$finishReason)"
                        )
                        LlmCallResult.Cancelled
                    }
                    answer.isEmpty() && !hasReminderCandidate -> {
                        emitMetrics(
                            ttftMs = built.metrics.ttftMs,
                            totalMs = built.metrics.totalMs,
                            tokPerSec = built.metrics.tokensPerSec,
                            rawLen = rawLength,
                            status = InferenceRunStatus.EMPTY_OUTPUT,
                            thoughtChars = thoughtChars,
                            answerChars = 0,
                            stopReason = finishReason
                        )
                        DiagnosticsLogStore.warn(
                            DIAG_TAG,
                            "EmptyOutput ($roleLabel): rawLen=$rawLength thoughtChars=$thoughtChars answerChars=0 " +
                                "requestedMaxNumTokens=$reqMaxNumTokensSnapshot actualMaxNumTokens=$activeMaxNumTokens " +
                                "effectiveMaxOut=$effectiveMaxOutput stopReason=$finishReason ttft=${built.metrics.ttftMs}мс"
                        )
                        LlmCallResult.EmptyOutput(
                            rawLength = rawLength,
                            finishReason = finishReason,
                            metrics = built.metrics
                        )
                    }
                    else -> {
                        emitMetrics(
                            ttftMs = built.metrics.ttftMs,
                            totalMs = built.metrics.totalMs,
                            tokPerSec = built.metrics.tokensPerSec,
                            rawLen = rawLength,
                            status = InferenceRunStatus.OK,
                            thoughtChars = thoughtChars,
                            answerChars = diagAnswerChars,
                            stopReason = finishReason
                        )
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "OK ($roleLabel): $activeModelId · TTFT ${built.metrics.ttftMs}мс · " +
                                "${String.format(java.util.Locale.US, "%.1f", built.metrics.tokensPerSec)} tok/s · " +
                                "total=${built.metrics.totalMs}мс · uiFlushCount=${streamBuffer.uiFlushCount} · " +
                                "requestedMaxNumTokens=$reqMaxNumTokensSnapshot · actualMaxNumTokens=$activeMaxNumTokens · " +
                                "effectiveMaxOut=$effectiveMaxOutput · " +
                                "thoughtChars=$thoughtChars · answerChars=$diagAnswerChars · rawLen=$rawLength · stopReason=$finishReason"
                        )
                        LlmCallResult.Success(
                            text = answer,
                            finishReason = finishReason,
                            metrics = built.metrics,
                            rawLength = rawLength,
                            thinkingText = finalThinking,
                            rawOutput = rawTextUntouched
                        )
                    }
                }
            } catch (_: CancellationException) {
                runCatching { flushBufferedUi(force = true) }
                val totalMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val rawLen = streamBuffer.totalRawLength()
                emitMetrics(0L, totalMs, 0.0, rawLen, InferenceRunStatus.CANCELLED)
                DiagnosticsLogStore.warn(
                    DIAG_TAG,
                    "Cancelled ($roleLabel, rawLen=$rawLen, uiFlushCount=${streamBuffer.uiFlushCount}, total=${totalMs}мс)"
                )
                LlmCallResult.Cancelled
            } catch (oom: OutOfMemoryError) {
                if (enableStreamingFlush) {
                    runCatching { flushBufferedUi(force = true) }
                }
                val totalMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val rawLen = streamBuffer.totalRawLength()
                emitMetrics(0L, totalMs, 0.0, rawLen, InferenceRunStatus.ERROR)
                DiagnosticsLogStore.error(DIAG_TAG, "OOM during generation ($roleLabel)")
                LlmCallResult.Error(
                    code = null,
                    message = "Недостаточно оперативной памяти во время генерации ответа",
                    cause = oom
                )
            } catch (e: LinkageError) {
                if (enableStreamingFlush) {
                    runCatching { flushBufferedUi(force = true) }
                }
                val totalMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val rawLen = streamBuffer.totalRawLength()
                val msg = e.localizedMessage ?: e.javaClass.simpleName
                val code = parseStatusCode(msg)
                emitMetrics(0L, totalMs, 0.0, rawLen, InferenceRunStatus.ERROR)
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "LinkageError ($roleLabel)${code?.let { " Status Code $it" } ?: ""}: $msg"
                )
                LlmCallResult.Error(
                    code = code,
                    message = "Ошибка работы модели на устройстве. Подробности доступны в «Диагностике».",
                    cause = e
                )
            } catch (e: Exception) {
                if (enableStreamingFlush) {
                    runCatching { flushBufferedUi(force = true) }
                }
                val totalMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val rawLen = streamBuffer.totalRawLength()
                if (cancelRequested || isClosed) {
                    emitMetrics(0L, totalMs, 0.0, rawLen, InferenceRunStatus.CANCELLED)
                    DiagnosticsLogStore.warn(DIAG_TAG, "Cancelled during exception ($roleLabel)")
                    LlmCallResult.Cancelled
                } else {
                    val msg = e.localizedMessage ?: e.javaClass.simpleName
                    val code = parseStatusCode(msg)
                    emitMetrics(0L, totalMs, 0.0, rawLen, InferenceRunStatus.ERROR)
                    DiagnosticsLogStore.error(
                        DIAG_TAG,
                        "Error ($roleLabel)${code?.let { " Status Code $it" } ?: ""}: $msg"
                    )
                    LlmCallResult.Error(
                        code = code,
                        message = "Не удалось получить ответ от модели. Подробности доступны в «Диагностике».",
                        cause = e
                    )
                }
            } finally {
                if (activeStreamBuffer === streamBuffer) {
                    activeStreamBuffer = null
                }
                if (!keepConversationAlive) {
                    val toClose = synchronized(nativeStateLock) {
                        val target = conversation ?: activeConversation
                        if (activeConversation === target) {
                            activeConversation = null
                            activeSessionKey = null
                            activeSessionUsedTokens = 0
                        }
                        target
                    }
                    runCatching { toClose?.close() }
                }
                if (isClosed) {
                    // Если close() был вызван во время активного декодирования, безопасно освобождаем ресурсы здесь под engineMutex
                    closeInternal()
                }
            }
        }
    }

    suspend fun generateResponseWithMetrics(
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9,
        maxOutputTokens: Int? = null,
        forceRecreateSession: Boolean = false,
        allowThinking: Boolean = false,
        roleLabel: String = LlmTaskRole.CHAT_FINAL.name,
        enableStreamingFlush: Boolean = roleLabel == LlmTaskRole.CHAT_FINAL.name,
        onPartialThinking: suspend (String) -> Unit = {},
        onPartialText: suspend (String) -> Unit = {}
    ): Result<LlmGenerationResult> {
        return when (
            val call = generateCallWithMetrics(
                systemInstruction = systemInstruction,
                userMessage = userMessage,
                temperature = temperature,
                topK = topK,
                topP = topP,
                maxOutputTokens = maxOutputTokens,
                forceRecreateSession = forceRecreateSession,
                allowThinking = allowThinking,
                roleLabel = roleLabel,
                enableStreamingFlush = enableStreamingFlush,
                onPartialThinking = onPartialThinking,
                onPartialText = onPartialText
            )
        ) {
            is LlmCallResult.Success -> Result.success(
                LlmGenerationResult(
                    text = call.text,
                    metrics = call.metrics,
                    wasCancelled = false,
                    thinkingText = call.thinkingText,
                    rawOutput = call.rawOutput
                )
            )
            is LlmCallResult.EmptyOutput -> Result.failure(
                Exception("Модель вернула пустой ответ. Попробуйте переформулировать запрос.")
            )
            is LlmCallResult.Cancelled -> Result.success(
                LlmGenerationResult(
                    text = "",
                    metrics = LlmMetrics(0L, 1L, 0.0, 0),
                    wasCancelled = true
                )
            )
            is LlmCallResult.Error -> Result.failure(
                Exception(call.message, call.cause)
            )
        }
    }

    private fun buildGenerationResult(
        text: String,
        startNs: Long,
        firstTokenNs: Long,
        endNs: Long,
        chunkCount: Int,
        wasCancelled: Boolean
    ): LlmGenerationResult {
        val effectiveFirstNs = if (firstTokenNs == 0L) endNs else firstTokenNs
        val ttftMs = ((effectiveFirstNs - startNs) / 1_000_000L).coerceAtLeast(0L)
        val totalMs = ((endNs - startNs) / 1_000_000L).coerceAtLeast(1L)
        val decodeSec = ((endNs - effectiveFirstNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
        val estimatedTokens = chunkCount.coerceAtLeast((text.length / 4).coerceAtLeast(1))
        val tokensPerSec = estimatedTokens.toDouble() / decodeSec

        val result = LlmGenerationResult(
            text = text,
            metrics = LlmMetrics(
                ttftMs = ttftMs,
                totalMs = totalMs,
                tokensPerSec = tokensPerSec,
                generatedTokens = estimatedTokens
            ),
            wasCancelled = wasCancelled
        )
        loadedModelPath?.let { path ->
            if (!wasCancelled && totalMs > 0L) {
                perfStatsByPath.compute(path) { _, prev ->
                    if (prev == null) {
                        ModelPerfStats(
                            avgTtftMs = ttftMs.toDouble(),
                            avgTokensPerSec = tokensPerSec,
                            sampleCount = 1
                        )
                    } else {
                        val alpha = 0.35
                        ModelPerfStats(
                            avgTtftMs = prev.avgTtftMs * (1.0 - alpha) + ttftMs.toDouble() * alpha,
                            avgTokensPerSec = prev.avgTokensPerSec * (1.0 - alpha) + tokensPerSec * alpha,
                            sampleCount = prev.sampleCount + 1
                        )
                    }
                }
            }
        }
        return result
    }

    suspend fun generateResponse(
        systemInstruction: String,
        userMessage: String,
        temperature: Double = 0.7,
        topK: Int = 40,
        topP: Double = 0.9
    ): Result<String> = generateResponseWithMetrics(
        systemInstruction = systemInstruction,
        userMessage = userMessage,
        temperature = temperature,
        topK = topK,
        topP = topP
    ).map { it.text }

    fun getInstalledModelClassifications(): List<ModelClassification> =
        listInstalledModels().map { ModelWeightClassifier.classify(it, perfStatsByPath[it.path]) }

    fun getModelRoutingPlan(): ModelRoutingPlan =
        ModelWeightClassifier.buildRoutingPlan(
            installed = listInstalledModels(),
            loadedPath = loadedModelPath,
            statsByPath = perfStatsByPath
        )

    override fun releaseReusableSession() {
        if (engineMutex.tryLock()) {
            val conv: Conversation?
            try {
                conv = synchronized(nativeStateLock) {
                    if (activeSessionKey != null) {
                        val existing = activeConversation
                        activeConversation = null
                        activeSessionKey = null
                        activeSessionUsedTokens = 0
                        existing
                    } else {
                        null
                    }
                }
                runCatching { conv?.close() }
            } finally {
                engineMutex.unlock()
            }
        } else {
            synchronized(nativeStateLock) {
                if (activeSessionKey != null) {
                    pendingSessionReset = true
                    activeSessionKey = null
                    activeSessionUsedTokens = 0
                }
            }
        }
    }

    override fun selectModelForTask(role: LlmTaskRole): String? {
        // Всегда используем модель, выбранную пользователем сейчас — без подмены/переключения при анализе файлов.
        return loadedModelPath
    }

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
    ): Result<LlmGenerationResult> {
        val effectiveTemp = effectiveTempForRole(role, temperature)
        return generateResponseWithMetrics(
            systemInstruction = systemInstruction,
            userMessage = userMessage,
            temperature = effectiveTemp,
            topK = topK,
            topP = topP,
            maxOutputTokens = maxOutputTokens,
            forceRecreateSession = forceRecreateSession,
            allowThinking = role == LlmTaskRole.CHAT_FINAL,
            roleLabel = role.name,
            enableStreamingFlush = role == LlmTaskRole.CHAT_FINAL,
            onPartialText = onPartialText
        )
    }

    override suspend fun generateCallForTaskWithSession(
        role: LlmTaskRole,
        systemInstruction: String,
        userMessage: String,
        temperature: Double,
        topK: Int,
        topP: Double,
        maxOutputTokens: Int?,
        forceRecreateSession: Boolean,
        reuseSessionGroup: String?,
        onPartialText: suspend (String) -> Unit
    ): LlmCallResult = generateCallForTaskWithThinking(
        role = role,
        systemInstruction = systemInstruction,
        userMessage = userMessage,
        temperature = temperature,
        topK = topK,
        topP = topP,
        maxOutputTokens = maxOutputTokens,
        forceRecreateSession = forceRecreateSession,
        reuseSessionGroup = reuseSessionGroup,
        onPartialThinking = {},
        onPartialText = onPartialText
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
        val effectiveTemp = effectiveTempForRole(role, temperature)
        return generateCallWithMetrics(
            systemInstruction = systemInstruction,
            userMessage = userMessage,
            temperature = effectiveTemp,
            topK = topK,
            topP = topP,
            maxOutputTokens = maxOutputTokens,
            forceRecreateSession = forceRecreateSession,
            reuseSessionGroup = reuseSessionGroup,
            allowThinking = role == LlmTaskRole.CHAT_FINAL,
            roleLabel = role.name,
            enableStreamingFlush = role == LlmTaskRole.CHAT_FINAL,
            onPartialThinking = onPartialThinking,
            onPartialText = onPartialText
        )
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
    ): LlmCallResult = generateCallForTaskWithThinking(
        role = role,
        systemInstruction = systemInstruction,
        userMessage = userMessage,
        temperature = temperature,
        topK = topK,
        topP = topP,
        maxOutputTokens = maxOutputTokens,
        forceRecreateSession = forceRecreateSession,
        reuseSessionGroup = null,
        onPartialThinking = {},
        onPartialText = onPartialText
    )

    private fun extractThoughtChannelText(channels: Map<String, String>): String {
        if (channels.isEmpty()) return ""
        return channels.entries
            .asSequence()
            .filter { (key, value) ->
                value.isNotEmpty() && THOUGHT_CHANNEL_KEYS.any { key.contains(it, ignoreCase = true) }
            }
            .joinToString("") { it.value }
    }

    private fun combineThinkingTexts(
        channelThought: String,
        inlineThought: String,
        isStreaming: Boolean
    ): String {
        val ch = if (isStreaming) channelThought.trimStart() else channelThought.trim()
        val inl = if (isStreaming) inlineThought.trimStart() else inlineThought.trim()
        return when {
            ch.isNotEmpty() && inl.isNotEmpty() && ch != inl -> "$ch\n\n$inl"
            ch.isNotEmpty() -> ch
            else -> inl
        }
    }

    private fun effectiveTempForRole(role: LlmTaskRole, temperature: Double): Double = when (role) {
        LlmTaskRole.DOCUMENT_MAP -> minOf(temperature, 0.25)
        LlmTaskRole.DOCUMENT_REDUCE -> minOf(temperature, 0.2)
        LlmTaskRole.DIARY_CONSOLIDATION -> minOf(temperature, 0.15)
        LlmTaskRole.CHAT_FINAL -> temperature
    }

    override fun isReady(): Boolean = !isClosed && engine != null && loadedModelPath != null

    fun close(caller: String = "LocalLlmManager.close", reason: String = "explicit_close") {
        isClosed = true
        val activeConv = synchronized(nativeStateLock) { activeConversation }
        if (activeConv != null) {
            invokeCancelProcessSafely(activeConv, source = caller, reason = reason)
        }
        if (engineMutex.tryLock()) {
            try {
                closeInternal(caller = caller, reason = reason)
            } finally {
                engineMutex.unlock()
            }
        } else {
            val conv = synchronized(nativeStateLock) {
                val existing = activeConversation
                activeConversation = null
                existing
            }
            if (conv != null) {
                invokeCancelProcessSafely(conv, source = "$caller.defer", reason = reason)
            }
        }
    }

    private fun closeInternal(caller: String = "LocalLlmManager.closeInternal", reason: String = "unspecified") {
        val convToClose: Conversation?
        val engToClose: Engine?
        val prevModel: String?
        synchronized(nativeStateLock) {
            convToClose = activeConversation
            activeConversation = null
            activeSessionKey = null
            activeSessionUsedTokens = 0
            pendingSessionReset = false
            engToClose = engine
            prevModel = loadedModelPath
            engine = null
            loadedModelPath = null
            loadedWithBackendPref = null
            loadedWithMaxNumTokens = TokenEstimator.MAX_CONTEXT_TOKENS
            thinkingEnabled = false
            lastEngineLoadTimeMs = 0L
            pendingFreshLoad = false
        }
        val sessionId = convToClose?.let { System.identityHashCode(it) }
        runCatching { convToClose?.close() }
        runCatching { engToClose?.close() }
        if (engToClose != null || convToClose != null) {
            val shortName = prevModel?.let { DiagnosticsLogStore.shortenModelId(it) } ?: "none"
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Engine/Session closed: $shortName · caller=$caller · reason=$reason · sessionId=${sessionId ?: "none"}"
            )
        }
    }

    private fun filesMatchFingerprint(source: File, dest: File, totalBytes: Long): Boolean {
        return try {
            val sampleSize = minOf(FINGERPRINT_SAMPLE_BYTES.toLong(), totalBytes).toInt()
            if (sampleSize <= 0) return true
            val srcHead = ByteArray(sampleSize)
            val dstHead = ByteArray(sampleSize)
            java.io.RandomAccessFile(source, "r").use { raf ->
                raf.readFully(srcHead)
                if (totalBytes > sampleSize) {
                    val srcTail = ByteArray(sampleSize)
                    val dstTail = ByteArray(sampleSize)
                    raf.seek(totalBytes - sampleSize)
                    raf.readFully(srcTail)
                    java.io.RandomAccessFile(dest, "r").use { draf ->
                        draf.readFully(dstHead)
                        draf.seek(totalBytes - sampleSize)
                        draf.readFully(dstTail)
                    }
                    return srcHead.contentEquals(dstHead) && srcTail.contentEquals(dstTail)
                }
            }
            java.io.RandomAccessFile(dest, "r").use { draf ->
                draf.readFully(dstHead)
            }
            srcHead.contentEquals(dstHead)
        } catch (_: Exception) {
            false
        }
    }

    private fun uriMatchesFileFingerprint(uri: Uri, dest: File, totalBytes: Long): Boolean {
        return try {
            val sampleSize = minOf(FINGERPRINT_SAMPLE_BYTES.toLong(), totalBytes).toInt()
            if (sampleSize <= 0) return true
            val srcHead = ByteArray(sampleSize)
            val dstHead = ByteArray(sampleSize)
            val readHead = context.contentResolver.openInputStream(uri)?.use { input ->
                var off = 0
                while (off < sampleSize) {
                    val r = input.read(srcHead, off, sampleSize - off)
                    if (r <= 0) break
                    off += r
                }
                off
            } ?: return false
            if (readHead < sampleSize) return false
            java.io.RandomAccessFile(dest, "r").use { draf ->
                draf.readFully(dstHead)
            }
            srcHead.contentEquals(dstHead)
        } catch (_: Exception) {
            false
        }
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return String.format(java.util.Locale.US, "%.2f ГБ (%d байт)", gb, bytes)
    }

    companion object {
        private const val PREFS_NAME = "pamyat_ai_prefs"
        private const val KEY_MODEL_PATH = "saved_model_path"
        private const val KEY_MODEL_NAME = "saved_model_name"
        private const val KEY_BACKEND_PREFERENCE = "saved_backend_preference"
        private const val KEY_MAX_NUM_TOKENS = "saved_max_num_tokens"
        private const val KEY_STREAM_RENDER_MODE = "saved_stream_render_mode"
        private const val MODELS_DIR_NAME = "models"
        private const val CACHE_DIR_NAME = "litertlm_cache"
        private const val LITERTLM_EXTENSION = ".litertlm"
        private const val DEFAULT_MODEL_FILE_NAME = "gemma-4-E4B-it.litertlm"
        private const val COPY_BUFFER_BYTES = 1024 * 1024
        private const val PROGRESS_STEP_BYTES = 16L * 1024L * 1024L
        private const val MIN_FREE_MARGIN_BYTES = 64L * 1024L * 1024L
        private const val FINGERPRINT_SAMPLE_BYTES = 64 * 1024
        private const val DIAG_TAG = "LiteRT-LM"
        private const val BACKEND_CPU = "CPU"
        private const val BACKEND_GPU = "GPU"
        const val STREAM_UI_FLUSH_INTERVAL_MS = StreamingUiBuffer.STREAM_UI_FLUSH_INTERVAL_MS

        private val statusCodeRegex = Regex("""Status\s+Code\s*:?\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val THOUGHT_CHANNEL_KEYS = listOf("thought", "thinking", "reasoning")

        fun resolveEffectiveFlushIntervalMs(
            enableStreamingFlush: Boolean,
            renderMode: StreamRenderMode,
            actualBackend: String
        ): Long? {
            if (!enableStreamingFlush) return null
            if (renderMode == StreamRenderMode.FULL) return null
            return if (renderMode == StreamRenderMode.BALANCED) {
                STREAM_UI_FLUSH_INTERVAL_MS
            } else {
                renderMode.flushIntervalMs
            }
        }

        fun parseStatusCode(message: String): Int? =
            statusCodeRegex.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
