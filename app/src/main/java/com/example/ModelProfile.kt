package com.example

/**
 * Семейство локальной `.litertlm` модели для подбора совместимого окна контекста,
 * параметров сэмплирования, компактности системного промпта и очистки служебных токенов.
 */
enum class ModelFamily(val label: String) {
    GEMMA4("Gemma 4"),
    PHI4("Phi-4 Mini"),
    QWEN35("Qwen 3.5"),
    QWEN3("Qwen 3"),
    QWEN25("Qwen 2.5"),
    DEEPSEEK_R1("DeepSeek-R1"),
    ORNITH("Ornith"),
    LLAMA32("Llama 3.2"),
    SMOLLM2("SmolLM2"),
    GENERIC("Generic")
}

/**
 * Профиль системного промпта:
 * - [STANDARD]: полный русский системный промпт (модели ≥ 3B / окно ≥ 4096).
 * - [COMPACT]: укороченный промпт (лёгкие модели ≤ 2B или окно ≤ 2048).
 * - [REASONING_COMPACT]: лаконичный промпт без лишнего мета-текста для reasoning-моделей (DeepSeek-R1).
 */
enum class SystemPromptProfile {
    STANDARD,
    COMPACT,
    REASONING_COMPACT
}

/**
 * Совместимый профиль запуска конкретной локальной модели.
 */
data class ModelProfile(
    val family: ModelFamily,
    val displayLabel: String,
    val maxContextTokens: Int,
    val promptProfile: SystemPromptProfile,
    val supportsThinkingConfig: Boolean,
    val hasInlineThinkTags: Boolean,
    val isGpuBuild: Boolean,
    val recommendedTemperature: Double,
    val recommendedTopK: Int,
    val recommendedTopP: Double,
    val prefersNoThinkDirective: Boolean = false,
    val preferInlineSystemPrompt: Boolean = false,
    val minFallbackContextTokens: Int = TokenEstimator.MIN_CONTEXT_TOKENS,
    val repetitionPenalty: Float = 1.10f,
    val isGpuCompositeBuild: Boolean = false,
    val supportsExtraContextThinkingToggle: Boolean = false,
    val supportsThinkingToggle: Boolean = supportsThinkingConfig || hasInlineThinkTags || supportsExtraContextThinkingToggle,
    val thinkingTemperature: Double = recommendedTemperature,
    val thinkingTopK: Int = recommendedTopK,
    val thinkingTopP: Double = recommendedTopP
) {
    /**
     * Вычисляет безопасный стартовый `maxNumTokens` для данной модели,
     * ограничивая глобальную пользовательскую настройку реальным потолком модели.
     */
    fun resolveInitialMaxNumTokens(userPreference: Int): Int {
        val normalizedPref = TokenEstimator.normalizeMaxNumTokens(userPreference)
        return minOf(normalizedPref, maxContextTokens).coerceAtLeast(minFallbackContextTokens)
    }

    /**
     * Возвращает убывающую лестницу значений `maxNumTokens` для безопасного отката при сбое инициализации Engine.
     */
    fun buildFallbackLadder(initialTokens: Int): List<Int> {
        val ceiling = minOf(initialTokens, maxContextTokens).coerceAtLeast(minFallbackContextTokens)
        val candidates = listOf(ceiling, 6144, 4096, 2048, 1280, 1024, 768, 512)
        return candidates
            .filter { it in minFallbackContextTokens..ceiling }
            .distinct()
            .sortedDescending()
            .ifEmpty { listOf(ceiling) }
    }
}

/**
 * Автоматически определяет [ModelProfile] по имени файла или пути `.litertlm` модели.
 * Поддерживает все целевые семейства (Gemma 4, Phi-4 Mini, Qwen 3.5 / 3 / 2.5,
 * DeepSeek-R1-Distill-Qwen, Llama 3.2, SmolLM2 включая `1_7B` / `dynamic_wi8_afp32`),
 * а также парсит запечённый лимит KV-кеша `ekv<N>`.
 */
