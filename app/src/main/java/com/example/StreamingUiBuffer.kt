package com.example

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Результат лёгкой проверки наличия нативных QNN / LiteRT NPU dispatch библиотек.
 * Используется только для диагностики и чтобы не тратить время на попытки запуска NPU,
 * когда подходящих `.so` в APK / `filesDir/npu_libs` нет.
 */
data class NpuStatusResult(
    val hasLibs: Boolean,
    val foundLibs: List<String>,
    val statusLine: String
)

object NpuLibraryStatus {
    private val NPU_LIB_NAMES = setOf(
        "libLiteRtDispatch_Qualcomm.so",
        "liblitert_npu_dispatch.so",
        "libQnnHtp.so",
        "libQnnSystem.so",
        "libQnnHtpPrepare.so"
    )

    private val HTP_STUB_OR_SKEL_REGEX = Regex(
        """^libQnnHtpV\d+(Stub|Skel)\.so$""",
        RegexOption.IGNORE_CASE
    )

    fun check(context: Context): NpuStatusResult {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val candidateDirs = buildList {
            val nativeDir = context.applicationInfo?.nativeLibraryDir.orEmpty()
            if (nativeDir.isNotBlank()) add(File(nativeDir))
            val appNpuDir = File(context.filesDir, "npu_libs")
            if (appNpuDir.exists() && appNpuDir.isDirectory) add(appNpuDir)
        }
        return evaluate(supportedAbis = abis, searchDirs = candidateDirs)
    }

    fun evaluate(
        supportedAbis: List<String>,
        searchDirs: List<File>
    ): NpuStatusResult {
        if (supportedAbis.none { it.equals("arm64-v8a", ignoreCase = true) }) {
            return NpuStatusResult(
                hasLibs = false,
                foundLibs = emptyList(),
                statusLine = DiagnosticsLogStore.NPU_STATUS_UNAVAILABLE
            )
        }
        val found = linkedSetOf<String>()
        for (dir in searchDirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            val entries = dir.listFiles().orEmpty()
            for (entry in entries) {
                if (!entry.isFile) continue
                val name = entry.name
                if (name in NPU_LIB_NAMES || HTP_STUB_OR_SKEL_REGEX.matches(name)) {
                    found.add(name)
                }
            }
        }
        return if (found.isEmpty()) {
            NpuStatusResult(
                hasLibs = false,
                foundLibs = emptyList(),
                statusLine = DiagnosticsLogStore.NPU_STATUS_UNAVAILABLE
            )
        } else {
            val list = found.toList()
            NpuStatusResult(
                hasLibs = true,
                foundLibs = list,
                statusLine = "NPU: libs found (${list.joinToString(", ")})"
            )
        }
    }
}

/**
 * Снимок сырых накопленных данных стриминга для парсинга и санитизации вне `Dispatchers.Main`.
 */
data class RawStreamSnapshot(
    val rawText: String,
    val channelThought: String,
    val rawLength: Int
)

/**
 * Потокобезопасный буфер накопления токенов с батчингом обновлений UI
 * (по умолчанию не чаще 1 раза в 2000 мс) и счётчиком реальных сбросов `uiFlushCount`.
 */
class StreamingUiBuffer(
    val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val lock = Any()
    private val rawContent = StringBuilder()
    private val channelThought = StringBuilder()
    @Volatile
    private var dirty = false
    private var lastFlushMs = -1L
    private val flushCounter = AtomicInteger(0)

    val uiFlushCount: Int
        get() = flushCounter.get()

    fun hasPendingChanges(): Boolean = dirty

    fun append(rawPiece: String, channelThoughtPiece: String = "") {
        if (rawPiece.isEmpty() && channelThoughtPiece.isEmpty()) return
        synchronized(lock) {
            if (channelThoughtPiece.isNotEmpty()) {
                channelThought.append(channelThoughtPiece)
            }
            if (rawPiece.isNotEmpty()) {
                rawContent.append(rawPiece)
            }
            dirty = true
        }
    }

    fun takeIfDue(force: Boolean = false): RawStreamSnapshot? = synchronized(lock) {
        if (!dirty) return null
        val now = clockMs()
        if (!force && lastFlushMs >= 0L && (now - lastFlushMs) < flushIntervalMs) {
            return null
        }
        lastFlushMs = now
        dirty = false
        RawStreamSnapshot(
            rawText = rawContent.toString(),
            channelThought = channelThought.toString(),
            rawLength = rawContent.length + channelThought.length
        )
    }

    fun markUiFlushed() {
        flushCounter.incrementAndGet()
    }

    fun snapshotFinal(): RawStreamSnapshot = synchronized(lock) {
        RawStreamSnapshot(
            rawText = rawContent.toString(),
            channelThought = channelThought.toString(),
            rawLength = rawContent.length + channelThought.length
        )
    }

    fun totalRawLength(): Int = synchronized(lock) {
        rawContent.length + channelThought.length
    }

    companion object {
        const val STREAM_UI_FLUSH_INTERVAL_MS = 2_000L
        const val DEFAULT_FLUSH_INTERVAL_MS = STREAM_UI_FLUSH_INTERVAL_MS
    }
}
