package io.github.chenye.ttsreader.extract

import java.util.Locale

class TextOffsetMapper internal constructor(
    val displayLength: Int,
    val spokenLength: Int,
    private val runs: List<SpanRun>,
) {
    internal data class SpanRun(
        val outStart: Int,
        val outEnd: Int,
        val srcStart: Int,
        val srcEnd: Int,
    ) {
        val isPureInsertion: Boolean
            get() = srcStart >= srcEnd

        val isOneToOne: Boolean
            get() = !isPureInsertion && (outEnd - outStart) == (srcEnd - srcStart)
    }

    fun mapSpokenRangeToDisplay(spokenRange: IntRange): IntRange? {
        if (spokenRange.isEmpty() || displayLength <= 0 || spokenLength <= 0) return null
        val sStart = spokenRange.first.coerceIn(0, spokenLength)
        val sEnd = (spokenRange.last + 1).coerceIn(0, spokenLength)
        if (sStart >= sEnd) return null
        return mapSpokenSpanToDisplay(sStart, sEnd)
    }

    fun mapSpokenSpanToDisplay(spokenStart: Int, spokenEnd: Int): IntRange? {
        if (displayLength <= 0 || spokenLength <= 0) return null
        val sStart = spokenStart.coerceIn(0, spokenLength)
        val sEnd = spokenEnd.coerceIn(0, spokenLength)
        if (sStart >= sEnd) return null

        var minDisplayStart = Int.MAX_VALUE
        var maxDisplayEnd = Int.MIN_VALUE

        for (run in runs) {
            if (run.outEnd <= sStart) continue
            if (run.outStart >= sEnd) break
            if (run.isPureInsertion) continue

            val overlapStart = maxOf(sStart, run.outStart)
            val overlapEnd = minOf(sEnd, run.outEnd)
            if (overlapStart >= overlapEnd) continue

            val mappedStart: Int
            val mappedEnd: Int
            if (run.isOneToOne) {
                mappedStart = run.srcStart + (overlapStart - run.outStart)
                mappedEnd = run.srcStart + (overlapEnd - run.outStart)
            } else {
                mappedStart = run.srcStart
                mappedEnd = run.srcEnd
            }

            if (mappedStart < minDisplayStart) minDisplayStart = mappedStart
            if (mappedEnd > maxDisplayEnd) maxDisplayEnd = mappedEnd
        }

        if (minDisplayStart == Int.MAX_VALUE || maxDisplayEnd == Int.MIN_VALUE) {
            return null
        }

        val clampedStart = minDisplayStart.coerceIn(0, displayLength)
        val clampedEnd = maxDisplayEnd.coerceIn(0, displayLength)
        if (clampedStart >= clampedEnd) return null
        return clampedStart until clampedEnd
    }

    companion object {
        fun identity(length: Int): TextOffsetMapper {
            val safeLen = length.coerceAtLeast(0)
            val runs = if (safeLen > 0) {
                listOf(SpanRun(0, safeLen, 0, safeLen))
            } else {
                emptyList()
            }
            return TextOffsetMapper(safeLen, safeLen, runs)
        }
    }
}

data class NormalizedText(
    val displayText: String,
    val spokenText: String,
    val offsetMapper: TextOffsetMapper,
)

object TextNormalizer {

