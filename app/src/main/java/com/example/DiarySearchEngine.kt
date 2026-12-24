package com.example

import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import kotlin.math.ln

/**
 * Быстрый локальный поисковик по двухслойному индексу памяти (`manifest.json` / `memory_index.tsv` + `index.json`)
 * без сканирования всех `.txt`-шардов.
 *
 * Поддерживает:
 * - нормализацию регистра и лёгкую стеммизацию/лемматизацию RU/EN
 * - точные совпадения дат (`YYYY-MM-DD`, `YYYY-MM`, `DD.MM.YYYY`), ID кластеров (`C01`) и имён/сущностей
 * - BM25 по тегам, сущностям, алиасам и фактам из `index.json`
 * - обход графа связей `links` на 1–2 шага с защитой от циклов и затуханием веса
 */
object DiarySearchEngine {

    data class ScoredCluster(
        val clusterId: String,
        val score: Double,
        val hopDistance: Int,
        val matchedTerms: List<String>
    )

    data class SearchResult(
        val ranked: List<ScoredCluster>,
        val primaryIds: List<String>,
        val linkedIds: List<String>,
        val hopByClusterId: Map<String, Int>,
        val searchTimeMs: Long,
        val usedInvertedIndex: Boolean
    )

    private data class CachedBm25Index(
        val lastModified: Long,
        val length: Long,
        val json: JSONObject
    )

