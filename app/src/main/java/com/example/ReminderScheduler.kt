package com.example

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Планировщик локальных напоминаний на базе AlarmManager + NotificationCompat.
 * Поддерживает безопасный fallback на setAndAllowWhileIdle, если точные будильники недоступны.
 */
class ReminderScheduler(private val context: Context) {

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

    fun schedule(item: ReminderItem, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!item.isEnabled) {
            cancel(item.id)
            return false
        }
        val manager = alarmManager ?: return false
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
                return false
            }
        }

        val pendingIntent = buildAlarmPendingIntent(item.id)
        return try {
            if (canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pendingIntent)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pendingIntent)
            }
            true
        } catch (se: SecurityException) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Нет разрешения на точный будильник, используем fallback: ${se.localizedMessage}"
            )
            runCatching {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pendingIntent)
                true
            }.getOrDefault(false)
        } catch (e: Exception) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Ошибка планирования напоминания ${item.id}: ${e.localizedMessage}"
            )
            false
        }
    }

    fun cancel(reminderId: String) {
        val manager = alarmManager ?: return
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_REMINDER_ID, reminderId)
        }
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

    fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.reminders_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.reminders_channel_description)
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
        }
    }

    fun showNotification(item: ReminderItem) {
        ensureNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                DiagnosticsLogStore.warn(DIAG_TAG, "POST_NOTIFICATIONS не выдано — уведомление пропущено")
                return
            }
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            DiagnosticsLogStore.warn(DIAG_TAG, "Уведомления отключены в настройках системы")
            return
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_CALENDAR, true)
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            ReminderTimeUtils.stableRequestCode(item.id),
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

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

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(item.title)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()

        try {
            NotificationManagerCompat.from(context)
                .notify(ReminderTimeUtils.stableRequestCode(item.id), notification)
        } catch (se: SecurityException) {
            DiagnosticsLogStore.warn(DIAG_TAG, "Не удалось показать уведомление: ${se.localizedMessage}")
        }
    }

    private fun buildAlarmPendingIntent(reminderId: String): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_REMINDER
            putExtra(EXTRA_REMINDER_ID, reminderId)
        }
        return PendingIntent.getBroadcast(
            context,
            ReminderTimeUtils.stableRequestCode(reminderId),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val CHANNEL_ID = "ai_diary_reminders"
        const val ACTION_FIRE_REMINDER = "com.example.action.FIRE_REMINDER"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
        const val EXTRA_OPEN_CALENDAR = "extra_open_calendar"
        private const val DIAG_TAG = "ReminderScheduler"
    }
}
