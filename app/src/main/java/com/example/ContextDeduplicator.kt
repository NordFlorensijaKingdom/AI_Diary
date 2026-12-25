package com.example

/**
 * Результат локального анти-дубликата контекста памяти относительно хвоста текущего диалога.
 * Работает полностью в Kotlin без дополнительных вызовов LLM.
 */
data class DeduplicationResult(
    val text: String,
    val keptClusterCount: Int,
    val droppedClusterCount: Int,
    val keptLineCount: Int,
    val droppedLineCount: Int,
    val savedEstimatedTokens: Int
)

/**
 * Отдельная реплика нативного многоходового диалога LiteRT-LM (`initialMessages`).
 */
data class ChatTurn(
    val isUser: Boolean,
    val text: String
)

/**
 * Результат распределения жёсткого бюджета токенов для прямого ответа модели.
 */
data class AllocatedPrompt(
    val systemInstruction: String,
    val userMessage: String,
    val includedHistoryCount: Int,
    val droppedHistoryCount: Int,
    val memoryCharsKept: Int,
    val estimatedInputTokens: Int,
    val wasTrimmed: Boolean,
    val historyTurns: List<ChatTurn> = emptyList(),
    val currentTurnMessage: String = userMessage,
    val memoryContext: String = ""
)

/**
 * Анти-дубликат контекста памяти на основе сравнения атомарных строк кластеров с хвостом чата.
 *
 * Правила:
 * - Не удаляет кластер целиком только по совпадению названия или ключевых сущностей.
 * - Отсекает строку только тогда, когда все её смысловые леммы, даты, числа/коды, атрибуты
 *   и ссылки (`links`/`Cxx`) уже присутствуют в последних сообщениях диалога.
 * - Если все факты кластера уже есть в хвосте чата, но у узла остались непокрытые `links`,
 *   оставляет компактный указатель связей, чтобы не терять граф памяти.
 */
object ContextDeduplicator {

    private val clusterHeaderRegex = Regex("""^\[(C\d{1,4})(?:\s*\|[^\]]*)?]\s*(.*)$""", RegexOption.IGNORE_CASE)
    private val clusterLinkRegex = Regex("""\bC\d{1,4}\b""", RegexOption.IGNORE_CASE)
    private val numberOrCodeRegex = Regex("""\b\d+(?:[.,:/_-]\d+)*%?\b""")
    private val internalTagStripRegex = Regex("""\[(?:W:(?:HIGH|MED|LOW)|HIGH|MED|LOW|T(?::[^\]]*)?|prev:[^\]]*)]""", RegexOption.IGNORE_CASE)

    private val stopLemmas = setOf(
        "это", "что", "как", "где", "когда", "или", "для", "про", "при", "без", "над", "под",
        "так", "уже", "еще", "был", "была", "были", "быть", "есть", "нет", "его", "ее", "их",
        "мой", "твой", "наш", "ваш", "все", "всё", "там", "тут", "здесь", "очень", "только",
        "нужн", "надо", "можн", "будет", "этом", "этот", "эта", "эти", "того", "той", "тех",
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "have", "has", "not",
        "факт", "тема", "заметк", "связ", "файл", "чат", "польз", "ассист"
    )

    private data class ParsedClusterBlock(
        val clusterId: String?,
        val headerLine: String,
        val summaryLines: MutableList<String> = mutableListOf(),
        val factLines: MutableList<String> = mutableListOf(),
        val otherLines: MutableList<String> = mutableListOf()
    )

    private class TailCoverageIndex(recentMessages: List<ChatMessage>) {
        val textLower: String
        val lemmas: Set<String>
        val exactSignals: Set<String>
        val numbers: Set<String>
        val clusterIds: Set<String>

        init {
            val tail = recentMessages
                .filter { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }
                .takeLast(DiaryStorage.MAX_CONTEXT_MESSAGES)
            val combined = buildString {
                for (msg in tail) {
                    if (msg.attachmentNames.isNotEmpty()) {
                        append(msg.attachmentNames.joinToString(" "))
                        append(' ')
                    }
                    append(ResponseSanitizer.sanitizeAssistantOutput(msg.text, isStreaming = false))
                    append('\n')
                }
            }
            textLower = combined.lowercase()
            lemmas = extractContentLemmas(combined)
            exactSignals = DiarySearchEngine.extractExactSignals(combined)
                .map { it.lowercase() }
                .toSet()
            numbers = numberOrCodeRegex.findAll(combined)
                .map { it.value.lowercase() }
                .filter { it.length >= 2 || it.endsWith("%") }
                .toSet()
            clusterIds = clusterLinkRegex.findAll(combined)
                .map { it.value.uppercase() }
                .toSet()
        }

