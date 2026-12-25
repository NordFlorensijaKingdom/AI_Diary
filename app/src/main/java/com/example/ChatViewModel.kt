package com.example

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

/**
 * Управляет чатами (каждый со своими иерархическими дневниками),
 * настройками темы/роли/автообновления, безопасным конвейером документов (до 500 000 симв.),
 * фоновым воркером дневника и движком LiteRT-LM.
 */
class ChatViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle
) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val llmManager = LocalLlmManager(appContext)
    private val diaryStorage = DiaryStorage(appContext)
    private val chatStore = ChatStore(appContext, diaryStorage)
    private val diaryWorker = DiaryBackgroundWorker(diaryStorage, llmManager)
    private val safeDocumentRunner = SafeDocumentRunner(diaryStorage, llmManager)
    private val reminderRepository = ReminderRepository.getInstance(appContext)
    private val reminderScheduler = ReminderScheduler(appContext)

    val reminders: StateFlow<List<ReminderItem>> = reminderRepository.remindersFlow
    private val _pendingNotificationPermissionRequest = MutableStateFlow(false)
    val pendingNotificationPermissionRequest: StateFlow<Boolean> =
        _pendingNotificationPermissionRequest.asStateFlow()

    private var pendingModelPath: String?
        get() = savedStateHandle.get<String>(STATE_PENDING_MODEL_PATH)
        set(value) { savedStateHandle[STATE_PENDING_MODEL_PATH] = value }

    private var pendingModelUri: Uri?
        get() = savedStateHandle.get<String>(STATE_PENDING_MODEL_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() }
        set(value) { savedStateHandle[STATE_PENDING_MODEL_URI] = value?.toString() }

    private var generationJob: Job? = null
    private var selectChatJob: Job? = null
    private var loadDiaryJob: Job? = null
    private var thinkingDebounceJob: Job? = null
    private var generationCounter = 0L
    @Volatile
    private var activeGenerationId = 0L
    @Volatile
    private var activeGenerationChatId: String? = null
    @Volatile
    private var isModelSwitching = false
    private val diaryCounterMutex = Mutex()
    private val chatWriteMutex = Mutex()
    @Volatile
    private var lastStopRequestMs = -1L
    private val updatingChatIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val pendingConsolidationChatIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private val _uiState = MutableStateFlow(
        ChatUiState(
            themeMode = ThemeMode.fromId(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.id)),
            customThemeOverrides = com.example.ui.theme.CustomThemeOverrides.deserialize(
                prefs.getString(KEY_CUSTOM_THEME_OVERRIDES, null)
            ),
            streamRenderMode = llmManager.getStreamRenderMode(),
            backendPreference = llmManager.getBackendPreference(),
            maxNumTokensPreference = llmManager.getMaxNumTokensPreference(),
            requestedMaxNumTokens = llmManager.getMaxNumTokensPreference(),
            activeMaxNumTokens = llmManager.getMaxNumTokensPreference(),
            autoUpdateThreshold = normalizeThreshold(
                prefs.getInt(KEY_AUTO_UPDATE_THRESHOLD, DEFAULT_AUTO_UPDATE_THRESHOLD)
            ),
            thinkingEnabled = prefs.getBoolean(KEY_THINKING_ENABLED, false),
            discoveredThinkingModelPaths = llmManager.getDiscoveredThinkingModelPaths(),
            developerModeEnabled = prefs.getBoolean(KEY_DEVELOPER_MODE, false),
            showCompactMetricsStrip = prefs.getBoolean(KEY_SHOW_COMPACT_METRICS, false),
            lastInferenceMetrics = DiagnosticsLogStore.state.value.lastMetrics,
            hasStoragePermission = llmManager.hasStoragePermission()
        )
    )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            DiagnosticsLogStore.state
                .map { it.lastMetrics }
                .distinctUntilChanged()
                .collect { lastMetrics ->
                    _uiState.update { it.copy(lastInferenceMetrics = lastMetrics) }
                }
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { llmManager.cleanupStaleTempFiles() }
            restorePendingConsolidationChats()

            val defaultTitle = appContext.getString(R.string.default_chat_title)
            val index = chatStore.loadOrInitIndex(defaultTitle)
            val restoredChatId = savedStateHandle.get<String>(STATE_ACTIVE_CHAT_ID)
            val initialChatId = if (!restoredChatId.isNullOrBlank() && index.chats.any { it.id == restoredChatId }) {
                restoredChatId
            } else {
                index.pinnedChatId
            }
            savedStateHandle[STATE_ACTIVE_CHAT_ID] = initialChatId
            val activeSession = index.chats.firstOrNull { it.id == initialChatId }
            val readType = activeSession?.diaryReadType ?: DiaryType.FAST
            val messages = chatStore.readMessages(initialChatId)
            val diary = diaryStorage.read(initialChatId, readType)
            val hasPermission = llmManager.hasStoragePermission()
            val installed = withContext(Dispatchers.IO) { llmManager.listInstalledModels() }
            val roleBadges = computeRoleBadges(installed)
            val downloads = if (hasPermission) llmManager.findModelsInDownloads() else emptyList()

            _uiState.update {
                it.copy(
                    chats = index.chats,
                    activeChatId = initialChatId,
                    pinnedChatId = index.pinnedChatId,
                    messages = messages,
                    diaryState = diary,
                    installedModels = installed,
                    modelRoleBadges = roleBadges,
                    hasStoragePermission = hasPermission,
                    availableDownloads = downloads,
                    messagesSinceDiaryUpdate = loadMessagesSinceUpdate(initialChatId)
                )
            }

            // Защита от цикла вылетов (crash-loop): если предыдущий запуск упал во время нативной загрузки модели
            val crashedLoadingPath = prefs.getString(KEY_MODEL_LOADING_PATH, null)
            if (!crashedLoadingPath.isNullOrBlank()) {
                prefs.edit().remove(KEY_MODEL_LOADING_PATH).apply()
                val crashedName = File(crashedLoadingPath).name
                Log.w(PERF_LOG_TAG, "Skipping auto-load due to prior crash while loading $crashedName")
                _uiState.update {
                    it.copy(
                        modelState = ModelState.Error(
                            message = "Прошлый запуск прервался при загрузке «$crashedName» (возможно, не хватило памяти). Выберите модель вручную или добавьте более лёгкую.",
                            lastFileName = crashedName
                        )
                    )
                }
                return@launch
            }

            val savedModel = llmManager.getSavedModelInfo()
            when {
                savedModel != null && (llmManager.isInAppStorage(savedModel.path) || hasPermission) -> {
                    loadModelByPath(savedModel.path, savedModel.displayName)
                }
                savedModel != null && !hasPermission -> {
                    pendingModelPath = savedModel.path
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.PermissionRequired(
                                message = "Нужно разрешение на доступ к файлам для «${savedModel.displayName}» или добавьте модель заново (она скопируется в папку приложения).",
                                pendingPath = savedModel.path
                            )
                        )
                    }
                }
                installed.isNotEmpty() -> {
                    val latest = installed.first()
                    loadModelByPath(latest.path, latest.fileName)
                }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.id).apply()
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun setStreamRenderMode(mode: StreamRenderMode) {
        llmManager.setStreamRenderMode(mode)
        _uiState.update { it.copy(streamRenderMode = mode) }
    }

    fun setCustomThemeColor(
        isDark: Boolean,
        slot: com.example.ui.theme.ThemeColorSlot,
        argb: Int?
    ) {
        val updated = _uiState.value.customThemeOverrides.withColor(isDark, slot, argb)
        prefs.edit().putString(KEY_CUSTOM_THEME_OVERRIDES, updated.serialize()).apply()
        _uiState.update { it.copy(customThemeOverrides = updated) }
    }

    fun resetCustomThemeColors(isDark: Boolean) {
        val updated = _uiState.value.customThemeOverrides.resetTheme(isDark)
        prefs.edit().putString(KEY_CUSTOM_THEME_OVERRIDES, updated.serialize()).apply()
        _uiState.update { it.copy(customThemeOverrides = updated) }
    }

    fun setAutoUpdateThreshold(count: Int) {
        val normalized = normalizeThreshold(count)
        prefs.edit().putInt(KEY_AUTO_UPDATE_THRESHOLD, normalized).apply()
        _uiState.update { it.copy(autoUpdateThreshold = normalized) }
    }

    fun setBackendPreference(preference: LlmBackendPreference) {
        val current = _uiState.value
        if (current.backendPreference == preference) return
        val readyState = current.modelState as? ModelState.Ready
        if (isModelSwitching) return
        llmManager.setBackendPreference(preference)
        _uiState.update { it.copy(backendPreference = preference) }

        if (readyState != null) {
            isModelSwitching = true
            viewModelScope.launch {
                try {
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Loading(
                                fileName = readyState.fileName,
                                statusMessage = appContext.getString(
                                    R.string.settings_backend_reloading,
                                    preference.uiLabel
                                )
                            )
                        )
                    }
                    prepareForModelSwitch()
                    initializeLoadedModel(readyState.filePath, readyState.fileName)
                } catch (c: CancellationException) {
                    isModelSwitching = false
                    throw c
                } catch (e: Exception) {
                    isModelSwitching = false
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Error(
                                message = e.localizedMessage ?: "Ошибка перезагрузки модели",
                                lastFileName = readyState.fileName
                            ),
                            userNotice = "Не удалось перезагрузить ${readyState.fileName}",
                            isErrorNotice = true
                        )
                    }
                } finally {
                    isModelSwitching = false
                }
            }
        }
    }

    fun setMaxNumTokensPreference(maxNumTokens: Int) {
        val normalized = TokenEstimator.normalizeMaxNumTokens(maxNumTokens)
        val current = _uiState.value
        val readyState = current.modelState as? ModelState.Ready
        if (current.maxNumTokensPreference == normalized &&
            (readyState == null || current.activeMaxNumTokens == normalized)
        ) return
        if (isModelSwitching) return
        llmManager.setMaxNumTokensPreference(normalized)
        _uiState.update {
            it.copy(
                maxNumTokensPreference = normalized,
                requestedMaxNumTokens = normalized,
                contextFallbackReason = null
            )
        }

        if (readyState != null) {
            isModelSwitching = true
            viewModelScope.launch {
                try {
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Loading(
                                fileName = readyState.fileName,
                                statusMessage = appContext.getString(
                                    R.string.settings_max_tokens_reloading,
                                    normalized
                                )
                            )
                        )
                    }
                    prepareForModelSwitch()
                    initializeLoadedModel(readyState.filePath, readyState.fileName)
                } catch (c: CancellationException) {
                    isModelSwitching = false
                    throw c
                } catch (e: Exception) {
                    isModelSwitching = false
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Error(
                                message = e.localizedMessage ?: "Ошибка перезагрузки модели",
                                lastFileName = readyState.fileName
                            ),
                            userNotice = "Не удалось перезагрузить ${readyState.fileName}",
                            isErrorNotice = true
                        )
                    }
                } finally {
                    isModelSwitching = false
                }
            }
        }
    }

    fun setThinkingEnabled(enabled: Boolean) {
        val currentState = _uiState.value
        if (!currentState.supportsThinkingForActiveModel) {
            return
        }
        if (currentState.thinkingEnabled == enabled) {
            return
        }
        prefs.edit().putBoolean(KEY_THINKING_ENABLED, enabled).apply()
        _uiState.update { it.copy(thinkingEnabled = enabled) }

        // Дебаунс для переключения режима; LocalLlmManager сам отложит нативный reset если движок занят
        thinkingDebounceJob?.cancel()
        thinkingDebounceJob = viewModelScope.launch {
            delay(THINKING_DEBOUNCE_MS)
            if (llmManager.isReady() && _uiState.value.supportsThinkingForActiveModel) {
                llmManager.setThinkingEnabled(enabled)
            }
        }
    }

    fun setDeveloperModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DEVELOPER_MODE, enabled).apply()
        _uiState.update { it.copy(developerModeEnabled = enabled) }
    }

    fun setShowCompactMetricsStrip(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SHOW_COMPACT_METRICS, enabled).apply()
        _uiState.update { it.copy(showCompactMetricsStrip = enabled) }
    }

    fun clearDiagnosticsLogs() {
        DiagnosticsLogStore.clear()
    }

    fun hasStoragePermission(): Boolean = llmManager.hasStoragePermission()

    fun onStoragePermissionChanged() {
        val granted = llmManager.hasStoragePermission()
        viewModelScope.launch {
            val downloads = if (granted) llmManager.findModelsInDownloads() else emptyList()
            val waitingForPermission = _uiState.value.modelState is ModelState.PermissionRequired ||
                pendingModelPath != null ||
                pendingModelUri != null

            _uiState.update {
                it.copy(
                    hasStoragePermission = granted,
                    availableDownloads = downloads
                )
            }

            // Повторяем загрузку только если пользователь реально ожидал выдачу разрешения,
            // а не при каждом возврате из фона после ошибки или удаления модели
            if (granted && !llmManager.isReady() && waitingForPermission) {
                val uri = pendingModelUri
                val path = pendingModelPath ?: llmManager.getSavedModelInfo()?.path
                pendingModelUri = null
                pendingModelPath = null
                when {
                    path != null -> loadModelByPath(path)
                    uri != null -> onModelFileSelected(uri)
                }
            }
        }
    }

    fun onSevereMemoryPressure() {
        if (_uiState.value.isGenerating) return
        viewModelScope.launch {
            val released = llmManager.releaseIfIdle()
            if (released) {
                Log.w(PERF_LOG_TAG, "Released idle LLM engine due to severe memory pressure")
                _uiState.update {
                    it.copy(
                        modelState = ModelState.NotSelected,
                        userNotice = "Система освободила память — модель выгружена. Выберите её снова при необходимости.",
                        isErrorNotice = false
                    )
                }
            }
        }
    }

    private suspend fun computeRoleBadges(installed: List<InstalledModelInfo>): Map<String, ModelRoleBadge> =
        withContext(Dispatchers.Default) {
            ModelWeightClassifier.resolveRoleBadges(installed, llmManager.getPerfStatsSnapshot())
        }

    private fun loadMessagesSinceUpdate(chatId: String): Int {
        if (chatId.isBlank()) return 0
        return prefs.getInt(KEY_MSG_SINCE_PREFIX + chatId, 0).coerceAtLeast(0)
    }

    private fun isForegroundHeavyBusy(): Boolean =
        _uiState.value.isGenerating ||
            _uiState.value.isExtractingAttachments ||
            _uiState.value.modelState is ModelState.Loading ||
            isModelSwitching

    private fun restorePendingConsolidationChats() {
        val saved = prefs.getStringSet(KEY_PENDING_CONSOLIDATION_CHATS, emptySet()).orEmpty()
        pendingConsolidationChatIds.clear()
        pendingConsolidationChatIds.addAll(saved.filter { it.isNotBlank() })
        _uiState.update { it.copy(pendingConsolidationCount = pendingConsolidationChatIds.size) }
    }

    private fun persistPendingConsolidationChats() {
        val snapshot = synchronized(pendingConsolidationChatIds) { pendingConsolidationChatIds.toSet() }
        prefs.edit().putStringSet(KEY_PENDING_CONSOLIDATION_CHATS, snapshot).apply()
        _uiState.update { it.copy(pendingConsolidationCount = snapshot.size) }
    }

    private fun markChatPendingConsolidation(chatId: String) {
        if (chatId.isBlank()) return
        pendingConsolidationChatIds.add(chatId)
        persistPendingConsolidationChats()
    }

    private fun clearChatPendingConsolidation(chatId: String) {
        if (pendingConsolidationChatIds.remove(chatId)) {
            persistPendingConsolidationChats()
        }
    }

    private fun drainPendingConsolidations() {
        if (!llmManager.isReady() || isForegroundHeavyBusy()) return
        diaryWorker.clearForegroundInterrupt()
        val candidates = synchronized(pendingConsolidationChatIds) {
            pendingConsolidationChatIds.toList()
        }
        val nextChatId = candidates.firstOrNull { cid ->
            cid !in updatingChatIds && _uiState.value.chats.any { it.id == cid && it.diaryEnabled }
        } ?: return
        updateDiaryNow(isAuto = true, explicitChatId = nextChatId)
    }

    private fun saveMessagesSinceUpdate(chatId: String, count: Int) {
        if (chatId.isBlank()) return
        val editor = prefs.edit()
        if (count <= 0) {
            editor.remove(KEY_MSG_SINCE_PREFIX + chatId)
        } else {
            editor.putInt(KEY_MSG_SINCE_PREFIX + chatId, count)
        }
        editor.apply()
    }

    fun refreshDownloads() {
        viewModelScope.launch {
            val granted = llmManager.hasStoragePermission()
            val downloads = if (granted) llmManager.findModelsInDownloads() else emptyList()
            _uiState.update {
                it.copy(
                    hasStoragePermission = granted,
                    availableDownloads = downloads
                )
            }
        }
    }

    // --- Управление чатами и их настройками ---

    fun createNewChat() {
        viewModelScope.launch {
            val baseTitle = appContext.getString(R.string.default_chat_title)
            val existingTitles = _uiState.value.chats.map { it.title }.toSet()
            val title = if (baseTitle !in existingTitles) {
                baseTitle
            } else {
                var num = 2
                while ("$baseTitle $num" in existingTitles) num++
                "$baseTitle $num"
            }
            val created = chatStore.createChat(title)
            savedStateHandle[STATE_ACTIVE_CHAT_ID] = created.id
            val diary = diaryStorage.read(created.id, created.diaryReadType)
            _uiState.update { state ->
                state.copy(
                    chats = listOf(created) + state.chats,
                    activeChatId = created.id,
                    messages = emptyList(),
                    diaryState = diary.copy(isUpdating = created.id in updatingChatIds),
                    streamingResponseText = "",
                    streamingThinkingText = "",
                    pendingAttachments = emptyList(),
                    messagesSinceDiaryUpdate = 0
                )
            }
        }
    }

    fun selectChat(chatId: String) {
        if (chatId == _uiState.value.activeChatId) return
        selectChatJob?.cancel()
        loadDiaryJob?.cancel()
        savedStateHandle[STATE_ACTIVE_CHAT_ID] = chatId
        selectChatJob = viewModelScope.launch {
            val session = _uiState.value.chats.firstOrNull { it.id == chatId }
            val readType = session?.diaryReadType ?: DiaryType.FAST
            val messages = chatStore.readMessages(chatId)
            val diary = diaryStorage.read(chatId, readType)
            val msgCount = loadMessagesSinceUpdate(chatId)
            _uiState.update {
                it.copy(
                    activeChatId = chatId,
                    messages = messages,
                    diaryState = diary.copy(isUpdating = chatId in updatingChatIds),
                    streamingResponseText = "",
                    streamingThinkingText = "",
                    pendingAttachments = emptyList(),
                    messagesSinceDiaryUpdate = msgCount
                )
            }
        }
    }

    fun renameChat(chatId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val updatedIndex = chatStore.renameChat(chatId, trimmed)
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId
                )
            }
        }
    }

    fun setChatDiaryEnabled(enabled: Boolean) {
        val chatId = _uiState.value.activeChatId
        if (chatId.isBlank()) return
        viewModelScope.launch {
            val updatedIndex = chatStore.updateChatDiarySettings(chatId = chatId, diaryEnabled = enabled)
            if (!_uiState.value.isGenerating) {
                withContext(Dispatchers.IO) { llmManager.releaseReusableSession() }
            }
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId,
                    userNotice = appContext.getString(
                        if (enabled) R.string.diary_enabled_toast else R.string.diary_disabled_toast
                    ),
                    isErrorNotice = false
                )
            }
        }
    }

    fun setChatRemindersEnabled(enabled: Boolean) {
        val chatId = _uiState.value.activeChatId
        if (chatId.isBlank()) return
        viewModelScope.launch {
            val updatedIndex = chatStore.updateChatDiarySettings(chatId = chatId, remindersEnabled = enabled)
            if (!_uiState.value.isGenerating) {
                withContext(Dispatchers.IO) { llmManager.releaseReusableSession() }
            }
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId,
                    userNotice = appContext.getString(
                        if (enabled) R.string.reminders_enabled_toast else R.string.reminders_disabled_toast
                    ),
                    isErrorNotice = false
                )
            }
        }
    }

    fun setChatDiaryWriteMode(mode: DiaryWriteMode) {
        val chatId = _uiState.value.activeChatId
        if (chatId.isBlank()) return
        viewModelScope.launch {
            val updatedIndex = chatStore.updateChatDiarySettings(chatId = chatId, writeMode = mode)
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId
                )
            }
        }
    }

    fun setChatDiaryReadType(type: DiaryType) {
        val chatId = _uiState.value.activeChatId
        if (chatId.isBlank()) return
        loadDiaryJob?.cancel()
        loadDiaryJob = viewModelScope.launch {
            val updatedIndex = chatStore.updateChatDiarySettings(chatId = chatId, readType = type)
            val loadedDiary = diaryStorage.read(chatId, type)
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId,
                    diaryState = if (it.activeChatId == chatId) {
                        loadedDiary.copy(isUpdating = chatId in updatingChatIds)
                    } else {
                        it.diaryState
                    }
                )
            }
        }
    }

    fun setChatRolePrompt(rolePrompt: String) {
        val chatId = _uiState.value.activeChatId
        if (chatId.isBlank()) return
        val cleanRole = rolePrompt.trim()
        viewModelScope.launch {
            val updatedIndex = chatStore.updateChatRolePrompt(chatId = chatId, rolePrompt = cleanRole)
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId,
                    userNotice = appContext.getString(
                        if (cleanRole.isEmpty()) R.string.role_cleared_toast else R.string.role_saved_toast
                    ),
                    isErrorNotice = false
                )
            }
        }
    }

    fun setPinnedChat(chatId: String) {
        viewModelScope.launch {
            val updatedIndex = chatStore.setPinnedChat(chatId)
            _uiState.update {
                it.copy(
                    chats = updatedIndex.chats,
                    pinnedChatId = updatedIndex.pinnedChatId,
                    userNotice = appContext.getString(R.string.chat_pinned_toast),
                    isErrorNotice = false
                )
            }
        }
    }

    fun deleteChat(chatId: String) {
        viewModelScope.launch {
            val defaultTitle = appContext.getString(R.string.default_chat_title)
            val wasActive = _uiState.value.activeChatId == chatId
            val shouldCancelGen = activeGenerationChatId == chatId || (wasActive && _uiState.value.isGenerating)
            val jobToCancel = if (shouldCancelGen) {
                val cancelledJobId = activeGenerationId.takeIf { it > 0L }
                activeGenerationId = 0L
                activeGenerationChatId = null
                val job = generationJob
                generationJob = null
                withContext(Dispatchers.IO) {
                    llmManager.cancelGeneration(
                        caller = "ChatViewModel.deleteChat",
                        reason = if (wasActive) "active_chat_deleted" else "background_chat_deleted",
                        jobId = cancelledJobId
                    )
                }
                job?.cancel()
                job
            } else {
                null
            }
            withTimeoutOrNull(1_500L) { jobToCancel?.join() }
            diaryWorker.cancelPendingForChat(chatId)
            clearChatPendingConsolidation(chatId)
            saveMessagesSinceUpdate(chatId, 0)
            updatingChatIds.remove(chatId)
            val updatedIndex = chatWriteMutex.withLock {
                chatStore.deleteChat(chatId, defaultTitle)
            }

            if (wasActive) {
                val nextChatId = updatedIndex.pinnedChatId
                savedStateHandle[STATE_ACTIVE_CHAT_ID] = nextChatId
                val nextSession = updatedIndex.chats.firstOrNull { it.id == nextChatId }
                val nextReadType = nextSession?.diaryReadType ?: DiaryType.FAST
                val nextMessages = chatStore.readMessages(nextChatId)
                val nextDiary = diaryStorage.read(nextChatId, nextReadType)
                _uiState.update {
                    it.copy(
                        chats = updatedIndex.chats,
                        activeChatId = nextChatId,
                        pinnedChatId = updatedIndex.pinnedChatId,
                        messages = nextMessages,
                        diaryState = nextDiary.copy(isUpdating = nextChatId in updatingChatIds),
                        isGenerating = if (shouldCancelGen) false else it.isGenerating,
                        documentProcessingProgress = if (shouldCancelGen) null else it.documentProcessingProgress,
                        streamingResponseText = "",
                        streamingThinkingText = "",
                        pendingAttachments = emptyList(),
                        messagesSinceDiaryUpdate = loadMessagesSinceUpdate(nextChatId),
                        userNotice = appContext.getString(R.string.chat_deleted_toast),
                        isErrorNotice = false
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        chats = updatedIndex.chats,
                        pinnedChatId = updatedIndex.pinnedChatId,
                        isGenerating = if (shouldCancelGen) false else it.isGenerating,
                        documentProcessingProgress = if (shouldCancelGen) null else it.documentProcessingProgress,
                        userNotice = appContext.getString(R.string.chat_deleted_toast),
                        isErrorNotice = false
                    )
                }
            }
        }
    }

    // --- Подключение, копирование в папку приложения и выбор модели ---

    fun onModelFileSelected(uri: Uri) {
        if (_uiState.value.modelState is ModelState.Loading || isModelSwitching) return
        isModelSwitching = true

        viewModelScope.launch {
            try {
                val displayName = withContext(Dispatchers.IO) { llmManager.resolveDisplayName(uri) }
                if (!displayName.endsWith(".litertlm", ignoreCase = true)) {
                    showNotice(appContext.getString(R.string.model_wrong_extension), isError = false)
                }
                prepareForModelSwitch()
                _uiState.update {
                    it.copy(
                        modelState = ModelState.Loading(
                            fileName = displayName,
                            statusMessage = "Копирование в папку приложения…",
                            progressPercent = 0
                        )
                    )
                }

                val copyResult = llmManager.copyUriToAppStorage(uri) { copied, total ->
                    val pct = if (total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else null
                    _uiState.update { state ->
                        val current = state.modelState
                        if (current is ModelState.Loading && current.fileName == displayName) {
                            state.copy(modelState = current.copy(progressPercent = pct))
                        } else state
                    }
                }

                copyResult.fold(
                    onSuccess = { copiedInfo ->
                        val installed = withContext(Dispatchers.IO) { llmManager.listInstalledModels() }
                        _uiState.update {
                            it.copy(
                                installedModels = installed,
                                modelRoleBadges = computeRoleBadges(installed),
                                modelState = ModelState.Loading(
                                    fileName = copiedInfo.displayName,
                                    statusMessage = appContext.getString(R.string.subtitle_loading_model),
                                    progressPercent = null
                                )
                            )
                        }
                        initializeLoadedModel(copiedInfo.path, copiedInfo.displayName)
                    },
                    onFailure = { err ->
                        isModelSwitching = false
                        _uiState.update {
                            it.copy(
                                modelState = ModelState.Error(
                                    message = err.localizedMessage ?: "Ошибка копирования модели",
                                    lastFileName = displayName
                                ),
                                userNotice = "Не удалось скопировать $displayName",
                                isErrorNotice = true
                            )
                        }
                    }
                )
            } catch (c: CancellationException) {
                isModelSwitching = false
                throw c
            } catch (e: Exception) {
                isModelSwitching = false
                _uiState.update {
                    it.copy(
                        modelState = ModelState.Error(
                            message = e.localizedMessage ?: "Ошибка копирования модели",
                            lastFileName = ""
                        ),
                        userNotice = "Не удалось скопировать модель",
                        isErrorNotice = true
                    )
                }
            }
        }
    }

    fun loadModelByPath(rawPath: String, displayNameOverride: String? = null) {
        val cleanPath = rawPath.trim()
        if (cleanPath.isEmpty()) return
        if (_uiState.value.modelState is ModelState.Loading || isModelSwitching) {
            showNotice("Дождитесь завершения переключения модели.", isError = false)
            return
        }
        if (llmManager.isReady() && llmManager.getLoadedModelPath() == File(cleanPath).absolutePath) {
            return
        }

        val displayName = displayNameOverride ?: File(cleanPath).name
        val alreadyInAppDir = llmManager.isInAppStorage(cleanPath)

        if (!alreadyInAppDir && !llmManager.hasStoragePermission()) {
            pendingModelPath = cleanPath
            _uiState.update {
                it.copy(
                    modelState = ModelState.PermissionRequired(
                        message = "Предоставьте доступ к файлам, чтобы скопировать $displayName в папку приложения.",
                        pendingPath = cleanPath
                    )
                )
            }
            return
        }

        isModelSwitching = true
        viewModelScope.launch {
            try {
                if (alreadyInAppDir) {
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Loading(
                                fileName = displayName,
                                statusMessage = appContext.getString(R.string.subtitle_loading_model)
                            )
                        )
                    }
                    prepareForModelSwitch()
                    initializeLoadedModel(cleanPath, displayName)
                } else {
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Loading(
                                fileName = displayName,
                                statusMessage = "Копирование в папку приложения…",
                                progressPercent = 0
                            )
                        )
                    }
                    prepareForModelSwitch()
                try {
                    val copyResult = llmManager.copyFileToAppStorage(File(cleanPath)) { copied, total ->
                        val pct = if (total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else null
                        _uiState.update { state ->
                            val current = state.modelState
                            if (current is ModelState.Loading && current.fileName == displayName) {
                                state.copy(modelState = current.copy(progressPercent = pct))
                            } else state
                        }
                    }
                    copyResult.fold(
                        onSuccess = { copiedInfo ->
                            val installed = withContext(Dispatchers.IO) { llmManager.listInstalledModels() }
                            _uiState.update {
                                it.copy(
                                    installedModels = installed,
                                    modelRoleBadges = computeRoleBadges(installed),
                                    modelState = ModelState.Loading(
                                        fileName = copiedInfo.displayName,
                                        statusMessage = appContext.getString(R.string.subtitle_loading_model),
                                        progressPercent = null
                                    )
                                )
                            }
                            initializeLoadedModel(copiedInfo.path, copiedInfo.displayName)
                        },
                        onFailure = { err ->
                            isModelSwitching = false
                            _uiState.update {
                                it.copy(
                                    modelState = ModelState.Error(
                                        message = err.localizedMessage ?: "Ошибка копирования модели",
                                        lastFileName = displayName
                                    ),
                                    userNotice = "Не удалось скопировать $displayName",
                                    isErrorNotice = true
                                )
                            }
                        }
                    )
                } catch (c: CancellationException) {
                    isModelSwitching = false
                    throw c
                } catch (e: Exception) {
                    isModelSwitching = false
                    _uiState.update {
                        it.copy(
                            modelState = ModelState.Error(
                                message = e.localizedMessage ?: "Ошибка копирования модели",
                                lastFileName = displayName
                            ),
                            userNotice = "Не удалось скопировать $displayName",
                            isErrorNotice = true
                        )
                    }
                    }
                }
            } catch (c: CancellationException) {
                isModelSwitching = false
                throw c
            } catch (e: Exception) {
                isModelSwitching = false
                _uiState.update {
                    it.copy(
                        modelState = ModelState.Error(
                            message = e.localizedMessage ?: "Ошибка переключения модели",
                            lastFileName = displayName
                        ),
                        userNotice = "Не удалось переключить на $displayName",
                        isErrorNotice = true
                    )
                }
            }
        }
    }

    /**
     * Гарантированно останавливает активную генерацию и выгружает предыдущий Engine/Session
     * ДО копирования или инициализации новой модели (не держим две тяжёлые модели в RAM).
     */
    private suspend fun prepareForModelSwitch() {
        isModelSwitching = true
        thinkingDebounceJob?.cancel()
        thinkingDebounceJob = null
        diaryWorker.requestInterruptForModelSwitch()
        val jobToStop = generationJob
        generationJob = null
        val wasActivelyGenerating = _uiState.value.isGenerating || jobToStop?.isActive == true
        val cancelledJobId = activeGenerationId.takeIf { it > 0L }
        activeGenerationId = 0L
        activeGenerationChatId = null
        DiagnosticsLogStore.info(
            "ModelSwitch",
            "prepareForModelSwitch: activeGen=$wasActivelyGenerating engineBusy=${llmManager.isEngineBusy()}"
        )
        if (wasActivelyGenerating) {
            llmManager.cancelGeneration(
                caller = "ChatViewModel.prepareForModelSwitch",
                reason = "model_switch",
                jobId = cancelledJobId
            )
            jobToStop?.cancel()
            withTimeoutOrNull(2_500L) { jobToStop?.join() }
        }
        _uiState.update {
            it.copy(
                isGenerating = false,
                streamingResponseText = "",
                streamingThinkingText = "",
                documentProcessingProgress = null
            )
        }
        llmManager.unloadModel()
    }

    private suspend fun initializeLoadedModel(path: String, displayName: String) {
        thinkingDebounceJob?.cancel()
        thinkingDebounceJob = null
        // Фиксируем путь синхронно (commit) на IO, чтобы отловить нативный краш/OOM при следующем запуске
        withContext(Dispatchers.IO) {
            prefs.edit().putString(KEY_MODEL_LOADING_PATH, path).commit()
        }
        val result = try {
            llmManager.loadModel(path)
        } finally {
            prefs.edit().remove(KEY_MODEL_LOADING_PATH).apply()
            isModelSwitching = false
        }
        val installed = withContext(Dispatchers.IO) { llmManager.listInstalledModels() }
        val roleBadges = computeRoleBadges(installed)
        result.fold(
            onSuccess = { savedInfo ->
                val discoveredThinking = llmManager.getDiscoveredThinkingModelPaths()
                val loadedProfile = ModelProfileResolver.resolve(savedInfo.displayName, savedInfo.sizeBytes)
                val supportsThinking = loadedProfile.supportsThinkingToggle ||
                    ThinkingModelDetector.supportsThinking(savedInfo.displayName, discoveredThinking) ||
                    ThinkingModelDetector.supportsThinking(savedInfo.path, discoveredThinking)
                val persistedThinking = prefs.getBoolean(KEY_THINKING_ENABLED, false)
                val effectiveThinking = supportsThinking && persistedThinking
                // Синхронизируем без сброса Session и лишнего лога переключения
                llmManager.syncThinkingForLoadedModel(effectiveThinking)
                val activeBackend = llmManager.getActiveBackendName()
                val activeFallback = llmManager.isActiveBackendFallback()
                val requestedMaxTokens = llmManager.getLastRequestedMaxNumTokens()
                val actualMaxTokens = llmManager.getEffectiveMaxNumTokens()
                val contextFallbackReason = llmManager.getLastContextFallbackReason()
                val contextFallbackIsProfileCap = llmManager.isLastContextFallbackProfileCap()
                val hasContextFallback = !contextFallbackReason.isNullOrBlank()
                val savedMaxTokensPref = llmManager.getMaxNumTokensPreference()
                _uiState.update {
                    it.copy(
                        installedModels = installed,
                        modelRoleBadges = roleBadges,
                        thinkingEnabled = effectiveThinking,
                        discoveredThinkingModelPaths = discoveredThinking,
                        maxNumTokensPreference = savedMaxTokensPref,
                        requestedMaxNumTokens = requestedMaxTokens,
                        activeMaxNumTokens = actualMaxTokens,
                        contextFallbackReason = contextFallbackReason,
                        activeBackendName = activeBackend,
                        activeBackendIsFallback = activeFallback,
                        modelState = ModelState.Ready(
                            fileName = savedInfo.displayName,
                            filePath = savedInfo.path,
                            fileSizeBytes = savedInfo.sizeBytes
                        ),
                        userNotice = when {
                            hasContextFallback && activeFallback ->
                                "Размер контекста $requestedMaxTokens не подошёл — включён $actualMaxTokens (процессор)"
                            hasContextFallback && contextFallbackIsProfileCap ->
                                "Окно ограничено профилем модели: $actualMaxTokens (выбрано $requestedMaxTokens)"
                            hasContextFallback ->
                                "Размер контекста $requestedMaxTokens не подошёл — включён $actualMaxTokens"
                            activeFallback ->
                                "Модель запущена на процессоре (вместо «${it.backendPreference.uiLabel}»)"
                            else ->
                                appContext.getString(R.string.model_load_success)
                        },
                        isErrorNotice = false
                    )
                }
                diaryWorker.clearModelSwitchInterrupt()
                drainPendingConsolidations()
            },
            onFailure = { error ->
                _uiState.update {
                    it.copy(
                        installedModels = installed,
                        modelRoleBadges = roleBadges,
                        activeBackendName = "",
                        activeBackendIsFallback = false,
                        activeMaxNumTokens = llmManager.getMaxNumTokensPreference(),
                        contextFallbackReason = null,
                        modelState = ModelState.Error(
                            message = error.localizedMessage ?: "Ошибка загрузки модели",
                            lastFileName = displayName
                        ),
                        userNotice = "Не удалось загрузить $displayName",
                        isErrorNotice = true
                    )
                }
            }
        )
    }

    fun deleteInstalledModel(modelPath: String) {
        if (isModelSwitching || llmManager.isEngineBusy()) {
            showNotice("Дождитесь завершения текущей операции перед удалением модели.", isError = false)
            return
        }
        viewModelScope.launch {
            val targetAbs = runCatching { File(modelPath).absolutePath }.getOrDefault(modelPath)
            val isDeletingLoaded = llmManager.getLoadedModelPath() == targetAbs
            val result = if (isDeletingLoaded) {
                prepareForModelSwitch()
                try {
                    llmManager.deleteInstalledModel(modelPath)
                } finally {
                    isModelSwitching = false
                }
            } else {
                llmManager.deleteInstalledModel(modelPath)
            }
            val installed = withContext(Dispatchers.IO) { llmManager.listInstalledModels() }
            val roleBadges = computeRoleBadges(installed)
            result.fold(
                onSuccess = { del ->
                    val unloaded = del.wasLoaded || isDeletingLoaded
                    _uiState.update { state ->
                        state.copy(
                            installedModels = installed,
                            modelRoleBadges = roleBadges,
                            activeBackendName = if (unloaded) "" else state.activeBackendName,
                            activeBackendIsFallback = if (unloaded) false else state.activeBackendIsFallback,
                            activeMaxNumTokens = if (unloaded) llmManager.getMaxNumTokensPreference() else state.activeMaxNumTokens,
                            contextFallbackReason = if (unloaded) null else state.contextFallbackReason,
                            modelState = if (unloaded) ModelState.NotSelected else state.modelState,
                            userNotice = if (del.deleted) {
                                appContext.getString(R.string.model_deleted_notice)
                            } else {
                                "Файл модели уже отсутствует"
                            },
                            isErrorNotice = false
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update { state ->
                        state.copy(
                            installedModels = installed,
                            modelRoleBadges = roleBadges,
                            modelState = if (!llmManager.isReady() && state.modelState is ModelState.Ready) {
                                ModelState.NotSelected
                            } else {
                                state.modelState
                            },
                            userNotice = err.localizedMessage ?: "Не удалось удалить файл модели",
                            isErrorNotice = true
                        )
                    }
                }
            )
        }
    }

    // --- Прикрепление документов (txt, doc, docx, xls, xlsx, odt) и прерывание генерации ---

    fun onAttachmentFilesSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (_uiState.value.modelState is ModelState.Loading || isModelSwitching) {
            showNotice("Дождитесь завершения загрузки модели перед открытием файлов.", isError = false)
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isExtractingAttachments = true) }

            val extractedDrafts = mutableListOf<AttachedFileDraft>()
            var firstError: String? = null

            withContext(Dispatchers.IO) {
                for (uri in uris) {
                    val result = DocumentTextExtractor.extractFromUri(appContext, uri)
                    result.fold(
                        onSuccess = { doc ->
                            extractedDrafts.add(
                                AttachedFileDraft(
                                    fileName = doc.fileName,
                                    extension = doc.extension,
                                    sizeBytes = doc.sizeBytes,
                                    extractedText = doc.text,
                                    extractionTimeMs = doc.extractionTimeMs,
                                    warning = doc.warning
                                )
                            )
                        },
                        onFailure = { err ->
                            if (firstError == null) {
                                firstError = err.localizedMessage ?: "Не удалось прочитать файл"
                            }
                        }
                    )
                }
            }

            _uiState.update { current ->
                val existingKeys = current.pendingAttachments.map { "${it.fileName}:${it.sizeBytes}" }.toSet()
                val uniqueNew = extractedDrafts.filter { "${it.fileName}:${it.sizeBytes}" !in existingKeys }
                val merged = current.pendingAttachments + uniqueNew
                val docWarnings = uniqueNew.mapNotNull { it.warning }.distinct().joinToString(" ")
                val notice = when {
                    firstError != null && uniqueNew.isEmpty() -> firstError
                    firstError != null -> "Часть файлов добавлена. $firstError"
                    docWarnings.isNotBlank() -> docWarnings
                    uniqueNew.isNotEmpty() -> appContext.getString(R.string.attachments_added_notice)
                    else -> current.userNotice
                }
                current.copy(
                    pendingAttachments = merged,
                    isExtractingAttachments = false,
                    userNotice = notice,
                    isErrorNotice = firstError != null && uniqueNew.isEmpty()
                )
            }
        }
    }

    fun removePendingAttachment(attachmentId: String) {
        _uiState.update { state ->
            state.copy(
                pendingAttachments = state.pendingAttachments.filterNot { it.id == attachmentId }
            )
        }
    }

    fun stopGeneration() {
        val current = _uiState.value
        val now = SystemClock.elapsedRealtime()
        if (!current.isGenerating) return
        if (lastStopRequestMs >= 0L && (now - lastStopRequestMs) in 0 until STOP_DEDUP_WINDOW_MS) {
            return
        }
        lastStopRequestMs = now
        val cancelledJobId = activeGenerationId.takeIf { it > 0L }
        activeGenerationId = 0L
        activeGenerationChatId = null
        val bufferedSnap = llmManager.getActiveStreamSnapshot()
        val jobToJoin = generationJob
        jobToJoin?.cancel()
        generationJob = null
        val rawPartial = current.streamingResponseText
        val partialThinking = current.streamingThinkingText.trim()
        val targetChatId = current.activeChatId
        val historySnapshot = current.messages
        _uiState.update {
            it.copy(
                isGenerating = false,
                streamingResponseText = "",
                streamingThinkingText = "",
                documentProcessingProgress = null,
                userNotice = appContext.getString(R.string.generation_stopped_notice),
                isErrorNotice = false
            )
        }
        val hasBufferedText = bufferedSnap != null && bufferedSnap.rawLength > 0
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                llmManager.cancelGeneration(
                    caller = "ChatViewModel.stopGeneration",
                    reason = "user_stop_button",
                    jobId = cancelledJobId
                )
            }
            withTimeoutOrNull(1_500L) { jobToJoin?.join() }
            if ((hasBufferedText || rawPartial.isNotBlank()) && targetChatId.isNotBlank()) {
                val (partial, savedThinking) = withContext(Dispatchers.Default) {
                    if (bufferedSnap != null && bufferedSnap.rawLength > 0) {
                        val parsed = ResponseSanitizer.splitThinkingAndAnswer(
                            rawText = bufferedSnap.rawText,
                            isStreaming = false
                        )
                        val ch = bufferedSnap.channelThought.trim()
                        val inl = parsed.thinkingText.trim()
                        val combined = when {
                            ch.isNotEmpty() && inl.isNotEmpty() && ch != inl -> "$ch\n\n$inl"
                            ch.isNotEmpty() -> ch
                            else -> inl
                        }
                        val ans = parsed.answerText.trim()
                        if (ans.isNotEmpty() || combined.isNotEmpty()) {
                            ans to combined
                        } else {
                            ResponseSanitizer
                                .sanitizeAssistantOutput(rawPartial, isStreaming = false)
                                .trim() to partialThinking
                        }
                    } else {
                        ResponseSanitizer
                            .sanitizeAssistantOutput(rawPartial, isStreaming = false)
                            .trim() to partialThinking
                    }
                }
                if (partial.isNotEmpty()) {
                    val assistantMsg = ChatMessage(
                        sender = Sender.ASSISTANT,
                        text = partial,
                        thinkingText = savedThinking
                    )
                    chatWriteMutex.withLock {
                        // Не записываем устаревший частичный ответ, если пользователь уже запустил новую генерацию
                        if (activeGenerationId != 0L) return@withLock
                        val latestOnDisk = withContext(Dispatchers.IO) { chatStore.readMessages(targetChatId) }
                        val base = if (latestOnDisk.size >= historySnapshot.size) latestOnDisk else historySnapshot
                        val updated = base + assistantMsg
                        chatStore.writeMessages(targetChatId, updated)
                        val refreshedIndex = chatStore.refreshSessionMeta(targetChatId)
                        _uiState.update { st ->
                            if (st.activeChatId == targetChatId) {
                                st.copy(chats = refreshedIndex.chats, messages = updated)
                            } else {
                                st.copy(chats = refreshedIndex.chats)
                            }
                        }
                    }
                }
            }
            drainPendingConsolidations()
        }
    }

    // --- Чат и иерархический дневник (Read / Write Path) + SafeDocumentRunner (до 500 000 симв.) ---

    fun sendMessage(rawText: String) {
        val text = rawText.trim()
        val currentState = _uiState.value
        val attachments = currentState.pendingAttachments
        if (text.isEmpty() && attachments.isEmpty()) return

        if (isModelSwitching) {
            showNotice("Дождитесь завершения переключения модели.", isError = false)
            return
        }
        if (!currentState.canSend || generationJob?.isActive == true) {
            if (currentState.modelState !is ModelState.Ready) {
                showNotice(appContext.getString(R.string.input_placeholder_no_model), isError = true)
            }
            return
        }
        diaryWorker.requestInterruptForForeground()

        val targetChatId = currentState.activeChatId
        val diaryEnabled = currentState.activeDiaryEnabled
        val remindersEnabled = currentState.activeRemindersEnabled
        val readType = currentState.activeReadType
        val rolePrompt = currentState.activeRolePrompt
        val attachmentNames = attachments.map { it.fileName }
        val attachmentMetas = attachments.map {
            AttachmentMeta(
                fileName = it.fileName,
                sizeBytes = it.sizeBytes,
                charCount = it.charCount
            )
        }

        // Пользователю показываются только метаданные (имя, размер, число символов), без расшифровки текста
        val userMsg = ChatMessage(
            sender = Sender.USER,
            text = text,
            attachmentNames = attachmentNames,
            attachmentMetas = attachmentMetas
        )
        val historyBefore = currentState.messages
        val withUserMsg = historyBefore + userMsg

        val myGenerationId = ++generationCounter
        activeGenerationId = myGenerationId
        activeGenerationChatId = targetChatId

        _uiState.update {
            it.copy(
                messages = withUserMsg,
                isGenerating = true,
                streamingResponseText = "",
                streamingThinkingText = "",
                documentProcessingProgress = null,
                pendingAttachments = emptyList()
            )
        }

        generationJob = viewModelScope.launch {
            try {
                chatWriteMutex.withLock {
                    chatStore.writeMessages(targetChatId, withUserMsg)
                }

                val retrievalQuery = if (text.isNotBlank()) {
                    text
                } else {
                    attachmentNames.joinToString(" ")
                }

                // Этап 1 (до LLM): загрузка #IDX + 1–2 кластеров только если дневник включён
                val preparedMemory = if (diaryEnabled) {
                    diaryStorage.prepareMemoryBlock(
                        chatId = targetChatId,
                        type = readType,
                        userQuery = retrievalQuery
                    )
                } else {
                    PreparedMemoryBlock("", emptyList(), 0, 0, fromCache = true, prepTimeMs = 0L)
                }

                // Ленивый доступ к календарю:
                // 1) Читаем ReminderRepository СТРОГО по явному запросу просмотра планов/напоминаний
                val shouldReadReminders = remindersEnabled && ReminderIntentRouter.shouldReadReminders(text)
                val ephemeralRemindersBlock = if (shouldReadReminders) {
                    reminderRepository.formatForPrompt()
                } else {
                    ""
                }
                val remindersInjected = shouldReadReminders && ephemeralRemindersBlock.isNotBlank()

                // 2) Подмешиваем дату и жёсткую инструкцию <reminder_action> в sys только при интенте напоминания
                val intentMatched = remindersEnabled && ReminderIntentRouter.shouldInjectReminderInstructions(text)

                // Этап 2 (на Dispatchers.Default): статичный системный промпт + привязка к файлам (+ дата/инструкция при интенте)
                val systemInstructionPair = withContext(Dispatchers.Default) {
                    val activeFileNames = if (attachmentNames.isNotEmpty()) {
                        attachmentNames
                    } else {
                        historyBefore
                            .asReversed()
                            .firstOrNull { it.attachmentNames.isNotEmpty() }
                            ?.attachmentNames
                            .orEmpty()
                    }
                    val nowMs = System.currentTimeMillis()
                    val nowPrompt = ReminderTimeUtils.formatSystemPromptDateTime(nowMs)
                    val explicitTargetHint = if (intentMatched) {
                        ReminderActionParser.buildExplicitTargetHint(text, nowMs)
                    } else {
                        null
                    }
                    if (intentMatched) {
                        DiagnosticsLogStore.info(
                            "Reminders",
                            "Промпт времени для модели: '$nowPrompt' zone=${ReminderTimeUtils.formatZoneDiagnostic()}" +
                                (explicitTargetHint?.let { " hint='$it'" } ?: "")
                        )
                    }
                    val activeReady = currentState.modelState as? ModelState.Ready
                    val activeProfile = ModelProfileResolver.resolve(
                        modelNameOrPath = activeReady?.fileName ?: activeReady?.filePath,
                        sizeBytes = activeReady?.fileSizeBytes ?: 0L
                    )
                    val supportsThinkingForModel = activeProfile.supportsThinkingToggle ||
                        ThinkingModelDetector.supportsThinking(activeReady?.fileName, currentState.discoveredThinkingModelPaths) ||
                        ThinkingModelDetector.supportsThinking(activeReady?.filePath, currentState.discoveredThinkingModelPaths)
                    val appendNoThinkHint = activeProfile.prefersNoThinkDirective && !currentState.thinkingEnabled
                    val preferDirectAnswerHint = supportsThinkingForModel &&
                        !activeProfile.supportsThinkingConfig &&
                        !activeProfile.prefersNoThinkDirective &&
                        !currentState.thinkingEnabled
                    val built = diaryStorage.buildChatSystemInstruction(
                        rolePrompt = rolePrompt,
                        attachedFileNames = activeFileNames,
                        currentDateTimePrompt = nowPrompt,
                        includeReminderInstructions = intentMatched,
                        explicitTargetDateTimeHint = explicitTargetHint,
                        includeDiaryInstructions = diaryEnabled,
                        promptProfile = activeProfile.promptProfile,
                        appendNoThinkHint = appendNoThinkHint,
                        preferDirectAnswerHint = preferDirectAnswerHint
                    )
                    built to activeProfile
                }
                val (systemInstruction, activeModelProfile) = systemInstructionPair
                DiagnosticsLogStore.info(
                    "Prompt",
                    "sysFlags diaryEnabled=$diaryEnabled remindersEnabled=$remindersEnabled " +
                        "intentMatched=$intentMatched hasDiaryBlock=${systemInstruction.contains("[ПАМЯТЬ]")} " +
                        "hasReminderBlock=${systemInstruction.contains(DiaryStorage.REMINDER_ACTION_MARKER)} " +
                        "profile=${activeModelProfile.displayLabel} promptProfile=${activeModelProfile.promptProfile.name} " +
                        "sysLen=${systemInstruction.length}"
                )
                val baseUserQuery = if (text.isNotBlank()) {
                    text
                } else {
                    "Проанализируй прикреплённые файлы и кратко изложи суть."
                }
                // Эфемерный блок напоминаний передаётся только в этот запрос и НЕ сохраняется в историю чата
                val effectiveUserQuery = if (remindersInjected) {
                    "[НАПОМИНАНИЯ И ПЛАНЫ]\n$ephemeralRemindersBlock\n[/НАПОМИНАНИЯ И ПЛАНЫ]\n\n$baseUserQuery"
                } else {
                    baseUserQuery
                }

                val result = safeDocumentRunner.run(
                    systemInstruction = systemInstruction,
                    recentMessages = historyBefore,
                    memoryBlock = preparedMemory.memoryText,
                    attachments = attachments,
                    userQuery = effectiveUserQuery,
                    includeDiaryInstructions = diaryEnabled,
                    remindersEnabled = remindersEnabled,
                    onProgress = { progress ->
                        _uiState.update { state ->
                            if (activeGenerationId == myGenerationId && state.activeChatId == targetChatId && state.isGenerating) {
                                state.copy(documentProcessingProgress = progress)
                            } else {
                                state
                            }
                        }
                    },
                    onPartialThinking = { thinkingPartial ->
                        _uiState.update { state ->
                            if (activeGenerationId == myGenerationId && state.activeChatId == targetChatId && state.isGenerating) {
                                state.copy(streamingThinkingText = thinkingPartial)
                            } else {
                                state
                            }
                        }
                    },
                    onPartialText = { sanitizedPartial ->
                        // Уже очищено и батчировано раз в 2000 мс на Dispatchers.Default в LocalLlmManager
                        _uiState.update { state ->
                            if (activeGenerationId == myGenerationId && state.activeChatId == targetChatId && state.isGenerating) {
                                state.copy(streamingResponseText = sanitizedPartial)
                            } else {
                                state
                            }
                        }
                    }
                )

                // Если пользователь прервал или запустил новую генерацию — не перезаписываем её состояние
                if (activeGenerationId != myGenerationId || !_uiState.value.isGenerating) return@launch

                if (_uiState.value.chats.none { it.id == targetChatId }) {
                    activeGenerationId = 0L
                    _uiState.update {
                        it.copy(
                            isGenerating = false,
                            streamingResponseText = "",
                            streamingThinkingText = "",
                            documentProcessingProgress = null
                        )
                    }
                    return@launch
                }

                result.fold(
                    onSuccess = { generation ->
                        val metrics = generation.metrics
                        val isRemindersActiveNow = _uiState.value.chats
                            .firstOrNull { it.id == targetChatId }
                            ?.remindersEnabled ?: remindersEnabled
                        // 1) Сначала запускаем парсер напоминаний на ПОЛНОМ нетронутом rawOutput — строго ДО санитайзера
                        val reminderApply = if (!generation.wasCancelled && isRemindersActiveNow) {
                            ReminderActionParser.applyFromRawResponse(
                                rawResponseText = generation.rawText,
                                sourceChatId = targetChatId,
                                repository = reminderRepository,
                                onSchedule = { item -> reminderScheduler.schedule(item) },
                                onCancelSchedule = { id -> reminderScheduler.cancel(id) },
                                userQuery = text
                            )
                        } else {
                            ReminderApplyResult()
                        }
                        if (reminderApply.appliedCount > 0) {
                            _pendingNotificationPermissionRequest.value = true
                        }
                        // 2) Только после парсера выполняем финальную очистку ответа для UI
                        val cleanFinalText = withContext(Dispatchers.Default) {
                            ResponseSanitizer.sanitizeAssistantOutput(
                                rawText = generation.text,
                                isStreaming = false
                            )
                        }
                        val rawLen = maxOf(generation.rawLength, generation.rawText.length)
                        val answerChars = cleanFinalText.length
                        val allReasonNotes = buildList {
                            if (reminderApply.skippedCount > 0) addAll(reminderApply.skipReasons)
                            addAll(reminderApply.clampReasons)
                        }
                        val skipReasonPart = if (allReasonNotes.isNotEmpty()) {
                            " reason=${allReasonNotes.joinToString("; ")}"
                        } else {
                            ""
                        }
                        val shouldLogRawPreview = (intentMatched && !reminderApply.reminderTagFound) ||
                            rawLen != answerChars
                        val rawPreviewPart = if (shouldLogRawPreview) {
                            val preview = ReminderActionParser.buildRawPreviewForLog(
                                generation.rawText.ifEmpty { generation.text },
                                maxChars = 240
                            )
                            " rawLen=$rawLen answerChars=$answerChars rawPreview=\"$preview\""
                        } else {
                            ""
                        }
                        val diagNowMillis = System.currentTimeMillis()
                        val nowLocalDiag = ReminderTimeUtils.formatIsoLocalDateTime(diagNowMillis)
                        val zoneDiag = ReminderTimeUtils.formatZoneDiagnostic(diagNowMillis)
                        val savedLocalPart = if (reminderApply.createdOrUpdatedItems.isNotEmpty()) {
                            val savedList = reminderApply.createdOrUpdatedItems.joinToString(",") {
                                ReminderTimeUtils.formatIsoLocalDateTime(it.triggerAtMillis)
                            }
                            " nowLocal=$nowLocalDiag triggerLocal=$savedList savedLocal=$savedList zone=$zoneDiag"
                        } else if (intentMatched || reminderApply.reminderTagFound) {
                            " nowLocal=$nowLocalDiag zone=$zoneDiag"
                        } else {
                            ""
                        }
                        Log.d(
                            PERF_LOG_TAG,
                            String.format(
                                Locale.US,
                                "chatReply ttft=%dms tokPerSec=%.2f cancelled=%b remindersInjected=%b intentMatched=%b reminderTagFound=%b applied=%d skipped=%d%s%s%s mapReduce=%b selectiveMap=%b chunksBefore=%d chunksAfter=%d reduceRounds=%d llmCalls=%d preCompress=%dms peakTokens=%d clustersLoaded=%d (%s) memoryChars=%d cacheHit=%b memPrep=%dms searchMs=%dms totalMs=%d",
                                metrics.ttftMs,
                                metrics.tokensPerSec,
                                generation.wasCancelled,
                                remindersInjected,
                                intentMatched,
                                reminderApply.reminderTagFound,
                                reminderApply.appliedCount,
                                reminderApply.skippedCount,
                                skipReasonPart,
                                savedLocalPart,
                                rawPreviewPart,
                                generation.usedMapReduce,
                                generation.usedSelectiveMap,
                                generation.chunksBeforeFilter,
                                generation.chunksAfterFilter,
                                generation.reduceRounds,
                                generation.llmCallCount,
                                generation.preCompressMs,
                                generation.peakEstimatedInputTokens,
                                preparedMemory.loadedClusterCount,
                                preparedMemory.loadedClusterIds.joinToString(","),
                                preparedMemory.charCount,
                                preparedMemory.fromCache,
                                preparedMemory.prepTimeMs,
                                preparedMemory.searchTimeMs,
                                metrics.totalMs
                            )
                        )
                        DiagnosticsLogStore.info(
                            "Reminders",
                            "remindersInjected=$remindersInjected intentMatched=$intentMatched " +
                                "reminderTagFound=${reminderApply.reminderTagFound} " +
                                "applied=${reminderApply.appliedCount} skipped=${reminderApply.skippedCount}" +
                                "$skipReasonPart$savedLocalPart$rawPreviewPart"
                        )

                        if (generation.wasCancelled && cleanFinalText.isBlank()) {
                            if (activeGenerationId == myGenerationId) activeGenerationId = 0L
                            _uiState.update { state ->
                                if (activeGenerationId == 0L) {
                                    state.copy(
                                        isGenerating = false,
                                        streamingResponseText = "",
                                        streamingThinkingText = "",
                                        documentProcessingProgress = null,
                                        userNotice = appContext.getString(R.string.generation_stopped_notice),
                                        isErrorNotice = false
                                    )
                                } else state
                            }
                            return@launch
                        }

                        if (activeGenerationId != myGenerationId) return@launch
                        activeGenerationId = 0L
                        activeGenerationChatId = null

                        val assistantMsg = ChatMessage(
                            sender = Sender.ASSISTANT,
                            text = cleanFinalText,
                            analysisSummary = generation.analysisSummaryBadge.orEmpty(),
                            thinkingText = generation.thinkingText
                        )
                        val updatedMessages = withUserMsg + assistantMsg
                        val refreshedIndex = chatWriteMutex.withLock {
                            chatStore.writeMessages(targetChatId, updatedMessages)
                            chatStore.refreshSessionMeta(targetChatId)
                        }
                        val updatedBadges = computeRoleBadges(_uiState.value.installedModels)

                        var shouldAutoUpdate = false
                        var nextPersistedCount = 0
                        diaryCounterMutex.withLock {
                            val currentSnap = _uiState.value
                            val isDiaryActiveNow = currentSnap.chats.firstOrNull { it.id == targetChatId }?.diaryEnabled ?: diaryEnabled
                            val baseCount = loadMessagesSinceUpdate(targetChatId)
                            val updatedCount = if (isDiaryActiveNow && !generation.wasCancelled) {
                                baseCount + 2
                            } else {
                                baseCount
                            }
                            if (isDiaryActiveNow && !generation.wasCancelled && updatedCount >= currentSnap.autoUpdateThreshold) {
                                shouldAutoUpdate = true
                            }
                            // НЕ сбрасываем счётчик в 0 до успешного коммита консолидации (защита от потери данных!)
                            nextPersistedCount = updatedCount
                            saveMessagesSinceUpdate(targetChatId, nextPersistedCount)
                        }
                        val updatedDiscoveredThinking = llmManager.getDiscoveredThinkingModelPaths()
                        _uiState.update { state ->
                            val isStillActive = state.activeChatId == targetChatId
                            state.copy(
                                chats = refreshedIndex.chats,
                                modelRoleBadges = updatedBadges,
                                discoveredThinkingModelPaths = updatedDiscoveredThinking,
                                messages = if (isStillActive) updatedMessages else state.messages,
                                isGenerating = false,
                                streamingResponseText = "",
                                streamingThinkingText = "",
                                documentProcessingProgress = null,
                                diaryState = if (isStillActive) {
                                    state.diaryState.copy(lastSearchTimeMs = preparedMemory.searchTimeMs)
                                } else {
                                    state.diaryState
                                },
                                messagesSinceDiaryUpdate = if (isStillActive) nextPersistedCount else state.messagesSinceDiaryUpdate,
                                userNotice = when {
                                    generation.wasCancelled -> appContext.getString(R.string.generation_stopped_notice)
                                    reminderApply.summaryNotice != null -> reminderApply.summaryNotice
                                    else -> state.userNotice
                                },
                                isErrorNotice = if (generation.wasCancelled || reminderApply.summaryNotice != null) {
                                    false
                                } else {
                                    state.isErrorNotice
                                }
                            )
                        }

                        // Этап 3: безопасная очередь консолидации строго ПОСЛЕ завершения ответа/стриминга пользователю
                        if (shouldAutoUpdate) {
                            markChatPendingConsolidation(targetChatId)
                        }
                        drainPendingConsolidations()
                    },
                    onFailure = { error ->
                        if (activeGenerationId != myGenerationId) return@launch
                        activeGenerationId = 0L
                        activeGenerationChatId = null
                        val errText = error.localizedMessage ?: "Неизвестная ошибка генерации"
                        val errorMsg = ChatMessage(sender = Sender.ERROR, text = errText)
                        val updatedMessages = withUserMsg + errorMsg
                        chatWriteMutex.withLock {
                            chatStore.writeMessages(targetChatId, updatedMessages)
                        }
                        _uiState.update { state ->
                            state.copy(
                                messages = if (state.activeChatId == targetChatId) updatedMessages else state.messages,
                                isGenerating = false,
                                streamingResponseText = "",
                                streamingThinkingText = "",
                                documentProcessingProgress = null,
                                userNotice = errText,
                                isErrorNotice = true
                            )
                        }
                        drainPendingConsolidations()
                    }
                )
            } catch (_: CancellationException) {
                if (activeGenerationId == myGenerationId) {
                    activeGenerationId = 0L
                    activeGenerationChatId = null
                    _uiState.update {
                        it.copy(
                            isGenerating = false,
                            streamingResponseText = "",
                            streamingThinkingText = "",
                            documentProcessingProgress = null
                        )
                    }
                }
            }
        }
    }

    fun updateDiaryNow(isAuto: Boolean = false, explicitChatId: String? = null) {
        val state = _uiState.value
        val targetChatId = explicitChatId ?: state.activeChatId
        if (targetChatId.isBlank() || targetChatId in updatingChatIds) return

        viewModelScope.launch {
            val targetSession = _uiState.value.chats.firstOrNull { it.id == targetChatId }
            val diaryEnabled = targetSession?.diaryEnabled ?: true
            if (!diaryEnabled) {
                if (!isAuto) {
                    showNotice(appContext.getString(R.string.diary_disabled_toast), isError = false)
                }
                return@launch
            }
            val readType = targetSession?.diaryReadType ?: DiaryType.FAST
            val writeMode = targetSession?.diaryWriteMode ?: DiaryWriteMode.USED_ONLY

            val dialogMessages = if (targetChatId == _uiState.value.activeChatId) {
                _uiState.value.messages
            } else {
                chatStore.readMessages(targetChatId)
            }.filter { it.sender == Sender.USER || it.sender == Sender.ASSISTANT }

            if (dialogMessages.isEmpty()) {
                if (!isAuto) {
                    showNotice(appContext.getString(R.string.diary_update_need_messages), isError = false)
                }
                return@launch
            }

            if (!llmManager.isReady()) {
                if (isAuto) {
                    markChatPendingConsolidation(targetChatId)
                } else {
                    showNotice(appContext.getString(R.string.diary_update_need_model), isError = true)
                }
                return@launch
            }

            if (isForegroundHeavyBusy()) {
                markChatPendingConsolidation(targetChatId)
                if (!isAuto) {
                    showNotice("Обновление дневника поставлено в очередь до завершения текущей задачи.", isError = false)
                }
                return@launch
            }

            val savedPendingCount = loadMessagesSinceUpdate(targetChatId)
            val plannedDelta = if (savedPendingCount > 0) {
                savedPendingCount.coerceAtMost(dialogMessages.size.coerceAtLeast(1))
            } else {
                dialogMessages.takeLast(DiaryStorage.MAX_CONTEXT_MESSAGES).size.coerceAtLeast(1)
            }

            if (!updatingChatIds.add(targetChatId)) {
                return@launch
            }
            val enqueued = diaryWorker.enqueue(
                DiaryBackgroundWorker.UpdateTask(
                    chatId = targetChatId,
                    readType = readType,
                    writeMode = writeMode,
                    dialogMessages = dialogMessages,
                    messagesDelta = plannedDelta,
                    isAuto = isAuto,
                    canProceed = { _uiState.value.chats.any { it.id == targetChatId } },
                    isForegroundBusy = { isForegroundHeavyBusy() },
                    onStarted = { chatId ->
                        updatingChatIds.add(chatId)
                        _uiState.update { current ->
                            if (current.activeChatId == chatId) {
                                current.copy(diaryState = current.diaryState.copy(isUpdating = true))
                            } else {
                                current
                            }
                        }
                    },
                    onSuccess = { chatId, updatedDiary, processedDelta, auto ->
                        viewModelScope.launch {
                            val remainingCount: Int
                            val stillNeedsRun: Boolean
                            diaryCounterMutex.withLock {
                                val prevCount = loadMessagesSinceUpdate(chatId)
                                remainingCount = (prevCount - processedDelta).coerceAtLeast(0)
                                saveMessagesSinceUpdate(chatId, remainingCount)
                                stillNeedsRun = remainingCount >= _uiState.value.autoUpdateThreshold
                                if (!stillNeedsRun) {
                                    clearChatPendingConsolidation(chatId)
                                } else {
                                    markChatPendingConsolidation(chatId)
                                }
                            }
                            val refreshedIndex = chatStore.refreshSessionMeta(chatId)
                            updatingChatIds.remove(chatId)
                            _uiState.update { current ->
                                current.copy(
                                    chats = refreshedIndex.chats,
                                    diaryState = if (current.activeChatId == chatId) {
                                        updatedDiary.copy(isUpdating = false)
                                    } else {
                                        current.diaryState.copy(isUpdating = current.activeChatId in updatingChatIds)
                                    },
                                    messagesSinceDiaryUpdate = if (current.activeChatId == chatId) {
                                        remainingCount
                                    } else {
                                        current.messagesSinceDiaryUpdate
                                    },
                                    userNotice = if (updatedDiary.lastConsolidationReport?.fallbackLogged == true) {
                                        appContext.getString(R.string.diary_fallback_logged_toast)
                                    } else if (auto) {
                                        appContext.getString(R.string.diary_updated_auto_toast)
                                    } else {
                                        appContext.getString(R.string.diary_updated_manual_toast)
                                    },
                                    isErrorNotice = false
                                )
                            }
                            if (stillNeedsRun) {
                                drainPendingConsolidations()
                            }
                        }
                    },
                    onFailure = { chatId, errorMessage, auto ->
                        updatingChatIds.remove(chatId)
                        // Сохраняем счётчик сообщений нетронутым при ошибке — данные не теряются
                        _uiState.update { current ->
                            current.copy(
                                diaryState = if (current.activeChatId == chatId) {
                                    current.diaryState.copy(isUpdating = false)
                                } else {
                                    current.diaryState
                                },
                                userNotice = if (auto) current.userNotice else errorMessage,
                                isErrorNotice = if (auto) current.isErrorNotice else true
                            )
                        }
                    },
                    onSkipped = { chatId, reason, auto ->
                        updatingChatIds.remove(chatId)
                        if (reason == "deferred_busy" || reason == "model_not_ready" || reason == "model_unloaded") {
                            markChatPendingConsolidation(chatId)
                        } else if (reason == "cancelled_before_start" || reason == "cancelled_while_waiting") {
                            // Если чат удалён — очищаем очередь
                            if (_uiState.value.chats.none { it.id == chatId }) {
                                clearChatPendingConsolidation(chatId)
                            }
                        }
                        _uiState.update { current ->
                            if (current.activeChatId == chatId) {
                                current.copy(
                                    diaryState = current.diaryState.copy(isUpdating = false),
                                    userNotice = if (!auto && reason == "deferred_busy") {
                                        "Обновление дневника отложено: модель занята текущей задачей."
                                    } else {
                                        current.userNotice
                                    }
                                )
                            } else {
                                current
                            }
                        }
                    }
                )
            )
            if (!enqueued) {
                updatingChatIds.remove(targetChatId)
            }
        }
    }

    fun inspectDiaryType(type: DiaryType) {
        val targetChatId = _uiState.value.activeChatId
        if (targetChatId.isBlank()) return
        loadDiaryJob?.cancel()
        loadDiaryJob = viewModelScope.launch {
            val loaded = diaryStorage.read(targetChatId, type, _uiState.value.diaryState.selectedFilePath)
            _uiState.update {
                if (it.activeChatId == targetChatId) {
                    it.copy(diaryState = loaded.copy(isUpdating = targetChatId in updatingChatIds))
                } else it
            }
        }
    }

    fun refreshDiaryFromDisk() {
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank()) return
        inspectDiaryType(state.activeReadType)
    }

    fun selectDiaryFile(relativePath: String) {
        val state = _uiState.value
        val targetChatId = state.activeChatId
        val expectedReadType = state.activeReadType
        if (targetChatId.isBlank()) return
        viewModelScope.launch {
            val content = diaryStorage.readDiaryFile(targetChatId, expectedReadType, relativePath)
            _uiState.update { current ->
                if (current.activeChatId == targetChatId && current.activeReadType == expectedReadType) {
                    current.copy(
                        diaryState = current.diaryState.copy(
                            selectedFilePath = relativePath,
                            selectedFileContent = content
                        )
                    )
                } else current
            }
        }
    }

    fun saveManualDiaryFile(relativePath: String, content: String) {
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank()) return
        viewModelScope.launch {
            val result = diaryStorage.saveManualDiaryFile(targetChatId, state.activeReadType, relativePath, content)
            result.fold(
                onSuccess = { updated ->
                    _uiState.update { current ->
                        if (current.activeChatId == targetChatId) {
                            current.copy(
                                diaryState = updated.copy(isUpdating = current.diaryState.isUpdating),
                                userNotice = appContext.getString(R.string.diary_file_saved_toast),
                                isErrorNotice = false
                            )
                        } else current
                    }
                },
                onFailure = { err ->
                    showNotice(err.localizedMessage ?: "Не удалось сохранить файл", isError = true)
                }
            )
        }
    }

    fun verifyDiaryIntegrity() {
        if (_uiState.value.modelState is ModelState.Loading || isModelSwitching) {
            showNotice("Дождитесь завершения загрузки модели перед проверкой дневника.", isError = false)
            return
        }
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank()) return
        viewModelScope.launch {
            val report = diaryStorage.verifyDiaryIntegrity(targetChatId, state.activeReadType, repair = true)
            val reloaded = diaryStorage.read(targetChatId, state.activeReadType, state.diaryState.selectedFilePath)
            val summary = if (report.brokenLinksFound.isEmpty() && report.asymmetricLinksRepaired == 0 && report.missingFiles.isEmpty()) {
                appContext.getString(
                    R.string.diary_integrity_ok_toast,
                    report.checkedClusters,
                    report.checkedFiles
                )
            } else {
                appContext.getString(
                    R.string.diary_integrity_repaired_toast,
                    report.brokenLinksFound.size,
                    report.asymmetricLinksRepaired,
                    report.missingFiles.size
                )
            }
            _uiState.update { current ->
                if (current.activeChatId == targetChatId) {
                    current.copy(
                        diaryState = reloaded.copy(
                            isUpdating = current.diaryState.isUpdating,
                            lastIntegrityReport = report
                        ),
                        userNotice = summary,
                        isErrorNotice = report.missingFiles.isNotEmpty()
                    )
                } else current
            }
        }
    }

    fun reindexCurrentDiary() {
        if (_uiState.value.modelState is ModelState.Loading || isModelSwitching) {
            showNotice("Дождитесь завершения загрузки модели перед переиндексацией.", isError = false)
            return
        }
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank() || state.diaryState.isUpdating) return
        viewModelScope.launch {
            val report = diaryStorage.reindexDiary(targetChatId, state.activeReadType)
            val reloaded = diaryStorage.read(targetChatId, state.activeReadType, state.diaryState.selectedFilePath)
            _uiState.update { current ->
                if (current.activeChatId == targetChatId) {
                    current.copy(
                        diaryState = reloaded.copy(
                            isUpdating = current.diaryState.isUpdating,
                            lastSearchTimeMs = current.diaryState.lastSearchTimeMs
                        ),
                        userNotice = appContext.getString(
                            R.string.diary_reindexed_toast,
                            report.clusterCount,
                            report.shardCount
                        ),
                        isErrorNotice = false
                    )
                } else current
            }
        }
    }

    fun clearCurrentDiary() {
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank()) return
        viewModelScope.launch {
            val cleared = diaryStorage.clearChatDiary(targetChatId, state.activeReadType)
            saveMessagesSinceUpdate(targetChatId, 0)
            val refreshedIndex = chatStore.refreshSessionMeta(targetChatId)
            _uiState.update { current ->
                current.copy(
                    chats = refreshedIndex.chats,
                    diaryState = if (current.activeChatId == targetChatId) cleared else current.diaryState,
                    messagesSinceDiaryUpdate = if (current.activeChatId == targetChatId) 0 else current.messagesSinceDiaryUpdate,
                    userNotice = appContext.getString(R.string.diary_cleared_toast),
                    isErrorNotice = false
                )
            }
        }
    }

    fun exportCurrentDiaryToUri(uri: Uri) {
        val state = _uiState.value
        val targetChatId = state.activeChatId
        if (targetChatId.isBlank()) return
        viewModelScope.launch {
            val exported = withContext(Dispatchers.IO) {
                val bundle = diaryStorage.exportDiaryBundle(targetChatId, state.activeReadType)
                if (bundle.isBlank()) return@withContext false
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bundle.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: return@withContext false
                true
            }
            if (exported) {
                showNotice(appContext.getString(R.string.diary_exported_toast), isError = false)
            } else {
                showNotice(appContext.getString(R.string.diary_export_empty_toast), isError = true)
            }
        }
    }

    fun clearChat() {
        val targetChatId = _uiState.value.activeChatId
        if (targetChatId.isBlank()) return
        val wasGeneratingActive = _uiState.value.isGenerating
        val cancelledJobId = if (wasGeneratingActive) activeGenerationId.takeIf { it > 0L } else null
        if (wasGeneratingActive) {
            activeGenerationId = 0L
        }
        val jobToCancel = if (wasGeneratingActive) generationJob.also { generationJob = null } else null
        jobToCancel?.cancel()
        diaryWorker.cancelPendingForChat(targetChatId)
        clearChatPendingConsolidation(targetChatId)
        viewModelScope.launch {
            if (wasGeneratingActive) {
                withContext(Dispatchers.IO) {
                    llmManager.cancelGeneration(
                        caller = "ChatViewModel.clearChat",
                        reason = "user_clear_chat",
                        jobId = cancelledJobId
                    )
                }
                withTimeoutOrNull(1_500L) { jobToCancel?.join() }
            }
            val refreshedIndex = chatWriteMutex.withLock {
                chatStore.writeMessages(targetChatId, emptyList())
                chatStore.refreshSessionMeta(targetChatId)
            }
            diaryCounterMutex.withLock {
                saveMessagesSinceUpdate(targetChatId, 0)
            }
            _uiState.update {
                if (it.activeChatId == targetChatId) {
                    it.copy(
                        chats = refreshedIndex.chats,
                        messages = emptyList(),
                        messagesSinceDiaryUpdate = 0,
                        isGenerating = false,
                        streamingResponseText = "",
                        streamingThinkingText = "",
                        documentProcessingProgress = null
                    )
                } else {
                    it.copy(chats = refreshedIndex.chats)
                }
            }
        }
    }

    fun consumeNotice() {
        _uiState.update { it.copy(userNotice = null, isErrorNotice = false) }
    }

    fun loadRemindersForCalendar() {
        viewModelScope.launch {
            reminderRepository.refreshFromDisk()
        }
    }

    fun consumeNotificationPermissionRequest() {
        _pendingNotificationPermissionRequest.value = false
    }

    fun addManualReminder(
        title: String,
        note: String,
        triggerAtMillis: Long,
        recurrence: RecurrenceRule,
        intervalValue: Int = 1
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val effectiveTrigger = if (recurrence != RecurrenceRule.ONCE && triggerAtMillis <= now) {
                ReminderTimeUtils.computeNextTriggerMillis(
                    baseMillis = triggerAtMillis,
                    recurrence = recurrence,
                    intervalValue = intervalValue,
                    afterMillis = now
                ) ?: triggerAtMillis
            } else {
                triggerAtMillis
            }
            val item = ReminderItem(
                title = cleanTitle,
                note = note.trim(),
                triggerAtMillis = effectiveTrigger,
                recurrence = recurrence,
                intervalValue = intervalValue.coerceAtLeast(1),
                isEnabled = recurrence != RecurrenceRule.ONCE || effectiveTrigger > now,
                createdAtMillis = now,
                sourceChatId = _uiState.value.activeChatId.ifBlank { null }
            )
            reminderRepository.add(item)
            if (item.isEnabled) {
                reminderScheduler.schedule(item, now)
                _pendingNotificationPermissionRequest.value = true
            }
            showNotice(
                "Напоминание добавлено: ${ReminderTimeUtils.formatShortDateTime(item.triggerAtMillis)}",
                isError = false
            )
        }
    }

    fun updateReminder(
        id: String,
        title: String,
        note: String,
        triggerAtMillis: Long,
        recurrence: RecurrenceRule,
        intervalValue: Int = 1,
        isEnabled: Boolean
    ) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return
        viewModelScope.launch {
            val existing = reminderRepository.getById(id) ?: return@launch
            val now = System.currentTimeMillis()
            val effectiveTrigger = if (recurrence != RecurrenceRule.ONCE && triggerAtMillis <= now) {
                ReminderTimeUtils.computeNextTriggerMillis(
                    baseMillis = triggerAtMillis,
                    recurrence = recurrence,
                    intervalValue = intervalValue,
                    afterMillis = now
                ) ?: triggerAtMillis
            } else {
                triggerAtMillis
            }
            val updated = existing.copy(
                title = cleanTitle,
                note = note.trim(),
                triggerAtMillis = effectiveTrigger,
                recurrence = recurrence,
                intervalValue = intervalValue.coerceAtLeast(1),
                isEnabled = isEnabled
            )
            reminderRepository.update(updated)
            if (updated.isEnabled) {
                reminderScheduler.schedule(updated, now)
                _pendingNotificationPermissionRequest.value = true
            } else {
                reminderScheduler.cancel(updated.id)
            }
            showNotice(
                "Напоминание обновлено: ${ReminderTimeUtils.formatShortDateTime(updated.triggerAtMillis)}",
                isError = false
            )
        }
    }

    fun toggleReminder(id: String, enabled: Boolean) {
        viewModelScope.launch {
            val updated = reminderRepository.toggleEnabled(id, enabled) ?: return@launch
            if (enabled) {
                val now = System.currentTimeMillis()
                val scheduled = if (updated.triggerAtMillis <= now && updated.recurrence != RecurrenceRule.ONCE) {
                    val next = ReminderTimeUtils.computeNextTriggerMillis(
                        baseMillis = updated.triggerAtMillis,
                        recurrence = updated.recurrence,
                        intervalValue = updated.intervalValue,
                        afterMillis = now
                    ) ?: updated.triggerAtMillis
                    val shifted = updated.copy(triggerAtMillis = next)
                    reminderRepository.update(shifted)
                    shifted
                } else {
                    updated
                }
                reminderScheduler.schedule(scheduled, now)
                _pendingNotificationPermissionRequest.value = true
            } else {
                reminderScheduler.cancel(id)
            }
        }
    }

    fun deleteReminder(id: String) {
        viewModelScope.launch {
            if (reminderRepository.delete(id)) {
                reminderScheduler.cancel(id)
                showNotice(appContext.getString(R.string.reminder_deleted_notice), isError = false)
            }
        }
    }

    fun deleteInactiveReminders() {
        viewModelScope.launch {
            val removedIds = reminderRepository.deleteInactive()
            if (removedIds.isNotEmpty()) {
                removedIds.forEach { reminderScheduler.cancel(it) }
                showNotice(
                    appContext.getString(R.string.reminders_inactive_deleted_notice, removedIds.size),
                    isError = false
                )
            }
        }
    }

    fun canScheduleExactAlarms(): Boolean = reminderScheduler.canScheduleExactAlarms()

    fun getReminderPermissionsStatus(): ReminderPermissionsStatus =
        reminderScheduler.getPermissionsStatus()

    fun sendInstantTestNotification(): Pair<Boolean, String?> =
        reminderScheduler.showInstantTestNotification()

    private fun showNotice(message: String, isError: Boolean) {
        _uiState.update { it.copy(userNotice = message, isErrorNotice = isError) }
    }

    override fun onCleared() {
        diaryWorker.shutdown()
        llmManager.close(caller = "ChatViewModel.onCleared", reason = "viewmodel_cleared")
        super.onCleared()
    }

    companion object {
        private const val PREFS_NAME = "ai_diary_ui_prefs"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_CUSTOM_THEME_OVERRIDES = "custom_theme_overrides"
        private const val KEY_AUTO_UPDATE_THRESHOLD = "auto_update_threshold"
        private const val KEY_THINKING_ENABLED = "thinking_enabled"
        private const val KEY_DEVELOPER_MODE = "developer_mode_enabled"
        private const val KEY_SHOW_COMPACT_METRICS = "show_compact_metrics_strip"
        private const val KEY_MODEL_LOADING_PATH = "model_loading_in_progress_path"
        private const val KEY_MSG_SINCE_PREFIX = "msg_since_update_"
        private const val KEY_PENDING_CONSOLIDATION_CHATS = "pending_consolidation_chats"
        private const val STATE_ACTIVE_CHAT_ID = "saved_active_chat_id"
        private const val STATE_PENDING_MODEL_PATH = "saved_pending_model_path"
        private const val STATE_PENDING_MODEL_URI = "saved_pending_model_uri"
        private const val DEFAULT_AUTO_UPDATE_THRESHOLD = 6
        const val MIN_AUTO_UPDATE_THRESHOLD = 2
        const val MAX_AUTO_UPDATE_THRESHOLD = 100
        const val AUTO_UPDATE_STEP = 2
        private const val THINKING_DEBOUNCE_MS = 300L
        private const val STOP_DEDUP_WINDOW_MS = 350L
        private const val PERF_LOG_TAG = "AiDiaryPerf"

        private fun normalizeThreshold(raw: Int): Int {
            val clamped = raw.coerceIn(MIN_AUTO_UPDATE_THRESHOLD, MAX_AUTO_UPDATE_THRESHOLD)
            return if (clamped % AUTO_UPDATE_STEP != 0) {
                (clamped - 1).coerceAtLeast(MIN_AUTO_UPDATE_THRESHOLD)
            } else {
                clamped
            }
        }
    }
}
