package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

enum class DiagLogLevel(val label: String) {
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR")
}

enum class InferenceRunStatus(val label: String) {
    OK("OK"),
    EMPTY_OUTPUT("EmptyOutput"),
    CANCELLED("Cancelled"),
    ERROR("Error")
}

data class DiagnosticsLogEntry(
    val id: Long,
    val timestampMillis: Long,
    val level: DiagLogLevel,
    val tag: String,
    val message: String,
    val formattedTime: String = ""
)

data class InferenceMetricsRecord(
    val id: Long,
    val timestampMillis: Long,
    val modelId: String,
    val requestedBackend: String,
    val actualBackend: String,
    val isFallback: Boolean,
    val thinkingEnabled: Boolean?,
    val loadTimeMs: Long,
    val ttftMs: Long,
    val totalTimeMs: Long,
    val approxTokensPerSec: Double,
    val rawOutputLength: Int,
    val status: InferenceRunStatus,
    val roleLabel: String = "CHAT_FINAL",
    val systemPromptChars: Int = 0,
    val estSystemTokens: Int = 0,
    val userContextChars: Int = 0,
    val estUserContextTokens: Int = 0,
    val estInputTokens: Int = 0,
    val fallbackReason: String? = null,
    val actualPrimaryBackend: String = actualBackend,
    val npuStatus: String = DiagnosticsLogStore.NPU_STATUS_UNAVAILABLE,
    val uiFlushCount: Int = 0,
    val thoughtChars: Int = 0,
    val answerChars: Int = 0,
    val effectiveMaxOut: Int = 0,
    val stopReason: String = "",
    val maxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val isLoadTimeCached: Boolean = false,
    val requestedMaxNumTokens: Int = maxNumTokens,
    val actualMaxNumTokens: Int = maxNumTokens,
    val contextFallbackReason: String? = null
) {
    fun formatCompactStrip(): String {
        val shortModel = DiagnosticsLogStore.shortenModelId(modelId)
        val backendPart = if (isFallback) "$actualPrimaryBackend (fallback)" else actualPrimaryBackend
        val ttftPart = if (ttftMs > 0L) "TTFT ${DiagnosticsLogStore.formatDurationShort(ttftMs)}" else "TTFT —"
        val speedPart = if (approxTokensPerSec > 0.0) {
            String.format(Locale.US, "%.1f tok/s", approxTokensPerSec)
        } else {
            "— tok/s"
        }
        return if (status == InferenceRunStatus.OK) {
            "$shortModel · $backendPart · $ttftPart · $speedPart"
        } else {
            "$shortModel · $backendPart · $ttftPart · $speedPart · ${status.label}"
        }
    }
}

data class DiagnosticsSnapshot(
    val logs: List<DiagnosticsLogEntry> = emptyList(),
    val lastMetrics: InferenceMetricsRecord? = null,
    val errorCount: Int = 0
)

/**
 * Потокобезопасный кольцевой буфер логов и метрик инференса только в ОЗУ (без записи на диск).
 * Хранит последние 200 записей событий движка и метрики последнего запуска модели.
 */
