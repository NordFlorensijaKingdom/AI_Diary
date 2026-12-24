package com.example

import org.json.JSONArray
import org.json.JSONObject

enum class MemoryOpType {
    SKIP,
    MERGE,
    LINK,
    NEW,
    REPLACE;

    companion object {
        fun fromRaw(raw: String?): MemoryOpType? = when (raw?.trim()?.uppercase()) {
            "SKIP" -> SKIP
            "MERGE", "ADD" -> MERGE
            "LINK" -> LINK
            "NEW", "CREATE" -> NEW
            "REPLACE", "UPDATE" -> REPLACE
            else -> null
        }
    }
}

enum class FactImportance {
    LOW,
    MEDIUM,
    HIGH;

    companion object {
        fun fromRaw(raw: String?): FactImportance = when (raw?.trim()?.lowercase()) {
            "high", "высокая", "важно" -> HIGH
            "low", "низкая" -> LOW
            else -> MEDIUM
        }
    }
}

enum class ClusterTier(val id: String, val label: String) {
    HOT("hot", "HOT"),
    WARM("warm", "WARM"),
    COLD("cold", "COLD"),
    ARCHIVED("archived", "ARCHIVED");

    companion object {
        fun fromId(raw: String?): ClusterTier =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: HOT
    }
}

data class MemoryOp(
    val op: MemoryOpType,
    val clusterId: String? = null,
    val title: String? = null,
    val topic: String? = null,
    val tags: List<String> = emptyList(),
    val targetShard: String? = null,
    val links: List<String> = emptyList(),
    val replaceTarget: String? = null,
    val facts: List<String> = emptyList(),
    val importance: FactImportance = FactImportance.MEDIUM,
    val confidence: Double = 0.8,
    val datePeriod: String? = null,
    val skipReason: String? = null,
    val entities: List<String> = emptyList(),
    val aliases: List<String> = emptyList()
)

data class MemoryOpsPayload(
    val ops: List<MemoryOp>
)

data class DiaryConsolidationReport(
    val mergeCount: Int = 0,
    val newCount: Int = 0,
    val linkCount: Int = 0,
    val replaceCount: Int = 0,
    val skipCount: Int = 0,
    val deduplicatedNewToMergeCount: Int = 0,
    val droppedByConfidenceCount: Int = 0,
    val droppedByImportanceCount: Int = 0,
    val touchedFilesCount: Int = 0,
    val touchedFilePaths: List<String> = emptyList(),
    val promptEstimatedTokens: Int = 0,
    val usedRetry: Boolean = false,
    val fallbackLogged: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis()
)

data class IntegrityReport(
    val checkedClusters: Int,
    val checkedFiles: Int,
    val brokenLinksFound: List<String>,
    val asymmetricLinksRepaired: Int,
    val missingFiles: List<String>,
    val repaired: Boolean
)

data class DiaryFileInfo(
    val relativePath: String,
    val sizeBytes: Long,
    val clusterCount: Int,
    val isIndex: Boolean = false
)

object MemoryOpsJsonParser {

    private val clusterIdRegex = Regex("""C\d+""", RegexOption.IGNORE_CASE)
    private val codeFenceRegex = Regex("""```(?:json)?""", RegexOption.IGNORE_CASE)

