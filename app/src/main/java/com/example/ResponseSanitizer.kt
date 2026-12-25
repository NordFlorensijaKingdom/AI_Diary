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
        """<\|channel>\s*thought\b([\s\S]*?)<channel\|>|<thought>([\s\S]*?)</thought>|<think>([\s\S]*?)</think>|<｜think｜>([\s\S]*?)<｜/think｜>""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val unclosedThoughtRegex = Regex(
        """(?:<\|channel>\s*thought\b|<thought>|<think>|<｜think｜>)([\s\S]*)$""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val orphanCloseThoughtRegex = Regex(
        """</(?:think|thought)>|<channel\|>|<｜/think｜>""",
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
        "</thought>",
        "<think>",
        "</think>",
        "<｜think｜>",
        "<｜/think｜>",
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

    private val fencedOrInlineCodeRegex = Regex(
        """```[\s\S]*?```|`[^`\r\n]+`"""
    )

    private fun findOrphanCloseOutsideCode(text: String, findLast: Boolean): MatchResult? {
        val codeRanges = if (text.indexOf('`') >= 0) {
            fencedOrInlineCodeRegex.findAll(text).map { it.range }.toList()
        } else {
            emptyList()
        }
        val matches = orphanCloseThoughtRegex.findAll(text).filter { match ->
            codeRanges.none { match.range.first in it }
        }
        return if (findLast) matches.lastOrNull() else matches.firstOrNull()
    }

    private fun stripOrphanCloseOutsideCode(text: String): String {
        if (text.indexOf('<') < 0) return text
        val codeRanges = if (text.indexOf('`') >= 0) {
            fencedOrInlineCodeRegex.findAll(text).map { it.range }.toList()
        } else {
            emptyList()
        }
        return orphanCloseThoughtRegex.replace(text) { match ->
            if (codeRanges.any { match.range.first in it }) match.value else ""
        }
    }

    fun stripThoughtBlocks(rawText: String): String {
        if (rawText.isEmpty() || rawText.indexOf('<') < 0) return rawText
        var remaining = thoughtOpenCloseRegex.replace(rawText, "")
        val lastOrphanClose = findOrphanCloseOutsideCode(remaining, findLast = true)
        if (lastOrphanClose != null) {
            remaining = remaining.substring(lastOrphanClose.range.last + 1)
        }
        val unclosed = unclosedThoughtRegex.find(remaining)
        if (unclosed != null) {
            remaining = remaining.substring(0, unclosed.range.first)
        }
        return remaining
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
            return ParsedAssistantResponse(
                thinkingText = "",
                answerText = sanitizeAnswerBody(rawText, isStreaming)
            )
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

            // Поддержка шаблонов DeepSeek-R1 / Qwen 3.5, которые открывают <think> в промпте:
            // модель возвращает "<размышления>\n</think>\n<финальный ответ>" без открывающего тега.
            // Игнорируем </think> внутри markdown-блоков кода (`...` и ```...```), чтобы не терять ответ.
            val orphanCloseMatch = findOrphanCloseOutsideCode(remaining, findLast = false)
            if (orphanCloseMatch != null) {
                val beforeClose = remaining.substring(0, orphanCloseMatch.range.first).trim()
                if (beforeClose.isNotEmpty()) {
                    thoughts.add(beforeClose)
                }
                remaining = remaining.substring(orphanCloseMatch.range.last + 1)
                // На случай повторного закрывающего тега вне кода
                remaining = stripOrphanCloseOutsideCode(remaining)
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

    private val leakedModelControlTokenRegex = Regex(
        """<｜(?:end[▁_]of[▁_]sentence|begin[▁_]of[▁_]sentence|tool[▁_]calls[▁_]begin|tool[▁_]calls[▁_]end|tool[▁_]call[▁_]begin|tool[▁_]call[▁_]end|Assistant|User|System|think|/think)｜>|""" +
            """<\|turn>\s*(?:model|user|system)?\s*|<turn\|>|""" +
            """<\|(?:eot_id|im_end|im_start|end|assistant|user|system|tool|/tool|sep|pad|start_header_id|end_header_id|begin_of_text|end_of_text|begin_of_sentence|end_of_sentence|endoftext|end_of_turn|start_of_turn|finetune_right_pad_id)\|>|""" +
            """</?(?:eos|bos|pad|s)>""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val leakedThinkingDirectiveRegex = Regex(
        """(?:^\s*/(?:no_think|think)\s*(?:\r?\n|$)|(?:\r?\n|^)\s*/(?:no_think|think)\s*$)""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val leadingRoleEchoRegex = Regex(
        """^\s*(?:(?:[•\-*]\s*)?(?:A|Assistant|Ассистент)\s*:\s*|[•\-*]\s*Ответ\s*:\s*|\(\s*(?:русский|russian|ru)\s*\)\s*:?\s*)+""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val poisonedHistoryEchoMarkers = listOf(
        "точный локальный ассистент",
        "никогда не выводи и не цитируй служебные метки",
        "не выводи метки [память]",
        "расшифрованный текст прикреплённых файлов",
        "• ответ:",
        "• пользователь:",
        "история (справочно):",
        "контекст памяти (служебно"
    )

    /**
     * Очищает сообщение ассистента перед повторной отправкой в историю диалога (`initialMessages`).
     * Если старый ответ содержит эхо системного промпта или сломанного шаблона транскрипта,
     * возвращает пустую строку, чтобы не отравлять следующие ходы модели.
     */
    fun sanitizeAssistantForHistory(rawText: String): String {
        val cleaned = sanitizeAssistantOutput(rawText, isStreaming = false).trim()
        if (cleaned.isEmpty()) return ""
        val lower = cleaned.lowercase()
        if (poisonedHistoryEchoMarkers.any { lower.contains(it) }) {
            return ""
        }
        val lines = cleaned.lines().filter { it.isNotBlank() }
        if (lines.size >= 2 && lines.count { it.trimStart().startsWith("Запрос:", ignoreCase = true) } >= 1 &&
            lines.count { it.trimStart().startsWith("Ответ:", ignoreCase = true) } >= 1
        ) {
            return ""
        }
        return cleaned
    }

    private fun sanitizeAnswerBody(rawText: String, isStreaming: Boolean): String {
        if (rawText.isEmpty()) return ""
        val hasAngle = rawText.indexOf('<') >= 0
        val hasBracket = rawText.indexOf('[') >= 0
        var cleaned = rawText
        if (hasAngle) {
            cleaned = leakedModelControlTokenRegex.replace(cleaned, "")
        }
        if (hasBracket) {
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
        }

        if (cleaned.indexOf('/') >= 0 && (!isStreaming || cleaned.contains('\n'))) {
            cleaned = leakedThinkingDirectiveRegex.replace(cleaned, "")
        }

        val noLeadingBreaks = cleaned.trimStart('\r', '\n', ' ')
        val withoutRoleEcho = if (noLeadingBreaks.length >= 3 && leadingRoleEchoRegex.containsMatchIn(noLeadingBreaks)) {
            val stripped = leadingRoleEchoRegex.replaceFirst(noLeadingBreaks, "")
            if (isStreaming || stripped.isNotBlank()) stripped else noLeadingBreaks
        } else {
            noLeadingBreaks
        }
        return if (isStreaming) withoutRoleEcho else withoutRoleEcho.trimEnd()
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
        """<\s*/?\s*(?:end_of_turn|start_of_turn|eos|bos|s|pad|unk|mask|endoftext)\s*>|<\|turn>\s*(?:model|user|system)?|<turn\|>|<\|[^|\r\n]{1,32}\|>|<｜[^｜\r\n]{1,32}｜>""",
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

/**
 * Легковесный детектор зацикливания и имитации продолжения диалога (`U:` / `A:` / `User:` / `Assistant:`)
 * при потоковой генерации локальными моделями.
 */
object GenerationLoopGuard {

    data class LoopDetectionResult(
        val truncatedRawText: String,
        val reason: String
    )

    // Ловит поддельные реплики пользователя/ассистента с новой строки (например, "\nU: привет", "\nA: ...", "\n• Ответ: ...", "\nЗапрос: ...")
    private val fakeTurnLineRegex = Regex(
        """\r?\n[ \t]*(?:[•\-*][ \t]*)?(?:(U|A)|([Uu]ser|[Aa]ssistant|Пользователь|Ассистент|Запрос|Ответ))[ \t]*:"""
    )

    private val leadingAssistantRoleRegex = Regex(
        """^\s*(?:(?:[•\-*]\s*)?(?:A|Assistant|Ассистент)\s*:|[•\-*]\s*Ответ\s*:)"""
    )

    private val trailingPhraseRepeatRegex = Regex(
        """(.{24,180}?)\s*\1\s*\1$""",
        setOf(RegexOption.DOT_MATCHES_ALL)
    )

    private val normalizeSpaceRegex = Regex("""\s+""")

    private val openThinkTagRegex = Regex("""(?:<\|channel>\s*thought\b|<thought>|<think>|<｜think｜>)""", RegexOption.IGNORE_CASE)
    private val closeThinkTagRegex = Regex("""(?:<channel\|>|</thought>|</think>|<｜/think｜>)""", RegexOption.IGNORE_CASE)

    private val leadingListIndexRegex = Regex("""^\s*(?:\d+[.)]\s*|[-*•]\s+)""")
    private val trailingShortRepeatRegex = Regex(
        """((?:\S[\s,.;:!?-]{0,3}){1,24}?)(?:\s*[,.;:!?-]?\s*\1){3,}$""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private fun normalizeLineForLoopCheck(rawLine: String): String {
        val withoutIndex = leadingListIndexRegex.replaceFirst(rawLine, "")
        return normalizeSpaceRegex.replace(withoutIndex.lowercase(), " ")
            .trimEnd('.', '!', '?', '…', ',', ';', ':')
    }

    private fun detectShortInlineRepeat(rawText: String): LoopDetectionResult? {
        if (rawText.length < 20) return null
        val tailStart = (rawText.length - 320).coerceAtLeast(0)
        val tail = rawText.substring(tailStart)
        val match = trailingShortRepeatRegex.find(tail) ?: return null
        val unit = match.groupValues[1].trim()
        if (unit.length < 2 || unit.none { it.isLetterOrDigit() }) return null
        // Избегаем ложных срабатываний на разделителях вроде "---" или "...."
        val letterOrDigitCount = unit.count { it.isLetterOrDigit() }
        if (letterOrDigitCount < 2) return null
        // Дополнительно проверяем, что сегмент действительно повторяется минимум 4 раза в хвосте совпадения
        val repeatedSlice = match.value.lowercase()
        val unitLower = unit.lowercase()
        val occurrences = unitLower.toRegex(RegexOption.LITERAL).findAll(repeatedSlice).count()
        if (occurrences < 4) return null
        val cutPos = tailStart + match.range.first + match.groupValues[1].length
        val prefix = rawText.substring(0, cutPos).trimEnd()
        if (prefix.isEmpty()) return null
        return LoopDetectionResult(
            truncatedRawText = prefix,
            reason = "short_inline_repeat"
        )
    }

    fun detectLoop(rawText: String, minCharsBeforeCheck: Int = 20): LoopDetectionResult? {
        if (rawText.length < minCharsBeforeCheck) return null

        // Не режем фальшивые реплики внутри незакрытого блока размышлений (<think>...</think>):
        // DeepSeek-R1 и Qwen 3.5 часто пишут черновики "\nОтвет: ..." во время рассуждения.
        val lastOpenIdx = openThinkTagRegex.findAll(rawText).lastOrNull()?.range?.first ?: -1
        val lastCloseMatch = closeThinkTagRegex.findAll(rawText).lastOrNull()
        val lastCloseEnd = lastCloseMatch?.let { it.range.last + 1 } ?: 0
        val insideUnclosedThought = lastOpenIdx >= 0 && lastOpenIdx >= lastCloseEnd
        val answerRegionStart = if (lastCloseEnd > 0 && !insideUnclosedThought) lastCloseEnd else 0

        // 1. Проверка поддельной следующей реплики диалога (U:/A:, • Ответ:, Запрос: и т.п.)
        if (!insideUnclosedThought) {
            val answerRegion = rawText.substring(answerRegionStart)
            val startedWithRoleEcho = leadingAssistantRoleRegex.containsMatchIn(answerRegion)
            for (match in fakeTurnLineRegex.findAll(answerRegion)) {
                val localCutPos = match.range.first
                if (localCutPos < 8) continue
                val token = match.groupValues[1].ifEmpty { match.groupValues[2] }
                val isUserTurn = token == "U" ||
                    token.equals("user", ignoreCase = true) ||
                    token.equals("пользователь", ignoreCase = true) ||
                    token.equals("запрос", ignoreCase = true)
                val beforeText = answerRegion.substring(0, localCutPos).trimEnd()
                if (beforeText.isEmpty()) continue
                val beforeEndsSentence = beforeText.last() in charArrayOf('.', '!', '?', '…')
                if (isUserTurn || startedWithRoleEcho || beforeEndsSentence) {
                    return LoopDetectionResult(
                        truncatedRawText = rawText.substring(0, answerRegionStart + localCutPos).trimEnd(),
                        reason = "fake_turn_$token"
                    )
                }
            }
        }

        // 2. Повторяющаяся строка (включая нумерованные списки с растущим индексом: "1. X", "2. X", "3. X")
        val lineOffsets = mutableListOf<Triple<Int, Int, String>>() // start, end, normalized
        var lineStart = 0
        while (lineStart <= rawText.length) {
            val nl = rawText.indexOf('\n', lineStart)
            val lineEnd = if (nl >= 0) nl else rawText.length
            val rawLine = rawText.substring(lineStart, lineEnd).trim()
            if (rawLine.length >= 6) {
                val normalized = normalizeLineForLoopCheck(rawLine)
                if (normalized.length >= 5) {
                    lineOffsets.add(Triple(lineStart, lineEnd, normalized))
                }
            }
            if (nl < 0) break
            lineStart = nl + 1
        }
        if (lineOffsets.size >= 3) {
            val counts = HashMap<String, Int>()
            val firstSeenCut = HashMap<String, Int>()
            for ((start, _, norm) in lineOffsets) {
                val nextCount = (counts[norm] ?: 0) + 1
                counts[norm] = nextCount
                if (nextCount == 2) {
                    firstSeenCut[norm] = start
                } else if (nextCount >= 3) {
                    val cutPos = firstSeenCut[norm] ?: start
                    val prefix = rawText.substring(0, cutPos).trimEnd()
                    if (prefix.isNotEmpty()) {
                        return LoopDetectionResult(
                            truncatedRawText = prefix,
                            reason = "repeated_line"
                        )
                    }
                }
            }
        }

        // 3. Точный повтор длинной фразы 3 раза подряд в хвосте
        if (rawText.length >= 72) {
            val tailWindowStart = (rawText.length - 600).coerceAtLeast(0)
            val tail = rawText.substring(tailWindowStart)
            val repeatMatch = trailingPhraseRepeatRegex.find(tail)
            if (repeatMatch != null) {
                val firstPhrase = repeatMatch.groupValues[1]
                val cutPos = tailWindowStart + repeatMatch.range.first + firstPhrase.length
                val prefix = rawText.substring(0, cutPos).trimEnd()
                if (prefix.isNotEmpty()) {
                    return LoopDetectionResult(
                        truncatedRawText = prefix,
                        reason = "trailing_phrase_repeat"
                    )
                }
            }
        }

        // 4. Короткие повторы подряд на одной строке (в т.ч. внутри незакрытого <think>: "да да да да", "hmm hmm hmm hmm")
        detectShortInlineRepeat(rawText)?.let { return it }

        return null
    }
}
