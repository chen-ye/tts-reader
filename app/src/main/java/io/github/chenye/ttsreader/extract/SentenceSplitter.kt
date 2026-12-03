package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.SentenceSegment
import java.text.BreakIterator
import java.util.Locale

object SentenceSplitter {

    fun splitBlocks(
        blocks: List<ExtractedBlock>,
        locale: Locale = Locale.getDefault(),
    ): List<SentenceSegment> {
        if (blocks.isEmpty()) return emptyList()

        val segments = mutableListOf<SentenceSegment>()
        var globalCursor = 0

        for (block in blocks) {
            val cleanBlock = normalizeWhitespace(block.text)
            if (cleanBlock.isEmpty()) continue

            val sentences = if (block.isHeading) {
                listOf(cleanBlock)
            } else {
                splitParagraph(cleanBlock, locale)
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

    fun splitParagraph(
        paragraph: String,
        locale: Locale = Locale.getDefault(),
    ): List<String> {
        val text = normalizeWhitespace(paragraph)
        if (text.isEmpty()) return emptyList()

        val iterator = BreakIterator.getSentenceInstance(locale)
        iterator.setText(text)
        val out = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val slice = text.substring(start, end).trim()
            if (slice.isNotEmpty()) {
                out += slice
            }
            start = end
            end = iterator.next()
        }
        return if (out.isEmpty()) listOf(text) else out
    }

    fun splitPlainTextToBlocks(rawText: String): List<ExtractedBlock> {
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()

        val rawParagraphs = normalized.split(Regex("\\n\\s*\\n+"))
            .flatMap { chunk ->
                val trimmed = chunk.trim()
                if (trimmed.length > 600 && trimmed.contains('\n')) {
                    trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
                } else {
                    listOf(trimmed)
                }
            }
            .map { normalizeWhitespace(it) }
            .filter { it.isNotEmpty() }

        return rawParagraphs.mapIndexed { index, text ->
            val isHeading = index == 0 &&
                text.length in 4..100 &&
                !text.endsWith('.') &&
                !text.endsWith('!') &&
                !text.endsWith('?')
            ExtractedBlock(
                id = index,
                text = text,
                isHeading = isHeading,
            )
        }
    }

    private fun normalizeWhitespace(input: String): String {
        return input.replace(Regex("\\s+"), " ").trim()
    }
}
