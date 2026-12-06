package io.github.chenye.ttsreader.ui

import io.github.chenye.ttsreader.service.PlaybackSnapshot
import io.github.chenye.ttsreader.tts.BufferingReason
import io.github.chenye.ttsreader.tts.PlaybackPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BottomPlayerBarStatusTest {

    @Test
    fun emptyDocumentShowsReadyStateWithoutRightLabel() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(),
            hasDocument = false,
            totalSegments = 0,
            displayPercent = 0,
        )

        assertEquals("Ready to read", presentation.leftText)
        assertFalse(presentation.leftIsPrimary)
        assertEquals("", presentation.rightText)
        assertEquals(SeekBarStatusTone.SECONDARY, presentation.rightTone)
        assertFalse(presentation.isBufferingRequired)
    }

    @Test
    fun pausedLoadedDocumentShowsPrimaryProgressAndSecondaryBuffer() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Paused(sentenceIndex = 0, byteOffset = 0),
                currentSentenceIndex = 0,
                progressPercent = 0,
                bufferedAheadMs = 0L,
                totalSentences = 4,
            ),
            hasDocument = true,
            totalSegments = 4,
            displayPercent = 0,
        )

        assertEquals("Sentence 1 of 4 · 0%", presentation.leftText)
        assertTrue(presentation.leftIsPrimary)
        assertEquals("0s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.SECONDARY, presentation.rightTone)
        assertFalse(presentation.isBufferingRequired)
    }

    @Test
    fun activePlaybackWithLookaheadBufferShowsSecondaryBufferSeconds() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Playing,
                currentSentenceIndex = 122,
                progressPercent = 42,
                bufferedAheadMs = 12_900L,
                totalSentences = 456,
            ),
            hasDocument = true,
            totalSegments = 456,
            displayPercent = 100,
        )

        assertEquals("Sentence 123 of 456 · 100%", presentation.leftText)
        assertTrue(presentation.leftIsPrimary)
        assertEquals("12s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.SECONDARY, presentation.rightTone)
        assertFalse(presentation.isBufferingRequired)
    }

    @Test
    fun bufferingPhaseMarksRightLabelNegativeWhileKeepingBufferSeconds() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall),
                currentSentenceIndex = 2,
                progressPercent = 50,
                bufferedAheadMs = 0L,
                totalSentences = 6,
            ),
            hasDocument = true,
            totalSegments = 6,
            displayPercent = 50,
        )

        assertEquals("Sentence 3 of 6 · 50%", presentation.leftText)
        assertEquals("0s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.NEGATIVE, presentation.rightTone)
        assertTrue(presentation.isBufferingRequired)
    }

    @Test
    fun playingWithZeroBufferMarksBufferingRequiredNegative() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Playing,
                currentSentenceIndex = 1,
                progressPercent = 25,
                bufferedAheadMs = 0L,
                totalSentences = 4,
            ),
            hasDocument = true,
            totalSegments = 4,
            displayPercent = 25,
        )

        assertEquals("Sentence 2 of 4 · 25%", presentation.leftText)
        assertEquals("0s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.NEGATIVE, presentation.rightTone)
        assertTrue(presentation.isBufferingRequired)
    }

    @Test
    fun errorPhaseOverridesBufferLabelWithNegativeTone() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Error("Unable to bind selected TTS engine"),
                currentSentenceIndex = 1,
                progressPercent = 30,
                bufferedAheadMs = 15_000L,
                totalSentences = 5,
            ),
            hasDocument = true,
            totalSegments = 5,
            displayPercent = 30,
        )

        assertEquals("Sentence 2 of 5 · 30%", presentation.leftText)
        assertTrue(presentation.leftIsPrimary)
        assertEquals("Unable to bind selected TTS engine", presentation.rightText)
        assertEquals(SeekBarStatusTone.NEGATIVE, presentation.rightTone)
        assertFalse(presentation.isBufferingRequired)
    }

    @Test
    fun completedPhaseShowsSecondaryBufferAndInactiveGetters() {
        val snapshot = PlaybackSnapshot(
            documentId = "doc-1",
            phase = PlaybackPhase.Completed(completionToken = 7L),
            currentSentenceIndex = 0,
            progressPercent = 0,
            bufferedAheadMs = 0L,
            totalSentences = 3,
        )
        assertFalse(snapshot.isActive)
        assertFalse(snapshot.isPlaying)
        assertFalse(snapshot.isBuffering)
        assertEquals(7L, snapshot.completionToken)
        assertEquals(null, snapshot.statusError)

        val presentation = buildSeekBarStatusPresentation(
            playback = snapshot,
            hasDocument = true,
            totalSegments = 3,
            displayPercent = 0,
        )
        assertEquals("Sentence 1 of 3 · 0%", presentation.leftText)
        assertEquals("0s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.SECONDARY, presentation.rightTone)
        assertFalse(presentation.isBufferingRequired)
    }

    @Test
    fun clampsOutOfRangeIndicesPercentsAndNegativeBufferMs() {
        val presentation = buildSeekBarStatusPresentation(
            playback = PlaybackSnapshot(
                documentId = "doc-1",
                phase = PlaybackPhase.Idle,
                currentSentenceIndex = 99,
                bufferedAheadMs = -3_000L,
                totalSentences = 0,
            ),
            hasDocument = true,
            totalSegments = 3,
            displayPercent = 140,
        )

        assertEquals("Sentence 3 of 3 · 100%", presentation.leftText)
        assertEquals("0s buffered", presentation.rightText)
        assertEquals(SeekBarStatusTone.SECONDARY, presentation.rightTone)
    }
}