    private data class MappedText(
        val text: String,
        val runs: List<TextOffsetMapper.SpanRun>,
    ) {
        fun sliceRuns(curStart: Int, curEnd: Int, outOffset: Int): List<TextOffsetMapper.SpanRun> {
            if (curStart >= curEnd) return emptyList()
            val result = ArrayList<TextOffsetMapper.SpanRun>()
            for (run in runs) {
                if (run.outEnd <= curStart) continue
                if (run.outStart >= curEnd) break
                val ovStart = maxOf(curStart, run.outStart)
                val ovEnd = minOf(curEnd, run.outEnd)
                if (ovStart >= ovEnd) continue

                val outStart = outOffset + (ovStart - curStart)
                val outEnd = outOffset + (ovEnd - curStart)
                val srcStart: Int
                val srcEnd: Int
                if (run.isPureInsertion) {
                    srcStart = run.srcStart
                    srcEnd = run.srcEnd
                } else if (run.isOneToOne) {
                    srcStart = run.srcStart + (ovStart - run.outStart)
                    srcEnd = run.srcStart + (ovEnd - run.outStart)
                } else {
                    srcStart = run.srcStart
                    srcEnd = run.srcEnd
                }
                result += TextOffsetMapper.SpanRun(outStart, outEnd, srcStart, srcEnd)
            }
            return result
        }

        fun sourceSpanForRange(curStart: Int, curEnd: Int): Pair<Int, Int>? {
            var minSrc = Int.MAX_VALUE
            var maxSrc = Int.MIN_VALUE
            for (run in runs) {
                if (run.outEnd <= curStart) continue
                if (run.outStart >= curEnd) break
                if (run.isPureInsertion) continue
                val ovStart = maxOf(curStart, run.outStart)
                val ovEnd = minOf(curEnd, run.outEnd)
                if (ovStart >= ovEnd) continue
                val s0: Int
                val s1: Int
                if (run.isOneToOne) {
                    s0 = run.srcStart + (ovStart - run.outStart)
                    s1 = run.srcStart + (ovEnd - run.outStart)
                } else {
                    s0 = run.srcStart
                    s1 = run.srcEnd
                }
                if (s0 < minSrc) minSrc = s0
                if (s1 > maxSrc) maxSrc = s1
            }
            return if (minSrc != Int.MAX_VALUE && minSrc < maxSrc) minSrc to maxSrc else null
        }

        fun anchorSourceOffset(curPos: Int): Int {
            for (run in runs) {
                if (curPos <= run.outStart) return run.srcStart
                if (curPos < run.outEnd) {
                    return if (run.isOneToOne) {
                        run.srcStart + (curPos - run.outStart)
                    } else {
                        run.srcStart
                    }
                }
            }
            return runs.lastOrNull()?.srcEnd ?: 0
        }
    }

    private class MappedBuilder(private val prev: MappedText) {
        private val sb = StringBuilder(prev.text.length + 16)
        private val outRuns = ArrayList<TextOffsetMapper.SpanRun>(prev.runs.size + 8)

        fun keep(curStart: Int, curEnd: Int) {
            if (curStart >= curEnd) return
            val outOffset = sb.length
            sb.append(prev.text, curStart, curEnd)
            appendRunsCoalesced(prev.sliceRuns(curStart, curEnd, outOffset))
        }

        fun replace(curStart: Int, curEnd: Int, replacement: String) {
            if (replacement.isEmpty()) return
            val outStart = sb.length
            sb.append(replacement)
            val outEnd = sb.length
            val srcSpan = prev.sourceSpanForRange(curStart, curEnd)
            val run = if (srcSpan != null) {
                TextOffsetMapper.SpanRun(outStart, outEnd, srcSpan.first, srcSpan.second)
            } else {
                val anchor = prev.anchorSourceOffset(curStart)
                TextOffsetMapper.SpanRun(outStart, outEnd, anchor, anchor)
            }
            appendRunCoalesced(run)
        }

        fun insert(insertedText: String, curAnchor: Int) {
            if (insertedText.isEmpty()) return
            val outStart = sb.length
            sb.append(insertedText)
            val outEnd = sb.length
            val anchor = prev.anchorSourceOffset(curAnchor)
            appendRunCoalesced(TextOffsetMapper.SpanRun(outStart, outEnd, anchor, anchor))
        }

        fun build(): MappedText = MappedText(sb.toString(), outRuns)

        private fun appendRunsCoalesced(runs: List<TextOffsetMapper.SpanRun>) {
            for (r in runs) appendRunCoalesced(r)
        }

