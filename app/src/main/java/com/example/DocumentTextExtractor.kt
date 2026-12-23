package com.example

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.min

/**
 * Единый экстрактор текста из файлов txt, doc, docx, csv, odt, xls и xlsx (до 500 000 символов)
 * без тяжёлых сторонних библиотек (100% совместим с Android и R8).
 */
object DocumentTextExtractor {

    private const val TAG = "DocumentTextExtractor"
    const val MAX_EXTRACTED_CHARS = 500_000
    const val MAX_SOURCE_FILE_BYTES = 25 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 256
    private const val MAX_ZIP_ENTRY_BYTES = 20 * 1024 * 1024
    private const val MAX_ZIP_TOTAL_BYTES = 40 * 1024 * 1024
    private const val MAX_OLE2_STREAM_BYTES = 32 * 1024 * 1024
    private const val MAX_FALLBACK_SCAN_BYTES = 512 * 1024
    private const val MAX_XLSX_COL_SPAN = 64

    val SUPPORTED_EXTENSIONS = setOf("txt", "doc", "docx", "csv", "xls", "xlsx", "odt")

    private val CP1251: Charset = runCatching { Charset.forName("windows-1251") }.getOrDefault(Charsets.ISO_8859_1)
    private val KOI8R: Charset = runCatching { Charset.forName("KOI8-R") }.getOrDefault(Charsets.ISO_8859_1)

    data class ExtractedDocument(
        val fileName: String,
        val extension: String,
        val sizeBytes: Long,
        val text: String,
        val originalCharCount: Int = text.length,
        val wasTruncated: Boolean = false,
        val extractionTimeMs: Long = 0L,
        val warning: String? = null
    )

    fun extractFromUri(context: Context, uri: Uri): Result<ExtractedDocument> {
        return try {
            val fileName = resolveFileName(context, uri)
            val stream = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(Exception("Не удалось открыть файл «$fileName»"))
            val bytes = stream.use { readBytesBounded(it, MAX_SOURCE_FILE_BYTES) }
                ?: return Result.failure(
                    Exception("Файл «$fileName» слишком большой (лимит ${MAX_SOURCE_FILE_BYTES / (1024 * 1024)} МБ).")
                )
            extractFromBytes(fileName = fileName, bytes = bytes)
        } catch (_: OutOfMemoryError) {
            Result.failure(Exception("Недостаточно памяти для чтения файла. Попробуйте файл меньшего размера."))
        } catch (e: Exception) {
            Result.failure(Exception("Ошибка чтения файла: ${e.localizedMessage ?: e.javaClass.simpleName}"))
        }
    }

    fun extractFromBytes(fileName: String, bytes: ByteArray): Result<ExtractedDocument> {
        val startNs = System.nanoTime()
        return try {
            if (bytes.isEmpty()) {
                return Result.failure(Exception("Файл «$fileName» пуст"))
            }

            val declaredExt = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val resolvedExt = detectFormat(bytes, declaredExt)
            if (resolvedExt !in SUPPORTED_EXTENSIONS) {
                return Result.failure(
                    Exception(
                        "Неподдерживаемый формат файла «$fileName». " +
                            "Поддерживаются: txt, doc, docx, csv, odt, xls, xlsx."
                    )
                )
            }

            var formatWarning: String? = null
            if (declaredExt.isNotEmpty() && declaredExt != resolvedExt && declaredExt in SUPPORTED_EXTENSIONS) {
                formatWarning = "Файл «$fileName» фактически имеет формат .$resolvedExt и был открыт соответствующим парсером."
            }

            val rawText = when (resolvedExt) {
                "txt" -> extractTxt(bytes)
                "csv" -> extractCsv(bytes)
                "docx" -> extractDocx(bytes)
                "odt" -> extractOdt(bytes)
                "xlsx" -> extractXlsx(bytes)
                "doc" -> {
                    val outcome = extractDocWithMeta(bytes)
                    if (outcome.second) {
                        val w = "Файл .doc обработан встроенным OLE2-парсером: часть сложного форматирования могла упроститься."
                        formatWarning = listOfNotNull(formatWarning, w).joinToString(" ")
                    }
                    outcome.first
                }
                "xls" -> {
                    val outcome = extractXlsWithMeta(bytes)
                    if (outcome.second) {
                        val w = "Файл .xls обработан встроенным BIFF8/OLE2-парсером: часть формул или стилей могла упроститься."
                        formatWarning = listOfNotNull(formatWarning, w).joinToString(" ")
                    }
                    outcome.first
                }
                else -> ""
            }.normalizeExtractedText()

            if (rawText.isBlank()) {
                return Result.failure(Exception("Не удалось извлечь текст из файла «$fileName»"))
            }

            val originalChars = rawText.length
            val wasTruncated = originalChars > MAX_EXTRACTED_CHARS
            val boundedText = if (wasTruncated) {
                truncateAtBoundary(rawText, MAX_EXTRACTED_CHARS)
            } else {
                rawText
            }

            val truncationWarning = if (wasTruncated) {
                "Файл «$fileName» содержал $originalChars симв. и был безопасно сокращён до $MAX_EXTRACTED_CHARS символов."
            } else null

            val combinedWarning = listOfNotNull(truncationWarning, formatWarning)
                .joinToString(" ")
                .ifBlank { null }

            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            Log.d(
                TAG,
                "Extracted file=$fileName declared=$declaredExt ext=$resolvedExt size=${bytes.size} " +
                    "originalChars=$originalChars finalChars=${boundedText.length} truncated=$wasTruncated timeMs=$elapsedMs"
            )

            Result.success(
                ExtractedDocument(
                    fileName = fileName,
                    extension = resolvedExt,
                    sizeBytes = bytes.size.toLong(),
                    text = boundedText,
                    originalCharCount = originalChars,
                    wasTruncated = wasTruncated,
                    extractionTimeMs = elapsedMs,
                    warning = combinedWarning
                )
            )
        } catch (_: OutOfMemoryError) {
            Result.failure(Exception("Недостаточно памяти для обработки файла «$fileName»."))
        } catch (e: Exception) {
            Result.failure(Exception("Ошибка чтения файла: ${e.localizedMessage ?: e.javaClass.simpleName}"))
        }
    }

    private fun readBytesBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun truncateAtBoundary(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val floor = (maxChars - 500).coerceAtLeast(0)
        val cutNl = text.lastIndexOf('\n', maxChars)
        if (cutNl >= floor) return text.substring(0, cutNl).trimEnd()
        val cutSpace = text.lastIndexOf(' ', maxChars)
        if (cutSpace >= floor) return text.substring(0, cutSpace).trimEnd()
        return text.substring(0, maxChars).trimEnd()
    }

    private fun resolveFileName(context: Context, uri: Uri): String {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "document.txt"
    }

