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
    val uiLabel: String,
    val description: String
) {
    AUTO(
        id = "auto",
        label = "AUTO",
        uiLabel = "Авто",
        description = "Сначала использует графический ускоритель, при ошибке переключается на процессор"
    ),
    GPU(
        id = "gpu",
        label = "GPU",
        uiLabel = "Графика",
        description = "Ускорение на графическом чипе с безопасным переходом на процессор при сбое"
    ),
    CPU(
        id = "cpu",
        label = "CPU",
        uiLabel = "Процессор",
        description = "Максимальная стабильность и совместимость на процессоре"
    );

    companion object {
        fun fromId(id: String?): LlmBackendPreference =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: CPU

        fun toUiLabel(backendName: String): String = when (backendName.trim().uppercase()) {
            "AUTO" -> AUTO.uiLabel
            "GPU" -> GPU.uiLabel
            "CPU" -> CPU.uiLabel
            else -> backendName
        }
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
        description = "Обновление экрана каждые 2 секунды (меньше нагрузки на устройство)",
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
        strategySummary = "Только самое главное и объединение повторов",
        readAccelerationSummary = "Один компактный дневник, читается целиком",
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
        strategySummary = "Важное хранится подробнее, мелочи сворачиваются",
        readAccelerationSummary = "Быстрый отбор по темам с ограничением объёма",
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
        strategySummary = "Ключевые факты с датами и контекстом, детали кратко",
        readAccelerationSummary = "Быстрый поиск и подгрузка 2–3 подходящих тем",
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
        strategySummary = "Два уровня памяти: суть сверху, подробности внутри",
        readAccelerationSummary = "Хранение по отдельным темам с быстрым доступом",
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
        strategySummary = "Старые черновики автоматически убираются в архив",
        readAccelerationSummary = "Трёхуровневый поиск от разделов к фактам",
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
        strategySummary = "Сжатое хранение с причинами, следствиями и датами",
        readAccelerationSummary = "Умный поиск по всему архиву записей",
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
        strategySummary = "Подробные заметки почти по всем сообщениям",
        readAccelerationSummary = "Окно последних записей и поиск по датам",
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
        strategySummary = "Умная запись с автоматическим объединением редких фактов",
        readAccelerationSummary = "Постоянный указатель и подгрузка нужных тем по запросу",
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

/**
 * Определяет все модели, поддерживающие режим размышлений (thinking/reasoning),
 * включая семейства и модели, которых нет в предустановленном списке, а также
 * модели, у которых наличие размышлений было обнаружено во время генерации.
 */
object ThinkingModelDetector {
    private val thinkingNameRegex = Regex(
        """gemma[\s\-_]*4(?=$|[\s\-_.]|e\d|it\b)|""" +
            """qwen[\s\-_]*3(?:\.\d+)?(?=$|[\s\-_.]|b\b|coder|instruct|thinking|vl)|""" +
            """\bqwq\b|""" +
            """ornith|""" +
            """deepseek[\s\-_]*(?:r\d|reasoner|distill|v3[\s._]?[12])|""" +
            """(?:^|[\s\-_.])r1(?:$|[\s\-_.])|""" +
            """reason(?:er|ing)|""" +
            """think(?:er|ing)?|""" +
            """openthinker|""" +
            """smollm[\s\-_]*3|""" +
            """gpt[\s\-_]*oss|""" +
            """magistral|""" +
            """glm[\s\-_]*(?:z1|4[\s._]?[567]|5)|""" +
            """minimax[\s\-_]*m1|""" +
            """kimi[\s\-_]*k\d|""" +
            """exaone[\s\-_]*deep|""" +
            """skywork[\s\-_]*o1|""" +
            """sky[\s\-_]*t1|""" +
            """bespoke[\s\-_]*stratos|""" +
            """chain[\s\-_]*of[\s\-_]*thought|""" +
            """(?:^|[\s\-_.])(?:cot|o1|o3|o4)(?:$|[\s\-_.])|""" +
            """nemotron[\s\-_]*(?:nano|super|ultra|think|reason)|""" +
            """seed[\s\-_]*thinking|""" +
            """(?:^|[\s\-_.])s1(?:[\s._]\d)?(?:$|[\s\-_.])""",
        RegexOption.IGNORE_CASE
    )

    private val thinkingTagRegex = Regex(
        """<\|channel>\s*thought\b|<thought>|</thought>|<think>|</think>|<｜think｜>|<｜/think｜>""",
        RegexOption.IGNORE_CASE
    )

    fun supportsThinkingByName(modelNameOrPath: String?): Boolean {
        if (modelNameOrPath.isNullOrBlank()) return false
        val baseName = modelNameOrPath.substringAfterLast('/').substringAfterLast('\\')
        return thinkingNameRegex.containsMatchIn(baseName)
    }

    fun supportsThinking(
        modelNameOrPath: String?,
        discoveredPaths: Set<String> = emptySet()
    ): Boolean {
        if (modelNameOrPath.isNullOrBlank()) return false
        if (discoveredPaths.contains(modelNameOrPath)) return true
        return supportsThinkingByName(modelNameOrPath)
    }

    fun outputContainsThinkingTags(rawText: String, channelThought: String = ""): Boolean {
        if (channelThought.isNotBlank()) return true
        if (rawText.isEmpty()) return false
        return thinkingTagRegex.containsMatchIn(rawText)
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
    val remindersEnabled: Boolean = true,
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
    val backendPreference: LlmBackendPreference = LlmBackendPreference.CPU,
    val maxNumTokensPreference: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val requestedMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val activeMaxNumTokens: Int = TokenEstimator.MAX_CONTEXT_TOKENS,
    val contextFallbackReason: String? = null,
    val activeBackendName: String = "",
    val activeBackendIsFallback: Boolean = false,
    val thinkingEnabled: Boolean = false,
    val discoveredThinkingModelPaths: Set<String> = emptySet(),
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

    val activeRemindersEnabled: Boolean
        get() = activeChat?.remindersEnabled ?: true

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

    val supportsThinkingForActiveModel: Boolean
        get() = when (val state = modelState) {
            is ModelState.Ready -> {
                ModelProfileResolver.resolve(state.fileName, state.fileSizeBytes).supportsThinkingToggle ||
                    ThinkingModelDetector.supportsThinking(state.fileName, discoveredThinkingModelPaths) ||
                    ThinkingModelDetector.supportsThinking(state.filePath, discoveredThinkingModelPaths)
            }
            else -> false
        }

    val canSend: Boolean
        get() = modelState is ModelState.Ready && !isGenerating && activeChatId.isNotBlank()
}
