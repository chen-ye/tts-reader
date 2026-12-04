package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.SentenceSegment
import java.text.BreakIterator
import java.util.Locale

object SentenceSplitter {

    const val MAX_SPEECH_INPUT_CHARS = 3_900
    const val DEFAULT_MAX_SEGMENT_CHARS = 3_800

    fun splitBlocks(
        blocks: List<ExtractedBlock>,
        locale: Locale = Locale.getDefault(),
        maxSegmentChars: Int = DEFAULT_MAX_SEGMENT_CHARS,
    ): List<SentenceSegment> {
        if (blocks.isEmpty()) return emptyList()

        val segments = mutableListOf<SentenceSegment>()
        var globalCursor = 0

        for (block in blocks) {
            val rawText = block.text.replace("\r\n", "\n").replace('\r', '\n').trim()
            if (rawText.isEmpty()) continue

            val sentences = if (block.isHeading) {
                val heading = normalizeInlineWhitespace(rawText)
                if (heading.isEmpty()) emptyList() else splitOversizedSentence(heading, maxSegmentChars)
            } else {
                splitParagraph(rawText, locale, maxSegmentChars)
            }

            for (sentence in sentences) {
                val trimmed = sentence.trim()
                if (trimmed.isEmpty()) continue
                val start = globalCursor
                val end = start + trimmed.length
                segments += SentenceSegment(
                    index = segments.size,
                    blockId = block.id,
                    text = trimmed,
                    isHeading = block.isHeading,
                    globalCharStart = start,
                    globalCharEnd = end,
                )
                globalCursor = end + 1 // +1 logical separator between sentences
            }
        }
        return segments
    }

    fun ensureLineTerminalPunctuation(text: String): String {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        return normalized.split('\n').joinToString("\n") { rawLine ->
            val line = normalizeInlineWhitespace(rawLine)
            if (line.isEmpty()) {
                ""
            } else {
                val lastSignificant = line.trimEnd('"', '\'', ')', ']', '\u201D', '\u2019').lastOrNull()
                if (lastSignificant != null && lastSignificant !in ".!?:;\u2026") {
                    "$line."
                } else {
                    line
                }
            }
        }
    }

    fun splitParagraph(
        paragraph: String,
        locale: Locale = Locale.getDefault(),
        maxSegmentChars: Int = DEFAULT_MAX_SEGMENT_CHARS,
    ): List<String> {
        val normalizedNewlines = paragraph.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalizedNewlines.isEmpty()) return emptyList()

