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
    const val SIMPLE_MAX_OUTPUT_CAP = 1024
    const val THINKING_MAX_OUTPUT_CAP = 2048
    const val MIN_DYNAMIC_OUTPUT_TOKENS = 256
    const val MAP_RESERVE_OUTPUT_TOKENS = 320
    const val REDUCE_RESERVE_OUTPUT_TOKENS = 448
    const val SAFETY_TEMPLATE_TOKENS = 144
    const val PROMPT_FRAME_OVERHEAD_TOKENS = 16

    val MAX_NUM_TOKENS_OPTIONS: List<Int> = listOf(4096, 6144, 8192)

    val maxDirectInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - DEFAULT_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    val maxMapInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - MAP_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    val maxReduceInputTokens: Int
        get() = MAX_CONTEXT_TOKENS - REDUCE_RESERVE_OUTPUT_TOKENS - SAFETY_TEMPLATE_TOKENS

    fun normalizeMaxNumTokens(raw: Int): Int =
        MAX_NUM_TOKENS_OPTIONS.firstOrNull { it == raw } ?: MAX_CONTEXT_TOKENS

    fun computeDynamicMaxOutputTokens(
        maxNumTokens: Int,
        estInputTokens: Int,
        thinkingEnabled: Boolean,
        safetyMarginTokens: Int = SAFETY_MARGIN_TOKENS
    ): Int {
        val remainingBudget = (maxNumTokens - estInputTokens - safetyMarginTokens)
            .coerceAtLeast(MIN_DYNAMIC_OUTPUT_TOKENS)
        val modeCap = if (thinkingEnabled) THINKING_MAX_OUTPUT_CAP else SIMPLE_MAX_OUTPUT_CAP
        return minOf(modeCap, remainingBudget)
    }

    fun maxDirectInputTokensFor(
        maxNumTokens: Int,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS
    ): Int = (maxNumTokens - reserveOutputTokens - SAFETY_TEMPLATE_TOKENS).coerceAtLeast(600)

    fun maxMapInputTokensForReserve(reserveOutputTokens: Int): Int =
        MAX_CONTEXT_TOKENS - reserveOutputTokens - SAFETY_TEMPLATE_TOKENS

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

    fun estimatePromptBreakdown(
        systemInstruction: String,
        userMessage: String
    ): PromptTokenBreakdown {
        val sysTokens = if (systemInstruction.isEmpty()) 0 else estimateTokens(systemInstruction)
        val userTokens = if (userMessage.isEmpty()) 0 else estimateTokens(userMessage)
        val frameOverhead = (PROMPT_FRAME_OVERHEAD_TOKENS * 2) + 24
        return PromptTokenBreakdown(
            systemPromptChars = systemInstruction.length,
            estSystemTokens = sysTokens,
            userContextChars = userMessage.length,
            estUserContextTokens = userTokens,
            frameOverheadTokens = frameOverhead,
            estInputTokens = sysTokens + userTokens + frameOverhead
        )
    }

    fun estimatePromptInputTokens(systemInstruction: String, userMessage: String): Int =
        estimatePromptBreakdown(systemInstruction, userMessage).estInputTokens

    fun fitsWithinBudget(
        systemInstruction: String,
        userMessage: String,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
        maxNumTokens: Int = MAX_CONTEXT_TOKENS
    ): Boolean {
        val budget = maxNumTokens - reserveOutputTokens - SAFETY_TEMPLATE_TOKENS
        return estimatePromptInputTokens(systemInstruction, userMessage) <= budget
    }
}
