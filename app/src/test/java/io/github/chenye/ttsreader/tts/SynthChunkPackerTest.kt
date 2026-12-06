package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.extract.SentenceSplitter
import io.github.chenye.ttsreader.model.SentenceSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SynthChunkPackerTest {

    @Test
    fun toggleOffProducesOneToOneSentenceChunks() {
        val blocks = listOf(
            ExtractedBlock(0, "Heading One", isHeading = true),
            ExtractedBlock(1, "First short sentence. Second short sentence. Third short sentence."),
        )
        val segments = SentenceSplitter.splitBlocks(blocks, Locale.US)
        val chunks = SynthChunkPacker.pack(
            segments = segments,
            startIndex = 0,
            breathGroupEnabled = false,
            targetChunkChars = 360,
        )

        assertEquals(segments.size, chunks.size)
        for (i in segments.indices) {
            assertEquals(1, chunks[i].sentenceSpans.size)
            assertEquals(segments[i].index, chunks[i].firstSegmentIndex)
            assertEquals(segments[i].isHeading, chunks[i].isHeading)
            assertEquals(segments[i].blockId, chunks[i].blockIndex)
        }
        assertEquals("Heading One.", chunks[0].spokenText)
    }

    @Test
    fun asymmetricColdStartKeepsStartChunkSingleSentenceAndPacksWithinParagraphs() {
        val segments = listOf(
            SentenceSegment(0, 0, "Article Title", isHeading = true, 0, 13),
            SentenceSegment(1, 1, "Sentence one in paragraph one.", isHeading = false, 14, 44),
            SentenceSegment(2, 1, "Sentence two in paragraph one.", isHeading = false, 45, 75),
            SentenceSegment(3, 1, "Sentence three in paragraph one.", isHeading = false, 76, 108),
            SentenceSegment(4, 2, "Subheading Here", isHeading = true, 109, 124),
            SentenceSegment(5, 3, "Paragraph two sentence one.", isHeading = false, 125, 152),
            SentenceSegment(6, 3, "Paragraph two sentence two.", isHeading = false, 153, 180),
        )

        // Start from index 1 -> chunk containing 1 MUST be 1 sentence; 2+3 pack together; heading 4 stays isolated; 5+6 pack together
        val chunks = SynthChunkPacker.pack(
            segments = segments,
            startIndex = 1,
            breathGroupEnabled = true,
            targetChunkChars = 360,
        )

        assertEquals(5, chunks.size)
        assertEquals(0..0, chunks[0].segmentRange)
        assertTrue(chunks[0].isHeading)
        assertEquals(1..1, chunks[1].segmentRange) // fast TTFB cold start = 1 sentence
        assertEquals(2..3, chunks[2].segmentRange) // packed within block 1
        assertEquals(4..4, chunks[3].segmentRange) // heading never merged
        assertTrue(chunks[3].isHeading)
        assertEquals(5..6, chunks[4].segmentRange) // packed within block 3
    }

    @Test
    fun capsMergedBreathGroupsAt150CharsAndKeepsSingleLongSentencesIntact() {
        assertEquals(150, SynthChunkPacker.DEFAULT_TARGET_CHUNK_CHARS)
        assertEquals(150, SynthChunkPacker.HARD_MAX_CHUNK_CHARS)

        // Short sentences (45 chars each) merge up to <= 150 chars:
        // 45 + 1 + 45 = 91 <= 150; 91 + 1 + 45 = 137 <= 150; 137 + 1 + 45 = 183 > 150 -> splits!
        val s45a = "A".repeat(44) + "."
        val s45b = "B".repeat(44) + "."
        val s45c = "C".repeat(44) + "."
        val s45d = "D".repeat(44) + "."
        val shortSegments = listOf(
            SentenceSegment(0, 0, "Cold start.", false, 0, 11),
            SentenceSegment(1, 0, s45a, false, 12, 57),
            SentenceSegment(2, 0, s45b, false, 58, 103),
            SentenceSegment(3, 0, s45c, false, 104, 149),
            SentenceSegment(4, 0, s45d, false, 150, 195),
        )

        val defaultChunks = SynthChunkPacker.pack(
            segments = shortSegments,
            startIndex = 0,
            breathGroupEnabled = true,
        )
        assertEquals(3, defaultChunks.size)
        assertEquals(0..0, defaultChunks[0].segmentRange)
        assertEquals(1..3, defaultChunks[1].segmentRange)
        assertTrue(defaultChunks[1].spokenText.length <= 150)
        assertEquals(4..4, defaultChunks[2].segmentRange)

        // Even if a legacy caller passes targetChunkChars = 360 or 600, hard cap enforces <= 150
        val legacyTargetChunks = SynthChunkPacker.pack(
            segments = shortSegments,
            startIndex = 0,
            breathGroupEnabled = true,
            targetChunkChars = 600,
        )
        assertEquals(3, legacyTargetChunks.size)
        for (chunk in legacyTargetChunks) {
            assertTrue("Chunk ${chunk.chunkIndex} exceeded 150 chars: ${chunk.spokenText.length}", chunk.spokenText.length <= 150)
        }

        // Smaller target (e.g. 105) + short (<60) sentence overflow allowance (+30 -> 135):
        // s45a + " " + s45b = 91 <= 105; + " " + s45c = 137 > 135 -> splits!
        val smallerTargetChunks = SynthChunkPacker.pack(
            segments = shortSegments,
            startIndex = 0,
            breathGroupEnabled = true,
            targetChunkChars = 105,
        )
        assertEquals(3, smallerTargetChunks.size)
        assertEquals(0..0, smallerTargetChunks[0].segmentRange)
        assertEquals(1..2, smallerTargetChunks[1].segmentRange)
        assertEquals(3..4, smallerTargetChunks[2].segmentRange)

        // Single sentence > 150 chars MUST stay completely intact (never split mid-sentence),
        // and never merge with adjacent sentences.
        val longSentence240 = "This is a deliberately long single sentence that exceeds one hundred and fifty characters so that the packer must keep it whole without splitting mid-sentence while preventing it from merging with neighbors."
        assertTrue(longSentence240.length > 150)
        val mixedSegments = listOf(
            SentenceSegment(0, 0, "Cold start.", false, 0, 11),
            SentenceSegment(1, 0, s45a, false, 12, 57),
            SentenceSegment(2, 0, longSentence240, false, 58, 58 + longSentence240.length),
            SentenceSegment(3, 0, s45b, false, 59 + longSentence240.length, 59 + longSentence240.length + s45b.length),
        )
        val mixedChunks = SynthChunkPacker.pack(
            segments = mixedSegments,
            startIndex = 0,
            breathGroupEnabled = true,
            targetChunkChars = 150,
        )
        assertEquals(4, mixedChunks.size)
        assertEquals(0..0, mixedChunks[0].segmentRange)
        assertEquals(1..1, mixedChunks[1].segmentRange)
        assertEquals(2..2, mixedChunks[2].segmentRange)
        assertEquals(longSentence240, mixedChunks[2].spokenText)
        assertEquals(3..3, mixedChunks[3].segmentRange)
    }

    @Test
    fun mapsMultiSentenceWordMarkersAndZeroMarkerProportionalFallback() {
        val segments = listOf(
            SentenceSegment(0, 0, "Cold start.", false, 0, 11),
            SentenceSegment(1, 1, "Check [first link](https://example.com) now.", false, 12, 56),
            SentenceSegment(2, 1, "Then compare A/B results.", false, 57, 82),
        )
        val chunks = SynthChunkPacker.pack(
            segments = segments,
            startIndex = 0,
            breathGroupEnabled = true,
            targetChunkChars = 360,
        )
        assertEquals(2, chunks.size)
        val multiChunk = chunks[1]
        assertEquals(1..2, multiChunk.segmentRange)
        // spokenText: "Check first link now. Then compare A slash B results."
        val linkWordStart = multiChunk.spokenText.indexOf("link")
        val slashStart = multiChunk.spokenText.indexOf("slash")
        val resultsStart = multiChunk.spokenText.indexOf("results")

        val markers = listOf(
            WordMarker(frame = 100, charStart = linkWordStart, charEnd = linkWordStart + 4),
            WordMarker(frame = 400, charStart = slashStart, charEnd = slashStart + 5),
            WordMarker(frame = 600, charStart = resultsStart, charEnd = resultsStart + 7),
        )

        val pos1 = multiChunk.resolvePlaybackPosition(markers, frame = 120, totalFrames = 1000)
        assertEquals(1, pos1.segmentIndex)
        val range1 = pos1.activeWordRange
        assertNotNull(range1)
        assertEquals("link", segments[1].text.substring(range1!!.first, range1.last + 1))

        // Pure insertion "slash" in sentence 2 -> segmentIndex advances to 2, activeWordRange = null
        val pos2 = multiChunk.resolvePlaybackPosition(markers, frame = 450, totalFrames = 1000)
        assertEquals(2, pos2.segmentIndex)
        assertNull(pos2.activeWordRange)

        // Word "results" in sentence 2 -> maps cleanly back to "results" in display text
        val pos3 = multiChunk.resolvePlaybackPosition(markers, frame = 650, totalFrames = 1000)
        assertEquals(2, pos3.segmentIndex)
        val range3 = pos3.activeWordRange
        assertNotNull(range3)
        assertEquals("results", segments[2].text.substring(range3!!.first, range3.last + 1))

        // 0-marker engine fallback (Marmalade / Supertonic): proportional estimation
        val earlyPos = multiChunk.resolvePlaybackPosition(emptyList(), frame = 100, totalFrames = 1000)
        assertEquals(1, earlyPos.segmentIndex)
        assertNull(earlyPos.activeWordRange)

        val latePos = multiChunk.resolvePlaybackPosition(emptyList(), frame = 850, totalFrames = 1000)
        assertEquals(2, latePos.segmentIndex)
        assertNull(latePos.activeWordRange)

        // Proportional tap-to-jump offset into sentence 2 with 0 markers
        val jumpOffset = multiChunk.resolveByteOffsetForSentence(
            targetSegmentIndex = 2,
            markers = emptyList(),
            totalFrames = 1000,
            bytesPerFrame = 2,
        )
        assertTrue(jumpOffset > 0 && jumpOffset < 2000)
        assertFalse(jumpOffset % 2 != 0)

        // Before first marker frame: MUST return activeWordRange = null (never pre-highlight first word!)
        val beforeOnset = multiChunk.resolvePlaybackPosition(markers, frame = 0, totalFrames = 1000)
        assertEquals(1, beforeOnset.segmentIndex)
        assertEquals(0, beforeOnset.charOffsetInSentence)
        assertNull(beforeOnset.activeWordRange)
    }
}
