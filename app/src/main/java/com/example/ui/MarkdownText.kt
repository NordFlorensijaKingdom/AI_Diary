package com.example.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.JetBrainsMonoFontFamily

private val TABLE_SEPARATOR_REGEX = Regex("""^\|[\s:|\-]+$""")
private val HEADING_REGEX = Regex("""^(#{1,4})\s+(.+)$""")
private val BULLET_REGEX = Regex("""^[-*•]\s+(.+)$""")
private val ORDERED_REGEX = Regex("""^(\d+)\.\s+(.+)$""")

private sealed class MdBlock {
    data class Heading(val level: Int, val text: String) : MdBlock()
    data class Paragraph(val text: String) : MdBlock()
    data class BulletItem(val text: String) : MdBlock()
    data class OrderedItem(val number: String, val text: String) : MdBlock()
    data class Quote(val text: String) : MdBlock()
    data class CodeBlock(val language: String, val code: String) : MdBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MdBlock()
    data object Divider : MdBlock()
}

@Composable
fun MarkdownText(
    markdown: String,
    textColor: Color,
    modifier: Modifier = Modifier
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val bodyStyle = MaterialTheme.typography.bodyLarge.copy(color = textColor)
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val linkColor = MaterialTheme.colorScheme.primary
    val uriHandler = LocalUriHandler.current
    val onOpenSafeLink: (String) -> Unit = remember(uriHandler) {
        { rawUrl ->
            val trimmed = rawUrl.trim()
            if (trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            ) {
                runCatching { uriHandler.openUri(trimmed) }
            }
        }
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        blocks.forEach { block ->
            when (block) {
                is MdBlock.Heading -> {
                    val headingStyle = when (block.level) {
                        1 -> MaterialTheme.typography.titleLarge
                        2 -> MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp)
                        else -> MaterialTheme.typography.titleMedium
                    }.copy(color = textColor, fontWeight = FontWeight.Bold)

                    val styled = remember(block.text, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(block.text, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Text(
                        text = styled,
                        style = headingStyle
                    )
                }

                is MdBlock.Paragraph -> {
                    val styled = remember(block.text, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(block.text, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Text(
                        text = styled,
                        style = bodyStyle
                    )
                }

                is MdBlock.BulletItem -> {
                    val styled = remember(block.text, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(block.text, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = "•",
                            style = bodyStyle.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier.padding(start = 4.dp, end = 8.dp)
                        )
                        Text(
                            text = styled,
                            style = bodyStyle,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                is MdBlock.OrderedItem -> {
                    val styled = remember(block.text, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(block.text, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = "${block.number}.",
                            style = bodyStyle.copy(fontWeight = FontWeight.SemiBold),
                            modifier = Modifier.padding(start = 2.dp, end = 8.dp)
                        )
                        Text(
                            text = styled,
                            style = bodyStyle,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                is MdBlock.Quote -> {
                    val styled = remember(block.text, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(block.text, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .clip(RoundedCornerShape(8.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f))
                            .padding(vertical = 6.dp, horizontal = 10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.secondary, RoundedCornerShape(2.dp))
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = styled,
                            style = bodyStyle.copy(
                                color = textColor.copy(alpha = 0.9f),
                                fontStyle = FontStyle.Italic
                            ),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                is MdBlock.CodeBlock -> {
                    MarkdownCodeBlock(
                        language = block.language,
                        code = block.code
                    )
                }

                is MdBlock.Table -> {
                    MarkdownTable(
                        headers = block.headers,
                        rows = block.rows,
                        textColor = textColor,
                        inlineCodeBg = inlineCodeBg,
                        linkColor = linkColor,
                        onOpenSafeLink = onOpenSafeLink
                    )
                }

                MdBlock.Divider -> {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun MarkdownCodeBlock(
    language: String,
    code: String
) {
    val clipboard = LocalClipboardManager.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                IconButton(
                    onClick = { clipboard.setText(AnnotatedString(code)) },
                    modifier = Modifier.testTag("copy_code_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.ContentCopy,
                        contentDescription = "Копировать код",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Text(
                text = code,
                style = TextStyle(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = MaterialTheme.colorScheme.onSurface
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp)
            )
        }
    }
}

@Composable
private fun MarkdownTable(
    headers: List<String>,
    rows: List<List<String>>,
    textColor: Color,
    inlineCodeBg: Color,
    linkColor: Color,
    onOpenSafeLink: (String) -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
                    .padding(vertical = 6.dp, horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                headers.forEach { cell ->
                    val styledCell = remember(cell, inlineCodeBg, linkColor, onOpenSafeLink) {
                        parseInlineMarkdown(cell, inlineCodeBg, linkColor, onOpenSafeLink)
                    }
                    Text(
                        text = styledCell,
                        style = MaterialTheme.typography.labelLarge.copy(color = textColor),
                        modifier = Modifier.width(120.dp)
                    )
                }
            }
            rows.forEach { row ->
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                Row(
                    modifier = Modifier.padding(vertical = 6.dp, horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    headers.indices.forEach { colIdx ->
                        val cell = row.getOrNull(colIdx).orEmpty()
                        val styledCell = remember(cell, inlineCodeBg, linkColor, onOpenSafeLink) {
                            parseInlineMarkdown(cell, inlineCodeBg, linkColor, onOpenSafeLink)
                        }
                        Text(
                            text = styledCell,
                            style = MaterialTheme.typography.bodySmall.copy(color = textColor),
                            modifier = Modifier.width(120.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(input: String): List<MdBlock> {
    val lines = input.replace("\r\n", "\n").lines()
    val blocks = mutableListOf<MdBlock>()
    val paragraphBuffer = mutableListOf<String>()

    fun flushParagraph() {
        if (paragraphBuffer.isNotEmpty()) {
            blocks.add(MdBlock.Paragraph(paragraphBuffer.joinToString("\n")))
            paragraphBuffer.clear()
        }
    }

    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()

        // Fenced code block ```
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val lang = trimmed.removePrefix("```").trim()
            val codeLines = mutableListOf<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                codeLines.add(lines[i])
                i++
            }
            blocks.add(MdBlock.CodeBlock(lang, codeLines.joinToString("\n")))
            i++
            continue
        }

        if (trimmed.isEmpty()) {
            flushParagraph()
            i++
            continue
        }

        // Horizontal rule
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            flushParagraph()
            blocks.add(MdBlock.Divider)
            i++
            continue
        }

        // Table detection: | col | col | followed by | --- | --- |
        if (trimmed.startsWith("|") && i + 1 < lines.size &&
            TABLE_SEPARATOR_REGEX.matches(lines[i + 1].trim())
        ) {
            flushParagraph()
            val headers = splitTableRow(trimmed)
            i += 2
            val rows = mutableListOf<List<String>>()
            while (i < lines.size && lines[i].trim().startsWith("|")) {
                rows.add(splitTableRow(lines[i].trim()))
                i++
            }
            blocks.add(MdBlock.Table(headers, rows))
            continue
        }

        // Heading # .. ####
        val headingMatch = HEADING_REGEX.matchEntire(trimmed)
        if (headingMatch != null) {
            flushParagraph()
            blocks.add(
                MdBlock.Heading(
                    level = headingMatch.groupValues[1].length,
                    text = headingMatch.groupValues[2].trim()
                )
            )
            i++
            continue
        }

        // Blockquote >
        if (trimmed.startsWith(">")) {
            flushParagraph()
            val quoteText = trimmed.removePrefix(">").trim()
            blocks.add(MdBlock.Quote(quoteText))
            i++
            continue
        }

        // Bullet list
        val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
        if (bulletMatch != null) {
            flushParagraph()
            blocks.add(MdBlock.BulletItem(bulletMatch.groupValues[1]))
            i++
            continue
        }

        // Ordered list
        val orderedMatch = ORDERED_REGEX.matchEntire(trimmed)
        if (orderedMatch != null) {
            flushParagraph()
            blocks.add(
                MdBlock.OrderedItem(
                    number = orderedMatch.groupValues[1],
                    text = orderedMatch.groupValues[2]
                )
            )
            i++
            continue
        }

        paragraphBuffer.add(raw.trimEnd())
        i++
    }
    flushParagraph()
    return blocks
}

private fun splitTableRow(line: String): List<String> {
    return line.trim()
        .removePrefix("|")
        .removeSuffix("|")
        .split("|")
        .map { it.trim() }
}

private fun parseInlineMarkdown(
    text: String,
    inlineCodeBg: Color,
    linkColor: Color,
    onOpenSafeLink: (String) -> Unit
): AnnotatedString {
    return buildAnnotatedString {
        var idx = 0
        val len = text.length
        while (idx < len) {
            when {
                // Bold + Italic ***...***
                text.startsWith("***", idx) -> {
                    val end = text.indexOf("***", idx + 3)
                    if (end != -1) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)) {
                            append(text.substring(idx + 3, end))
                        }
                        idx = end + 3
                    } else {
                        append("***")
                        idx += 3
                    }
                }
                // Bold **...** or __...__
                text.startsWith("**", idx) || text.startsWith("__", idx) -> {
                    val delim = text.substring(idx, idx + 2)
                    val end = text.indexOf(delim, idx + 2)
                    if (end != -1) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(parseInlineMarkdown(text.substring(idx + 2, end), inlineCodeBg, linkColor, onOpenSafeLink))
                        }
                        idx = end + 2
                    } else {
                        append(delim)
                        idx += 2
                    }
                }
                // Strikethrough ~~...~~
                text.startsWith("~~", idx) -> {
                    val end = text.indexOf("~~", idx + 2)
                    if (end != -1) {
                        withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                            append(text.substring(idx + 2, end))
                        }
                        idx = end + 2
                    } else {
                        append("~~")
                        idx += 2
                    }
                }
                // Inline code `...`
                text[idx] == '`' -> {
                    val end = text.indexOf('`', idx + 1)
                    if (end != -1) {
                        withStyle(
                            SpanStyle(
                                fontFamily = JetBrainsMonoFontFamily,
                                background = inlineCodeBg,
                                fontSize = 13.5.sp
                            )
                        ) {
                            append(" ${text.substring(idx + 1, end)} ")
                        }
                        idx = end + 1
                    } else {
                        append('`')
                        idx++
                    }
                }
                // Link [label](url)
                text[idx] == '[' -> {
                    val closeBracket = text.indexOf(']', idx + 1)
                    if (closeBracket != -1 && closeBracket + 1 < len && text[closeBracket + 1] == '(') {
                        val closeParen = text.indexOf(')', closeBracket + 2)
                        if (closeParen != -1) {
                            val label = text.substring(idx + 1, closeBracket)
                            val rawUrl = text.substring(closeBracket + 2, closeParen).trim()
                            val isSafeHttp = rawUrl.startsWith("https://", ignoreCase = true) ||
                                rawUrl.startsWith("http://", ignoreCase = true)
                            if (isSafeHttp) {
                                withLink(
                                    LinkAnnotation.Url(
                                        url = rawUrl,
                                        styles = TextLinkStyles(
                                            style = SpanStyle(
                                                color = linkColor,
                                                textDecoration = TextDecoration.Underline,
                                                fontWeight = FontWeight.Medium
                                            )
                                        ),
                                        linkInteractionListener = { onOpenSafeLink(rawUrl) }
                                    )
                                ) {
                                    append(label)
                                }
                            } else {
                                append(label)
                            }
                            idx = closeParen + 1
                            continue
                        }
                    }
                    append('[')
                    idx++
                }
                // Italic *...* or _..._
                text[idx] == '*' || (text[idx] == '_' && (idx == 0 || !text[idx - 1].isLetterOrDigit())) -> {
                    val marker = text[idx]
                    val end = text.indexOf(marker, idx + 1)
                    if (end != -1 && end > idx + 1 && text[idx + 1] != ' ') {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(text.substring(idx + 1, end))
                        }
                        idx = end + 1
                    } else {
                        append(marker)
                        idx++
                    }
                }
                else -> {
                    append(text[idx])
                    idx++
                }
            }
        }
    }
}