        val lines = normalizedNewlines.split('\n')
            .map { normalizeInlineWhitespace(it) }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val out = mutableListOf<String>()
        for (line in lines) {
            val lineSentences = splitSingleLine(line, locale)
            for (s in lineSentences) {
                out += splitOversizedSentence(s, maxSegmentChars)
            }
        }
        return out
    }

    private fun splitSingleLine(
        line: String,
        locale: Locale,
    ): List<String> {
        val iterator = BreakIterator.getSentenceInstance(locale)
        iterator.setText(line)
        val rawSlices = mutableListOf<IntRange>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val slice = line.substring(start, end).trim()
            if (slice.isNotEmpty()) {
                rawSlices += start until end
            }
            start = end
            end = iterator.next()
        }
        if (rawSlices.isEmpty()) return listOf(line)

        val merged = mutableListOf<IntRange>()
        var current = rawSlices.first()
        for (i in 1 until rawSlices.size) {
            val next = rawSlices[i]
            if (shouldMergeBreak(line, current, next)) {
                current = current.first..next.last
            } else {
                merged += current
                current = next
            }
        }
        merged += current

        return merged.mapNotNull { range ->
            line.substring(range.first, range.last + 1).trim().takeIf { it.isNotEmpty() }
        }
    }

    private fun shouldMergeBreak(
        line: String,
        prevRange: IntRange,
        nextRange: IntRange,
    ): Boolean {
        val prevRaw = line.substring(prevRange.first, prevRange.last + 1)
        val nextRaw = line.substring(nextRange.first, nextRange.last + 1)
        val prevTrimmed = prevRaw.trimEnd()
        val nextTrimmed = nextRaw.trimStart()
        if (prevTrimmed.isEmpty() || nextTrimmed.isEmpty()) return true

        val prevLastIdx = prevRange.first + prevTrimmed.lastIndex
        val nextLeadingWs = nextRaw.length - nextTrimmed.length
        val nextFirstIdx = nextRange.first + nextLeadingWs

        // 1. Decimal, version (v1.2), or domain join without whitespace between '.' and letter/digit
        if (nextFirstIdx == prevLastIdx + 1 && prevTrimmed.endsWith('.')) {
            val nextChar = line[nextFirstIdx]
            if (nextChar.isLetterOrDigit()) {
                return true
            }
        }

        // 2. Known abbreviations, dotted acronyms (e.g., i.e., U.S.), and single-letter initials (J. Smith)
        if (ABBREVIATION_END_REGEX.containsMatchIn(prevTrimmed) ||
            DOTTED_ACRONYM_END_REGEX.containsMatchIn(prevTrimmed) ||
            SINGLE_INITIAL_END_REGEX.containsMatchIn(prevTrimmed)
        ) {
            return true
        }

        // 3. Quote-attribution guard: "Wait!" she said.
        if (QUOTE_TERMINAL_END_REGEX.containsMatchIn(prevTrimmed)) {
            val firstContentChar = nextTrimmed.firstOrNull { !it.isWhitespace() }
            if (firstContentChar != null && firstContentChar.isLowerCase()) {
                return true
            }
        }

        return false
    }

    internal fun splitOversizedSentence(
        sentence: String,
        maxChars: Int = DEFAULT_MAX_SEGMENT_CHARS,
    ): List<String> {
        val safeMax = maxChars.coerceAtLeast(100)
        if (sentence.length <= safeMax) return listOf(sentence)

        val parts = mutableListOf<String>()
        var cursor = 0
        while (cursor < sentence.length) {
            val remaining = sentence.length - cursor
            if (remaining <= safeMax) {
                val tail = sentence.substring(cursor).trim()
                if (tail.isNotEmpty()) parts += tail
                break
            }

            val windowEnd = cursor + safeMax
            val minPreferred = cursor + (safeMax / 2)
            val splitAt = findPreferredBreak(sentence, minPreferred, windowEnd)
                ?: findWhitespaceBreak(sentence, cursor + 1, windowEnd)
                ?: windowEnd

            val chunk = sentence.substring(cursor, splitAt).trim()
            if (chunk.isNotEmpty()) {
                parts += chunk
            }
            cursor = splitAt
            while (cursor < sentence.length && sentence[cursor].isWhitespace()) {
                cursor++
            }
        }
        return if (parts.isEmpty()) listOf(sentence) else parts
    }

    private fun findPreferredBreak(text: String, minIdx: Int, maxIdx: Int): Int? {
        for (i in maxIdx downTo minIdx + 1) {
            val prev = text[i - 1]
            val cur = text.getOrNull(i)
            if ((prev == ';' || prev == ',' || prev == ':') && (cur == null || cur.isWhitespace())) {
                return i
            }
        }
        return null
    }

    private fun findWhitespaceBreak(text: String, minIdx: Int, maxIdx: Int): Int? {
        for (i in maxIdx downTo minIdx) {
            if (text[i].isWhitespace()) {
                return i
            }
        }
        return null
    }

    fun splitPlainTextToBlocks(rawText: String): List<ExtractedBlock> {
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()

        val rawParagraphs = normalized.split(Regex("\\n\\s*\\n+"))
            .flatMap { chunk ->
                val trimmed = chunk.trim()
                val lines = trimmed.lines().map { normalizeInlineWhitespace(it) }.filter { it.isNotEmpty() }
                when {
                    lines.size <= 1 -> lines
                    trimmed.length > 600 -> lines
                    lines.first().length in 4..100 && !hasTerminalPunctuation(lines.first()) -> {
                        listOf(lines.first(), lines.drop(1).joinToString("\n"))
                    }
                    else -> listOf(lines.joinToString("\n"))
                }
            }
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        return rawParagraphs.mapIndexed { index, text ->
            val isHeading = index == 0 &&
                !text.contains('\n') &&
                text.length in 4..100 &&
                !hasTerminalPunctuation(text)
            ExtractedBlock(
                id = index,
                text = text,
                isHeading = isHeading,
            )
        }
    }

    private fun hasTerminalPunctuation(text: String): Boolean {
        val trimmed = text.trimEnd()
        return trimmed.endsWith('.') || trimmed.endsWith('!') || trimmed.endsWith('?')
    }

    private fun normalizeInlineWhitespace(input: String): String {
        return input.replace(Regex("[\\t\\x0B\\f\\u00A0 ]+"), " ").trim()
    }

    private val ABBREVIATION_END_REGEX = Regex(
        """(?i)(?:^|[\s(\["'\u201C\u2018])(?:dr|mr|mrs|ms|prof|fig|vs|etc|inc|ltd|corp|jr|sr|st|mt|no|vol|ch|sec|approx|est|jan|feb|mar|apr|aug|sep|sept|oct|nov|dec)\.$""",
    )
    private val DOTTED_ACRONYM_END_REGEX = Regex(
        """(?:^|[\s(\["'\u201C\u2018])(?:[A-Za-z]\.){2,}$""",
    )
    private val SINGLE_INITIAL_END_REGEX = Regex(
        """(?:^|[\s(\["'\u201C\u2018])[A-Z]\.$""",
    )
    private val QUOTE_TERMINAL_END_REGEX = Regex(
        """[.!?\u2026]["'\u201D\u2019\u00BB)\]]+$""",
    )
}