        val isEmpty: Boolean
            get() = textLower.isBlank()
    }

    fun deduplicate(
        memoryBlock: String,
        recentMessages: List<ChatMessage>
    ): DeduplicationResult {
        val cleanMemory = ResponseSanitizer.sanitizeMemoryForPrompt(memoryBlock)
        if (cleanMemory.isBlank()) {
            return DeduplicationResult("", 0, 0, 0, 0, 0)
        }
        val originalTokens = TokenEstimator.estimateTokens(cleanMemory)
        val tailIndex = TailCoverageIndex(recentMessages)
        if (tailIndex.isEmpty) {
            val clusters = parseBlocks(cleanMemory)
            val lineCount = clusters.sumOf { it.summaryLines.size + it.factLines.size + it.otherLines.size }
            return DeduplicationResult(
                text = cleanMemory,
                keptClusterCount = clusters.size.coerceAtLeast(1),
                droppedClusterCount = 0,
                keptLineCount = lineCount,
                droppedLineCount = 0,
                savedEstimatedTokens = 0
            )
        }

        val blocks = parseBlocks(cleanMemory)
        val keptBlocksText = mutableListOf<String>()
        var keptClusters = 0
        var droppedClusters = 0
        var keptLines = 0
        var droppedLines = 0

        for (block in blocks) {
            val keptSummary = mutableListOf<String>()
            val keptFacts = mutableListOf<String>()
            val keptOther = mutableListOf<String>()
            val uncoveredLinks = linkedSetOf<String>()

            // Ссылки в заголовке (кроме собственного ID кластера)
            val ownId = block.clusterId?.uppercase()
            clusterLinkRegex.findAll(block.headerLine).forEach { m ->
                val cid = m.value.uppercase()
                if (cid != ownId && cid !in tailIndex.clusterIds) {
                    uncoveredLinks.add(cid)
                }
            }

            fun evaluateLine(line: String, destination: MutableList<String>) {
                val lineLinks = clusterLinkRegex.findAll(line)
                    .map { it.value.uppercase() }
                    .filter { it != ownId }
                    .toSet()
                val missingLinks = lineLinks.filter { it !in tailIndex.clusterIds }
                if (missingLinks.isNotEmpty()) {
                    uncoveredLinks.addAll(missingLinks)
                }

                if (isLineFullyCoveredByTail(line, tailIndex, ownId)) {
                    droppedLines++
                } else {
                    destination.add(line)
                    keptLines++
                }
            }

            for (s in block.summaryLines) evaluateLine(s, keptSummary)
            for (f in block.factLines) evaluateLine(f, keptFacts)
            for (o in block.otherLines) evaluateLine(o, keptOther)

            val hasKeptBody = keptSummary.isNotEmpty() || keptFacts.isNotEmpty() || keptOther.isNotEmpty()
            if (hasKeptBody) {
                val rebuilt = buildString {
                    if (block.headerLine.isNotBlank()) {
                        appendLine(block.headerLine)
                    }
                    if (keptSummary.isNotEmpty()) {
                        appendLine("SUMMARY:")
                        keptSummary.forEach { appendLine("  $it") }
                    }
                    keptFacts.forEach { appendLine(it) }
                    keptOther.forEach { appendLine(it) }
                }.trimEnd()
                keptBlocksText.add(rebuilt)
                keptClusters++
            } else if (block.headerLine.isNotBlank() && uncoveredLinks.isNotEmpty()) {
                // Тело полностью повторено в хвосте чата, но есть непокрытые перекрёстные связи — сохраняем указатель
                val linkHint = uncoveredLinks.take(4).joinToString(",")
                keptBlocksText.add("${block.headerLine} (связи: $linkHint)")
                keptClusters++
                keptLines++
            } else {
                droppedClusters++
            }
        }

        val finalText = keptBlocksText.joinToString("\n\n").trim()
        val finalTokens = if (finalText.isEmpty()) 0 else TokenEstimator.estimateTokens(finalText)
        return DeduplicationResult(
            text = finalText,
            keptClusterCount = keptClusters,
            droppedClusterCount = droppedClusters,
            keptLineCount = keptLines,
            droppedLineCount = droppedLines,
            savedEstimatedTokens = (originalTokens - finalTokens).coerceAtLeast(0)
        )
    }

