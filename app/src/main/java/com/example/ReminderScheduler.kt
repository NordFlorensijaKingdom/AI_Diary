package com.example

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

data class NotificationChannelStatus(
    val channelId: String,
    val importance: Int,
    val isBlocked: Boolean,
    val wasRecreated: Boolean = false
)

data class ReminderPermissionsStatus(
    val postNotificationsGranted: Boolean,
    val notificationsEnabled: Boolean,
    val canScheduleExactAlarms: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val activeChannelId: String,
    val channelImportance: Int,
    val channelBlocked: Boolean
) {
    val canPostNotifications: Boolean
        get() = postNotificationsGranted && notificationsEnabled && !channelBlocked

    fun formatCompactSummary(): String =
        "POST_NOTIF=$postNotificationsGranted enabled=$notificationsEnabled " +
            "exact=$canScheduleExactAlarms batteryOptIgnored=$ignoringBatteryOptimizations " +
            "channel=$activeChannelId(imp=$channelImportance,blocked=$channelBlocked)"
}

/**
 * Планировщик локальных напоминаний на базе AlarmManager + NotificationCompat.
 * - При доступном `SCHEDULE_EXACT_ALARM` приоритетно использует `setAlarmClock()`
 *   с безопасным fallback на `setExactAndAllowWhileIdle()`.
 * - При запрете точных будильников откатывается на `setAndAllowWhileIdle()`.
 * - Автоматически пересоздаёт канал уведомлений с новым ID, если старый был заблокирован/понижен.
 */
