package com.example

import java.io.File
import java.util.UUID

enum class Sender {
    USER,
    ASSISTANT,
    ERROR
}

enum class ThemeMode(val id: String, val label: String) {
    SYSTEM("system", "Системная"),
    LIGHT("light", "Светлая"),
    DARK("dark", "Тёмная");

    companion object {
        fun fromId(id: String?): ThemeMode = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

enum class LlmBackendPreference(
    val id: String,
    val label: String,
    val description: String
) {
    AUTO(
        id = "auto",
        label = "AUTO",
        description = "Сначала пробует GPU, при ошибке автоматически откатывается на CPU"
    ),
    GPU(
        id = "gpu",
        label = "GPU",
        description = "Ускорение на видеоускорителе (с безопасным откатом на CPU при сбое)"
    ),
    CPU(
        id = "cpu",
        label = "CPU",
        description = "Максимальная стабильность и совместимость на процессоре"
    );

    companion object {
        fun fromId(id: String?): LlmBackendPreference =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
    }
}

enum class StreamRenderMode(
    val id: String,
    val label: String,
    val description: String,
    val flushIntervalMs: Long?
) {
    BEAUTIFUL(
        id = "beautiful",
        label = "Красивый",
        description = "Плавный посимвольный вывод текста по мере генерации",
        flushIntervalMs = 0L
    ),
    BALANCED(
        id = "balanced",
        label = "Баланс",
        description = "Обновление экрана каждые 2 секунды (меньше нагрузки на CPU)",
        flushIntervalMs = StreamingUiBuffer.STREAM_UI_FLUSH_INTERVAL_MS
    ),
    FULL(
        id = "full",
        label = "Полный",
        description = "Вывод ответа только после завершения генерации",
        flushIntervalMs = null
    );

    companion object {
        fun fromId(id: String?): StreamRenderMode =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
    }
}

enum class DiaryWriteMode(val id: String, val title: String, val description: String) {
    USED_ONLY(
        id = "used_only",
        title = "Используемый",
        description = "Запись идёт только в дневник типа, выбранного для чтения"
    ),
    ALL(
        id = "all",
        title = "Все",
        description = "Запись идёт в дневники сразу всех 8 типов"
    );

    companion object {
        fun fromId(id: String?): DiaryWriteMode = entries.firstOrNull { it.id == id } ?: USED_ONLY
    }
}

enum class DiaryType(
    val id: String,
    val title: String,
    val messageLimit: Int?, // null = безлимит (∞)
    val limitLabel: String,
    val strategySummary: String,
    val readAccelerationSummary: String,
    val maxReadClusters: Int,
    val usesTopicShards: Boolean,
    val usesColdShards: Boolean,
    val usesInvertedIndex: Boolean
) {
    FAST(
        id = "fast",
        title = "Быстрый",
        messageLimit = 2_000,
        limitLabel = "2 000 (1000/1000)",
        strategySummary = "Агрессивный телеграф, жёсткое слияние дублей",
        readAccelerationSummary = "1 компактный .txt, чтение целиком",
        maxReadClusters = Int.MAX_VALUE,
        usesTopicShards = false,
        usesColdShards = false,
        usesInvertedIndex = false
    ),
    SMART_FAST(
        id = "smart_fast",
        title = "Умный быстрый",
        messageLimit = 2_000,
        limitLabel = "2 000 (1000/1000)",
        strategySummary = "Веса фактов: важное в полстроки, мелочи в тег",
        readAccelerationSummary = "Фикс. лимит на кластер + фильтр по тегам",
        maxReadClusters = 4,
        usesTopicShards = false,
        usesColdShards = false,
        usesInvertedIndex = false
    ),
    SMART(
        id = "smart",
        title = "Умный",
        messageLimit = 10_000,
        limitLabel = "10 000 (5000/5000)",
        strategySummary = "Ключевое с датами и контекстом, второстепенное кратко",
        readAccelerationSummary = "#IDX + загрузка 2–3 релевантных кластеров",
        maxReadClusters = 3,
        usesTopicShards = false,
        usesColdShards = false,
        usesInvertedIndex = false
    ),
    SMART_EXTENDED(
        id = "smart_extended",
        title = "Умная расширенная",
        messageLimit = 100_000,
        limitLabel = "100 000",
        strategySummary = "Двухслойное сжатие: суть в кластере, детали в под-блоках",
        readAccelerationSummary = "Шарды topics/*.txt + LRU-кэш кластеров",
        maxReadClusters = 3,
        usesTopicShards = true,
        usesColdShards = false,
        usesInvertedIndex = true
    ),
    SMART_ULTRA_WIDE(
        id = "smart_ultra_wide",
        title = "Умная сверхширокая",
        messageLimit = 1_000_000,
        limitLabel = "1 000 000",
        strategySummary = "Отсечение устаревших черновиков в архив связей",
        readAccelerationSummary = "3 уровня: domains → clusters → facts + топ-K",
        maxReadClusters = 2,
        usesTopicShards = false,
        usesColdShards = true,
        usesInvertedIndex = true
    ),
    SMART_DETAILED(
        id = "smart_detailed",
        title = "Умная подробная",
        messageLimit = 10_000_000,
        limitLabel = "10 000 000",
        strategySummary = "Сжатое хранение с причинно-следственными связями и хронологией",
        readAccelerationSummary = "Внешний BM25/TF-IDF индекс + холодные .txt шарды",
        maxReadClusters = 2,
        usesTopicShards = false,
        usesColdShards = true,
        usesInvertedIndex = true
    ),
    DETAILED(
        id = "detailed",
        title = "Подробная",
        messageLimit = 100_000,
        limitLabel = "100 000",
        strategySummary = "Хронологические выжимки почти всех реплик (минимум сжатия)",
        readAccelerationSummary = "Жёсткое окно по последним шардам + поиск по датам",
        maxReadClusters = 3,
        usesTopicShards = false,
        usesColdShards = true,
        usesInvertedIndex = true
    ),
    SMART_UNLIMITED(
        id = "smart_unlimited",
        title = "Умная безграничная",
        messageLimit = null,
        limitLabel = "∞",
        strategySummary = "Умный алгоритм + фоновая консолидация редких фактов",
        readAccelerationSummary = "Постоянный #IDX + ленивая подгрузка шардов",
        maxReadClusters = 2,
        usesTopicShards = false,
        usesColdShards = true,
        usesInvertedIndex = true
    );

    companion object {
        fun fromId(id: String?): DiaryType = entries.firstOrNull { it.id == id } ?: FAST
    }
}

object Gemma4ModelDetector {
    private val gemma4Regex = Regex(
        """gemma[\s\-_]*4(?=$|[\s\-_.]|e\d|it\b)""",
        RegexOption.IGNORE_CASE
    )

    fun isGemma4(modelNameOrPath: String?): Boolean {
        if (modelNameOrPath.isNullOrBlank()) return false
        val baseName = modelNameOrPath.substringAfterLast('/').substringAfterLast('\\')
        return gemma4Regex.containsMatchIn(baseName)
    }
}

data class AttachedFileDraft(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val extension: String,
    val sizeBytes: Long,
    val extractedText: String,
    val extractionTimeMs: Long = 0L,
    val warning: String? = null
) {
    val charCount: Int get() = extractedText.length
}

data class AttachmentMeta(
    val fileName: String,
    val sizeBytes: Long = 0L,
    val charCount: Int = 0
)

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: Sender,
    val text: String,
    val attachmentNames: List<String> = emptyList(),
    val attachmentMetas: List<AttachmentMeta> = emptyList(),
    val analysisSummary: String = "",
    val thinkingText: String = "",
    val timestampMillis: Long = System.currentTimeMillis()
)

data class ChatSession(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val messageCount: Int = 0,
    val hasDiary: Boolean = false,
    val diaryEnabled: Boolean = true,
    val diaryWriteMode: DiaryWriteMode = DiaryWriteMode.USED_ONLY,
    val diaryReadType: DiaryType = DiaryType.FAST,
    val systemRolePrompt: String = ""
)

data class InstalledModelInfo(
    val path: String,
    val fileName: String,
    val sizeBytes: Long
)

sealed class ModelState {
    data object NotSelected : ModelState()
    data class PermissionRequired(val message: String, val pendingPath: String? = null) : ModelState()
    data class Loading(
        val fileName: String,
        val statusMessage: String? = null,
        val progressPercent: Int? = null
    ) : ModelState()
    data class Ready(val fileName: String, val filePath: String, val fileSizeBytes: Long) : ModelState()
    data class Error(val message: String, val lastFileName: String? = null) : ModelState()
}

data class DiaryState(
    val chatId: String = "",
    val diaryType: DiaryType = DiaryType.FAST,
    val content: String = "",
    val lastUpdatedMillis: Long = 0L,
    val filePath: String = "",
    val clusterCount: Int = 0,
    val shardCount: Int = 0,
    val totalIndexedMessages: Int = 0,
    val isUpdating: Boolean = false,
    val clusters: List<ManifestClusterEntry> = emptyList(),
    val files: List<DiaryFileInfo> = emptyList(),
    val selectedFilePath: String? = null,
    val selectedFileContent: String = "",
    val lastConsolidationReport: DiaryConsolidationReport? = null,
    val lastIntegrityReport: IntegrityReport? = null,
    val indexSizeBytes: Long = 0L,
    val lastSearchTimeMs: Long = 0L,
    val lastTouchedFilesCount: Int = 0
)

data class ChatUiState(
    val chats: List<ChatSession> = emptyList(),
    val activeChatId: String = "",
    val pinnedChatId: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val customThemeOverrides: com.example.ui.theme.CustomThemeOverrides = com.example.ui.theme.CustomThemeOverrides(),
    val streamRenderMode: StreamRenderMode = StreamRenderMode.BALANCED,
    val backendPreference: LlmBackendPreference = LlmBackendPreference.AUTO,
    val maxNumTokensPreference: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val requestedMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val activeMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val contextFallbackReason: String? = null,
    val activeBackendName: String = "",
    val activeBackendIsFallback: Boolean = false,
    val thinkingEnabled: Boolean = false,
    val developerModeEnabled: Boolean = false,
    val showCompactMetricsStrip: Boolean = false,
    val lastInferenceMetrics: InferenceMetricsRecord? = null,
    val messages: List<ChatMessage> = emptyList(),
    val modelState: ModelState = ModelState.NotSelected,
    val installedModels: List<InstalledModelInfo> = emptyList(),
    val modelRoleBadges: Map<String, ModelRoleBadge> = emptyMap(),
    val availableDownloads: List<File> = emptyList(),
    val hasStoragePermission: Boolean = false,
    val diaryState: DiaryState = DiaryState(),
    val isGenerating: Boolean = false,
    val streamingResponseText: String = "",
    val streamingThinkingText: String = "",
    val documentProcessingProgress: SafeDocumentRunner.DocumentProcessingProgress? = null,
    val pendingAttachments: List<AttachedFileDraft> = emptyList(),
    val isExtractingAttachments: Boolean = false,
    val messagesSinceDiaryUpdate: Int = 0,
    val autoUpdateThreshold: Int = 6,
    val pendingConsolidationCount: Int = 0,
    val userNotice: String? = null,
    val isErrorNotice: Boolean = false
) {
    val activeChat: ChatSession?
        get() = chats.firstOrNull { it.id == activeChatId }

    val activeDiaryEnabled: Boolean
        get() = activeChat?.diaryEnabled ?: true

    val activeReadType: DiaryType
        get() = activeChat?.diaryReadType ?: DiaryType.FAST

    val activeWriteMode: DiaryWriteMode
        get() = activeChat?.diaryWriteMode ?: DiaryWriteMode.USED_ONLY

    val activeRolePrompt: String
        get() = activeChat?.systemRolePrompt.orEmpty()

    val isGemma4ModelActive: Boolean
        get() = when (val state = modelState) {
            is ModelState.Ready -> Gemma4ModelDetector.isGemma4(state.fileName) ||
                Gemma4ModelDetector.isGemma4(state.filePath)
            else -> false
        }

    val canSend: Boolean
        get() = modelState is ModelState.Ready && !isGenerating && activeChatId.isNotBlank()
}
