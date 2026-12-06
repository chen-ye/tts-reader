package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.SentenceSegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    fun rangeStartOrderDetectorDisambiguatesLowFrameStandardAndAospSwappedDeterministically() {
        // Standard utterance with low frames (<= 200) + spokenText word-boundary disambiguation
        val stdText = "Hello world today is sunny and bright in San Francisco."
        val stdDetector = RangeStartOrderDetector(stdText.length, stdText)
        val m1 = stdDetector.onRangeStart(start = 0, end = 5, frame = 48)
        assertEquals(listOf(WordMarker(frame = 48, charStart = 0, charEnd = 5)), m1)
        assertEquals(RangeStartOrder.STANDARD, stdDetector.currentOrder())

        val m2 = stdDetector.onRangeStart(start = 6, end = 11, frame = 80)
        assertEquals(listOf(WordMarker(frame = 80, charStart = 6, charEnd = 11)), m2)

        // Genuine AOSP swapped utterance: (markerInFrames, charStart, charEnd) with low frames
        val swpText = "  world today is fine and clear."
        val swpDetector = RangeStartOrderDetector(swpText.length, swpText)
        // Call 1: (0, 2, 7) -> "world" at 2..7 is clean word; (0, 2) "  " is not
        val s1 = swpDetector.onRangeStart(start = 0, end = 2, frame = 7)
        assertEquals(listOf(WordMarker(frame = 0, charStart = 2, charEnd = 7)), s1)
        assertEquals(RangeStartOrder.AOSP_SWAPPED, swpDetector.currentOrder())

        val s2 = swpDetector.onRangeStart(start = 10, end = 8, frame = 13)
        assertEquals(listOf(WordMarker(frame = 10, charStart = 8, charEnd = 13)), s2)

        // Without spokenText: ambiguous opening calls buffer until monotonic/unambiguous call locks order
        val noTextSwp = RangeStartOrderDetector(textLength = 300)
        assertTrue(noTextSwp.onRangeStart(start = 0, end = 1, frame = 20).isEmpty())
        assertNull(noTextSwp.currentOrder())
        // Second call (4800, 21, 27): standardValid=false (21..27 vs start=4800 > textLength), swappedValid=true -> flushes both!
        val flushed = noTextSwp.onRangeStart(start = 4800, end = 21, frame = 27)
        assertEquals(RangeStartOrder.AOSP_SWAPPED, noTextSwp.currentOrder())
        assertEquals(
            listOf(
                WordMarker(frame = 0, charStart = 1, charEnd = 20),
                WordMarker(frame = 4800, charStart = 21, charEnd = 27),
            ),
            flushed,
        )

        // Explicit preferredOrder on normalizeRangeStart overrides ambiguity deterministically
        assertEquals(
            WordMarker(frame = 48, charStart = 0, charEnd = 5),
            WavAudioUtils.normalizeRangeStart(300, start = 0, end = 5, frame = 48, RangeStartOrder.STANDARD),
        )
        assertEquals(
            WordMarker(frame = 0, charStart = 5, charEnd = 48),
            WavAudioUtils.normalizeRangeStart(300, start = 0, end = 5, frame = 48, RangeStartOrder.AOSP_SWAPPED),
        )
    }

    @Test
    fun activeWordMarkerAtFrameReturnsNullBeforeSpeechOnset() {
        val markers = listOf(
            WordMarker(frame = 432, charStart = 0, charEnd = 5),
            WordMarker(frame = 2_400, charStart = 6, charEnd = 11),
        )
        assertNull(SentenceAudioBuffer.activeWordMarkerAtFrame(0, markers))
        assertNull(SentenceAudioBuffer.activeWordMarkerAtFrame(431, markers))
        assertEquals(markers[0], SentenceAudioBuffer.activeWordMarkerAtFrame(432, markers))
        assertEquals(markers[1], SentenceAudioBuffer.activeWordMarkerAtFrame(3_000, markers))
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

    @Test
    fun retains120sHistoryEnforcesByteCapAndFallsBackOnBackwardSeekWhenCurrentUnbuffered() {
        assertEquals(120_000L, LookaheadBufferModel.RETAINED_WINDOW_MS)
        assertEquals(32L * 1024L * 1024L, LookaheadBufferModel.MAX_RETAINED_BYTES)

        val defaultModel = LookaheadBufferModel()
        // 10s per chunk at 24kHz mono 16-bit (480,000 bytes). Put chunks 0..14 (150s), active at 14.
        for (i in 0..14) {
            defaultModel.put(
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
        defaultModel.pruneOutsideRetainedWindow(currentSentenceIndex = 14)
        // Retains 120s before chunk 14 -> chunks 2..13 (12 * 10s = 120s) + 14; chunks 0..1 pruned!
        assertFalse(0 in defaultModel.bufferedIndices())
        assertFalse(1 in defaultModel.bufferedIndices())
        assertTrue(2 in defaultModel.bufferedIndices())
        assertTrue(14 in defaultModel.bufferedIndices())

        // Defensive byte-cap test: maxRetainedBytes = 1_200_000 (2.5 chunks of 480,000 bytes)
        val cappedModel = LookaheadBufferModel(
            retainedWindowMs = 120_000L,
            maxRetainedBytes = 1_200_000L,
        )
        for (i in 0..3) {
            cappedModel.put(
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
        cappedModel.pruneOutsideRetainedWindow(currentSentenceIndex = 3)
        // Active chunk 3 (480KB) + chunk 2 (480KB) = 960KB <= 1200KB; chunk 1 would push to 1440KB -> pruned!
        assertEquals(setOf(2, 3), cappedModel.bufferedIndices())
        assertTrue(cappedModel.totalBufferedBytes() <= 1_200_000L)

        // Backward seek when current chunk is unbuffered falls back into buffers[clampedCurrent - 1]
        val seekFallbackModel = LookaheadBufferModel()
        // Chunk 4 is 20s long (960,000 bytes), chunk 5 is unbuffered
        seekFallbackModel.put(
            SentenceAudioBuffer(
                sentenceIndex = 4,
                sampleRateHz = 24_000,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = 1,
                pcmData = ByteArray(960_000),
                wordMarkers = emptyList(),
            ),
        )
        val target = seekFallbackModel.resolveSeekByAudioMs(
            currentSentenceIndex = 5,
            currentByteOffset = 0,
            deltaMs = -15_000L,
            totalSentences = 8,
        )
        assertEquals(4, target.sentenceIndex)
        val targetMs = WavAudioUtils.bytesToDurationMs(
            byteCount = target.byteOffset.toLong(),
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
        )
        assertEquals(5_000L, targetMs)

        // When both current (5) and previous (4) are unbuffered, steps back to (4, 0)
        val unbufferedFallback = LookaheadBufferModel().resolveSeekByAudioMs(
            currentSentenceIndex = 5,
            currentByteOffset = 0,
            deltaMs = -15_000L,
            totalSentences = 8,
        )
        assertEquals(AudioSeekTarget(4, 0), unbufferedFallback)

        // When current (5) IS buffered at offset 0 and previous (4) is unbuffered, -15s steps back to (4, 0)
        val bufferedCurrentZeroOffset = LookaheadBufferModel()
        bufferedCurrentZeroOffset.put(
            SentenceAudioBuffer(
                sentenceIndex = 5,
                sampleRateHz = 24_000,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = 1,
                pcmData = ByteArray(480_000),
                wordMarkers = emptyList(),
            ),
        )
        assertEquals(
            AudioSeekTarget(4, 0),
            bufferedCurrentZeroOffset.resolveSeekByAudioMs(5, 0, -15_000L, 8),
        )
        // Whereas if offset > 0 inside current (5) and previous (4) is unbuffered, rewinds to start of (5, 0)
        assertEquals(
            AudioSeekTarget(5, 0),
            bufferedCurrentZeroOffset.resolveSeekByAudioMs(5, 48_000, -15_000L, 8),
        )
    }

    @Test
    fun audioTrackDrainHelperBoundsStallAndDeadlineAndNeverDestroysNewerGeneration() = runBlocking {
        assertEquals(1_000L, AudioTrackDrainHelper.HEAD_STALL_TIMEOUT_MS)
        assertEquals(350L, AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 35L))
        assertEquals(350L, AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 230L))
        assertEquals(920L, AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 800L))
        assertEquals(1_500L, AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 1_800L))

        // Uncalibrated short-clip floor: local 400 ms, Bluetooth 650 ms
        assertEquals(
            400L,
            AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 35L, isLatencyCalibrated = false, isBluetooth = false),
        )
        assertEquals(
            650L,
            AudioTrackDrainHelper.computeTailWaitMs(350L, 1_500L, 180L, isLatencyCalibrated = false, isBluetooth = true),
        )

        // 1. Stall detector waits 1000 ms (not 250 ms) before breaking on frozen head
        var clockMs = 1_000L
        var stopped = false
        var beforeReleaseCalled = false
        var released = false
        val stallOutcome = AudioTrackDrainHelper.drain(
            gen = 1L,
            expectedEndFrames = 24_000L,
            sampleRateHz = 24_000,
            defaultHalDrainMs = 350L,
            maxHalDrainMs = 1_500L,
            currentGen = { 1L },
            nowMs = { clockMs },
            stopTrack = { stopped = true },
            readHead = { 12_000L }, // stuck halfway
            readDeviceLatencyInfo = {
                AudioTrackDrainHelper.DeviceLatencyInfo(
                    latencyMs = 35L,
                    isCalibrated = true,
                    isBluetooth = false,
                )
            },
            sleepMs = { dt -> clockMs += dt },
            onBeforeRelease = { beforeReleaseCalled = true },
            releaseTrackIfSameGen = { released = true },
        )
        assertTrue(stopped)
        assertEquals(AudioTrackDrainHelper.DrainOutcome.HEAD_STALLED, stallOutcome)
        assertTrue(clockMs >= 1_000L + 1_000L + 350L)
        assertTrue(beforeReleaseCalled)
        assertTrue(released)

        // 2. Wall-clock deadline breaks even if head crawls without triggering 1000 ms stall
        var crawlClockMs = 0L
        var crawlHead = 0L
        var crawlReleased = false
        val deadlineOutcome = AudioTrackDrainHelper.drain(
            gen = 2L,
            expectedEndFrames = 24_000L, // 1000 ms expected + 1500 ms maxHalDrain = 2500 ms deadline
            sampleRateHz = 24_000,
            defaultHalDrainMs = 350L,
            maxHalDrainMs = 1_500L,
            currentGen = { 2L },
            nowMs = { crawlClockMs },
            stopTrack = {},
            readHead = { crawlHead },
            readDeviceLatencyInfo = {
                AudioTrackDrainHelper.DeviceLatencyInfo(
                    latencyMs = 35L,
                    isCalibrated = true,
                    isBluetooth = false,
                )
            },
            sleepMs = { dt ->
                crawlClockMs += dt
                crawlHead += 1L // keeps advancing 1 frame per poll so stall detector never fires
            },
            onBeforeRelease = {},
            releaseTrackIfSameGen = { crawlReleased = true },
        )
        assertEquals(AudioTrackDrainHelper.DrainOutcome.DEADLINE_TIMEOUT, deadlineOutcome)
        assertTrue(crawlReleased)

        // 3. Cross-generation change during drain MUST abort immediately without releasing newer gen's track
        var activeGen = 5L
        var tailClockMs = 0L
        var staleBeforeRelease = false
        var staleReleased = false
        val abortedOutcome = AudioTrackDrainHelper.drain(
            gen = 5L,
            expectedEndFrames = 1_000L,
            sampleRateHz = 24_000,
            defaultHalDrainMs = 350L,
            maxHalDrainMs = 1_500L,
            currentGen = { activeGen },
            nowMs = { tailClockMs },
            stopTrack = {},
            readHead = { 1_000L },
            readDeviceLatencyInfo = {
                AudioTrackDrainHelper.DeviceLatencyInfo(
                    latencyMs = 230L,
                    isCalibrated = true,
                    isBluetooth = true,
                )
            },
            sleepMs = { dt ->
                tailClockMs += dt
                if (tailClockMs >= 50L) activeGen = 6L // user resumed / jumped!
            },
            onBeforeRelease = { staleBeforeRelease = true },
            releaseTrackIfSameGen = { staleReleased = true },
        )
        assertEquals(AudioTrackDrainHelper.DrainOutcome.ABORTED_STALE_GEN, abortedOutcome)
        assertFalse(staleBeforeRelease)
        assertFalse(staleReleased)
    }

    @Test
    fun audioTrackDrainHelperProtectsShortUncalibratedClipsAndBluetoothTail() = runBlocking {
        // Short clip (<1s) with 400 ms initial head stall (e.g. cold AudioFlinger/BT spin-up)
        // must NOT bail at 250 ms; once head advances at 400 ms, drain completes and waits 650 ms BT tail!
        var clockMs = 0L
        var released = false
        val outcome = AudioTrackDrainHelper.drain(
            gen = 1L,
            expectedEndFrames = 12_000L, // 500 ms clip
            sampleRateHz = 24_000,
            defaultHalDrainMs = 350L,
            maxHalDrainMs = 1_500L,
            currentGen = { 1L },
            nowMs = { clockMs },
            stopTrack = {},
            readHead = {
                if (clockMs < 400L) 0L else 12_000L
            },
            readDeviceLatencyInfo = {
                AudioTrackDrainHelper.DeviceLatencyInfo(
                    latencyMs = 180L,
                    isCalibrated = false,
                    isBluetooth = true,
                )
            },
            sleepMs = { dt -> clockMs += dt },
            onBeforeRelease = {},
            releaseTrackIfSameGen = { released = true },
        )
        assertEquals(AudioTrackDrainHelper.DrainOutcome.COMPLETED, outcome)
        assertTrue(released)
        assertEquals(400L + 650L, clockMs)
    }

    @Test
    fun drainPreservesBluetooth650msTailWhenRoutedDeviceBecomesNullAfterStopTrack() = runBlocking {
        // Simulates Android AudioTrack.getRoutedDevice() returning null (0) once track.stop() is called.
        var simulatedRoutedDeviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP
        val clockTracker = AcousticClockTracker()
        // Capture initialDeviceType before stopTrack() runs, mirroring drainAndReleaseAudioTrack()
        val deviceTracker = DrainDeviceTracker(
            acousticClockTracker = clockTracker,
            initialDeviceType = simulatedRoutedDeviceType,
        )

        var clockMs = 0L
        var released = false
        val outcome = AudioTrackDrainHelper.drain(
            gen = 1L,
            expectedEndFrames = 12_000L,
            sampleRateHz = 24_000,
            defaultHalDrainMs = 350L,
            maxHalDrainMs = 1_500L,
            currentGen = { 1L },
            nowMs = { clockMs },
            stopTrack = {
                // Android clears routedDevice after track.stop()
                simulatedRoutedDeviceType = 0
            },
            readHead = { 12_000L },
            readDeviceLatencyInfo = {
                deviceTracker.currentLatencyInfo(simulatedRoutedDeviceType)
            },
            sleepMs = { dt -> clockMs += dt },
            onBeforeRelease = {},
            releaseTrackIfSameGen = { released = true },
        )

        assertEquals(AudioTrackDrainHelper.DrainOutcome.COMPLETED, outcome)
        assertTrue(released)
        assertEquals(0, simulatedRoutedDeviceType)
        assertEquals(AudioTrackDrainHelper.UNCALIBRATED_BLUETOOTH_DRAIN_MS, clockMs)
    }

    @Test
    fun utteranceProgressRouterDropsLateCallbacksAfterCancellationAndDeliversUncancelledCallbacks() {
        val router = TtsLookaheadEngine.UtteranceProgressRouter()

        // 1. Active uncancelled standard utterance receives callbacks and delivers markers + Done
        val liveUtterance = TtsLookaheadEngine.ActiveUtterance(
            spokenText = "Hello world today.",
            isLookahead = false,
        )
        router.register("u-live", liveUtterance)
        router.onBeginSynthesis("u-live", 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        router.onAudioAvailable("u-live", byteArrayOf(1, 2, 3, 4))
        router.onRangeStart("u-live", start = 0, end = 5, frame = 480)
        router.onRangeStart("u-live", start = 6, end = 11, frame = 2_400)
        router.onDone("u-live")

        val liveEvents = generateSequence { liveUtterance.queue.poll() }.toList()
        assertEquals(3, liveEvents.size)
        assertTrue(liveEvents[0] is TtsLookaheadEngine.SynthEvent.Begin)
        assertTrue(liveEvents[1] is TtsLookaheadEngine.SynthEvent.Chunk)
        assertEquals(TtsLookaheadEngine.SynthEvent.Done, liveEvents[2])
        assertEquals(
            listOf(
                WordMarker(frame = 480, charStart = 0, charEnd = 5),
                WordMarker(frame = 2_400, charStart = 6, charEnd = 11),
            ),
            liveUtterance.markers.toList(),
        )

        // 1b. AOSP FileSynthesisCallback swapped utterance flushes pending low-frame markers on Done
        val swappedUtterance = TtsLookaheadEngine.ActiveUtterance(
            spokenText = "Hello world today.",
            isLookahead = false,
        )
        router.register("u-swapped", swappedUtterance)
        router.onRangeStart("u-swapped", start = 2_400, end = 6, frame = 11)
        router.onDone("u-swapped")
        assertEquals(
            listOf(WordMarker(frame = 2_400, charStart = 6, charEnd = 11)),
            swappedUtterance.markers.toList(),
        )

        // 2. Cancelled utterance drops late UtteranceProgressListener callbacks completely
        val cancelledUtterance = TtsLookaheadEngine.ActiveUtterance(
            spokenText = "Cancelled sentence.",
            isLookahead = true,
        )
        router.register("u-cancel", cancelledUtterance)
        router.cancelUtterance("u-cancel")
        assertTrue(cancelledUtterance.cancelled.get())

        // Late Binder callbacks arrive after pause/cancel
        router.onBeginSynthesis("u-cancel", 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        router.onAudioAvailable("u-cancel", byteArrayOf(9, 8, 7, 6))
        router.onRangeStart("u-cancel", start = 0, end = 9, frame = 480)
        router.onDone("u-cancel")
        router.onError("u-cancel", -1)
        router.onStop("u-cancel")

        val cancelledEvents = generateSequence { cancelledUtterance.queue.poll() }.toList()
        assertEquals(listOf(TtsLookaheadEngine.SynthEvent.Stopped), cancelledEvents)
        assertTrue(cancelledUtterance.markers.isEmpty())
    }

    @Test
    fun rapidPauseThenResumeSkipsStaleAsyncTtsStopAndBlocksStaleSynthesisSubmission() = runBlocking {
        val ttsLock = Any()
        val generationCounter = AtomicLong(1L)
        val stopCalls = AtomicInteger(0)

        // 1. Rapid pause() -> playOrResume(): hold ttsLock while pause() schedules async stop,
        // then advance generation (simulating playOrResume) BEFORE async stop acquires ttsLock.
        val stopJob: Job
        synchronized(ttsLock) {
            val pausedGen = generationCounter.incrementAndGet() // gen = 2
            stopJob = PauseSynthesisGuard.launchPauseStop(
                scope = this,
                ioDispatcher = Dispatchers.IO,
                ttsLock = ttsLock,
                pausedGen = pausedGen,
                currentGen = { generationCounter.get() },
                stopTts = { stopCalls.incrementAndGet() },
            )
            // User rapidly taps playOrResume() before IO stop runs: bumps generation to 3
            val resumedGen = generationCounter.incrementAndGet()
            assertEquals(3L, resumedGen)
        }
        stopJob.join()
        assertEquals("Rapid pause->resume must not kill resumed generation's TTS", 0, stopCalls.get())

        // 2. Normal pause() without resume: generation stays at pausedGen -> async IO stop executes
        val normalPauseGen = generationCounter.incrementAndGet() // gen = 4
        PauseSynthesisGuard.launchPauseStop(
            scope = this,
            ioDispatcher = Dispatchers.IO,
            ttsLock = ttsLock,
            pausedGen = normalPauseGen,
            currentGen = { generationCounter.get() },
            stopTts = { stopCalls.incrementAndGet() },
        ).join()
        assertEquals(1, stopCalls.get())

        // 3. Stale synthesis submission from old gen or cancelled utterance is blocked under ttsLock
        val staleGenUtterance = TtsLookaheadEngine.ActiveUtterance("Stale", isLookahead = false)
        assertFalse(
            PauseSynthesisGuard.shouldSubmitSynthesis(
                expectedGen = normalPauseGen - 1,
                currentGen = generationCounter.get(),
                isUtteranceCancelled = staleGenUtterance.cancelled.get(),
            ),
        )
        staleGenUtterance.cancelled.set(true)
        assertFalse(
            PauseSynthesisGuard.shouldSubmitSynthesis(
                expectedGen = normalPauseGen,
                currentGen = generationCounter.get(),
                isUtteranceCancelled = staleGenUtterance.cancelled.get(),
            ),
        )
    }

    @Test
    fun lookaheadJobControllerRecreatesLookaheadJobAfterPauseAndQuickResume() {
        val controller = LookaheadJobController()
        var currentGen = 1L
        val gen1Job = Job()
        assertTrue(controller.ensureRunning(1L, { currentGen }) { gen1Job })
        assertEquals(1L, controller.currentGen())
        // Idempotent for same active gen
        assertFalse(controller.ensureRunning(1L, { currentGen }) { Job() })

        // Pause cancels & clears lookaheadJob, bumping gen to 2
        currentGen = 2L
        controller.cancelAndClear()?.cancel()
        assertTrue(gen1Job.isCancelled)
        assertEquals(-1L, controller.currentGen())

        // Even if an uncancelled stale job from gen 1 were somehow still active when gen 3 starts,
        // lookaheadJobGen != 3 forces cancelling the stale job and launching gen 3's lookaheadJob.
        val stickyGen1Job = Job()
        currentGen = 1L
        assertTrue(controller.ensureRunning(1L, { currentGen }) { stickyGen1Job })
        currentGen = 3L
        val gen3Job = Job()
        assertTrue(controller.ensureRunning(3L, { currentGen }) { gen3Job })
        assertTrue(stickyGen1Job.isCancelled)
        assertTrue(gen3Job.isActive)
        assertEquals(3L, controller.currentGen())
        gen3Job.cancel()
    }

    @Test
    fun shortColdChunkWithZeroLiveWritesFallsBackToBufferedWriteWithoutTruncatingWavTail() {
        val sr = 24_000
        // 8 ms initial chunk (192 frames < 10 ms analysis window, so nothing emitted live)
        // + 120 ms WAV tail (2880 frames) present only in tempFile
        val initialFrames = 192
        val tailFrames = 2_880
        val initialShorts = ShortArray(initialFrames) { 4_000 }
        val tailShorts = ShortArray(tailFrames) { 4_000 }
        val initialBytes = ChunkPostProcessor.shortsToBytesLe(initialShorts)
        val fullPcmBytes = ChunkPostProcessor.shortsToBytesLe(initialShorts + tailShorts)

        val session = ChunkPostProcessor().createStreamingSession(sr, channelCount = 1)
        val liveOut = session.processIncomingPcm(initialBytes)
        assertEquals(0, liveOut.size)

        // Cold Done gate must NOT stream-flush session.finish() when nothing was written live,
        // so it falls through to offline ChunkPostProcessor + writeBufferedChunkToTrack for the full WAV + tail.
        assertFalse(ColdChunkDoneDecision.shouldStreamTailAndFinishSession(wroteLiveAudio = false))
        assertTrue(ColdChunkDoneDecision.shouldStreamTailAndFinishSession(wroteLiveAudio = true))
        val offlineProcessed = ChunkPostProcessor().process(
            pcmData = fullPcmBytes,
            sampleRateHz = sr,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
        )
        assertTrue(offlineProcessed.pcmData.size > initialBytes.size)
        assertTrue(
            ColdChunkDoneDecision.shouldFallbackToBufferedWrite(
                wroteLiveAudio = false,
                streamingTimelineAppended = false,
                processedPcmNotEmpty = offlineProcessed.pcmData.isNotEmpty(),
                hasSavedBuffer = true,
            ),
        )
    }

    @Test
    fun nextChunkResolverAdvancesPastDroppedNanoBlockInsteadOfReplayingCurrentChunk() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 1, "Dropped promo.", false, 12, 26),
            SentenceSegment(2, 2, "Block two.", false, 27, 37),
        )
        val oldChunks = SynthChunkPacker.pack(oldSegments, startIndex = 0, breathGroupEnabled = false)
        val oldKeys = SegmentRemapper.buildChunkKeys(oldChunks, SegmentRemapper.buildKeys(oldSegments))

        // Nano drops block 1 while audio is playing block 0 (currentChunkIndex = 0),
        // after playbackJob already fed block 1 (oldChunks[1], oldKeys[1]).
        val newSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 2, "Block two.", false, 12, 22),
        )
        val newChunks = SynthChunkPacker.pack(newSegments, startIndex = 0, breathGroupEnabled = false)
        val newKeys = SegmentRemapper.buildChunkKeys(newChunks, SegmentRemapper.buildKeys(newSegments))

        val nextIdx = NextChunkResolver.resolveNextChunkIndex(
            chunks = newChunks,
            chunkKeys = newKeys,
            previousFedChunk = oldChunks[1],
            previousFedChunkKey = oldKeys[1],
            currentChunkIndex = 0,
        )
        // Must advance to block 2 (index 1 in newChunks), NEVER replay index 0!
        assertEquals(1, nextIdx)

        // If the dropped block was the trailing block, advances to newChunks.size (EOF)
        val trailingDropped = NextChunkResolver.resolveNextChunkIndex(
            chunks = newChunks.subList(0, 1),
            chunkKeys = newKeys.subList(0, 1),
            previousFedChunk = oldChunks[2],
            previousFedChunkKey = oldKeys[2],
            currentChunkIndex = 0,
        )
        assertEquals(1, trailingDropped)
    }

    @Test
    fun resolvePostAwaitAdvancesPastDroppedAwaitedBlockAndSignalsEndOfDocumentOnDroppedTrailingBlock() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 1, "Dropped middle promo.", false, 12, 33),
            SentenceSegment(2, 2, "Block two.", false, 34, 44),
            SentenceSegment(3, 3, "Dropped trailing footer.", false, 45, 69),
        )
        val oldChunks = SynthChunkPacker.pack(oldSegments, startIndex = 0, breathGroupEnabled = false)
        val oldKeys = SegmentRemapper.buildChunkKeys(oldChunks, SegmentRemapper.buildKeys(oldSegments))

        // Nano drops block 1 and trailing block 3 while audio is playing block 0 (currentChunkIndex = 0).
        val newSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 2, "Block two.", false, 12, 22),
        )
        val newChunks = SynthChunkPacker.pack(newSegments, startIndex = 0, breathGroupEnabled = false)
        val newKeys = SegmentRemapper.buildChunkKeys(newChunks, SegmentRemapper.buildKeys(newSegments))

        // 1. !isFirstChunk awaiting dropped middle block 1 -> advances to surviving block 2 (index 1), NOT 0!
        val midDroppedRes = NextChunkResolver.resolvePostAwait(
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            currentChunkIndex = 0,
            isFirstChunk = false,
        )
        assertEquals(NextChunkResolver.PostAwaitResolution.PlayChunk(1), midDroppedRes)

        // 2. !isFirstChunk awaiting dropped trailing block 3 -> EndOfDocument (no unexpected-stop error!)
        val trailingDroppedRes = NextChunkResolver.resolvePostAwait(
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[3],
            awaitedChunkKey = oldKeys[3],
            currentChunkIndex = 1,
            isFirstChunk = false,
        )
        assertEquals(NextChunkResolver.PostAwaitResolution.EndOfDocument, trailingDroppedRes)

        // 3. !isFirstChunk awaiting surviving block 2 -> resolves its shifted index (1) directly
        val survivingRes = NextChunkResolver.resolvePostAwait(
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[2],
            awaitedChunkKey = oldKeys[2],
            currentChunkIndex = 0,
            isFirstChunk = false,
        )
        assertEquals(NextChunkResolver.PostAwaitResolution.PlayChunk(1), survivingRes)

        // 4. isFirstChunk == true fallback keeps coerced currentChunkIndex when key is absent
        val firstChunkFallbackRes = NextChunkResolver.resolvePostAwait(
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            currentChunkIndex = 99,
            isFirstChunk = true,
        )
        assertEquals(NextChunkResolver.PostAwaitResolution.PlayChunk(1), firstChunkFallbackRes)
    }

    @Test
    fun resolvePostPauseStepAndPostAwaitStepHandleIndexShiftsAndKeyCheckedInFlight() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 1, "Dropped promo.", false, 12, 26),
            SentenceSegment(2, 2, "Block two.", false, 27, 37),
            SentenceSegment(3, 3, "Dropped footer.", false, 38, 53),
        )
        val oldChunks = SynthChunkPacker.pack(oldSegments, startIndex = 0, breathGroupEnabled = false)
        val oldKeys = SegmentRemapper.buildChunkKeys(oldChunks, SegmentRemapper.buildKeys(oldSegments))

        // Nano drops block 1 and trailing block 3 during silence pause; block 2 shifts from index 2 to 1.
        val newSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 2, "Block two.", false, 12, 22),
        )
        val newChunks = SynthChunkPacker.pack(newSegments, startIndex = 0, breathGroupEnabled = false)
        val newKeys = SegmentRemapper.buildChunkKeys(newChunks, SegmentRemapper.buildKeys(newSegments))

        fun buf(idx: Int, byteMarker: Byte) = SentenceAudioBuffer(
            sentenceIndex = idx,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(480) { byteMarker },
            wordMarkers = emptyList(),
        )

        // 1. Paused before dropped block 1 -> advances to surviving block 2 at shifted index 1,
        // ignores stale-key in-flight at index 1, and attaches only when gen + chunkKey match.
        val emptyBufferModel = LookaheadBufferModel()
        val staleKeyInFlight = TtsLookaheadEngine.InFlightSynthesis(
            gen = 7L,
            chunkKey = oldKeys[1], // mismatched key from pre-shift index 1
            deferred = CompletableDeferred(),
            isColdPlayback = false,
            utteranceId = "u-stale-key",
        )
        val staleGenInFlight = TtsLookaheadEngine.InFlightSynthesis(
            gen = 6L,
            chunkKey = newKeys[1],
            deferred = CompletableDeferred(),
            isColdPlayback = false,
            utteranceId = "u-stale-gen",
        )
        val matchingInFlight = TtsLookaheadEngine.InFlightSynthesis(
            gen = 7L,
            chunkKey = newKeys[1],
            deferred = CompletableDeferred(),
            isColdPlayback = false,
            utteranceId = "u-match",
        )

        val mismatchRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            pausedChunk = oldChunks[1],
            pausedChunkKey = oldKeys[1],
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to staleKeyInFlight),
        ) as NextChunkResolver.PostPauseStep.PlayChunk
        assertEquals(1, mismatchRes.chunkIndex)
        assertEquals(newKeys[1], mismatchRes.chunkKey)
        assertEquals(newSegments.size, mismatchRes.totalSegments)
        assertNull(mismatchRes.cachedBuffer)
        assertNull(mismatchRes.existingInFlight)

        val staleGenRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            pausedChunk = oldChunks[1],
            pausedChunkKey = oldKeys[1],
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to staleGenInFlight),
        ) as NextChunkResolver.PostPauseStep.PlayChunk
        assertNull(staleGenRes.existingInFlight)

        val matchRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            pausedChunk = oldChunks[1],
            pausedChunkKey = oldKeys[1],
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to matchingInFlight),
        ) as NextChunkResolver.PostPauseStep.PlayChunk
        assertEquals(matchingInFlight, matchRes.existingInFlight)

        // 2. Cached buffer at shifted index 1 is picked up atomically after pause.
        val populatedBufferModel = LookaheadBufferModel().apply { put(buf(1, 42)) }
        val cachedRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            pausedChunk = oldChunks[1],
            pausedChunkKey = oldKeys[1],
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = populatedBufferModel,
            inFlightSyntheses = emptyMap(),
        ) as NextChunkResolver.PostPauseStep.PlayChunk
        assertEquals(1, cachedRes.chunkIndex)
        assertEquals(42.toByte(), cachedRes.cachedBuffer!!.pcmData[0])

        // 3. Paused before dropped trailing block 3 -> EndOfDocument.
        val eofPauseRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            pausedChunk = oldChunks[3],
            pausedChunkKey = oldKeys[3],
            isFirstChunk = false,
            currentChunkIndex = 1,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = populatedBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(NextChunkResolver.PostPauseStep.EndOfDocument, eofPauseRes)

        // 4. resolvePostAwaitStep uses awaitedBuffer when surviving chunk shifted index,
        // falls back to bufferModel.get(resolvedIdx) when awaited chunk itself was dropped,
        // and attaches to matching existingInFlight when readyBuffer is null.
        val awaitedSurvivedBuf = buf(2, 99)
        val postAwaitSurvived = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[2],
            awaitedChunkKey = oldKeys[2],
            awaitedBuffer = awaitedSurvivedBuf,
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = populatedBufferModel,
            inFlightSyntheses = mapOf(1 to matchingInFlight),
        ) as NextChunkResolver.PostAwaitStep.PlayChunk
        assertEquals(1, postAwaitSurvived.chunkIndex)
        assertEquals(99.toByte(), postAwaitSurvived.readyBuffer!!.pcmData[0])
        assertNull(postAwaitSurvived.existingInFlight)

        val postAwaitDropped = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            awaitedBuffer = null,
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = populatedBufferModel,
            inFlightSyntheses = emptyMap(),
        ) as NextChunkResolver.PostAwaitStep.PlayChunk
        assertEquals(1, postAwaitDropped.chunkIndex)
        assertEquals(42.toByte(), postAwaitDropped.readyBuffer!!.pcmData[0])
        assertNull(postAwaitDropped.existingInFlight)

        val postAwaitInFlight = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            awaitedBuffer = null,
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to matchingInFlight),
        ) as NextChunkResolver.PostAwaitStep.PlayChunk
        assertEquals(1, postAwaitInFlight.chunkIndex)
        assertEquals(newKeys[1], postAwaitInFlight.chunkKey)
        assertNull(postAwaitInFlight.readyBuffer)
        assertEquals(matchingInFlight, postAwaitInFlight.existingInFlight)

        val postAwaitMismatchedInFlight = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            awaitedBuffer = null,
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to staleKeyInFlight),
        ) as NextChunkResolver.PostAwaitStep.PlayChunk
        assertNull(postAwaitMismatchedInFlight.readyBuffer)
        assertNull(postAwaitMismatchedInFlight.existingInFlight)

        val postAwaitEof = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = newKeys,
            awaitedChunk = oldChunks[3],
            awaitedChunkKey = oldKeys[3],
            awaitedBuffer = null,
            isFirstChunk = false,
            currentChunkIndex = 1,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = populatedBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(NextChunkResolver.PostAwaitStep.EndOfDocument, postAwaitEof)

        // 5. Missing chunkKey when chunkKeys is shorter than chunks returns EndOfDocument (not stale key fallback).
        val shortKeys = newKeys.subList(0, 1)
        val shortPauseRes = NextChunkResolver.resolvePostPauseStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = shortKeys,
            pausedChunk = oldChunks[1],
            pausedChunkKey = oldKeys[1],
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(NextChunkResolver.PostPauseStep.EndOfDocument, shortPauseRes)

        val shortAwaitRes = NextChunkResolver.resolvePostAwaitStep(
            gen = 7L,
            chunks = newChunks,
            chunkKeys = shortKeys,
            awaitedChunk = oldChunks[1],
            awaitedChunkKey = oldKeys[1],
            awaitedBuffer = null,
            isFirstChunk = false,
            currentChunkIndex = 0,
            currentByteOffset = 0,
            totalSegments = newSegments.size,
            bufferModel = emptyBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(NextChunkResolver.PostAwaitStep.EndOfDocument, shortAwaitRes)
    }

    @Test
    fun resolveColdStartTargetTracksShiftedBufferedInFlightAndDroppedKeys() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 1, "Dropped promo.", false, 12, 26),
            SentenceSegment(2, 2, "Block two.", false, 27, 37),
        )
        val oldChunks = SynthChunkPacker.pack(oldSegments, startIndex = 0, breathGroupEnabled = false)
        val oldKeys = SegmentRemapper.buildChunkKeys(oldChunks, SegmentRemapper.buildKeys(oldSegments))

        // While cold start suspended in ensureTtsBound(), block 1 was dropped so block 2 shifted 2 -> 1.
        val newSegments = listOf(
            SentenceSegment(0, 0, "Block zero.", false, 0, 11),
            SentenceSegment(1, 2, "Block two.", false, 12, 22),
        )
        val newChunks = SynthChunkPacker.pack(newSegments, startIndex = 0, breathGroupEnabled = false)
        val newKeys = SegmentRemapper.buildChunkKeys(newChunks, SegmentRemapper.buildKeys(newSegments))

        val emptyBufferModel = LookaheadBufferModel()
        val shiftedTarget = NextChunkResolver.resolveColdStartTarget(
            expectedGen = 5L,
            currentGen = 5L,
            chunks = newChunks,
            chunkKeys = newKeys,
            chunkKey = oldKeys[2],
            bufferModel = emptyBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(NextChunkResolver.ColdStartTarget.StartCold(chunkIndex = 1), shiftedTarget)

        // Lookahead finished buffering shifted block 2 at liveIdx=1 during ensureTtsBound().
        val bufferedAtLiveIdx = SentenceAudioBuffer(
            sentenceIndex = 1,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(480) { 17 },
            wordMarkers = emptyList(),
        )
        val populatedBufferModel = LookaheadBufferModel().apply { put(bufferedAtLiveIdx) }
        val bufferedTarget = NextChunkResolver.resolveColdStartTarget(
            expectedGen = 5L,
            currentGen = 5L,
            chunks = newChunks,
            chunkKeys = newKeys,
            chunkKey = oldKeys[2],
            bufferModel = populatedBufferModel,
            inFlightSyntheses = emptyMap(),
        )
        assertEquals(
            NextChunkResolver.ColdStartTarget.AlreadyBuffered(chunkIndex = 1, buffer = bufferedAtLiveIdx),
            bufferedTarget,
        )

        // Lookahead started synthesizing shifted block 2 at liveIdx=1 during ensureTtsBound().
        val matchingInFlight = TtsLookaheadEngine.InFlightSynthesis(
            gen = 5L,
            chunkKey = newKeys[1],
            deferred = CompletableDeferred(),
            isColdPlayback = false,
            utteranceId = "u-live",
        )
        val inFlightTarget = NextChunkResolver.resolveColdStartTarget(
            expectedGen = 5L,
            currentGen = 5L,
            chunks = newChunks,
            chunkKeys = newKeys,
            chunkKey = oldKeys[2],
            bufferModel = emptyBufferModel,
            inFlightSyntheses = mapOf(1 to matchingInFlight),
        )
        assertEquals(
            NextChunkResolver.ColdStartTarget.AlreadyInFlight(chunkIndex = 1, existingInFlight = matchingInFlight),
            inFlightTarget,
        )

        // Stale-gen or mismatched-key entry at liveIdx=1 does not block cold start.
        val staleGenInFlight = matchingInFlight.copy(gen = 4L)
        val staleKeyInFlight = matchingInFlight.copy(chunkKey = oldKeys[1])
        assertEquals(
            NextChunkResolver.ColdStartTarget.StartCold(chunkIndex = 1),
            NextChunkResolver.resolveColdStartTarget(
                expectedGen = 5L,
                currentGen = 5L,
                chunks = newChunks,
                chunkKeys = newKeys,
                chunkKey = oldKeys[2],
                bufferModel = emptyBufferModel,
                inFlightSyntheses = mapOf(1 to staleGenInFlight),
            ),
        )
        assertEquals(
            NextChunkResolver.ColdStartTarget.StartCold(chunkIndex = 1),
            NextChunkResolver.resolveColdStartTarget(
                expectedGen = 5L,
                currentGen = 5L,
                chunks = newChunks,
                chunkKeys = newKeys,
                chunkKey = oldKeys[2],
                bufferModel = emptyBufferModel,
                inFlightSyntheses = mapOf(1 to staleKeyInFlight),
            ),
        )

        // Dropped chunkKey during ensureTtsBound() returns Dropped.
        assertEquals(
            NextChunkResolver.ColdStartTarget.Dropped,
            NextChunkResolver.resolveColdStartTarget(
                expectedGen = 5L,
                currentGen = 5L,
                chunks = newChunks,
                chunkKeys = newKeys,
                chunkKey = oldKeys[1],
                bufferModel = emptyBufferModel,
                inFlightSyntheses = emptyMap(),
            ),
        )

        // Generation change during ensureTtsBound() returns StaleGeneration.
        assertEquals(
            NextChunkResolver.ColdStartTarget.StaleGeneration,
            NextChunkResolver.resolveColdStartTarget(
                expectedGen = 5L,
                currentGen = 6L,
                chunks = newChunks,
                chunkKeys = newKeys,
                chunkKey = oldKeys[2],
                bufferModel = emptyBufferModel,
                inFlightSyntheses = emptyMap(),
            ),
        )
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
