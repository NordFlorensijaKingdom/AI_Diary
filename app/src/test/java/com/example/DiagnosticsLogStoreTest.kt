package com.example

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DiagnosticsLogStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun ringBufferCapsAtMaxEntriesAndEvictsOldest() {
        val ring = DiagnosticsRingBuffer(maxEntries = 200)
        for (i in 1..250) {
            ring.log(
                level = if (i % 10 == 0) DiagLogLevel.ERROR else DiagLogLevel.INFO,
                tag = "LiteRT-LM",
                message = "event-$i",
                timestampMillis = 1_000L + i
            )
        }

        val snapshot = ring.state.value
        assertEquals(200, snapshot.logs.size)
        assertEquals("event-51", snapshot.logs.first().message)
        assertEquals("event-250", snapshot.logs.last().message)
        assertEquals(20, snapshot.errorCount)
    }

    @Test
    fun clearRemovesLogsMetricsAndResetsErrorCount() {
        val ring = DiagnosticsRingBuffer(maxEntries = 200)
        ring.error("LiteRT-LM", "Status Code 13")
        ring.recordMetrics(
            InferenceMetricsRecord(
                id = 1L,
                timestampMillis = 2_000L,
                modelId = "/data/models/gemma-4-12B.litertlm",
                requestedBackend = "GPU",
                actualBackend = "CPU",
                isFallback = true,
                thinkingEnabled = true,
                loadTimeMs = 1500L,
                ttftMs = 4200L,
                totalTimeMs = 8000L,
                approxTokensPerSec = 2.1,
                rawOutputLength = 320,
                status = InferenceRunStatus.OK
            )
        )

        ring.clear()

        val snapshot = ring.state.value
        assertTrue(snapshot.logs.isEmpty())
        assertEquals(0, snapshot.errorCount)
        assertNull(snapshot.lastMetrics)
    }

    @Test
    fun formatCompactStripShowsFallbackAndStatusProperly() {
        val fallbackOk = InferenceMetricsRecord(
            id = 1L,
            timestampMillis = 1L,
            modelId = "/storage/gemma-4-12B.litertlm",
            requestedBackend = "GPU",
            actualBackend = "CPU",
            isFallback = true,
            thinkingEnabled = false,
            loadTimeMs = 0L,
            ttftMs = 4200L,
            totalTimeMs = 6000L,
            approxTokensPerSec = 2.1,
            rawOutputLength = 120,
            status = InferenceRunStatus.OK
        )
        assertEquals(
            "gemma-4-12B · CPU (fallback) · TTFT 4.2с · 2.1 tok/s",
            fallbackOk.formatCompactStrip()
        )

        val emptyOutput = fallbackOk.copy(
            isFallback = false,
            requestedBackend = "CPU",
            ttftMs = 0L,
            approxTokensPerSec = 0.0,
            status = InferenceRunStatus.EMPTY_OUTPUT
        )
        assertEquals(
            "gemma-4-12B · CPU · TTFT — · — tok/s · EmptyOutput",
            emptyOutput.formatCompactStrip()
        )
    }

    @Test
    fun formatAllForClipboardRespectsErrorFilter() {
        val ring = DiagnosticsRingBuffer(maxEntries = 50)
        ring.info("LiteRT-LM", "Engine initialized")
        ring.warn("SafeDocumentRunner", "Retried chunk 2")
        ring.error("LiteRT-LM", "EmptyOutput after retry")
        ring.recordMetrics(
            InferenceMetricsRecord(
                id = 7L,
                timestampMillis = 3_000L,
                modelId = "gemma-4-E4B-it.litertlm",
                requestedBackend = "GPU",
                actualBackend = "CPU",
                isFallback = true,
                thinkingEnabled = true,
                loadTimeMs = 950L,
                ttftMs = 1200L,
                totalTimeMs = 3400L,
                approxTokensPerSec = 5.5,
                rawOutputLength = 250,
                status = InferenceRunStatus.EMPTY_OUTPUT,
                systemPromptChars = 420,
                estSystemTokens = 180,
                userContextChars = 900,
                estUserContextTokens = 390,
                estInputTokens = 626,
                fallbackReason = "OpenCL library not available",
                actualPrimaryBackend = "CPU",
                npuStatus = DiagnosticsLogStore.NPU_STATUS_UNAVAILABLE,
                uiFlushCount = 12,
                thoughtChars = 1450,
                answerChars = 0,
                effectiveMaxOut = 1840,
                stopReason = "max_tokens (unclosed_thought)",
                maxNumTokens = 4096,
                isLoadTimeCached = true,
                requestedMaxNumTokens = 6144,
                actualMaxNumTokens = 4096,
                contextFallbackReason = "GPU init failed при maxNumTokens=6144: OOM — откат на 4096"
            )
        )

        val allText = ring.formatAllForClipboard(onlyErrors = false)
        assertTrue(allText.contains("Engine initialized"))
        assertTrue(allText.contains("Retried chunk 2"))
        assertTrue(allText.contains("EmptyOutput after retry"))
        assertTrue(allText.contains("actualPrimaryBackend: CPU (fallback, запрошено: GPU)"))
        assertTrue(allText.contains("NPU: unavailable (no libs)"))
        assertTrue(allText.contains("loadTimeMs: 950 (cached)"))
        assertTrue(allText.contains("requestedMaxNumTokens: 6144 | actualMaxNumTokens: 4096 | effectiveMaxOut: 1840 | stopReason: max_tokens (unclosed_thought)"))
        assertTrue(allText.contains("contextFallbackReason: GPU init failed при maxNumTokens=6144: OOM — откат на 4096"))
        assertTrue(allText.contains("thoughtChars: 1450 | answerChars: 0 | rawOutputLength: 250"))
        assertTrue(allText.contains("ttftMs: 1200 | totalTimeMs: 3400 | tokensPerSec: 5.5 | uiFlushCount: 12"))
        assertTrue(allText.contains("Причина отката GPU: OpenCL library not available"))
        assertTrue(allText.contains("Режим Gemma 4: thinking"))
        assertTrue(allText.contains("sys=420 симв. (~180 т.)"))
        assertTrue(allText.contains("user/ctx=900 симв. (~390 т.)"))
        assertTrue(allText.contains("estInput=~626 / 4096 т."))

        val errorsOnly = ring.formatAllForClipboard(onlyErrors = true)
        assertFalse(errorsOnly.contains("Engine initialized"))
        assertFalse(errorsOnly.contains("Retried chunk 2"))
        assertTrue(errorsOnly.contains("EmptyOutput after retry"))
        assertTrue(errorsOnly.contains("только ошибки: 1"))
    }

    @Test
    fun shortenModelIdStripsDirectoryAndExtension() {
        assertEquals(
            "gemma-4-E4B-it",
            DiagnosticsLogStore.shortenModelId("/data/user/0/app/files/models/gemma-4-E4B-it.litertlm")
        )
        assertEquals(
            "qwen-2.5",
            DiagnosticsLogStore.shortenModelId("C:\\models\\qwen-2.5.LITERTLM")
        )
        assertEquals("model", DiagnosticsLogStore.shortenModelId("   "))
    }

    @Test
    fun cancelProcessGuardDeduplicatesWithinWindowAndAllowsAfterResetOrTimeout() {
        var nowMs = 1_000L
        val guard = CancelProcessGuard(dedupWindowMs = 350L, clockMs = { nowMs })

        // Первый вызов проходит
        assertTrue(guard.tryAcquire(conversationId = 42))
        // Реентрантный вызов пока выполняется — блокируется
        assertFalse(guard.tryAcquire(conversationId = 42))
        guard.release()

        // Повторный вызов в пределах окна 350 мс — блокируется
        nowMs = 1_200L
        assertFalse(guard.tryAcquire(conversationId = 42))

        // После истечения окна — снова разрешён
        nowMs = 1_360L
        assertTrue(guard.tryAcquire(conversationId = 42))
        guard.release()

        // Другой conversationId не блокируется старым окном
        nowMs = 1_400L
        assertTrue(guard.tryAcquire(conversationId = 99))
        guard.release()

        // reset() немедленно снимает окно дедупликации
        guard.reset()
        assertTrue(guard.tryAcquire(conversationId = 99))
        guard.release()
    }

    @Test
    fun tokenBreakdownMatchesTotalEstimate() {
        val sys = "Ты полезный ассистент с памятью дневника."
        val user = "Короткий вопрос пользователя о проекте."
        val breakdown = TokenEstimator.estimatePromptBreakdown(sys, user)

        assertEquals(sys.length, breakdown.systemPromptChars)
        assertEquals(user.length, breakdown.userContextChars)
        assertTrue(breakdown.estSystemTokens > 0)
        assertTrue(breakdown.estUserContextTokens > 0)
        assertEquals(
            breakdown.estSystemTokens + breakdown.estUserContextTokens + breakdown.frameOverheadTokens,
            breakdown.estInputTokens
        )
        assertEquals(
            TokenEstimator.estimatePromptInputTokens(sys, user),
            breakdown.estInputTokens
        )
    }

    @Test
    fun backendPreferenceFromIdDefaultsToAuto() {
        assertEquals(LlmBackendPreference.GPU, LlmBackendPreference.fromId("gpu"))
        assertEquals(LlmBackendPreference.CPU, LlmBackendPreference.fromId("CPU"))
        assertEquals(LlmBackendPreference.AUTO, LlmBackendPreference.fromId("auto"))
        assertEquals(LlmBackendPreference.AUTO, LlmBackendPreference.fromId("unknown"))
        assertEquals(LlmBackendPreference.AUTO, LlmBackendPreference.fromId(null))
    }

    @Test
    fun streamingUiBufferBatchesAt100msFlushesOnForceAndCountsFlushes() {
        var nowMs = 1_000L
        val buffer = StreamingUiBuffer(flushIntervalMs = 100L, clockMs = { nowMs })

        assertNull(buffer.takeIfDue())
        buffer.append("Привет")
        buffer.append(", ")
        buffer.append("мир")

        val first = buffer.takeIfDue()
        assertNotNull(first)
        assertEquals("Привет, мир", first!!.rawText)
        buffer.markUiFlushed()
        assertEquals(1, buffer.uiFlushCount)

        // Внутри окна 100 мс новые токены не вызывают сброс UI
        nowMs = 1_030L
        buffer.append("!")
        assertNull(buffer.takeIfDue())

        nowMs = 1_099L
        buffer.append(" Как")
        assertNull(buffer.takeIfDue())

        // После 100 мс накопленные токены отдаются одним батчем
        nowMs = 1_100L
        val second = buffer.takeIfDue()
        assertNotNull(second)
        assertEquals("Привет, мир! Как", second!!.rawText)
        buffer.markUiFlushed()
        assertEquals(2, buffer.uiFlushCount)

        // Финальный принудительный сброс работает мгновенно даже внутри окна 100 мс
        nowMs = 1_120L
        buffer.append(" дела?")
        assertNull(buffer.takeIfDue())
        val finalFlush = buffer.takeIfDue(force = true)
        assertNotNull(finalFlush)
        assertEquals("Привет, мир! Как дела?", finalFlush!!.rawText)
        buffer.markUiFlushed()
        assertEquals(3, buffer.uiFlushCount)

        // Повторный вызов без новых данных возвращает null
        assertNull(buffer.takeIfDue(force = true))
    }

    @Test
    fun streamingUiBufferDefaultsToTwoSecondsAndFlushesRemainderOnForce() {
        assertEquals(2_000L, StreamingUiBuffer.STREAM_UI_FLUSH_INTERVAL_MS)
        assertEquals(2_000L, StreamingUiBuffer.DEFAULT_FLUSH_INTERVAL_MS)
        assertEquals(2_000L, LocalLlmManager.STREAM_UI_FLUSH_INTERVAL_MS)

        var nowMs = 10_000L
        val buffer = StreamingUiBuffer(clockMs = { nowMs })
        assertFalse(buffer.hasPendingChanges())

        buffer.append("Часть 1")
        assertTrue(buffer.hasPendingChanges())
        val first = buffer.takeIfDue()
        assertNotNull(first)
        assertEquals("Часть 1", first!!.rawText)
        assertFalse(buffer.hasPendingChanges())

        nowMs = 11_999L
        buffer.append(" · часть 2")
        assertTrue(buffer.hasPendingChanges())
        assertNull(buffer.takeIfDue())

        nowMs = 12_000L
        val second = buffer.takeIfDue()
        assertNotNull(second)
        assertEquals("Часть 1 · часть 2", second!!.rawText)
        assertFalse(buffer.hasPendingChanges())

        nowMs = 12_450L
        buffer.append(" · хвост")
        assertNull(buffer.takeIfDue())
        val forced = buffer.takeIfDue(force = true)
        assertNotNull(forced)
        assertEquals("Часть 1 · часть 2 · хвост", forced!!.rawText)
        assertFalse(buffer.hasPendingChanges())
    }

    @Test
    fun streamRenderModeMapsIntervalsAndBeautifulFlushesImmediately() {
        assertEquals(0L, StreamRenderMode.BEAUTIFUL.flushIntervalMs)
        assertEquals(2_000L, StreamRenderMode.BALANCED.flushIntervalMs)
        assertNull(StreamRenderMode.FULL.flushIntervalMs)

        assertEquals(StreamRenderMode.BEAUTIFUL, StreamRenderMode.fromId("beautiful"))
        assertEquals(StreamRenderMode.BALANCED, StreamRenderMode.fromId("BALANCED"))
        assertEquals(StreamRenderMode.FULL, StreamRenderMode.fromId("full"))
        assertEquals(StreamRenderMode.BALANCED, StreamRenderMode.fromId("unknown"))
        assertEquals(StreamRenderMode.BALANCED, StreamRenderMode.fromId(null))

        val nowMs = 5_000L
        val buffer = StreamingUiBuffer(
            flushIntervalMs = StreamRenderMode.BEAUTIFUL.flushIntervalMs!!,
            clockMs = { nowMs }
        )
        buffer.append("А")
        assertEquals("А", buffer.takeIfDue()?.rawText)
        buffer.append("Б")
        assertEquals("АБ", buffer.takeIfDue()?.rawText)
    }

    @Test
    fun npuLibraryStatusReportsUnavailableWhenMissingAndDetectsLibsWhenPresent() {
        val libDir = tempFolder.newFolder("npu_test_libs")

        val wrongAbi = NpuLibraryStatus.evaluate(
            supportedAbis = listOf("x86_64"),
            searchDirs = listOf(libDir)
        )
        assertFalse(wrongAbi.hasLibs)
        assertEquals("NPU: unavailable (no libs)", wrongAbi.statusLine)

        val emptyArm = NpuLibraryStatus.evaluate(
            supportedAbis = listOf("arm64-v8a"),
            searchDirs = listOf(libDir)
        )
        assertFalse(emptyArm.hasLibs)
        assertEquals("NPU: unavailable (no libs)", emptyArm.statusLine)

        File(libDir, "libQnnHtp.so").writeBytes(byteArrayOf(1))
        val withLib = NpuLibraryStatus.evaluate(
            supportedAbis = listOf("arm64-v8a"),
            searchDirs = listOf(libDir)
        )
        assertTrue(withLib.hasLibs)
        assertTrue(withLib.foundLibs.contains("libQnnHtp.so"))
    }

    @Test
    fun heavyModelsBlockGpuWhileE4bRemainsAllowed() {
        assertTrue(
            ModelWeightClassifier.isGpuBlockedHeavyModel(
                path = "/data/models/gemma-4-12B-it.litertlm",
                sizeBytes = 4_000L * 1024L * 1024L
            )
        )
        assertTrue(
            ModelWeightClassifier.isGpuBlockedHeavyModel(
                path = "/data/models/custom.litertlm",
                sizeBytes = 6_200L * 1024L * 1024L
            )
        )
        assertFalse(
            ModelWeightClassifier.isGpuBlockedHeavyModel(
                path = "/data/models/gemma-4-E4B-it.litertlm",
                sizeBytes = 3_660L * 1024L * 1024L
            )
        )
    }

    @Test
    fun dynamicMaxOutputTokensSeparatesSimpleAndThinkingAndRespectsRemainingBudget() {
        // При свободном бюджете simple ограничивается 1536, thinking — 2560
        assertEquals(
            1536,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 4096,
                estInputTokens = 1000,
                thinkingEnabled = false
            )
        )
        assertEquals(
            2560,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 4096,
                estInputTokens = 1000,
                thinkingEnabled = true
            )
        )
        // При длинном контексте учитывается safetyMarginTokens = 256
        assertEquals(
            1340,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 4096,
                estInputTokens = 2500,
                thinkingEnabled = true
            )
        )
        // Нижняя граница remainingBudget = 256
        assertEquals(
            256,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 4096,
                estInputTokens = 3950,
                thinkingEnabled = true
            )
        )
        // Расширенные контексты 6144 / 8192 дают полный потолок 2560 / 1536 даже на длинном входе
        assertEquals(
            2560,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 6144,
                estInputTokens = 3000,
                thinkingEnabled = true
            )
        )
        assertEquals(
            1536,
            TokenEstimator.computeDynamicMaxOutputTokens(
                maxNumTokens = 8192,
                estInputTokens = 3000,
                thinkingEnabled = false
            )
        )
        assertEquals(4096, TokenEstimator.normalizeMaxNumTokens(5000))
        assertEquals(6144, TokenEstimator.normalizeMaxNumTokens(6144))
        assertEquals(8192, TokenEstimator.normalizeMaxNumTokens(8192))
    }

    @Test
    fun unclosedThoughtTagIsNotSilentlyHiddenOnFinalResponse() {
        val raw = "<thought>Сначала анализирую документ и проверяю все ключевые суммы по кварталам"
        val finalParsed = ResponseSanitizer.splitThinkingAndAnswer(raw, isStreaming = false)

        assertTrue(finalParsed.hasUnclosedThought)
        assertTrue(finalParsed.unclosedFallbackApplied)
        assertTrue(finalParsed.thinkingText.contains("анализирую документ"))
        assertTrue(finalParsed.answerText.isNotBlank())
        assertTrue(finalParsed.answerText.contains(ResponseSanitizer.UNCLOSED_THOUGHT_NOTICE))
        assertTrue(finalParsed.answerText.contains("ключевые суммы"))

        // Во время стриминга маркер обрыва не мигает до завершения ответа
        val streamingParsed = ResponseSanitizer.splitThinkingAndAnswer(raw, isStreaming = true)
        assertTrue(streamingParsed.hasUnclosedThought)
        assertFalse(streamingParsed.unclosedFallbackApplied)
        assertEquals("", streamingParsed.answerText)
    }
}
