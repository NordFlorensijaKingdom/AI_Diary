package com.example

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ln

data class DiaryCluster(
    val id: String,
    val title: String,
    val domainTag: String = "general",
    val relations: List<String> = emptyList(),
    val lines: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
    val shardFileName: String? = null,
    val tier: ClusterTier = ClusterTier.HOT,
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val summaryLines: List<String> = emptyList(),
    val entities: List<String> = emptyList(),
    val aliases: List<String> = emptyList()
) {
    fun approxTokens(): Int {
        val text = buildString {
            append(title)
            if (entities.isNotEmpty()) append(' ').append(entities.joinToString(" "))
            if (aliases.isNotEmpty()) append(' ').append(aliases.joinToString(" "))
            summaryLines.forEach { append('\n').append(it) }
            lines.forEach { append('\n').append(it) }
        }
        return (TokenEstimator.estimateTokens(text) + 12).coerceAtLeast(16)
    }

    fun effectiveSummaryLines(maxLines: Int = 5): List<String> {
        if (summaryLines.isNotEmpty()) return summaryLines.take(maxLines)
        return DiaryCodec.buildSummaryLines(lines, maxLines)
    }
}

data class DiaryDocument(
    val mode: DiaryType,
    val processedMessages: Int,
    val updatedDate: String,
    val clusters: List<DiaryCluster>
)

data class DiaryPatchOp(
    val clusterId: String?,
    val title: String?,
    val domainTag: String?,
    val relations: List<String>,
    val replaceFacts: List<String>,
    val mergeFacts: List<String>,
    val dropOutdatedFacts: List<String>
)

data class DiaryPatchResult(
    val document: DiaryDocument,
    val dirtyClusterIds: Set<String>
)

/**
 * Парсер/сериализатор иерархического формата дневников:
 * #META v=1 mode=... msgs=... updated=...
 * #IDX
 * - C01 | domain | ~180t | key1, key2
 * [C01] Заголовок (связи: C03)
 * - Факт...
 *
 * А также компактный инвертированный индекс BM25 (index.json) для 100k–10M–∞ дневников.
 */
object DiaryCodec {

    private val metaRegex = Regex("""^#META\s+(.+)$""")
    private val idxLineRegex = Regex("""^-\s*(C\d+)\s*\|\s*([^|]+?)\s*\|\s*~?(\d+)t?\s*\|\s*(.*)$""")
    private val clusterHeaderRegex = Regex("""^\[(C\d+)]\s*(.+)$""")
    private val relationsRegex = Regex("""\(связи:\s*([^)]+)\)""", RegexOption.IGNORE_CASE)
    private val patchHeaderRegex = Regex("""^\[(?:PATCH|NEW)\s+(C\d+|NEW)]\s*(.*)$""", RegexOption.IGNORE_CASE)

    fun todayIso(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun monthIso(): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    private val tokenSeparatorRegex = Regex("""[^\p{L}\p{N}_+-]+""")
    private val whitespaceRegex = Regex("""\s+""")

    fun tokenize(text: String): List<String> {
        return text.lowercase()
            .replace(tokenSeparatorRegex, " ")
            .split(' ')
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .toList()
    }

    /**
     * Быстрый этап чтения: сканирует только #META и #IDX с диска, останавливаясь на первом теле [Cxx].
     * Если файл не содержит #IDX (устаревший плоский формат), делает откат на обычный parseDocument.
     */
    fun parseIndexOnly(file: File, fallbackType: DiaryType): DiaryDocument {
        if (!file.exists() || file.length() == 0L) {
            return DiaryDocument(
                mode = fallbackType,
                processedMessages = 0,
                updatedDate = todayIso(),
                clusters = emptyList()
            )
        }

        var mode = fallbackType
        var processedMsgs = 0
        var updatedDate = todayIso()
        var sawIdx = false
        val clusters = mutableListOf<DiaryCluster>()

        file.bufferedReader(Charsets.UTF_8).useLines { seq ->
            for (rawLine in seq) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) continue

                val metaMatch = metaRegex.matchEntire(trimmed)
                if (metaMatch != null) {
                    metaMatch.groupValues[1].split(whitespaceRegex).forEach { token ->
                        val kv = token.split("=", limit = 2)
                        if (kv.size == 2) {
                            when (kv[0]) {
                                "mode" -> mode = DiaryType.fromId(kv[1])
                                "msgs" -> processedMsgs = kv[1].substringBefore('/').toIntOrNull() ?: processedMsgs
                                "updated" -> updatedDate = kv[1]
                            }
                        }
                    }
                    continue
                }

                if (trimmed.equals("#IDX", ignoreCase = true)) {
                    sawIdx = true
                    continue
                }

                if (clusterHeaderRegex.matches(trimmed)) {
                    // Достигли тел кластеров — индекс уже полностью прочитан
                    if (sawIdx) break
                    // В файле не было #IDX — читаем целиком для фоллбека
                    return parseDocument(file.readText(Charsets.UTF_8), fallbackType)
                }

                if (sawIdx) {
                    val idxMatch = idxLineRegex.matchEntire(trimmed)
                    if (idxMatch != null) {
                        val cId = idxMatch.groupValues[1].uppercase()
                        val domain = idxMatch.groupValues[2].trim()
                        val rest = idxMatch.groupValues[4]
                        val segments = rest.split('|').map { it.trim() }.filter { it.isNotEmpty() }
                        var shardPart: String? = null
                        val kwSegments = mutableListOf<String>()
                        for (seg in segments) {
                            when {
                                seg.startsWith("shard=", ignoreCase = true) -> {
                                    shardPart = seg.substringAfter('=').trim().takeIf { it.isNotEmpty() }
                                }
                                seg.startsWith("file=", ignoreCase = true) -> {
                                    if (shardPart == null) {
                                        shardPart = seg.substringAfter('=').trim().takeIf { it.isNotEmpty() }
                                    }
                                }
                                seg.startsWith("tier=", ignoreCase = true) ||
                                    seg.startsWith("facts=", ignoreCase = true) ||
                                    seg.startsWith("date=", ignoreCase = true) ||
                                    seg.startsWith("ent=", ignoreCase = true) ||
                                    seg.startsWith("links=", ignoreCase = true) -> {
                                    // Служебные метаданные индекса не включаем в ключевые слова
                                }
                                else -> kwSegments.add(seg)
                            }
                        }
                        val kw = kwSegments.joinToString(",")
                            .split(',')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        clusters.add(
                            DiaryCluster(
                                id = cId,
                                title = domain,
                                domainTag = domain,
                                keywords = kw,
                                shardFileName = shardPart
                            )
                        )
                    }
                }
            }
        }

