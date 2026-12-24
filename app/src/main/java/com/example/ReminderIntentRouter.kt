package com.example

import java.util.Locale

/**
 * Локальный детерминированный роутер намерений работы с напоминаниями и календарём.
 * Нормализует ввод (`lowercase()` + `ё -> е`).
 * - [shouldReadReminders]: true ТОЛЬКО при явном запросе прочитать существующие планы/список
 *   (при обычных сообщениях `ReminderRepository` не читается — zero overhead).
 * - [shouldInjectReminderInstructions]: true при write- или read-интентах напоминаний:
 *   жёсткие корни срабатывают сразу, мягкие — только при наличии маркера даты/времени/«через N».
 */
object ReminderIntentRouter {

    private const val WB_START = """(?<![а-яa-z0-9])"""
    private const val WB_END = """(?![а-яa-z0-9])"""
    private const val WORD_TAIL = """[а-яa-z]*"""

    internal fun normalizeQuery(userQuery: String): String =
        userQuery.trim().lowercase(Locale.ROOT).replace('ё', 'е')

    // Чтение (read-интент): ленивое подмешивание списка напоминаний на один ход
    private val readCalendarPatterns: List<Regex> = listOf(
        Regex(
            """$WB_START(?:мои\s+напомин$WORD_TAIL|какие\s+планы|что\s+запланирован$WORD_TAIL|расписание\s+на|ближайш$WORD_TAIL\s+(?:задач|событ|встреч|план|напомин)$WORD_TAIL)""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:какие|какой|какое|что|есть\s+ли|покажи|посмотри|проверь|список|выведи|перечисли)$WB_END.{0,40}$WB_START(?:планы|план|напомин$WORD_TAIL|запланирован$WORD_TAIL|расписани$WORD_TAIL|календар$WORD_TAIL|дела|задач$WORD_TAIL|событи$WORD_TAIL|встреч$WORD_TAIL)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:мои|у\s+меня)\s+(?:планы|напомин$WORD_TAIL|дела|событи$WORD_TAIL|встреч$WORD_TAIL|расписани$WORD_TAIL)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:напомин$WORD_TAIL|календар$WORD_TAIL|расписани$WORD_TAIL)\s+(?:на\s+(?:сегодня|завтра|послезавтра|недел$WORD_TAIL|месяц|выходн$WORD_TAIL)|за\s+[а-яa-z]+|список)$WB_END""",
            RegexOption.IGNORE_CASE
        ),
        Regex(
            """$WB_START(?:свобод(?:ен|н)$WORD_TAIL|занят$WORD_TAIL)\s+(?:ли\s+)?(?:я\s+|мы\s+)?(?:сегодня|завтра|послезавтра|в\s+[а-яa-z]+|на\s+этой\s+неделе)$WB_END""",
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

    // Жёсткие корни (write-интент): срабатывают сразу без требования маркера времени
    private val hardWritePatterns: List<Regex> = listOf(
        Regex("""${WB_START}напомин$WORD_TAIL"""),
        Regex("""${WB_START}напомн(?:и|ить|ите|им|ишь|ят|ю|я|ило|ил)$WB_END"""),
        Regex("""${WB_START}будильник$WORD_TAIL"""),
        Regex("""${WB_START}таймер$WORD_TAIL"""),
        Regex("""${WB_START}календар$WORD_TAIL"""),
        Regex("""${WB_START}ежеднев$WORD_TAIL"""),
        Regex("""${WB_START}еженедель$WORD_TAIL"""),
        Regex("""${WB_START}ежемесяч$WORD_TAIL"""),
        Regex("""${WB_START}ежегод$WORD_TAIL"""),
        Regex("""${WB_START}раз\s+в$WB_END"""),
        Regex("""${WB_START}не\s+забы$WORD_TAIL"""),
        Regex("""${WB_START}не\s+дать\s+забы$WORD_TAIL"""),
        Regex("""${WB_START}не\s+дай\s+забы$WORD_TAIL"""),
        Regex("""${WB_START}маякн$WORD_TAIL"""),
        Regex("""${WB_START}каждые\s+\d+\s*(?:дн$WORD_TAIL|нед$WORD_TAIL|мес$WORD_TAIL|час$WORD_TAIL|мин$WORD_TAIL)$WB_END"""),
        Regex("""${WB_START}кажд(?:ый|ую|ое|ые)\s+(?:день|утро|вечер|ночь|недел$WORD_TAIL|понедельник|вторник|сред$WORD_TAIL|четверг|пятниц$WORD_TAIL|суббот$WORD_TAIL|воскресень$WORD_TAIL|месяц|год)\s+в\s+\d{1,2}"""),
        Regex("""$WB_START(?:отметь|пометь|запиши|занеси|внеси|добавь|поставь)\s+(?:мне\s+)?(?:это\s+)?в\s+расписани(?:е|и)$WB_END"""),
        Regex("""$WB_START(?:remind\s+me|don'?t\s+let\s+me\s+forget|set\s+(?:a\s+)?reminder|create\s+(?:a\s+)?reminder|delete\s+(?:the\s+)?reminder|reschedule|schedule\s+(?:a\s+)?reminder|add\s+to\s+(?:my\s+)?(?:calendar|schedule)|put\s+on\s+(?:my\s+)?(?:calendar|schedule)|mark\s+on\s+(?:my\s+)?(?:calendar|schedule))$WB_END""")
    )

    // Мягкие корни (write-интент): срабатывают ТОЛЬКО при наличии маркера даты/времени/дня недели/«через N»
    private val softWritePattern = Regex(
        """$WB_START(?:запланир|перенес|передвин|отмен|удал|сдвин|постав|запис|встреч|созвон|дедлайн)$WORD_TAIL"""
    )

    // Маркеры даты, времени, дня недели и относительного сдвига («через N»)
    private val temporalMarkerPattern = Regex(
        """$WB_START(?:сегодня|завтра|послезавтра|после\s+завтра|утром|вечером|днем|ночью|на\s+утро|на\s+вечер|на\s+ночь|на\s+обед|в\s+обед|выходн$WORD_TAIL|понедельник$WORD_TAIL|вторник$WORD_TAIL|сред(?:а|у|е|ы)|четверг$WORD_TAIL|пятниц$WORD_TAIL|суббот$WORD_TAIL|воскресень$WORD_TAIL|на\s+следующ$WORD_TAIL|в\s+следующ$WORD_TAIL|на\s+этой\s+недел$WORD_TAIL|через\s+(?:\d+|час|минуту|минут|полчаса|пару|день|неделю|месяц|год)|в\s+\d{1,2}(?:[:.]\d{2})?(?![а-яa-z0-9])|\d{1,2}:\d{2}|\d{1,2}\.\d{1,2}(?:\.\d{2,4})?|\d{1,2}\s+(?:январ|феврал|март|апрел|ма[яй]|июн|июл|август|сентябр|октябр|ноябр|декабр)$WORD_TAIL|\d{1,2}\s*(?:час$WORD_TAIL|утра|вечера|дня|ночи))"""
    )

    private fun hasWriteIntent(normalized: String): Boolean {
        if (hardWritePatterns.any { it.containsMatchIn(normalized) }) {
            return true
        }
        return softWritePattern.containsMatchIn(normalized) &&
            temporalMarkerPattern.containsMatchIn(normalized)
    }

    fun shouldReadReminders(userQuery: String): Boolean {
        val normalized = normalizeQuery(userQuery)
        if (normalized.isEmpty()) return false
        return readCalendarPatterns.any { it.containsMatchIn(normalized) }
    }

    fun shouldInjectReminderInstructions(userQuery: String): Boolean {
        val normalized = normalizeQuery(userQuery)
        if (normalized.isEmpty()) return false
        return hasWriteIntent(normalized) || readCalendarPatterns.any { it.containsMatchIn(normalized) }
    }
}
