package com.example

/**
 * Класс тяжести локальной `.litertlm` модели.
 */
enum class ModelWeightTier(val label: String) {
    LIGHT("Лёгкая"),
    MEDIUM("Средняя"),
    HEAVY("Тяжёлая")
}

/**
 * Короткая метка роли модели в списке выбора: самая лёгкая — Fast, самая тяжёлая — Smart.
 */
enum class ModelRoleBadge(val label: String) {
    FAST("Быстрая"),
    SMART("Умная")
}

/**
 * Лёгкая статистика реальной скорости инференса для уточнения классификации в рантайме.
 */
data class ModelPerfStats(
    val avgTtftMs: Double,
    val avgTokensPerSec: Double,
    val sampleCount: Int
)

/**
 * Результат автоматической классификации модели.
 */
data class ModelClassification(
    val path: String,
    val fileName: String,
    val sizeBytes: Long,
    val estimatedParamsB: Double?,
    val quantBits: Int?,
    val tier: ModelWeightTier,
    val reason: String
)

/**
 * План маршрутизации ролей задач между установленными моделями.
 */
data class ModelRoutingPlan(
    val mapModelPath: String?,
    val reduceModelPath: String?,
    val finalModelPath: String?,
    val consolidationModelPath: String?,
    val reason: String
)

/**
 * Автоматически классифицирует локальные `.litertlm` файлы на `LIGHT` / `MEDIUM` / `HEAVY`
 * по совокупности эвристик:
 * 1. Размер файла на диске (самый надёжный сигнал для локального файла без парсинга графа весов).
 * 2. Имя файла (количество параметров: `0.5B`, `1.7B`, `E2B`, `E4B`, `8B`, `12B` и квантование `Q4`/`Q8`/`FP16`).
 * 3. Рантайм-телеметрия (EMA TTFT и tokens/sec), если модель уже запускалась.
 */
object ModelWeightClassifier {

