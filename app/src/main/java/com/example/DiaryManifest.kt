package com.example

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class ManifestClusterEntry(
    val clusterId: String,
    val filePath: String,
    val topic: String,
    val title: String,
    val tags: List<String>,
    val links: List<String>,
    val approxTokens: Int,
    val tier: ClusterTier,
    val updatedAtMillis: Long,
    val updatedAtIso: String,
    val factCount: Int,
    val entities: List<String> = emptyList(),
    val aliases: List<String> = emptyList()
)

data class DiaryManifestData(
    val version: Int = 3,
    val mode: DiaryType,
    val processedMessages: Int = 0,
    val updatedAtIso: String = DiaryCodec.todayIso(),
    val entries: List<ManifestClusterEntry> = emptyList()
)

/**
 * Сериализация и чтение двухслойного реестра кластеров:
 * - `manifest.json` (структурированный JSON)
 * - `memory_index.tsv` (компактная таблица: cluster_id | file_path | topic | entities | aliases | links | updated_at | fact_count | tier)
 * - `memory_index.txt` (человекочитаемый компактный #IDX)
 *
 * Позволяет искать релевантные кластеры и строить маршруты по `file_path` и `links`
 * без чтения тел всех `.txt`-шардов.
 */
object DiaryManifest {

    private const val TSV_HEADER =
        "cluster_id\tfile_path\ttopic\tentities\taliases\tlinks\tupdated_at\tfact_count\ttier"

    fun toJson(manifest: DiaryManifestData): String {
        val root = JSONObject().apply {
            put("version", manifest.version)
            put("mode", manifest.mode.id)
            put("processedMessages", manifest.processedMessages)
            put("updatedAtIso", manifest.updatedAtIso)
            put("entries", JSONArray().apply {
                manifest.entries.forEach { e ->
                    put(
                        JSONObject().apply {
                            put("cluster_id", e.clusterId)
                            put("file_path", e.filePath)
                            put("topic", e.topic)
                            put("title", e.title)
                            put("tags", JSONArray(e.tags))
                            put("entities", JSONArray(e.entities))
                            put("aliases", JSONArray(e.aliases))
                            put("links", JSONArray(e.links))
                            put("approx_tokens", e.approxTokens)
                            put("tier", e.tier.id)
                            put("updated_at", e.updatedAtMillis)
                            put("updated_at_iso", e.updatedAtIso)
                            put("fact_count", e.factCount)
                        }
                    )
                }
            })
        }
        return root.toString(2)
    }

