package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SentenceSplitterAndNanoTest {

    @Test
    fun splitsBlocksIntoMonotonicSentencesWithGlobalOffsets() {
        val blocks = listOf(
            ExtractedBlock(id = 0, text = "Field Notes on Audio", isHeading = true),
            ExtractedBlock(
                id = 1,
                text = "First sentence ends here. Second sentence follows immediately! Does a third work?",
                isHeading = false,
            ),
        )

        val segments = SentenceSplitter.splitBlocks(blocks, Locale.US)
        assertEquals(4, segments.size)
        assertEquals("Field Notes on Audio", segments[0].text)
        assertTrue(segments[0].isHeading)
        assertEquals("First sentence ends here.", segments[1].text)
        assertEquals("Second sentence follows immediately!", segments[2].text)
        assertEquals("Does a third work?", segments[3].text)

        for (i in 1 until segments.size) {
            assertTrue(segments[i].globalCharStart > segments[i - 1].globalCharEnd)
            assertEquals(segments[i].text.length, segments[i].length)
        }
    }

    @Test
    fun guardsAbbreviationsDecimalsVersionsQuotesAndNewlines() {
        val text = "Dr. Smith and Prof. Lee met Mrs. Chen vs. Mr. Brown at U.S. HQ, e.g. Room 2, i.e. Lab Two. " +
            "J. K. Rowling reviewed Fig. 3 on v1.2.4 at 3.14 seconds. \"Wait!\" she said. \"Stop!\" He ran."
        val sentences = SentenceSplitter.splitParagraph(text, Locale.US)

        assertEquals(5, sentences.size)
        assertTrue(sentences[0].startsWith("Dr. Smith"))
        assertTrue(sentences[0].contains("e.g. Room 2, i.e. Lab Two."))
        assertTrue(sentences[1].startsWith("J. K. Rowling"))
        assertTrue(sentences[1].contains("v1.2.4 at 3.14"))
        assertEquals("\"Wait!\" she said.", sentences[2])
        assertEquals("\"Stop!\"", sentences[3])
        assertEquals("He ran.", sentences[4])

        val multiline = "Section Heading\nFirst sentence here. Second sentence here."
        assertEquals(
            "Section Heading.\nFirst sentence here. Second sentence here.",
            SentenceSplitter.ensureLineTerminalPunctuation(multiline),
        )
        val lineSplit = SentenceSplitter.splitParagraph(multiline, Locale.US)
        assertEquals(listOf("Section Heading", "First sentence here.", "Second sentence here."), lineSplit)
    }

    @Test
    fun splitsOversizedUnpunctuatedBlockSafelyUnderMaxSpeechInputLength() {
        val longUnpunctuated = List(900) { "word$it" }.joinToString(" ")
        assertTrue(longUnpunctuated.length > SentenceSplitter.MAX_SPEECH_INPUT_CHARS)

        val segments = SentenceSplitter.splitBlocks(
            listOf(ExtractedBlock(id = 0, text = longUnpunctuated)),
            Locale.US,
        )
        assertTrue(segments.size >= 2)
        for (seg in segments) {
            assertTrue("Segment exceeded 3900 chars: ${seg.text.length}", seg.text.length < SentenceSplitter.MAX_SPEECH_INPUT_CHARS)
        }
        assertEquals(longUnpunctuated, segments.joinToString(" ") { it.text })
    }

    @Test
    fun readability4jParsesHtmlArticleCleanly() {
        val html = """
            <html>
              <head><title>Deep Reading Mode</title></head>
              <body>
                <nav><a href="/home">Home</a> <a href="/about">About</a></nav>
                <article>
                  <h1>Deep Reading Mode</h1>
                  <p>Modern mobile browsers carry heavy navigation chrome and cookie overlays that distract readers.</p>
                  <p>Extracting the core prose allows continuous spoken playback with clean sentence boundaries.</p>
                </article>
                <footer>Copyright 2026 Example News</footer>
              </body>
            </html>
        """.trimIndent()

        val doc = ShareUrlExtractor.parseHtmlToDocument("https://example.com/article", html)
        assertEquals("Deep Reading Mode", doc.title)
        assertEquals("example.com", doc.sourceLabel)
        assertTrue(doc.blocks.any { it.text.contains("Modern mobile browsers") })
        assertTrue(doc.blocks.any { it.text.contains("Extracting the core prose") })
    }

    @Test
    fun extractsFirstHttpUrlFromSharePayload() {
        assertEquals(
            "https://example.com/post/42?ref=share",
            ShareUrlExtractor.extractFirstHttpUrl("Check this out: https://example.com/post/42?ref=share."),
        )
        assertNull(ShareUrlExtractor.extractFirstHttpUrl("Just plain shared prose with no links."))
    }

    @Test
    fun nanoBlockFilterChunksAndParsesIdsSafely() {
        val blocks = (0 until 15).map { idx ->
            ExtractedBlock(id = idx, text = "Block $idx " + "word ".repeat(180))
        }
        val chunks = NanoBlockFilter.chunkBlocksForPrompt(blocks, maxChunkChars = 3_000)
        assertTrue(chunks.size >= 3)
        assertEquals(blocks.size, chunks.sumOf { it.size })

        val valid = setOf(0, 1, 2, 3, 4, 5)
        assertEquals(setOf(1, 4), NanoBlockFilter.parseDropIds("Boilerplate blocks: [1, 4, 99]", valid))
        assertEquals(emptySet<Int>(), NanoBlockFilter.parseDropIds("[]", valid))
        assertNull(NanoBlockFilter.parseDropIds("No JSON array returned", valid))

        val dropped = NanoBlockFilter.parseDropIds("[1, 4]", valid)!!
        val keptTail = valid - dropped
        assertEquals(setOf(0, 2, 3, 5), keptTail)
    }

    @Test
    fun ocrDistillerFiltersEdgeBarsAndDetectsHeadings() {
        val candidates = listOf(
            OcrBlockCandidate("12:45", 20, 10, 150, 50, 30f),
            OcrBlockCandidate("Chapter One: Signals", 60, 220, 900, 300, 62f),
            OcrBlockCandidate("This body paragraph sits comfortably in the middle of the screen.", 60, 360, 1000, 500, 36f),
            OcrBlockCandidate("Back", 80, 2320, 200, 2380, 32f),
        )

        val blocks = ScreenOcrExtractor.distillOcrBlocks(candidates, imageHeight = 2400)
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].isHeading)
        assertEquals("Chapter One: Signals", blocks[0].text)
        assertNotNull(blocks[1])
    }
}