    private val paramBillionsRegex = Regex(
        """(?<![a-z0-9])e?(\d+(?:[._]\d+)?)\s*b(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private val quantRegex = Regex(
        """(?<![a-z0-9])(?:q|int|w)(\d+)(?:_\w+)?(?![a-z0-9])|fp16|f16""",
        RegexOption.IGNORE_CASE
    )

    private const val GB = 1024L * 1024L * 1024L
    private const val LIGHT_MAX_BYTES = 1_850L * 1024L * 1024L // ~1.85 ГБ
    private const val MEDIUM_MAX_BYTES = 3_000L * 1024L * 1024L // ~3.00 ГБ

    fun classify(
        model: InstalledModelInfo,
        perfStats: ModelPerfStats? = null
    ): ModelClassification = classify(
        path = model.path,
        fileName = model.fileName,
        sizeBytes = model.sizeBytes,
        perfStats = perfStats
    )

    fun classify(
        path: String,
        fileName: String,
        sizeBytes: Long,
        perfStats: ModelPerfStats? = null
    ): ModelClassification {
        val paramsB = parseEstimatedParamsB(fileName)
        val quantBits = parseQuantBits(fileName)
        val reasons = mutableListOf<String>()

        var tier = when {
            paramsB != null && paramsB <= 2.2 -> {
                reasons.add("имя ~${paramsB}B")
                ModelWeightTier.LIGHT
            }
            paramsB != null && paramsB >= 6.5 -> {
                reasons.add("имя ~${paramsB}B")
                ModelWeightTier.HEAVY
            }
            sizeBytes in 1..LIGHT_MAX_BYTES -> {
                reasons.add("размер ${formatGb(sizeBytes)}")
                ModelWeightTier.LIGHT
            }
            sizeBytes > MEDIUM_MAX_BYTES -> {
                reasons.add("размер ${formatGb(sizeBytes)}")
                ModelWeightTier.HEAVY
            }
            paramsB != null -> {
                reasons.add("имя ~${paramsB}B")
                ModelWeightTier.MEDIUM
            }
            else -> {
                reasons.add("размер ${formatGb(sizeBytes)}")
                ModelWeightTier.MEDIUM
            }
        }

        // Уточнение по размеру, если имя ввело в заблуждение (например, 4B в int4 vs fp16)
        if (sizeBytes > MEDIUM_MAX_BYTES && tier == ModelWeightTier.MEDIUM) {
            tier = ModelWeightTier.HEAVY
            reasons.add("файл > 3 ГБ (${formatGb(sizeBytes)})")
        } else if (sizeBytes in 1..LIGHT_MAX_BYTES && tier == ModelWeightTier.MEDIUM) {
            tier = ModelWeightTier.LIGHT
            reasons.add("файл ≤ 1.85 ГБ (${formatGb(sizeBytes)})")
        }

        if (quantBits != null) {
            reasons.add("${quantBits}-bit")
        }

        // Уточнение по реальной телеметрии, если накоплено >= 2 замеров
        if (perfStats != null && perfStats.sampleCount >= 2) {
            when {
                perfStats.avgTokensPerSec >= 18.0 && perfStats.avgTtftMs <= 1_200.0 && tier == ModelWeightTier.MEDIUM -> {
                    tier = ModelWeightTier.LIGHT
                    reasons.add("быстрый рантайм (${String.format(java.util.Locale.US, "%.1f", perfStats.avgTokensPerSec)} tok/s)")
                }
                perfStats.avgTokensPerSec <= 5.5 && perfStats.avgTtftMs >= 4_500.0 && tier != ModelWeightTier.HEAVY -> {
                    tier = ModelWeightTier.HEAVY
                    reasons.add("медленный рантайм (${String.format(java.util.Locale.US, "%.1f", perfStats.avgTokensPerSec)} tok/s)")
                }
            }
        }

        return ModelClassification(
            path = path,
            fileName = fileName,
            sizeBytes = sizeBytes,
            estimatedParamsB = paramsB,
            quantBits = quantBits,
            tier = tier,
            reason = reasons.distinct().joinToString(", ")
        )
    }

    /**
     * Строит план маршрутизации задач: лёгкую/самую компактную модель для Map/Reduce/Consolidation,
     * а тяжёлую/загруженную — для финального ответа пользователю.
     */
    fun buildRoutingPlan(
        installed: List<InstalledModelInfo>,
        loadedPath: String?,
        statsByPath: Map<String, ModelPerfStats> = emptyMap()
    ): ModelRoutingPlan {
        if (installed.isEmpty()) {
            return ModelRoutingPlan(loadedPath, loadedPath, loadedPath, loadedPath, "Нет установленных моделей")
        }
        val classified = installed.map { classify(it, statsByPath[it.path]) }
        val lightest = classified.minWithOrNull(
            compareBy<ModelClassification> { it.tier.ordinal }
                .thenBy { it.estimatedParamsB ?: Double.MAX_VALUE }
                .thenBy { it.sizeBytes }
        )
        val heaviest = classified.maxWithOrNull(
            compareBy<ModelClassification> { it.tier.ordinal }
                .thenBy { it.estimatedParamsB ?: 0.0 }
                .thenBy { it.sizeBytes }
        )
        val finalPath = loadedPath ?: heaviest?.path
        val fastPath = lightest?.path ?: finalPath
        val sameModel = fastPath == finalPath
        val reason = if (sameModel) {
            "Одна активная модель (${heaviest?.tier?.label ?: "неизвестно"}): все этапы идут на ней без перезагрузки ОЗУ"
        } else {
            "Map/Reduce/Consolidation -> ${lightest?.fileName} (${lightest?.tier?.label}), Финал -> ${FileNameHelper.shortName(finalPath)}"
        }
        return ModelRoutingPlan(
            mapModelPath = fastPath,
            reduceModelPath = fastPath,
            finalModelPath = finalPath,
            consolidationModelPath = fastPath,
            reason = reason
        )
    }

    /**
     * Возвращает метки `Fast` (самая лёгкая) и `Smart` (самая тяжёлая) для списка установленных моделей.
     * Если модель одна (или все модели неразличимы), возвращает пустую карту.
     */
    fun resolveRoleBadges(
        installed: List<InstalledModelInfo>,
        statsByPath: Map<String, ModelPerfStats> = emptyMap()
    ): Map<String, ModelRoleBadge> {
        if (installed.size < 2) return emptyMap()
        val classified = installed.map { classify(it, statsByPath[it.path]) }
        val allHaveParams = classified.all { it.estimatedParamsB != null }
        val comparator = if (allHaveParams) {
            compareBy<ModelClassification> { it.tier.ordinal }
                .thenBy { it.estimatedParamsB }
                .thenBy { it.sizeBytes }
        } else {
            compareBy<ModelClassification> { it.tier.ordinal }
                .thenBy { it.sizeBytes }
        }
        val lightest = classified.minWithOrNull(comparator) ?: return emptyMap()
        val heaviest = classified.maxWithOrNull(comparator) ?: return emptyMap()
        if (lightest.path == heaviest.path) return emptyMap()
        return mapOf(
            lightest.path to ModelRoleBadge.FAST,
            heaviest.path to ModelRoleBadge.SMART
        )
    }

    /**
     * Определяет тяжёлые модели (например, `gemma-4-12B-it`, `>= 8B`, файл `> 5.5 ГБ`),
     * для которых принудительно блокируется GPU и выполняется запуск сразу на CPU
     * во избежание нативных вылетов / OOM.
     */
    fun gpuBlockReason(
        path: String,
        fileName: String = path.substringAfterLast('/').substringAfterLast('\\'),
        sizeBytes: Long = 0L
    ): String? {
        val baseName = fileName.ifBlank { path.substringAfterLast('/').substringAfterLast('\\') }
        // Сборки с явным суффиксом _gpu / gpu_composite предназначены для GPU-бэкенда (когда пользователь выбирает GPU или при откате с CPU).
        if (ModelProfileResolver.isGpuBuildName(baseName)) {
            return null
        }
        val paramsB = parseEstimatedParamsB(baseName)
        return when {
            heavyModelNameRegex.containsMatchIn(baseName) ->
                "GPU заблокирован для тяжёлой модели ($baseName) — принудительный запуск на CPU"
            paramsB != null && paramsB >= HEAVY_GPU_BLOCK_MIN_PARAMS_B ->
                "GPU заблокирован для модели ~${paramsB}B ($baseName) — принудительный запуск на CPU"
            sizeBytes >= HEAVY_GPU_BLOCK_MIN_BYTES ->
                "GPU заблокирован для крупного файла (${formatGb(sizeBytes)}) — принудительный запуск на CPU"
            else -> null
        }
    }

    fun isGpuBlockedHeavyModel(
        path: String,
        fileName: String = path.substringAfterLast('/').substringAfterLast('\\'),
        sizeBytes: Long = 0L
    ): Boolean = gpuBlockReason(path, fileName, sizeBytes) != null

    private val heavyModelNameRegex = Regex(
        """(?<![a-z0-9])(12b|14b|27b|32b)(?![a-z0-9])""",
        RegexOption.IGNORE_CASE
    )
    private const val HEAVY_GPU_BLOCK_MIN_PARAMS_B = 8.0
    private const val HEAVY_GPU_BLOCK_MIN_BYTES = 5_500L * 1024L * 1024L

    private fun parseEstimatedParamsB(fileName: String): Double? {
        val match = paramBillionsRegex.find(fileName) ?: return null
        return match.groupValues[1].replace('_', '.').toDoubleOrNull()
    }

    private fun parseQuantBits(fileName: String): Int? {
        val match = quantRegex.find(fileName) ?: return null
        val full = match.value.lowercase()
        return if (full == "fp16" || full == "f16") {
            16
        } else {
            match.groupValues[1].toIntOrNull()?.takeIf { it in setOf(2, 3, 4, 5, 6, 8, 16) }
        }
    }

    private fun formatGb(bytes: Long): String {
        val gb = bytes.toDouble() / GB.toDouble()
        return String.format(java.util.Locale.US, "%.2f ГБ", gb)
    }

    private object FileNameHelper {
        fun shortName(path: String?): String = path?.substringAfterLast('/')?.substringAfterLast('\\') ?: "—"
    }
}
