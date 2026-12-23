package com.example

/**
 * Локальный детерминированный роутер намерений работы с напоминаниями и календарём.
 * - [shouldReadReminders]: true ТОЛЬКО при явном запросе прочитать существующие планы/список.
 * - [shouldInjectReminderInstructions]: true при запросах создать/изменить/удалить/показать напоминание
 *   (чтобы подставлять дату и инструкцию `<reminder_action>` строго по делу, не ломая KV-кэш обычного чата).
 * Использует zero-width границы кириллических/латинских слов для полной совместимости с JVM и API 24–37.
 */
object ReminderIntentRouter {

    private const val WB_START = """(?<![а-яёa-z0-9])"""
    private const val WB_END = """(?![а-яёa-z0-9])"""
    private const val WORD_TAIL = """[а-яёa-z]*"""

    private val readCalendarPatterns: List<Regex> = listOf(
        Regex(
            """$WB_START(?:какие|какой|какое|что|есть\s+ли|покажи|посмотри|проверь|список|выведи|перечисли)$WB_END.{0,40}$WB_START(?:планы|план|напоминан$WORD_TAIL|запланирован$WORD_TAIL|расписани$WORD_TAIL|календар$WORD_TAIL|дела|задач$WORD_TAIL|событи$WORD_TAIL|встреч$WORD_TAIL)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:мои|у\s+меня)\s+(?:планы|напоминан$WORD_TAIL|дела|событи$WORD_TAIL|встреч$WORD_TAIL|расписани$WORD_TAIL)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:напоминан$WORD_TAIL|календар$WORD_TAIL|расписани$WORD_TAIL)\s+(?:на\s+(?:сегодня|завтра|послезавтра|недел$WORD_TAIL|месяц|выходн$WORD_TAIL)|за\s+[а-яёa-z]+|список)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:свобод(?:ен|н)$WORD_TAIL|занят$WORD_TAIL)\s+(?:ли\s+)?(?:я\s+|мы\s+)?(?:сегодня|завтра|послезавтра|в\s+[а-яёa-z]+|на\s+этой\s+неделе)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """${WB_START}что\s+(?:у\s+меня\s+)?(?:на\s+(?:сегодня|завтра|послезавтра|недел$WORD_TAIL|выходн$WORD_TAIL)|дальше\s+по\s+плану|по\s+расписанию)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:show|list|check|what(?:'s|\s+are|\s+is))$WB_END.{0,30}$WB_START(?:reminders?|calendar|schedule|plans?|events?)$WB_END""",
            RegexOption.IGNORE_CASE
        )
    )

    private val mutateReminderPatterns: List<Regex> = listOf(
        Regex("""${WB_START}напомн(?:и|ить|ите)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""${WB_START}напоминан(?:ие|ия|ий|ию|ием|иях)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:поставь|создай|добавь|сделай|заведи|установи|настрой)\s+(?:мне\s+)?(?:новое\s+)?(?:напоминан$WORD_TAIL|будильник|уведомлен$WORD_TAIL)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:удали|отмени|убери|сотри|отключи|выключи|измени|перенеси|обнови|поправь)\s+(?:мне\s+)?(?:напоминан$WORD_TAIL|встреч$WORD_TAIL|событи$WORD_TAIL)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:запланируй|запланировать|занеси\s+в\s+календарь|внеси\s+в\s+календарь|запиши\s+в\s+календарь|добавь\s+в\s+календарь|поставь\s+в\s+календарь|отметь\s+в\s+календар(?:е|ь)|пометь\s+в\s+календар(?:е|ь))$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:отметь|пометь|запиши|занеси|внеси|добавь|поставь)\s+(?:мне\s+)?(?:это\s+)?в\s+расписани(?:е|и)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:поставь|запиши|перенеси|зафиксируй|отметь)\s+(?:мне\s+)?(?:это\s+)?на\s+(?:сегодня|завтра|послезавтра|утро|вечер|ночь|обед|выходн$WORD_TAIL|следующ$WORD_TAIL|понедельник|вторник|сред$WORD_TAIL|четверг|пятниц$WORD_TAIL|суббот$WORD_TAIL|воскресень$WORD_TAIL|\d{1,2}[:.]\d{2}|\d{1,2}\s+(?:январ|феврал|март|апрел|ма[яй]|июн|июл|август|сентябр|октябр|ноябр|декабр)$WORD_TAIL)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:не\s+(?:дать|дай)\s+забыть|не\s+забыть|чтоб(?:ы)?\s+(?:я\s+|мы\s+)?не\s+забыл(?:а|и)?)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""${WB_START}кажд(?:ый|ую|ое|ые)\s+(?:день|утро|вечер|ночь|недел$WORD_TAIL|понедельник|вторник|сред$WORD_TAIL|четверг|пятниц$WORD_TAIL|суббот$WORD_TAIL|воскресень$WORD_TAIL|месяц|год)\s+в\s+\d{1,2}""", RegexOption.IGNORE_CASE),
        Regex("""${WB_START}раз\s+в\s+(?:день|неделю|месяц|год)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""${WB_START}каждые\s+\d+\s*(?:дн$WORD_TAIL|нед$WORD_TAIL|мес$WORD_TAIL|час$WORD_TAIL|мин$WORD_TAIL)$WB_END""", RegexOption.IGNORE_CASE),
        Regex("""$WB_START(?:remind\s+me|don'?t\s+let\s+me\s+forget|set\s+(?:a\s+)?reminder|create\s+(?:a\s+)?reminder|delete\s+(?:the\s+)?reminder|reschedule|schedule\s+(?:a\s+)?reminder|add\s+to\s+(?:my\s+)?(?:calendar|schedule)|put\s+on\s+(?:my\s+)?(?:calendar|schedule)|mark\s+on\s+(?:my\s+)?(?:calendar|schedule))$WB_END""", RegexOption.IGNORE_CASE)
    )

    fun shouldReadReminders(userQuery: String): Boolean {
        val text = userQuery.trim()
        if (text.isEmpty()) return false
        return readCalendarPatterns.any { it.containsMatchIn(text) }
    }

    fun shouldInjectReminderInstructions(userQuery: String): Boolean {
        val text = userQuery.trim()
        if (text.isEmpty()) return false
        return mutateReminderPatterns.any { it.containsMatchIn(text) } ||
            readCalendarPatterns.any { it.containsMatchIn(text) }
    }
}