    fun parse(rawResponse: String): Result<MemoryOpsPayload> {
        val jsonSlice = extractJsonSlice(rawResponse)
            ?: return Result.failure(IllegalArgumentException("В ответе модели не найден JSON-объект/массив операций"))

        return try {
            val opsArray: JSONArray = if (jsonSlice.startsWith("[")) {
                JSONArray(jsonSlice)
            } else {
                val root = JSONObject(jsonSlice)
                when {
                    root.has("ops") -> root.getJSONArray("ops")
                    root.has("operations") -> root.getJSONArray("operations")
                    root.has("op") -> JSONArray().apply { put(root) }
                    else -> return Result.failure(IllegalArgumentException("В JSON отсутствует поле ops"))
                }
            }

            val parsedOps = mutableListOf<MemoryOp>()
            for (i in 0 until opsArray.length()) {
                val obj = opsArray.optJSONObject(i) ?: continue
                val rawOp = obj.optNonNullString("op").ifEmpty { obj.optNonNullString("type") }
                val opType = MemoryOpType.fromRaw(rawOp)
                if (opType == null) {
                    DiagnosticsLogStore.warn("MemoryOpsParser", "Пропущена неизвестная операция #$i: '$rawOp'")
                    continue
                }

                val rawClusterId = obj.optNonNullString("cluster_id").ifEmpty { obj.optNonNullString("clusterId") }
                val clusterId = rawClusterId.takeIf { clusterIdRegex.matches(it) }?.uppercase()

                val title = obj.optNonNullString("title").ifEmpty { null }
                val topic = obj.optNonNullString("topic").ifEmpty { obj.optNonNullString("domain") }.ifEmpty { null }
                val targetShard = obj.optNonNullString("target_shard").ifEmpty { obj.optNonNullString("targetShard") }.ifEmpty { null }
                val replaceTarget = obj.optNonNullString("replace_target").ifEmpty { obj.optNonNullString("replaceTarget") }.ifEmpty { null }
                val datePeriod = obj.optNonNullString("date_period").ifEmpty { obj.optNonNullString("date") }.ifEmpty { null }
                val skipReason = obj.optNonNullString("skip_reason").ifEmpty { obj.optNonNullString("reason") }.ifEmpty { null }

                val tags = readStringList(obj.opt("tags"))
                val entities = readStringList(obj.opt("entities"))
                val aliases = readStringList(obj.opt("aliases"))
                val links = readStringList(obj.opt("links"))
                    .map { it.trim().uppercase() }
                    .filter { clusterIdRegex.matches(it) }
                    .distinct()
                val facts = readStringList(obj.opt("facts"), allowSplitString = false)
                    .ifEmpty { readStringList(obj.opt("fact"), allowSplitString = false) }
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }

                val importance = FactImportance.fromRaw(obj.optNonNullString("importance").ifEmpty { "medium" })
                val rawConf = if (obj.has("confidence") && !obj.isNull("confidence")) {
                    obj.optDouble("confidence", 0.8)
                } else {
                    0.8
                }
                val confidence = if (rawConf.isNaN()) 0.8 else rawConf.coerceIn(0.0, 1.0)

                parsedOps.add(
                    MemoryOp(
                        op = opType,
                        clusterId = clusterId,
                        title = title,
                        topic = topic,
                        tags = tags,
                        targetShard = targetShard,
                        links = links,
                        replaceTarget = replaceTarget,
                        facts = facts,
                        importance = importance,
                        confidence = confidence,
                        datePeriod = datePeriod,
                        skipReason = skipReason,
                        entities = entities,
                        aliases = aliases
                    )
                )
            }

            if (parsedOps.isEmpty() && opsArray.length() > 0) {
                return Result.failure(IllegalArgumentException("Не удалось разобрать ни одной операции из ops"))
            }
            Result.success(MemoryOpsPayload(ops = parsedOps))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Невалидный JSON операций: ${e.localizedMessage ?: e.javaClass.simpleName}"))
        }
    }

    private fun JSONObject.optNonNullString(key: String): String =
        if (has(key) && !isNull(key)) optString(key, "").trim() else ""

    private fun readStringList(raw: Any?, allowSplitString: Boolean = true): List<String> = when (raw) {
        is JSONArray -> buildList {
            for (i in 0 until raw.length()) {
                if (!raw.isNull(i)) {
                    val item = raw.optString(i, "").trim()
                    if (item.isNotEmpty()) add(item)
                }
            }
        }
        is String -> if (allowSplitString) {
            raw.split(',', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } else {
            val single = raw.trim()
            if (single.isNotEmpty()) listOf(single) else emptyList()
        }
        else -> emptyList()
    }

    private fun extractJsonSlice(raw: String): String? {
        val cleaned = raw
            .replace(codeFenceRegex, "")
            .replace("```", "")
            .trim()
        if (cleaned.isEmpty()) return null

        val firstBrace = cleaned.indexOf('{')
        val firstBracket = cleaned.indexOf('[')
        val start = when {
            firstBrace >= 0 && firstBracket >= 0 -> {
                if (firstBracket < firstBrace) {
                    val nextNonSpaceIdx = ((firstBracket + 1) until cleaned.length)
                        .firstOrNull { !cleaned[it].isWhitespace() }
                    if (nextNonSpaceIdx != null && (cleaned[nextNonSpaceIdx] == '{' || cleaned[nextNonSpaceIdx] == ']')) {
                        firstBracket
                    } else {
                        firstBrace
                    }
                } else {
                    firstBrace
                }
            }
            firstBrace >= 0 -> firstBrace
            firstBracket >= 0 -> firstBracket
            else -> return null
        }

        val openChar = cleaned[start]
        val closeChar = if (openChar == '{') '}' else ']'
        var depth = 0
        var inQuotes = false
        var escaped = false

        for (i in start until cleaned.length) {
            val ch = cleaned[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inQuotes) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inQuotes = !inQuotes
                continue
            }
            if (!inQuotes) {
                if (ch == openChar) depth++
                else if (ch == closeChar) {
                    depth--
                    if (depth == 0) {
                        return cleaned.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }
}
