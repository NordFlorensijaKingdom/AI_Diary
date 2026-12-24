package com.example

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Принимает срабатывание AlarmManager:
 * 1) Сразу логирует вход `[ReminderReceiver] onReceive triggered`.
 * 2) Показывает уведомление В ПЕРВУЮ ОЧЕРЕДЬ (до обращения к ReminderRepository, если заголовок есть в Intent).
 * 3) В фоне (goAsync + Dispatchers.IO) отключает ONCE или перепланирует периодические напоминания.
 * 4) Гарантированно вызывает pendingResult.finish() строго в finally.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val reminderId = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_ID).orEmpty()
        val entryLog = "[ReminderReceiver] onReceive triggered: intent=$intent reminderId=$reminderId"
        Log.i(DIAG_TAG, entryLog)
        DiagnosticsLogStore.info(DIAG_TAG, entryLog)

        if (intent.action != ReminderScheduler.ACTION_FIRE_REMINDER) {
            DiagnosticsLogStore.warn(
                DIAG_TAG,
                "Игнорирован broadcast с неожиданным action=${intent.action}"
            )
            return
        }
        if (reminderId.isBlank()) {
            DiagnosticsLogStore.warn(DIAG_TAG, "Получен broadcast без extra_reminder_id — пропущено")
            return
        }

        val actualAt = System.currentTimeMillis()
        val intentScheduledAt = intent.getLongExtra(ReminderScheduler.EXTRA_SCHEDULED_AT_MILLIS, 0L)
        val alarmMode = intent.getStringExtra(ReminderScheduler.EXTRA_ALARM_MODE).orEmpty().ifBlank { "unknown" }
        val intentTitle = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_TITLE).orEmpty().trim()
        val intentNote = intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_NOTE).orEmpty()
        val intentRecurrence = RecurrenceRule.fromId(
            intent.getStringExtra(ReminderScheduler.EXTRA_REMINDER_RECURRENCE)
        )
        val intentInterval = intent.getIntExtra(ReminderScheduler.EXTRA_REMINDER_INTERVAL, 1).coerceAtLeast(1)

        val appContext = context.applicationContext
        val scheduler = ReminderScheduler(appContext)
        val processState = scheduler.getProcessStateLabel()
        val scheduledAtPreview = if (intentScheduledAt > 0L) intentScheduledAt else actualAt
        val deltaSecPreview = (actualAt - scheduledAtPreview) / 1000L

        // Показываем уведомление В ПЕРВУЮ ОЧЕРЕДЬ, до чтения ReminderRepository и перепланирования
        var notifiedImmediately = false
        if (intentTitle.isNotBlank()) {
            val fastItem = ReminderItem(
                id = reminderId,
                title = intentTitle,
                note = intentNote,
                triggerAtMillis = scheduledAtPreview,
                recurrence = intentRecurrence,
                intervalValue = intentInterval,
                isEnabled = true
            )
            DiagnosticsLogStore.info(
                DIAG_TAG,
                "Немедленный показ: id=$reminderId scheduledAt=$scheduledAtPreview actualAt=$actualAt deltaSec=$deltaSecPreview processState=$processState mode=$alarmMode"
            )
            val shown = scheduler.showNotification(fastItem)
            notifiedImmediately = true
            if (!shown) {
                DiagnosticsLogStore.warn(
                    DIAG_TAG,
                    "Немедленный показ id=$reminderId не удался (см. ReminderScheduler)"
                )
            }
        }

        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                val repository = ReminderRepository.getInstance(appContext)
                val item = try {
                    repository.getById(reminderId)
                } catch (e: Exception) {
                    DiagnosticsLogStore.error(
                        DIAG_TAG,
                        "Ошибка чтения репозитория для напоминания id=$reminderId: ${e.javaClass.name}: ${e.localizedMessage}"
                    )
                    return@launch
                }

                if (item == null) {
                    DiagnosticsLogStore.warn(
                        DIAG_TAG,
                        "Напоминание id=$reminderId не найдено в репозитории (notifiedImmediately=$notifiedImmediately actualAt=$actualAt processState=$processState)"
                    )
                    return@launch
                }

                val scheduledAt = if (intentScheduledAt > 0L) intentScheduledAt else item.triggerAtMillis
                val deltaSec = (actualAt - scheduledAt) / 1000L
                DiagnosticsLogStore.info(
                    DIAG_TAG,
                    "Сработало: id=${item.id} scheduledAt=$scheduledAt actualAt=$actualAt deltaSec=$deltaSec processState=$processState mode=$alarmMode enabled=${item.isEnabled} notifiedImmediately=$notifiedImmediately"
                )

                if (!notifiedImmediately) {
                    if (!item.isEnabled) {
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "Напоминание id=$reminderId отключено — уведомление не показано"
                        )
                        return@launch
                    }
                    val shown = scheduler.showNotification(item)
                    if (!shown) {
                        DiagnosticsLogStore.warn(
                            DIAG_TAG,
                            "Срабатывание id=${item.id} обработано без показа уведомления (см. ReminderScheduler)"
                        )
                    }
                }

                val now = System.currentTimeMillis()
                if (!item.isEnabled) {
                    DiagnosticsLogStore.info(
                        DIAG_TAG,
                        "Напоминание id=${item.id} уже отключено — перепланирование пропущено"
                    )
                    return@launch
                }
                if (item.recurrence == RecurrenceRule.ONCE) {
                    repository.toggleEnabled(item.id, enabled = false)
                    DiagnosticsLogStore.info(
                        DIAG_TAG,
                        "Одноразовое напоминание id=${item.id} отключено после срабатывания"
                    )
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
                        val rescheduled = scheduler.schedule(updated, now)
                        DiagnosticsLogStore.info(
                            DIAG_TAG,
                            "Повтор id=${item.id} (${item.recurrence.id}): следующий запуск ${ReminderTimeUtils.formatShortDateTime(nextTrigger)}, scheduled=$rescheduled"
                        )
                    } else {
                        repository.toggleEnabled(item.id, enabled = false)
                        DiagnosticsLogStore.warn(
                            DIAG_TAG,
                            "Не удалось вычислить следующий запуск для id=${item.id} — напоминание отключено"
                        )
                    }
                }
            } catch (e: Exception) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "Ошибка обработки срабатывания напоминания id=$reminderId: ${e.javaClass.name}: ${e.localizedMessage}"
                )
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    companion object {
        private const val DIAG_TAG = "ReminderReceiver"
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/**
 * Восстанавливает активные напоминания в AlarmManager после перезагрузки устройства.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        bootScope.launch {
            try {
                val scheduler = ReminderScheduler(appContext)
                scheduler.ensureUsableNotificationChannel(recreateIfDegraded = false)

                val repository = ReminderRepository.getInstance(appContext)
                val all = try {
                    repository.getAll()
                } catch (e: Exception) {
                    DiagnosticsLogStore.error(
                        DIAG_TAG,
                        "Ошибка чтения напоминаний при загрузке устройства: ${e.localizedMessage}"
                    )
                    return@launch
                }

                val now = System.currentTimeMillis()
                var rescheduled = 0
                var disabledExpired = 0
                var failed = 0
                all.forEach { item ->
                    if (!item.isEnabled) return@forEach
                    if (item.recurrence == RecurrenceRule.ONCE) {
                        if (item.triggerAtMillis > now) {
                            if (scheduler.schedule(item, now)) rescheduled++ else failed++
                        } else {
                            repository.toggleEnabled(item.id, enabled = false)
                            disabledExpired++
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
                            if (scheduler.schedule(updated, now)) rescheduled++ else failed++
                        } else {
                            repository.toggleEnabled(item.id, enabled = false)
                            disabledExpired++
                        }
                    }
                }
                DiagnosticsLogStore.info(
                    DIAG_TAG,
                    "Восстановление после загрузки: перепланировано=$rescheduled, отключено истёкших=$disabledExpired, ошибок=$failed"
                )
            } catch (e: Exception) {
                DiagnosticsLogStore.error(
                    DIAG_TAG,
                    "Ошибка восстановления напоминаний после загрузки: ${e.localizedMessage}"
                )
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    companion object {
        private const val DIAG_TAG = "BootReceiver"
        private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