    private fun isZipMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        return bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() &&
            ((bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) ||
                (bytes[2] == 0x05.toByte() && bytes[3] == 0x06.toByte()) ||
                (bytes[2] == 0x07.toByte() && bytes[3] == 0x08.toByte()))
    }

    private fun isOle2Magic(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val sig = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte()
        )
        for (i in sig.indices) {
            if (bytes[i] != sig[i]) return false
        }
        return true
    }

    /**
     * Всегда проверяет сигнатуру файла (magic bytes), чтобы корректно открывать
     * переименованные файлы (например, .xlsx с расширением .xls или .docx с расширением .doc).
     */
    private fun detectFormat(bytes: ByteArray, declaredExt: String): String {
        if (isZipMagic(bytes)) {
            val entries = listZipEntryNames(bytes).map { normalizeZipPath(it).lowercase(Locale.ROOT) }
            val detected = when {
                entries.any { it == "xl/workbook.xml" || it.startsWith("xl/worksheets/") } -> "xlsx"
                entries.any { it == "word/document.xml" } -> "docx"
                entries.any { it == "content.xml" } -> "odt"
                else -> ""
            }
            if (detected.isNotEmpty()) return detected
        }

        if (isOle2Magic(bytes)) {
            if (declaredExt == "doc" || declaredExt == "xls") return declaredExt
            val streams = readOle2Streams(bytes)
            if (streams != null) {
                if (streams.keys.any { it.equals("Workbook", true) || it.equals("Book", true) }) return "xls"
                if (streams.keys.any { it.equals("WordDocument", true) }) return "doc"
            }
        }

        val head = String(bytes, 0, min(bytes.size, 256), Charsets.ISO_8859_1)
        val trimmedHead = head.trimStart()
        if (trimmedHead.startsWith("{\\rtf", ignoreCase = true)) return "doc"
        if (head.contains("<Workbook", ignoreCase = true) ||
            head.contains(":Workbook", ignoreCase = true)
        ) {
            return "xls"
        }

        if (declaredExt in SUPPORTED_EXTENSIONS) return declaredExt
        return declaredExt
    }

    private fun normalizeZipPath(raw: String): String {
        var cleaned = raw.replace('\\', '/').trimStart('/')
        while (cleaned.startsWith("./")) cleaned = cleaned.removePrefix("./")
        return cleaned
    }

    private fun localTag(raw: String?): String = raw?.substringAfter(':') ?: ""

    private fun attrLocal(parser: XmlPullParser, localName: String): String? {
        parser.getAttributeValue(null, localName)?.let { return it }
        for (i in 0 until parser.attributeCount) {
            if (localTag(parser.getAttributeName(i)).equals(localName, ignoreCase = true)) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    // --- TXT & CSV ---

    private fun extractTxt(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
        }
        val utf8Start = if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) 3 else 0
        val utf8Text = String(bytes, utf8Start, bytes.size - utf8Start, Charsets.UTF_8)
        if (!utf8Text.contains('\uFFFD')) return utf8Text

        val cp1251Text = runCatching { String(bytes, CP1251) }.getOrNull()
        val koi8rText = runCatching { String(bytes, KOI8R) }.getOrNull()
        return listOfNotNull(utf8Text, cp1251Text, koi8rText)
            .minByOrNull { scoreDecodedText(it) }
            ?: utf8Text
    }

    private fun scoreDecodedText(text: String): Int {
        val sample = if (text.length > 4000) text.substring(0, 4000) else text
        var bad = 0
        for (ch in sample) {
            if (ch == '\uFFFD') {
                bad += 10
            } else if (ch.code < 0x20 && ch != '\n' && ch != '\r' && ch != '\t') {
                bad += 5
            }
        }
        return bad
    }

    private fun extractCsv(bytes: ByteArray): String {
        val raw = extractTxt(bytes)
        if (raw.isBlank()) return ""

        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
        var body = normalized
        var forcedDelimiter: Char? = null

        val firstLineEnd = normalized.indexOf('\n')
        val firstLine = (if (firstLineEnd >= 0) normalized.substring(0, firstLineEnd) else normalized).trim()
        if (firstLine.startsWith("sep=", ignoreCase = true) && firstLine.length == 5) {
            forcedDelimiter = firstLine[4]
            body = if (firstLineEnd >= 0) normalized.substring(firstLineEnd + 1) else ""
        }

        val delimiter = forcedDelimiter ?: detectCsvDelimiter(body)
        val rows = parseCsvRows(body, delimiter)
        if (rows.isEmpty()) return body

        val sb = StringBuilder()
        for (row in rows) {
            val cleaned = row.map { it.replace('\n', ' ').trim() }
                .dropLastWhile { it.isEmpty() }
            if (cleaned.any { it.isNotEmpty() }) {
                sb.appendLine(cleaned.joinToString(" | ") { it.ifEmpty { "-" } })
            }
        }
        return sb.toString()
    }

    private fun detectCsvDelimiter(text: String): Char {
        val candidates = listOf(';', ',', '\t')
        val sampleLines = text.lineSequence()
            .filter { it.isNotBlank() }
            .take(20)
            .toList()
        if (sampleLines.isEmpty()) return ','

        var bestChar = ','
        var bestScore = -1
        for (delim in candidates) {
            val counts = sampleLines.map { line -> countUnquotedDelimiter(line, delim) }
            val nonZero = counts.count { it > 0 }
            if (nonZero == 0) continue
            val avg = counts.sum() / sampleLines.size.coerceAtLeast(1)
            val consistent = counts.count { it == counts.first() && it > 0 }
            val score = nonZero * 10 + consistent * 8 + avg
            if (score > bestScore) {
                bestScore = score
                bestChar = delim
            }
        }
        return bestChar
    }

    private fun countUnquotedDelimiter(line: String, delim: Char): Int {
        var inQuotes = false
        var count = 0
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    i += 2
                    continue
                }
                inQuotes = !inQuotes
            } else if (ch == delim && !inQuotes) {
                count++
            }
            i++
        }
        return count
    }

    private fun parseCsvRows(text: String, delimiter: Char): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0

        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> {
                        if (field.isEmpty()) {
                            inQuotes = true
                        } else {
                            field.append(ch)
                        }
                    }
                    delimiter -> {
                        row.add(field.toString())
                        field.clear()
                    }
                    '\n' -> {
                        row.add(field.toString())
                        field.clear()
                        rows.add(row)
                        row = mutableListOf()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            rows.add(row)
        }
        return rows
    }

    // --- DOCX ---

    private fun extractDocx(bytes: ByteArray): String {
        val docBytes = readZipEntryIgnoreCase(bytes, "word/document.xml") ?: return ""
        val sb = StringBuilder()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(docBytes), "UTF-8")

        var inRow = false
        var inCell = false
        var textDepth = 0
        val rowCells = mutableListOf<String>()
        val currentCellText = StringBuilder()
        val currentParagraph = StringBuilder()
        var isHeading = false
        var isListItem = false
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "tr" -> {
                            inRow = true
                            rowCells.clear()
                        }
                        "tc" -> {
                            inCell = true
                            currentCellText.clear()
                        }
                        "p" -> {
                            currentParagraph.clear()
                            isHeading = false
                            isListItem = false
                        }
                        "pStyle" -> {
                            val styleVal = attrLocal(parser, "val").orEmpty()
                            if (styleVal.contains("Heading", ignoreCase = true) ||
                                styleVal.contains("Title", ignoreCase = true) ||
                                styleVal.contains("Заголовок", ignoreCase = true)
                            ) {
                                isHeading = true
                            }
                        }
                        "numPr" -> isListItem = true
                        "t" -> textDepth++
                        "tab" -> currentParagraph.append('\t')
                        "br", "cr" -> currentParagraph.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (textDepth > 0) {
                        currentParagraph.append(parser.text.orEmpty())
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "t" -> if (textDepth > 0) textDepth--
                        "p" -> {
                            val paraText = currentParagraph.toString().trim()
                            if (paraText.isNotEmpty()) {
                                val formatted = when {
                                    isHeading && !inRow -> "## $paraText"
                                    isListItem && !inRow -> "- $paraText"
                                    else -> paraText
                                }
                                if (inRow && inCell) {
                                    if (currentCellText.isNotEmpty()) currentCellText.append(' ')
                                    currentCellText.append(formatted)
                                } else if (inRow) {
                                    rowCells.add(formatted)
                                } else {
                                    sb.appendLine(formatted)
                                }
                            }
                            currentParagraph.clear()
                        }
                        "tc" -> {
                            if (inRow) {
                                rowCells.add(currentCellText.toString().trim())
                            }
                            currentCellText.clear()
                            inCell = false
                        }
                        "tr" -> {
                            val cleanedCells = rowCells
                                .map { it.trim() }
                                .dropLastWhile { it.isEmpty() }
                            if (cleanedCells.any { it.isNotEmpty() }) {
                                sb.appendLine(cleanedCells.joinToString(" | ") { it.ifEmpty { "-" } })
                            }
                            inRow = false
                            inCell = false
                            rowCells.clear()
                        }
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString()
    }

    // --- ODT ---

    private fun extractOdt(bytes: ByteArray): String {
        val contentBytes = readZipEntryIgnoreCase(bytes, "content.xml") ?: return ""
        val sb = StringBuilder()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(contentBytes), "UTF-8")

        var paragraphDepth = 0
        var textCaptureDepth = 0
        var isHeading = false
        var listItemDepth = 0
        var inTableRow = false
        var inTableCell = false
        var cellRepeatCount = 1
        val currentParagraph = StringBuilder()
        val currentCellText = StringBuilder()
        val rowCells = mutableListOf<String>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "table-row" -> {
                            inTableRow = true
                            rowCells.clear()
                        }
                        "table-cell" -> {
                            inTableCell = true
                            currentCellText.clear()
                            cellRepeatCount = (attrLocal(parser, "number-columns-repeated")?.toIntOrNull() ?: 1)
                                .coerceIn(1, 16)
                        }
                        "list-item" -> listItemDepth++
                        "h" -> {
                            paragraphDepth++
                            textCaptureDepth++
                            if (paragraphDepth == 1) {
                                isHeading = true
                                currentParagraph.clear()
                            } else {
                                currentParagraph.append(' ')
                            }
                        }
                        "p" -> {
                            paragraphDepth++
                            textCaptureDepth++
                            if (paragraphDepth == 1) {
                                isHeading = false
                                currentParagraph.clear()
                            } else {
                                currentParagraph.append(' ')
                            }
                        }
                        "span", "a" -> if (paragraphDepth > 0) textCaptureDepth++
                        "s" -> {
                            if (paragraphDepth > 0) {
                                val count = attrLocal(parser, "c")?.toIntOrNull() ?: 1
                                repeat(count.coerceIn(1, 16)) { currentParagraph.append(' ') }
                            }
                        }
                        "tab" -> if (paragraphDepth > 0) currentParagraph.append('\t')
                        "line-break" -> if (paragraphDepth > 0) currentParagraph.append('\n')
                    }
                }
                XmlPullParser.TEXT -> {
                    if (paragraphDepth > 0 && textCaptureDepth > 0) {
                        currentParagraph.append(parser.text.orEmpty())
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "list-item" -> if (listItemDepth > 0) listItemDepth--
                        "span", "a" -> if (textCaptureDepth > 0 && paragraphDepth > 0) textCaptureDepth--
                        "p", "h" -> {
                            if (textCaptureDepth > 0) textCaptureDepth--
                            if (paragraphDepth > 0) paragraphDepth--
                            if (paragraphDepth == 0) {
                                val para = currentParagraph.toString().trim()
                                if (para.isNotEmpty()) {
                                    val formatted = when {
                                        isHeading && !inTableRow -> "## $para"
                                        listItemDepth > 0 && !inTableRow -> "- $para"
                                        else -> para
                                    }
                                    if (inTableRow && inTableCell) {
                                        if (currentCellText.isNotEmpty()) currentCellText.append(' ')
                                        currentCellText.append(formatted)
                                    } else if (inTableRow) {
                                        rowCells.add(formatted)
                                    } else {
                                        sb.appendLine(formatted)
                                    }
                                }
                                currentParagraph.clear()
                                isHeading = false
                            }
                        }
                        "table-cell" -> {
                            if (inTableRow) {
                                val cellValue = currentCellText.toString().trim()
                                if (cellValue.isNotEmpty()) {
                                    repeat(cellRepeatCount.coerceAtMost(8)) { rowCells.add(cellValue) }
                                } else {
                                    repeat(cellRepeatCount.coerceAtMost(4)) { rowCells.add("") }
                                }
                            }
                            currentCellText.clear()
                            inTableCell = false
                            cellRepeatCount = 1
                        }
                        "table-row" -> {
                            val cleaned = rowCells.map { it.trim() }.dropLastWhile { it.isEmpty() }
                            if (cleaned.any { it.isNotEmpty() }) {
                                sb.appendLine(cleaned.joinToString(" | ") { it.ifEmpty { "-" } })
                            }
                            inTableRow = false
                            inTableCell = false
                            rowCells.clear()
                        }
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString()
    }

    // --- XLSX ---

    private data class XlsxSheetRef(val name: String, val relId: String?)

    private fun extractXlsx(bytes: ByteArray): String {
        val entries = readNeededZipEntries(bytes) { lowerPath ->
            lowerPath == "xl/workbook.xml" ||
                lowerPath == "xl/_rels/workbook.xml.rels" ||
                lowerPath == "xl/sharedstrings.xml" ||
                (lowerPath.startsWith("xl/worksheets/") && lowerPath.endsWith(".xml"))
        }

        val sharedStrings = entries["xl/sharedstrings.xml"]?.let { parseXlsxSharedStrings(it) } ?: emptyList()
        val sheetRefs = entries["xl/workbook.xml"]?.let { parseXlsxSheetRefs(it) } ?: emptyList()
        val relTargets = entries["xl/_rels/workbook.xml.rels"]?.let { parseXlsxWorkbookRels(it) } ?: emptyMap()

        val orderedSheets = mutableListOf<Pair<String, ByteArray>>()
        if (sheetRefs.isNotEmpty() && relTargets.isNotEmpty()) {
            val usedPaths = mutableSetOf<String>()
            sheetRefs.forEachIndexed { idx, ref ->
                val target = ref.relId?.let { relTargets[it] } ?: return@forEachIndexed
                val normalized = resolveXlsxRelPath(target).lowercase(Locale.ROOT)
                val xmlBytes = entries[normalized]
                if (xmlBytes != null && usedPaths.add(normalized)) {
                    val title = ref.name.ifBlank { "Лист ${idx + 1}" }
                    orderedSheets.add(title to xmlBytes)
                }
            }
        }

        if (orderedSheets.isEmpty()) {
            val fallbackEntries = entries.entries
                .filter { (name, _) -> name.startsWith("xl/worksheets/") && name.endsWith(".xml") }
                .sortedBy { (name, _) ->
                    val stem = name.substringAfterLast('/').removeSuffix(".xml").lowercase(Locale.ROOT)
                    if (stem.startsWith("sheet")) {
                        stem.removePrefix("sheet").toIntOrNull() ?: Int.MAX_VALUE
                    } else {
                        Int.MAX_VALUE
                    }
                }
            fallbackEntries.forEachIndexed { idx, (_, xmlBytes) ->
                val title = sheetRefs.getOrNull(idx)?.name?.takeIf { it.isNotBlank() } ?: "Лист ${idx + 1}"
                orderedSheets.add(title to xmlBytes)
            }
        }

        if (orderedSheets.isEmpty()) return ""

        val sb = StringBuilder()
        orderedSheets.forEachIndexed { idx, (title, xmlBytes) ->
            val sheetText = runCatching { parseXlsxSheet(xmlBytes, sharedStrings) }.getOrDefault("")
            if (sheetText.isNotBlank()) {
                if (orderedSheets.size > 1 || sheetRefs.isNotEmpty()) {
                    sb.appendLine("[${title.ifBlank { "Лист ${idx + 1}" }}]")
                }
                sb.appendLine(sheetText)
            }
        }
        return sb.toString()
    }

    private fun resolveXlsxRelPath(target: String): String {
        val clean = target.replace('\\', '/').trim()
        return when {
            clean.startsWith("/") -> clean.trimStart('/')
            clean.startsWith("xl/", ignoreCase = true) -> clean
            else -> "xl/${clean.trimStart('.', '/')}"
        }
    }

    private fun parseXlsxSheetRefs(xmlBytes: ByteArray): List<XlsxSheetRef> {
        val refs = mutableListOf<XlsxSheetRef>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localTag(parser.name) == "sheet") {
                    val name = attrLocal(parser, "name").orEmpty()
                    val relId = attrLocal(parser, "id")
                    refs.add(XlsxSheetRef(name = name, relId = relId))
                }
                event = parser.next()
            }
        }
        return refs
    }

    private fun parseXlsxWorkbookRels(xmlBytes: ByteArray): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && localTag(parser.name) == "Relationship") {
                    val id = attrLocal(parser, "Id")
                    val target = attrLocal(parser, "Target")
                    if (!id.isNullOrBlank() && !target.isNullOrBlank()) {
                        map[id] = target
                    }
                }
                event = parser.next()
            }
        }
        return map
    }

    private fun parseXlsxSharedStrings(xmlBytes: ByteArray): List<String> {
        val list = mutableListOf<String>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")

            var inSi = false
            var inPhonetic = false
            var inText = false
            val current = StringBuilder()
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (localTag(parser.name)) {
                            "si" -> {
                                inSi = true
                                inPhonetic = false
                                inText = false
                                current.clear()
                            }
                            "rPh" -> if (inSi) inPhonetic = true
                            "t" -> if (inSi && !inPhonetic) inText = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inSi && !inPhonetic && inText) {
                            current.append(parser.text.orEmpty())
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (localTag(parser.name)) {
                            "t" -> inText = false
                            "rPh" -> inPhonetic = false
                            "si" -> {
                                if (inSi) {
                                    list.add(current.toString())
                                    inSi = false
                                    inPhonetic = false
                                    inText = false
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return list
    }

    private fun parseXlsxSheet(xmlBytes: ByteArray, sharedStrings: List<String>): String {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(ByteArrayInputStream(xmlBytes), "UTF-8")

        val out = StringBuilder()
        val rowCells = sortedMapOf<Int, String>()
        var nextAutoCol = 0
        var currentCellCol = 0
        var cellType = ""
        val cellValue = StringBuilder()
        val inlineValue = StringBuilder()
        var inValue = false
        var inInline = false
        var inInlineText = false
        var inPhonetic = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (localTag(parser.name)) {
                        "row" -> {
                            rowCells.clear()
                            nextAutoCol = 0
                        }
                        "c" -> {
                            cellType = attrLocal(parser, "t").orEmpty().lowercase(Locale.ROOT)
                            val ref = attrLocal(parser, "r")
                            currentCellCol = parseColumnIndexFromRef(ref) ?: nextAutoCol
                            nextAutoCol = currentCellCol + 1
                            cellValue.clear()
                            inlineValue.clear()
                            inValue = false
                            inInline = false
                            inInlineText = false
                            inPhonetic = false
                        }
                        "v" -> inValue = true
                        "is" -> inInline = true
                        "rPh" -> if (inInline) inPhonetic = true
                        "t" -> if (inInline && !inPhonetic) inInlineText = true
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text.orEmpty()
                    if (inValue) {
                        cellValue.append(txt)
                    } else if (inInline && !inPhonetic && inInlineText) {
                        inlineValue.append(txt)
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (localTag(parser.name)) {
                        "v" -> inValue = false
                        "t" -> inInlineText = false
                        "rPh" -> inPhonetic = false
                        "is" -> inInline = false
                        "c" -> {
                            val raw = if (inlineValue.isNotEmpty() || cellType == "inlinestr") {
                                inlineValue.toString().trim()
                            } else {
                                cellValue.toString().trim()
                            }
                            val resolved = when (cellType) {
                                "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: raw
                                "b" -> when (raw) {
                                    "1" -> "TRUE"
                                    "0" -> "FALSE"
                                    else -> raw
                                }
                                else -> raw
                            }.replace('\n', ' ').trim()
                            if (resolved.isNotBlank()) {
                                rowCells[currentCellCol] = resolved
                            }
                            cellType = ""
                            inValue = false
                            inInline = false
                            inInlineText = false
                            inPhonetic = false
                        }
                        "row" -> {
                            if (rowCells.isNotEmpty()) {
                                val minCol = rowCells.firstKey()
                                val maxCol = rowCells.lastKey().coerceAtMost(minCol + MAX_XLSX_COL_SPAN)
                                val cells = mutableListOf<String>()
                                var emptyStreak = 0
                                for (c in minCol..maxCol) {
                                    val v = rowCells[c]
                                    if (!v.isNullOrBlank()) {
                                        if (emptyStreak == 1) cells.add("-")
                                        emptyStreak = 0
                                        cells.add(v)
                                    } else {
                                        emptyStreak++
                                    }
                                }
                                val line = cells.joinToString(" | ").trim()
                                if (line.isNotBlank()) out.appendLine(line)
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun parseColumnIndexFromRef(ref: String?): Int? {
        if (ref.isNullOrBlank()) return null
        var col = 0
        var hasLetter = false
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                hasLetter = true
                col = col * 26 + (ch - 'A' + 1)
                if (col > 16_384) return null
            } else if (ch in 'a'..'z') {
                hasLetter = true
                col = col * 26 + (ch - 'a' + 1)
                if (col > 16_384) return null
            } else break
        }
        return if (hasLetter) col - 1 else null
    }

    // --- DOC ---

    private fun extractDocWithMeta(bytes: ByteArray): Pair<String, Boolean> {
        val head = String(bytes, 0, min(bytes.size, 256), Charsets.ISO_8859_1)
        if (head.trimStart().startsWith("{\\rtf", ignoreCase = true)) {
            return stripRtf(bytes) to false
        }
        if (head.contains("<html", ignoreCase = true) || head.contains("<table", ignoreCase = true)) {
            return extractHtmlTableOrText(extractTxt(bytes)) to false
        }
        if (head.contains("<?xml", ignoreCase = true)) {
            return stripHtmlTags(extractTxt(bytes)) to false
        }

        val streams = readOle2Streams(bytes) ?: return extractReadableTextFallback(bytes) to true
        val wordStream = findStreamIgnoreCase(streams, "WordDocument")
            ?: return extractReadableTextFallback(bytes) to true
        if (wordStream.size < 0x1B0) return extractReadableTextFallback(wordStream) to true

        val fib = ByteBuffer.wrap(wordStream).order(ByteOrder.LITTLE_ENDIAN)
        val flags = fib.getShort(0x0A).toInt() and 0xFFFF
        val tableStreamName = if ((flags and 0x0200) != 0) "1Table" else "0Table"
        val tableStream = findStreamIgnoreCase(streams, tableStreamName)

        if (tableStream != null && wordStream.size >= 0x1AA) {
            val fcClx = fib.getInt(0x1A2).toLong() and 0xFFFFFFFFL
            val lcbClx = fib.getInt(0x1A6).toLong() and 0xFFFFFFFFL
            if (lcbClx > 0L && fcClx + lcbClx <= tableStream.size.toLong()) {
                val parsed = parseWordPieceTable(wordStream, tableStream, fcClx.toInt(), lcbClx.toInt())
                if (parsed.isNotBlank()) return parsed to true
            }
        }

        return extractReadableTextFallback(wordStream) to true
    }

    private fun parseWordPieceTable(
        wordStream: ByteArray,
        tableStream: ByteArray,
        fcClx: Int,
        lcbClx: Int
    ): String {
        var pos = fcClx
        val end = fcClx + lcbClx
        while (pos < end) {
            val tag = tableStream[pos].toInt() and 0xFF
            if (tag == 0x01) {
                if (pos + 3 > end) break
                val cbGrpprl = ((tableStream[pos + 1].toInt() and 0xFF) or
                    ((tableStream[pos + 2].toInt() and 0xFF) shl 8))
                pos += 3 + cbGrpprl
            } else if (tag == 0x02) {
                if (pos + 5 > end) break
                val pcdtBuf = ByteBuffer.wrap(tableStream, pos + 1, 4).order(ByteOrder.LITTLE_ENDIAN)
                val lcb = pcdtBuf.int
                val pcdtStart = pos + 5
                if (lcb < 4 || pcdtStart.toLong() + lcb.toLong() > end.toLong()) break

                val nPieces = (lcb - 4) / 12
                if (nPieces <= 0) break

                val dataBuf = ByteBuffer.wrap(tableStream, pcdtStart, lcb).order(ByteOrder.LITTLE_ENDIAN)
                val cps = IntArray(nPieces + 1) { dataBuf.int }

                val sb = StringBuilder()
                for (i in 0 until nPieces) {
                    dataBuf.short // skip info
                    val rawFc = dataBuf.int
                    dataBuf.short // skip prm

                    val charCount = (cps[i + 1] - cps[i]).coerceAtLeast(0)
                    if (charCount == 0) continue
                    val isAnsi = (rawFc and 0x40000000) != 0
                    val offsetLong = if (isAnsi) {
                        ((rawFc and 0x3FFFFFFF).toLong() / 2L)
                    } else {
                        (rawFc and 0x3FFFFFFF).toLong()
                    }
                    val byteLenLong = if (isAnsi) charCount.toLong() else charCount.toLong() * 2L
                    if (offsetLong < 0L || offsetLong + byteLenLong > wordStream.size.toLong()) continue

                    val offset = offsetLong.toInt()
                    val byteLen = byteLenLong.toInt()
                    val chunk = if (isAnsi) {
                        String(wordStream, offset, byteLen, CP1251)
                    } else {
                        String(wordStream, offset, byteLen, Charsets.UTF_16LE)
                    }
                    sb.append(chunk)
                }
                return cleanWordControlChars(sb.toString())
            } else {
                break
            }
        }
        return ""
    }

    // --- XLS (BIFF8/BIFF5, SpreadsheetML 2003, HTML table, CSV fallback) ---

    private fun extractXlsWithMeta(bytes: ByteArray): Pair<String, Boolean> {
        val head = String(bytes, 0, min(bytes.size, 256), Charsets.ISO_8859_1)
        if (head.contains("<Workbook", ignoreCase = true) ||
            head.contains(":Workbook", ignoreCase = true) ||
            head.contains("<Worksheet", ignoreCase = true)
        ) {
            val xmlTable = extractSpreadsheetXml(bytes)
            if (xmlTable.isNotBlank()) return xmlTable to false
            return stripHtmlTags(extractTxt(bytes)) to false
        }
        if (head.contains("<html", ignoreCase = true) ||
            head.contains("<table", ignoreCase = true) ||
            head.contains("<tr", ignoreCase = true)
        ) {
            return extractHtmlTableOrText(extractTxt(bytes)) to false
        }

        val streams = readOle2Streams(bytes)
        if (streams == null) {
            // Иногда .xls фактически является текстовым TSV/CSV файлом (1C, выгрузки банков и т.д.)
            val looksText = bytes.take(min(bytes.size, 512)).none { it.toInt() == 0 }
            if (looksText) {
                val asCsv = extractCsv(bytes)
                if (asCsv.isNotBlank()) return asCsv to false
            }
            return extractReadableTextFallback(bytes) to true
        }

        val workbook = findStreamIgnoreCase(streams, "Workbook")
            ?: findStreamIgnoreCase(streams, "Book")
            ?: return extractReadableTextFallback(bytes) to true
        return parseBiff8Workbook(workbook) to true
    }

    private fun extractSpreadsheetXml(bytes: ByteArray): String {
        return runCatching {
            val text = extractTxt(bytes)
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)), "UTF-8")

            val out = StringBuilder()
            val sheetRows = mutableListOf<String>()
            var currentSheetName = ""
            val rowCells = sortedMapOf<Int, String>()
            var nextCol = 0
            var currentCol = 0
            var inData = false
            val cellBuf = StringBuilder()

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        when (localTag(parser.name)) {
                            "Worksheet" -> {
                                currentSheetName = attrLocal(parser, "Name").orEmpty()
                                sheetRows.clear()
                            }
                            "Row" -> {
                                rowCells.clear()
                                nextCol = 0
                            }
                            "Cell" -> {
                                val indexAttr = attrLocal(parser, "Index")?.toIntOrNull()
                                currentCol = if (indexAttr != null && indexAttr > 0) indexAttr - 1 else nextCol
                                nextCol = currentCol + 1
                                cellBuf.clear()
                            }
                            "Data" -> inData = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inData) cellBuf.append(parser.text.orEmpty())
                    }
                    XmlPullParser.END_TAG -> {
                        when (localTag(parser.name)) {
                            "Data" -> inData = false
                            "Cell" -> {
                                val v = cellBuf.toString().replace('\n', ' ').trim()
                                if (v.isNotBlank()) rowCells[currentCol] = v
                            }
                            "Row" -> {
                                if (rowCells.isNotEmpty()) {
                                    val minCol = rowCells.firstKey()
                                    val maxCol = rowCells.lastKey().coerceAtMost(minCol + MAX_XLSX_COL_SPAN)
                                    val parts = (minCol..maxCol).map { rowCells[it].orEmpty().ifEmpty { "-" } }
                                        .dropLastWhile { it == "-" }
                                    val line = parts.joinToString(" | ").trim()
                                    if (line.isNotBlank()) sheetRows.add(line)
                                }
                            }
                            "Worksheet" -> {
                                if (sheetRows.isNotEmpty()) {
                                    if (currentSheetName.isNotBlank()) out.appendLine("[$currentSheetName]")
                                    sheetRows.forEach { out.appendLine(it) }
                                }
                            }
                        }
                    }
                }
                event = parser.next()
            }
            out.toString()
        }.getOrDefault("")
    }

    private fun extractHtmlTableOrText(html: String): String {
        val cleaned = html
            .replace(Regex("""(?is)<(script|style).*?</\1>"""), " ")
        val rowRegex = Regex("""(?is)<tr[^>]*>(.*?)</tr>""")
        val cellRegex = Regex("""(?is)<t[dh][^>]*>(.*?)</t[dh]>""")
        val matches = rowRegex.findAll(cleaned).toList()
        if (matches.isEmpty()) return stripHtmlTags(cleaned)

        val sb = StringBuilder()
        matches.forEach { rowMatch ->
            val cells = cellRegex.findAll(rowMatch.groupValues[1])
                .map { stripHtmlTags(it.groupValues[1]).replace('\n', ' ').replace(Regex("""\s+"""), " ").trim() }
                .toList()
                .dropLastWhile { it.isEmpty() }
            if (cells.any { it.isNotEmpty() }) {
                sb.appendLine(cells.joinToString(" | ") { it.ifEmpty { "-" } })
            }
        }
        return sb.toString().ifBlank { stripHtmlTags(cleaned) }
    }

    private fun parseBiff8Workbook(data: ByteArray): String {
        val sst = mutableListOf<String>()
        val sheetNames = mutableListOf<String>()
        val sheets = mutableListOf<MutableMap<Int, MutableMap<Int, String>>>()
        var currentSheetIdx = -1
        var bofDepth = 0
        var lastFormulaPos: Pair<Int, Int>? = null

        var pos = 0
        while (pos + 4 <= data.size) {
            val recId = (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
            val recLen = (data[pos + 2].toInt() and 0xFF) or ((data[pos + 3].toInt() and 0xFF) shl 8)
            val payloadStart = pos + 4
            if (payloadStart.toLong() + recLen.toLong() > data.size.toLong()) break

            when (recId) {
                0x0809 -> { // BOF
                    if (bofDepth == 0 && recLen >= 4) {
                        val subType = (data[payloadStart + 2].toInt() and 0xFF) or
                            ((data[payloadStart + 3].toInt() and 0xFF) shl 8)
                        if (subType == 0x0010) {
                            sheets.add(sortedMapOf())
                            currentSheetIdx = sheets.lastIndex
                            lastFormulaPos = null
                        }
                    }
                    bofDepth++
                }
                0x000A -> { // EOF
                    if (bofDepth > 0) bofDepth--
                    lastFormulaPos = null
                }
                0x0085 -> { // BOUNDSHEET
                    if (recLen >= 8) {
                        val cch = data[payloadStart + 6].toInt() and 0xFF
                        val flags = data[payloadStart + 7].toInt() and 0xFF
                        val isUtf16 = (flags and 0x01) != 0
                        val strBytes = if (isUtf16) cch * 2 else cch
                        if (8 + strBytes <= recLen) {
                            val name = if (isUtf16) {
                                String(data, payloadStart + 8, strBytes, Charsets.UTF_16LE)
                            } else {
                                String(data, payloadStart + 8, strBytes, CP1251)
                            }
                            sheetNames.add(name)
                        }
                    }
                }
                0x00FC -> { // SST (+ adjacent CONTINUE records 0x003C)
                    val (chunks, nextPos) = collectRecordWithContinues(data, payloadStart, recLen)
                    parseBiff8Sst(chunks, sst)
                    pos = nextPos
                    continue
                }
                0x00FD -> { // LABELSST
                    if (currentSheetIdx >= 0 && recLen >= 10) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val idx = buf.int
                        val str = sst.getOrNull(idx).orEmpty()
                        if (str.isNotBlank()) {
                            sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = str
                        }
                    }
                    lastFormulaPos = null
                }
                0x0204 -> { // LABEL (BIFF8 with flag or BIFF5 without flag)
                    if (currentSheetIdx >= 0 && recLen >= 8) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val cch = buf.short.toInt() and 0xFFFF
                        val str = when {
                            recLen >= 9 -> {
                                val flags = buf.get().toInt() and 0xFF
                                val isUtf16 = (flags and 0x01) != 0
                                val bytesLen = if (isUtf16) cch * 2 else cch
                                if (9 + bytesLen <= recLen) {
                                    if (isUtf16) {
                                        String(data, payloadStart + 9, bytesLen, Charsets.UTF_16LE)
                                    } else {
                                        String(data, payloadStart + 9, bytesLen, CP1251)
                                    }
                                } else if (8 + cch == recLen) {
                                    String(data, payloadStart + 8, cch, CP1251)
                                } else ""
                            }
                            8 + cch <= recLen -> String(data, payloadStart + 8, cch, CP1251)
                            else -> ""
                        }
                        if (str.isNotBlank()) {
                            sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = str
                        }
                    }
                    lastFormulaPos = null
                }
                0x00D6 -> { // RSTRING
                    if (currentSheetIdx >= 0 && recLen >= 9) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val cch = buf.short.toInt() and 0xFFFF
                        val flags = buf.get().toInt() and 0xFF
                        val isUtf16 = (flags and 0x01) != 0
                        val bytesLen = if (isUtf16) cch * 2 else cch
                        if (9 + bytesLen <= recLen) {
                            val str = if (isUtf16) {
                                String(data, payloadStart + 9, bytesLen, Charsets.UTF_16LE)
                            } else {
                                String(data, payloadStart + 9, bytesLen, CP1251)
                            }
                            if (str.isNotBlank()) {
                                sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = str
                            }
                        }
                    }
                    lastFormulaPos = null
                }
                0x0203 -> { // NUMBER
                    if (currentSheetIdx >= 0 && recLen >= 14) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val num = buf.double
                        sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = formatExcelNumber(num)
                    }
                    lastFormulaPos = null
                }
                0x027E -> { // RK
                    if (currentSheetIdx >= 0 && recLen >= 10) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val rk = buf.int
                        sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = formatExcelNumber(decodeRk(rk))
                    }
                    lastFormulaPos = null
                }
                0x00BD -> { // MULRK
                    if (currentSheetIdx >= 0 && recLen >= 10) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val firstCol = buf.short.toInt() and 0xFFFF
                        val count = (recLen - 6) / 6
                        val rowMap = sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }
                        for (c in 0 until count) {
                            if (buf.remaining() < 6) break
                            buf.short // xf
                            val rk = buf.int
                            rowMap[firstCol + c] = formatExcelNumber(decodeRk(rk))
                        }
                    }
                    lastFormulaPos = null
                }
                0x0006 -> { // FORMULA
                    if (currentSheetIdx >= 0 && recLen >= 14) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val b0 = data[payloadStart + 6].toInt() and 0xFF
                        val b2 = data[payloadStart + 8].toInt() and 0xFF
                        val marker = (data[payloadStart + 12].toInt() and 0xFF) or
                            ((data[payloadStart + 13].toInt() and 0xFF) shl 8)
                        if (marker == 0xFFFF) {
                            when (b0) {
                                0x00 -> lastFormulaPos = row to col // результат в следующей записи STRING (0x0207)
                                0x01 -> {
                                    sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] =
                                        if (b2 != 0) "TRUE" else "FALSE"
                                    lastFormulaPos = null
                                }
                                else -> lastFormulaPos = null
                            }
                        } else {
                            val num = buf.double
                            if (!num.isNaN() && num.isFinite()) {
                                sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] = formatExcelNumber(num)
                            }
                            lastFormulaPos = null
                        }
                    }
                }
                0x0207 -> { // STRING (cached string result of preceding FORMULA)
                    val target = lastFormulaPos
                    if (currentSheetIdx >= 0 && target != null) {
                        val (chunks, nextPos) = collectRecordWithContinues(data, payloadStart, recLen)
                        val str = parseBiff8SingleString(chunks)
                        if (str.isNotBlank()) {
                            sheets[currentSheetIdx].getOrPut(target.first) { sortedMapOf() }[target.second] = str
                        }
                        lastFormulaPos = null
                        pos = nextPos
                        continue
                    }
                    lastFormulaPos = null
                }
                0x0205 -> { // BOOLERR
                    if (currentSheetIdx >= 0 && recLen >= 8) {
                        val buf = ByteBuffer.wrap(data, payloadStart, recLen).order(ByteOrder.LITTLE_ENDIAN)
                        val row = buf.short.toInt() and 0xFFFF
                        val col = buf.short.toInt() and 0xFFFF
                        buf.short // xf
                        val value = buf.get().toInt() and 0xFF
                        val isError = buf.get().toInt() and 0xFF
                        if (isError == 0) {
                            sheets[currentSheetIdx].getOrPut(row) { sortedMapOf() }[col] =
                                if (value != 0) "TRUE" else "FALSE"
                        }
                    }
                    lastFormulaPos = null
                }
                0x0201 -> { // BLANK — сохраняем lastFormulaPos = null
                    lastFormulaPos = null
                }
            }
            pos = payloadStart + recLen
        }

        if (sheets.isEmpty()) return extractReadableTextFallback(data)

        val sb = StringBuilder()
        sheets.forEachIndexed { idx, rows ->
            if (rows.isEmpty()) return@forEachIndexed
            val title = sheetNames.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "Лист ${idx + 1}"
            if (sheets.size > 1) sb.appendLine("[$title]")
            rows.values.forEach { cols ->
                val line = cols.values.filter { it.isNotBlank() }.joinToString(" | ")
                if (line.isNotBlank()) sb.appendLine(line)
            }
        }
        return sb.toString()
    }

    private fun collectRecordWithContinues(
        data: ByteArray,
        payloadStart: Int,
        recLen: Int
    ): Pair<List<ByteArray>, Int> {
        val chunks = mutableListOf(data.copyOfRange(payloadStart, payloadStart + recLen))
        var totalBytes = recLen.toLong()
        var scan = payloadStart + recLen
        while (scan + 4 <= data.size && totalBytes < MAX_OLE2_STREAM_BYTES.toLong()) {
            val nextId = (data[scan].toInt() and 0xFF) or ((data[scan + 1].toInt() and 0xFF) shl 8)
            val nextLen = (data[scan + 2].toInt() and 0xFF) or ((data[scan + 3].toInt() and 0xFF) shl 8)
            if (nextId != 0x003C || scan.toLong() + 4L + nextLen.toLong() > data.size.toLong()) break
            if (totalBytes + nextLen.toLong() > MAX_OLE2_STREAM_BYTES.toLong()) break
            chunks.add(data.copyOfRange(scan + 4, scan + 4 + nextLen))
            totalBytes += nextLen.toLong()
            scan += 4 + nextLen
        }
        return chunks to scan
    }

    private class Biff8ContinueReader(
        private val chunks: List<ByteArray>,
        startOffset: Int
    ) {
        private var chunkIdx = 0
        private var offset = startOffset

        fun hasMore(): Boolean {
            advanceEmptyChunks()
            return chunkIdx < chunks.size
        }

        private fun advanceEmptyChunks() {
            while (chunkIdx < chunks.size && offset >= chunks[chunkIdx].size) {
                chunkIdx++
                offset = 0
            }
        }

        fun readByte(): Int? {
            advanceEmptyChunks()
            if (chunkIdx >= chunks.size) return null
            return chunks[chunkIdx][offset++].toInt() and 0xFF
        }

        fun readShort(): Int? {
            val lo = readByte() ?: return null
            val hi = readByte() ?: return null
            return lo or (hi shl 8)
        }

        fun readInt(): Int? {
            val b0 = readByte() ?: return null
            val b1 = readByte() ?: return null
            val b2 = readByte() ?: return null
            val b3 = readByte() ?: return null
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readStringBody(charCount: Int, initialUtf16: Boolean): String {
            val sb = StringBuilder(charCount)
            var charsLeft = charCount
            var isUtf16 = initialUtf16
            while (charsLeft > 0 && chunkIdx < chunks.size) {
                if (offset >= chunks[chunkIdx].size) {
                    chunkIdx++
                    if (chunkIdx >= chunks.size) break
                    if (chunks[chunkIdx].isEmpty()) {
                        offset = 0
                        continue
                    }
                    // В начале CONTINUE-блока стоит 1 байт флага кодировки продолжения строки
                    val contFlag = chunks[chunkIdx][0].toInt() and 0xFF
                    isUtf16 = (contFlag and 0x01) != 0
                    offset = 1
                }
                val availBytes = chunks[chunkIdx].size - offset
                val charSize = if (isUtf16) 2 else 1
                val takeChars = min(charsLeft, availBytes / charSize)
                if (takeChars <= 0) {
                    chunkIdx++
                    offset = 0
                    continue
                }
                val takeBytes = takeChars * charSize
                val segment = if (isUtf16) {
                    String(chunks[chunkIdx], offset, takeBytes, Charsets.UTF_16LE)
                } else {
                    String(chunks[chunkIdx], offset, takeBytes, CP1251)
                }
                sb.append(segment)
                offset += takeBytes
                charsLeft -= takeChars
            }
            return sb.toString()
        }

        fun skipBytes(count: Int) {
            var remaining = count
            while (remaining > 0 && chunkIdx < chunks.size) {
                advanceEmptyChunks()
                if (chunkIdx >= chunks.size) break
                val avail = chunks[chunkIdx].size - offset
                val take = min(avail, remaining)
                offset += take
                remaining -= take
            }
        }
    }

    private fun parseBiff8Sst(chunks: List<ByteArray>, out: MutableList<String>) {
        if (chunks.isEmpty() || chunks[0].size < 8) return
        val totalStrings = ByteBuffer.wrap(chunks[0], 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            .coerceIn(0, 50_000)

        val reader = Biff8ContinueReader(chunks, startOffset = 8)
        for (i in 0 until totalStrings) {
            if (!reader.hasMore()) break
            val cch = reader.readShort() ?: break
            val flags = reader.readByte() ?: break
            val isUtf16 = (flags and 0x01) != 0
            val hasExt = (flags and 0x04) != 0
            val hasRich = (flags and 0x08) != 0
            val richRuns = if (hasRich) (reader.readShort() ?: break) else 0
            val extBytes = if (hasExt) (reader.readInt() ?: break) else 0

            val value = reader.readStringBody(cch, isUtf16)
            if (richRuns > 0) reader.skipBytes(richRuns * 4)
            if (extBytes > 0) reader.skipBytes(extBytes)
            out.add(value)
        }
    }

    private fun parseBiff8SingleString(chunks: List<ByteArray>): String {
        if (chunks.isEmpty() || chunks[0].size < 3) return ""
        val reader = Biff8ContinueReader(chunks, startOffset = 0)
        val cch = reader.readShort() ?: return ""
        val flags = reader.readByte() ?: return ""
        val isUtf16 = (flags and 0x01) != 0
        val hasExt = (flags and 0x04) != 0
        val hasRich = (flags and 0x08) != 0
        if (hasRich) reader.readShort() ?: return ""
        if (hasExt) reader.readInt() ?: return ""
        return reader.readStringBody(cch, isUtf16)
    }

    private fun decodeRk(rk: Int): Double {
        val isInt = (rk and 0x02) != 0
        val div100 = (rk and 0x01) != 0
        val base = if (isInt) {
            (rk shr 2).toDouble()
        } else {
            val bits = (rk and -4).toLong() shl 32
            java.lang.Double.longBitsToDouble(bits)
        }
        return if (div100) base / 100.0 else base
    }

    private fun formatExcelNumber(value: Double): String {
        val asLong = value.toLong()
        return if (value == asLong.toDouble() && value >= Long.MIN_VALUE && value <= Long.MAX_VALUE) {
            asLong.toString()
        } else {
            value.toString()
        }
    }

    // --- OLE2 ---

    private fun findStreamIgnoreCase(streams: Map<String, ByteArray>, name: String): ByteArray? {
        streams[name]?.let { return it }
        return streams.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun readOle2Streams(bytes: ByteArray): Map<String, ByteArray>? {
        if (bytes.size < 512 || !isOle2Magic(bytes)) return null

        val hdr = ByteBuffer.wrap(bytes, 0, 512).order(ByteOrder.LITTLE_ENDIAN)
        val sectorShift = hdr.getShort(0x1E).toInt() and 0xFFFF
        val miniSectorShift = hdr.getShort(0x20).toInt() and 0xFFFF
        val sectorSize = 1 shl sectorShift.coerceIn(9, 12)
        val miniSectorSize = 1 shl miniSectorShift.coerceIn(6, 9)
        val firstDirSector = hdr.getInt(0x30)
        val miniCutoff = hdr.getInt(0x38).coerceAtLeast(0)
        val firstMiniFatSector = hdr.getInt(0x3C)
        val numDifat = hdr.getInt(0x48).coerceIn(0, 1024)
        val firstDifatSector = hdr.getInt(0x44)

        val sectorSizeL = sectorSize.toLong()
        val fileSizeL = bytes.size.toLong()

        val fatSectors = mutableListOf<Int>()
        for (i in 0 until 109) {
            val sec = hdr.getInt(0x4C + i * 4)
            if (sec >= 0) fatSectors.add(sec)
        }
        var difatSec = firstDifatSector
        var difatGuard = 0
        val visitedDifat = HashSet<Int>()
        val maxFatSectors = 2_048
        while (difatSec >= 0 && difatGuard++ < numDifat + 4 && visitedDifat.add(difatSec) && fatSectors.size < maxFatSectors) {
            val offL = (difatSec.toLong() + 1L) * sectorSizeL
            if (offL < 0L || offL + sectorSizeL > fileSizeL) break
            val buf = ByteBuffer.wrap(bytes, offL.toInt(), sectorSize).slice().order(ByteOrder.LITTLE_ENDIAN)
            val entriesPerSec = (sectorSize / 4) - 1
            for (i in 0 until entriesPerSec) {
                val sec = buf.getInt(i * 4)
                if (sec >= 0 && fatSectors.size < maxFatSectors) fatSectors.add(sec)
            }
            difatSec = buf.getInt(entriesPerSec * 4)
        }

        val entriesPerFat = sectorSize / 4
        val fat = IntArray(fatSectors.size * entriesPerFat)
        fatSectors.forEachIndexed { fIdx, sec ->
            val offL = (sec.toLong() + 1L) * sectorSizeL
            if (offL >= 0L && offL + sectorSizeL <= fileSizeL) {
                val buf = ByteBuffer.wrap(bytes, offL.toInt(), sectorSize).slice().order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until entriesPerFat) {
                    fat[fIdx * entriesPerFat + i] = buf.getInt(i * 4)
                }
            }
        }

        fun readSectorChain(startSector: Int, expectedSize: Int = MAX_OLE2_STREAM_BYTES): ByteArray {
            val cappedExpected = expectedSize.coerceIn(0, MAX_OLE2_STREAM_BYTES)
            val out = mutableListOf<ByteArray>()
            var sec = startSector
            var total = 0
            val visited = HashSet<Int>()
            while (sec >= 0 && visited.add(sec) && total < cappedExpected) {
                val offL = (sec.toLong() + 1L) * sectorSizeL
                if (offL < 0L || offL + sectorSizeL > fileSizeL) break
                val off = offL.toInt()
                out.add(bytes.copyOfRange(off, off + sectorSize))
                total += sectorSize
                sec = if (sec < fat.size) fat[sec] else -1
            }
            val combinedLen = min(total, cappedExpected)
            val combined = ByteArray(combinedLen)
            var cursor = 0
            for (block in out) {
                val copyLen = min(block.size, combinedLen - cursor)
                if (copyLen <= 0) break
                block.copyInto(combined, cursor, 0, copyLen)
                cursor += copyLen
            }
            return combined
        }

        val dirBytes = readSectorChain(firstDirSector)
        if (dirBytes.size < 128) return null

        val miniFatBytes = if (firstMiniFatSector >= 0) readSectorChain(firstMiniFatSector) else ByteArray(0)
        val miniFat = IntArray(miniFatBytes.size / 4)
        if (miniFat.isNotEmpty()) {
            val mb = ByteBuffer.wrap(miniFatBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in miniFat.indices) miniFat[i] = mb.getInt(i * 4)
        }

        var rootMiniStream = ByteArray(0)
        val dirEntries = mutableListOf<Triple<String, Int, Int>>()
        val entryCount = dirBytes.size / 128
        for (i in 0 until entryCount) {
            val off = i * 128
            val buf = ByteBuffer.wrap(dirBytes, off, 128).slice().order(ByteOrder.LITTLE_ENDIAN)
            val nameByteLen = (buf.getShort(0x40).toInt() and 0xFFFF).coerceIn(0, 64)
            val name = if (nameByteLen >= 2) {
                String(dirBytes, off, nameByteLen - 2, Charsets.UTF_16LE)
            } else ""
            val objType = dirBytes[off + 0x42].toInt() and 0xFF
            val startSec = buf.getInt(0x74)
            val size = buf.getInt(0x78)
            if (size <= 0 || size > MAX_OLE2_STREAM_BYTES) continue
            if (objType == 5 && startSec >= 0) {
                rootMiniStream = readSectorChain(startSec, size)
            } else if (objType == 2 && name.isNotEmpty()) {
                dirEntries.add(Triple(name, size, startSec))
            }
        }

        fun readMiniChain(startMiniSec: Int, size: Int): ByteArray {
            val safeSize = size.coerceIn(0, MAX_OLE2_STREAM_BYTES)
            val result = ByteArray(safeSize)
            var mSec = startMiniSec
            var written = 0
            val visited = HashSet<Int>()
            while (mSec >= 0 && written < safeSize && visited.add(mSec)) {
                val offL = mSec.toLong() * miniSectorSize.toLong()
                if (offL < 0L || offL + miniSectorSize.toLong() > rootMiniStream.size.toLong()) break
                val take = min(miniSectorSize, safeSize - written)
                rootMiniStream.copyInto(result, written, offL.toInt(), offL.toInt() + take)
                written += take
                mSec = if (mSec < miniFat.size) miniFat[mSec] else -1
            }
            return if (written < safeSize) result.copyOf(written) else result
        }

        val streams = LinkedHashMap<String, ByteArray>()
        dirEntries.forEach { (name, size, startSec) ->
            val data = if (size < miniCutoff && rootMiniStream.isNotEmpty()) {
                readMiniChain(startSec, size)
            } else {
                readSectorChain(startSec, size)
            }
            streams[name] = data
        }
        return streams
    }

    // --- Bounded ZIP Helpers ---

    private fun readZipEntryIgnoreCase(zipBytes: ByteArray, targetPath: String): ByteArray? {
        val targetLower = normalizeZipPath(targetPath).lowercase(Locale.ROOT)
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null && count++ < MAX_ZIP_ENTRIES) {
                if (!entry.isDirectory) {
                    val norm = normalizeZipPath(entry.name).lowercase(Locale.ROOT)
                    if (norm == targetLower) {
                        return readBytesBounded(zis, MAX_ZIP_ENTRY_BYTES)
                    }
                }
                entry = zis.nextEntry
            }
        }
        return null
    }

    private fun listZipEntryNames(zipBytes: ByteArray): List<String> {
        val names = mutableListOf<String>()
        runCatching {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                var count = 0
                while (entry != null && count++ < MAX_ZIP_ENTRIES) {
                    names.add(entry.name)
                    entry = zis.nextEntry
                }
            }
        }
        return names
    }

    private fun readNeededZipEntries(
        zipBytes: ByteArray,
        predicate: (lowerNormalizedPath: String) -> Boolean
    ): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        var totalRead = 0
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null && count++ < MAX_ZIP_ENTRIES && totalRead < MAX_ZIP_TOTAL_BYTES) {
                if (!entry.isDirectory) {
                    val normLower = normalizeZipPath(entry.name).lowercase(Locale.ROOT)
                    if (predicate(normLower)) {
                        val remaining = MAX_ZIP_TOTAL_BYTES - totalRead
                        val data = readBytesBounded(zis, min(MAX_ZIP_ENTRY_BYTES, remaining))
                        if (data != null) {
                            totalRead += data.size
                            map[normLower] = data
                        }
                    }
                }
                entry = zis.nextEntry
            }
        }
        return map
    }

    // --- RTF / HTML / Fallbacks ---

    private fun cleanWordControlChars(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                '\r', '\u000B', '\u0007' -> sb.append('\n')
                '\u0001', '\u0008', '\u0013', '\u0014', '\u0015' -> Unit
                else -> if (ch == '\n' || ch == '\t' || ch.code >= 0x20) sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Парсит RTF, корректно декодируя русские hex-последовательности `\'XX` (windows-1251)
     * и Unicode-эскейпы `\uN?`.
     */
    private fun stripRtf(bytes: ByteArray): String {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val out = StringBuilder(raw.length / 2)
        val hexBuf = ByteArrayOutputStream()
        var skipDepth = 0
        var groupDepth = 0
        var i = 0

        fun flushHex() {
            if (hexBuf.size() > 0) {
                out.append(String(hexBuf.toByteArray(), CP1251))
                hexBuf.reset()
            }
        }

        while (i < raw.length) {
            val ch = raw[i]
            when (ch) {
                '{' -> {
                    flushHex()
                    groupDepth++
                    if (raw.startsWith("{\\fonttbl", i) ||
                        raw.startsWith("{\\colortbl", i) ||
                        raw.startsWith("{\\stylesheet", i) ||
                        raw.startsWith("{\\info", i) ||
                        raw.startsWith("{\\*\\", i)
                    ) {
                        if (skipDepth == 0) skipDepth = groupDepth
                    }
                    i++
                }
                '}' -> {
                    flushHex()
                    if (skipDepth > 0 && groupDepth == skipDepth) {
                        skipDepth = 0
                    }
                    if (groupDepth > 0) groupDepth--
                    i++
                }
                '\\' -> {
                    if (i + 1 >= raw.length) break
                    val next = raw[i + 1]
                    if (next == '\'') {
                        if (skipDepth == 0 && i + 3 < raw.length) {
                            val byteVal = raw.substring(i + 2, i + 4).toIntOrNull(16)
                            if (byteVal != null) hexBuf.write(byteVal)
                        }
                        i += 4
                        continue
                    }
                    flushHex()
                    when (next) {
                        '\\', '{', '}' -> {
                            if (skipDepth == 0) out.append(next)
                            i += 2
                        }
                        '\n', '\r' -> {
                            if (skipDepth == 0) out.append('\n')
                            i += 2
                        }
                        '~' -> {
                            if (skipDepth == 0) out.append(' ')
                            i += 2
                        }
                        else -> {
                            var j = i + 1
                            while (j < raw.length && raw[j].isLetter()) j++
                            val word = raw.substring(i + 1, j)
                            var k = j
                            if (k < raw.length && (raw[k] == '-' || raw[k].isDigit())) {
                                k++
                                while (k < raw.length && raw[k].isDigit()) k++
                            }
                            val numStr = raw.substring(j, k)
                            if (k < raw.length && raw[k] == ' ') k++

                            if (skipDepth == 0) {
                                when (word) {
                                    "par", "line" -> out.append('\n')
                                    "tab" -> out.append('\t')
                                    "u" -> {
                                        val code = numStr.toIntOrNull()
                                        if (code != null) {
                                            val unicode = if (code < 0) code + 65536 else code
                                            if (unicode in 0..0xFFFF) {
                                                out.append(unicode.toChar())
                                            }
                                            // Пропускаем стандартный fallback-символ после \uN
                                            if (k < raw.length && raw[k] != '\\' && raw[k] != '{' && raw[k] != '}') {
                                                k++
                                            }
                                        }
                                    }
                                }
                            }
                            i = k
                        }
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (skipDepth == 0) {
                        if (ch.code >= 0x80) {
                            hexBuf.write(ch.code)
                        } else {
                            flushHex()
                            out.append(ch)
                        }
                    }
                    i++
                }
            }
        }
        flushHex()
        return out.toString()
    }

    private fun stripHtmlTags(html: String): String {
        return html
            .replace(Regex("""(?is)<(script|style).*?</\1>"""), " ")
            .replace(Regex("""(?i)<(br|p|tr|div|li|h[1-6])[^>]*>"""), "\n")
            .replace(Regex("""<[^>]+>"""), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
    }

    private fun extractReadableTextFallback(bytes: ByteArray): String {
        val slice = if (bytes.size > MAX_FALLBACK_SCAN_BYTES) {
            bytes.copyOf(MAX_FALLBACK_SCAN_BYTES)
        } else {
            bytes
        }
        val utf16Runs = Regex("""[\p{L}\p{N}\p{P}\p{Z}]{6,}""")
            .findAll(String(slice, Charsets.UTF_16LE))
            .map { it.value.trim() }
            .filter { it.length >= 6 }
            .toList()
        if (utf16Runs.sumOf { it.length } > 40) {
            return utf16Runs.joinToString("\n")
        }
        val cp1251Runs = Regex("""[A-Za-zА-Яа-яЁё0-9 ,.;:!?()\-"']{6,}""")
            .findAll(String(slice, CP1251))
            .map { it.value.trim() }
            .toList()
        return cp1251Runs.joinToString("\n")
    }

    private fun String.normalizeExtractedText(): String {
        return this.replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.trimEnd() }
            .joinToString("\n")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }
}