        return if (sawIdx) {
            DiaryDocument(
                mode = mode,
                processedMessages = processedMsgs,
                updatedDate = updatedDate,
                clusters = clusters
            )
        } else {
            parseDocument(file.readText(Charsets.UTF_8), fallbackType)
        }
    }

    fun parseDocument(rawText: String, fallbackType: DiaryType): DiaryDocument {
        if (rawText.isBlank()) {
            return DiaryDocument(
                mode = fallbackType,
                processedMessages = 0,
                updatedDate = todayIso(),
                clusters = emptyList()
            )
        }

        val lines = rawText.lines()
        var mode = fallbackType
        var processedMsgs = 0
        var updatedDate = todayIso()

        val idxMetaById = mutableMapOf<String, Triple<String, List<String>, Int>>()
        val parsedClusters = mutableListOf<DiaryCluster>()

        var inIdx = false
        var inSummarySection = false
        var inFactsSection = false
        var currentId: String? = null
        var currentTitle = ""
        var currentRelations = emptyList<String>()
        val currentSummaryLines = mutableListOf<String>()
        val currentLines = mutableListOf<String>()
        val currentEntities = mutableListOf<String>()
        val currentAliases = mutableListOf<String>()

        fun flushCluster() {
            val id = currentId ?: return
            val idxInfo = idxMetaById[id]
            val domain = idxInfo?.first ?: inferDomain(currentTitle)
            val kw = idxInfo?.second?.takeIf { it.isNotEmpty() }
                ?: extractKeywords(currentTitle, currentLines + currentSummaryLines)
            val effectiveFacts = if (currentLines.isNotEmpty()) {
                currentLines.toList()
            } else {
                currentSummaryLines.toList()
            }
            val effectiveEntities = if (currentEntities.isNotEmpty()) {
                currentEntities.distinct()
            } else {
                extractEntities(currentTitle, effectiveFacts)
            }
            parsedClusters.add(
                DiaryCluster(
                    id = id,
                    title = currentTitle.ifBlank { domain },
                    domainTag = domain,
                    relations = currentRelations,
                    lines = effectiveFacts,
                    keywords = kw,
                    summaryLines = currentSummaryLines.toList(),
                    entities = effectiveEntities,
                    aliases = currentAliases.distinct()
                )
            )
            currentId = null
            currentTitle = ""
            currentRelations = emptyList()
            currentSummaryLines.clear()
            currentLines.clear()
            currentEntities.clear()
            currentAliases.clear()
            inSummarySection = false
            inFactsSection = false
        }

        for (rawLine in lines) {
            val line = rawLine.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue

            val metaMatch = metaRegex.matchEntire(trimmed)
            if (metaMatch != null) {
                val attrs = metaMatch.groupValues[1].split(Regex("""\s+"""))
                attrs.forEach { token ->
                    val kv = token.split("=", limit = 2)
                    if (kv.size == 2) {
                        when (kv[0]) {
                            "mode" -> mode = DiaryType.fromId(kv[1])
                            "msgs" -> processedMsgs = kv[1].substringBefore('/').toIntOrNull() ?: processedMsgs
                            "updated" -> updatedDate = kv[1]
                        }
                    }
                }
                continue
            }

            if (trimmed.startsWith("#FILE", ignoreCase = true)) {
                continue
            }

            if (trimmed.equals("#IDX", ignoreCase = true)) {
                inIdx = true
                continue
            }

            val clusterMatch = clusterHeaderRegex.matchEntire(trimmed)
            if (clusterMatch != null) {
                inIdx = false
                flushCluster()
                currentId = clusterMatch.groupValues[1].uppercase()
                val rawHeader = clusterMatch.groupValues[2].trim()
                val relMatch = relationsRegex.find(rawHeader)
                currentRelations = relMatch?.groupValues?.get(1)
                    ?.split(',', ' ')
                    ?.map { it.trim().uppercase() }
                    ?.filter { it.matches(Regex("""C\d+""")) }
                    ?.distinct()
                    ?: emptyList()
                currentTitle = relationsRegex.replace(rawHeader, "").trim()
                continue
            }

            if (inIdx) {
                val idxMatch = idxLineRegex.matchEntire(trimmed)
                if (idxMatch != null) {
                    val cId = idxMatch.groupValues[1].uppercase()
                    val domain = idxMatch.groupValues[2].trim()
                    val kw = idxMatch.groupValues[4]
                        .substringBefore("|")
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    idxMetaById[cId] = Triple(domain, kw, idxMatch.groupValues[3].toIntOrNull() ?: 60)
                    continue
                }
            }

            if (currentId != null) {
                when {
                    trimmed.equals("SUMMARY:", ignoreCase = true) || trimmed.equals("SUMMARY", ignoreCase = true) -> {
                        inSummarySection = true
                        inFactsSection = false
                        continue
                    }
                    trimmed.equals("FACTS:", ignoreCase = true) || trimmed.equals("FACTS", ignoreCase = true) -> {
                        inSummarySection = false
                        inFactsSection = true
                        continue
                    }
                    trimmed.startsWith("ENTITIES:", ignoreCase = true) -> {
                        trimmed.substringAfter(':').split(',', ';')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { currentEntities.add(it) }
                        continue
                    }
                    trimmed.startsWith("ALIASES:", ignoreCase = true) -> {
                        trimmed.substringAfter(':').split(',', ';')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { currentAliases.add(it) }
                        continue
                    }
                }
                val normalizedFact = if (trimmed.startsWith("- ")) trimmed else "- $trimmed"
                if (inSummarySection && !inFactsSection) {
                    currentSummaryLines.add(normalizedFact)
                } else {
                    currentLines.add(normalizedFact)
                }
            } else {
                // Фоллбек для обычного плоского текста без заголовков [Cxx]: выбираем свободный ID
                val usedIds = buildSet {
                    parsedClusters.forEach { add(it.id.uppercase()) }
                    idxMetaById.keys.forEach { add(it.uppercase()) }
                }
                var candidateNum = 1
                var freeId = String.format(Locale.US, "C%02d", candidateNum)
                while (freeId in usedIds) {
                    candidateNum++
                    freeId = String.format(Locale.US, "C%02d", candidateNum)
                }
                currentId = freeId
                currentTitle = "Общие факты"
                val normalizedFact = if (trimmed.startsWith("- ")) trimmed else "- $trimmed"
                currentLines.add(normalizedFact)
            }
        }
        flushCluster()

        // Для шардированных режимов в #IDX могут быть кластеры, тела которых лежат в shard_*.txt
        val existingIds = parsedClusters.map { it.id }.toSet()
        idxMetaById.forEach { (cId, triple) ->
            if (cId !in existingIds) {
                parsedClusters.add(
                    DiaryCluster(
                        id = cId,
                        title = triple.first,
                        domainTag = triple.first,
                        keywords = triple.second
                    )
                )
            }
        }

        return DiaryDocument(
            mode = mode,
            processedMessages = processedMsgs,
            updatedDate = updatedDate,
            clusters = parsedClusters
        )
    }

    fun serializeHeaderAndIndex(doc: DiaryDocument): String {
        val limitText = doc.mode.messageLimit?.toString() ?: "∞"
        val sb = StringBuilder()
        sb.appendLine("#META v=1 mode=${doc.mode.id} msgs=${doc.processedMessages}/$limitText updated=${doc.updatedDate}")
        sb.appendLine("#IDX")
        if (doc.clusters.isEmpty()) {
            sb.appendLine("- (пусто)")
        } else {
            doc.clusters.forEach { cluster ->
                val kw = cluster.keywords.ifEmpty { extractKeywords(cluster.title, cluster.lines) }
                    .take(6)
                    .joinToString(", ")
                val shardMark = cluster.shardFileName?.let { " | shard=$it" } ?: ""
                sb.appendLine("- ${cluster.id} | ${cluster.domainTag} | ~${cluster.approxTokens()}t | $kw$shardMark")
            }
        }
        return sb.toString().trimEnd()
    }

    fun serializeClusterBlock(cluster: DiaryCluster): String {
        val sb = StringBuilder()
        val relPart = if (cluster.relations.isNotEmpty()) {
            " (связи: ${cluster.relations.joinToString(", ")})"
        } else {
            ""
        }
        sb.appendLine("[${cluster.id}] ${cluster.title}$relPart")
        if (cluster.entities.isNotEmpty()) {
            sb.appendLine("ENTITIES: ${cluster.entities.distinct().take(8).joinToString(", ")}")
        }
        if (cluster.aliases.isNotEmpty()) {
            sb.appendLine("ALIASES: ${cluster.aliases.distinct().take(8).joinToString(", ")}")
        }

        val useTwoLevel = cluster.summaryLines.isNotEmpty() || cluster.lines.size >= TWO_LEVEL_THRESHOLD
        if (useTwoLevel) {
            val summary = cluster.effectiveSummaryLines(maxLines = 5)
            if (summary.isNotEmpty()) {
                sb.appendLine("SUMMARY:")
                summary.forEach { line ->
                    val normalized = if (line.startsWith("- ")) line else "- $line"
                    sb.appendLine(normalized)
                }
            }
            sb.appendLine("FACTS:")
        }
        cluster.lines.forEach { line ->
            val normalized = if (line.startsWith("- ")) line else "- $line"
            sb.appendLine(normalized)
        }
        return sb.toString().trimEnd()
    }

    fun serializeFullDocument(doc: DiaryDocument, includeBodies: Boolean = true): String {
        val sb = StringBuilder()
        sb.append(serializeHeaderAndIndex(doc))
        if (includeBodies && doc.clusters.isNotEmpty()) {
            sb.appendLine()
            doc.clusters.forEach { cluster ->
                if (cluster.lines.isNotEmpty()) {
                    sb.appendLine()
                    sb.append(serializeClusterBlock(cluster))
                }
            }
        }
        return sb.toString().trim()
    }

    /**
     * Разбирает PATCH-ответ локальной нейросети в список операций.
     * Поддерживает как строгий PATCH-формат, так и произвольные маркированные списки на случай слабой модели.
     */
    fun parsePatchOperations(rawResponse: String): List<DiaryPatchOp> {
        val cleaned = rawResponse
            .replace("```txt", "")
            .replace("```", "")
            .trim()
        if (cleaned.isEmpty()) return emptyList()

        val ops = mutableListOf<DiaryPatchOp>()
        var activeId: String? = null
        var activeTitle: String? = null
        var activeDomain: String? = null
        var activeRelations = mutableListOf<String>()
        val replaceList = mutableListOf<String>()
        val mergeList = mutableListOf<String>()
        val dropList = mutableListOf<String>()

        fun flushOp() {
            if (activeId == null && replaceList.isEmpty() && mergeList.isEmpty()) return
            ops.add(
                DiaryPatchOp(
                    clusterId = activeId?.takeUnless { it.equals("NEW", ignoreCase = true) },
                    title = activeTitle,
                    domainTag = activeDomain,
                    relations = activeRelations.distinct(),
                    replaceFacts = replaceList.toList(),
                    mergeFacts = mergeList.toList(),
                    dropOutdatedFacts = dropList.toList()
                )
            )
            activeId = null
            activeTitle = null
            activeDomain = null
            activeRelations = mutableListOf()
            replaceList.clear()
            mergeList.clear()
            dropList.clear()
        }

        for (rawLine in cleaned.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val headerMatch = patchHeaderRegex.matchEntire(trimmed)
            if (headerMatch != null) {
                flushOp()
                activeId = headerMatch.groupValues[1].uppercase()
                val rest = headerMatch.groupValues[2].trim()
                val relMatch = relationsRegex.find(rest)
                if (relMatch != null) {
                    relMatch.groupValues[1]
                        .split(',', ' ')
                        .map { it.trim().uppercase() }
                        .filter { it.matches(Regex("""C\d+""")) }
                        .forEach { activeRelations.add(it) }
                }
                val cleanTitle = relationsRegex.replace(rest, "").trim()
                if (cleanTitle.isNotEmpty()) {
                    activeTitle = cleanTitle
                    activeDomain = inferDomain(cleanTitle)
                }
                continue
            }

            when {
                trimmed.startsWith("DOMAIN:", ignoreCase = true) -> {
                    activeDomain = trimmed.substringAfter(":").trim()
                        .lowercase()
                        .replace(Regex("""\s+"""), "_")
                        .ifEmpty { activeDomain }
                }
                trimmed.startsWith("RELATIONS:", ignoreCase = true) ||
                    trimmed.startsWith("СВЯЗИ:", ignoreCase = true) -> {
                    trimmed.substringAfter(":")
                        .split(',', ' ')
                        .map { it.trim().uppercase() }
                        .filter { it.matches(Regex("""C\d+""")) }
                        .forEach { activeRelations.add(it) }
                }
                trimmed.startsWith("REPLACE:", ignoreCase = true) -> {
                    val fact = trimmed.substringAfter(":").trim()
                    if (fact.isNotEmpty()) replaceList.add(fact)
                }
                trimmed.startsWith("DROP:", ignoreCase = true) -> {
                    val fact = trimmed.substringAfter(":").trim()
                    if (fact.isNotEmpty()) dropList.add(fact)
                }
                trimmed.startsWith("MERGE:", ignoreCase = true) ||
                    trimmed.startsWith("ADD:", ignoreCase = true) -> {
                    val fact = trimmed.substringAfter(":").trim()
                    if (fact.isNotEmpty()) mergeList.add(fact)
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    val fact = trimmed.drop(2).trim()
                    if (fact.isNotEmpty()) mergeList.add(fact)
                }
                !trimmed.startsWith("#") -> {
                    mergeList.add(trimmed)
                }
            }
        }
        flushOp()
        return ops
    }

    /**
     * Применяет PATCH-операции к документу с дедупликацией строк (in-place merge вместо копипаста)
     * и возвращает обновлённый документ + точный набор ID изменённых кластеров.
     */
    fun applyPatchWithDirtyIds(
        doc: DiaryDocument,
        ops: List<DiaryPatchOp>,
        mode: DiaryType,
        processedMessagesDelta: Int
    ): DiaryPatchResult {
        val dateStamp = monthIso()
        val clusters = doc.clusters.toMutableList()
        val dirtyIds = linkedSetOf<String>()
        var nextCounter = (clusters.mapNotNull { it.id.removePrefix("C").toIntOrNull() }.maxOrNull() ?: 0) + 1

        for (op in ops) {
            val existingIndex = when {
                op.clusterId != null -> clusters.indexOfFirst { it.id == op.clusterId }
                !op.title.isNullOrBlank() -> clusters.indexOfFirst {
                    it.title.equals(op.title, ignoreCase = true) ||
                        it.domainTag.equals(op.domainTag, ignoreCase = true)
                }
                else -> -1
            }

            if (existingIndex >= 0) {
                val target = clusters[existingIndex]
                val mergedLines = mergeClusterLines(
                    existing = target.lines,
                    replaceFacts = op.replaceFacts,
                    mergeFacts = op.mergeFacts,
                    dropFacts = op.dropOutdatedFacts,
                    mode = mode,
                    dateTag = dateStamp
                )
                val updatedTitle = op.title?.takeIf { it.isNotBlank() } ?: target.title
                val updatedRelations = (target.relations + op.relations)
                    .filter { it != target.id }
                    .distinct()
                val updatedCluster = target.copy(
                    title = updatedTitle,
                    domainTag = op.domainTag ?: target.domainTag,
                    relations = updatedRelations,
                    lines = mergedLines,
                    keywords = extractKeywords(updatedTitle, mergedLines),
                    updatedAtMillis = System.currentTimeMillis()
                )
                clusters[existingIndex] = updatedCluster
                dirtyIds.add(updatedCluster.id)
            } else {
                val newFacts = (op.replaceFacts + op.mergeFacts)
                    .map { formatFactForMode(it, mode, dateStamp) }
                    .distinct()
                if (newFacts.isEmpty()) continue
                val newId = op.clusterId ?: String.format(Locale.US, "C%02d", nextCounter++)
                val newTitle = op.title?.takeIf { it.isNotBlank() } ?: "Заметки $newId"
                val newDomain = op.domainTag ?: inferDomain(newTitle)
                clusters.add(
                    DiaryCluster(
                        id = newId,
                        title = newTitle,
                        domainTag = newDomain,
                        relations = op.relations.filter { it != newId }.distinct(),
                        lines = newFacts,
                        keywords = extractKeywords(newTitle, newFacts),
                        updatedAtMillis = System.currentTimeMillis()
                    )
                )
                dirtyIds.add(newId)
            }
        }

        val updatedDoc = doc.copy(
            mode = mode,
            processedMessages = doc.processedMessages + processedMessagesDelta,
            updatedDate = todayIso(),
            clusters = clusters
        )
        return DiaryPatchResult(document = updatedDoc, dirtyClusterIds = dirtyIds)
    }

    fun applyPatch(
        doc: DiaryDocument,
        ops: List<DiaryPatchOp>,
        mode: DiaryType,
        processedMessagesDelta: Int
    ): DiaryDocument = applyPatchWithDirtyIds(doc, ops, mode, processedMessagesDelta).document

    private fun mergeClusterLines(
        existing: List<String>,
        replaceFacts: List<String>,
        mergeFacts: List<String>,
        dropFacts: List<String>,
        mode: DiaryType,
        dateTag: String
    ): List<String> {
        val result = existing.map { if (it.startsWith("- ")) it else "- $it" }.toMutableList()

        // Удаление явно устаревших фактов
        for (drop in dropFacts) {
            val dropTokens = tokenize(drop).toSet()
            if (dropTokens.isNotEmpty()) {
                result.removeAll { line ->
                    val lineTokens = tokenize(line).toSet()
                    overlapRatio(dropTokens, lineTokens) >= 0.55f
                }
            }
        }

        // Перезапись противоречивых фактов на месте с сохранением важных атрибутов и отметкой даты
        for (rep in replaceFacts) {
            val formatted = formatFactForMode(rep, mode, dateTag)
            val repTokens = tokenize(rep).toSet()
            val repKey = extractFactKey(rep)
            val matchIdx = result.indexOfFirst { line ->
                val lineKey = extractFactKey(line)
                (repKey != null && lineKey != null && lineKey.equals(repKey, ignoreCase = true)) ||
                    overlapRatio(repTokens, tokenize(line).toSet()) >= 0.5f
            }
            if (matchIdx >= 0) {
                result[matchIdx] = preserveImportantAttributes(result[matchIdx], formatted)
            } else {
                result.add(formatted)
            }
        }

        // Слияние/дописывание новых деталей без дубликатов
        for (fact in mergeFacts) {
            val formatted = formatFactForMode(fact, mode, dateTag)
            val factTokens = tokenize(fact).toSet()
            val factKey = extractFactKey(fact)
            val matchIdx = result.indexOfFirst { line ->
                val lineTokens = tokenize(line).toSet()
                val lineKey = extractFactKey(line)
                val sameKey = factKey != null && lineKey != null && lineKey.equals(factKey, ignoreCase = true)
                sameKey || overlapRatio(factTokens, lineTokens) >= 0.65f
            }
            if (matchIdx >= 0) {
                val oldLine = result[matchIdx]
                if (oldLine.equals(formatted, ignoreCase = true)) continue
                result[matchIdx] = when (mode) {
                    DiaryType.FAST, DiaryType.SMART_FAST -> preserveImportantAttributes(oldLine, formatted)
                    else -> {
                        if (oldLine.length > 220) {
                            compactLongMergedLine(oldLine, fact.trim(), dateTag)
                        } else {
                            "$oldLine; ${fact.trim()} (+$dateTag)".replace(";;", ";")
                        }
                    }
                }
            } else {
                result.add(formatted)
            }
        }

        // Ограничение объёма кластера в компактных режимах без тихой потери [W:HIGH]
        return when (mode) {
            DiaryType.FAST -> result.takeLast(14)
            DiaryType.SMART_FAST -> {
                val high = result.filter { it.contains("[W:HIGH]") }
                val other = result.filterNot { it.contains("[W:HIGH]") }
                val allowedOther = (12 - high.size).coerceIn(0, 6)
                high + other.takeLast(allowedOther)
            }
            else -> result
        }
    }

    private fun extractFactKey(raw: String): String? {
        val cleaned = raw.trim()
            .removePrefix("- ")
            .replace(Regex("""^(?:\[(?:W:)?(?:HIGH|MEDIUM|LOW)]\s*)+""", RegexOption.IGNORE_CASE), "")
            .trim()
        val colonIdx = cleaned.indexOf(':')
        if (colonIdx <= 0) return null
        return cleaned.substring(0, colonIdx).trim().takeIf { it.isNotEmpty() }
    }

    private fun preserveImportantAttributes(oldLine: String, newFormatted: String): String {
        val extras = mutableListOf<String>()
        if (oldLine.contains("[W:HIGH]", ignoreCase = true) &&
            !newFormatted.contains("[W:HIGH]", ignoreCase = true)
        ) {
            extras.add("[W:HIGH]")
        }
        val relMatches = Regex("""связи:\s*C\d+(?:\s*,\s*C\d+)*""", RegexOption.IGNORE_CASE)
            .findAll(oldLine)
            .map { it.value.trim() }
            .filterNot { newFormatted.contains(it, ignoreCase = true) }
            .toList()
        extras.addAll(relMatches)
        if (extras.isEmpty()) return newFormatted
        return buildString {
            append("- ")
            val body = newFormatted.removePrefix("- ").trim()
            if (extras.remove("[W:HIGH]")) {
                append("[W:HIGH] ")
            }
            append(body)
            if (extras.isNotEmpty()) {
                append(" (").append(extras.joinToString("; ")).append(')')
            }
        }
    }

    private fun compactLongMergedLine(oldLine: String, newFact: String, dateTag: String): String {
        val body = oldLine.removePrefix("- ").trim()
        val hasHigh = body.contains("[W:HIGH]", ignoreCase = true)
        val rawSegments = body.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val deduped = deduplicateCompactLines(rawSegments + "$newFact (+$dateTag)")
        val compact = buildString {
            append("- ")
            if (hasHigh && deduped.none { it.contains("[W:HIGH]", ignoreCase = true) }) {
                append("[W:HIGH] ")
            }
            val selected = mutableListOf<String>()
            var totalLen = 0
            // Сначала сохраняем важные/свежие сегменты в пределах компактного лимита
            for (seg in deduped.asReversed()) {
                val mustKeep = seg.contains("[W:HIGH]", ignoreCase = true) ||
                    seg.contains("связи:", ignoreCase = true) ||
                    seg.contains(newFact, ignoreCase = true)
                if (mustKeep || totalLen + seg.length + 2 <= 280) {
                    selected.add(seg)
                    totalLen += seg.length + 2
                }
            }
            append(selected.asReversed().joinToString("; "))
        }
        return compact.replace(";;", ";")
    }

    private fun formatFactForMode(rawFact: String, mode: DiaryType, dateTag: String): String {
        val clean = rawFact.trim().removePrefix("- ").trim()
        return when (mode) {
            DiaryType.FAST -> "- $clean"
            DiaryType.SMART_FAST -> {
                val hasWeight = clean.contains("[W:")
                if (hasWeight) "- $clean"
                else if (clean.length > 65) "- [W:HIGH] $clean"
                else "- [W:LOW] $clean"
            }
            DiaryType.SMART,
            DiaryType.SMART_EXTENDED,
            DiaryType.SMART_ULTRA_WIDE,
            DiaryType.SMART_DETAILED,
            DiaryType.DETAILED,
            DiaryType.SMART_UNLIMITED -> {
                if (DATE_SUFFIX_REGEX.containsMatchIn(clean)) "- $clean" else "- $clean (+$dateTag)"
            }
        }
    }

    private fun overlapRatio(a: Set<String>, b: Set<String>): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        val intersection = a.count { it in b }
        return intersection.toFloat() / minOf(a.size, b.size).toFloat()
    }

    fun extractKeywords(title: String, lines: List<String>): List<String> {
        val freq = mutableMapOf<String, Int>()
        (listOf(title) + lines).forEach { line ->
            tokenize(line).forEach { token ->
                freq[token] = (freq[token] ?: 0) + 1
            }
        }
        return freq.entries
            .sortedByDescending { it.value }
            .map { it.key }
            .take(6)
    }

    fun extractEntities(title: String, lines: List<String>): List<String> {
        val found = linkedSetOf<String>()
        val entityRegex = Regex("""(?<!^)(?:\b[А-ЯЁA-Z][а-яёa-zA-Z0-9_-]{2,}\b|\b\d+(?:\.\d+)+\b|\b[A-Za-z0-9]+[-_][A-Za-z0-9]+\b)""")
        val bracketSubjectRegex = Regex("""\[\s*([^|\]]+?)\s*\|""")
        val source = listOf(title) + lines
        source.forEach { raw ->
            bracketSubjectRegex.findAll(raw).forEach { m ->
                val subj = m.groupValues[1].trim()
                if (subj.length in 2..32 && !subj.startsWith("prev:", ignoreCase = true)) {
                    found.add(subj)
                }
            }
            entityRegex.findAll(raw).forEach { m ->
                val tok = m.value.trim()
                if (tok.length in 2..28 && tok.lowercase() !in STOP_WORDS && !tok.matches(Regex("""C\d+"""))) {
                    found.add(tok)
                }
            }
        }
        return found.take(8)
    }

    fun buildSummaryLines(facts: List<String>, maxLines: Int = 5): List<String> {
        if (facts.isEmpty()) return emptyList()
        val ranked = facts.mapIndexed { idx, raw ->
            val weight = when {
                raw.contains("[W:HIGH]", ignoreCase = true) || raw.contains("[HIGH]", ignoreCase = true) -> 3
                raw.contains("|") && raw.contains(":") -> 2
                raw.contains("[W:LOW]", ignoreCase = true) -> 0
                else -> 1
            }
            Triple(raw, weight, idx)
        }.sortedWith(
            compareByDescending<Triple<String, Int, Int>> { it.second }
                .thenByDescending { it.third }
        )
        return ranked.take(maxLines).map { (raw, _, _) ->
            val compact = raw.trim().removePrefix("- ").replace(Regex("""\s*\[prev:[^\]]*]"""), "").trim()
            "- ${compact.take(140)}"
        }.distinct()
    }

    fun inferDomain(title: String): String {
        val slug = tokenize(title).take(2).joinToString("_")
        return slug.ifEmpty { "общее" }
    }

    fun deduplicateCompactLines(lines: List<String>): List<String> {
        val seenExact = HashSet<String>(lines.size)
        val seenTokens = mutableListOf<Set<String>>()
        val result = ArrayList<String>(lines.size)
        for (raw in lines) {
            val clean = raw.trim().replace(Regex("""\s+"""), " ")
            if (clean.isEmpty()) continue
            val normKey = clean.lowercase()
            if (!seenExact.add(normKey)) continue
            val tokens = tokenize(clean).toSet()
            val isNearDup = tokens.isNotEmpty() && seenTokens.any { prev -> overlapRatio(tokens, prev) >= 0.85f }
            if (isNearDup) continue
            if (tokens.isNotEmpty()) seenTokens.add(tokens)
            result.add(clean)
        }
        return result
    }

    /**
     * Инкрементальное обновление BM25-индекса (index.json): пересчитывает термы только для изменённых кластеров
     * без необходимости загружать все неизменённые `.txt`-шарды.
     */
    fun updateInvertedIndexIncremental(
        indexFile: File,
        clusters: List<DiaryCluster>,
        dirtyClusterIds: Set<String>,
        validClusterIds: Set<String>? = null
    ) {
        if (!indexFile.exists() || dirtyClusterIds.isEmpty()) {
            writeInvertedIndex(indexFile, clusters)
            return
        }
        try {
            val root = JSONObject(indexFile.readText(Charsets.UTF_8))
            val docLengthsObj = root.optJSONObject("docLengths") ?: JSONObject()
            val termsObj = root.optJSONObject("terms") ?: JSONObject()
            val validIds = (validClusterIds ?: clusters.map { it.id }).map { it.uppercase() }.toSet()

            // Удаляем устаревшие/архивированные и пересчитываемые ID из термов
            val affectedIds = dirtyClusterIds.map { it.uppercase() }.toMutableSet()
            val toRemoveInvalid = mutableListOf<String>()
            docLengthsObj.keys().forEach { existingId ->
                if (existingId.uppercase() !in validIds) toRemoveInvalid.add(existingId)
            }
            affectedIds.addAll(toRemoveInvalid)
            affectedIds.forEach { docLengthsObj.remove(it) }

            val emptyTerms = mutableListOf<String>()
            termsObj.keys().forEach { term ->
                val post = termsObj.optJSONObject(term) ?: return@forEach
                affectedIds.forEach { post.remove(it) }
                if (post.length() == 0) emptyTerms.add(term)
            }
            emptyTerms.forEach { termsObj.remove(it) }

            // Индексируем только dirty-кластеры (включая entities, aliases, summary и facts)
            val dirtyUpper = dirtyClusterIds.map { it.uppercase() }.toSet()
            clusters.filter { it.id.uppercase() in dirtyUpper }.forEach { cluster ->
                val cid = cluster.id.uppercase()
                val allTokens = tokenizeClusterForIndex(cluster)
                docLengthsObj.put(cid, allTokens.size.coerceAtLeast(1))
                val tfMap = mutableMapOf<String, Int>()
                allTokens.forEach { t -> tfMap[t] = (tfMap[t] ?: 0) + 1 }
                tfMap.forEach { (term, tf) ->
                    val post = termsObj.optJSONObject(term) ?: JSONObject().also { termsObj.put(term, it) }
                    post.put(cid, tf)
                }
            }

            root.put("docCount", validIds.size.coerceAtLeast(docLengthsObj.length()))
            root.put("docLengths", docLengthsObj)
            root.put("terms", termsObj)
            indexFile.parentFile?.mkdirs()
            writeAtomicTextFile(indexFile, root.toString())
        } catch (_: Exception) {
            writeInvertedIndex(indexFile, clusters)
        }
    }

    /**
     * Инвертированный индекс BM25 (index.json) для быстрого поиска нужных .txt кластеров/шардов
     * на масштабах от 100k до 10M+ сообщений.
     */
    fun writeInvertedIndex(indexFile: File, clusters: List<DiaryCluster>) {
        val inverted = mutableMapOf<String, MutableMap<String, Int>>()
        val docLengths = JSONObject()
        val uniqueIds = HashSet<String>(clusters.size)

        clusters.forEach { cluster ->
            val cid = cluster.id.uppercase()
            uniqueIds.add(cid)
            val allTokens = tokenizeClusterForIndex(cluster)
            docLengths.put(cid, allTokens.size.coerceAtLeast(1))
            allTokens.forEach { term ->
                val posting = inverted.getOrPut(term) { mutableMapOf() }
                posting[cid] = (posting[cid] ?: 0) + 1
            }
        }

        val termsJson = JSONObject()
        inverted.forEach { (term, posting) ->
            val postObj = JSONObject()
            posting.forEach { (cid, tf) -> postObj.put(cid, tf) }
            termsJson.put(term, postObj)
        }

        val root = JSONObject().apply {
            put("docCount", uniqueIds.size)
            put("docLengths", docLengths)
            put("terms", termsJson)
        }
        indexFile.parentFile?.mkdirs()
        writeAtomicTextFile(indexFile, root.toString())
    }

    private fun tokenizeClusterForIndex(cluster: DiaryCluster): List<String> =
        tokenize(cluster.title) +
            cluster.keywords.flatMap { tokenize(it) } +
            cluster.entities.flatMap { tokenize(it) } +
            cluster.aliases.flatMap { tokenize(it) } +
            cluster.summaryLines.flatMap { tokenize(it) } +
            cluster.lines.flatMap { tokenize(it) }

    fun queryBm25(indexFile: File, queryText: String, topK: Int): List<String> {
        if (!indexFile.exists()) return emptyList()
        val queryTokens = tokenize(queryText)
        if (queryTokens.isEmpty()) return emptyList()

        return try {
            val root = JSONObject(indexFile.readText(Charsets.UTF_8))
            val docCount = root.optInt("docCount", 0).coerceAtLeast(1)
            val docLengthsObj = root.optJSONObject("docLengths") ?: return emptyList()
            val termsObj = root.optJSONObject("terms") ?: return emptyList()

            var totalLen = 0.0
            val lengths = mutableMapOf<String, Int>()
            docLengthsObj.keys().forEach { cid ->
                val len = docLengthsObj.optInt(cid, 1)
                lengths[cid] = len
                totalLen += len
            }
            val avgDl = (totalLen / lengths.size.coerceAtLeast(1)).coerceAtLeast(1.0)

            val scores = mutableMapOf<String, Double>()
            val k1 = 1.5
            val b = 0.75

            queryTokens.forEach { q ->
                val posting = termsObj.optJSONObject(q) ?: return@forEach
                val df = posting.length().coerceAtLeast(1)
                val idf = ln(((docCount - df + 0.5) / (df + 0.5)) + 1.0)
                posting.keys().forEach { cid ->
                    val tf = posting.optInt(cid, 0).toDouble()
                    val dl = (lengths[cid] ?: 1).toDouble()
                    val num = tf * (k1 + 1.0)
                    val den = tf + k1 * (1.0 - b + b * (dl / avgDl))
                    scores[cid] = (scores[cid] ?: 0.0) + idf * (num / den)
                }
            }

            scores.entries
                .sortedByDescending { it.value }
                .take(topK)
                .map { it.key }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private const val TWO_LEVEL_THRESHOLD = 4
    private val DATE_SUFFIX_REGEX = Regex("""\(\+20\d{2}(?:-\d{2})?(?:-\d{2})?\)""")

    private val STOP_WORDS = setOf(
        "и", "в", "во", "не", "что", "он", "на", "я", "с", "со", "как", "а", "то", "все", "она",
        "так", "его", "но", "да", "ты", "к", "у", "же", "вы", "за", "бы", "по", "только", "ее",
        "мне", "было", "вот", "от", "меня", "еще", "нет", "о", "из", "ему", "теперь", "когда",
        "даже", "ну", "ли", "если", "уже", "или", "ни", "быть", "был", "него", "до", "вас",
        "the", "is", "in", "at", "of", "and", "to", "for", "a", "an", "on", "with"
    )
}