    private val bm25Cache = object : java.util.LinkedHashMap<String, CachedBm25Index>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedBm25Index>?): Boolean =
            size > 8
    }

    private fun readBm25JsonCached(indexFile: File): JSONObject {
        val key = runCatching { indexFile.canonicalPath }.getOrElse { indexFile.absolutePath }
        val mod = indexFile.lastModified()
        val len = indexFile.length()
        synchronized(bm25Cache) {
            val cached = bm25Cache[key]
            if (cached != null && cached.lastModified == mod && cached.length == len) {
                return cached.json
            }
        }
        val parsed = JSONObject(indexFile.readText(Charsets.UTF_8))
        synchronized(bm25Cache) {
            bm25Cache[key] = CachedBm25Index(mod, len, parsed)
        }
        return parsed
    }

    private val clusterIdTokenRegex = Regex("""\bC\d{1,4}\b""", RegexOption.IGNORE_CASE)
    private val isoDateRegex = Regex("""\b(20\d{2}-\d{2}(?:-\d{2})?)\b""")
    private val dotDateRegex = Regex("""\b(\d{1,2}\.\d{1,2}\.20\d{2})\b""")
    private val versionOrCodeRegex = Regex("""\b[A-Za-zА-Яа-я]{1,6}[-_]?\d+(?:\.\d+)*\b""")
    private val russianSuffixes = listOf(
        "иями", "ями", "ами", "его", "ого", "ему", "ому", "ыми", "ими", "ее", "ие", "ые", "ое",
        "ий", "ый", "ой", "ем", "им", "ым", "ом", "ах", "ях", "ов", "ев", "ей", "ам", "ям",
        "ая", "яя", "ую", "юю", "ию", "ью", "ия", "ья", "ии", "ть", "ти", "ся", "сь",
        "ет", "ут", "ют", "ит", "ат", "ят", "ал", "ил", "ел", "ла", "ли", "ло", "ну",
        "а", "я", "о", "е", "ы", "и", "у", "ю", "ь", "й"
    )
    private val englishSuffixes = listOf("ation", "ment", "ness", "ing", "ies", "ied", "ers", "ed", "es", "s")

    fun normalizeLemma(rawToken: String): String {
        val t = rawToken.lowercase().replace('ё', 'е').trim()
        if (t.length <= 3 || t.all { it.isDigit() || it == '.' || it == '-' }) return t
        val isCyrillic = t.any { it in 'а'..'я' }
        if (isCyrillic) {
            for (suffix in russianSuffixes) {
                if (t.endsWith(suffix) && t.length - suffix.length >= 3) {
                    return t.dropLast(suffix.length)
                }
            }
        } else {
            for (suffix in englishSuffixes) {
                if (t.endsWith(suffix) && t.length - suffix.length >= 3) {
                    return t.dropLast(suffix.length)
                }
            }
        }
        return t
    }

    fun extractNormalizedTokens(text: String): List<String> {
        return DiaryCodec.tokenize(text)
            .map { normalizeLemma(it) }
            .filter { it.length >= 2 }
            .distinct()
    }

    fun extractExactSignals(text: String): Set<String> {
        val signals = linkedSetOf<String>()
        isoDateRegex.findAll(text).forEach { signals.add(it.groupValues[1]) }
        dotDateRegex.findAll(text).forEach { raw ->
            val parts = raw.groupValues[1].split('.')
            if (parts.size == 3) {
                val dd = parts[0].padStart(2, '0')
                val mm = parts[1].padStart(2, '0')
                signals.add("${parts[2]}-$mm-$dd")
                signals.add("${parts[2]}-$mm")
            }
        }
        versionOrCodeRegex.findAll(text).forEach { signals.add(it.value.lowercase()) }
        clusterIdTokenRegex.findAll(text).forEach { signals.add(it.value.uppercase()) }
        return signals
    }

    fun search(
        entries: List<ManifestClusterEntry>,
        bm25IndexFile: File?,
        query: String,
        maxPrimary: Int = 3,
        maxGraphHops: Int = 2,
        maxLinked: Int = 3
    ): SearchResult {
        val startNs = System.nanoTime()
        if (entries.isEmpty()) {
            return SearchResult(emptyList(), emptyList(), emptyList(), emptyMap(), 0L, false)
        }

        val entryById = entries.associateBy { it.clusterId.uppercase() }
        val explicitClusterIds = clusterIdTokenRegex.findAll(query)
            .map { it.value.uppercase() }
            .filter { it in entryById }
            .toSet()
        val exactSignals = extractExactSignals(query)
        val rawTokens = DiaryCodec.tokenize(query).toSet()
        val queryLemmas = rawTokens.map { normalizeLemma(it) }.toSet()

        val scores = HashMap<String, Double>(entries.size)
        val matchedTermsById = HashMap<String, MutableSet<String>>(entries.size)
        var usedBm25 = false

        // 1. BM25 по инвертированному индексу (index.json) без чтения .txt файлов
        if (bm25IndexFile != null && bm25IndexFile.exists() && bm25IndexFile.length() > 0L && rawTokens.isNotEmpty()) {
            val bm25Scores = computeBm25Scores(bm25IndexFile, rawTokens, queryLemmas)
            if (bm25Scores.isNotEmpty()) {
                usedBm25 = true
                bm25Scores.forEach { (cid, bm25) ->
                    if (cid in entryById) {
                        scores[cid] = (scores[cid] ?: 0.0) + bm25 * 1.4
                    }
                }
            }
        }

        val exactSignalRegexes = exactSignals.map { sig ->
            sig to Regex("""(?<![а-яёa-z0-9])${Regex.escape(sig)}(?![а-яёa-z0-9])""", RegexOption.IGNORE_CASE)
        }

        // 2. Скоринг по паспорту индекса: topic, title, tags, entities, aliases, exact dates/IDs, tier
        entries.forEach { entry ->
            val cid = entry.clusterId.uppercase()
            var bonus = 0.0
            val matched = matchedTermsById.getOrPut(cid) { linkedSetOf() }

            if (cid in explicitClusterIds) {
                bonus += 12.0
                matched.add(cid)
            }

            // Точное совпадение даты / кода / версии в метаданных по границе слова (чтобы C1 не совпадал с C10)
            exactSignalRegexes.forEach { (sig, sigRegex) ->
                val inDate = entry.updatedAtIso.startsWith(sig, ignoreCase = true)
                val inEntOrAlias = entry.entities.any { sigRegex.containsMatchIn(it) } ||
                    entry.aliases.any { sigRegex.containsMatchIn(it) } ||
                    sigRegex.containsMatchIn(entry.title)
                if (inDate) {
                    bonus += 3.0
                    matched.add(sig)
                }
                if (inEntOrAlias) {
                    bonus += 4.5
                    matched.add(sig)
                }
            }

            val topicLemmas = extractNormalizedTokens(entry.topic + " " + entry.title).toSet()
            val entityLemmas = entry.entities.flatMap { extractNormalizedTokens(it) }.toSet()
            val aliasTagLemmas = (entry.aliases + entry.tags).flatMap { extractNormalizedTokens(it) }.toSet()

            queryLemmas.forEach { qLemma ->
                val entityHit = entityLemmas.any { it == qLemma || (qLemma.length >= 4 && it.startsWith(qLemma)) }
                val aliasHit = aliasTagLemmas.any { it == qLemma || (qLemma.length >= 4 && it.startsWith(qLemma)) }
                val topicHit = topicLemmas.any { it == qLemma || (qLemma.length >= 4 && it.startsWith(qLemma)) }

                if (entityHit) {
                    bonus += 3.6
                    matched.add(qLemma)
                }
                if (aliasHit) {
                    bonus += 2.2
                    matched.add(qLemma)
                }
                if (topicHit) {
                    bonus += 1.8
                    matched.add(qLemma)
                }
            }

            // Небольшой приоритет горячим кластерам при равном счёте
            val tierBoost = when (entry.tier) {
                ClusterTier.HOT -> 0.35
                ClusterTier.WARM -> 0.2
                ClusterTier.COLD -> 0.05
                ClusterTier.ARCHIVED -> 0.0
            }

            val total = (scores[cid] ?: 0.0) + bonus + tierBoost
            scores[cid] = total
        }

        // Отбираем лучшие первичные узлы
        val primaryRanked = entries
            .map { e ->
                val cid = e.clusterId.uppercase()
                ScoredCluster(
                    clusterId = cid,
                    score = scores[cid] ?: 0.0,
                    hopDistance = 0,
                    matchedTerms = matchedTermsById[cid]?.toList().orEmpty()
                )
            }
            .sortedWith(
                compareByDescending<ScoredCluster> { it.score }
                    .thenByDescending { entryById[it.clusterId]?.updatedAtMillis ?: 0L }
            )

        val hasRealMatch = primaryRanked.any { it.score >= 1.0 }
        val primaryNodes = if (hasRealMatch) {
            primaryRanked.filter { it.score >= 0.8 }.take(maxPrimary)
                .ifEmpty { primaryRanked.take(maxPrimary) }
        } else {
            entries.sortedByDescending { it.updatedAtMillis }
                .take(minOf(maxPrimary, 2))
                .map {
                    ScoredCluster(
                        clusterId = it.clusterId.uppercase(),
                        score = scores[it.clusterId.uppercase()] ?: 0.0,
                        hopDistance = 0,
                        matchedTerms = emptyList()
                    )
                }
        }
        val primaryIds = primaryNodes.map { it.clusterId }
        val primarySet = primaryIds.toSet()

        // 3. Обход графа `links` (BFS на 1–2 шага) с защитой от циклов
        val hopById = LinkedHashMap<String, Int>()
        val queue = ArrayDeque<Pair<String, Int>>()
        val seedScore = HashMap<String, Double>()

        primaryNodes.forEach { node ->
            hopById[node.clusterId] = 0
            queue.add(node.clusterId to 0)
            seedScore[node.clusterId] = node.score
        }

        val discoveredLinked = LinkedHashMap<String, ScoredCluster>()
        while (queue.isNotEmpty()) {
            val (curId, hop) = queue.removeFirst()
            if (hop >= maxGraphHops) continue
            val entry = entryById[curId] ?: continue
            val nextHop = hop + 1
            val decay = if (nextHop == 1) 0.55 else 0.25
            val basePropagated = (seedScore[curId] ?: 1.0) * decay

            entry.links.forEach { rawLink ->
                val targetId = rawLink.uppercase()
                if (targetId !in entryById) return@forEach
                val existingHop = hopById[targetId]
                if (existingHop == null) {
                    hopById[targetId] = nextHop
                    queue.add(targetId to nextHop)
                    if (targetId !in primarySet) {
                        val ownScore = (scores[targetId] ?: 0.0) * 0.65
                        discoveredLinked[targetId] = ScoredCluster(
                            clusterId = targetId,
                            score = basePropagated + ownScore,
                            hopDistance = nextHop,
                            matchedTerms = matchedTermsById[targetId]?.toList().orEmpty()
                        )
                    }
                    seedScore[targetId] = basePropagated
                }
            }
        }

        val linkedNodes = discoveredLinked.values
            .sortedWith(
                compareBy<ScoredCluster> { it.hopDistance }
                    .thenByDescending { it.score }
            )
            .take(maxLinked)
        val linkedIds = linkedNodes.map { it.clusterId }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        return SearchResult(
            ranked = primaryNodes + linkedNodes,
            primaryIds = primaryIds,
            linkedIds = linkedIds,
            hopByClusterId = hopById,
            searchTimeMs = elapsedMs,
            usedInvertedIndex = usedBm25
        )
    }

    private fun computeBm25Scores(
        indexFile: File,
        rawTokens: Set<String>,
        queryLemmas: Set<String>
    ): Map<String, Double> {
        return try {
            val root = readBm25JsonCached(indexFile)
            val docCount = root.optInt("docCount", 0).coerceAtLeast(1)
            val docLengthsObj = root.optJSONObject("docLengths") ?: return emptyMap()
            val termsObj = root.optJSONObject("terms") ?: return emptyMap()

            var totalLen = 0.0
            val lengths = HashMap<String, Int>()
            docLengthsObj.keys().forEach { cid ->
                val len = docLengthsObj.optInt(cid, 1).coerceAtLeast(1)
                lengths[cid.uppercase()] = len
                totalLen += len
            }
            val avgDl = (totalLen / lengths.size.coerceAtLeast(1)).coerceAtLeast(1.0)

            val candidateTerms = linkedSetOf<String>()
            candidateTerms.addAll(rawTokens)
            candidateTerms.addAll(queryLemmas)

            val scores = HashMap<String, Double>()
            val k1 = 1.5
            val b = 0.75

            // Точные попадания и попадания по нормализованной основе (лемме) без двойного учёта одного слова
            val matchedIndexTerms = linkedMapOf<String, Double>()
            val matchedLemmas = hashSetOf<String>()
            candidateTerms.forEach { term ->
                if (termsObj.has(term)) {
                    val isExact = term in rawTokens
                    val lemma = normalizeLemma(term)
                    if (isExact) {
                        matchedIndexTerms[term] = 1.0
                        matchedLemmas.add(lemma)
                    } else if (lemma !in matchedLemmas) {
                        matchedIndexTerms[term] = 0.85
                        matchedLemmas.add(lemma)
                    }
                }
            }
            val missingLemmas = queryLemmas - matchedLemmas
            if (missingLemmas.isNotEmpty() && termsObj.length() <= MAX_VOCAB_FOR_LEMMA_SCAN) {
                termsObj.keys().forEach { idxTerm ->
                    if (idxTerm in matchedIndexTerms) return@forEach
                    val idxLemma = normalizeLemma(idxTerm)
                    if (idxLemma in missingLemmas) {
                        matchedIndexTerms[idxTerm] = 0.78
                    }
                }
            }

            matchedIndexTerms.forEach { (term, weight) ->
                val posting = termsObj.optJSONObject(term) ?: return@forEach
                val df = posting.length().coerceAtLeast(1)
                val idf = ln(((docCount - df + 0.5) / (df + 0.5)) + 1.0)
                posting.keys().forEach { rawCid ->
                    val cid = rawCid.uppercase()
                    val tf = posting.optInt(rawCid, 0).toDouble()
                    val dl = (lengths[cid] ?: 1).toDouble()
                    val num = tf * (k1 + 1.0)
                    val den = tf + k1 * (1.0 - b + b * (dl / avgDl))
                    scores[cid] = (scores[cid] ?: 0.0) + (idf * (num / den) * weight)
                }
            }
            scores
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private const val MAX_VOCAB_FOR_LEMMA_SCAN = 20_000
}