    private fun parseBlocks(cleanMemory: String): List<ParsedClusterBlock> {
        val result = mutableListOf<ParsedClusterBlock>()
        var current: ParsedClusterBlock? = null
        var inSummary = false

        for (rawLine in cleanMemory.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val headerMatch = clusterHeaderRegex.matchEntire(trimmed)
            if (headerMatch != null) {
                current?.let { result.add(it) }
                current = ParsedClusterBlock(
                    clusterId = headerMatch.groupValues[1].uppercase(),
                    headerLine = trimmed
                )
                inSummary = false
                continue
            }

            if (current == null) {
                current = ParsedClusterBlock(clusterId = null, headerLine = "")
            }

            if (trimmed.equals("SUMMARY:", ignoreCase = true)) {
                inSummary = true
                continue
            }

            if (trimmed.startsWith("- ")) {
                inSummary = false
                current.factLines.add(trimmed)
            } else if (inSummary) {
                current.summaryLines.add(trimmed)
            } else {
                current.otherLines.add(trimmed)
            }
        }
        current?.let { result.add(it) }
        return result
    }

    private fun isLineFullyCoveredByTail(
        line: String,
        tail: TailCoverageIndex,
        ownClusterId: String?
    ): Boolean {
        val normalizedBody = internalTagStripRegex.replace(line, " ")
            .removePrefix("- ")
            .trim()
        if (normalizedBody.isEmpty()) return true

        // 1. Точное вхождение всей строки факта в хвост чата -> однозначный дубликат
        val bodyLow = normalizedBody.lowercase()
        if (bodyLow.length >= 10 && tail.textLower.contains(bodyLow)) {
            return true
        }

        // 2. Любые непокрытые ссылки (кроме собственного ID) -> НЕ отбрасываем
        val hasUncoveredLink = clusterLinkRegex.findAll(normalizedBody)
            .map { it.value.uppercase() }
            .any { it != ownClusterId && it !in tail.clusterIds }
        if (hasUncoveredLink) return false

        // 3. Любые непокрытые даты / коды версий / идентификаторы -> НЕ отбрасываем
        val lineSignals = DiarySearchEngine.extractExactSignals(normalizedBody)
            .map { it.lowercase() }
            .filterNot { it.uppercase() == ownClusterId }
        if (lineSignals.any { it !in tail.exactSignals && !tail.textLower.contains(it) }) {
            return false
        }

        // 4. Любые непокрытые числа (суммы, лимиты, сроки, проценты) -> НЕ отбрасываем
        val lineNumbers = numberOrCodeRegex.findAll(normalizedBody)
            .map { it.value.lowercase() }
            .filter { it.length >= 2 || it.endsWith("%") }
        if (lineNumbers.any { it !in tail.numbers && !tail.textLower.contains(it) }) {
            return false
        }

        // 5. Для формата "[сущность | атрибут: значение | ...]" отдельно проверяем значение атрибута
        if (normalizedBody.contains(":")) {
            val valueSegments = normalizedBody.split('|')
                .filter { it.contains(":") && !it.trim().startsWith("связи:", ignoreCase = true) }
                .map { it.substringAfter(":").trim(' ', '[', ']') }
                .filter { it.length >= 2 }
            for (valSeg in valueSegments) {
                val valLemmas = extractContentLemmas(valSeg)
                val valCovered = valLemmas.isEmpty() || valLemmas.all { l ->
                    l in tail.lemmas || (l.length >= 4 && tail.lemmas.any { tl -> tl.startsWith(l) || (tl.length >= 4 && l.startsWith(tl)) })
                }
                if (!valCovered) return false
            }
        }

        // 6. Проверяем покрытие всех смысловых лемм строки
        val lineLemmas = extractContentLemmas(normalizedBody)
        if (lineLemmas.isEmpty()) return false

        val coveredCount = lineLemmas.count { l ->
            l in tail.lemmas || (l.length >= 4 && tail.lemmas.any { tl -> tl.startsWith(l) || (tl.length >= 4 && l.startsWith(tl)) })
        }
        return coveredCount == lineLemmas.size
    }

