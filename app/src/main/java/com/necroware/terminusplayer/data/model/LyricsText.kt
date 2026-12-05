package com.necroware.terminusplayer.data.model

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.collections.first
import kotlin.collections.isNotEmpty
import kotlin.collections.joinToString

private val lrcTimestamp =
    Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
private val enhancedTimestamp =
    Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")
private val ttmlHmsRegex =
    Regex("""^(\d+):(\d{1,2}):(\d{1,2})(?:[.:](\d+))?$""")
private val ttmlMsRegex =
    Regex("""^(\d+):(\d{1,2})(?:[.:](\d+))?$""")
private val ttmlSecondsRegex =
    Regex("""^(\d+(?:\.\d+)?)s$""", RegexOption.IGNORE_CASE)
private val ttmlMillisRegex =
    Regex("""^(\d+(?:\.\d+)?)ms$""", RegexOption.IGNORE_CASE)

private fun parseLrcTimestamp(match: MatchResult): Long? {
    val minutes = match.groupValues[1].toLongOrNull() ?: return null
    val seconds = match.groupValues[2].toIntOrNull() ?: return null
    if (seconds !in 0..59) return null

    val fraction = match.groupValues[3]
        .padEnd(3, '0')
        .take(3)
        .toLongOrNull() ?: 0L

    return (minutes * 60L + seconds) * 1_000L + fraction
}

private fun formatLrcTimestamp(timeMs: Long): String {
    val totalHundredths = timeMs.coerceAtLeast(0L) / 10L
    val minutes = totalHundredths / 6_000L
    val seconds = (totalHundredths / 100L) % 60L
    val hundredths = totalHundredths % 100L
    return "%02d:%02d.%02d".format(minutes, seconds, hundredths)
}

/**
 * Parses plain text, standard LRC, Enhanced LRC, and W3C TTML into the player's common model.
 * Enhanced LRC / TTML syllable fragments are grouped into complete words.
 */
fun parseLyricsText(text: String?): SyncedLyrics? {
    val source = text?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (source.startsWith("<") && source.contains("<tt", ignoreCase = true)) {
        parseTtmlLyrics(source)?.let { return it }
    }

    val parsedLines = mutableListOf<LyricLine>()
    var foundSynchronization = false

    source.lineSequence().forEach { sourceLine ->
        val line = sourceLine.trimEnd()
        if (line.isBlank() || line.matches(Regex("""^\[[A-Za-z]+:.*]$"""))) {
            return@forEach
        }

        val lineTimestampMatches = lrcTimestamp.findAll(line).toList()
        val lineTimestamps = lineTimestampMatches.mapNotNull(::parseLrcTimestamp)
        val content = lrcTimestamp.replace(line, "")
        val wordTimestampMatches = enhancedTimestamp.findAll(content).toList()

        if (wordTimestampMatches.isNotEmpty()) {
            val words = parseEnhancedWords(content, wordTimestampMatches, lineTimestamps.firstOrNull())
            if (words.isNotEmpty()) {
                foundSynchronization = true
                val lineText = words.joinToString("") { it.text }.trim()
                if (lineText.isNotEmpty()) {
                    val starts = lineTimestamps.ifEmpty { listOf(words.first().startMs) }
                    starts.forEach { start ->
                        parsedLines += LyricLine(start, lineText, words)
                    }
                }
            }
        } else if (lineTimestamps.isNotEmpty()) {
            val lyric = content.trim()
            if (lyric.isNotEmpty()) {
                foundSynchronization = true
                lineTimestamps.forEach { start ->
                    parsedLines += LyricLine(start, lyric)
                }
            }
        }
    }

    if (parsedLines.isNotEmpty()) {
        return SyncedLyrics(
            lines = parsedLines.sortedBy { it.startMs },
            isSynchronized = foundSynchronization
        )
    }

    val plainLines = source.lineSequence()
        .map(String::trim)
        .filter(String::isNotEmpty)
        .filterNot { it.matches(Regex("""^\[[A-Za-z]+:.*]$""")) }
        .map { LyricLine(startMs = 0L, text = it) }
        .toList()

    return plainLines.takeIf { it.isNotEmpty() }?.let {
        SyncedLyrics(lines = it, isSynchronized = false)
    }
}

/**
 * Parses a single lyric line's text content when the line timestamp is supplied externally
 * (for example, OpenSubsonic structuredLyrics line items that may contain Enhanced LRC tags).
 */
