package com.calebms.ciphersilo.feature.vault

/**
 * Pure Kotlin Markdown AST and parser with zero WebView, zero native `.so` libraries, and zero
 * network fetching. Remote images are strictly represented as [MarkdownInline.ImagePlaceholder].
 */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock
    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock
    data class CodeBlock(val language: String?, val code: String) : MarkdownBlock
    data class BlockQuote(val inlines: List<MarkdownInline>) : MarkdownBlock
    data class BulletList(val items: List<MarkdownListItem>) : MarkdownBlock
    data class OrderedList(val items: List<MarkdownListItem>) : MarkdownBlock
    data class Table(
        val headers: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>
    ) : MarkdownBlock
    data object HorizontalRule : MarkdownBlock
}

data class MarkdownListItem(
    val inlines: List<MarkdownInline>,
    val checked: Boolean? = null
)

sealed interface MarkdownInline {
    data class Text(val value: String) : MarkdownInline
    data class Bold(val children: List<MarkdownInline>) : MarkdownInline
    data class Italic(val children: List<MarkdownInline>) : MarkdownInline
    data class Strike(val children: List<MarkdownInline>) : MarkdownInline
    data class InlineCode(val code: String) : MarkdownInline
    data class Link(val label: String, val url: String) : MarkdownInline
    data class ImagePlaceholder(val alt: String, val url: String) : MarkdownInline
}

private val ATX_HEADING_REGEX = Regex("""^(#{1,6})\s+(.*)$""")
private val HORIZONTAL_RULE_REGEX = Regex("""^\s*([-*_])(?:\s*\1){2,}\s*$""")
private val BULLET_ITEM_REGEX = Regex("""^\s*[-*+]\s+(.*)$""")
private val ORDERED_ITEM_REGEX = Regex("""^\s*\d+[.)]\s+(.*)$""")
private val TASK_ITEM_REGEX = Regex("""^\[([ xX])]\s+(.*)$""")
private val FENCE_START_REGEX = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
private val TABLE_SEPARATOR_CELL_REGEX = Regex("""^:?-{1,}:?$""")

fun parseMarkdownBlocks(source: String): List<MarkdownBlock> {
    if (source.isEmpty()) return emptyList()
    val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0

    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) {
            i++
            continue
        }

        // Fenced code block (``` or ~~~)
        val fenceMatch = FENCE_START_REGEX.matchEntire(line)
        if (fenceMatch != null) {
            val fenceChars = fenceMatch.groupValues[1]
            val fenceChar = fenceChars[0]
            val fenceLen = fenceChars.length
            val lang = fenceMatch.groupValues[2].trim().substringBefore(' ').takeIf { it.isNotEmpty() }
            i++
            val codeLines = mutableListOf<String>()
            while (i < lines.size) {
                val closeTrimmed = lines[i].trimStart()
                val isClose = closeTrimmed.length >= fenceLen &&
                    closeTrimmed.all { it == fenceChar || it == ' ' || it == '\t' } &&
                    closeTrimmed.takeWhile { it == fenceChar }.length >= fenceLen
                if (isClose) {
                    i++
                    break
                }
                codeLines.add(lines[i])
                i++
            }
            blocks.add(MarkdownBlock.CodeBlock(language = lang, code = codeLines.joinToString("\n")))
            continue
        }

        // Horizontal rule
        if (HORIZONTAL_RULE_REGEX.matches(line)) {
            blocks.add(MarkdownBlock.HorizontalRule)
            i++
            continue
        }

        // ATX Heading
        val headingMatch = ATX_HEADING_REGEX.matchEntire(line.trimStart())
        if (headingMatch != null) {
            val level = headingMatch.groupValues[1].length.coerceIn(1, 6)
            val rawText = headingMatch.groupValues[2].trim().replace(Regex("""\s+#+\s*$"""), "").trim()
            blocks.add(MarkdownBlock.Heading(level = level, inlines = parseMarkdownInlines(rawText)))
            i++
            continue
        }

        // GFM Table (header row + separator row)
        if (i + 1 < lines.size && looksLikeTableRow(line) && isTableSeparatorRow(lines[i + 1])) {
            val headerCells = splitTableRow(line)
            val colCount = headerCells.size
            i += 2
            val bodyRows = mutableListOf<List<List<MarkdownInline>>>()
            while (i < lines.size && lines[i].isNotBlank() && looksLikeTableRow(lines[i])) {
                val cells = splitTableRow(lines[i])
                val normalized = List(colCount) { idx ->
                    parseMarkdownInlines(cells.getOrElse(idx) { "" })
                }
                bodyRows.add(normalized)
                i++
            }
            blocks.add(
                MarkdownBlock.Table(
                    headers = headerCells.map { parseMarkdownInlines(it) },
                    rows = bodyRows
                )
            )
            continue
        }

        // Blockquote
        if (line.trimStart().startsWith('>')) {
            val quoteLines = mutableListOf<String>()
            while (i < lines.size && lines[i].trimStart().startsWith('>')) {
                val content = lines[i].trimStart().removePrefix(">").removePrefix(" ")
                quoteLines.add(content)
                i++
            }
            blocks.add(MarkdownBlock.BlockQuote(parseMarkdownInlines(quoteLines.joinToString("\n"))))
            continue
        }

        // Bullet list (including task checkboxes)
        if (BULLET_ITEM_REGEX.matches(line)) {
            val items = mutableListOf<MarkdownListItem>()
            while (i < lines.size) {
                val itemMatch = BULLET_ITEM_REGEX.matchEntire(lines[i]) ?: break
                val rawBody = itemMatch.groupValues[1].trim()
                val taskMatch = TASK_ITEM_REGEX.matchEntire(rawBody)
                if (taskMatch != null) {
                    val checked = taskMatch.groupValues[1].equals("x", ignoreCase = true)
                    items.add(
                        MarkdownListItem(
                            inlines = parseMarkdownInlines(taskMatch.groupValues[2]),
                            checked = checked
                        )
                    )
                } else {
                    items.add(MarkdownListItem(inlines = parseMarkdownInlines(rawBody)))
                }
                i++
            }
            blocks.add(MarkdownBlock.BulletList(items))
            continue
        }

        // Ordered list
        if (ORDERED_ITEM_REGEX.matches(line)) {
            val items = mutableListOf<MarkdownListItem>()
            while (i < lines.size) {
                val itemMatch = ORDERED_ITEM_REGEX.matchEntire(lines[i]) ?: break
                items.add(MarkdownListItem(inlines = parseMarkdownInlines(itemMatch.groupValues[1].trim())))
                i++
            }
            blocks.add(MarkdownBlock.OrderedList(items))
            continue
        }

        // Paragraph (group consecutive plain lines)
        val paraLines = mutableListOf<String>()
        while (i < lines.size) {
            val cur = lines[i]
            if (cur.isBlank() || isBlockStarter(lines, i)) break
            paraLines.add(cur.trim())
            i++
        }
        if (paraLines.isNotEmpty()) {
            blocks.add(MarkdownBlock.Paragraph(parseMarkdownInlines(paraLines.joinToString(" "))))
        } else {
            // Safeguard to guarantee forward progress.
            blocks.add(MarkdownBlock.Paragraph(parseMarkdownInlines(line)))
            i++
        }
    }

    return blocks
}