    private fun extractContentLemmas(text: String): Set<String> {
        return DiarySearchEngine.extractNormalizedTokens(text)
            .filter { it.length >= 3 && it !in stopLemmas }
            .toSet()
    }
}

/**
 * Единый распределитель жёсткого бюджета 4096 токенов (защита от `Status Code: 8`).
 * Порядок приоритетов:
 * 1) Системный промпт (ограничен безопасным потолком).
 * 2) Текущий запрос пользователя (сохраняется максимально целиком).
 * 3) Дедуплицированный индекс/дополнения из дневника памяти.
 * 4) Хвост текущего чата (новые сообщения приоритетнее, старые отбрасываются первыми).
 * 5) Резерв под ответ + служебный шаблон LiteRT-LM (жёстко ниже 4096).
 */
object PromptBudgetAllocator {

    private const val MAX_SYSTEM_PROMPT_TOKENS = 420
    private const val MIN_MEMORY_TOKENS_RESERVE = 120
    private const val HISTORY_HEADER = "Предыдущие сообщения:\n"
    private const val MEMORY_HEADER = "Факты из памяти:\n"

    /**
     * Нормализует список реплик под нативный chat template (`user -> model -> user`):
     * удаляет пустые реплики, склеивает подряд идущие сообщения одной роли и отбрасывает
     * ведущую реплику модели (многие шаблоны Llama/Qwen/Phi требуют начинать с user).
     */
    fun normalizeTurns(rawTurns: List<ChatTurn>): List<ChatTurn> {
        val merged = mutableListOf<ChatTurn>()
        for (turn in rawTurns) {
            val clean = turn.text.trim()
            if (clean.isEmpty()) continue
            val last = merged.lastOrNull()
            if (last != null && last.isUser == turn.isUser) {
                merged[merged.lastIndex] = last.copy(text = "${last.text}\n\n$clean")
            } else {
                merged.add(turn.copy(text = clean))
            }
        }
        while (merged.isNotEmpty() && !merged.first().isUser) {
            merged.removeAt(0)
        }
        return merged
    }