fun parseEnhancedLineText(content: String, lineStartMs: Long): LyricLine? {
    val cleaned = lrcTimestamp.replace(content, "")
    val wordMatches = enhancedTimestamp.findAll(cleaned).toList()
    if (wordMatches.isNotEmpty()) {
        val words = parseEnhancedWords(cleaned, wordMatches, lineStartMs)
        if (words.isNotEmpty()) {
            val lineText = words.joinToString("") { it.text }.trim()
            if (lineText.isNotEmpty()) {
                return LyricLine(lineStartMs, lineText, words)
            }
        }
    }
    val plain = cleaned.trim()
    return plain.takeIf(String::isNotEmpty)?.let { LyricLine(lineStartMs, it) }
}

private fun parseEnhancedWords(
    content: String,
    timestamps: List<MatchResult>,
    fallbackStartMs: Long? = null
): List<LyricWord> {
    val segments = mutableListOf<Pair<Long, String>>()
    val firstTagStart = timestamps.firstOrNull()?.range?.first ?: 0
    if (firstTagStart > 0 && fallbackStartMs != null) {
        val leading = content.substring(0, firstTagStart)
        if (leading.isNotBlank()) {
            segments += fallbackStartMs to leading
        }
    }

    timestamps.forEachIndexed { index, timestampMatch ->
        val timestamp = parseLrcTimestamp(timestampMatch) ?: return@forEachIndexed
        val segmentStart = timestampMatch.range.last + 1
        val segmentEnd = timestamps.getOrNull(index + 1)?.range?.first ?: content.length
        if (segmentStart <= segmentEnd) {
            segments += timestamp to content.substring(segmentStart, segmentEnd)
        }
    }

    return groupTimedSegmentsIntoWords(segments)
}

/**
 * Groups timed syllable/word text segments into complete [LyricWord]s separated by whitespace,
 * assigning each word the start timestamp of its first syllable.
 */
fun groupTimedSegmentsIntoWords(segments: List<Pair<Long, String>>): List<LyricWord> {
    val words = mutableListOf<LyricWord>()
    val pendingText = StringBuilder()
    var pendingStartMs: Long? = null

    fun flushPendingWord() {
        val text = pendingText.toString()
        val start = pendingStartMs
        if (text.isNotEmpty() && start != null) {
            words += LyricWord(startMs = start, text = text)
        }
        pendingText.clear()
        pendingStartMs = null
    }

    segments.forEach { (timestamp, segment) ->
        var cursor = 0
        while (cursor < segment.length) {
            val char = segment[cursor]

            if (pendingText.isEmpty() && char.isWhitespace()) {
                cursor++
                continue
            }

            if (pendingText.isEmpty()) pendingStartMs = timestamp
            pendingText.append(char)
            cursor++

            if (char.isWhitespace()) {
                while (cursor < segment.length && segment[cursor].isWhitespace()) {
                    pendingText.append(segment[cursor])
                    cursor++
                }
                flushPendingWord()
            }
        }
    }

    flushPendingWord()
    if (words.isNotEmpty()) {
        val last = words.last()
        val trimmedLast = last.text.trimEnd()
        if (trimmedLast.isNotEmpty()) {
            words[words.lastIndex] = last.copy(text = trimmedLast)
        } else {
            words.removeAt(words.lastIndex)
        }
    }
    return words
}

/**
 * Parses W3C TTML (including Apple Music / BetterLyrics style `<p>` + `<span>` word/syllable
 * timing) into [SyncedLyrics], grouping syllables into complete [LyricWord]s.
 */