        private fun appendRunCoalesced(run: TextOffsetMapper.SpanRun) {
            val prevRun = outRuns.lastOrNull()
            if (prevRun != null &&
                prevRun.outEnd == run.outStart &&
                prevRun.isOneToOne &&
                run.isOneToOne &&
                prevRun.srcEnd == run.srcStart
            ) {
                outRuns[outRuns.lastIndex] = prevRun.copy(
                    outEnd = run.outEnd,
                    srcEnd = run.srcEnd,
                )
            } else if (prevRun != null &&
                prevRun.outEnd == run.outStart &&
                prevRun.isPureInsertion &&
                run.isPureInsertion &&
                prevRun.srcStart == run.srcStart
            ) {
                outRuns[outRuns.lastIndex] = prevRun.copy(outEnd = run.outEnd)
            } else {
                outRuns += run
            }
        }
    }

    fun normalize(
        displayText: String,
        isHeading: Boolean = false,
    ): NormalizedText {
        if (displayText.isEmpty()) {
            return NormalizedText(
                displayText = displayText,
                spokenText = "",
                offsetMapper = TextOffsetMapper.identity(0),
            )
        }

        var state = MappedText(
            text = displayText,
            runs = listOf(TextOffsetMapper.SpanRun(0, displayText.length, 0, displayText.length)),
        )

        // 1. Typography, invisible chars, curly quotes, fullwidth CJK punctuation
        state = normalizeCharacters(state)

        // 2. Strip bracketed/angle-bracket pause & audio tags
        state = transformMatches(state, BRACKET_PAUSE_TAG_REGEX) { b, m ->
            b.insert(" ", m.range.first)
        }
        state = transformMatches(state, ANGLE_AUDIO_TAG_REGEX) { b, m ->
            b.insert(" ", m.range.first)
        }

        // 3. Unwrap Markdown links/images [label](url) -> label (1:1 offset mapping)
        state = transformMatches(state, MARKDOWN_LINK_REGEX) { b, m ->
            val labelGroup = m.groups[1]
            if (labelGroup != null) {
                b.keep(labelGroup.range.first, labelGroup.range.last + 1)
            }
        }

        // 4. Condense bare URLs https://host/path... -> host
        state = transformMatches(state, BARE_URL_REGEX) { b, m ->
            val hostGroup = m.groups[1] ?: return@transformMatches
            var hostStart = hostGroup.range.first
            var hostEnd = hostGroup.range.last + 1
            val pathGroup = m.groups[2]
            if (pathGroup == null) {
                while (hostEnd > hostStart && state.text[hostEnd - 1] in TRAILING_URL_PUNCTUATION) {
                    hostEnd--
                }
                b.keep(hostStart, hostEnd)
                if (hostEnd < hostGroup.range.last + 1) {
                    b.keep(hostEnd, hostGroup.range.last + 1)
                }
            } else {
                b.keep(hostStart, hostEnd)
                val pathEnd = pathGroup.range.last + 1
                var trimmedPathEnd = pathEnd
                while (trimmedPathEnd > pathGroup.range.first &&
                    state.text[trimmedPathEnd - 1] in TRAILING_URL_PUNCTUATION
                ) {
                    trimmedPathEnd--
                }
                if (trimmedPathEnd < pathEnd) {
                    b.keep(trimmedPathEnd, pathEnd)
                }
            }
        }

        // 5. Strip ATX heading prefixes, unordered list prefixes, code fences, inline code, bold/italic
        state = transformMatches(state, ATX_HEADING_REGEX) { _, _ -> }
        state = transformMatches(state, BULLET_PREFIX_REGEX) { _, _ -> }
        state = transformMatches(state, CODE_FENCE_REGEX) { b, m ->
            b.insert(" ", m.range.first)
        }
        state = transformMatches(state, INLINE_CODE_REGEX) { b, m ->
            val inner = m.groups[1]
            if (inner != null) {
                b.keep(inner.range.first, inner.range.last + 1)
            }
        }
        state = transformMatches(state, STRAY_BACKTICK_REGEX) { _, _ -> }
        state = transformMatches(state, DOUBLE_EMPHASIS_REGEX) { _, _ -> }
        state = transformMatches(state, SINGLE_ASTERISK_ITALIC_REGEX) { b, m ->
            val inner = m.groups[1]
            if (inner != null) {
                b.keep(inner.range.first, inner.range.last + 1)
            }
        }
        state = transformMatches(state, SINGLE_UNDERSCORE_ITALIC_REGEX) { b, m ->
            val inner = m.groups[1]
            if (inner != null) {
                b.keep(inner.range.first, inner.range.last + 1)
            }
        }

        // 6. ALL-CAPS headings (>2 words, keeping <=5-char acronyms like NASA/API) -> Sentence case
        state = normalizeAllCapsHeading(state, isHeading)

        // 7. Intra-identifier underscores (foo_bar -> foo bar) and interword slashes (A/B -> A slash B)
        state = transformMatches(state, INTRA_UNDERSCORE_REGEX) { b, m ->
            b.replace(m.range.first, m.range.last + 1, " ")
        }
        state = transformMatches(state, INTERWORD_SLASH_REGEX) { b, m ->
            b.insert(" slash ", m.range.first)
        }

        // 8. Em-dashes / spaced en-dashes -> ", ", ellipses -> ", " or ".", parenthetical asides -> ", ...,"
        state = transformMatches(state, DASH_SEPARATOR_REGEX) { b, m ->
            val atBoundary = m.range.first == 0 || m.range.last + 1 == state.text.length
            if (atBoundary) {
                b.insert(" ", m.range.first)
            } else {
                b.insert(", ", m.range.first)
            }
        }
        state = transformMatches(state, ELLIPSIS_REGEX) { b, m ->
            val afterEnd = m.range.last + 1
            val rest = state.text.substring(afterEnd).trimStart()
            val isSentenceEnd = rest.isEmpty() || rest.first().isUpperCase()
            if (isSentenceEnd) {
                b.insert(".", m.range.first)
            } else {
                b.insert(", ", m.range.first)
            }
        }
        state = transformMatches(state, PARENTHETICAL_REGEX) { b, m ->
            val innerGroup = m.groups[1] ?: return@transformMatches
            val rawInner = innerGroup.value
            val trimmed = rawInner.trim()
            val nonYearLongAside = trimmed.length > 3 && !YEAR_TOKEN_REGEX.matches(trimmed)
            if (!nonYearLongAside) {
                b.keep(m.range.first, m.range.last + 1)
            } else {
                val leadTrim = rawInner.indexOf(trimmed)
                val innerStart = innerGroup.range.first + leadTrim
                val innerEnd = innerStart + trimmed.length

                val before = state.text.substring(0, m.range.first).trimEnd()
                val after = state.text.substring(m.range.last + 1).trimStart()
                val needLeadingComma = before.isNotEmpty() && before.last() !in ",.;:!?"
                val needTrailingComma = after.isNotEmpty() && after.first() !in ".,;:!?)]"

                if (needLeadingComma) {
                    b.insert(", ", m.range.first)
                }
                b.keep(innerStart, innerEnd)
                if (needTrailingComma) {
                    b.insert(",", m.range.last + 1)
                }
            }
        }

        // 9. Newlines -> sentence breaks, collapse whitespace, clean spacing before punctuation
        state = transformMatches(state, NEWLINE_BREAK_REGEX) { b, m ->
            b.insert(". ", m.range.first)
        }
        state = collapseWhitespaceAndPunctuation(state)

        // 10. Ensure terminal punctuation (.!?) at the end of non-empty spoken text
        state = ensureTerminalPunctuation(state)

        val mapper = TextOffsetMapper(
            displayLength = displayText.length,
            spokenLength = state.text.length,
            runs = state.runs,
        )
        return NormalizedText(
            displayText = displayText,
            spokenText = state.text,
            offsetMapper = mapper,
        )
    }

