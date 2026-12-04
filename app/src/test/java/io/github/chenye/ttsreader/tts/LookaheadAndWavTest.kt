package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.SentenceSegment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LookaheadAndWavTest {

    @Test
    fun parsesStandard16BitWavHeader() {
        val wav = buildTestWavBytes(sampleRate = 24_000, channels = 1, bitsPerSample = 16, pcmPayloadSize = 48_000)
        val parsed = WavAudioUtils.parseWavBytes(wav)
        assertNotNull(parsed)
        assertEquals(24_000, parsed!!.sampleRateHz)
        assertEquals(WavAudioUtils.ENCODING_PCM_16BIT, parsed.audioEncoding)
        assertEquals(1, parsed.channelCount)
        assertEquals(44L, parsed.dataOffset)
        assertEquals(48_000L, parsed.dataSize)

        val durMs = WavAudioUtils.bytesToDurationMs(
            byteCount = parsed.dataSize,
            sampleRateHz = parsed.sampleRateHz,
            audioEncoding = parsed.audioEncoding,
            channelCount = parsed.channelCount,
        )
        assertEquals(1_000L, durMs)
    }

    @Test
    fun rejectsNonRiffPayload() {
        assertNull(WavAudioUtils.parseWavBytes("NOT_A_WAV_FILE_12345".encodeToByteArray()))
    }

    @Test
    fun normalizesStandardAndAospSwappedRangeStart() {
        // Standard: (start, end, frame)
        val std = WavAudioUtils.normalizeRangeStart(textLength = 60, start = 6, end = 11, frame = 3200)
        assertNotNull(std)
        assertEquals(6, std!!.charStart)
        assertEquals(11, std.charEnd)
        assertEquals(3200, std.frame)

        // AOSP FileSynthesisCallback swapped: (frame, start, end)
        val swapped = WavAudioUtils.normalizeRangeStart(textLength = 60, start = 4800, end = 12, frame = 18)
        assertNotNull(swapped)
        assertEquals(12, swapped!!.charStart)
        assertEquals(18, swapped.charEnd)
        assertEquals(4800, swapped.frame)

        // Ambiguous frame=0 start=0 end=5 -> (0, 0, 5) swapped vs (0, 5, 0) standard
        val ambiguous = WavAudioUtils.normalizeRangeStart(textLength = 60, start = 0, end = 0, frame = 5)
        assertNotNull(ambiguous)
        assertEquals(0, ambiguous!!.charStart)
        assertEquals(5, ambiguous.charEnd)
        assertEquals(0, ambiguous.frame)
    }

    @Test
    fun normalizesLowFrameStandardVsAospSwappedWithoutFrame200Misclassification() {
        // Standard calls with low frames (<= 200) must NOT be misclassified as swapped
        val std48 = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 5, frame = 48)
        assertEquals(WordMarker(frame = 48, charStart = 0, charEnd = 5), std48)

        val std150 = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 5, frame = 150)
        assertEquals(WordMarker(frame = 150, charStart = 0, charEnd = 5), std150)

        val std200 = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 5, frame = 200)
        assertEquals(WordMarker(frame = 200, charStart = 0, charEnd = 5), std200)

        val stdOneChar = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 1, frame = 40)
        assertEquals(WordMarker(frame = 40, charStart = 0, charEnd = 1), stdOneChar)

        // Genuine low-frame AOSP swapped calls: (markerInFrames, charStart, charEnd)
        val swappedLeadingSpaces = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 2, frame = 7)
        assertEquals(WordMarker(frame = 0, charStart = 2, charEnd = 7), swappedLeadingSpaces)

        val swappedEarlyFrame = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 10, end = 12, frame = 18)
        assertEquals(WordMarker(frame = 10, charStart = 12, charEnd = 18), swappedEarlyFrame)

        val swappedLongWordAtZero = WavAudioUtils.normalizeRangeStart(textLength = 300, start = 0, end = 1, frame = 20)
        assertEquals(WordMarker(frame = 0, charStart = 1, charEnd = 20), swappedLongWordAtZero)
    }

    @Test
    fun normalizesOpeningBreathGroupWordsWithoutSwappedMisclassification() {
        val m1 = WavAudioUtils.normalizeRangeStart(textLength = 360, start = 0, end = 7, frame = 48)
        assertEquals(WordMarker(frame = 48, charStart = 0, charEnd = 7), m1)

        val m2 = WavAudioUtils.normalizeRangeStart(textLength = 360, start = 0, end = 9, frame = 80)
        assertEquals(WordMarker(frame = 80, charStart = 0, charEnd = 9), m2)

        val m3 = WavAudioUtils.normalizeRangeStart(textLength = 360, start = 0, end = 13, frame = 110)
        assertEquals(WordMarker(frame = 110, charStart = 0, charEnd = 13), m3)
    }

    @Test
    fun audioTrackFrameTrackerAccountsCumulativeFramesAcrossSilencePauseAndFlush() {
        val tracker = AudioTrackFrameTracker()
        assertEquals(0, tracker.resolveBaseHead(0))

        // Chunk 0 writes 24,000 frames (1s at 24kHz)
        assertEquals(24_000, tracker.onFramesWritten(24_000))

        // Silence pause writes 7,200 frames (300ms at 24kHz), returning immediately while ~170ms remains in ring buffer
        val expectedNextChunkHead = tracker.onFramesWritten(7_200)
        assertEquals(31_200, expectedNextChunkHead)

        // playbackHeadPosition is still 27,104 (~170ms behind); chunk 1 baseHead MUST be 31,200, not 27,104
        val chunk1BaseHead = tracker.resolveBaseHead(currentPlaybackHead = 27_104)
        assertEquals(31_200, chunk1BaseHead)

        // Pausing during trailing silence (head=28,000 < baseHead=31,200) clamps paused offset of chunk 1 to 0
        val pausedDuringSilence = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = 28_000,
            baseHeadFrames = chunk1BaseHead,
            startFrameInSentence = 0,
            writtenFramesInSentence = 4_000,
            totalSentenceFrames = 18_000,
            bytesPerFrame = 2,
        )
        assertEquals(0, pausedDuringSilence)

        // Pausing 1,200 frames after chunk 1 audio starts yields exact byte offset 2,400
        val pausedInChunk1 = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = 32_400,
            baseHeadFrames = chunk1BaseHead,
            startFrameInSentence = 0,
            writtenFramesInSentence = 4_000,
            totalSentenceFrames = 18_000,
            bytesPerFrame = 2,
        )
        assertEquals(2_400, pausedInChunk1)

        // Track flush resets head to 0 (or captures non-zero post-flush head if device did not reset)
        tracker.onTrackFlushed(0)
        assertEquals(0, tracker.resolveBaseHead(0))
        tracker.onTrackFlushed(12_000)
        assertEquals(12_000, tracker.resolveBaseHead(12_000))
        tracker.reset()
        assertEquals(0, tracker.cumulativeWrittenFrames)
    }

    @Test
    fun audioTrackFrameTrackerIsThreadSafeAndGuardsStaleGenerationsAndUnsignedHeads() {
        val tracker = AudioTrackFrameTracker()
        tracker.reset(generation = 1L)
        assertEquals(500L, tracker.onFramesWrittenIfGeneration(500, expectedGeneration = 1L))

        // Pause / flush bumps generation to 2L: stale gen-1 writer cannot mutate tracker
        tracker.onTrackFlushed(playbackHeadAfterFlush = 0, newGeneration = 2L)
        assertNull(tracker.onFramesWrittenIfGeneration(1_000, expectedGeneration = 1L))
        assertNull(tracker.resolveBaseHeadIfGeneration(2_000, expectedGeneration = 1L))
        assertEquals(0L, tracker.cumulativeWrittenFramesLong)

        // Cannot regress generation back to 1L, can advance to 3L
        assertFalse(tracker.activateGeneration(1L))
        assertTrue(tracker.activateGeneration(3L))
        assertEquals(1_200L, tracker.onFramesWrittenIfGeneration(1_200, expectedGeneration = 3L))

        // Unsigned 32-bit playbackHeadPosition (> Int.MAX_VALUE) is not clamped to 0
        val highHead = 0x8000_0100L
        val highHeadInt = highHead.toInt()
        assertTrue(highHeadInt < 0)
        assertEquals(highHead, tracker.resolveBaseHeadIfGeneration(highHeadInt, expectedGeneration = 3L))
        assertEquals(highHead, tracker.cumulativeWrittenFramesLong)

        val pausedAcross32BitBoundary = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = highHeadInt + 1_000,
            baseHeadFrames = highHeadInt,
            startFrameInSentence = 0,
            writtenFramesInSentence = 4_000,
            totalSentenceFrames = 8_000,
            bytesPerFrame = 2,
        )
        assertEquals(2_000, pausedAcross32BitBoundary)

        // Concurrent thread-safety across 8 writers
        val concurrentTracker = AudioTrackFrameTracker()
        concurrentTracker.reset(generation = 1L)
        val threads = (0 until 8).map {
            Thread {
                repeat(1_000) {
                    concurrentTracker.onFramesWrittenIfGeneration(10, expectedGeneration = 1L)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(80_000L, concurrentTracker.cumulativeWrittenFramesLong)
    }

    @Test
    fun audioTrackFrameTrackerActivatesNewGenerationAfterPauseFlushBeforeSilenceWrite() {
        val tracker = AudioTrackFrameTracker()
        val staleGen = 1L
        val pausedGen = 2L
        val newGen = 3L

        tracker.reset(generation = staleGen)
        assertEquals(1_000L, tracker.onFramesWrittenIfGeneration(1_000, expectedGeneration = staleGen))

        // Pause flushes AudioTrack and records pausedGen with non-zero post-flush playback head
        tracker.onTrackFlushed(playbackHeadAfterFlush = 4_000, newGeneration = pausedGen)
        assertNull(tracker.onFramesWrittenIfGeneration(500, expectedGeneration = staleGen))
        assertFalse(tracker.activateGeneration(staleGen))

        // Resumed generation whose first chunk skipped obtainAudioTrack activates newGen before writing silence
        assertTrue(tracker.activateGeneration(newGen))
        assertEquals(4_720L, tracker.onFramesWrittenIfGeneration(720, expectedGeneration = newGen))
        assertNull(tracker.onFramesWrittenIfGeneration(100, expectedGeneration = staleGen))
        assertNull(tracker.onFramesWrittenIfGeneration(100, expectedGeneration = pausedGen))
        assertFalse(tracker.activateGeneration(staleGen))
        assertFalse(tracker.activateGeneration(pausedGen))
    }

    @Test
    fun nextMarkerPollDelayTightensToDynamicCadence() {
        val markers = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 5),
            WordMarker(frame = 2_400, charStart = 6, charEnd = 11),
        )
        // >16ms until next marker -> 16ms
        assertEquals(16L, WavAudioUtils.nextMarkerPollDelayMs(markers, currentFrame = 0, sampleRateHz = 24_000))
        // 10ms (240 frames) until marker at 2,400 -> 10ms
        assertEquals(10L, WavAudioUtils.nextMarkerPollDelayMs(markers, currentFrame = 2_160, sampleRateHz = 24_000))
        // 2ms (48 frames) until marker -> clamped to 8ms
        assertEquals(8L, WavAudioUtils.nextMarkerPollDelayMs(markers, currentFrame = 2_352, sampleRateHz = 24_000))
        // No markers remaining -> 33ms
        assertEquals(33L, WavAudioUtils.nextMarkerPollDelayMs(markers, currentFrame = 2_400, sampleRateHz = 24_000))
        assertEquals(33L, WavAudioUtils.nextMarkerPollDelayMs(emptyList(), currentFrame = 0, sampleRateHz = 24_000))
    }

    @Test
    fun enforces15sLowAnd45sHighLookaheadWatermarks() {
        val model = LookaheadBufferModel(
            lowWatermarkMs = 15_000L,
            highWatermarkMs = 45_000L,
            retainedWindowMs = 30_000L,
        )

        // Each sentence = 10s of 24kHz mono 16-bit PCM (480,000 bytes)
        fun makeSentence(index: Int): SentenceAudioBuffer = SentenceAudioBuffer(
            sentenceIndex = index,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(480_000),
            wordMarkers = listOf(WordMarker(0, 0, 5), WordMarker(120_000, 6, 12)),
        )

        // Initially needs sentence 0
        assertEquals(0, model.nextSentenceToPrefetch(0, 0, 10))

        // Add 0..4 (50s >= 45s high watermark)
        for (i in 0..4) model.put(makeSentence(i))
        assertEquals(50_000L, model.unplayedBufferedMs(0, 0))
        assertNull(model.nextSentenceToPrefetch(0, 0, 10))

        // Advance to sentence 3 (20s unplayed, still >= 15s low watermark -> hysteresis stays off!)
        assertEquals(20_000L, model.unplayedBufferedMs(3, 0))
        assertNull(model.nextSentenceToPrefetch(3, 0, 10))

        // Advance halfway through sentence 3 (15s remaining? move 6s in -> 14s < 15s low watermark -> triggers refill!)
        val sixSecondsBytes = WavAudioUtils.durationMsToAlignedBytes(6_000L, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        assertTrue(model.unplayedBufferedMs(3, sixSecondsBytes) < 15_000L)
        assertEquals(5, model.nextSentenceToPrefetch(3, sixSecondsBytes, 10))
    }

    @Test
    fun seeks15SecondsForwardAndBackwardWithinRetainedAndLookaheadBuffers() {
        val model = LookaheadBufferModel()
        // 10s per sentence at 24kHz mono 16-bit (480,000 bytes)
        for (i in 0..3) {
            model.put(
                SentenceAudioBuffer(
                    sentenceIndex = i,
                    sampleRateHz = 24_000,
                    audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                    channelCount = 1,
                    pcmData = ByteArray(480_000),
                    wordMarkers = emptyList(),
                ),
            )
        }

        val twoSecondsBytes = WavAudioUtils.durationMsToAlignedBytes(2_000L, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        // At sentence 0 + 2s, seek +15s -> 17s -> sentence 1 + 7s
        val forward = model.resolveSeekByAudioMs(0, twoSecondsBytes, +15_000L, 4)
        assertEquals(1, forward.sentenceIndex)
        val forwardMs = WavAudioUtils.bytesToDurationMs(forward.byteOffset.toLong(), 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        assertEquals(7_000L, forwardMs)

        // At sentence 2 + 2s, seek -15s -> 7s into sentence 0
        val backward = model.resolveSeekByAudioMs(2, twoSecondsBytes, -15_000L, 4)
        assertEquals(0, backward.sentenceIndex)
        val backMs = WavAudioUtils.bytesToDurationMs(backward.byteOffset.toLong(), 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        assertEquals(7_000L, backMs)
    }

    @Test
    fun nextSentenceToPrefetchSkipsInFlightIndicesAndDeduplicates() {
        val model = LookaheadBufferModel()
        // Sentence 0 is cold-streaming (in-flight): prefetch MUST skip 0 and pick 1
        assertTrue(model.markInFlight(0))
        assertFalse(model.markInFlight(0)) // already in-flight
        assertEquals(1, model.nextSentenceToPrefetch(0, 0, 5))

        // Sentence 1 is now being prefetched by lookahead: next candidate skips 0 and 1 -> returns 2
        assertTrue(model.markInFlight(1))
        assertEquals(2, model.nextSentenceToPrefetch(0, 0, 5))

        // Putting sentence 0 clears 0 from inFlightIndices, keeping 1 in-flight
        model.put(
            SentenceAudioBuffer(
                sentenceIndex = 0,
                sampleRateHz = 24_000,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = 1,
                pcmData = ByteArray(48_000),
                wordMarkers = emptyList(),
            ),
        )
        assertFalse(model.markInFlight(0)) // already buffered
        assertEquals(setOf(1), model.inFlightIndices())
        assertEquals(2, model.nextSentenceToPrefetch(0, 0, 5))

        // Clearing 1 makes 1 eligible again if not buffered
        model.clearInFlight(1)
        assertEquals(1, model.nextSentenceToPrefetch(0, 0, 5))
    }

    @Test
    fun liveDocumentRemapPreservesActiveSentenceAndBuffersWhenEarlierBoilerplateDropped() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Cookie banner.", false, 0, 14),
            SentenceSegment(1, 1, "Article Headline", true, 15, 31),
            SentenceSegment(2, 2, "Active sentence playing.", false, 32, 56),
            SentenceSegment(3, 2, "Buffered next sentence.", false, 57, 80),
            SentenceSegment(4, 3, "Promo footer.", false, 81, 94),
            SentenceSegment(5, 4, "Final paragraph.", false, 95, 111),
        )
        // NanoBlockFilter drops block 0 ("Cookie banner.") and block 3 ("Promo footer.")
        val newSegments = listOf(
            SentenceSegment(0, 1, "Article Headline", true, 0, 16),
            SentenceSegment(1, 2, "Active sentence playing.", false, 17, 41),
            SentenceSegment(2, 2, "Buffered next sentence.", false, 42, 65),
            SentenceSegment(3, 4, "Final paragraph.", false, 66, 82),
        )

        val model = LookaheadBufferModel()
        fun buf(idx: Int) = SentenceAudioBuffer(
            sentenceIndex = idx,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(48_000) { idx.toByte() },
            wordMarkers = emptyList(),
        )
        model.put(buf(2)) // active
        model.put(buf(3)) // buffered ahead
        model.put(buf(4)) // promo footer -> should be dropped
        model.markInFlight(5) // final paragraph -> should remap to 3

        val plan = SegmentRemapper.planLiveUpdate(
            oldSegments = oldSegments,
            newSegments = newSegments,
            currentSentenceIndex = 2,
            bufferModel = model,
        )

        assertTrue(plan is LiveDocumentRemapPlan.PreservedActive)
        val preserved = plan as LiveDocumentRemapPlan.PreservedActive
        assertEquals(1, preserved.newActiveIndex)
        assertEquals(setOf(0, 4), preserved.droppedOldIndices)
        assertEquals(setOf(1, 2), model.bufferedIndices())
        assertEquals(setOf(3), model.inFlightIndices())
        assertEquals(2.toByte(), model.get(1)!!.pcmData[0])
        assertEquals(3.toByte(), model.get(2)!!.pcmData[0])
    }

    @Test
    fun liveDocumentRemapJumpsToNextSurvivingWhenActiveBlockItselfIsDropped() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Cookie notice.", false, 0, 14),
            SentenceSegment(1, 1, "Real content.", false, 15, 28),
            SentenceSegment(2, 2, "More content.", false, 29, 42),
        )
        val newSegments = listOf(
            SentenceSegment(0, 1, "Real content.", false, 0, 13),
            SentenceSegment(1, 2, "More content.", false, 14, 27),
        )
        val model = LookaheadBufferModel()
        val plan = SegmentRemapper.planLiveUpdate(
            oldSegments = oldSegments,
            newSegments = newSegments,
            currentSentenceIndex = 0,
            bufferModel = model,
        )

        assertTrue(plan is LiveDocumentRemapPlan.ActiveBlockDropped)
        assertEquals(0, (plan as LiveDocumentRemapPlan.ActiveBlockDropped).nextSurvivingIndex)
    }

    @Test
    fun pcmFrameAlignerCarriesOddBytesAcrossChunksFor2ByteAnd4ByteFrames() {
        val aligner2 = PcmFrameAligner(initialBytesPerFrame = 2)
        val emitted2 = mutableListOf<ByteArray>()
        assertTrue(
            aligner2.drainAligned(byteArrayOf(1, 2, 3)) { buf, off, len ->
                assertEquals(0, len % 2)
                emitted2 += buf.copyOfRange(off, off + len)
                true
            },
        )
        assertEquals(1, aligner2.pendingByteCount())
        assertTrue(
            aligner2.drainAligned(byteArrayOf(4, 5)) { buf, off, len ->
                assertEquals(0, len % 2)
                emitted2 += buf.copyOfRange(off, off + len)
                true
            },
        )
        assertEquals(1, aligner2.pendingByteCount())
        assertTrue(
            aligner2.drainAligned(byteArrayOf(6)) { buf, off, len ->
                assertEquals(0, len % 2)
                emitted2 += buf.copyOfRange(off, off + len)
                true
            },
        )
        assertEquals(0, aligner2.pendingByteCount())
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6),
            emitted2.flatMap { it.toList() }.toByteArray(),
        )

        val aligner4 = PcmFrameAligner(initialBytesPerFrame = 4)
        val emitted4 = mutableListOf<ByteArray>()
        aligner4.drainAligned(byteArrayOf(10, 11, 12)) { buf, off, len ->
            assertEquals(0, len % 4)
            emitted4 += buf.copyOfRange(off, off + len)
            true
        }
        aligner4.drainAligned(byteArrayOf(13, 14, 15, 16, 17)) { buf, off, len ->
            assertEquals(0, len % 4)
            emitted4 += buf.copyOfRange(off, off + len)
            true
        }
        assertEquals(0, aligner4.pendingByteCount())
        assertArrayEquals(
            byteArrayOf(10, 11, 12, 13, 14, 15, 16, 17),
            emitted4.flatMap { it.toList() }.toByteArray(),
        )
        assertEquals(6, WavAudioUtils.alignedByteLength(7, 2))
        assertEquals(8, WavAudioUtils.alignedByteLength(11, 4))
    }

    @Test
    fun computePausedByteOffsetUsesPlaybackHeadNotRingBufferWriteAheadAndClampsSafely() {
        // Reused AudioTrack at baseHeadFrames = 48_000; written 18_000 frames ahead (~180ms ring buffer),
        // but playbackHeadPosition only played 12_000 frames past baseHeadFrames -> exact paused frame is 12_000!
        val paused1 = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = 60_000,
            baseHeadFrames = 48_000,
            startFrameInSentence = 0,
            writtenFramesInSentence = 18_000,
            totalSentenceFrames = 24_000,
            bytesPerFrame = 2,
        )
        assertEquals(24_000, paused1)

        // Resume from frame 12_000 (after track.flush() so baseHeadFrames = 0), then pause after 4_000 more frames:
        val paused2 = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = 4_000,
            baseHeadFrames = 0,
            startFrameInSentence = 12_000,
            writtenFramesInSentence = 20_000,
            totalSentenceFrames = 24_000,
            bytesPerFrame = 2,
        )
        assertEquals(32_000, paused2) // frame 16_000 * 2 bytes

        // Clamps to writtenFramesInSentence if head overshoots slightly
        val clamped = WavAudioUtils.computePausedByteOffset(
            playbackHeadFrames = 25_000,
            baseHeadFrames = 0,
            startFrameInSentence = 0,
            writtenFramesInSentence = 15_000,
            totalSentenceFrames = 24_000,
            bytesPerFrame = 2,
        )
        assertEquals(30_000, clamped)
    }

    private fun buildTestWavBytes(
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        pcmPayloadSize: Int,
    ): ByteArray {
        val totalSize = 44 + pcmPayloadSize
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".encodeToByteArray())
        buf.putInt(totalSize - 8)
        buf.put("WAVE".encodeToByteArray())
        buf.put("fmt ".encodeToByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        buf.putInt(byteRate)
        buf.putShort((channels * (bitsPerSample / 8)).toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".encodeToByteArray())
        buf.putInt(pcmPayloadSize)
        return buf.array()
    }
}