    fun fromJson(raw: String, fallbackMode: DiaryType): DiaryManifestData? {
        if (raw.isBlank()) return null
        return try {
            val root = JSONObject(raw)
            val mode = DiaryType.fromId(root.optString("mode", fallbackMode.id))
            val processed = root.optInt("processedMessages", 0)
            val updatedIso = root.optString("updatedAtIso", DiaryCodec.todayIso())
            val array = root.optJSONArray("entries") ?: JSONArray()
            val entries = buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("cluster_id", "").trim().uppercase()
                    val filePath = obj.optString("file_path", "").trim()
                    if (id.isEmpty() || filePath.isEmpty()) continue
                    val topic = obj.optString("topic", "общее").trim()
                    val title = obj.optString("title", topic).trim()
                    val tags = readJsonStringArray(obj.optJSONArray("tags"))
                    val entities = readJsonStringArray(obj.optJSONArray("entities"))
                    val aliases = readJsonStringArray(obj.optJSONArray("aliases"))
                    val links = readJsonStringArray(obj.optJSONArray("links"))
                        .map { it.uppercase() }
                        .distinct()
                    val entryUpdatedIso = obj.optString("updated_at_iso", updatedIso)
                    val rawMillis = obj.optLong("updated_at", 0L)
                    val resolvedMillis = if (rawMillis > 0L) {
                        rawMillis
                    } else {
                        parseIsoToMillis(entryUpdatedIso).takeIf { it > 0L } ?: System.currentTimeMillis()
                    }
                    add(
                        ManifestClusterEntry(
                            clusterId = id,
                            filePath = filePath,
                            topic = topic,
                            title = title,
                            tags = tags,
                            links = links,
                            approxTokens = obj.optInt("approx_tokens", 48),
                            tier = ClusterTier.fromId(obj.optString("tier", "hot")),
                            updatedAtMillis = resolvedMillis,
                            updatedAtIso = entryUpdatedIso,
                            factCount = obj.optInt("fact_count", 0),
                            entities = entities,
                            aliases = aliases
                        )
                    )
                }
            }
            DiaryManifestData(
                version = root.optInt("version", 3),
                mode = mode,
                processedMessages = processed,
                updatedAtIso = updatedIso,
                entries = entries
            )
        } catch (_: Exception) {
            null
        }
    }

    fun toTsv(manifest: DiaryManifestData): String {
        val sb = StringBuilder()
        sb.appendLine(TSV_HEADER)
        manifest.entries.forEach { e ->
            val entitiesCol = sanitizeTsvField(e.entities.joinToString(","))
            val aliasesCol = sanitizeTsvField((e.aliases + e.tags).distinct().take(8).joinToString(","))
            val linksCol = sanitizeTsvField(e.links.joinToString(","))
            sb.append(sanitizeTsvField(e.clusterId)).append('\t')
            sb.append(sanitizeTsvField(e.filePath)).append('\t')
            sb.append(sanitizeTsvField(e.topic)).append('\t')
            sb.append(entitiesCol).append('\t')
            sb.append(aliasesCol).append('\t')
            sb.append(linksCol).append('\t')
            sb.append(sanitizeTsvField(e.updatedAtIso)).append('\t')
            sb.append(e.factCount).append('\t')
            sb.append(e.tier.id)
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    fun fromTsv(raw: String, fallbackMode: DiaryType): List<ManifestClusterEntry> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val startIndex = if (lines.first().startsWith("cluster_id\t")) 1 else 0
        val result = ArrayList<ManifestClusterEntry>(lines.size)
        for (i in startIndex until lines.size) {
            val cols = lines[i].split('\t')
            if (cols.size < 9) continue
            val clusterId = cols[0].trim().uppercase()
            val filePath = cols[1].trim()
            if (clusterId.isEmpty() || filePath.isEmpty()) continue
            val topic = cols[2].trim().ifEmpty { "общее" }
            val entities = cols[3].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val aliases = cols[4].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val links = cols[5].split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.distinct()
            val updatedIso = cols[6].trim().ifEmpty { DiaryCodec.todayIso() }
            val factCount = cols[7].trim().toIntOrNull() ?: 0
            val tier = ClusterTier.fromId(cols[8])
            result.add(
                ManifestClusterEntry(
                    clusterId = clusterId,
                    filePath = filePath,
                    topic = topic,
                    title = topic,
                    tags = aliases.take(6),
                    links = links,
                    // TSV не хранит текст кластера: используем лёгкую дисплейную эвристику до полной гидратации
                    approxTokens = (factCount * 22).coerceAtLeast(32),
                    tier = tier,
                    updatedAtMillis = parseIsoToMillis(updatedIso),
                    updatedAtIso = updatedIso,
                    factCount = factCount,
                    entities = entities,
                    aliases = aliases
                )
            )
        }
        return result
    }

    fun serializeCompactTextIndex(manifest: DiaryManifestData): String {
        val limitText = manifest.mode.messageLimit?.toString() ?: "∞"
        val sb = StringBuilder()
        sb.appendLine("#META v=${manifest.version} mode=${manifest.mode.id} msgs=${manifest.processedMessages}/$limitText updated=${manifest.updatedAtIso}")
        sb.appendLine("#IDX")
        if (manifest.entries.isEmpty()) {
            sb.appendLine("- (пусто)")
        } else {
            manifest.entries.forEach { entry ->
                val tagText = entry.tags.take(6).joinToString(", ")
                val entText = if (entry.entities.isNotEmpty()) " | ent=${entry.entities.take(5).joinToString(",")}" else ""
                val linkText = if (entry.links.isNotEmpty()) " | links=${entry.links.joinToString(",")}" else ""
                sb.appendLine(
                    "- ${entry.clusterId} | ${entry.topic} | ~${entry.approxTokens}t | ${tagText.ifEmpty { entry.title }} " +
                        "| file=${entry.filePath} | tier=${entry.tier.id} | facts=${entry.factCount} | date=${entry.updatedAtIso}$entText$linkText"
                )
            }
        }
        return sb.toString().trimEnd()
    }

    private val nonSlugCharRegex = Regex("""[^a-z0-9_]+""")

    fun sanitizeTopicSlug(rawTopic: String): String {
        val translit = transliterateCyrillic(rawTopic.lowercase().trim())
        val cleaned = translit
            .replace(nonSlugCharRegex, "_")
            .trim('_')
            .take(28)
        return cleaned.ifEmpty { "general" }
    }

    private fun readJsonStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return List(arr.length()) { idx -> arr.optString(idx, "").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun sanitizeTsvField(value: String): String =
        value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

    private fun transliterateCyrillic(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                'а' -> sb.append('a')
                'б' -> sb.append('b')
                'в' -> sb.append('v')
                'г' -> sb.append('g')
                'д' -> sb.append('d')
                'е', 'ё' -> sb.append('e')
                'ж' -> sb.append("zh")
                'з' -> sb.append('z')
                'и', 'й' -> sb.append('i')
                'к' -> sb.append('k')
                'л' -> sb.append('l')
                'м' -> sb.append('m')
                'н' -> sb.append('n')
                'о' -> sb.append('o')
                'п' -> sb.append('p')
                'р' -> sb.append('r')
                'с' -> sb.append('s')
                'т' -> sb.append('t')
                'у' -> sb.append('u')
                'ф' -> sb.append('f')
                'х' -> sb.append('h')
                'ц' -> sb.append("ts")
                'ч' -> sb.append("ch")
                'ш' -> sb.append("sh")
                'щ' -> sb.append("shch")
                'ы' -> sb.append('y')
                'э' -> sb.append('e')
                'ю' -> sb.append("yu")
                'я' -> sb.append("ya")
                'ь', 'ъ' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun parseIsoToMillis(iso: String): Long {
        val clean = iso.trim()
        if (clean.isEmpty()) return 0L
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd",
            "yyyy-MM"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(clean)?.time
            }.getOrNull()
            if (parsed != null && parsed > 0L) return parsed
        }
        return 0L
    }

    fun readManifestFile(file: File, fallbackMode: DiaryType): DiaryManifestData? {
        if (!file.exists() || file.length() == 0L) return null
        return runCatching { fromJson(file.readText(Charsets.UTF_8), fallbackMode) }.getOrNull()
    }

    fun readTsvFile(file: File, fallbackMode: DiaryType): List<ManifestClusterEntry> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching { fromTsv(file.readText(Charsets.UTF_8), fallbackMode) }.getOrDefault(emptyList())
    }
}