fun parseTtmlLyrics(ttml: String?): SyncedLyrics? {
    val source = ttml?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val document = runCatching {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }
        factory.newDocumentBuilder().parse(InputSource(StringReader(source)))
    }.getOrNull() ?: return null

    val paragraphs = document.getElementsByTagNameNS("*", "p").let { nodeList ->
        if (nodeList.length > 0) nodeList else document.getElementsByTagName("p")
    }
    if (paragraphs.length == 0) return null

    val parsedLines = mutableListOf<LyricLine>()
    var foundSynchronization = false

    for (i in 0 until paragraphs.length) {
        val p = paragraphs.item(i) as? Element ?: continue
        val pBeginMs = parseTtmlTimestamp(p.getAttribute("begin"))
        val segments = mutableListOf<Pair<Long, String>>()
        val plainBuffer = StringBuilder()
        var hasWordTimestamps = false

        fun collectParagraphNodes(node: Node, inheritedTimeMs: Long?) {
            val children = node.childNodes
            for (j in 0 until children.length) {
                val child = children.item(j)
                when (child.nodeType) {
                    Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                        val value = child.nodeValue ?: ""
                        if (value.isNotEmpty()) {
                            val normalized = value.replace(Regex("""\s+"""), " ")
                            plainBuffer.append(normalized)
                            val effectiveTime = inheritedTimeMs ?: pBeginMs
                            if (effectiveTime != null) {
                                segments += effectiveTime to normalized
                            }
                        }
                    }
                    Node.ELEMENT_NODE -> {
                        val el = child as Element
                        val localName = el.localName ?: el.tagName.substringAfter(':')
                        val role = el.getAttributeNS("http://www.w3.org/ns/ttml#metadata", "role")
                            .ifBlank { el.getAttribute("ttm:role") }
                        if (role.equals("x-translation", ignoreCase = true) ||
                            role.equals("x-roman", ignoreCase = true)
                        ) {
                            continue
                        }
                        if (localName.equals("br", ignoreCase = true)) {
                            plainBuffer.append(' ')
                            val effectiveTime = inheritedTimeMs ?: pBeginMs
                            if (effectiveTime != null) segments += effectiveTime to " "
                            continue
                        }
                        val spanBeginMs = parseTtmlTimestamp(el.getAttribute("begin"))
                        if (localName.equals("span", ignoreCase = true) && spanBeginMs != null) {
                            hasWordTimestamps = true
                        }
                        collectParagraphNodes(el, spanBeginMs ?: inheritedTimeMs)
                    }
                }
            }
        }

        collectParagraphNodes(p, pBeginMs)

        if (hasWordTimestamps) {
            val words = groupTimedSegmentsIntoWords(segments)
            if (words.isNotEmpty()) {
                val lineText = words.joinToString("") { it.text }.trim()
                if (lineText.isNotEmpty()) {
                    foundSynchronization = true
                    parsedLines += LyricLine(
                        startMs = pBeginMs ?: words.first().startMs,
                        text = lineText,
                        words = words
                    )
                }
            }
        } else {
            val lineText = plainBuffer.toString().trim()
            if (lineText.isNotEmpty()) {
                if (pBeginMs != null) foundSynchronization = true
                parsedLines += LyricLine(
                    startMs = pBeginMs ?: 0L,
                    text = lineText
                )
            }
        }
    }

    if (parsedLines.isEmpty()) return null
    val finalLines = if (foundSynchronization) parsedLines.sortedBy { it.startMs } else parsedLines
    return SyncedLyrics(lines = finalLines, isSynchronized = foundSynchronization)
}

internal fun parseTtmlTimestamp(raw: String?): Long? {
    val value = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    ttmlMillisRegex.matchEntire(value)?.let { m ->
        return m.groupValues[1].toDoubleOrNull()?.toLong()
    }
    ttmlSecondsRegex.matchEntire(value)?.let { m ->
        val seconds = m.groupValues[1].toDoubleOrNull() ?: return null
        return (seconds * 1_000.0).toLong()
    }
    ttmlHmsRegex.matchEntire(value)?.let { m ->
        val hours = m.groupValues[1].toLongOrNull() ?: return null
        val minutes = m.groupValues[2].toLongOrNull() ?: return null
        val seconds = m.groupValues[3].toLongOrNull() ?: return null
        val fraction = m.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((hours * 3600L + minutes * 60L + seconds) * 1_000L) + fraction
    }
    ttmlMsRegex.matchEntire(value)?.let { m ->
        val minutes = m.groupValues[1].toLongOrNull() ?: return null
        val seconds = m.groupValues[2].toLongOrNull() ?: return null
        val fraction = m.groupValues[3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((minutes * 60L + seconds) * 1_000L) + fraction
    }
    return value.toDoubleOrNull()?.let { (it * 1_000.0).toLong() }
}

/** Returns (plain lyrics, synchronized LRC), preserving Enhanced LRC word timestamps. */
fun SyncedLyrics.toLyricsCacheFields(): Pair<String?, String?> {
    val plain = lines.joinToString("\n") { it.text }
        .takeIf(String::isNotBlank)

    if (!isSynchronized) return plain to null

    val lrc = lines.joinToString("\n") { line ->
        buildString {
            append('[')
            append(formatLrcTimestamp(line.startMs))
            append(']')

            if (line.words.isNotEmpty()) {
                line.words.forEach { word ->
                    append('<')
                    append(formatLrcTimestamp(word.startMs))
                    append('>')
                    append(word.text)
                }
            } else {
                append(line.text)
            }
        }
    }.takeIf(String::isNotBlank)

    return plain to lrc
}