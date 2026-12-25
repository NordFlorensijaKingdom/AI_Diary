package com.example

import kotlin.math.ceil

/**
 * Консервативная оценка числа токенов для Gemma / LiteRT-LM с жёстким лимитом контекста 4096 токенов.
 * Сбалансирована под реальную токенизацию кириллицы, таблиц и кода: убирает избыточное дробление
 * файлов (~38 500 символов -> 4–8 чанков), сохраняя запас от `Status Code: 8`.
 */
object TokenEstimator {

    const val MAX_CONTEXT_TOKENS = 4096
    const val DEFAULT_RESERVE_OUTPUT_TOKENS = 768
    const val SAFETY_MARGIN_TOKENS = 256
    const val SIMPLE_MAX_OUTPUT_CAP = 1536
    const val THINKING_MAX_OUTPUT_CAP = 2560
    const val MIN_DYNAMIC_OUTPUT_TOKENS = 256
    const val MAP_RESERVE_OUTPUT_TOKENS = 320
    const val REDUCE_RESERVE_OUTPUT_TOKENS = 448
    const val SAFETY_TEMPLATE_TOKENS = 144
    const val PROMPT_FRAME_OVERHEAD_TOKENS = 16

    /**
     * Этап промпта для более точного учёта служебной разметки (роли, заголовки, обёртка секций).
     */
    enum class PromptStage {
        DIRECT,
        MAP,
        REDUCE,
        FINAL
    }

    const val MIN_CONTEXT_TOKENS = 512
    const val MAX_ALLOWED_CONTEXT_TOKENS = 8192
    const val CONTEXT_TOKENS_STEP = 256
    val CONTEXT_TOKEN_PRESETS: List<Int> = listOf(512, 1024, 2048, 4096, 6144, 8192)
    val MAX_NUM_TOKENS_OPTIONS: List<Int> = listOf(4096, 6144, 8192)

    val maxDirectInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - DEFAULT_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    val maxMapInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - MAP_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    val maxReduceInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - REDUCE_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    /**
     * Нормализует размер контекста в допустимом диапазоне [MIN_CONTEXT_TOKENS]..[MAX_ALLOWED_CONTEXT_TOKENS]
     * с шагом [CONTEXT_TOKENS_STEP] (256). Значения вне диапазона сбрасываются на [MAX_CONTEXT_TOKENS] (4096).
     */
    fun normalizeMaxNumTokens(raw: Int): Int {
        if (raw !in MIN_CONTEXT_TOKENS..MAX_ALLOWED_CONTEXT_TOKENS) {
            return MAX_CONTEXT_TOKENS
        }
        val offset = raw - MIN_CONTEXT_TOKENS
        val roundedSteps = ((offset + (CONTEXT_TOKENS_STEP / 2)) / CONTEXT_TOKENS_STEP)
        return (MIN_CONTEXT_TOKENS + roundedSteps * CONTEXT_TOKENS_STEP)
            .coerceIn(MIN_CONTEXT_TOKENS, MAX_ALLOWED_CONTEXT_TOKENS)
    }

    /**
     * Сдвигает текущее значение контекста на заданное число шагов [CONTEXT_TOKENS_STEP],
     * ограничивая результат диапазоном [MIN_CONTEXT_TOKENS]..[MAX_ALLOWED_CONTEXT_TOKENS].
     */
    fun stepContextTokens(current: Int, deltaSteps: Int): Int {
        val base = normalizeMaxNumTokens(current)
        return (base + deltaSteps * CONTEXT_TOKENS_STEP)
            .coerceIn(MIN_CONTEXT_TOKENS, MAX_ALLOWED_CONTEXT_TOKENS)
    }

    fun frameOverheadTokens(stage: PromptStage): Int = when (stage) {
        PromptStage.DIRECT -> (PROMPT_FRAME_OVERHEAD_TOKENS * 2) + 24 // 56: system + user + chat framing
        PromptStage.MAP -> (PROMPT_FRAME_OVERHEAD_TOKENS * 2) + 16    // 48: compact extractor prompt
        PromptStage.REDUCE -> (PROMPT_FRAME_OVERHEAD_TOKENS * 2) + 16 // 48: batch consolidation prompt
        PromptStage.FINAL -> (PROMPT_FRAME_OVERHEAD_TOKENS * 2) + 32  // 64: memory + skeleton + summary + query
    }

    fun computeDynamicMaxOutputTokens(
        maxNumTokens: Int,
        estInputTokens: Int,
        thinkingEnabled: Boolean,
        safetyMarginTokens: Int = SAFETY_MARGIN_TOKENS
    ): Int {
        val safeSafetyMargin = if (maxNumTokens < 3072) {
            minOf(safetyMarginTokens, (maxNumTokens * 0.12).toInt().coerceAtLeast(64))
        } else {
            safetyMarginTokens
        }
        val minOutputFloor = if (maxNumTokens < 3072) {
            minOf(MIN_DYNAMIC_OUTPUT_TOKENS, (maxNumTokens * 0.15).toInt().coerceAtLeast(96))
        } else {
            MIN_DYNAMIC_OUTPUT_TOKENS
        }
        val remainingBudget = (maxNumTokens - estInputTokens - safeSafetyMargin)
            .coerceAtLeast(minOutputFloor)
        val modeCap = if (thinkingEnabled) THINKING_MAX_OUTPUT_CAP else SIMPLE_MAX_OUTPUT_CAP
        val ctxCap = if (maxNumTokens < 3072) {
            (maxNumTokens * 0.40).toInt().coerceAtLeast(minOutputFloor)
        } else {
            modeCap
        }
        return minOf(modeCap, ctxCap, remainingBudget)
    }