    fun allocateDirectChat(
        systemInstruction: String,
        memoryText: String,
        recentMessages: List<ChatMessage>,
        newUserMessage: String,
        reserveOutputTokens: Int = TokenEstimator.DEFAULT_RESERVE_OUTPUT_TOKENS,
        maxMemoryTokens: Int = DiaryStorage.MEMORY_READ_BUDGET_TOKENS,
        maxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS
    ): AllocatedPrompt {
        val maxSysTokens = when {
            maxNumTokens <= 768 -> 120
            maxNumTokens <= 1400 -> 200
            maxNumTokens <= 2400 -> 300
            else -> MAX_SYSTEM_PROMPT_TOKENS
        }
        val totalInputBudget = TokenEstimator.maxDirectInputTokensFor(
            maxNumTokens = maxNumTokens,
            reserveOutputTokens = reserveOutputTokens
        )

        var wasTrimmed = false
        val trimmedRawSystem = systemInstruction.trim()
        val safeSystem = if (TokenEstimator.estimateTokens(trimmedRawSystem) > maxSysTokens) {
            wasTrimmed = true
            val timeIdx = trimmedRawSystem.lastIndexOf(DiaryStorage.CURRENT_TIME_MARKER)
            val reminderIdx = trimmedRawSystem.indexOf(DiaryStorage.REMINDER_ACTION_MARKER)
            val suffixStart = listOf(timeIdx, reminderIdx).filter { it > 0 }.minOrNull() ?: -1
            if (suffixStart > 0) {
                val dynamicSuffix = "\n" + trimmedRawSystem.substring(suffixStart).trim()
                val basePart = trimmedRawSystem.substring(0, suffixStart).trim()
                val suffixTokens = TokenEstimator.estimateTokens(dynamicSuffix)
                val baseBudget = (maxSysTokens - suffixTokens - 4).coerceAtLeast(32)
                trimToTokenBudget(basePart, baseBudget) + dynamicSuffix
            } else {
                trimToTokenBudget(trimmedRawSystem, maxSysTokens)
            }
        } else {
            trimmedRawSystem
        }
        val sysTokens = TokenEstimator.estimateTokens(safeSystem)
        val minUserFloor = when {
            maxNumTokens <= 768 -> 96
            maxNumTokens < 3072 -> 128
            else -> 256
        }
        val userTotalBudget = (totalInputBudget - sysTokens - 24).coerceAtLeast(minUserFloor)

        // 1. Текущий запрос пользователя — максимальный приоритет, БЕЗ служебных префиксов
        val cleanQuery = newUserMessage.trim()
        val queryFloor = when {
            maxNumTokens <= 768 -> 64
            maxNumTokens < 3072 -> 96
            else -> 180
        }
        val queryReserveCap = (userTotalBudget * 0.55).toInt().coerceAtLeast(queryFloor)
        val queryTokensRaw = TokenEstimator.estimateTokens(cleanQuery)
        val safeQuery = if (queryTokensRaw > queryReserveCap) {
            wasTrimmed = true
            trimToTokenBudget(cleanQuery, (queryReserveCap - 12).coerceAtLeast(100))
        } else {
            cleanQuery
        }
        var remaining = (userTotalBudget - TokenEstimator.estimateTokens(safeQuery) - 16).coerceAtLeast(0)

        // 2. Дедуплицированный блок памяти (передаётся в systemInstruction, не загрязняя реплики пользователя)
        val cleanMemory = memoryText.trim()
        val memoryBudget = minOf(maxMemoryTokens, remaining)
        var safeMemory = ""
        if (cleanMemory.isNotEmpty() && memoryBudget >= MIN_MEMORY_TOKENS_RESERVE) {
            val fullMemBlock = "$MEMORY_HEADER$cleanMemory"
            val memTokens = TokenEstimator.estimateTokens(fullMemBlock)
            safeMemory = if (memTokens <= memoryBudget) {
                cleanMemory
            } else {
                wasTrimmed = true
                trimToTokenBudget(cleanMemory, (memoryBudget - TokenEstimator.estimateTokens(MEMORY_HEADER) - 8).coerceAtLeast(64))
            }
            if (safeMemory.isNotEmpty()) {
                val usedByMem = TokenEstimator.estimateTokens("$MEMORY_HEADER$safeMemory")
                remaining = (remaining - usedByMem - 12).coerceAtLeast(0)
            }
        } else if (cleanMemory.isNotEmpty()) {
            wasTrimmed = true
        }

        // 3. Хвост чата — набираем от самых свежих сообщений к более старым, отбрасывая отравленные эхо-ответы
        val validHistory = recentMessages
            .filter { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }
            .takeLast(DiaryStorage.MAX_CONTEXT_MESSAGES)
        val pickedTurns = ArrayDeque<ChatTurn>()
        var droppedHistory = 0
        if (validHistory.isNotEmpty() && remaining >= 48) {
            var historyBudget = (remaining - TokenEstimator.estimateTokens(HISTORY_HEADER) - 8).coerceAtLeast(0)
            for (idx in validHistory.indices.reversed()) {
                val msg = validHistory[idx]
                val cleanBody = if (msg.sender == Sender.ASSISTANT) {
                    ResponseSanitizer.sanitizeAssistantForHistory(msg.text)
                } else {
                    msg.text.trim()
                }
                val filesTag = if (msg.attachmentNames.isNotEmpty()) {
                    "[Файлы: ${msg.attachmentNames.joinToString(", ")}] "
                } else ""
                val turnText = "$filesTag$cleanBody".trim()
                if (turnText.isEmpty()) {
                    droppedHistory++
                    continue
                }
                val lineTokens = TokenEstimator.estimateTokens(turnText) + 12
                if (lineTokens <= historyBudget) {
                    pickedTurns.addFirst(ChatTurn(isUser = msg.sender == Sender.USER, text = turnText))
                    historyBudget -= lineTokens
                } else if (pickedTurns.isEmpty() && historyBudget >= 48) {
                    wasTrimmed = true
                    val clipped = trimToTokenBudget(turnText, (historyBudget - 12).coerceAtLeast(24))
                    if (clipped.isNotBlank()) {
                        pickedTurns.addFirst(ChatTurn(isUser = msg.sender == Sender.USER, text = clipped))
                    }
                    droppedHistory += idx
                    break
                } else {
                    wasTrimmed = true
                    droppedHistory += idx + 1
                    break
                }
            }
        } else {
            droppedHistory = validHistory.size
            if (droppedHistory > 0) wasTrimmed = true
        }

        // Гарантируем чередование user -> model для нативных chat template
        var normalizedTurns = normalizeTurns(pickedTurns.toList())
        val removedByNormalize = (pickedTurns.size - normalizedTurns.size).coerceAtLeast(0)
        if (removedByNormalize > 0) {
            droppedHistory += removedByNormalize
        }

        fun assembleFallback(mem: String, turns: List<ChatTurn>, q: String): String {
            if (mem.isEmpty() && turns.isEmpty()) return q
            return buildString {
                if (mem.isNotEmpty()) {
                    append(MEMORY_HEADER)
                    appendLine(mem)
                    appendLine()
                }
                if (turns.isNotEmpty()) {
                    append(HISTORY_HEADER)
                    turns.forEach { t ->
                        val role = if (t.isUser) "Пользователь" else "Помощник"
                        appendLine("$role: ${t.text}")
                    }
                    appendLine()
                }
                append(q)
            }.trim()
        }

        var finalUserPrompt = assembleFallback(safeMemory, normalizedTurns, safeQuery)
        var finalEst = TokenEstimator.estimatePromptInputTokens(
            safeSystem,
            finalUserPrompt,
            stage = TokenEstimator.PromptStage.DIRECT
        )

        // Финальный защитный проход от погрешности суммирования estimateTokens (строго <= totalInputBudget)
        while (finalEst > totalInputBudget && normalizedTurns.isNotEmpty()) {
            wasTrimmed = true
            normalizedTurns = normalizeTurns(normalizedTurns.drop(1))
            droppedHistory++
            finalUserPrompt = assembleFallback(safeMemory, normalizedTurns, safeQuery)
            finalEst = TokenEstimator.estimatePromptInputTokens(
                safeSystem,
                finalUserPrompt,
                stage = TokenEstimator.PromptStage.DIRECT
            )
        }
        while (finalEst > totalInputBudget && safeMemory.isNotEmpty()) {
            wasTrimmed = true
            var nextLen = (safeMemory.length * 0.78).toInt()
            if (nextLen in 1 until safeMemory.length && Character.isLowSurrogate(safeMemory[nextLen])) {
                nextLen--
            }
            safeMemory = if (nextLen < 80) {
                ""
            } else {
                val slice = safeMemory.take(nextLen)
                slice.substringBeforeLast('\n', slice).trim()
            }
            finalUserPrompt = assembleFallback(safeMemory, normalizedTurns, safeQuery)
            finalEst = TokenEstimator.estimatePromptInputTokens(
                safeSystem,
                finalUserPrompt,
                stage = TokenEstimator.PromptStage.DIRECT
            )
        }

        return AllocatedPrompt(
            systemInstruction = safeSystem,
            userMessage = finalUserPrompt,
            includedHistoryCount = normalizedTurns.size,
            droppedHistoryCount = droppedHistory,
            memoryCharsKept = safeMemory.length,
            estimatedInputTokens = finalEst,
            wasTrimmed = wasTrimmed,
            historyTurns = normalizedTurns,
            currentTurnMessage = safeQuery,
            memoryContext = safeMemory
        )
    }

    fun trimToTokenBudget(text: String, maxTokens: Int): String {
        if (text.isBlank() || maxTokens <= 0) return ""
        if (TokenEstimator.estimateTokens(text) <= maxTokens) return text

        val lines = text.lines()
        val sb = StringBuilder()
        for (line in lines) {
            val cand = if (sb.isEmpty()) line else "$sb\n$line"
            if (TokenEstimator.estimateTokens(cand) <= maxTokens) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
            } else {
                break
            }
        }
        if (sb.isNotEmpty()) return sb.toString().trim()

        // Бинарный поиск по длине префикса, если одна строка не помещается
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (TokenEstimator.estimateTokens(text.substring(0, mid)) <= maxTokens) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        if (lo > 0 && lo < text.length && Character.isLowSurrogate(text[lo])) {
            lo -= 1
        }
        return if (lo > 0) text.substring(0, lo).trimEnd() else ""
    }
}
