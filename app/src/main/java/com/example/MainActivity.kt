package com.example

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.ChatScreen
import com.example.ui.DiagnosticsScreen
import com.example.ui.DiaryEditorDialog
import com.example.ui.RemindersCalendarScreen
import com.example.ui.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.resolveDarkTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val chatViewModel: ChatViewModel by viewModels()
    private var lastStoragePermissionState: Boolean? = null
    private var lastPermissionsSummary: String? = null
    private var pendingOpenCalendarFromIntent by mutableStateOf(false)

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        lastStoragePermissionState = chatViewModel.hasStoragePermission()
        chatViewModel.onStoragePermissionChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val uiState by chatViewModel.uiState.collectAsStateWithLifecycle()
            val isDarkTheme = resolveDarkTheme(uiState.themeMode)
            var lastAppliedDarkTheme by remember { mutableStateOf<Boolean?>(null) }

            LaunchedEffect(isDarkTheme) {
                if (lastAppliedDarkTheme == isDarkTheme) return@LaunchedEffect
                lastAppliedDarkTheme = isDarkTheme
                if (isDarkTheme) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    )
                }
            }

            MyApplicationTheme(
                darkTheme = isDarkTheme,
                customThemeOverrides = uiState.customThemeOverrides
            ) {
                val snackbarHostState = remember { SnackbarHostState() }
                val uiScope = rememberCoroutineScope()
                var showSettings by rememberSaveable { mutableStateOf(false) }
                var showCalendar by rememberSaveable {
                    mutableStateOf(intent?.getBooleanExtra(ReminderScheduler.EXTRA_OPEN_CALENDAR, false) == true)
                }
                var showDiagnostics by rememberSaveable { mutableStateOf(false) }
                var showDiaryDialog by rememberSaveable { mutableStateOf(false) }
                val diagnosticsSnapshot by DiagnosticsLogStore.state.collectAsStateWithLifecycle()
                val reminders by chatViewModel.reminders.collectAsStateWithLifecycle()
                val pendingNotifPerm by chatViewModel.pendingNotificationPermissionRequest.collectAsStateWithLifecycle()

                val appPermsPrefs = remember {
                    getSharedPreferences(APP_PERMS_PREFS, MODE_PRIVATE)
                }

                fun showNotificationSettingsSnackbar(message: String) {
                    uiScope.launch {
                        val result = snackbarHostState.showSnackbar(
                            message = message,
                            actionLabel = getString(R.string.diagnostics_notif_settings_action),
                            duration = SnackbarDuration.Long
                        )
                        if (result == SnackbarResult.ActionPerformed) {
                            openAppNotificationSettings()
                        }
                    }
                }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    appPermsPrefs.edit()
                        .putBoolean(KEY_HAS_REQUESTED_POST_NOTIFICATIONS, true)
                        .apply()
                    val statusAfter = chatViewModel.getReminderPermissionsStatus()
                    lastPermissionsSummary = statusAfter.formatCompactSummary()
                    if (granted) {
                        DiagnosticsLogStore.info(
                            "Notifications",
                            "Разрешение POST_NOTIFICATIONS выдано пользователем (${statusAfter.formatCompactSummary()})"
                        )
                        if (!statusAfter.notificationsEnabled) {
                            showNotificationSettingsSnackbar(
                                getString(R.string.diagnostics_notif_all_disabled_notice)
                            )
                        }
                    } else {
                        DiagnosticsLogStore.warn(
                            "Notifications",
                            "Разрешение POST_NOTIFICATIONS отклонено пользователем (${statusAfter.formatCompactSummary()})"
                        )
                        showNotificationSettingsSnackbar(
                            getString(R.string.calendar_notifications_denied)
                        )
                    }
                }

                fun ensureNotificationPermissionIfNeeded(openSettingsIfPermanentlyDenied: Boolean = false) {
                    val status = chatViewModel.getReminderPermissionsStatus()
                    val summary = status.formatCompactSummary()
                    if (lastPermissionsSummary != summary) {
                        lastPermissionsSummary = summary
                        if (status.canPostNotifications) {
                            DiagnosticsLogStore.info("Notifications", "Статус разрешений: $summary")
                        } else {
                            DiagnosticsLogStore.warn("Notifications", "Статус разрешений: $summary")
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            val hasRequested = appPermsPrefs.getBoolean(KEY_HAS_REQUESTED_POST_NOTIFICATIONS, false)
                            val canShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                                this@MainActivity,
                                Manifest.permission.POST_NOTIFICATIONS
                            )
                            val isPermanentlyDenied = hasRequested && !canShowRationale
                            if (isPermanentlyDenied) {
                                DiagnosticsLogStore.warn(
                                    "Notifications",
                                    "POST_NOTIFICATIONS отклонено навсегда — требуется включить в настройках системы"
                                )
                                if (openSettingsIfPermanentlyDenied) {
                                    openAppNotificationSettings()
                                } else {
                                    showNotificationSettingsSnackbar(
                                        getString(R.string.calendar_notifications_denied)
                                    )
                                }
                            } else {
                                runCatching {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }.onFailure { err ->
                                    DiagnosticsLogStore.error(
                                        "Notifications",
                                        "Не удалось запросить POST_NOTIFICATIONS: ${err.javaClass.name}: ${err.localizedMessage}"
                                    )
                                }
                            }
                            return
                        }
                    }

                    if (!status.notificationsEnabled) {
                        if (openSettingsIfPermanentlyDenied) {
                            openAppNotificationSettings()
                        } else {
                            showNotificationSettingsSnackbar(
                                getString(R.string.diagnostics_notif_all_disabled_notice)
                            )
                        }
                    }
                }

                // Обязательная проверка и запрос разрешения на уведомления при запуске приложения
                LaunchedEffect(Unit) {
                    ensureNotificationPermissionIfNeeded()
                }

                LaunchedEffect(pendingOpenCalendarFromIntent) {
                    if (pendingOpenCalendarFromIntent) {
                        pendingOpenCalendarFromIntent = false
                        showSettings = false
                        showDiagnostics = false
                        showCalendar = true
                        chatViewModel.loadRemindersForCalendar()
                        DiagnosticsLogStore.info("Notifications", "Открыт календарь по нажатию на уведомление (onNewIntent)")
                    }
                }

                LaunchedEffect(pendingNotifPerm) {
                    if (pendingNotifPerm) {
                        chatViewModel.consumeNotificationPermissionRequest()
                        ensureNotificationPermissionIfNeeded()
                    }
                }

                LaunchedEffect(showCalendar) {
                    if (showCalendar) {
                        chatViewModel.loadRemindersForCalendar()
                        ensureNotificationPermissionIfNeeded()
                    }
                }

                LaunchedEffect(uiState.developerModeEnabled) {
                    if (!uiState.developerModeEnabled && showDiagnostics) {
                        showDiagnostics = false
                    }
                }

                fun launchSafely(action: () -> Unit) {
                    try {
                        action()
                    } catch (_: ActivityNotFoundException) {
                        uiScope.launch {
                            snackbarHostState.showSnackbar("На устройстве не найден системный выборщик файлов")
                        }
                    } catch (e: Exception) {
                        uiScope.launch {
                            snackbarHostState.showSnackbar(
                                "Не удалось открыть выборщик: ${e.localizedMessage ?: "ошибка"}"
                            )
                        }
                    }
                }

                val openModelLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri ->
                    if (uri != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        }
                        chatViewModel.onModelFileSelected(uri)
                    }
                }

                val openAttachmentsLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenMultipleDocuments()
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        chatViewModel.onAttachmentFilesSelected(uris)
                    }
                }

                val exportDiaryLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.CreateDocument("text/plain")
                ) { uri ->
                    if (uri != null) {
                        chatViewModel.exportCurrentDiaryToUri(uri)
                    }
                }

                if (showDiagnostics && uiState.developerModeEnabled) {
                    DiagnosticsScreen(
                        snapshot = diagnosticsSnapshot,
                        onBack = { showDiagnostics = false },
                        onClearLogs = chatViewModel::clearDiagnosticsLogs,
                        snackbarHostState = snackbarHostState,
                        onTestNotificationNow = chatViewModel::sendInstantTestNotification
                    )
                } else if (showCalendar) {
                    RemindersCalendarScreen(
                        reminders = reminders,
                        userNotice = uiState.userNotice,
                        onNoticeShown = chatViewModel::consumeNotice,
                        onBack = { showCalendar = false },
                        onAddReminder = { title, note, triggerMs, recurrence ->
                            chatViewModel.addManualReminder(title, note, triggerMs, recurrence)
                        },
                        onUpdateReminder = { id, title, note, triggerMs, recurrence, isEnabled ->
                            chatViewModel.updateReminder(id, title, note, triggerMs, recurrence, isEnabled = isEnabled)
                        },
                        onToggleReminder = chatViewModel::toggleReminder,
                        onDeleteReminder = chatViewModel::deleteReminder,
                        onDeleteInactiveReminders = chatViewModel::deleteInactiveReminders,
                        snackbarHostState = snackbarHostState
                    )
                } else if (showSettings) {
                    SettingsScreen(
                        uiState = uiState,
                        onBack = { showSettings = false },
                        onChangeTheme = chatViewModel::setThemeMode,
                        onSetCustomThemeColor = chatViewModel::setCustomThemeColor,
                        onResetCustomThemeColors = chatViewModel::resetCustomThemeColors,
                        onChangeStreamRenderMode = chatViewModel::setStreamRenderMode,
                        onPinChat = chatViewModel::setPinnedChat,
                        onPickModel = {
                            launchSafely { openModelLauncher.launch(arrayOf("*/*")) }
                        },
                        onRequestStoragePermission = ::requestStorageAccess,
                        onSelectModelPath = { path ->
                            chatViewModel.loadModelByPath(path)
                        },
                        onDeleteInstalledModel = chatViewModel::deleteInstalledModel,
                        onRefreshDownloads = chatViewModel::refreshDownloads,
                        onChangeBackendPreference = chatViewModel::setBackendPreference,
                        onChangeMaxNumTokens = chatViewModel::setMaxNumTokensPreference,
                        onChangeDeveloperMode = chatViewModel::setDeveloperModeEnabled,
                        onChangeShowCompactMetrics = chatViewModel::setShowCompactMetricsStrip,
                        onOpenDiagnostics = {
                            showSettings = false
                            showDiagnostics = true
                        },
                        onNoticeShown = chatViewModel::consumeNotice,
                        snackbarHostState = snackbarHostState,
                        onGetPermissionsStatus = chatViewModel::getReminderPermissionsStatus,
                        onRequestNotificationPermission = {
                            ensureNotificationPermissionIfNeeded(openSettingsIfPermanentlyDenied = true)
                        },
                        onOpenNotificationSettings = ::openAppNotificationSettings,
                        onOpenExactAlarmSettings = ::openExactAlarmSettings,
                        onOpenBatterySettings = ::openBatteryOptimizationSettings
                    )
                } else {
                    ChatScreen(
                        uiState = uiState,
                        onOpenSettings = {
                            chatViewModel.refreshDownloads()
                            showSettings = true
                        },
                        onOpenCalendar = {
                            chatViewModel.loadRemindersForCalendar()
                            showCalendar = true
                        },
                        onOpenDiagnostics = {
                            showDiagnostics = true
                        },
                        onCreateChat = chatViewModel::createNewChat,
                        onSelectChat = chatViewModel::selectChat,
                        onRenameChat = chatViewModel::renameChat,
                        onPinChat = chatViewModel::setPinnedChat,
                        onDeleteChat = chatViewModel::deleteChat,
                        onSendMessage = chatViewModel::sendMessage,
                        onStopGeneration = chatViewModel::stopGeneration,
                        onAttachFiles = {
                            launchSafely { openAttachmentsLauncher.launch(DOCUMENT_MIME_TYPES) }
                        },
                        onRemoveAttachment = chatViewModel::removePendingAttachment,
                        onToggleThinking = chatViewModel::setThinkingEnabled,
                        onSelectInstalledModel = { path ->
                            chatViewModel.loadModelByPath(path)
                        },
                        onOpenDiary = {
                            chatViewModel.refreshDiaryFromDisk()
                            showDiaryDialog = true
                        },
                        onUpdateDiaryNow = {
                            chatViewModel.updateDiaryNow(isAuto = false)
                        },
                        onClearChat = chatViewModel::clearChat,
                        onNoticeShown = chatViewModel::consumeNotice,
                        snackbarHostState = snackbarHostState
                    )
                }

                if (showDiaryDialog) {
                    DiaryEditorDialog(
                        chatTitle = uiState.activeChat?.title ?: "Текущий",
                        diaryState = uiState.diaryState,
                        diaryEnabled = uiState.activeDiaryEnabled,
                        remindersEnabled = uiState.activeRemindersEnabled,
                        activeReadType = uiState.activeReadType,
                        activeRolePrompt = uiState.activeRolePrompt,
                        messagesSinceUpdate = uiState.messagesSinceDiaryUpdate,
                        autoUpdateThreshold = uiState.autoUpdateThreshold,
                        canRunModelUpdate = uiState.modelState is ModelState.Ready &&
                            uiState.messages.any { it.sender == Sender.USER || it.sender == Sender.ASSISTANT },
                        onChangeDiaryEnabled = chatViewModel::setChatDiaryEnabled,
                        onChangeRemindersEnabled = chatViewModel::setChatRemindersEnabled,
                        onChangeReadType = chatViewModel::setChatDiaryReadType,
                        onChangeRolePrompt = chatViewModel::setChatRolePrompt,
                        onChangeAutoUpdateThreshold = chatViewModel::setAutoUpdateThreshold,
                        onSelectDiaryFile = chatViewModel::selectDiaryFile,
                        onVerifyIntegrity = chatViewModel::verifyDiaryIntegrity,
                        onReindexDiary = chatViewModel::reindexCurrentDiary,
                        onExportDiary = {
                            val suggested = "ai_diary_${uiState.activeReadType.id}.txt"
                            launchSafely { exportDiaryLauncher.launch(suggested) }
                        },
                        onClearDiary = chatViewModel::clearCurrentDiary,
                        onDismiss = { showDiaryDialog = false },
                        onUpdateNow = { chatViewModel.updateDiaryNow(isAuto = false) }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(ReminderScheduler.EXTRA_OPEN_CALENDAR, false)) {
            pendingOpenCalendarFromIntent = true
        }
    }

    override fun onResume() {
        super.onResume()
        val granted = chatViewModel.hasStoragePermission()
        if (lastStoragePermissionState != granted) {
            lastStoragePermissionState = granted
            chatViewModel.onStoragePermissionChanged()
        }
        val permStatus = chatViewModel.getReminderPermissionsStatus()
        val summary = permStatus.formatCompactSummary()
        if (lastPermissionsSummary != summary) {
            lastPermissionsSummary = summary
            if (permStatus.canPostNotifications) {
                DiagnosticsLogStore.info("Notifications", "Статус разрешений (onResume): $summary")
            } else {
                DiagnosticsLogStore.warn("Notifications", "Статус разрешений (onResume): $summary")
            }
        }
    }

    private fun openAppNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        }
    }

    private fun openExactAlarmSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:$packageName")
            )
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        }
    }

    private fun openBatteryOptimizationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val isSeverePressure = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // На API 34+ TRIM_MEMORY_BACKGROUND (40) приходит при обычном сворачивании приложения — не выгружаем модель без реального дефицита ОЗУ
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        } else {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        }
        if (isSeverePressure) {
            chatViewModel.onSevereMemoryPressure()
        }
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val appIntent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(appIntent)
            } catch (_: Exception) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        } else {
            runCatching {
                legacyStoragePermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
    }

    companion object {
        private const val APP_PERMS_PREFS = "app_permissions_prefs"
        private const val KEY_HAS_REQUESTED_POST_NOTIFICATIONS = "has_requested_post_notifications"
        private val DOCUMENT_MIME_TYPES = arrayOf(
            "text/plain",
            "text/csv",
            "text/comma-separated-values",
            "text/tab-separated-values",
            "application/csv",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.oasis.opendocument.text",
            "application/vnd.ms-excel",
            "application/x-excel",
            "application/x-msexcel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/zip",
            "application/octet-stream"
        )
    }
}