private fun isBlockStarter(lines: List<String>, index: Int): Boolean {
    val line = lines[index]
    if (FENCE_START_REGEX.matches(line)) return true
    if (HORIZONTAL_RULE_REGEX.matches(line)) return true
    if (ATX_HEADING_REGEX.matches(line.trimStart())) return true
    if (line.trimStart().startsWith('>')) return true
    if (BULLET_ITEM_REGEX.matches(line)) return true
    if (ORDERED_ITEM_REGEX.matches(line)) return true
    if (index + 1 < lines.size && looksLikeTableRow(line) && isTableSeparatorRow(lines[index + 1])) {
        return true
    }
    return false
}

private fun looksLikeTableRow(line: String): Boolean = line.contains('|')

private fun isTableSeparatorRow(line: String): Boolean {
    if (!line.contains('|') && !line.contains('-')) return false
    val cells = splitTableRow(line)
    return cells.isNotEmpty() && cells.all { cell ->
        val trimmed = cell.trim()
        trimmed.isNotEmpty() && TABLE_SEPARATOR_CELL_REGEX.matches(trimmed)
    }
}

private fun splitTableRow(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith('|')) trimmed = trimmed.substring(1)
    if (trimmed.endsWith('|') && !trimmed.endsWith("\\|")) {
        trimmed = trimmed.substring(0, trimmed.length - 1)
    }
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var i = 0
    while (i < trimmed.length) {
        val ch = trimmed[i]
        if (ch == '\\' && i + 1 < trimmed.length && trimmed[i + 1] == '|') {
            current.append('|')
            i += 2
        } else if (ch == '|') {
            cells.add(current.toString().trim())
            current.setLength(0)
            i++
        } else {
            current.append(ch)
            i++
        }
    }
    cells.add(current.toString().trim())
    return cells
}

