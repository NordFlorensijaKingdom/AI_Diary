package com.example

/**
 * Описание раздела / листа документа в компактном оглавлении (TOC),
 * построенном локально в Kotlin без вызовов LLM.
 */
data class DocumentSection(
    val title: String,
    val startOffset: Int,
    val estimatedTokens: Int
)

/**
 * Результат до-LLM сжатия и дедупликации документа.
 */
data class PreCompressedDocument(
    val text: String,
    val originalChars: Int,
    val compressedChars: Int,
    val removedNoiseLines: Int,
    val sections: List<DocumentSection>,
    val elapsedMs: Long
)

/**
 * Быстрый локальный прекомпрессор документов перед подачей в чанкер/LLM:
 * - схлопывает повторные пустые строки и декоративные разделители (`===`, `---`, `___`)
 * - удаляет повторяющиеся колонтитулы и счётчики страниц (`Стр. 3 из 12`, `Page 2 of 5`)
 * - уплотняет таблицы в компактный TSV/CSV (убирая пустые хвостовые колонки и лишние пробелы)
 * - для исходного кода сохраняет сигнатуры, импорты, ключевые ветвления и комментарии, убирая пустые блоки
 * - строит лёгкое оглавление / карту разделов без затрат токенов LLM
 */
object DocumentPreCompressor {

    private val dividerLineRegex = Regex("""^[=\-_*~•·─━═]{4,}\s*$""")
    private val pageCounterRegex = Regex(
        """^\s*(?:-\s*\d+\s*-|(?:стр\.?|страница|page|p\.)\s*\d+(?:\s*(?:из|of|/)\s*\d+)?)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val markdownHeadingRegex = Regex("""^#{1,4}\s+.+""")
    private val numberedHeadingRegex = Regex("""^\d+(?:\.\d+){0,2}[.)]\s+\p{L}.{2,80}$""")
    private val sheetHeaderRegex = Regex("""^\[Лист(?:\s+[^\]]*)?\]|^\[Sheet(?:\s+[^\]]*)?\]""", RegexOption.IGNORE_CASE)
    private val fileHeaderRegex = Regex("""^---\s*Файл:.*---$""")
    private val emptyCodeBlockRegex = Regex("""\{\s*\}""")
    private val multiSpaceRegex = Regex("""[ \t]{2,}""")

    private val codeExtensions = setOf(
        "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "cs", "cpp", "c", "h", "hpp",
        "bsl", "sql", "go", "rs", "php", "rb", "swift", "xml", "json", "yaml", "yml"
    )

    private val codeSignalKeywords = listOf(
        "package ", "import ", "class ", "interface ", "object ", "enum ", "data class ",
        "fun ", "def ", "function ", "async ", "const ", "val ", "var ", "export ",
        "return ", "throw ", "if ", "if(", "else", "when ", "when(", "switch ", "try",
        "catch", "finally", "for ", "for(", "while ", "while(", "Процедура ", "Функция ",
        "Если ", "Тогда", "Иначе", "Возврат", "Попытка", "Исключение", "SELECT ", "INSERT ",
        "UPDATE ", "DELETE ", "CREATE TABLE", "ALTER TABLE", "//", "/*", "*/", "*", "#", "@"
    )

    fun compress(
        rawText: String,
        fileName: String,
        extension: String = fileName.substringAfterLast('.', "").lowercase(),
        collapseDuplicateTableRows: Boolean = false
    ): PreCompressedDocument {
        val startNs = System.nanoTime()
        if (rawText.isBlank()) {
            return PreCompressedDocument(
                text = "",
                originalChars = rawText.length,
                compressedChars = 0,
                removedNoiseLines = 0,
                sections = emptyList(),
                elapsedMs = 0L
            )
        }

        val normalizedInput = rawText.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalizedInput.split('\n')

        // 1. Поиск повторяющихся коротких строк (колонтитулов), встречающихся >= 3 раз
        val freq = HashMap<String, Int>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.length in 5..90 &&
                !isStructuralHeader(trimmed) &&
                !looksLikeTableRow(trimmed) &&
                !trimmed.startsWith("- ") &&
                !trimmed.contains('\t') &&
                !trimmed.contains("=")
            ) {
                val key = trimmed.lowercase()
                freq[key] = (freq[key] ?: 0) + 1
            }
        }
        val repeatedHeaders = freq.filterValues { it >= 3 }.keys

