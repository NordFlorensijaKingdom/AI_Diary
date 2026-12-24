package com.example

import android.os.Build
import androidx.annotation.RequiresApi
import java.text.SimpleDateFormat
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

enum class RecurrenceRule(val id: String, val labelRu: String) {
    ONCE("ONCE", "Один раз"),
    DAILY("DAILY", "Каждый день"),
    WEEKLY("WEEKLY", "Раз в неделю"),
    MONTHLY("MONTHLY", "Каждый месяц"),
    YEARLY("YEARLY", "Каждый год"),
    CUSTOM_DAYS("CUSTOM_DAYS", "По интервалу");

    companion object {
        fun fromId(raw: String?): RecurrenceRule {
            val norm = raw?.trim()?.uppercase(Locale.US).orEmpty()
            return entries.firstOrNull { it.id == norm } ?: ONCE
        }

        val selectablePresets: List<RecurrenceRule> = listOf(ONCE, DAILY, WEEKLY, MONTHLY, YEARLY)
    }
}

data class ReminderItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val note: String = "",
    val triggerAtMillis: Long,
    val recurrence: RecurrenceRule = RecurrenceRule.ONCE,
    val intervalValue: Int = 1,
    val isEnabled: Boolean = true,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val sourceChatId: String? = null
) {
    fun recurrenceBadge(): String {
        return when (recurrence) {
            RecurrenceRule.ONCE -> RecurrenceRule.ONCE.labelRu
            RecurrenceRule.DAILY -> if (intervalValue > 1) "Каждые $intervalValue дн." else RecurrenceRule.DAILY.labelRu
            RecurrenceRule.WEEKLY -> if (intervalValue > 1) "Каждые $intervalValue нед." else RecurrenceRule.WEEKLY.labelRu
            RecurrenceRule.MONTHLY -> if (intervalValue > 1) "Каждые $intervalValue мес." else RecurrenceRule.MONTHLY.labelRu
            RecurrenceRule.YEARLY -> if (intervalValue > 1) "Каждые $intervalValue г." else RecurrenceRule.YEARLY.labelRu
            RecurrenceRule.CUSTOM_DAYS -> "Каждые ${intervalValue.coerceAtLeast(1)} дн."
        }
    }
}

enum class ReminderActionType {
    CREATE,
    UPDATE,
    DELETE;

    companion object {
        fun fromId(raw: String?): ReminderActionType? = when (raw?.trim()?.lowercase(Locale.US)) {
            "create", "add", "new" -> CREATE
            "update", "edit", "move", "reschedule", "modify" -> UPDATE
            "delete", "remove", "cancel" -> DELETE
            else -> null
        }
    }
}

data class ReminderActionCommand(
    val action: ReminderActionType,
    val id: String? = null,
    val matchTitle: String? = null,
    val datetimeRaw: String? = null,
    val title: String? = null,
    val note: String? = null,
    val recurrence: RecurrenceRule? = null,
    val intervalValue: Int? = null,
    val isEnabled: Boolean? = null
)

/**
 * Утилиты работы с локальными датами, часовыми поясами и повторениями.
 * На Android 8+ (API 26+) все преобразования `"YYYY-MM-DDTHH:mm" <-> triggerAtMillis` выполняются
 * строго через `java.time.LocalDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()`
 * (без UTC-сдвигов и quirk'ов `SimpleDateFormat`), с безопасным fallback на `Calendar` для API 24–25.
 */
object ReminderTimeUtils {

    data class LocalDateTimeParts(
        val year: Int,
        val monthZeroBased: Int,
        val dayOfMonth: Int,
        val hour: Int,
        val minute: Int
    )

    private val RU_LOCALE = Locale("ru", "RU")
    private val PARSE_PATTERNS = listOf(
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm",
        "yyyy-MM-dd HH:mm:ss",
        "yyyy-MM-dd HH:mm",
        "dd.MM.yyyy HH:mm",
        "dd.MM.yyyy'T'HH:mm"
    )
    private val DATE_ONLY_PATTERNS = listOf(
        "yyyy-MM-dd",
        "dd.MM.yyyy"
    )
    private val TZ_SUFFIX_REGEX = Regex("""[+-]\d{2}:\d{2}$""")