fun parseMarkdownInlines(input: String): List<MarkdownInline> {
    if (input.isEmpty()) return emptyList()
    val result = mutableListOf<MarkdownInline>()
    val textBuf = StringBuilder()

    fun flushText() {
        if (textBuf.isNotEmpty()) {
            result.add(MarkdownInline.Text(textBuf.toString()))
            textBuf.setLength(0)
        }
    }

    var i = 0
    val n = input.length
    while (i < n) {
        val ch = input[i]

        // Backslash escape
        if (ch == '\\' && i + 1 < n && isEscapableChar(input[i + 1])) {
            textBuf.append(input[i + 1])
            i += 2
            continue
        }

        // Inline code (`...` or ``...``)
        if (ch == '`') {
            var tickCount = 0
            while (i + tickCount < n && input[i + tickCount] == '`') tickCount++
            val delimiter = "`".repeat(tickCount)
            val closeIdx = input.indexOf(delimiter, i + tickCount)
            if (closeIdx != -1) {
                flushText()
                val rawCode = input.substring(i + tickCount, closeIdx)
                val code = if (tickCount > 1 && rawCode.length >= 2 && rawCode.startsWith(' ') && rawCode.endsWith(' ')) {
                    rawCode.substring(1, rawCode.length - 1)
                } else {
                    rawCode
                }
                result.add(MarkdownInline.InlineCode(code))
                i = closeIdx + tickCount
                continue
            } else {
                textBuf.append(delimiter)
                i += tickCount
                continue
            }
        }

        // Image placeholder: ![alt](url) — NEVER auto-fetch remote images.
        if (ch == '!' && i + 1 < n && input[i + 1] == '[') {
            val parsed = parseBracketParenPair(input, i + 1)
            if (parsed != null) {
                flushText()
                result.add(MarkdownInline.ImagePlaceholder(alt = parsed.first, url = parsed.second))
                i = parsed.third
                continue
            }
        }

        // Link: [label](url)
        if (ch == '[') {
            val parsed = parseBracketParenPair(input, i)
            if (parsed != null) {
                flushText()
                result.add(MarkdownInline.Link(label = parsed.first.ifEmpty { parsed.second }, url = parsed.second))
                i = parsed.third
                continue
            }
        }

        // Strikethrough: ~~text~~
        if (ch == '~' && i + 1 < n && input[i + 1] == '~') {
            val closeIdx = input.indexOf("~~", i + 2)
            if (closeIdx > i + 2) {
                flushText()
                result.add(MarkdownInline.Strike(parseMarkdownInlines(input.substring(i + 2, closeIdx))))
                i = closeIdx + 2
                continue
            }
        }

        // Bold: **text** or __text__
        if ((ch == '*' || ch == '_') && i + 1 < n && input[i + 1] == ch) {
            val marker = "$ch$ch"
            val closeIdx = input.indexOf(marker, i + 2)
            if (closeIdx > i + 2 && canOpenEmphasis(input, i, ch)) {
                flushText()
                result.add(MarkdownInline.Bold(parseMarkdownInlines(input.substring(i + 2, closeIdx))))
                i = closeIdx + 2
                continue
            }
        }

        // Italic: *text* or _text_ (avoid intra-word underscores like foo_bar_baz)
        if (ch == '*' || ch == '_') {
            if (canOpenEmphasis(input, i, ch)) {
                val closeIdx = findClosingSingleEmphasis(input, i + 1, ch)
                if (closeIdx != -1 && closeIdx > i + 1) {
                    flushText()
                    result.add(MarkdownInline.Italic(parseMarkdownInlines(input.substring(i + 1, closeIdx))))
                    i = closeIdx + 1
                    continue
                }
            }
        }

        textBuf.append(ch)
        i++
    }

    flushText()
    return coalesceTextNodes(result)
}

private fun isEscapableChar(ch: Char): Boolean = ch in "\\`*_{}[]()#+-.!~|"

private fun canOpenEmphasis(input: String, index: Int, marker: Char): Boolean {
    if (marker == '_' && index > 0 && input[index - 1].isLetterOrDigit()) return false
    return index + 1 < input.length && !input[index + 1].isWhitespace()
}

private fun findClosingSingleEmphasis(input: String, start: Int, marker: Char): Int {
    var i = start
    while (i < input.length) {
        val ch = input[i]
        if (ch == '\\' && i + 1 < input.length) {
            i += 2
            continue
        }
        if (ch == '`') {
            val nextTick = input.indexOf('`', i + 1)
            i = if (nextTick != -1) nextTick + 1 else i + 1
            continue
        }
        if (ch == marker && i > start && !input[i - 1].isWhitespace()) {
            val nextIsSame = i + 1 < input.length && input[i + 1] == marker
            val intraWordUnderscore = marker == '_' && i + 1 < input.length && input[i + 1].isLetterOrDigit()
            if (!nextIsSame && !intraWordUnderscore) {
                return i
            }
        }
        i++
    }
    return -1
}

private fun parseBracketParenPair(input: String, openBracketIndex: Int): Triple<String, String, Int>? {
    if (openBracketIndex >= input.length || input[openBracketIndex] != '[') return null
    val closeBracket = input.indexOf(']', openBracketIndex + 1)
    if (closeBracket == -1 || closeBracket + 1 >= input.length || input[closeBracket + 1] != '(') {
        return null
    }
    var depth = 1
    var i = closeBracket + 2
    while (i < input.length && depth > 0) {
        when (input[i]) {
            '(' -> depth++
            ')' -> depth--
        }
        if (depth > 0) i++
    }
    if (depth != 0) return null
    val label = input.substring(openBracketIndex + 1, closeBracket)
    val url = input.substring(closeBracket + 2, i).trim()
    return Triple(label, url, i + 1)
}

private fun coalesceTextNodes(nodes: List<MarkdownInline>): List<MarkdownInline> {
    if (nodes.size <= 1) return nodes
    val merged = mutableListOf<MarkdownInline>()
    for (node in nodes) {
        val last = merged.lastOrNull()
        if (last is MarkdownInline.Text && node is MarkdownInline.Text) {
            merged[merged.lastIndex] = MarkdownInline.Text(last.value + node.value)
        } else {
            merged.add(node)
        }
    }
    return merged
}
