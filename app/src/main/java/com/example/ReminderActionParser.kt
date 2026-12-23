package com.example

import org.json.JSONObject
import java.util.TimeZone

data class ParsedReminderAction(
    val command: ReminderActionCommand? = null,
    val errorReason: String? = null
)

data class ReminderApplyResult(
    val appliedCount: Int = 0,
    val skippedCount: Int = 0,
    val reminderTagFound: Boolean = false,
    val createdOrUpdatedItems: List<ReminderItem> = emptyList(),
    val summaryNotice: String? = null,
    val skipReasons: List<String> = emptyList()
)

/**
 * Безопасный парсер скрытых команд `<reminder_action>{...}</reminder_action>` из финального ответа модели.
 * Поддерживает строгий JSON и fallback-нормализацию (одинарные/типографские кавычки, лишние пробелы,
 * markdown-обёртку, висячие запятые и незакрытый тег). Никогда не выбрасывает исключений.
 */
object ReminderActionParser {

    private const val DIAG_TAG = "ReminderActionParser"
    private const val DEFAULT_RAW_PREVIEW_MAX_CHARS = 240
    private val codeFenceRegex = Regex("""^```(?:json)?\s*|\s*```$""", RegexOption.IGNORE_CASE)
    private val fencedBlockRegex = Regex("""```(?:json)?\s*([\s\S]*?)```""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val trailingCommaRegex = Regex(""",\s*([}\]])""")
    private val singleQuotedTokenRegex = Regex("""'((?:\\.|[^'\\])*)'""")
    private val actionFieldHintRegex = Regex("""["']action["']\s*:\s*["'](?:create|update|delete|add|new|edit|move|reschedule|modify|remove|cancel)["']""", RegexOption.IGNORE_CASE)
    private val datetimeFieldHintRegex = Regex("""["'](?:datetime|date)["']\s*:""", RegexOption.IGNORE_CASE)
    private val controlOrWhitespaceRegex = Regex("""[\u0000-\u001F\r\n\t]+""")
    private val multiSpaceRegex = Regex("""\s{2,}""")
    private val secretRedactRegex = Regex(
        """(?i)(bearer\s+[a-z0-9._\-]{12,}|AIza[0-9A-Za-z\-_]{20,}|sk-[0-9A-Za-z\-_]{16,}|(?:api[_-]?key|token|secret)\s*[:=]\s*["']?[a-z0-9._\-]{12,}["']?)"""
    )

    private data class CandidatePayload(
        val body: String,
        val isUnclosedTag: Boolean
    )

    fun hasActionCandidate(rawResponseText: String): Boolean {
        if (rawResponseText.isEmpty()) return false
        if (ResponseSanitizer.hasReminderActionTag(rawResponseText)) {
            val details = ResponseSanitizer.extractReminderActionDetails(rawResponseText)
            if (details.tagFound) return true
        }
        return extractFallbackJsonCandidates(rawResponseText).isNotEmpty()
    }

    /**
     * Формирует безопасный компактный фрагмент `rawOutput` (до [maxChars] символов) для `[Reminders]`,
     * сохраняя начало и хвост ответа (где обычно находится скрытый блок), без управляющих символов и секретов.
     */
    fun buildRawPreviewForLog(
        rawText: String,
        maxChars: Int = DEFAULT_RAW_PREVIEW_MAX_CHARS
    ): String {
        if (rawText.isEmpty()) return ""
        val sanitized = secretRedactRegex.replace(
            multiSpaceRegex.replace(
                controlOrWhitespaceRegex.replace(rawText, " "),
                " "
            ).trim(),
            "[REDACTED]"
        )
        if (sanitized.length <= maxChars) return sanitized
        val markerReserve = 16
        val side = ((maxChars - markerReserve) / 2).coerceAtLeast(24)
        val omitted = (sanitized.length - side * 2).coerceAtLeast(0)
        return "${sanitized.take(side)} …[+${omitted}ch]… ${sanitized.takeLast(side)}"
    }

    private fun isActionJsonObjectCandidate(text: String): Boolean {
        if (text.indexOf('{') < 0) return false
        return actionFieldHintRegex.containsMatchIn(text) && datetimeFieldHintRegex.containsMatchIn(text)
    }

    internal fun extractFallbackJsonCandidates(rawResponseText: String): List<String> {
        if (rawResponseText.indexOf('{') < 0) return emptyList()
        if (!rawResponseText.contains("action", ignoreCase = true)) return emptyList()
        if (!rawResponseText.contains("datetime", ignoreCase = true) && !rawResponseText.contains("date", ignoreCase = true)) {
            return emptyList()
        }
        val withoutThoughts = ResponseSanitizer.stripThoughtBlocks(rawResponseText)
        val candidates = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        // 1) Сначала ищем fenced-блоки ```json ... ``` / ``` ... ```
        val withoutFences = fencedBlockRegex.replace(withoutThoughts) { match ->
            val block = match.groupValues[1].trim()
            if (isActionJsonObjectCandidate(block)) {
                val objText = extractFirstBalancedJsonObject(block) ?: block
                val key = objText.trim()
                if (key.isNotEmpty() && seen.add(key)) {
                    candidates.add(key)
                }
            }
            ""
        }

        // 2) Затем сканируем оставшийся текст на "голые" JSON-объекты с action + datetime
        if (isActionJsonObjectCandidate(withoutFences)) {
            var idx = 0
            while (idx < withoutFences.length) {
                val start = withoutFences.indexOf('{', idx)
                if (start < 0) break
                val end = findMatchingCloseBrace(withoutFences, start)
                if (end < 0) {
                    val tail = withoutFences.substring(start).trim()
                    if (isActionJsonObjectCandidate(tail) && seen.add(tail)) {
                        candidates.add(tail)
                    }
                    break
                }
                val slice = withoutFences.substring(start, end + 1).trim()
                if (isActionJsonObjectCandidate(slice) && seen.add(slice)) {
                    candidates.add(slice)
                }
                idx = end + 1
            }
        }
        return candidates
    }

    fun parsePayload(rawJson: String, isUnclosedTag: Boolean = false): ParsedReminderAction {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            val code = if (isUnclosedTag) "unclosed_tag" else "bad_json"
            return ParsedReminderAction(errorReason = "$code: Пустой JSON в <reminder_action>")
        }
        val strictObj = runCatching { JSONObject(trimmed) }.getOrNull()
        val fallbackObj = if (strictObj == null) {
            val normalized = normalizeFallbackJson(trimmed)
            runCatching { JSONObject(normalized) }.getOrNull()
        } else {
            null
        }
        val obj = strictObj ?: fallbackObj
            ?: run {
                val code = if (isUnclosedTag) "unclosed_tag" else "bad_json"
                return ParsedReminderAction(errorReason = "$code: Не удалось распарсить JSON в блоке напоминания")
            }

        return try {
            val action = ReminderActionType.fromId(obj.optString("action", ""))
                ?: return ParsedReminderAction(errorReason = "bad_json: Неизвестное действие '${obj.optString("action")}'")

            val id = obj.optString("id", "").trim().ifEmpty { null }
            val matchTitle = obj.optString("matchTitle", "")
                .ifBlank { obj.optString("target", "") }
                .ifBlank { obj.optString("oldTitle", "") }
                .trim()
                .ifEmpty { null }
            val datetimeRaw = obj.optString("datetime", "")
                .ifBlank { obj.optString("date", "") }
                .trim()
                .ifEmpty { null }
            val title = obj.optString("title", "").trim().ifEmpty { null }
            val note = if (obj.has("note") && !obj.isNull("note")) obj.optString("note", "").trim() else null
            val recurrence = if (obj.has("recurrence") && !obj.isNull("recurrence")) {
                RecurrenceRule.fromId(obj.optString("recurrence", "ONCE"))
            } else {
                null
            }
            val intervalValue = if (obj.has("intervalDays") && !obj.isNull("intervalDays")) {
                obj.optInt("intervalDays", 1).coerceAtLeast(1)
            } else if (obj.has("interval") && !obj.isNull("interval")) {
                obj.optInt("interval", 1).coerceAtLeast(1)
            } else {
                null
            }
            val isEnabled = if (obj.has("isEnabled") && !obj.isNull("isEnabled")) {
                obj.optBoolean("isEnabled")
            } else {
                null
            }

            ParsedReminderAction(
                command = ReminderActionCommand(
                    action = action,
                    id = id,
                    matchTitle = matchTitle,
                    datetimeRaw = datetimeRaw,
                    title = title,
                    note = note,
                    recurrence = recurrence,
                    intervalValue = intervalValue,
                    isEnabled = isEnabled
                )
            )
        } catch (e: Exception) {
            ParsedReminderAction(errorReason = "bad_json: Ошибка разбора полей (${e.localizedMessage ?: "invalid json"})")
        }
    }

    internal fun normalizeFallbackJson(raw: String): String {
        var cleaned = raw.trim()
            .replace(codeFenceRegex, "")
            .trim()
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace('\u201E', '"')
            .replace('\u00AB', '"')
            .replace('\u00BB', '"')
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')

        val extracted = extractFirstBalancedJsonObject(cleaned)
        if (extracted != null) {
            cleaned = extracted
        }

        // Если используются одинарные кавычки для ключей/значений — аккуратно переводим в двойные
        if (cleaned.indexOf('\'') >= 0) {
            cleaned = singleQuotedTokenRegex.replace(cleaned) { match ->
                val inner = match.groupValues[1]
                    .replace("\\'", "'")
                    .replace("\"", "\\\"")
                "\"$inner\""
            }
        }
        cleaned = trailingCommaRegex.replace(cleaned, "$1")
        return cleaned.trim()
    }

    private fun findMatchingCloseBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var quoteChar = '\u0000'
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == quoteChar) {
                    inString = false
                }
            } else {
                when (ch) {
                    '"', '\'' -> {
                        inString = true
                        quoteChar = ch
                    }
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return i
                        }
                    }
                }
            }
        }
        return -1
    }

    private fun extractFirstBalancedJsonObject(text: String): String? {
        val start = text.indexOf('{')
        if (start < 0) return null
        val end = findMatchingCloseBrace(text, start)
        return if (end >= 0) text.substring(start, end + 1) else text.substring(start)
    }

    suspend fun applyFromRawResponse(
        rawResponseText: String,
        sourceChatId: String?,
        repository: ReminderRepository,
        onSchedule: (ReminderItem) -> Unit = {},
        onCancelSchedule: (String) -> Unit = {},
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): ReminderApplyResult {
        val extraction = ResponseSanitizer.extractReminderActionDetails(rawResponseText)
        val candidates = if (extraction.tagFound) {
            extraction.completePayloads.map { CandidatePayload(it, isUnclosedTag = false) } +
                extraction.unclosedPayloads.map { CandidatePayload(it, isUnclosedTag = true) }
        } else {
            extractFallbackJsonCandidates(rawResponseText).map { CandidatePayload(it, isUnclosedTag = false) }
        }
        val blockFound = extraction.tagFound || candidates.isNotEmpty()
        if (candidates.isEmpty()) {
            return if (extraction.tagFound) {
                val code = if (extraction.hadUnclosedTag) "unclosed_tag" else "bad_json"
                val reason = "$code: Найден тег <reminder_action>, но тело команды пустое или неполное"
                DiagnosticsLogStore.warn(DIAG_TAG, reason)
                ReminderApplyResult(
                    skippedCount = 1,
                    reminderTagFound = true,
                    skipReasons = listOf(reason)
                )
            } else {
                ReminderApplyResult()
            }
        }

        var applied = 0
        var skipped = 0
        val touched = mutableListOf<ReminderItem>()
        val notices = mutableListOf<String>()
        val skipReasons = mutableListOf<String>()

        for (candidate in candidates) {
            val parsed = parsePayload(candidate.body, isUnclosedTag = candidate.isUnclosedTag)
            val cmd = parsed.command
            if (cmd == null) {
                val reason = parsed.errorReason ?: "bad_json: Некорректная команда напоминания"
                skipped++
                skipReasons.add(reason)
                DiagnosticsLogStore.warn(DIAG_TAG, reason)
                continue
            }

            when (cmd.action) {
                ReminderActionType.CREATE -> {
                    val title = cmd.title?.take(120).orEmpty()
                    if (title.isBlank()) {
                        val reason = "bad_json: Пропущено создание напоминания — пустой заголовок"
                        skipped++
                        skipReasons.add(reason)
                        DiagnosticsLogStore.warn(DIAG_TAG, reason)
                        continue
                    }
                    val parsedTrigger = ReminderTimeUtils.parseLocalDateTime(cmd.datetimeRaw, timeZone)
                    if (parsedTrigger == null) {
                        val reason = "invalid_date: Пропущено создание '$title' — некорректная дата '${cmd.datetimeRaw}'"
                        skipped++
                        skipReasons.add(reason)
                        DiagnosticsLogStore.warn(DIAG_TAG, reason)
                        continue
                    }
                    val rule = cmd.recurrence ?: RecurrenceRule.ONCE
                    val interval = (cmd.intervalValue ?: 1).coerceAtLeast(1)
                    val effectiveTrigger = if (rule == RecurrenceRule.ONCE) {
                        if (parsedTrigger <= nowMillis) {
                            val reason = "past_time: Пропущено одноразовое напоминание '$title' — дата '${cmd.datetimeRaw}' в прошлом"
                            skipped++
                            skipReasons.add(reason)
                            DiagnosticsLogStore.warn(DIAG_TAG, reason)
                            continue
                        }
                        parsedTrigger
                    } else {
                        ReminderTimeUtils.computeNextTriggerMillis(
                            baseMillis = parsedTrigger,
                            recurrence = rule,
                            intervalValue = interval,
                            afterMillis = nowMillis,
                            timeZone = timeZone
                        ) ?: run {
                            val reason = "invalid_date: Не удалось вычислить дату повторения для '$title'"
                            skipped++
                            skipReasons.add(reason)
                            DiagnosticsLogStore.warn(DIAG_TAG, reason)
                            continue
                        }
                    }

                    val item = ReminderItem(
                        title = title,
                        note = cmd.note.orEmpty().take(400),
                        triggerAtMillis = effectiveTrigger,
                        recurrence = rule,
                        intervalValue = interval,
                        isEnabled = cmd.isEnabled ?: true,
                        createdAtMillis = nowMillis,
                        sourceChatId = sourceChatId
                    )
                    repository.add(item)
                    if (item.isEnabled) {
                        onSchedule(item)
                    }
                    touched.add(item)
                    applied++
                    val savedLocal = ReminderTimeUtils.formatIsoLocalDateTime(item.triggerAtMillis, timeZone)
                    val zoneDiag = ReminderTimeUtils.formatZoneDiagnostic(item.triggerAtMillis, timeZone)
                    DiagnosticsLogStore.info(
                        DIAG_TAG,
                        "savedLocal=$savedLocal zone=$zoneDiag action=create title='${item.title}' recurrence=${item.recurrence.id}"
                    )
                    notices.add("Напоминание добавлено: ${ReminderTimeUtils.formatShortDateTime(item.triggerAtMillis, timeZone)}")
                }

                ReminderActionType.UPDATE -> {
                    val existing = repository.findByIdOrTitle(cmd.id, cmd.matchTitle ?: cmd.title)
                    if (existing == null) {
                        val reason = "not_found: Не найдено напоминание для обновления (id=${cmd.id}, title=${cmd.matchTitle ?: cmd.title})"
                        skipped++
                        skipReasons.add(reason)
                        DiagnosticsLogStore.warn(DIAG_TAG, reason)
                        continue
                    }
                    val newRule = cmd.recurrence ?: existing.recurrence
                    val newInterval = (cmd.intervalValue ?: existing.intervalValue).coerceAtLeast(1)
                    val newTrigger = if (!cmd.datetimeRaw.isNullOrBlank()) {
                        val parsed = ReminderTimeUtils.parseLocalDateTime(cmd.datetimeRaw, timeZone)
                        if (parsed == null) {
                            val reason = "invalid_date: Пропущено обновление '${existing.title}' — некорректная дата '${cmd.datetimeRaw}'"
                            skipped++
                            skipReasons.add(reason)
                            DiagnosticsLogStore.warn(DIAG_TAG, reason)
                            continue
                        }
                        if (newRule == RecurrenceRule.ONCE && parsed <= nowMillis) {
                            val reason = "past_time: Пропущено обновление '${existing.title}' — дата '${cmd.datetimeRaw}' в прошлом"
                            skipped++
                            skipReasons.add(reason)
                            DiagnosticsLogStore.warn(DIAG_TAG, reason)
                            continue
                        }
                        if (newRule != RecurrenceRule.ONCE && parsed <= nowMillis) {
                            ReminderTimeUtils.computeNextTriggerMillis(
                                baseMillis = parsed,
                                recurrence = newRule,
                                intervalValue = newInterval,
                                afterMillis = nowMillis,
                                timeZone = timeZone
                            ) ?: parsed
                        } else {
                            parsed
                        }
                    } else {
                        existing.triggerAtMillis
                    }
                    val updated = existing.copy(
                        title = cmd.title?.take(120)?.ifBlank { existing.title } ?: existing.title,
                        note = cmd.note?.take(400) ?: existing.note,
                        triggerAtMillis = newTrigger,
                        recurrence = newRule,
                        intervalValue = newInterval,
                        isEnabled = cmd.isEnabled ?: existing.isEnabled
                    )
                    repository.update(updated)
                    if (updated.isEnabled) {
                        onSchedule(updated)
                    } else {
                        onCancelSchedule(updated.id)
                    }
                    touched.add(updated)
                    applied++
                    val savedLocal = ReminderTimeUtils.formatIsoLocalDateTime(updated.triggerAtMillis, timeZone)
                    val zoneDiag = ReminderTimeUtils.formatZoneDiagnostic(updated.triggerAtMillis, timeZone)
                    DiagnosticsLogStore.info(
                        DIAG_TAG,
                        "savedLocal=$savedLocal zone=$zoneDiag action=update title='${updated.title}' recurrence=${updated.recurrence.id}"
                    )
                    notices.add("Напоминание обновлено: ${ReminderTimeUtils.formatShortDateTime(updated.triggerAtMillis, timeZone)}")
                }

                ReminderActionType.DELETE -> {
                    val existing = repository.findByIdOrTitle(cmd.id, cmd.matchTitle ?: cmd.title)
                    if (existing == null) {
                        val reason = "not_found: Не найдено напоминание для удаления (id=${cmd.id}, title=${cmd.matchTitle ?: cmd.title})"
                        skipped++
                        skipReasons.add(reason)
                        DiagnosticsLogStore.warn(DIAG_TAG, reason)
                        continue
                    }
                    repository.delete(existing.id)
                    onCancelSchedule(existing.id)
                    applied++
                    notices.add("Напоминание удалено: ${existing.title}")
                }
            }
        }

        val summary = when {
            notices.size == 1 -> notices.first()
            notices.size > 1 -> "Обработано напоминаний: ${notices.size}"
            else -> null
        }

        return ReminderApplyResult(
            appliedCount = applied,
            skippedCount = skipped,
            reminderTagFound = blockFound,
            createdOrUpdatedItems = touched,
            summaryNotice = summary,
            skipReasons = skipReasons
        )
    }
}