        val isCode = extension in codeExtensions || looksLikeCodeDocument(lines)
        val outLines = ArrayList<String>(lines.size)
        var removedNoise = 0
        var prevBlank = false
        var insideEmptyBlockSkip = false

        // Состояние схлопывания повторяющихся строк таблицы (только в режиме Быстрый)
        var lastTableRowKey: String? = null
        var consecutiveTableDupes = 0
        val seenTableRowKeys = HashSet<String>()
        var nonConsecutiveTableDupes = 0

        fun flushConsecutiveTableRun() {
            if (consecutiveTableDupes > 0) {
                val totalIdentical = consecutiveTableDupes + 1
                outLines.add("[повторяющиеся строки таблицы x$totalIdentical]")
                removedNoise += consecutiveTableDupes
                consecutiveTableDupes = 0
                prevBlank = false
            }
        }

        fun flushNonConsecutiveTableDupes() {
            if (nonConsecutiveTableDupes > 0) {
                outLines.add("[повторяющиеся строки таблицы x$nonConsecutiveTableDupes]")
                removedNoise += nonConsecutiveTableDupes
                nonConsecutiveTableDupes = 0
                prevBlank = false
            }
        }

        for (rawLine in lines) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) {
                flushConsecutiveTableRun()
                lastTableRowKey = null
                if (!prevBlank && outLines.isNotEmpty()) {
                    outLines.add("")
                    prevBlank = true
                } else {
                    removedNoise++
                }
                continue
            }

            if (isStructuralHeader(trimmed)) {
                flushConsecutiveTableRun()
                flushNonConsecutiveTableDupes()
                lastTableRowKey = null
                seenTableRowKeys.clear()
                if (outLines.isNotEmpty() && !prevBlank) {
                    outLines.add("")
                }
                outLines.add(trimmed)
                prevBlank = false
                insideEmptyBlockSkip = false
                continue
            }

            // Удаление разделителей, номеров страниц и повторяющихся колонтитулов
            if (dividerLineRegex.matches(trimmed) || pageCounterRegex.matches(trimmed)) {
                removedNoise++
                continue
            }
            if (trimmed.length in 5..90 &&
                trimmed.lowercase() in repeatedHeaders &&
                !looksLikeImportantDataLine(trimmed) &&
                !looksLikeTableRow(trimmed)
            ) {
                removedNoise++
                continue
            }

            // Сжатие пустых блоков кода
            if (isCode) {
                flushConsecutiveTableRun()
                lastTableRowKey = null
                if (trimmed == "{}" || emptyCodeBlockRegex.matches(trimmed)) {
                    removedNoise++
                    continue
                }
                val compactedCode = compactCodeLine(rawLine)
                if (compactedCode.isEmpty()) {
                    removedNoise++
                    continue
                }
                if (insideEmptyBlockSkip && compactedCode == "}") {
                    insideEmptyBlockSkip = false
                    removedNoise++
                    continue
                }
                insideEmptyBlockSkip = false
                outLines.add(compactedCode)
                prevBlank = false
                continue
            }

            // Уплотнение табличных строк (TSV/CSV)
            val isTableRow = looksLikeTableRow(trimmed)
            val cleaned = if (isTableRow) {
                compactTableRow(trimmed)
            } else {
                multiSpaceRegex.replace(trimmed, " ")
            }

            if (cleaned.isEmpty()) {
                removedNoise++
                continue
            }

            if (collapseDuplicateTableRows && isTableRow) {
                val key = cleaned.lowercase()
                if (key == lastTableRowKey) {
                    consecutiveTableDupes++
                    continue
                }
                flushConsecutiveTableRun()
                if (seenTableRowKeys.contains(key)) {
                    nonConsecutiveTableDupes++
                    lastTableRowKey = null
                    continue
                }
                seenTableRowKeys.add(key)
                lastTableRowKey = key
            } else {
                flushConsecutiveTableRun()
                lastTableRowKey = null
            }

            outLines.add(cleaned)
            prevBlank = false
        }

        flushConsecutiveTableRun()
        flushNonConsecutiveTableDupes()

        // Убираем хвостовые пустые строки
        while (outLines.isNotEmpty() && outLines.last().isEmpty()) {
            outLines.removeAt(outLines.lastIndex)
        }

        val finalText = outLines.joinToString("\n")
        val sections = buildSectionMap(finalText)
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        return PreCompressedDocument(
            text = finalText,
            originalChars = rawText.length,
            compressedChars = finalText.length,
            removedNoiseLines = removedNoise,
            sections = sections,
            elapsedMs = elapsedMs
        )
    }

    fun buildDocumentSkeleton(sections: List<DocumentSection>, maxEntries: Int = 14): String {
        if (sections.isEmpty()) return ""
        return sections.take(maxEntries).joinToString("\n") { sec ->
            "- ${sec.title.take(72)} (~${sec.estimatedTokens} т.)"
        }
    }

    fun buildSectionMap(text: String): List<DocumentSection> {
        if (text.isBlank()) return emptyList()
        val sections = mutableListOf<DocumentSection>()
        val rawHeaders = mutableListOf<Pair<String, Int>>()
        var offset = 0
        text.split('\n').forEach { line ->
            val trimmed = line.trim()
            if (isSectionMarker(trimmed)) {
                rawHeaders.add(trimmed.take(80) to offset)
            }
            offset += line.length + 1
        }
        for (i in rawHeaders.indices) {
            val (title, start) = rawHeaders[i]
            val end = if (i + 1 < rawHeaders.size) rawHeaders[i + 1].second else text.length
            val sliceLen = (end - start).coerceAtLeast(0)
            sections.add(
                DocumentSection(
                    title = title,
                    startOffset = start,
                    estimatedTokens = (sliceLen / 3).coerceAtLeast(1)
                )
            )
        }
        return sections
    }

    private fun isStructuralHeader(line: String): Boolean =
        fileHeaderRegex.matches(line) || sheetHeaderRegex.containsMatchIn(line)

    private fun isSectionMarker(line: String): Boolean =
        isStructuralHeader(line) ||
            markdownHeadingRegex.matches(line) ||
            numberedHeadingRegex.matches(line)

    private fun looksLikeTableRow(line: String): Boolean {
        if (line.count { it == '\t' } >= 2) return true
        if (line.count { it == '|' } >= 2) return true
        return false
    }

    private fun compactTableRow(line: String): String {
        val delimiter = if (line.count { it == '\t' } >= line.count { it == '|' }) '\t' else '|'
        val cells = line.split(delimiter).map { multiSpaceRegex.replace(it.trim(), " ") }.toMutableList()
        while (cells.isNotEmpty() && cells.last().isEmpty()) {
            cells.removeAt(cells.lastIndex)
        }
        while (cells.isNotEmpty() && cells.first().isEmpty() && delimiter == '|') {
            cells.removeAt(0)
        }
        if (cells.isEmpty()) return ""
        return cells.joinToString("\t")
    }

    private fun compactCodeLine(rawLine: String): String {
        val leadingSpaces = rawLine.takeWhile { it == ' ' || it == '\t' }.replace("\t", "  ").length
        val clampedIndent = " ".repeat((leadingSpaces / 2).coerceAtMost(4) * 2)
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return ""
        // Слегка сжимаем длинные строки с лишними пробелами внутри кода, сохраняя синтаксис
        val normalized = if (trimmed.contains('"') || trimmed.contains('\'')) {
            trimmed
        } else {
            multiSpaceRegex.replace(trimmed, " ")
        }
        return clampedIndent + normalized
    }

    private fun looksLikeCodeDocument(lines: List<String>): Boolean {
        val sample = lines.take(120).filter { it.isNotBlank() }
        if (sample.size < 8) return false
        val codeHits = sample.count { line ->
            val trimmed = line.trim()
            codeSignalKeywords.any { kw -> trimmed.startsWith(kw) || trimmed.contains(kw) } ||
                trimmed.endsWith("{") || trimmed.endsWith(";") || trimmed == "}"
        }
        return codeHits.toDouble() / sample.size.toDouble() >= 0.42
    }

    private fun looksLikeImportantDataLine(line: String): Boolean {
        val digitCount = line.count { it.isDigit() }
        return digitCount >= 3 && (line.contains(':') || line.contains('|') || line.contains('%'))
    }
}
