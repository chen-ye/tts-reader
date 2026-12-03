package io.github.chenye.ttsreader.model

import org.junit.Assert.assertEquals
import org.junit.Test

class TextProgressMapperTest {

    private val segments = listOf(
        SentenceSegment(0, 0, "First sentence is twenty.", false, 0, 25),
        SentenceSegment(1, 0, "Second sentence is also25.", false, 26, 52),
        SentenceSegment(2, 1, "Third sentence reaches seventy.", false, 53, 84),
        SentenceSegment(3, 1, "Fourth sentence.", false, 85, 101),
    )

    @Test
    fun mapsZeroAndHundredBoundariesCleanly() {
        assertEquals(0, TextProgressMapper.progressPercent(segments, 0, 0))
        assertEquals(100, TextProgressMapper.progressPercent(segments, 3, segments[3].text.length))
        assertEquals(0, TextProgressMapper.resolveSentenceForPercent(segments, 0L))
        assertEquals(3, TextProgressMapper.resolveSentenceForPercent(segments, 100L))
    }

    @Test
    fun mapsMidDocumentScrubPercentageToExpectedSentence() {
        val percentAtThirdStart = TextProgressMapper.progressPercent(segments, 2, 0)
        assertEquals(52, percentAtThirdStart)
        assertEquals(2, TextProgressMapper.resolveSentenceForPercent(segments, 55L))
        assertEquals(1, TextProgressMapper.resolveSentenceForPercent(segments, 30L))
    }

    @Test
    fun handlesEmptySegmentsGracefully() {
        assertEquals(0, TextProgressMapper.progressPercent(emptyList(), 0, 0))
        assertEquals(0, TextProgressMapper.resolveSentenceForPercent(emptyList(), 50L))
    }
}