class ReminderScheduler(private val context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val alarmManager: AlarmManager? =
        context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    fun canScheduleExactAlarms(): Boolean {
        val manager = alarmManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            manager.canScheduleExactAlarms()
        } else {
            true
        }
    }

    fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun getActiveChannelId(): String =
        prefs.getString(KEY_ACTIVE_CHANNEL_ID, CHANNEL_ID)?.takeIf { it.isNotBlank() } ?: CHANNEL_ID

    fun getPermissionsStatus(): ReminderPermissionsStatus {
        val postGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val channelId = getActiveChannelId()
        val (importance, isBlocked) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val ch = nm?.getNotificationChannel(channelId)
            if (ch == null) {
                NotificationManager.IMPORTANCE_HIGH to false
            } else {
                val blocked = ch.importance == NotificationManager.IMPORTANCE_NONE
                ch.importance to blocked
            }
        } else {
            NotificationManager.IMPORTANCE_HIGH to false
        }
        return ReminderPermissionsStatus(
            postNotificationsGranted = postGranted,
            notificationsEnabled = notificationsEnabled,
            canScheduleExactAlarms = canScheduleExactAlarms(),
            ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(),
            activeChannelId = channelId,
            channelImportance = importance,
            channelBlocked = isBlocked
        )
    }

    fun getProcessStateLabel(): String {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return "unknown"
            val myPid = android.os.Process.myPid()
            val proc = am.runningAppProcesses?.firstOrNull { it.pid == myPid } ?: return "unknown"
            when (proc.importance) {
                ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
                ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "foreground"
                else -> "background"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun schedule(item: ReminderItem, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!item.isEnabled) {
            cancel(item.id)
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Напоминание отключено — будильник снят: id=${item.id}"
            )
            return false
        }
        val manager = alarmManager ?: run {
            DiagnosticsLogStore.error(
                DIAG_TAG,
                "AlarmManager недоступен — невозможно запланировать id=${item.id}"
            )
            return false
        }
        val triggerMs = if (item.triggerAtMillis > nowMillis) {
            item.triggerAtMillis
        } else {
            ReminderTimeUtils.computeNextTriggerMillis(
                baseMillis = item.triggerAtMillis,
                recurrence = item.recurrence,
                intervalValue = item.intervalValue,
                afterMillis = nowMillis
            ) ?: run {
                cancel(item.id)
                DiagnosticsLogStore.warn(
                    DIAG_TAG,
                    "Напоминание id=${item.id} в прошлом и без повтора — будильник отменён"
                )
                return false
            }
        }

        ensureUsableNotificationChannel(recreateIfDegraded = false)
        getNotificationBlockReason()?.let { reason ->
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Напоминание id=${item.id} планируется, но уведомления сейчас ограничены: $reason"
            )
        }

        val requestCode = ReminderTimeUtils.stableRequestCode(item.id)
        val exactAllowed = canScheduleExactAlarms()
        val currentNow = System.currentTimeMillis()
        val safeTriggerMs = if (triggerMs > currentNow) triggerMs else currentNow + 1_000L
        val formattedTrigger = ReminderTimeUtils.formatIsoLocalDateTime(safeTriggerMs)
        if (safeTriggerMs != triggerMs) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "triggerAtMillis=$triggerMs уже в прошлом (now=$currentNow) для id=${item.id}, скорректирован на $safeTriggerMs"
            )
        }

        if (exactAllowed) {
            // 1) Приоритетно пробуем setAlarmClock — не задерживается Doze на Android / One UI
            try {
                val showIntent = buildOpenCalendarPendingIntent(requestCode xor SHOW_INTENT_REQUEST_MASK)
                val pi = buildAlarmPendingIntent(item, safeTriggerMs, MODE_EXACT_ALARM_CLOCK)
                val clockInfo = AlarmManager.AlarmClockInfo(safeTriggerMs, showIntent)
                manager.setAlarmClock(clockInfo, pi)
                DiagnosticsLogStore.info(
                    DIAG_TAG,
                    "Запланировано: id=${item.id} mode=$MODE_EXACT_ALARM_CLOCK requestCode=$requestCode triggerAtMillis=$safeTriggerMs triggerLocal=$formattedTrigger canScheduleExactAlarms=$exactAllowed"
                )
                return true
            } catch (se: SecurityException) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "SecurityException в setAlarmClock для id=${item.id}: ${se.javaClass.name}: ${se.localizedMessage} — пробуем $MODE_EXACT_ALLOW_WHILE_IDLE"
                )
            } catch (e: Exception) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "Ошибка setAlarmClock / AlarmClockInfo для id=${item.id}: ${e.javaClass.name}: ${e.localizedMessage} — пробуем $MODE_EXACT_ALLOW_WHILE_IDLE"
                )
            }

            // 2) Fallback: setExactAndAllowWhileIdle
            try {
                val pi = buildAlarmPendingIntent(item, safeTriggerMs, MODE_EXACT_ALLOW_WHILE_IDLE)
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerMs, pi)
                DiagnosticsLogStore.info(
                    DIAG_TAG,
                    "Запланировано: id=${item.id} mode=$MODE_EXACT_ALLOW_WHILE_IDLE requestCode=$requestCode triggerAtMillis=$safeTriggerMs triggerLocal=$formattedTrigger canScheduleExactAlarms=$exactAllowed"
                )
                return true
            } catch (se: SecurityException) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "SecurityException в setExactAndAllowWhileIdle для id=${item.id}: ${se.javaClass.name}: ${se.localizedMessage} — fallback на $MODE_INEXACT_ALLOW_WHILE_IDLE"
                )
            } catch (e: Exception) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "Ошибка setExactAndAllowWhileIdle для id=${item.id}: ${e.javaClass.name}: ${e.localizedMessage} — fallback на $MODE_INEXACT_ALLOW_WHILE_IDLE"
                )
            }
        }

        // 3) Неточный allowWhileIdle fallback (если SCHEDULE_EXACT_ALARM не выдан или упали exact-вызовы)
        return try {
            val pi = buildAlarmPendingIntent(item, safeTriggerMs, MODE_INEXACT_ALLOW_WHILE_IDLE)
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, safeTriggerMs, pi)
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Запланировано: id=${item.id} mode=$MODE_INEXACT_ALLOW_WHILE_IDLE requestCode=$requestCode triggerAtMillis=$safeTriggerMs triggerLocal=$formattedTrigger canScheduleExactAlarms=$exactAllowed"
            )
            true
        } catch (fallbackError: Exception) {
            DiagnosticsLogStore.error(
                DIAG_TAG,
                "Ошибка fallback setAndAllowWhileIdle для id=${item.id}: ${fallbackError.javaClass.name}: ${fallbackError.localizedMessage}"
            )
            false
        }
    }

    fun cancel(reminderId: String) {
        val manager = alarmManager ?: return
        val intent = buildExplicitReceiverIntent(reminderId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            ReminderTimeUtils.stableRequestCode(reminderId),
            intent,
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )
        if (pendingIntent != null) {
            runCatching { manager.cancel(pendingIntent) }
            runCatching { pendingIntent.cancel() }
        }
    }

    fun rescheduleAllActive(
        items: List<ReminderItem>,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        var scheduledCount = 0
        items.forEach { item ->
            if (item.isEnabled && schedule(item, nowMillis)) {
                scheduledCount++
            } else {
                cancel(item.id)
            }
        }
        return scheduledCount
    }

    /**
     * Создаёт или проверяет канал уведомлений напоминаний с IMPORTANCE_HIGH.
     * Возвращает актуальную важность канала (на API < 26 — IMPORTANCE_HIGH).
     */
    fun ensureNotificationChannel(): Int =
        ensureUsableNotificationChannel(recreateIfDegraded = false).importance

    /**
     * Проверяет канал уведомлений и при [recreateIfDegraded]=true автоматически создаёт
     * новый канал с новым ID, если старый был заблокирован (`IMPORTANCE_NONE`) или понижен (`< IMPORTANCE_HIGH`).
     */
    fun ensureUsableNotificationChannel(recreateIfDegraded: Boolean = true): NotificationChannelStatus {
        val currentId = getActiveChannelId()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return NotificationChannelStatus(
                channelId = currentId,
                importance = NotificationManager.IMPORTANCE_HIGH,
                isBlocked = false,
                wasRecreated = false
            )
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (nm == null) {
            DiagnosticsLogStore.error(DIAG_TAG, "NotificationManager недоступен")
            return NotificationChannelStatus(
                channelId = currentId,
                importance = NotificationManager.IMPORTANCE_NONE,
                isBlocked = true,
                wasRecreated = false
            )
        }

        val existing = nm.getNotificationChannel(currentId)
        if (existing == null) {
            val createdImportance = createHighImportanceChannel(nm, currentId)
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Создан канал уведомлений channelId=$currentId importance=$createdImportance"
            )
            return NotificationChannelStatus(
                channelId = currentId,
                importance = createdImportance,
                isBlocked = createdImportance == NotificationManager.IMPORTANCE_NONE,
                wasRecreated = false
            )
        }

        val isBlocked = existing.importance == NotificationManager.IMPORTANCE_NONE
        val isDegraded = existing.importance < NotificationManager.IMPORTANCE_DEFAULT
        if (isBlocked || isDegraded) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Канал уведомлений channelId=$currentId заблокирован или понижен (importance=${existing.importance}, isBlocked=$isBlocked)"
            )
            val appCanNotify = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED)
            if (recreateIfDegraded && appCanNotify) {
                val version = prefs.getInt(KEY_CHANNEL_VERSION, 1)
                if (version < MAX_CHANNEL_VERSION) {
                    val nextVersion = version + 1
                    val newId = "${CHANNEL_ID}_v$nextVersion"
                    val newImportance = createHighImportanceChannel(nm, newId)
                    prefs.edit()
                        .putString(KEY_ACTIVE_CHANNEL_ID, newId)
                        .putInt(KEY_CHANNEL_VERSION, nextVersion)
                        .apply()
                    DiagnosticsLogStore.warn(
                        DIAG_TAG,
                        "Пересоздан канал уведомлений: oldChannelId=$currentId -> newChannelId=$newId (importance=$newImportance)"
                    )
                    return NotificationChannelStatus(
                        channelId = newId,
                        importance = newImportance,
                        isBlocked = newImportance == NotificationManager.IMPORTANCE_NONE,
                        wasRecreated = true
                    )
                } else {
                    DiagnosticsLogStore.warn(
                        DIAG_TAG,
                        "Достигнут лимит пересоздания каналов ($MAX_CHANNEL_VERSION), оставляем channelId=$currentId"
                    )
                }
            }
        }

        return NotificationChannelStatus(
            channelId = currentId,
            importance = existing.importance,
            isBlocked = isBlocked,
            wasRecreated = false
        )
    }

    private fun createHighImportanceChannel(nm: NotificationManager, channelId: String): Int {
        val channel = NotificationChannel(
            channelId,
            context.getString(R.string.reminders_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.reminders_channel_description)
            enableVibration(true)
            setShowBadge(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (soundUri != null) {
                setSound(
                    soundUri,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
        }
        nm.createNotificationChannel(channel)
        return nm.getNotificationChannel(channelId)?.importance ?: NotificationManager.IMPORTANCE_HIGH
    }

    /**
     * Возвращает причину, по которой уведомление сейчас не может быть показано, либо null.
     */
    fun getNotificationBlockReason(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                return "POST_NOTIFICATIONS не выдано"
            }
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return "Уведомления отключены в настройках системы"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return "NotificationManager недоступен"
            val channel = nm.getNotificationChannel(getActiveChannelId())
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return "Канал уведомлений ${getActiveChannelId()} отключён в настройках системы (IMPORTANCE_NONE)"
            }
        }
        return null
    }

    fun showNotification(item: ReminderItem): Boolean {
        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val channelStatus = ensureUsableNotificationChannel(recreateIfDegraded = true)
        DiagnosticsLogStore.info(
            DIAG_TAG,
            "Подготовка notify: reminderId=${item.id} channelId=${channelStatus.channelId} areNotificationsEnabled=$notificationsEnabled importance=${channelStatus.importance} isBlocked=${channelStatus.isBlocked} recreated=${channelStatus.wasRecreated}"
        )

        val blockReason = getNotificationBlockReason()
        if (blockReason != null) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Уведомление пропущено для id=${item.id}: $blockReason"
            )
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && channelStatus.isBlocked) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Уведомление пропущено для id=${item.id}: канал ${channelStatus.channelId} отключён (IMPORTANCE_NONE)"
            )
            return false
        }

        val notificationId = ReminderTimeUtils.stableRequestCode(item.id)
        val contentIntent = buildOpenCalendarPendingIntent(notificationId)

        val bodyText = buildString {
            if (item.note.isNotBlank()) {
                append(item.note)
            } else {
                append(ReminderTimeUtils.formatShortDateTime(item.triggerAtMillis))
            }
            if (item.recurrence != RecurrenceRule.ONCE) {
                append(" · ")
                append(item.recurrenceBadge())
            }
        }

        val iconResId = R.drawable.ic_notification_reminder
        val iconEntryName = runCatching { context.resources.getResourceEntryName(iconResId) }
            .getOrDefault("unknown")
        val notification = NotificationCompat.Builder(context, channelStatus.channelId)
            .setSmallIcon(iconResId)
            .setContentTitle(item.title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        DiagnosticsLogStore.info(
            DIAG_TAG,
            "Перед notify(): reminderId=${item.id} notifId=$notificationId iconResId=$iconResId iconName=$iconEntryName channelId=${channelStatus.channelId}"
        )

        return try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                nm.notify(notificationId, notification)
            } else {
                NotificationManagerCompat.from(context).notify(notificationId, notification)
            }
            val activeCount = runCatching { nm?.activeNotifications?.size }.getOrNull()
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Уведомление показано: id=${item.id} notifId=$notificationId iconName=$iconEntryName channelId=${channelStatus.channelId} activeCount=${activeCount ?: -1} title=${item.title}"
            )
            true
        } catch (se: SecurityException) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Не удалось показать уведомление id=${item.id} (SecurityException): ${se.localizedMessage}"
            )
            false
        } catch (e: Exception) {
            DiagnosticsLogStore.error(
                DIAG_TAG,
                "Не удалось показать уведомление id=${item.id}: ${e.javaClass.name}: ${e.localizedMessage}"
            )
            false
        }
    }

    /**
     * Прямой показ тестового уведомления в обход AlarmManager и ReminderRepository.
     * Возвращает пару: (успех, диагностическая причина при неудаче).
     */
    fun showInstantTestNotification(): Pair<Boolean, String?> {
        val now = System.currentTimeMillis()
        val testItem = ReminderItem(
            id = "instant_test_$now",
            title = context.getString(R.string.diagnostics_test_notification_title),
            note = context.getString(R.string.diagnostics_test_notification_body),
            triggerAtMillis = now,
            recurrence = RecurrenceRule.ONCE,
            isEnabled = true,
            createdAtMillis = now
        )
        DiagnosticsLogStore.info(
            DIAG_TAG,
            "Запуск прямого тестового notify() в обход AlarmManager: id=${testItem.id}"
        )
        val shown = showNotification(testItem)
        return if (shown) {
            true to null
        } else {
            val reason = getNotificationBlockReason() ?: "notify() завершился с ошибкой (см. лог)"
            false to reason
        }
    }

    private fun buildExplicitReceiverIntent(reminderId: String): Intent =
        Intent(context, ReminderReceiver::class.java).apply {
            component = ComponentName(context, ReminderReceiver::class.java)
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_REMINDER_ID, reminderId)
        }

    private fun buildAlarmPendingIntent(
        item: ReminderItem,
        scheduledAtMillis: Long,
        mode: String
    ): PendingIntent {
        val intent = buildExplicitReceiverIntent(item.id).apply {
            putExtra(EXTRA_SCHEDULED_AT_MILLIS, scheduledAtMillis)
            putExtra(EXTRA_ALARM_MODE, mode)
            putExtra(EXTRA_REMINDER_TITLE, item.title)
            putExtra(EXTRA_REMINDER_NOTE, item.note)
            putExtra(EXTRA_REMINDER_RECURRENCE, item.recurrence.id)
            putExtra(EXTRA_REMINDER_INTERVAL, item.intervalValue)
        }
        return PendingIntent.getBroadcast(
            context,
            ReminderTimeUtils.stableRequestCode(item.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOpenCalendarPendingIntent(requestCode: Int): PendingIntent {
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_CALENDAR, true)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val CHANNEL_ID = "ai_diary_reminders"
        const val ACTION_FIRE_REMINDER = "com.example.action.FIRE_REMINDER"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val EXTRA_OPEN_CALENDAR = "extra_open_calendar"
        const val EXTRA_SCHEDULED_AT_MILLIS = "extra_scheduled_at_millis"
        const val EXTRA_ALARM_MODE = "extra_alarm_mode"
        const val EXTRA_REMINDER_TITLE = "extra_reminder_title"
        const val EXTRA_REMINDER_NOTE = "extra_reminder_note"
        const val EXTRA_REMINDER_RECURRENCE = "extra_reminder_recurrence"
        const val EXTRA_REMINDER_INTERVAL = "extra_reminder_interval"
        const val MODE_EXACT_ALARM_CLOCK = "EXACT_ALARM_CLOCK"
        const val MODE_EXACT_ALLOW_WHILE_IDLE = "EXACT_ALLOW_WHILE_IDLE"
        const val MODE_INEXACT_ALLOW_WHILE_IDLE = "INEXACT_ALLOW_WHILE_IDLE"
        private const val SHOW_INTENT_REQUEST_MASK = 0x3FFFFFFF
        private const val PREFS_NAME = "reminders_scheduler_prefs"
        private const val KEY_ACTIVE_CHANNEL_ID = "active_channel_id"
        private const val KEY_CHANNEL_VERSION = "active_channel_version"
        private const val MAX_CHANNEL_VERSION = 20
        private const val DIAG_TAG = "ReminderScheduler"
    }
}