    /**
     * Пропорционально ограничивает резерв под ответ для моделей с малым окном контекста (1024–2048).
     */
    fun effectiveReserveOutputTokens(
        maxNumTokens: Int,
        requestedReserve: Int
    ): Int {
        val safeReserve = requestedReserve.coerceAtLeast(64)
        return if (maxNumTokens < 3072) {
            minOf(safeReserve, (maxNumTokens * 0.30).toInt().coerceAtLeast(160))
        } else {
            safeReserve
        }
    }

    /**
     * Безопасный служебный запас шаблона для данного размера контекста.
     */
    fun effectiveSafetyTemplateTokens(maxNumTokens: Int): Int =
        if (maxNumTokens < 3072) {
            minOf(SAFETY_TEMPLATE_TOKENS, (maxNumTokens * 0.10).toInt().coerceAtLeast(64))
        } else {
            SAFETY_TEMPLATE_TOKENS
        }

    private fun computeInputBudget(
        maxNumTokens: Int,
        reserveOutputTokens: Int
    ): Int {
        val safeReserve = effectiveReserveOutputTokens(maxNumTokens, reserveOutputTokens)
        val safeTemplate = effectiveSafetyTemplateTokens(maxNumTokens)
        val rawBudget = (maxNumTokens - safeReserve - safeTemplate).coerceAtLeast(0)
        val minFloor = if (maxNumTokens < 3072) {
            (maxNumTokens * 0.40).toInt().coerceAtLeast(192)
        } else {
            600
        }
        val hardCeiling = (maxNumTokens - safeTemplate - 64).coerceAtLeast(128)
        return rawBudget.coerceAtLeast(minFloor).coerceAtMost(hardCeiling)
    }

    @JvmOverloads
    fun maxDirectInputTokensFor(
        maxNumTokens: Int,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS
    ): Int = computeInputBudget(maxNumTokens, reserveOutputTokens)

    @JvmOverloads
    fun maxMapInputTokensForReserve(
        reserveOutputTokens: Int,
        maxNumTokens: Int = MAX_CONTEXT_TOKENS
    ): Int = computeInputBudget(maxNumTokens, reserveOutputTokens)

    @JvmOverloads
    fun maxReduceInputTokensFor(
        maxNumTokens: Int,
        reserveOutputTokens: Int = REDUCE_RESERVE_OUTPUT_TOKENS
    ): Int = computeInputBudget(maxNumTokens, reserveOutputTokens)

    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cyrillic = 0
        var asciiLetters = 0
        var digitsAndSymbols = 0
        var newlines = 0
        var spaces = 0
        var otherUnicode = 0

        for (ch in text) {
            when {
                ch == '\n' -> newlines++
                ch.isWhitespace() -> spaces++
                ch in '\u0400'..'\u04FF' || ch in '\u0500'..'\u052F' -> cyrillic++
                ch in 'a'..'z' || ch in 'A'..'Z' -> asciiLetters++
                ch.isDigit() || ch.code in 0x21..0x7E -> digitsAndSymbols++
                else -> otherUnicode++
            }
        }

        val estimated = (cyrillic / 1.78) +
            (asciiLetters / 3.5) +
            (digitsAndSymbols / 2.0) +
            (otherUnicode / 1.35) +
            (newlines * 0.55) +
            (spaces * 0.22)

        return ceil(estimated).toInt().coerceAtLeast(1)
    }

    data class PromptTokenBreakdown(
        val systemPromptChars: Int,
        val estSystemTokens: Int,
        val userContextChars: Int,
        val estUserContextTokens: Int,
        val frameOverheadTokens: Int,
        val estInputTokens: Int
    )

    @JvmOverloads
    fun estimatePromptBreakdown(
        systemInstruction: String,
        userMessage: String,
        stage: PromptStage = PromptStage.DIRECT
    ): PromptTokenBreakdown {
        val sysTokens = if (systemInstruction.isEmpty()) 0 else estimateTokens(systemInstruction)
        val userTokens = if (userMessage.isEmpty()) 0 else estimateTokens(userMessage)
        val frameOverhead = frameOverheadTokens(stage)
        return PromptTokenBreakdown(
            systemPromptChars = systemInstruction.length,
            estSystemTokens = sysTokens,
            userContextChars = userMessage.length,
            estUserContextTokens = userTokens,
            frameOverheadTokens = frameOverhead,
            estInputTokens = sysTokens + userTokens + frameOverhead
        )
    }

    @JvmOverloads
    fun estimatePromptInputTokens(
        systemInstruction: String,
        userMessage: String,
        stage: PromptStage = PromptStage.DIRECT
    ): Int = estimatePromptBreakdown(systemInstruction, userMessage, stage).estInputTokens

    @JvmOverloads
    fun fitsWithinBudget(
        systemInstruction: String,
        userMessage: String,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
        maxNumTokens: Int = MAX_CONTEXT_TOKENS,
        stage: PromptStage = PromptStage.DIRECT
    ): Boolean {
        val budget = maxDirectInputTokensFor(
            maxNumTokens = maxNumTokens,
            reserveOutputTokens = reserveOutputTokens
        )
        return estimatePromptInputTokens(systemInstruction, userMessage, stage) <= budget
    }
}