class DiagnosticsRingBuffer(
    private val maxEntries: Int = MAX_LOG_ENTRIES
) {
    private val lock = Any()
    private val buffer = ArrayDeque<DiagnosticsLogEntry>(maxEntries)
    private var nextId = 1L
    private var lastMetrics: InferenceMetricsRecord? = null

    private val _state = MutableStateFlow(DiagnosticsSnapshot())
    val state: StateFlow<DiagnosticsSnapshot> = _state.asStateFlow()

    fun log(
        level: DiagLogLevel,
        tag: String,
        message: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        val cleanTag = tag.trim().ifEmpty { "App" }
        val cleanMsg = message.trim()
        if (cleanMsg.isEmpty()) return
        val formattedTime = DiagnosticsLogStore.formatTimestamp(timestampMillis)
        val snapshot = synchronized(lock) {
            if (buffer.size >= maxEntries) {
                buffer.removeFirst()
            }
            buffer.addLast(
                DiagnosticsLogEntry(
                    id = nextId++,
                    timestampMillis = timestampMillis,
                    level = level,
                    tag = cleanTag,
                    message = cleanMsg,
                    formattedTime = formattedTime
                )
            )
            buildSnapshotLocked()
        }
        _state.value = snapshot
    }

    fun info(tag: String, message: String) = log(DiagLogLevel.INFO, tag, message)

    fun warn(tag: String, message: String) = log(DiagLogLevel.WARN, tag, message)

    fun error(tag: String, message: String) = log(DiagLogLevel.ERROR, tag, message)

    fun recordMetrics(record: InferenceMetricsRecord) {
        val snapshot = synchronized(lock) {
            lastMetrics = record
            buildSnapshotLocked()
        }
        _state.value = snapshot
    }

    fun clear() {
        val snapshot = synchronized(lock) {
            buffer.clear()
            lastMetrics = null
            DiagnosticsSnapshot()
        }
        _state.value = snapshot
    }

    fun formatAllForClipboard(onlyErrors: Boolean = false): String {
        val snapshot = _state.value
        val entries = if (onlyErrors) {
            snapshot.logs.filter { it.level == DiagLogLevel.ERROR }
        } else {
            snapshot.logs
        }
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return buildString {
            appendLine("=== AI Diary Diagnostics ===")
            snapshot.lastMetrics?.let { m ->
                appendLine("Последний запуск:")
                appendLine("  Модель: ${m.modelId} (${m.roleLabel})")
                appendLine(
                    "  actualPrimaryBackend: ${m.actualPrimaryBackend}" +
                        if (m.isFallback) " (fallback, запрошено: ${m.requestedBackend})" else " (запрошено: ${m.requestedBackend})"
                )
                appendLine("  ${m.npuStatus}")
                if (m.isFallback && !m.fallbackReason.isNullOrBlank()) {
                    appendLine("  Причина отката GPU: ${m.fallbackReason}")
                }
                m.thinkingEnabled?.let { appendLine("  Режим Gemma 4: ${if (it) "thinking" else "simple"}") }
                appendLine("  loadTimeMs: ${m.loadTimeMs}${if (m.isLoadTimeCached) " (cached)" else ""}")
                if (m.estInputTokens > 0 || m.systemPromptChars > 0 || m.userContextChars > 0) {
                    appendLine(
                        "  Промпт: sys=${m.systemPromptChars} симв. (~${m.estSystemTokens} т.) | " +
                            "user/ctx=${m.userContextChars} симв. (~${m.estUserContextTokens} т.) | " +
                            "estInput=~${m.estInputTokens} / ${m.actualMaxNumTokens} т."
                    )
                }
                val maxOutLabel = if (m.effectiveMaxOut > 0) m.effectiveMaxOut.toString() else "auto"
                val stopLabel = m.stopReason.ifBlank { "—" }
                appendLine(
                    "  requestedMaxNumTokens: ${m.requestedMaxNumTokens} | actualMaxNumTokens: ${m.actualMaxNumTokens} | " +
                        "effectiveMaxOut: $maxOutLabel | stopReason: $stopLabel"
                )
                if (!m.contextFallbackReason.isNullOrBlank()) {
                    appendLine("  contextFallbackReason: ${m.contextFallbackReason}")
                }
                appendLine(
                    "  thoughtChars: ${m.thoughtChars} | answerChars: ${m.answerChars} | " +
                        "rawOutputLength: ${m.rawOutputLength}"
                )
                appendLine(
                    "  ttftMs: ${m.ttftMs} | totalTimeMs: ${m.totalTimeMs} | " +
                        "tokensPerSec: ${String.format(Locale.US, "%.1f", m.approxTokensPerSec)} | " +
                        "uiFlushCount: ${m.uiFlushCount}"
                )
                appendLine("  Статус: ${m.status.label}")
                appendLine()
            }
            appendLine(
                if (onlyErrors) "Логи (только ошибки: ${entries.size}):"
                else "Логи (${entries.size}/$maxEntries):"
            )
            if (entries.isEmpty()) {
                appendLine("(пусто)")
            } else {
                entries.forEach { entry ->
                    val ts = entry.formattedTime.ifEmpty { fmt.format(Date(entry.timestampMillis)) }
                    appendLine("[$ts] [${entry.level.label}] [${entry.tag}] ${entry.message}")
                }
            }
        }.trimEnd()
    }

    private fun buildSnapshotLocked(): DiagnosticsSnapshot {
        val copy = ArrayList<DiagnosticsLogEntry>(buffer.size)
        var errors = 0
        for (entry in buffer) {
            copy.add(entry)
            if (entry.level == DiagLogLevel.ERROR) errors++
        }
        return DiagnosticsSnapshot(
            logs = copy,
            lastMetrics = lastMetrics,
            errorCount = errors
        )
    }

    companion object {
        const val MAX_LOG_ENTRIES = 200
    }
}

object DiagnosticsLogStore {
    const val MAX_LOG_ENTRIES = DiagnosticsRingBuffer.MAX_LOG_ENTRIES
    const val NPU_STATUS_UNAVAILABLE = "NPU: unavailable (no libs)"

    private val instance = DiagnosticsRingBuffer(MAX_LOG_ENTRIES)
    private val timeFormatLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    val state: StateFlow<DiagnosticsSnapshot>
        get() = instance.state

    fun log(level: DiagLogLevel, tag: String, message: String) =
        instance.log(level, tag, message)

    fun info(tag: String, message: String) = instance.info(tag, message)

    fun warn(tag: String, message: String) = instance.warn(tag, message)

    fun error(tag: String, message: String) = instance.error(tag, message)

    fun recordMetrics(record: InferenceMetricsRecord) = instance.recordMetrics(record)

    fun clear() = instance.clear()

    fun formatAllForClipboard(onlyErrors: Boolean = false): String =
        instance.formatAllForClipboard(onlyErrors)

    suspend fun formatAllForClipboardAsync(onlyErrors: Boolean = false): String =
        withContext(Dispatchers.Default) {
            instance.formatAllForClipboard(onlyErrors)
        }

    fun formatTimestamp(timestampMillis: Long): String =
        timeFormatLocal.get()?.format(Date(timestampMillis))
            ?: SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMillis))

    fun shortenModelId(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
            .removeSuffix(".litertlm")
            .removeSuffix(".LITERTLM")
            .trim()
        return base.ifEmpty { "model" }
    }

    fun formatDurationShort(ms: Long): String {
        if (ms <= 0L) return "0 мс"
        return if (ms >= 1000L) {
            String.format(Locale.US, "%.1fс", ms / 1000.0)
        } else {
            "$ms мс"
        }
    }
}
