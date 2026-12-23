package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Принимает срабатывание AlarmManager, показывает уведомление и
 * перепланирует следующий триггер для периодических напоминаний.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderScheduler.ACTION_FIRE_REMINDER) return
        val reminderId = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID).orEmpty()
        if (reminderId.isBlank()) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repository = ReminderRepository(appContext)
                val scheduler = ReminderScheduler(appContext)
                val item = repository.getById(reminderId) ?: return@launch
                if (!item.isEnabled) return@launch

                scheduler.showNotification(item)

                val now = System.currentTimeMillis()
                if (item.recurrence == RecurrenceRule.ONCE) {
                    repository.toggleEnabled(item.id, enabled = false)
                } else {
                    val nextTrigger = ReminderTimeUtils.computeNextTriggerMillis(
                        baseMillis = item.triggerAtMillis,
                        recurrence = item.recurrence,
                        intervalValue = item.intervalValue,
                        afterMillis = now
                    )
                    if (nextTrigger != null) {
                        val updated = item.copy(triggerAtMillis = nextTrigger, isEnabled = true)
                        repository.update(updated)
                        scheduler.schedule(updated, now)
                    } else {
                        repository.toggleEnabled(item.id, enabled = false)
                    }
                }
            } catch (e: Exception) {
                DiagnosticsLogStore.warn(
                    "ReminderReceiver",
                    "Ошибка обработки срабатывания напоминания: ${e.localizedMessage}"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * Восстанавливает активные напоминания в AlarmManager после перезагрузки устройства.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repository = ReminderRepository(appContext)
                val scheduler = ReminderScheduler(appContext)
                val now = System.currentTimeMillis()
                val all = repository.getAll()
                var rescheduled = 0
                all.forEach { item ->
                    if (!item.isEnabled) return@forEach
                    if (item.recurrence == RecurrenceRule.ONCE) {
                        if (item.triggerAtMillis > now) {
                            if (scheduler.schedule(item, now)) rescheduled++
                        } else {
                            repository.toggleEnabled(item.id, enabled = false)
                        }
                    } else {
                        val nextTrigger = if (item.triggerAtMillis > now) {
                            item.triggerAtMillis
                        } else {
                            ReminderTimeUtils.computeNextTriggerMillis(
                                baseMillis = item.triggerAtMillis,
                                recurrence = item.recurrence,
                                intervalValue = item.intervalValue,
                                afterMillis = now
                            )
                        }
                        if (nextTrigger != null) {
                            val updated = if (nextTrigger != item.triggerAtMillis) {
                                item.copy(triggerAtMillis = nextTrigger).also { repository.update(it) }
                            } else {
                                item
                            }
                            if (scheduler.schedule(updated, now)) rescheduled++
                        }
                    }
                }
                DiagnosticsLogStore.info("BootReceiver", "Перепланировано напоминаний: $rescheduled")
            } catch (e: Exception) {
                DiagnosticsLogStore.warn(
                    "BootReceiver",
                    "Ошибка восстановления напоминаний после загрузки: ${e.localizedMessage}"
                )
            } finally {
                pendingResult.finish()
            }
        }
    }
}