object ModelProfileResolver {

    private val ekvRegex = Regex("""ekv(\d{3,5})""", RegexOption.IGNORE_CASE)
    private val gpuBuildRegex = Regex(
        """(?:^|[_.\-\s])gpu(?:[_.\-\s]|$)|gpu_composite""",
        RegexOption.IGNORE_CASE
    )
    private val paramUnderscoreRegex = Regex(
        """(?<![a-z0-9])e?(\d+(?:[._]\d+)?)\s*b(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )

    fun isGpuBuildName(nameOrPath: String): Boolean {
        val fileName = extractFileName(nameOrPath)
        return gpuBuildRegex.containsMatchIn(fileName)
    }

    fun parseBakedEkvTokens(nameOrPath: String): Int? {
        val fileName = extractFileName(nameOrPath)
        val value = ekvRegex.find(fileName)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return null
        return value.takeIf { it in 512..32768 }
    }

    fun resolve(modelNameOrPath: String?, sizeBytes: Long = 0L): ModelProfile {
        val raw = modelNameOrPath.orEmpty().trim()
        val fileName = extractFileName(raw)
        val lower = fileName.lowercase()
        val bakedEkv = parseBakedEkvTokens(fileName)
        val isGpuBuild = gpuBuildRegex.containsMatchIn(fileName)
        val isGpuCompositeBuild = lower.contains("gpu_composite") || lower.contains("gpu-composite")
        val detectedThinking = ThinkingModelDetector.supportsThinkingByName(fileName)
        val paramsB = parseParamsB(fileName)

        fun clampByEkv(defaultCap: Int): Int =
            if (bakedEkv != null) minOf(defaultCap, bakedEkv) else defaultCap

        return when {
            // --- Gemma 4 (E4B / E2B / др.) ---
            lower.contains("gemma-4") || lower.contains("gemma4") || lower.contains("gemma_4") -> {
                val isE2b = lower.contains("e2b")
                ModelProfile(
                    family = ModelFamily.GEMMA4,
                    displayLabel = if (isE2b) "Gemma 4 E2B" else "Gemma 4 E4B",
                    maxContextTokens = bakedEkv ?: 8192,
                    promptProfile = SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = true,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.7,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.05f
                )
            }

            // --- Microsoft Phi-4 Mini Instruct / Reasoning ---
            lower.contains("phi-4") || lower.contains("phi4") || lower.contains("phi_4") -> {
                ModelProfile(
                    family = ModelFamily.PHI4,
                    displayLabel = if (detectedThinking) "Phi-4 Reasoning" else "Phi-4 Mini",
                    maxContextTokens = clampByEkv(4096),
                    promptProfile = if (detectedThinking) SystemPromptProfile.REASONING_COMPACT else SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = detectedThinking,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.08f,
                    supportsExtraContextThinkingToggle = detectedThinking,
                    supportsThinkingToggle = detectedThinking
                )
            }

            // --- DeepSeek-R1-Distill-Qwen ---
            lower.contains("deepseek") && (lower.contains("r1") || lower.contains("distill")) -> {
                ModelProfile(
                    family = ModelFamily.DEEPSEEK_R1,
                    displayLabel = "DeepSeek-R1 Distill",
                    maxContextTokens = clampByEkv(4096),
                    promptProfile = SystemPromptProfile.REASONING_COMPACT,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 40,
                    recommendedTopP = 0.95,
                    preferInlineSystemPrompt = true,
                    repetitionPenalty = 1.06f,
                    isGpuCompositeBuild = isGpuCompositeBuild
                )
            }

            // --- Ornith 1.0 (DeepReinforce, Qwen3-based reasoning & coding model) ---
            lower.contains("ornith") -> {
                ModelProfile(
                    family = ModelFamily.ORNITH,
                    displayLabel = "Ornith${formatParamSuffix(paramsB)}",
                    maxContextTokens = bakedEkv ?: 4096,
                    promptProfile = SystemPromptProfile.REASONING_COMPACT,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 20,
                    recommendedTopP = 0.95,
                    prefersNoThinkDirective = false,
                    repetitionPenalty = 1.05f,
                    isGpuCompositeBuild = isGpuCompositeBuild,
                    supportsExtraContextThinkingToggle = true,
                    supportsThinkingToggle = true,
                    thinkingTemperature = 0.6,
                    thinkingTopK = 20,
                    thinkingTopP = 0.95
                )
            }

            // --- Qwen 3.5 (Qwen3.5-9B_mixed_int4, включая gpu_composite_v0200) ---
            lower.contains("qwen3.5") || lower.contains("qwen3_5") || lower.contains("qwen-3.5") -> {
                ModelProfile(
                    family = ModelFamily.QWEN35,
                    displayLabel = "Qwen 3.5${formatParamSuffix(paramsB)}",
                    maxContextTokens = bakedEkv ?: 8192,
                    promptProfile = SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 20,
                    recommendedTopP = 0.8,
                    prefersNoThinkDirective = true,
                    repetitionPenalty = 1.08f,
                    isGpuCompositeBuild = isGpuCompositeBuild,
                    supportsExtraContextThinkingToggle = true,
                    thinkingTemperature = 0.7,
                    thinkingTopK = 20,
                    thinkingTopP = 0.95
                )
            }

            // --- Qwen 3 (qwen3_8b_mixed_int4, Qwen3_1.7B, Qwen3-0.6B) ---
            lower.contains("qwen3") || lower.contains("qwen-3") || lower.contains("qwen_3") -> {
                val is8bMixed = (paramsB != null && paramsB >= 7.5 && paramsB <= 8.5) ||
                    lower.contains("8b")
                val isUltraLight = paramsB != null && paramsB <= 0.8
                val defaultCap = when {
                    is8bMixed && bakedEkv == null -> 2048
                    bakedEkv != null -> bakedEkv
                    else -> 4096
                }
                val isCompact = is8bMixed || (paramsB != null && paramsB <= 2.2) || defaultCap <= 2048
                ModelProfile(
                    family = ModelFamily.QWEN3,
                    displayLabel = "Qwen 3${formatParamSuffix(paramsB)}",
                    maxContextTokens = defaultCap,
                    promptProfile = if (isCompact) SystemPromptProfile.COMPACT else SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.7,
                    recommendedTopK = 20,
                    recommendedTopP = 0.8,
                    prefersNoThinkDirective = true,
                    repetitionPenalty = if (isUltraLight) 1.10f else 1.08f,
                    isGpuCompositeBuild = isGpuCompositeBuild,
                    supportsExtraContextThinkingToggle = true,
                    thinkingTemperature = 0.6,
                    thinkingTopK = 20,
                    thinkingTopP = 0.95
                )
            }

            // --- Qwen 2.5 (например, Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096) ---
            lower.contains("qwen2.5") || lower.contains("qwen2_5") || lower.contains("qwen-2.5") || lower.contains("qwen2") -> {
                val cap = clampByEkv(4096)
                val isCompact = (paramsB != null && paramsB <= 2.2) || cap <= 2048
                ModelProfile(
                    family = ModelFamily.QWEN25,
                    displayLabel = "Qwen 2.5${formatParamSuffix(paramsB)}",
                    maxContextTokens = cap,
                    promptProfile = if (isCompact) SystemPromptProfile.COMPACT else SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = detectedThinking,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.10f,
                    supportsExtraContextThinkingToggle = detectedThinking,
                    supportsThinkingToggle = detectedThinking
                )
            }

            // --- Meta Llama 3.2 (3B / 1B) ---
            lower.contains("llama3_2") || lower.contains("llama-3.2") || lower.contains("llama3.2") || lower.contains("llama3") -> {
                val cap = clampByEkv(4096)
                val isCompact = (paramsB != null && paramsB <= 1.5) || lower.contains("_1b") || lower.contains("-1b") || cap <= 2048
                ModelProfile(
                    family = ModelFamily.LLAMA32,
                    displayLabel = "Llama 3.2${formatParamSuffix(paramsB)}",
                    maxContextTokens = cap,
                    promptProfile = if (isCompact) SystemPromptProfile.COMPACT else SystemPromptProfile.STANDARD,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = detectedThinking,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.7,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.12f,
                    supportsExtraContextThinkingToggle = detectedThinking,
                    supportsThinkingToggle = detectedThinking
                )
            }

            // --- SmolLM3 (поддерживает /think и /no_think) ---
            lower.contains("smollm3") || lower.contains("smollm-3") || lower.contains("smollm_3") -> {
                ModelProfile(
                    family = ModelFamily.GENERIC,
                    displayLabel = "SmolLM3${formatParamSuffix(paramsB)}",
                    maxContextTokens = bakedEkv ?: 4096,
                    promptProfile = SystemPromptProfile.COMPACT,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = true,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 20,
                    recommendedTopP = 0.95,
                    prefersNoThinkDirective = true,
                    repetitionPenalty = 1.08f,
                    isGpuCompositeBuild = isGpuCompositeBuild,
                    supportsExtraContextThinkingToggle = true,
                    supportsThinkingToggle = true
                )
            }

            // --- SmolLM2 (ekv1280 И SmolLM2-1_7B-Instruct_dynamic_wi8_afp32) ---
            lower.contains("smollm2") || lower.contains("smollm") -> {
                val defaultCap = when {
                    bakedEkv != null -> bakedEkv
                    lower.contains("ekv1280") -> 1280
                    else -> 2048
                }
                ModelProfile(
                    family = ModelFamily.SMOLLM2,
                    displayLabel = "SmolLM2${formatParamSuffix(paramsB)}",
                    maxContextTokens = defaultCap,
                    promptProfile = SystemPromptProfile.COMPACT,
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = detectedThinking,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.5,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.14f,
                    supportsExtraContextThinkingToggle = detectedThinking,
                    supportsThinkingToggle = detectedThinking
                )
            }

            // --- Generic fallback ---
            else -> {
                val cap = bakedEkv ?: 4096
                val isCompact = (paramsB != null && paramsB <= 2.2) ||
                    cap <= 2048 ||
                    (sizeBytes in 1..(1_650L * 1024L * 1024L))
                ModelProfile(
                    family = ModelFamily.GENERIC,
                    displayLabel = fileName.ifBlank { "Generic LLM" },
                    maxContextTokens = cap,
                    promptProfile = when {
                        detectedThinking && isCompact -> SystemPromptProfile.REASONING_COMPACT
                        isCompact -> SystemPromptProfile.COMPACT
                        else -> SystemPromptProfile.STANDARD
                    },
                    supportsThinkingConfig = false,
                    hasInlineThinkTags = detectedThinking,
                    isGpuBuild = isGpuBuild,
                    recommendedTemperature = 0.6,
                    recommendedTopK = 40,
                    recommendedTopP = 0.9,
                    repetitionPenalty = 1.10f,
                    isGpuCompositeBuild = isGpuCompositeBuild,
                    supportsExtraContextThinkingToggle = detectedThinking,
                    supportsThinkingToggle = detectedThinking
                )
            }
        }
    }

    private fun extractFileName(nameOrPath: String): String =
        nameOrPath.substringAfterLast('/').substringAfterLast('\\')

    private fun parseParamsB(fileName: String): Double? {
        val raw = paramUnderscoreRegex.find(fileName)?.groupValues?.getOrNull(1) ?: return null
        return raw.replace('_', '.').toDoubleOrNull()
    }

    private fun formatParamSuffix(paramsB: Double?): String {
        if (paramsB == null) return ""
        val formatted = if (paramsB % 1.0 == 0.0) {
            paramsB.toInt().toString()
        } else {
            paramsB.toString()
        }
        return " ${formatted}B"
    }
}
