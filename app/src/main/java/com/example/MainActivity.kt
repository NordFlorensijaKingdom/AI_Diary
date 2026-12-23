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
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    if (!granted) {
                        uiScope.launch {
                            snackbarHostState.showSnackbar(
                                getString(R.string.calendar_notifications_denied)
                            )
                        }
                    }
                }

                fun ensureNotificationPermissionIfNeeded() {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            runCatching {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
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
                        snackbarHostState = snackbarHostState
                    )
                } else if (showCalendar) {
                    RemindersCalendarScreen(
                        reminders = reminders,
                        canScheduleExactAlarms = chatViewModel.canScheduleExactAlarms(),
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
                        snackbarHostState = snackbarHostState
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
                        activeReadType = uiState.activeReadType,
                        activeRolePrompt = uiState.activeRolePrompt,
                        messagesSinceUpdate = uiState.messagesSinceDiaryUpdate,
                        autoUpdateThreshold = uiState.autoUpdateThreshold,
                        canRunModelUpdate = uiState.modelState is ModelState.Ready &&
                            uiState.messages.any { it.sender == Sender.USER || it.sender == Sender.ASSISTANT },
                        onChangeDiaryEnabled = chatViewModel::setChatDiaryEnabled,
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

    override fun onResume() {
        super.onResume()
        val granted = chatViewModel.hasStoragePermission()
        if (lastStoragePermissionState != granted) {
            lastStoragePermissionState = granted
            chatViewModel.onStoragePermissionChanged()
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