    private fun normalizeCharacters(prev: MappedText): MappedText {
        val text = prev.text
        var needsWork = false
        for (ch in text) {
            if (ch == '\u00AD' || ch in ZERO_WIDTH_CHARS || ch in CHAR_REPLACEMENTS) {
                needsWork = true
                break
            }
        }
        if (!needsWork) return prev

        val builder = MappedBuilder(prev)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            when {
                ch == '\u00AD' || ch in ZERO_WIDTH_CHARS -> {
                    // drop
                }
                ch in CHAR_REPLACEMENTS -> {
                    builder.replace(i, i + 1, CHAR_REPLACEMENTS.getValue(ch).toString())
                }
                else -> {
                    val start = i
                    while (i + 1 < text.length) {
                        val next = text[i + 1]
                        if (next == '\u00AD' || next in ZERO_WIDTH_CHARS || next in CHAR_REPLACEMENTS) break
                        i++
                    }
                    builder.keep(start, i + 1)
                }
            }
            i++
        }
        return builder.build()
    }

    private fun transformMatches(
        prev: MappedText,
        regex: Regex,
        onMatch: (MappedBuilder, MatchResult) -> Unit,
    ): MappedText {
        val matches = regex.findAll(prev.text).toList()
        if (matches.isEmpty()) return prev
        val builder = MappedBuilder(prev)
        var cursor = 0
        for (m in matches) {
            if (m.range.first < cursor) continue
            builder.keep(cursor, m.range.first)
            onMatch(builder, m)
            cursor = m.range.last + 1
        }
        builder.keep(cursor, prev.text.length)
        return builder.build()
    }

    private fun normalizeAllCapsHeading(prev: MappedText, isHeading: Boolean): MappedText {
        val text = prev.text
        val words = ASCII_WORD_REGEX.findAll(text).toList()
        if (words.size <= 2) return prev

        var hasLetter = false
        for (ch in text) {
            if (ch.isLetter()) {
                hasLetter = true
                if (!ch.isUpperCase()) return prev
            }
        }
        if (!hasLetter) return prev
        if (!isHeading && words.count { it.value.length >= 2 } < 3) return prev

        val builder = MappedBuilder(prev)
        var cursor = 0
        for ((wordIdx, match) in words.withIndex()) {
            builder.keep(cursor, match.range.first)
            val word = match.value
            val isAcronym = isShortAcronym(word)
            val replacement = when {
                isAcronym -> word
                word == "I" -> "I"
                wordIdx == 0 -> word.lowercase(Locale.US).replaceFirstChar { it.titlecase(Locale.US) }
                else -> word.lowercase(Locale.US)
            }
            if (replacement == word) {
                builder.keep(match.range.first, match.range.last + 1)
            } else {
                builder.replace(match.range.first, match.range.last + 1, replacement)
            }
            cursor = match.range.last + 1
        }
        builder.keep(cursor, text.length)
        return builder.build()
    }

    private fun isShortAcronym(word: String): Boolean {
        if (word.length > 5) return false
        if (word in KNOWN_ACRONYMS) return true
        if (word in COMMON_SHORT_UPPERCASE_WORDS) return false
        return word.length >= 2 && word.none { it in VOWELS }
    }

    private fun collapseWhitespaceAndPunctuation(prev: MappedText): MappedText {
        var state = transformMatches(prev, WHITESPACE_RUN_REGEX) { b, m ->
            val value = m.value
            if (value == " ") {
                b.keep(m.range.first, m.range.last + 1)
            } else {
                b.insert(" ", m.range.first)
            }
        }
        state = transformMatches(state, SPACE_BEFORE_PUNCT_REGEX) { b, m ->
            val punct = m.groups[1]
            if (punct != null) {
                b.keep(punct.range.first, punct.range.last + 1)
            }
        }
        state = transformMatches(state, DUPLICATE_COMMA_PUNCT_REGEX) { b, m ->
            val second = m.groups[1]
            if (second != null) {
                b.keep(second.range.first, second.range.last + 1)
            }
        }
        // Trim leading/trailing whitespace
        val text = state.text
        var start = 0
        var end = text.length
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start > 0 || end < text.length) {
            val builder = MappedBuilder(state)
            builder.keep(start, end)
            state = builder.build()
        }
        return state
    }

    private fun ensureTerminalPunctuation(prev: MappedText): MappedText {
        val text = prev.text
        if (text.isEmpty()) return prev

        var inspectIdx = text.lastIndex
        while (inspectIdx >= 0 && text[inspectIdx] in CLOSING_ENCLOSURES) {
            inspectIdx--
        }
        if (inspectIdx < 0) return prev

        val lastSignificant = text[inspectIdx]
        if (lastSignificant == '.' || lastSignificant == '!' || lastSignificant == '?') {
            return prev
        }

        val builder = MappedBuilder(prev)
        if (inspectIdx == text.lastIndex && (lastSignificant == ',' || lastSignificant == ';' || lastSignificant == ':')) {
            builder.keep(0, text.lastIndex)
            builder.insert(".", text.lastIndex)
        } else {
            builder.keep(0, text.length)
            builder.insert(".", text.length)
        }
        return builder.build()
    }

    private val ZERO_WIDTH_CHARS = setOf('\u200B', '\u200C', '\u200D', '\uFEFF')
    private val TRAILING_URL_PUNCTUATION = setOf('.', ',', '!', '?', ';', ':', ')', ']')
    private val CLOSING_ENCLOSURES = setOf('"', '\'', ')', ']')
    private val VOWELS = setOf('A', 'E', 'I', 'O', 'U', 'Y')

    private val CHAR_REPLACEMENTS: Map<Char, Char> = mapOf(
        '\u00A0' to ' ',
        '\u3000' to ' ',
        '\u201C' to '"',
        '\u201D' to '"',
        '\u2018' to '\'',
        '\u2019' to '\'',
        '\u300C' to '"',
        '\u300D' to '"',
        '\u300E' to '"',
        '\u300F' to '"',
        '\u3002' to '.',
        '\uFF0C' to ',',
        '\u3001' to ',',
        '\uFF01' to '!',
        '\uFF1F' to '?',
        '\uFF1A' to ':',
        '\uFF1B' to ';',
        '\uFF08' to '(',
        '\uFF09' to ')',
        '\u3010' to '[',
        '\u3011' to ']',
    )

    private val BRACKET_PAUSE_TAG_REGEX = Regex(
        """\[\s*(?:short|medium|long)?\s*pause\s*]""",
        RegexOption.IGNORE_CASE,
    )
    private val ANGLE_AUDIO_TAG_REGEX = Regex(
        """<\s*/?\s*(?:(?:short|medium|long)?\s*pause|sigh|laugh|gasp|uhm|break\b[^>]*)\s*>""",
        RegexOption.IGNORE_CASE,
    )
    private val MARKDOWN_LINK_REGEX = Regex("""!?\[([^\]]+)]\(([^)]+)\)""")
    private val BARE_URL_REGEX = Regex("""https?://([A-Za-z0-9.-]+(?::\d+)?)([/?#][^\s)\]]*)?""")
    private val ATX_HEADING_REGEX = Regex("""(?m)^\s{0,3}#{1,6}\s+""")
    private val BULLET_PREFIX_REGEX = Regex("""(?m)^\s*[-*+]\s+""")
    private val CODE_FENCE_REGEX = Regex("""```""")
    private val INLINE_CODE_REGEX = Regex("""`([^`\n]+)`""")
    private val STRAY_BACKTICK_REGEX = Regex("""`""")
    private val DOUBLE_EMPHASIS_REGEX = Regex("""\*\*|__|~~""")
    private val SINGLE_ASTERISK_ITALIC_REGEX = Regex("""(?<!\*)\*([^*\n]+?)\*(?!\*)""")
    private val SINGLE_UNDERSCORE_ITALIC_REGEX = Regex("""(?<![\p{L}\p{N}])_([^_\n]+?)_(?![\p{L}\p{N}])""")
    private val INTRA_UNDERSCORE_REGEX = Regex("""(?<=[\p{L}\p{N}])_(?=[\p{L}\p{N}])""")
    private val INTERWORD_SLASH_REGEX = Regex("""(?<=[\p{L}\p{N}])/(?=[\p{L}])|(?<=[\p{L}])/(?=[\p{L}\p{N}])""")
    private val DASH_SEPARATOR_REGEX = Regex("""\s*(?:\u2014|\u2015|--)\s*|\s+\u2013\s+""")
    private val ELLIPSIS_REGEX = Regex("""\u2026|\.\.\.""")
    private val PARENTHETICAL_REGEX = Regex("""\(([^()\n]+)\)""")
    private val YEAR_TOKEN_REGEX = Regex("""^\d{4}s?$""")
    private val ASCII_WORD_REGEX = Regex("""[A-Za-z]+""")
    private val NEWLINE_BREAK_REGEX = Regex("""(?<=[\p{L}\p{N})])\h*\n+\s*""")
    private val WHITESPACE_RUN_REGEX = Regex("""\s+""")
    private val SPACE_BEFORE_PUNCT_REGEX = Regex("""\h+([.!?,;:])""")
    private val DUPLICATE_COMMA_PUNCT_REGEX = Regex("""\s*,\s*([.,;!?])""")

    private val KNOWN_ACRONYMS = setOf(
        "AI", "UI", "UX", "OS", "IO", "IP", "ID", "OK", "US", "UK", "EU", "UN",
        "API", "URL", "URI", "USB", "CPU", "GPU", "RAM", "ROM", "SSD", "CLI", "SDK",
        "IDE", "APK", "JVM", "DOM", "HAL", "TTS", "STT", "LLM", "OCR", "PCM", "WAV",
        "AAC", "MP3", "FLAC", "JSON", "HTTP", "HTTPS", "HTML", "CSS", "XML", "SQL",
        "SSH", "TLS", "SSL", "DNS", "TCP", "UDP", "GPS", "BLE", "NFC", "WIFI", "LTE",
        "NASA", "NATO", "FAA", "FBI", "CIA", "AOSP", "ADB", "ISO", "UTC", "GMT", "PDF",
    )

    private val COMMON_SHORT_UPPERCASE_WORDS = setOf(
        "A", "I", "AN", "AS", "AT", "BE", "BY", "DO", "GO", "HE", "IF", "IN", "IS", "IT",
        "ME", "MY", "NO", "OF", "ON", "OR", "SO", "TO", "UP", "WE",
        "ALL", "AND", "ARE", "BUT", "CAN", "DAY", "FOR", "GET", "HAD", "HAS", "HER", "HIM",
        "HIS", "HOW", "ITS", "LET", "MAY", "NEW", "NOT", "NOW", "OFF", "OLD", "ONE", "OUR",
        "OUT", "OWN", "PUT", "RUN", "SAY", "SEE", "SET", "SHE", "THE", "TOO", "TOP", "TRY",
        "TWO", "USE", "VIA", "WAR", "WAS", "WAY", "WHO", "WHY", "WIN", "YES", "YET", "YOU",
        "ALSO", "BACK", "BEEN", "BEST", "BOTH", "CALL", "CAME", "CASE", "CITY", "CODE", "COME",
        "CORE", "DATA", "DEEP", "DOES", "DONE", "DOWN", "EACH", "EVEN", "EVER", "FACE", "FACT",
        "FAST", "FILE", "FIND", "FIVE", "FORM", "FOUR", "FREE", "FROM", "FULL", "GAME", "GAVE",
        "GIVE", "GOOD", "GROW", "HAND", "HARD", "HAVE", "HEAD", "HELP", "HERE", "HIGH", "HOME",
        "IDEA", "INFO", "INTO", "ITEM", "JUST", "KEEP", "KIND", "KNOW", "LAST", "LATE", "LEAD",
        "LEFT", "LESS", "LIFE", "LINE", "LINK", "LIST", "LIVE", "LONG", "LOOK", "LOST", "LOTS",
        "MADE", "MAKE", "MANY", "MEAN", "MIND", "MODE", "MORE", "MOST", "MOVE", "MUCH", "MUST",
        "NAME", "NEAR", "NEED", "NEXT", "NONE", "NOTE", "ONLY", "OPEN", "OVER", "PAGE", "PART",
        "PAST", "PATH", "PLAN", "PLAY", "POST", "PUSH", "READ", "REAL", "REST", "RULE", "SAFE",
        "SAID", "SAME", "SAVE", "SELF", "SEND", "SHOW", "SIDE", "SIGN", "SITE", "SIZE", "SLOW",
        "SOME", "SOON", "STEP", "STOP", "SUCH", "SURE", "TAKE", "TALK", "TASK", "TEAM", "TELL",
        "TERM", "TEST", "TEXT", "THAN", "THAT", "THEM", "THEN", "THEY", "THIS", "TIME", "TOOL",
        "TRUE", "TURN", "TYPE", "UNIT", "UPON", "USED", "USER", "USES", "VERY", "VIEW", "WAIT",
        "WANT", "WEEK", "WELL", "WENT", "WERE", "WHAT", "WHEN", "WILL", "WITH", "WORD", "WORK",
        "YEAR", "YOUR", "ZERO", "ABOUT", "AFTER", "AGAIN", "BEING", "BELOW", "BUILD", "CHECK",
        "CLEAN", "CLEAR", "CLOSE", "COULD", "COUNT", "DAILY", "EARLY", "EMPTY", "ENTRY", "EVERY",
        "FIRST", "FIXED", "FOUND", "FRESH", "FRONT", "FULLY", "GIVEN", "GOING", "GREAT", "GROUP",
        "GUIDE", "HEARD", "HUMAN", "IMAGE", "INDEX", "INNER", "INPUT", "ISSUE", "LARGE", "LATER",
        "LEARN", "LEVEL", "LIGHT", "LIMIT", "LOCAL", "LOGIC", "LOWER", "MAJOR", "MATCH", "MAYBE",
        "MEDIA", "MIGHT", "MINOR", "MODEL", "MONEY", "MONTH", "MUSIC", "NEVER", "NIGHT", "NOISE",
        "NORTH", "NOTES", "ORDER", "OTHER", "OUTER", "PAPER", "PARTS", "PAUSE", "PHASE", "PHONE",
        "PITCH", "PLACE", "PLAIN", "POINT", "POWER", "PRESS", "PRICE", "PRIOR", "PROOF", "QUICK",
        "QUIET", "RANGE", "RATIO", "READY", "RIGHT", "ROUND", "ROUTE", "RULES", "SCALE", "SCENE",
        "SCOPE", "SCORE", "SENSE", "SERVE", "SHARE", "SHEET", "SHIFT", "SHORT", "SHOWN", "SINCE",
        "SLICE", "SMALL", "SMART", "SOUND", "SOUTH", "SPACE", "SPEAK", "SPEED", "SPLIT", "STAGE",
        "START", "STATE", "STILL", "STOCK", "STORE", "STORY", "STUDY", "STYLE", "SUITE", "TABLE",
        "TAKEN", "TESTS", "THEIR", "THERE", "THESE", "THING", "THINK", "THIRD", "THOSE", "THREE",
        "TIMES", "TITLE", "TODAY", "TOOLS", "TOPIC", "TOTAL", "TOUCH", "TRACK", "TRADE", "TRAIN",
        "TREAT", "TREND", "TRIAL", "TRIED", "TRIES", "TRUST", "TRUTH", "TWICE", "UNDER", "UNITY",
        "UNTIL", "UPPER", "USAGE", "USERS", "USING", "USUAL", "VALID", "VALUE", "VIDEO", "VIEWS",
        "VOICE", "WATCH", "WATER", "WHERE", "WHICH", "WHILE", "WHITE", "WHOLE", "WHOSE", "WOMAN",
        "WOMEN", "WORDS", "WORKS", "WORLD", "WORTH", "WOULD", "WRITE", "WRONG", "WROTE", "YEARS",
        "YOUNG",
    )
}
