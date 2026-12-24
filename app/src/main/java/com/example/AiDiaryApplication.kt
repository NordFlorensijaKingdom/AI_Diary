package com.example

import android.app.Application

/**
 * Точка входа процесса приложения.
 * Гарантирует создание канала уведомлений напоминаний до любых фоновых срабатываний AlarmManager.
 */
class AiDiaryApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val scheduler = ReminderScheduler(this)
        val importance = scheduler.ensureNotificationChannel()
        DiagnosticsLogStore.info(
            "AiDiaryApplication",
            "Канал уведомлений ${scheduler.getActiveChannelId()} проверен при старте процесса (importance=$importance)"
        )
    }
}
