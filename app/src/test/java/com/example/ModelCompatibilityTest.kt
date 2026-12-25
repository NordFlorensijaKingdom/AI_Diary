package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelCompatibilityTest {

    @Test
    fun defaultBackendIsCpuEverywhere() {
        assertEquals(LlmBackendPreference.CPU, LlmBackendPreference.fromId(null))
        assertEquals(LlmBackendPreference.CPU, LlmBackendPreference.fromId("invalid"))
        assertEquals(LlmBackendPreference.CPU, ChatUiState().backendPreference)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = LocalLlmManager(context)
        try {
            assertEquals(LlmBackendPreference.CPU, manager.getBackendPreference())
        } finally {
            manager.close(caller = "ModelCompatibilityTest", reason = "test_cleanup")
        }
    }

    @Test
    fun allTargetModelsResolveToCompatibleProfilesAndLadders() {
        val cases = listOf(
            "gemma-4-E4B-it.litertlm" to Triple(ModelFamily.GEMMA4, 8192, SystemPromptProfile.STANDARD),
            "gemma-4-E2B-it.litertlm" to Triple(ModelFamily.GEMMA4, 8192, SystemPromptProfile.STANDARD),
            "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm" to Triple(ModelFamily.PHI4, 4096, SystemPromptProfile.STANDARD),
            "Qwen3.5-9B_mixed_int4_gpu_composite_v0200.litertlm" to Triple(ModelFamily.QWEN35, 8192, SystemPromptProfile.STANDARD),
            "qwen3_8b_mixed_int4.litertlm" to Triple(ModelFamily.QWEN3, 2048, SystemPromptProfile.COMPACT),
            "Qwen3_1.7B.litertlm" to Triple(ModelFamily.QWEN3, 4096, SystemPromptProfile.COMPACT),
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm" to Triple(ModelFamily.QWEN25, 4096, SystemPromptProfile.COMPACT),
            "Qwen3-0.6B.litertlm" to Triple(ModelFamily.QWEN3, 4096, SystemPromptProfile.COMPACT),
            "DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm" to Triple(ModelFamily.DEEPSEEK_R1, 4096, SystemPromptProfile.REASONING_COMPACT),
            "llama3_2_3b_mixed_int4_gpu.litertlm" to Triple(ModelFamily.LLAMA32, 4096, SystemPromptProfile.STANDARD),
            "llama3_2_1b_mixed_int4_gpu.litertlm" to Triple(ModelFamily.LLAMA32, 4096, SystemPromptProfile.COMPACT),
            "SmolLM2-1.7B-Instruct_multi-prefill-seq_q8_ekv1280.litertlm" to Triple(ModelFamily.SMOLLM2, 1280, SystemPromptProfile.COMPACT),
            "SmolLM2-1_7B-Instruct_dynamic_wi8_afp32.litertlm" to Triple(ModelFamily.SMOLLM2, 2048, SystemPromptProfile.COMPACT)
        )

        for ((fileName, expected) in cases) {
            val (family, maxCtx, promptProfile) = expected
            val profile = ModelProfileResolver.resolve(fileName)
            assertEquals("family mismatch for $fileName", family, profile.family)
            assertEquals("maxContextTokens mismatch for $fileName", maxCtx, profile.maxContextTokens)
            assertEquals("promptProfile mismatch for $fileName", promptProfile, profile.promptProfile)

            // ThinkingConfig разрешён строго только для Gemma 4
            assertEquals(
                "supportsThinkingConfig mismatch for $fileName",
                family == ModelFamily.GEMMA4,
                profile.supportsThinkingConfig
            )

            // При пользовательском предпочтении 8192 стартовое окно никогда не превышает потолок модели
            val initial = profile.resolveInitialMaxNumTokens(8192)
            assertTrue("initial=$initial > maxCtx=$maxCtx for $fileName", initial <= maxCtx)

            val ladder = profile.buildFallbackLadder(initial)
            assertTrue("ladder empty for $fileName", ladder.isNotEmpty())
            assertEquals("ladder not descending for $fileName", ladder.sortedDescending(), ladder)
            assertTrue("ladder exceeds maxCtx for $fileName", ladder.all { it <= maxCtx })
        }

        // Проверка точечных флагов для проблемных моделей
        val deepSeek = ModelProfileResolver.resolve("DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm")
        assertTrue(deepSeek.preferInlineSystemPrompt)
        assertTrue(deepSeek.hasInlineThinkTags)

        val qwen35 = ModelProfileResolver.resolve("Qwen3.5-9B_mixed_int4_gpu_composite_v0200.litertlm")
        assertTrue(qwen35.isGpuBuild)
        assertTrue(qwen35.prefersNoThinkDirective)
        assertNull(ModelWeightClassifier.gpuBlockReason("Qwen3.5-9B_mixed_int4_gpu_composite_v0200.litertlm", sizeBytes = 6_000L * 1024L * 1024L))

        val smolEkv1280 = ModelProfileResolver.resolve("SmolLM2-1.7B-Instruct_multi-prefill-seq_q8_ekv1280.litertlm")
        assertEquals(listOf(1280, 1024, 768, 512), smolEkv1280.buildFallbackLadder(smolEkv1280.resolveInitialMaxNumTokens(4096)))

        val qwen3_8b = ModelProfileResolver.resolve("qwen3_8b_mixed_int4.litertlm")
        assertEquals(listOf(2048, 1280, 1024, 768, 512), qwen3_8b.buildFallbackLadder(qwen3_8b.resolveInitialMaxNumTokens(4096)))

        val qwen05b = ModelProfileResolver.resolve("Qwen2.5-0.5B-Instruct_q8.litertlm")
        assertEquals(ModelFamily.QWEN25, qwen05b.family)
        assertEquals(SystemPromptProfile.COMPACT, qwen05b.promptProfile)
        assertEquals(512, qwen05b.resolveInitialMaxNumTokens(512))
        assertEquals(listOf(512), qwen05b.buildFallbackLadder(512))

        val phi4 = ModelProfileResolver.resolve("Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm")
        assertEquals(4096, phi4.resolveInitialMaxNumTokens(8192))

        val llama3b = ModelProfileResolver.resolve("llama3_2_3b_mixed_int4_gpu.litertlm")
        assertTrue(llama3b.isGpuBuild)
        assertFalse(llama3b.supportsThinkingConfig)
    }

    @Test
    fun steppedContextTokensNormalizeAndStepCleanlyFrom512To8192() {
        assertEquals(512, TokenEstimator.normalizeMaxNumTokens(512))
        assertEquals(768, TokenEstimator.normalizeMaxNumTokens(700))
        assertEquals(1024, TokenEstimator.normalizeMaxNumTokens(1024))
        assertEquals(4096, TokenEstimator.normalizeMaxNumTokens(256))
        assertEquals(4096, TokenEstimator.normalizeMaxNumTokens(9000))
        assertEquals(512, TokenEstimator.stepContextTokens(512, -1))
        assertEquals(768, TokenEstimator.stepContextTokens(512, 1))
        assertEquals(7936, TokenEstimator.stepContextTokens(8192, -1))
        assertEquals(8192, TokenEstimator.stepContextTokens(8192, 1))

        for (ctx in listOf(512, 768)) {
            val direct = TokenEstimator.maxDirectInputTokensFor(ctx, TokenEstimator.SIMPLE_MAX_OUTPUT_CAP)
            val reserve = TokenEstimator.effectiveReserveOutputTokens(ctx, TokenEstimator.SIMPLE_MAX_OUTPUT_CAP)
            val margin = TokenEstimator.effectiveSafetyTemplateTokens(ctx)
            assertTrue("ctx=$ctx overflow: direct=$direct reserve=$reserve margin=$margin", direct + reserve + margin <= ctx)
        }
    }

    @Test
    fun modelWeightClassifierParsesUnderscoreDecimalParams() {
        val smol = ModelWeightClassifier.classify(
            path = "/models/SmolLM2-1_7B-Instruct_dynamic_wi8_afp32.litertlm",
            fileName = "SmolLM2-1_7B-Instruct_dynamic_wi8_afp32.litertlm",
            sizeBytes = 1_730L * 1024L * 1024L
        )
        assertNotNull(smol.estimatedParamsB)
        assertEquals(1.7, smol.estimatedParamsB!!, 0.01)
        assertEquals(ModelWeightTier.LIGHT, smol.tier)
    }

    @Test
    fun tokenEstimatorAndBudgetAllocatorStayWithin1280And2048Windows() {
        for (ctx in listOf(1024, 1280, 2048)) {
            val directBudget = TokenEstimator.maxDirectInputTokensFor(ctx, TokenEstimator.SIMPLE_MAX_OUTPUT_CAP)
            val mapBudget = TokenEstimator.maxMapInputTokensForReserve(TokenEstimator.MAP_RESERVE_OUTPUT_TOKENS, ctx)
            val reduceBudget = TokenEstimator.maxReduceInputTokensFor(ctx)
            val templateMargin = TokenEstimator.effectiveSafetyTemplateTokens(ctx)
            val reserve = TokenEstimator.effectiveReserveOutputTokens(ctx, TokenEstimator.SIMPLE_MAX_OUTPUT_CAP)

            assertTrue("directBudget=$directBudget too high for ctx=$ctx", directBudget + templateMargin + 64 <= ctx)
            assertTrue("directBudget + reserve too high for ctx=$ctx", directBudget + reserve + templateMargin <= ctx)
            assertTrue("mapBudget=$mapBudget too high for ctx=$ctx", mapBudget + templateMargin + 64 <= ctx)
            assertTrue("reduceBudget=$reduceBudget too high for ctx=$ctx", reduceBudget + templateMargin + 64 <= ctx)
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val compactSys = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = "2026-12-25 10:00 (пт, UTC+03:00)",
            includeReminderInstructions = true,
            includeDiaryInstructions = true,
            promptProfile = SystemPromptProfile.COMPACT
        )
        val allocated = PromptBudgetAllocator.allocateDirectChat(
            systemInstruction = compactSys,
            memoryText = "Длинная строка памяти. ".repeat(80),
            recentMessages = (1..12).map { i ->
                ChatMessage(
                    id = "m$i",
                    sender = if (i % 2 == 0) Sender.ASSISTANT else Sender.USER,
                    text = "Сообщение номер $i с дополнительным текстом для проверки лимита."
                )
            },
            newUserMessage = "Напомни купить молоко через 15 минут",
            reserveOutputTokens = TokenEstimator.SIMPLE_MAX_OUTPUT_CAP,
            maxNumTokens = 1280
        )
        assertTrue(
            "Allocated estInputTokens=${allocated.estimatedInputTokens} exceeds 1280 window safety limit",
            allocated.estimatedInputTokens <= 1280 - TokenEstimator.effectiveSafetyTemplateTokens(1280)
        )
        assertTrue(allocated.systemInstruction.contains(DiaryStorage.CURRENT_TIME_MARKER))
        assertTrue(allocated.systemInstruction.contains(DiaryStorage.REMINDER_ACTION_MARKER))
    }

    @Test
    fun compactAndReasoningPromptsAreShorterAndPreserveFeatureGating() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val now = "2026-12-25 10:00 (пт, UTC+03:00)"

        val standard = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = now,
            includeReminderInstructions = true,
            includeDiaryInstructions = true,
            promptProfile = SystemPromptProfile.STANDARD
        )
        val compact = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = now,
            includeReminderInstructions = true,
            includeDiaryInstructions = true,
            promptProfile = SystemPromptProfile.COMPACT
        )
        val reasoning = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = now,
            includeReminderInstructions = true,
            includeDiaryInstructions = true,
            promptProfile = SystemPromptProfile.REASONING_COMPACT,
            appendNoThinkHint = true
        )

        assertTrue("COMPACT should be shorter than STANDARD", compact.length < standard.length)
        assertTrue("REASONING_COMPACT should be shorter than STANDARD", reasoning.length < standard.length)
        assertTrue(compact.contains(DiaryStorage.CURRENT_TIME_MARKER))
        assertTrue(compact.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(compact.contains("<reminder_action>"))
        assertTrue(reasoning.contains(DiaryStorage.CURRENT_TIME_MARKER))
        assertTrue(reasoning.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(reasoning.endsWith("/no_think"))

        val compactDisabled = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = now,
            includeReminderInstructions = false,
            includeDiaryInstructions = false,
            promptProfile = SystemPromptProfile.COMPACT
        )
        assertFalse(compactDisabled.contains("[ПАМЯТЬ]"))
        assertFalse(compactDisabled.contains(DiaryStorage.REMINDER_ACTION_MARKER))
        assertTrue(compactDisabled.contains(DiaryStorage.CURRENT_TIME_MARKER))
    }

    @Test
    fun responseSanitizerStripsLeakedControlTokensAcrossAllFamilies() {
        val samples = listOf(
            "Привет, мир!<|eot_id|>" to "Привет, мир!",
            "Ответ готов.<|im_end|><|endoftext|>" to "Ответ готов.",
            "Готово.<|end|>" to "Готово.",
            "<｜Assistant｜>Да, конечно.<｜end▁of▁sentence｜>" to "Да, конечно.",
            "<s>Результат</s>" to "Результат"
        )
        for ((raw, expected) in samples) {
            assertEquals("Failed to sanitize: $raw", expected, ResponseSanitizer.sanitizeAssistantOutput(raw, isStreaming = false))
        }
        // Не ломаем обычное сравнение и русский текст
        assertEquals("a < b и c > d", ResponseSanitizer.sanitizeAssistantOutput("a < b и c > d", isStreaming = false))
        // Убираем эхо-префикс роли модели и метку языка в начале ответа
        assertEquals("Привет! Чем помочь?", ResponseSanitizer.sanitizeAssistantOutput("A: Привет! Чем помочь?", isStreaming = false))
        assertEquals("Привет! Чем помочь?", ResponseSanitizer.sanitizeAssistantOutput("(русский)\nПривет! Чем помочь?", isStreaming = false))
        assertEquals("Привет!", ResponseSanitizer.sanitizeAssistantOutput("(русский)\n• Ответ: Привет!", isStreaming = false))

        // Профиль Llama 3.2 включает штраф за повторы
        val llama = ModelProfileResolver.resolve("llama3_2_3b_mixed_int4_gpu.litertlm")
        assertTrue(llama.repetitionPenalty > 1.05f)
        assertEquals(0.7, llama.recommendedTemperature, 0.001)
    }

    @Test
    fun loopGuardStopsScreenshotFakeTurnDialogueAndRepetitionLoops() {
        val screenshotLoop = """
            A: Привет! Как я могу помочь вам сегодня?
            A: Привет! Как я могу помочь вам сегодня
            U: привет
            U: привет
            A: Привет! Как я могу помочь вам сегодня
        """.trimIndent()
        val detected = GenerationLoopGuard.detectLoop(screenshotLoop)
        assertNotNull("Expected loop guard to catch U:/A: dialogue loop", detected)
        assertEquals(
            "Привет! Как я могу помочь вам сегодня?",
            ResponseSanitizer.sanitizeAssistantOutput(detected!!.truncatedRawText, isStreaming = false)
        )

        val requestEchoLoop = """
            как тебя зовут?
            Ответ: С уважением! Как тебя зовут?
            Запрос: как тебя зовут?
            Ответ: ,
        """.trimIndent()
        val requestDetected = GenerationLoopGuard.detectLoop(requestEchoLoop)
        assertNotNull("Expected loop guard to catch Запрос:/Ответ: echo loop", requestDetected)

        val repeatedLines = """
            Первый пункт ответа.
            Первый пункт ответа.
            Первый пункт ответа.
        """.trimIndent()
        val repLine = GenerationLoopGuard.detectLoop(repeatedLines)
        assertNotNull("Expected loop guard to catch repeated lines", repLine)
        assertEquals("Первый пункт ответа.", repLine!!.truncatedRawText)

        val normalResponse = """
            Вот краткий план:
            1. Подготовить список задач на завтра.
            2. Проверить почту и ответить на важные письма.
            3. Вечером прогуляться 30 минут.
        """.trimIndent()
        assertNull("Normal response must not trigger loop guard", GenerationLoopGuard.detectLoop(normalResponse))

        // Отравленное эхо системного промпта из старого чата НЕ попадает в историю
        val poisonedAssistant = "(русский)\n• Ответ: Я — точный локальный ассистент. Отвечай на русском языке, используй аккуратный Markdown."
        assertEquals("", ResponseSanitizer.sanitizeAssistantForHistory(poisonedAssistant))

        val allocated = PromptBudgetAllocator.allocateDirectChat(
            systemInstruction = "Ты помощник.",
            memoryText = "C01: Пользователь любит зелёный чай.",
            recentMessages = listOf(
                ChatMessage(id = "0", sender = Sender.ASSISTANT, text = "Лишнее приветствие модели"),
                ChatMessage(id = "1", sender = Sender.USER, text = "привет"),
                ChatMessage(id = "2", sender = Sender.ASSISTANT, text = "Привет! Чем помочь?"),
                ChatMessage(id = "3", sender = Sender.USER, text = "как дела?"),
                ChatMessage(id = "4", sender = Sender.ASSISTANT, text = poisonedAssistant)
            ),
            newUserMessage = "как можно тебя называть?",
            maxNumTokens = 2048
        )
        assertEquals("как можно тебя называть?", allocated.currentTurnMessage)
        assertEquals("C01: Пользователь любит зелёный чай.", allocated.memoryContext)
        assertFalse("Prompt must not contain raw 'U: ' transcript prefix", allocated.userMessage.contains("\nU: "))
        assertFalse("Prompt must not contain raw 'A: ' transcript prefix", allocated.userMessage.contains("\nA: "))
        assertFalse("Current turn must not wrap query with 'Запрос: '", allocated.currentTurnMessage.contains("Запрос:"))
        assertFalse("Poisoned echo must be stripped from historyTurns", allocated.historyTurns.any { it.text.contains("точный локальный ассистент") })
        assertTrue("History must start with user turn for chat templates", allocated.historyTurns.first().isUser)
        assertEquals("привет", allocated.historyTurns[0].text)
        assertEquals("Привет! Чем помочь?", allocated.historyTurns[1].text)
    }

    @Test
    fun deepSeekR1DistillQwen7bProfileAndOutputHandling() {
        val modelName = "DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm"
        val profile = ModelProfileResolver.resolve(modelName)
        assertEquals(ModelFamily.DEEPSEEK_R1, profile.family)
        assertEquals(4096, profile.maxContextTokens)
        assertFalse(profile.isGpuBuild)
        assertFalse(profile.isGpuCompositeBuild)
        assertTrue(profile.preferInlineSystemPrompt)
        assertTrue(profile.hasInlineThinkTags)
        assertFalse(profile.prefersNoThinkDirective)
        assertFalse(profile.supportsExtraContextThinkingToggle)

        // Одиночный закрывающий </think> без открывающего тега отделяет рассуждение от финального ответа
        val orphanSplit = ResponseSanitizer.splitThinkingAndAnswer(
            rawText = "Думаю над задачей.\n</think>\nОтвет: 42.",
            isStreaming = false
        )
        assertEquals("Думаю над задачей.", orphanSplit.thinkingText)
        assertEquals("Ответ: 42.", orphanSplit.answerText)

        // Спецтокены DeepSeek удаляются из ответа
        assertEquals(
            "Готово.",
            ResponseSanitizer.sanitizeAssistantOutput(
                "<|begin_of_sentence|><｜think｜>Черновик<｜/think｜>Готово.<|end_of_sentence|>",
                isStreaming = false
            )
        )

        // LoopGuard не обрывает рассуждения по слову "Ответ:" внутри незакрытого или закрытого <think>
        assertNull(
            GenerationLoopGuard.detectLoop("<think>Проверяю...\nОтвет: черновик\n</think>\nИтог: готово.")
        )
        assertNull(
            GenerationLoopGuard.detectLoop("<think>Проверяю...\nОтвет: черновик")
        )
    }

    @Test
    fun qwen35GpuCompositeProfileAndOutputHandling() {
        val modelName = "Qwen3.5-9B_mixed_int4_gpu_composite_v0200.litertlm"
        val profile = ModelProfileResolver.resolve(modelName)
        assertEquals(ModelFamily.QWEN35, profile.family)
        assertEquals(8192, profile.maxContextTokens)
        assertTrue(profile.isGpuBuild)
        assertTrue(profile.isGpuCompositeBuild)
        assertTrue(profile.prefersNoThinkDirective)
        assertTrue(profile.supportsExtraContextThinkingToggle)
        assertNull(
            ModelWeightClassifier.gpuBlockReason(
                path = modelName,
                fileName = modelName,
                sizeBytes = 6_000L * 1024L * 1024L
            )
        )

        // Если шаблон всё-таки оставил одиночный </think> без <think>, в ответ попадает только текст после тега
        val orphanSplit = ResponseSanitizer.splitThinkingAndAnswer(
            rawText = "Краткий внутренний анализ.\n</think>\nПривет! Чем помочь?",
            isStreaming = false
        )
        assertEquals("Краткий внутренний анализ.", orphanSplit.thinkingText)
        assertEquals("Привет! Чем помочь?", orphanSplit.answerText)
    }

    @Test
    fun universalThinkingDetectorCoversKnownUnlistedAndDiscoveredModels() {
        val thinkingModels = listOf(
            "gemma-4-E4B-it.litertlm",
            "gemma-4-E2B-it.litertlm",
            "DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm",
            "Qwen3.5-9B_mixed_int4_gpu_composite_v0200.litertlm",
            "qwen3_8b_mixed_int4.litertlm",
            "Qwen3_1.7B.litertlm",
            "Qwen3-0.6B.litertlm",
            // Модели вне исходного списка
            "QwQ-32B.litertlm",
            "SmolLM3-3B_q4.litertlm",
            "Phi-4-reasoning-plus.litertlm",
            "Llama-3.2-3B-R1-Distill.litertlm",
            "MyCustomModel-Thinking-4B.litertlm",
            "gpt-oss-20b.litertlm",
            "Magistral-Small-2506.litertlm",
            "GLM-Z1-9B.litertlm",
            "Nemotron-Nano-9B.litertlm"
        )
        for (model in thinkingModels) {
            val profile = ModelProfileResolver.resolve(model)
            assertTrue("Expected supportsThinkingToggle=true for $model", profile.supportsThinkingToggle)
            val uiState = ChatUiState(
                modelState = ModelState.Ready(
                    fileName = model,
                    filePath = "/models/$model",
                    fileSizeBytes = 1000L
                )
            )
            assertTrue("Expected supportsThinkingForActiveModel=true for $model", uiState.supportsThinkingForActiveModel)
        }

        val nonThinkingModels = listOf(
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            "llama3_2_3b_mixed_int4_gpu.litertlm",
            "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            "SmolLM2-1.7B-Instruct_multi-prefill-seq_q8_ekv1280.litertlm",
            "unknown_plain_chat_2b.litertlm"
        )
        for (model in nonThinkingModels) {
            val profile = ModelProfileResolver.resolve(model)
            assertFalse("Expected supportsThinkingToggle=false for $model", profile.supportsThinkingToggle)
            val uiState = ChatUiState(
                modelState = ModelState.Ready(
                    fileName = model,
                    filePath = "/models/$model",
                    fileSizeBytes = 1000L
                )
            )
            assertFalse("Expected supportsThinkingForActiveModel=false for $model", uiState.supportsThinkingForActiveModel)
        }

        // Неизвестная модель, у которой размышления обнаружены во время ответа
        val discoveredPath = "/models/mystery_llm_3b.litertlm"
        val discoveredState = ChatUiState(
            modelState = ModelState.Ready("mystery_llm_3b.litertlm", discoveredPath, 1000L),
            discoveredThinkingModelPaths = setOf(discoveredPath)
        )
        assertTrue(discoveredState.supportsThinkingForActiveModel)
        assertTrue(ThinkingModelDetector.outputContainsThinkingTags("текст <think>план</think> ответ"))
        assertTrue(ThinkingModelDetector.outputContainsThinkingTags("текст", channelThought = "план"))
        assertFalse(ThinkingModelDetector.outputContainsThinkingTags("обычный ответ без тегов"))

        // Проверка подсказки прямого ответа без /no_think для reasoning-моделей в обычном режиме
        val context = ApplicationProvider.getApplicationContext<Context>()
        val diaryStorage = DiaryStorage(context)
        val promptDirect = diaryStorage.buildChatSystemInstruction(
            currentDateTimePrompt = "2026-12-25 10:00 (пт, UTC+03:00)",
            promptProfile = SystemPromptProfile.REASONING_COMPACT,
            appendNoThinkHint = false,
            preferDirectAnswerHint = true
        )
        assertTrue(promptDirect.contains("без длинных рассуждений"))
        assertFalse(promptDirect.contains("/no_think"))
    }

    @Test
    fun allEightRequestedModelsHaveMatchedProfilesPromptsAndTagCleanup() {
        val exactEight = listOf(
            "Qwen3-0.6B.litertlm",
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            "Ornith-1.0-9B_mixed_int4.litertlm",
            "Qwen3.5-9B_mixed_int4.litertlm",
            "DeepSeek-R1-Distill-Qwen-7B_q4_block32_ekv4096.litertlm",
            "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            "gemma-4-E2B-it.litertlm",
            "gemma-4-E4B-it.litertlm"
        )
        for (name in exactEight) {
            val profile = ModelProfileResolver.resolve(name)
            assertTrue("ladder empty for $name", profile.buildFallbackLadder(profile.resolveInitialMaxNumTokens(4096)).isNotEmpty())
            assertEquals("supportsThinkingConfig strictly Gemma 4 for $name", profile.family == ModelFamily.GEMMA4, profile.supportsThinkingConfig)
        }

        // Ornith 1.0 9B: отдельный профиль, thinking-поддержка, без /no_think
        val ornith = ModelProfileResolver.resolve("Ornith-1.0-9B_mixed_int4.litertlm")
        assertEquals(ModelFamily.ORNITH, ornith.family)
        assertEquals(4096, ornith.maxContextTokens)
        assertEquals(SystemPromptProfile.REASONING_COMPACT, ornith.promptProfile)
        assertTrue(ornith.supportsThinkingToggle)
        assertTrue(ornith.hasInlineThinkTags)
        assertTrue(ornith.supportsExtraContextThinkingToggle)
        assertFalse(ornith.prefersNoThinkDirective)
        assertEquals(0.6, ornith.recommendedTemperature, 0.001)
        assertEquals(20, ornith.recommendedTopK)
        assertEquals(0.95, ornith.recommendedTopP, 0.001)
        assertTrue(ThinkingModelDetector.supportsThinking("Ornith-1.0-9B_mixed_int4.litertlm"))

        // Qwen3.5-9B_mixed_int4 (без суффикса gpu_composite)
        val qwen35Plain = ModelProfileResolver.resolve("Qwen3.5-9B_mixed_int4.litertlm")
        assertEquals(ModelFamily.QWEN35, qwen35Plain.family)
        assertFalse(qwen35Plain.isGpuBuild)
        assertFalse(qwen35Plain.isGpuCompositeBuild)
        assertTrue(qwen35Plain.supportsThinkingToggle)
        assertTrue(qwen35Plain.supportsExtraContextThinkingToggle)
        assertEquals(0.8, qwen35Plain.recommendedTopP, 0.001)
        assertEquals(0.95, qwen35Plain.thinkingTopP, 0.001)

        // Qwen3-0.6B: компактный промпт и раздельное сэмплирование
        val qwen06 = ModelProfileResolver.resolve("Qwen3-0.6B.litertlm")
        assertEquals(SystemPromptProfile.COMPACT, qwen06.promptProfile)
        assertEquals(0.7, qwen06.recommendedTemperature, 0.001)
        assertEquals(0.8, qwen06.recommendedTopP, 0.001)
        assertEquals(0.6, qwen06.thinkingTemperature, 0.001)
        assertEquals(0.95, qwen06.thinkingTopP, 0.001)
        assertTrue(qwen06.repetitionPenalty >= 1.10f)

        // Черновики <reminder_action> до одиночного </think> и внутри незакрытого <think> не попадают в парсер
        val draftAndReal = """
            Черновик <reminder_action>{"action":"create","datetime":"2026-12-25T10:00","title":"Черновик"}</reminder_action>
            </think>
            Готово! <reminder_action>{"action":"create","datetime":"2026-12-25T11:00","title":"Реальное"}</reminder_action>
        """.trimIndent()
        val extracted = ResponseSanitizer.extractReminderActionDetails(draftAndReal)
        assertEquals(1, extracted.completePayloads.size)
        assertTrue(extracted.completePayloads[0].contains("Реальное"))

        val unclosedDraft = """
            Ответ: ок
            <think>Думаю <reminder_action>{"action":"create","datetime":"2026-12-25T12:00","title":"Мусор"}</reminder_action>
        """.trimIndent()
        assertFalse(ResponseSanitizer.extractReminderActionDetails(unclosedDraft).tagFound)

        // Очистка новых спецтокенов Gemma 4, Phi-4, DeepSeek и эха /no_think
        assertEquals("Привет!", ResponseSanitizer.sanitizeAssistantOutput("<|turn>model\nПривет!<turn|><eos>", isStreaming = false))
        assertEquals("Готово.", ResponseSanitizer.sanitizeAssistantOutput("<|assistant|>Готово.<|tool|><|/tool|><|end|>", isStreaming = false))
        assertEquals("Ответ.", ResponseSanitizer.sanitizeAssistantOutput("<｜begin_of_sentence｜>Ответ.<｜end_of_sentence｜>", isStreaming = false))
        assertEquals("Ок.", ResponseSanitizer.sanitizeAssistantOutput("/no_think\nОк.\n/think", isStreaming = false))
    }
}