    @RequiresApi(Build.VERSION_CODES.O)
    private object JavaTime {
        val isoMinuteFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm", Locale.US)
        val promptFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.US)
        val shortDateTimeFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.US)
        val timeOnlyFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        val dayHeaderFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("d MMMM uuuu", RU_LOCALE)
        val monthYearFormatter: DateTimeFormatter =
            DateTimeFormatter.ofPattern("LLLL uuuu", RU_LOCALE)

        val parseDateTimeFormatters: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.US).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.US).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm:ss", Locale.US).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("dd.MM.uuuu HH:mm", Locale.US).withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("dd.MM.uuuu'T'HH:mm", Locale.US).withResolverStyle(ResolverStyle.STRICT)
        )
        val parseDateOnlyFormatters: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("dd.MM.uuuu", Locale.US).withResolverStyle(ResolverStyle.STRICT)
        )

        fun resolveZoneId(timeZone: TimeZone): ZoneId {
            val defaultTz = TimeZone.getDefault()
            return if (timeZone === defaultTz || timeZone.id == defaultTz.id) {
                ZoneId.systemDefault()
            } else {
                timeZone.toZoneId()
            }
        }

        fun formatUtcOffset(millis: Long, zoneId: ZoneId): String {
            val offsetId = Instant.ofEpochMilli(millis).atZone(zoneId).offset.id
            val normalized = if (offsetId == "Z") "+00:00" else offsetId
            return "UTC$normalized"
        }

        fun shortDayRu(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
            DayOfWeek.MONDAY -> "пн"
            DayOfWeek.TUESDAY -> "вт"
            DayOfWeek.WEDNESDAY -> "ср"
            DayOfWeek.THURSDAY -> "чт"
            DayOfWeek.FRIDAY -> "пт"
            DayOfWeek.SATURDAY -> "сб"
            DayOfWeek.SUNDAY -> "вс"
        }

        fun parseLocalDateTime(normalized: String, zoneId: ZoneId): Long? {
            for (fmt in parseDateTimeFormatters) {
                val parsed = runCatching { LocalDateTime.parse(normalized, fmt) }.getOrNull()
                if (parsed != null && parsed.year in 2000..2150) {
                    return parsed.withSecond(0).withNano(0)
                        .atZone(zoneId)
                        .toInstant()
                        .toEpochMilli()
                }
            }
            for (fmt in parseDateOnlyFormatters) {
                val parsedDate = runCatching { LocalDate.parse(normalized, fmt) }.getOrNull()
                if (parsedDate != null && parsedDate.year in 2000..2150) {
                    return parsedDate.atTime(9, 0)
                        .atZone(zoneId)
                        .toInstant()
                        .toEpochMilli()
                }
            }
            return null
        }

        fun computeNextTriggerMillis(
            baseMillis: Long,
            recurrence: RecurrenceRule,
            intervalValue: Int,
            afterMillis: Long,
            zoneId: ZoneId
        ): Long? {
            val safeInterval = intervalValue.coerceAtLeast(1).toLong()
            val origin = Instant.ofEpochMilli(baseMillis).atZone(zoneId).toLocalDateTime()
                .withSecond(0).withNano(0)
            val anchorDay = origin.dayOfMonth
            var candidate = origin
            if (candidate.atZone(zoneId).toInstant().toEpochMilli() <= afterMillis) {
                val afterDate = Instant.ofEpochMilli(afterMillis).atZone(zoneId).toLocalDate()
                val daysDiff = ChronoUnit.DAYS.between(origin.toLocalDate(), afterDate)
                when (recurrence) {
                    RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS -> {
                        if (daysDiff > safeInterval) {
                            val jumps = (daysDiff / safeInterval) - 1L
                            candidate = origin.plusDays(jumps * safeInterval)
                        }
                    }
                    RecurrenceRule.WEEKLY -> {
                        val stepDays = safeInterval * 7L
                        if (daysDiff > stepDays) {
                            val jumps = (daysDiff / stepDays) - 1L
                            candidate = origin.plusWeeks(jumps * safeInterval)
                        }
                    }
                    else -> Unit
                }
            }
            var step = 1L
            var guard = 0
            while (candidate.atZone(zoneId).toInstant().toEpochMilli() <= afterMillis && guard < 10_000) {
                candidate = when (recurrence) {
                    RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS ->
                        candidate.plusDays(safeInterval)
                    RecurrenceRule.WEEKLY ->
                        candidate.plusWeeks(safeInterval)
                    RecurrenceRule.MONTHLY -> {
                        val moved = origin.plusMonths(step * safeInterval)
                        step++
                        moved.withDayOfMonth(anchorDay.coerceAtMost(moved.toLocalDate().lengthOfMonth()))
                    }
                    RecurrenceRule.YEARLY -> {
                        val moved = origin.plusYears(step * safeInterval)
                        step++
                        moved.withDayOfMonth(anchorDay.coerceAtMost(moved.toLocalDate().lengthOfMonth()))
                    }
                    RecurrenceRule.ONCE -> return null
                }
                guard++
            }
            val resultMillis = candidate.atZone(zoneId).toInstant().toEpochMilli()
            return if (resultMillis > afterMillis) resultMillis else null
        }

        fun occursOnDay(
            item: ReminderItem,
            year: Int,
            monthZeroBased: Int,
            day: Int,
            zoneId: ZoneId
        ): Boolean {
            val originDate = Instant.ofEpochMilli(item.triggerAtMillis).atZone(zoneId).toLocalDate()
            val targetDate = runCatching { LocalDate.of(year, monthZeroBased + 1, day) }.getOrNull()
                ?: return false
            if (originDate == targetDate) return true
            if (item.recurrence == RecurrenceRule.ONCE || !item.isEnabled) return false
            if (targetDate.isBefore(originDate)) return false

            val safeInterval = item.intervalValue.coerceAtLeast(1).toLong()
            return when (item.recurrence) {
                RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS -> {
                    val daysDiff = ChronoUnit.DAYS.between(originDate, targetDate)
                    daysDiff >= 0L && (daysDiff % safeInterval) == 0L
                }
                RecurrenceRule.WEEKLY -> {
                    val daysDiff = ChronoUnit.DAYS.between(originDate, targetDate)
                    daysDiff >= 0L && (daysDiff % (7L * safeInterval)) == 0L
                }
                RecurrenceRule.MONTHLY -> {
                    val monthsDiff = (targetDate.year - originDate.year) * 12L +
                        (targetDate.monthValue - originDate.monthValue)
                    if (monthsDiff < 0L || monthsDiff % safeInterval != 0L) return false
                    targetDate.dayOfMonth == originDate.dayOfMonth.coerceAtMost(targetDate.lengthOfMonth())
                }
                RecurrenceRule.YEARLY -> {
                    val yearsDiff = (targetDate.year - originDate.year).toLong()
                    if (yearsDiff < 0L || yearsDiff % safeInterval != 0L) return false
                    if (targetDate.monthValue != originDate.monthValue) return false
                    targetDate.dayOfMonth == originDate.dayOfMonth.coerceAtMost(targetDate.lengthOfMonth())
                }
                RecurrenceRule.ONCE -> false
            }
        }
    }

    private fun formatLegacyUtcOffset(millis: Long, timeZone: TimeZone): String {
        val totalMinutes = timeZone.getOffset(millis) / 60_000
        val sign = if (totalMinutes >= 0) "+" else "-"
        val absMinutes = kotlin.math.abs(totalMinutes)
        return String.format(Locale.US, "UTC%s%02d:%02d", sign, absMinutes / 60, absMinutes % 60)
    }

    fun formatZoneDiagnostic(
        millis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            "${zoneId.id}(${JavaTime.formatUtcOffset(millis, zoneId)})"
        } else {
            "${timeZone.id}(${formatLegacyUtcOffset(millis, timeZone)})"
        }
    }

    fun localDateTimeToEpochMillis(
        year: Int,
        monthOneBased: Int,
        dayOfMonth: Int,
        hour: Int,
        minute: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            LocalDateTime.of(year, monthOneBased, dayOfMonth, hour, minute, 0, 0)
                .atZone(zoneId)
                .toInstant()
                .toEpochMilli()
        } else {
            Calendar.getInstance(timeZone).apply {
                clear()
                set(year, monthOneBased - 1, dayOfMonth, hour, minute, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
    }

    fun toLocalDateTimeParts(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): LocalDateTimeParts {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ldt = Instant.ofEpochMilli(millis).atZone(JavaTime.resolveZoneId(timeZone)).toLocalDateTime()
            LocalDateTimeParts(
                year = ldt.year,
                monthZeroBased = ldt.monthValue - 1,
                dayOfMonth = ldt.dayOfMonth,
                hour = ldt.hour,
                minute = ldt.minute
            )
        } else {
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
            LocalDateTimeParts(
                year = cal.get(Calendar.YEAR),
                monthZeroBased = cal.get(Calendar.MONTH),
                dayOfMonth = cal.get(Calendar.DAY_OF_MONTH),
                hour = cal.get(Calendar.HOUR_OF_DAY),
                minute = cal.get(Calendar.MINUTE)
            )
        }
    }

    fun formatIsoLocalDateTime(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return Instant.ofEpochMilli(millis).atZone(zoneId).toLocalDateTime()
                .format(JavaTime.isoMinuteFormatter)
        }
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(millis))
    }

    fun formatSystemPromptDateTime(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            val zdt = Instant.ofEpochMilli(millis).atZone(zoneId)
            val datePart = zdt.format(JavaTime.promptFormatter)
            val dayShort = JavaTime.shortDayRu(zdt.dayOfWeek)
            val offset = JavaTime.formatUtcOffset(millis, zoneId)
            return "$datePart ($dayShort, $offset)"
        }
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
        val dayShort = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "пн"
            Calendar.TUESDAY -> "вт"
            Calendar.WEDNESDAY -> "ср"
            Calendar.THURSDAY -> "чт"
            Calendar.FRIDAY -> "пт"
            Calendar.SATURDAY -> "сб"
            Calendar.SUNDAY -> "вс"
            else -> ""
        }
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        sdf.timeZone = timeZone
        val datePart = sdf.format(Date(millis))
        val offset = formatLegacyUtcOffset(millis, timeZone)
        return if (dayShort.isNotEmpty()) "$datePart ($dayShort, $offset)" else "$datePart ($offset)"
    }

    fun formatShortDateTime(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return Instant.ofEpochMilli(millis).atZone(zoneId).format(JavaTime.shortDateTimeFormatter)
        }
        val sdf = SimpleDateFormat("dd.MM HH:mm", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(millis))
    }

    fun formatTimeOnly(
        millis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return Instant.ofEpochMilli(millis).atZone(zoneId).format(JavaTime.timeOnlyFormatter)
        }
        val sdf = SimpleDateFormat("HH:mm", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(millis))
    }

    fun formatDayHeader(
        year: Int,
        monthZeroBased: Int,
        day: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return runCatching {
                LocalDate.of(year, monthZeroBased + 1, day).format(JavaTime.dayHeaderFormatter)
            }.getOrDefault("$day.${monthZeroBased + 1}.$year")
        }
        val cal = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, monthZeroBased, day, 12, 0, 0)
        }
        val sdf = SimpleDateFormat("d MMMM yyyy", RU_LOCALE)
        sdf.timeZone = timeZone
        return sdf.format(cal.time)
    }

    fun formatMonthYear(
        year: Int,
        monthZeroBased: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val raw = LocalDate.of(year, monthZeroBased + 1, 1).format(JavaTime.monthYearFormatter)
            return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(RU_LOCALE) else it.toString() }
        }
        val cal = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, monthZeroBased, 1, 12, 0, 0)
        }
        val sdf = SimpleDateFormat("LLLL yyyy", RU_LOCALE)
        sdf.timeZone = timeZone
        val raw = sdf.format(cal.time)
        return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(RU_LOCALE) else it.toString() }
    }

    fun parseLocalDateTime(
        raw: String?,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        // Убираем суффикс таймзоны (Z или +03:00), если модель случайно его добавила, чтобы трактовать строго как локальное время устройства
        val normalized = trimmed
            .removeSuffix("Z")
            .removeSuffix("z")
            .replace(TZ_SUFFIX_REGEX, "")
            .trim()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return JavaTime.parseLocalDateTime(normalized, zoneId)
        }

        for (pattern in PARSE_PATTERNS) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                this.timeZone = timeZone
            }
            val parsed = runCatching { sdf.parse(normalized) }.getOrNull()
            if (parsed != null) {
                val cal = Calendar.getInstance(timeZone).apply {
                    time = parsed
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.get(Calendar.YEAR) in 2000..2150) {
                    return cal.timeInMillis
                }
            }
        }
        for (pattern in DATE_ONLY_PATTERNS) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                isLenient = false
                this.timeZone = timeZone
            }
            val parsed = runCatching { sdf.parse(normalized) }.getOrNull()
            if (parsed != null) {
                val cal = Calendar.getInstance(timeZone).apply {
                    time = parsed
                    set(Calendar.HOUR_OF_DAY, 9)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                if (cal.get(Calendar.YEAR) in 2000..2150) {
                    return cal.timeInMillis
                }
            }
        }
        return null
    }

    /**
     * Вычисляет следующий триггер для напоминания строго позже [afterMillis].
     * Для [RecurrenceRule.ONCE] возвращает `null`, если [baseMillis] <= [afterMillis].
     * Для [RecurrenceRule.MONTHLY] сохраняет исходный день месяца (с безопасным ограничением по длине месяца).
     */
    fun computeNextTriggerMillis(
        baseMillis: Long,
        recurrence: RecurrenceRule,
        intervalValue: Int = 1,
        afterMillis: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        if (recurrence == RecurrenceRule.ONCE) {
            return if (baseMillis > afterMillis) baseMillis else null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return JavaTime.computeNextTriggerMillis(baseMillis, recurrence, intervalValue, afterMillis, zoneId)
        }

        val safeInterval = intervalValue.coerceAtLeast(1)
        val origin = Calendar.getInstance(timeZone).apply { timeInMillis = baseMillis }
        val anchorDay = origin.get(Calendar.DAY_OF_MONTH)
        val anchorMonth = origin.get(Calendar.MONTH)
        val anchorHour = origin.get(Calendar.HOUR_OF_DAY)
        val anchorMinute = origin.get(Calendar.MINUTE)

        val candidate = Calendar.getInstance(timeZone).apply { timeInMillis = baseMillis }
        candidate.set(Calendar.SECOND, 0)
        candidate.set(Calendar.MILLISECOND, 0)

        if (candidate.timeInMillis <= afterMillis) {
            val approxDiffMs = afterMillis - candidate.timeInMillis
            when (recurrence) {
                RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS -> {
                    val stepMs = safeInterval.toLong() * 86_400_000L
                    val jumps = (approxDiffMs / stepMs) - 1L
                    if (jumps > 0L) {
                        val safeDays = (jumps * safeInterval.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        candidate.add(Calendar.DAY_OF_YEAR, safeDays)
                    }
                }
                RecurrenceRule.WEEKLY -> {
                    val stepMs = safeInterval.toLong() * 7L * 86_400_000L
                    val jumps = (approxDiffMs / stepMs) - 1L
                    if (jumps > 0L) {
                        val safeWeeks = (jumps * safeInterval.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        candidate.add(Calendar.WEEK_OF_YEAR, safeWeeks)
                    }
                }
                else -> Unit
            }
        }

        var step = 1
        var guard = 0
        while (candidate.timeInMillis <= afterMillis && guard < 10_000) {
            when (recurrence) {
                RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS -> {
                    candidate.add(Calendar.DAY_OF_YEAR, safeInterval)
                }
                RecurrenceRule.WEEKLY -> {
                    candidate.add(Calendar.WEEK_OF_YEAR, safeInterval)
                }
                RecurrenceRule.MONTHLY -> {
                    val totalMonths = step * safeInterval
                    candidate.timeInMillis = origin.timeInMillis
                    candidate.set(Calendar.DAY_OF_MONTH, 1)
                    candidate.add(Calendar.MONTH, totalMonths)
                    val maxDay = candidate.getActualMaximum(Calendar.DAY_OF_MONTH)
                    candidate.set(Calendar.DAY_OF_MONTH, anchorDay.coerceAtMost(maxDay))
                    candidate.set(Calendar.HOUR_OF_DAY, anchorHour)
                    candidate.set(Calendar.MINUTE, anchorMinute)
                    candidate.set(Calendar.SECOND, 0)
                    candidate.set(Calendar.MILLISECOND, 0)
                    step++
                }
                RecurrenceRule.YEARLY -> {
                    val totalYears = step * safeInterval
                    candidate.timeInMillis = origin.timeInMillis
                    candidate.set(Calendar.DAY_OF_MONTH, 1)
                    candidate.set(Calendar.MONTH, anchorMonth)
                    candidate.add(Calendar.YEAR, totalYears)
                    val maxDay = candidate.getActualMaximum(Calendar.DAY_OF_MONTH)
                    candidate.set(Calendar.DAY_OF_MONTH, anchorDay.coerceAtMost(maxDay))
                    candidate.set(Calendar.HOUR_OF_DAY, anchorHour)
                    candidate.set(Calendar.MINUTE, anchorMinute)
                    candidate.set(Calendar.SECOND, 0)
                    candidate.set(Calendar.MILLISECOND, 0)
                    step++
                }
                RecurrenceRule.ONCE -> return null
            }
            guard++
        }
        return if (candidate.timeInMillis > afterMillis) candidate.timeInMillis else null
    }

    /**
     * Проверяет, отображается ли напоминание в выбранную календарную дату (для точек на сетке календаря и фильтра).
     */
    fun occursOnDay(
        item: ReminderItem,
        year: Int,
        monthZeroBased: Int,
        day: Int,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return JavaTime.occursOnDay(item, year, monthZeroBased, day, JavaTime.resolveZoneId(timeZone))
        }
        val origin = Calendar.getInstance(timeZone).apply { timeInMillis = item.triggerAtMillis }
        val originYear = origin.get(Calendar.YEAR)
        val originMonth = origin.get(Calendar.MONTH)
        val originDay = origin.get(Calendar.DAY_OF_MONTH)

        if (originYear == year && originMonth == monthZeroBased && originDay == day) {
            return true
        }
        if (item.recurrence == RecurrenceRule.ONCE || !item.isEnabled) {
            return false
        }

        val targetStart = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, monthZeroBased, day, 0, 0, 0)
        }
        val originStart = Calendar.getInstance(timeZone).apply {
            clear()
            set(originYear, originMonth, originDay, 0, 0, 0)
        }
        if (targetStart.before(originStart)) return false

        val safeInterval = item.intervalValue.coerceAtLeast(1)
        return when (item.recurrence) {
            RecurrenceRule.DAILY, RecurrenceRule.CUSTOM_DAYS -> {
                val daysDiff = ((targetStart.timeInMillis - originStart.timeInMillis) + 43_200_000L) / 86_400_000L
                daysDiff >= 0L && (daysDiff % safeInterval.toLong()) == 0L
            }
            RecurrenceRule.WEEKLY -> {
                val daysDiff = ((targetStart.timeInMillis - originStart.timeInMillis) + 43_200_000L) / 86_400_000L
                daysDiff >= 0L && (daysDiff % (7L * safeInterval.toLong())) == 0L
            }
            RecurrenceRule.MONTHLY -> {
                val monthsDiff = (year - originYear) * 12 + (monthZeroBased - originMonth)
                if (monthsDiff < 0 || monthsDiff % safeInterval != 0) return false
                val targetMaxDay = targetStart.getActualMaximum(Calendar.DAY_OF_MONTH)
                day == originDay.coerceAtMost(targetMaxDay)
            }
            RecurrenceRule.YEARLY -> {
                val yearsDiff = year - originYear
                if (yearsDiff < 0 || yearsDiff % safeInterval != 0) return false
                if (monthZeroBased != originMonth) return false
                val targetMaxDay = targetStart.getActualMaximum(Calendar.DAY_OF_MONTH)
                day == originDay.coerceAtMost(targetMaxDay)
            }
            RecurrenceRule.ONCE -> false
        }
    }

    fun isSameLocalDay(
        millisA: Long,
        millisB: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            val a = Instant.ofEpochMilli(millisA).atZone(zoneId).toLocalDate()
            val b = Instant.ofEpochMilli(millisB).atZone(zoneId).toLocalDate()
            return a == b
        }
        val a = Calendar.getInstance(timeZone).apply { timeInMillis = millisA }
        val b = Calendar.getInstance(timeZone).apply { timeInMillis = millisB }
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    }

    fun startOfTodayMillis(
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val zoneId = JavaTime.resolveZoneId(timeZone)
            return Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
                .atStartOfDay(zoneId)
                .toInstant()
                .toEpochMilli()
        }
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun stableRequestCode(reminderId: String): Int {
        var h = 1125899907
        for (ch in reminderId) {
            h = 31 * h + ch.code
        }
        return (h and 0x7FFFFFFF).coerceAtLeast(1)
    }
}
