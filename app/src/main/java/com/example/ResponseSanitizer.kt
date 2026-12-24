package com.example

/**
 * Очищает сгенерированный моделью текст от случайного эха служебных блоков памяти
 * (`[ПАМЯТЬ]`, `[ПАМЯТЬ #IDX]`, `[Память]`, `[СВОДКА ПО ДОКУМЕНТУ]`),
 * а также очищает сам блок памяти от внутренних машинных тегов перед подачей в финальный промпт.
 */
object ResponseSanitizer {

    private val completeMemoryBlockRegex = Regex(
        """\[/?\s*память[^\]]*][\s\S]*?\[/\s*память\s*]""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val completeDocSummaryBlockRegex = Regex(
        """\[\s*сводка\s+по\s+документу\s*][\s\S]*?\[/\s*сводка\s+по\s+документу\s*]""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val standaloneTagLineRegex = Regex(
        """(?m)^[ \t]*\[/?\s*(?:память[^\]]*|#?idx[^\]]*|сводка\s+по\s+документу|прикрепл[её]нные\s+файлы)\s*][ \t]*\r?\n?""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val inlineMemoryTagRegex = Regex(
        """\[/?\s*память(?:\s+#?idx)?\s*]""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val leadingHeaderWithBulletsRegex = Regex(
        """^\s*\[\s*память[^\]]*]\s*\r?\n(?:[-*•]\s*C\d+[^\r\n]*\r?\n?)+""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val trailingPartialTagRegex = Regex(
        """\[/?\s*памя[^\]]*$""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val internalDiaryMarkerRegex = Regex(
        """\[(?:W:(?:HIGH|MED|LOW)|HIGH|MED|LOW|E:[^\]]+|T:[^\]]*|ARCH)]""",
        setOf(RegexOption.IGNORE_CASE)
    )

    const val UNCLOSED_THOUGHT_NOTICE =
        "⚠️ Генерация прервана до закрытия блока размышлений (превышен лимит токенов или остановка)."
    private const val UNCLOSED_THOUGHT_TAIL_MAX_CHARS = 600

    data class ParsedAssistantResponse(
        val thinkingText: String,
        val answerText: String,
        val hasUnclosedThought: Boolean = false,
        val unclosedFallbackApplied: Boolean = false
    )

    private val thoughtOpenCloseRegex = Regex(
        """<\|channel>\s*thought\b([\s\S]*?)<channel\|>|<thought>([\s\S]*?)</thought>|<think>([\s\S]*?)</think>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val unclosedThoughtRegex = Regex(
        """(?:<\|channel>\s*thought\b|<thought>|<think>)([\s\S]*)$""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val reminderActionTagDetectRegex = Regex(
        """<\s*reminder[_\s-]?action\b""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val reminderActionCompleteRegex = Regex(
        """<\s*reminder[_\s-]?action\b[^>]*>(.*?)<\s*/\s*reminder[_\s-]?action\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val reminderActionUnclosedRegex = Regex(
        """<\s*reminder[_\s-]?action\b.*$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val reminderActionUnclosedBodyRegex = Regex(
        """<\s*reminder[_\s-]?action\b[^>]*>(.+)$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val partialThoughtTagPrefixes = listOf(
        "<|channel>thought",
        "<|channel>",
        "<thought>",
        "<think>",
        "<reminder_action>",
        "</reminder_action>"
    )

    data class ReminderActionExtraction(
        val tagFound: Boolean = false,
        val completePayloads: List<String> = emptyList(),
        val unclosedPayloads: List<String> = emptyList(),
        val hadUnclosedTag: Boolean = false
    ) {
        val allPayloads: List<String>
            get() = completePayloads + unclosedPayloads
    }

    fun stripThoughtBlocks(rawText: String): String {
        if (rawText.isEmpty() || rawText.indexOf('<') < 0) return rawText
        return thoughtOpenCloseRegex.replace(rawText, "")
    }

    fun hasReminderActionTag(rawText: String): Boolean {
        if (rawText.isEmpty() || rawText.indexOf('<') < 0) return false
        return reminderActionTagDetectRegex.containsMatchIn(rawText)
    }

    /**
     * Разделяет полные и незакрытые теги `<reminder_action>...</reminder_action>` (включая пробелы/переносы внутри тега).
     * Черновики внутри `<thought>...</thought>` игнорируются.
     */
    fun extractReminderActionDetails(rawText: String): ReminderActionExtraction {
        if (!hasReminderActionTag(rawText)) return ReminderActionExtraction()
        val withoutThoughts = stripThoughtBlocks(rawText)
        if (!hasReminderActionTag(withoutThoughts)) {
            return ReminderActionExtraction(tagFound = false)
        }
        val complete = mutableListOf<String>()
        val remainder = reminderActionCompleteRegex.replace(withoutThoughts) { match ->
            val body = match.groupValues[1].trim()
            if (body.isNotEmpty()) {
                complete.add(body)
            }
            ""
        }
        val hadUnclosed = reminderActionTagDetectRegex.containsMatchIn(remainder)
        val unclosed = mutableListOf<String>()
        if (hadUnclosed) {
            val unclosedBody = reminderActionUnclosedBodyRegex.find(remainder)?.groupValues?.get(1)?.trim()
            if (!unclosedBody.isNullOrEmpty()) {
                unclosed.add(unclosedBody)
            }
        }
        return ReminderActionExtraction(
            tagFound = true,
            completePayloads = complete,
            unclosedPayloads = unclosed,
            hadUnclosedTag = hadUnclosed
        )
    }

    /**
     * Извлекает JSON-тела из полных блоков `<reminder_action>...</reminder_action>`,
     * а при обрыве генерации до закрывающего тега — также из незакрытого хвоста `<reminder_action>{...}`.
     * Черновики внутри `<thought>...</thought>` игнорируются.
     * Вызывается строго один раз ПОСЛЕ завершения генерации (не на каждом тике стриминга).
     */
    fun extractReminderActionPayloads(rawText: String): List<String> =
        extractReminderActionDetails(rawText).allPayloads

    fun splitThinkingAndAnswer(rawText: String, isStreaming: Boolean): ParsedAssistantResponse {
        if (rawText.isEmpty()) return ParsedAssistantResponse("", "")
        val hasAngle = rawText.indexOf('<') >= 0
        val hasBracket = rawText.indexOf('[') >= 0
        if (!hasAngle && !hasBracket) {
            val noLeadingBreaks = rawText.trimStart('\r', '\n', ' ')
            val finalAnswer = if (isStreaming) noLeadingBreaks else noLeadingBreaks.trimEnd()
            return ParsedAssistantResponse(thinkingText = "", answerText = finalAnswer)
        }
        val thoughts = mutableListOf<String>()
        var hasUnclosedThought = false
        var remaining = rawText
        if (hasAngle) {
            // Полностью скрываем служебные теги действий календаря <reminder_action>...</reminder_action>
            if (hasReminderActionTag(remaining)) {
                remaining = reminderActionCompleteRegex.replace(remaining, "")
                remaining = reminderActionUnclosedRegex.replace(remaining, "")
            }

            remaining = thoughtOpenCloseRegex.replace(remaining) { match ->
                val captured = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty().trim()
                if (captured.isNotEmpty()) {
                    thoughts.add(captured)
                }
                ""
            }

            val unclosedMatch = unclosedThoughtRegex.find(remaining)
            if (unclosedMatch != null) {
                hasUnclosedThought = true
                val captured = unclosedMatch.groupValues[1].trim()
                if (captured.isNotEmpty()) {
                    thoughts.add(captured)
                }
                remaining = remaining.substring(0, unclosedMatch.range.first)
            } else if (isStreaming) {
                val trimmedTailStart = remaining.lastIndexOf('<')
                if (trimmedTailStart >= 0) {
                    val tail = remaining.substring(trimmedTailStart).lowercase()
                    if (tail.length < 22 && partialThoughtTagPrefixes.any { it.startsWith(tail) }) {
                        remaining = remaining.substring(0, trimmedTailStart)
                    }
                }
            }
        }

        val cleanAnswer = sanitizeAnswerBody(remaining, isStreaming)
        val combinedThoughts = thoughts.joinToString("\n\n").let {
            if (isStreaming) it.trimStart() else it.trim()
        }
        val shouldApplyUnclosedFallback = !isStreaming && hasUnclosedThought && cleanAnswer.isBlank()
        val finalAnswer = if (shouldApplyUnclosedFallback) {
            buildUnclosedThoughtFallbackAnswer(combinedThoughts)
        } else {
            cleanAnswer
        }
        return ParsedAssistantResponse(
            thinkingText = combinedThoughts,
            answerText = finalAnswer,
            hasUnclosedThought = hasUnclosedThought,
            unclosedFallbackApplied = shouldApplyUnclosedFallback
        )
    }

    private fun buildUnclosedThoughtFallbackAnswer(combinedThoughts: String): String {
        if (combinedThoughts.isBlank()) return UNCLOSED_THOUGHT_NOTICE
        val tail = if (combinedThoughts.length > UNCLOSED_THOUGHT_TAIL_MAX_CHARS) {
            "…${combinedThoughts.takeLast(UNCLOSED_THOUGHT_TAIL_MAX_CHARS).trimStart()}"
        } else {
            combinedThoughts
        }
        return "$UNCLOSED_THOUGHT_NOTICE\n\nДоступный фрагмент размышлений:\n$tail"
    }

    fun sanitizeAssistantOutput(rawText: String, isStreaming: Boolean): String {
        if (rawText.isEmpty()) return ""
        return splitThinkingAndAnswer(rawText, isStreaming).answerText
    }

    private fun sanitizeAnswerBody(rawText: String, isStreaming: Boolean): String {
        if (rawText.isEmpty()) return ""
        if (rawText.indexOf('[') < 0) {
            val noLeadingBreaks = rawText.trimStart('\r', '\n', ' ')
            return if (isStreaming) noLeadingBreaks else noLeadingBreaks.trimEnd()
        }
        var cleaned = rawText
        cleaned = completeMemoryBlockRegex.replace(cleaned, "")
        cleaned = completeDocSummaryBlockRegex.replace(cleaned, "")
        cleaned = leadingHeaderWithBulletsRegex.replace(cleaned, "")
        cleaned = standaloneTagLineRegex.replace(cleaned, "")
        cleaned = inlineMemoryTagRegex.replace(cleaned, "")

        if (isStreaming) {
            // Пока тег [ПАМЯТЬ...] до конца не закрылся при стриминге, скрываем незавершённый префикс/хвост
            val trimmedStart = cleaned.trimStart()
            if (trimmedStart.startsWith("[пам", ignoreCase = true) ||
                trimmedStart.startsWith("[/пам", ignoreCase = true)
            ) {
                val closeIdx = trimmedStart.indexOf(']')
                if (closeIdx < 0) return ""
            }
            cleaned = trailingPartialTagRegex.replace(cleaned, "")
        }

        val noLeadingBreaks = cleaned.trimStart('\r', '\n', ' ')
        return if (isStreaming) noLeadingBreaks else noLeadingBreaks.trimEnd()
    }

    fun sanitizeMemoryForPrompt(rawMemory: String): String {
        if (rawMemory.isBlank()) return ""
        return rawMemory.lines()
            .asSequence()
            .map { line ->
                val trimmed = line.trim()
                if (trimmed.equals("[ПАМЯТЬ]", ignoreCase = true) ||
                    trimmed.equals("[/ПАМЯТЬ]", ignoreCase = true) ||
                    trimmed.equals("[ПАМЯТЬ #IDX]", ignoreCase = true)
                ) {
                    ""
                } else {
                    internalDiaryMarkerRegex.replace(trimmed, "")
                        .replace(multiWhitespaceRegex, " ")
                        .trim()
                }
            }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private val specialTurnMarkerRegex = Regex(
        """<\s*/?\s*(?:end_of_turn|start_of_turn|eos|bos|s|pad|unk|mask|endoftext)\s*>|<\|[^|\r\n]{1,32}\|>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val zeroWidthControlRegex = Regex("""[\u0000-\u0008\u000B\u000C\u000E-\u001F\u200B-\u200F\u2028-\u202F\uFEFF]""")
    private val multiWhitespaceRegex = Regex("""\s{2,}""")
    private val tableBorderOnlyRegex = Regex("""^[\s|+=\-_*~.:;\\/()\[\]{}#─━│┃┌┐└┘├┤┬┴┼═║╔╗╚╝╠╣╦╩╬·•]+$""")

    /**
     * Нейтрализует внутритекстовые маркеры конца хода / служебные токены Gemma и Qwen
     * внутри фрагментов файлов и кода, чтобы они не вызывали мгновенный EOS при генерации.
     */
    fun sanitizeChunkForLlmInput(rawText: String): String {
        if (rawText.isEmpty()) return ""
        val noControls = zeroWidthControlRegex.replace(rawText, "")
        return specialTurnMarkerRegex.replace(noControls) { match ->
            match.value
                .replace('<', '‹')
                .replace('>', '›')
        }
    }

    /**
     * Подсчитывает количество смысловых символов (буквы и цифры) в очищенном чанке,
     * исключая линии-разделители и рамки таблиц.
     */
    fun countMeaningfulChars(text: String): Int {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return 0
        var count = 0
        for (line in cleaned.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || tableBorderOnlyRegex.matches(t)) continue
            for (ch in t) {
                if (ch.isLetterOrDigit()) count++
            }
        }
        return count
    }

    fun isMeaningfulChunk(text: String, minMeaningfulChars: Int = MIN_MEANINGFUL_CHUNK_CHARS): Boolean {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return false
        return countMeaningfulChars(cleaned) >= minMeaningfulChars
    }

    const val MIN_MEANINGFUL_CHUNK_CHARS = 30
}
