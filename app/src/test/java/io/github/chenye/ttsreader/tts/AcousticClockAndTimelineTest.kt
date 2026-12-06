package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.SentenceSegment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AcousticClockAndTimelineTest {

    @Test
    fun acousticClockTrackerUsesDeviceColdStartLatencyExtrapolatesFreshTimestampsAndClampsMonotonically() {
        val sr = 24_000
        val tracker = AcousticClockTracker()
        tracker.configure(sr)

        // 1. Cold-start before getTimestamp locks: Bluetooth (~180ms = 4320 frames) vs Speaker (~35ms = 840 frames)
        val btCold = tracker.update(
            rawPlaybackHead = 6_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = false,
            timestampFramePosition = 0L,
            timestampNanoTime = 0L,
            nowNs = 1_000_000_000L,
        )
        assertEquals(6_000L - 4_320L, btCold) // 1680 frames

        tracker.resetForSeekOrFlush(0L)
        val speakerCold = tracker.update(
            rawPlaybackHead = 2_000L,
            totalWrittenFrames = 24_000L,
            deviceType = 2, // TYPE_BUILTIN_SPEAKER
            hasTimestamp = false,
            timestampFramePosition = 0L,
            timestampNanoTime = 0L,
            nowNs = 1_000_000_000L,
        )
        assertEquals(2_000L - 840L, speakerCold) // 1160 frames

        // 2. Valid & fresh timestamp (< 500 ms): extrapolates framePosition + elapsed * sr
        // tsFrame = 3_600 at t=1.000s, now=1.020s (20ms = 480 frames) -> acoustic = 4_080
        // rawHead = 9_600 -> measured latency = 9_600 - 4_080 = 5_520 frames (230 ms)
        val t0 = 2_000_000_000L
        val btLocked = tracker.update(
            rawPlaybackHead = 9_600L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 3_600L,
            timestampNanoTime = t0,
            nowNs = t0 + 20_000_000L,
        )
        assertEquals(4_080L, btLocked)
        assertTrue(tracker.hasLockedTimestampLatency())
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))

        // 3. Stale timestamp (>= 500 ms) falls back to rawHead - EMA latency (5_520 frames)
        val btStale = tracker.update(
            rawPlaybackHead = 15_520L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 3_600L,
            timestampNanoTime = t0,
            nowNs = t0 + 600_000_000L,
        )
        assertEquals(10_000L, btStale)

        // 4. Monotonic clamp: jittered lower rawPlaybackHead cannot regress acousticFrame
        val clampedBack = tracker.update(
            rawPlaybackHead = 11_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = false,
            timestampFramePosition = 0L,
            timestampNanoTime = 0L,
            nowNs = t0 + 610_000_000L,
        )
        assertEquals(10_000L, clampedBack)

        // 5. After seek/flush reset, last measured latency for BT A2DP (230ms) is remembered for cold-start!
        tracker.resetForSeekOrFlush(0L)
        assertFalse(tracker.hasLockedTimestampLatency())
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))
        val resumedBtCold = tracker.update(
            rawPlaybackHead = 7_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = false,
            timestampFramePosition = 0L,
            timestampNanoTime = 0L,
            nowNs = t0 + 700_000_000L,
        )
        assertEquals(7_000L - 5_520L, resumedBtCold)

        // 6. Clamped <= totalWrittenFrames (rawHead overshoot & timestamp extrapolation)
        val clampedEnd = tracker.update(
            rawPlaybackHead = 30_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = false,
            timestampFramePosition = 0L,
            timestampNanoTime = 0L,
            nowNs = t0 + 710_000_000L,
        )
        assertEquals(24_000L - 5_520L, clampedEnd)

        val clampedAtWrittenCap = tracker.update(
            rawPlaybackHead = 24_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 23_900L,
            timestampNanoTime = t0 + 710_000_000L,
            nowNs = t0 + 790_000_000L,
        )
        assertEquals(24_000L, clampedAtWrittenCap)
    }

    @Test
    fun acousticClockTrackerRejectsStalePreFlushTimestampsAndOutOfRangeFramePositions() {
        val sr = 24_000
        val tracker = AcousticClockTracker()
        tracker.configure(sr)

        // Lock Bluetooth A2DP latency to 230 ms (5,520 frames)
        val tPre = 10_000_000_000L
        tracker.update(
            rawPlaybackHead = 9_600L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 3_600L,
            timestampNanoTime = tPre,
            nowNs = tPre + 20_000_000L,
        )
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))

        // Flush / seek at tReset = tPre + 100 ms; playback restarts from 0
        val tReset = tPre + 100_000_000L
        tracker.resetForSeekOrFlush(baseFrame = 0L, nowNs = tReset)
        assertFalse(tracker.hasLockedTimestampLatency())

        // 1. Pre-flush timestamp (timestampNanoTime < resetAtNanoTime, still < 500ms old) MUST be rejected
        val afterPreFlushTs = tracker.update(
            rawPlaybackHead = 6_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 9_000L,
            timestampNanoTime = tPre + 50_000_000L, // < tReset!
            nowNs = tReset + 20_000_000L,
        )
        assertFalse(tracker.hasLockedTimestampLatency())
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))
        assertEquals(6_000L - 5_520L, afterPreFlushTs)

        // 2. Timestamp with post-reset nanoTime but stale pre-flush framePosition (> safeRawHead + jitter) MUST be rejected
        val afterFutureFrameTs = tracker.update(
            rawPlaybackHead = 7_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 50_000L, // >> 7_000 + 600 jitter frames
            timestampNanoTime = tReset + 30_000_000L,
            nowNs = tReset + 40_000_000L,
        )
        assertFalse(tracker.hasLockedTimestampLatency())
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))
        assertEquals(7_000L - 5_520L, afterFutureFrameTs)

        // 3. Legitimate post-reset timestamp locks normally
        val lockedPostFlush = tracker.update(
            rawPlaybackHead = 10_000L,
            totalWrittenFrames = 24_000L,
            deviceType = AudioDeviceLatency.TYPE_BLUETOOTH_A2DP,
            hasTimestamp = true,
            timestampFramePosition = 4_000L,
            timestampNanoTime = tReset + 60_000_000L,
            nowNs = tReset + 80_000_000L, // +20ms = +480 frames -> acoustic 4,480 -> latency 5,520 frames (230ms)
        )
        assertTrue(tracker.hasLockedTimestampLatency())
        assertEquals(4_480L, lockedPostFlush)
        assertEquals(230L, tracker.currentLatencyMs(AudioDeviceLatency.TYPE_BLUETOOTH_A2DP))
    }

    @Test
    fun audioTimelineKeepsSilenceAssociatedWithTrailingSegmentPreventsPrehighlightAndSupportsNanoLiveRemap() {
        val oldSegments = listOf(
            SentenceSegment(0, 0, "Cookie banner.", false, 0, 14),
            SentenceSegment(1, 1, "First real sentence. Second real sentence.", false, 15, 57)
                .copy(text = "First real sentence."),
            SentenceSegment(2, 1, "Second real sentence.", false, 36, 57),
            SentenceSegment(3, 2, "Next paragraph sentence.", false, 58, 82),
        )
        val oldChunks = SynthChunkPacker.pack(
            segments = oldSegments,
            startIndex = 1,
            breathGroupEnabled = true,
            targetChunkChars = 360,
        )
        val oldKeys = SegmentRemapper.buildChunkKeys(oldChunks, SegmentRemapper.buildKeys(oldSegments))
        val chunksByKey = HashMap<ChunkMatchKey, SynthChunk>()
        for (i in oldChunks.indices) chunksByKey[oldKeys[i]] = oldChunks[i]

        // Chunk 1 covers segment 1..1 ("First real sentence."), Chunk 2 covers segments 2..2 or 2..3 depending on blockId
        // With blockIds (1, 1, 2): oldChunks[0]=seg 0, oldChunks[1]=seg 1 (cold start 1 seg), oldChunks[2]=seg 2, oldChunks[3]=seg 3
        val chunk1Key = oldKeys[1]
        val chunk2Key = oldKeys[2]
        val chunk1Buf = SentenceAudioBuffer(
            sentenceIndex = 1,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(24_000 * 2), // 1s = 24,000 frames
            wordMarkers = listOf(WordMarker(frame = 400, charStart = 0, charEnd = 5)),
        )
        val chunk2Buf = SentenceAudioBuffer(
            sentenceIndex = 2,
            sampleRateHz = 24_000,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
            pcmData = ByteArray(24_000 * 2), // 1s = 24,000 frames
            wordMarkers = listOf(WordMarker(frame = 500, charStart = 0, charEnd = 6)),
        )

        val timeline = AudioTimeline()
        // Chunk 1: [0, 24_000), Silence: [24_000, 31_200), Chunk 2: [31_200, 55_200)
        timeline.appendSpeech(
            AudioTimelineEntry.SpeechEntry(
                chunkKey = chunk1Key,
                fallbackBuffer = chunk1Buf,
                startFrameInChunk = 0,
                totalFrames = 24_000,
                sampleRateHz = 24_000,
                bytesPerFrame = 2,
                startSegmentIndex = 1,
                trackStartFrame = 0L,
                trackEndFrame = 24_000L,
            ),
        )
        timeline.appendSilence(
            AudioTimelineEntry.SilenceEntry(
                associatedSegmentIndex = oldChunks[1].lastSegmentIndex,
                associatedChunkKey = chunk1Key,
                trackStartFrame = 24_000L,
                trackEndFrame = 31_200L,
            ),
        )
        timeline.appendSpeech(
            AudioTimelineEntry.SpeechEntry(
                chunkKey = chunk2Key,
                fallbackBuffer = chunk2Buf,
                startFrameInChunk = 0,
                totalFrames = 24_000,
                sampleRateHz = 24_000,
                bytesPerFrame = 2,
                startSegmentIndex = 2,
                trackStartFrame = 31_200L,
                trackEndFrame = 55_200L,
            ),
        )

        // Frame 200 (before chunk1's first marker at 400) -> segment 1, activeWordRange == null (no pre-highlight!)
        val eBeforeOnset = timeline.entryAtFrame(200L) as AudioTimelineEntry.SpeechEntry
        val posBeforeOnset = chunksByKey[eBeforeOnset.chunkKey]!!.resolvePlaybackPosition(
            chunk1Buf.wordMarkers,
            frame = 200,
            totalFrames = 24_000,
        )
        assertEquals(1, posBeforeOnset.segmentIndex)
        assertNull(posBeforeOnset.activeWordRange)

        // Frame 26_000 (inside SilenceEntry) -> stays on Chunk 1's trailing segment (1), NEVER jumps to Chunk 2!
        val eSilence = timeline.entryAtFrame(26_000L)
        assertTrue(eSilence is AudioTimelineEntry.SilenceEntry)
        assertEquals(1, (eSilence as AudioTimelineEntry.SilenceEntry).associatedSegmentIndex)

        // Frame 31_400 (200 frames into Chunk 2, before Chunk 2's first marker at 500) -> segment 2, activeWordRange == null
        val eChunk2PreOnset = timeline.entryAtFrame(31_400L) as AudioTimelineEntry.SpeechEntry
        val frameInChunk2 = (31_400L - eChunk2PreOnset.trackStartFrame).toInt()
        val posChunk2PreOnset = chunksByKey[eChunk2PreOnset.chunkKey]!!.resolvePlaybackPosition(
            chunk2Buf.wordMarkers,
            frame = frameInChunk2,
            totalFrames = 24_000,
        )
        assertEquals(2, posChunk2PreOnset.segmentIndex)
        assertNull(posChunk2PreOnset.activeWordRange)

        // Frame 31_700 (500 frames into Chunk 2 == marker frame) -> highlights "Second"!
        val posChunk2Word = chunksByKey[eChunk2PreOnset.chunkKey]!!.resolvePlaybackPosition(
            chunk2Buf.wordMarkers,
            frame = 500,
            totalFrames = 24_000,
        )
        assertEquals(2, posChunk2Word.segmentIndex)
        assertEquals(0..5, posChunk2Word.activeWordRange)

        // NanoBlockFilter drops block 0 ("Cookie banner.") -> segment indices shift down by 1!
        val newSegments = listOf(
            SentenceSegment(0, 1, "First real sentence.", false, 0, 20),
            SentenceSegment(1, 1, "Second real sentence.", false, 21, 42),
            SentenceSegment(2, 2, "Next paragraph sentence.", false, 43, 67),
        )
        val newChunks = SynthChunkPacker.pack(
            segments = newSegments,
            startIndex = 0,
            breathGroupEnabled = true,
            targetChunkChars = 360,
        )
        val newKeys = SegmentRemapper.buildChunkKeys(newChunks, SegmentRemapper.buildKeys(newSegments))
        val remappedByKey = HashMap<ChunkMatchKey, SynthChunk>()
        for (i in newChunks.indices) remappedByKey[newKeys[i]] = newChunks[i]

        // Existing SpeechEntry and SilenceEntry resolve dynamically by chunkKey to new segment indices (0 and 1)!
        assertNotNull(remappedByKey[chunk1Key])
        assertEquals(0, remappedByKey[chunk1Key]!!.lastSegmentIndex)
        assertEquals(1, remappedByKey[chunk2Key]!!.firstSegmentIndex)
    }

    @Test
    fun audioTimelineFinalizesStreamingSpeechEntryContiguously() {
        val timeline = AudioTimeline()
        val key = ChunkMatchKey(listOf(SegmentMatchKey(0, "Hello.", 0)))
        timeline.appendSpeech(
            AudioTimelineEntry.SpeechEntry(
                chunkKey = key,
                fallbackBuffer = null,
                startFrameInChunk = 0,
                totalFrames = 0,
                sampleRateHz = 24_000,
                bytesPerFrame = 2,
                startSegmentIndex = 0,
                trackStartFrame = 0L,
                trackEndFrame = Long.MAX_VALUE,
                isStreaming = true,
            ),
        )
        assertTrue((timeline.entryAtFrame(12_000L) as AudioTimelineEntry.SpeechEntry).isStreaming)

        val buf = SentenceAudioBuffer(0, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1, ByteArray(24_000), emptyList())
        timeline.finalizeStreamingSpeech(
            chunkKey = key,
            finalizedBuffer = buf,
            finalTrackEndFrame = 12_000L,
            finalTotalFrames = 12_000,
        )
        val finalized = timeline.entryAtFrame(6_000L) as AudioTimelineEntry.SpeechEntry
        assertFalse(finalized.isStreaming)
        assertEquals(12_000L, finalized.trackEndFrame)
        assertNull(timeline.entryAtFrame(12_000L))
    }

    @Test
    fun acousticSpanMarkerCalibratorFixesUnscaled1xMarkersWithoutDoubleScalingRateScaledEngines() {
        val sr = 24_000
        val textLen = 60

        // 1. rate = 1.0f -> never rescales
        val m1x = listOf(
            WordMarker(frame = 480, charStart = 0, charEnd = 6),
            WordMarker(frame = 20_000, charStart = 30, charEnd = 36),
            WordMarker(frame = 42_000, charStart = 50, charEnd = 59),
        )
        val res1x = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = m1x,
            speechRate = 1.0f,
            firstActiveFrame = 480,
            lastActiveFrameExclusive = 48_480,
            totalRawFrames = 49_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.RATE_SCALED, res1x.timebase)
        assertEquals(m1x, res1x.markers)

        // 2. rate = 2.0f with unscaled 1.0x overflow markers (maxFrame > activeEnd) -> scaled by 1/2.0
        val unscaledFast = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 6),
            WordMarker(frame = 24_000, charStart = 30, charEnd = 36),
            WordMarker(frame = 40_000, charStart = 50, charEnd = 59),
        )
        val calFast = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = unscaledFast,
            speechRate = 2.0f,
            firstActiveFrame = 480,
            lastActiveFrameExclusive = 24_480,
            totalRawFrames = 25_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.UNSCALED_1X, calFast.timebase)
        assertEquals(listOf(480, 12_000, 20_000), calFast.markers.map { it.frame })

        // 3. rate = 2.0f with ALREADY rate-scaled markers -> MUST remain RATE_SCALED (no double-scaling!)
        val rateScaledFast = listOf(
            WordMarker(frame = 480, charStart = 0, charEnd = 6),
            WordMarker(frame = 12_000, charStart = 30, charEnd = 36),
            WordMarker(frame = 20_000, charStart = 50, charEnd = 59),
        )
        val keepFast = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = rateScaledFast,
            speechRate = 2.0f,
            firstActiveFrame = 480,
            lastActiveFrameExclusive = 24_480,
            totalRawFrames = 25_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.RATE_SCALED, keepFast.timebase)
        assertEquals(rateScaledFast, keepFast.markers)

        // 4. rate = 1.25f with in-bounds unscaled 1.0x markers (last word at charStart/L = 0.70 -> 0.875 * activeEnd <= activeEnd)
        val unscaledModerate = listOf(
            WordMarker(frame = 600, charStart = 0, charEnd = 5),
            WordMarker(frame = 15_000, charStart = 18, charEnd = 24),
            WordMarker(frame = 35_000, charStart = 42, charEnd = 59), // 42/60 = 0.70; 35000/40000 = 0.875 ~= 0.70 * 1.25
        )
        val calModerate = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = unscaledModerate,
            speechRate = 1.25f,
            firstActiveFrame = 480,
            lastActiveFrameExclusive = 40_000,
            totalRawFrames = 40_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.UNSCALED_1X, calModerate.timebase)
        assertEquals(listOf(480, 12_000, 28_000), calModerate.markers.map { it.frame })

        // 5. rate = 0.5f with unscaled 1.0x markers (compressed into first half of PCM) -> scaled up by 2.0
        val unscaledSlow = listOf(
            WordMarker(frame = 480, charStart = 0, charEnd = 6),
            WordMarker(frame = 24_000, charStart = 30, charEnd = 36),
            WordMarker(frame = 40_000, charStart = 50, charEnd = 59),
        )
        val calSlow = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = unscaledSlow,
            speechRate = 0.5f,
            firstActiveFrame = 960,
            lastActiveFrameExclusive = 96_000,
            totalRawFrames = 96_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.UNSCALED_1X, calSlow.timebase)
        assertEquals(listOf(960, 48_000, 80_000), calSlow.markers.map { it.frame })

        // 6. rate = 0.5f with ALREADY rate-scaled markers -> feasibility gate blocks double-scaling!
        val rateScaledSlow = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 6),
            WordMarker(frame = 48_000, charStart = 30, charEnd = 36),
            WordMarker(frame = 80_000, charStart = 50, charEnd = 59),
        )
        val keepSlow = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = rateScaledSlow,
            speechRate = 0.5f,
            firstActiveFrame = 960,
            lastActiveFrameExclusive = 96_000,
            totalRawFrames = 96_000,
            spokenTextLength = textLen,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.RATE_SCALED, keepSlow.timebase)
        assertEquals(rateScaledSlow, keepSlow.markers)

        // 7. Coverage guard: short sentence with long final word ("Hello internationalization.") at 0.5x
        // must NOT misclassify a rate-scaled engine due to low charStart/L = 0.24
        val longFinalWordMarkers = listOf(
            WordMarker(frame = 0, charStart = 0, charEnd = 5),
            WordMarker(frame = 7_200, charStart = 6, charEnd = 24),
        )
        val guarded = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = longFinalWordMarkers,
            speechRate = 0.5f,
            firstActiveFrame = 0,
            lastActiveFrameExclusive = 48_000,
            totalRawFrames = 48_000,
            spokenTextLength = 25,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.RATE_SCALED, guarded.timebase)
        assertEquals(longFinalWordMarkers, guarded.markers)

        // 8. 200ms quantized Star markers at 2.0x unscaled: dequantize in 1.0x space before scaling by 1/2.0
        val starMarkers = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 5),
            WordMarker(frame = 4_800, charStart = 6, charEnd = 11),
            WordMarker(frame = 9_600, charStart = 12, charEnd = 17),
            WordMarker(frame = 14_400, charStart = 18, charEnd = 24),
        )
        val calStar = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = starMarkers,
            speechRate = 2.0f,
            firstActiveFrame = 480, // 20ms at 2.0x (1.0x anchor = 960)
            lastActiveFrameExclusive = 8_880,
            totalRawFrames = 9_000,
            spokenTextLength = 24,
            sampleRateHz = sr,
        )
        assertEquals(MarkerTimebase.UNSCALED_1X, calStar.timebase)
        assertEquals(listOf(480, 1_440, 2_400, 4_800), calStar.markers.map { it.frame })

        // 9. Streaming calibration helper applies session timebase and leading trim consistently
        val streamed = AcousticSpanMarkerCalibrator.calibrateStreamingMarkers(
            markers = starMarkers,
            speechRate = 2.0f,
            firstActiveFrame = 480,
            trimmedLeadingFrames = 48,
            sampleRateHz = sr,
            knownUnscaled1x = true,
        )
        assertEquals(listOf(432, 1_392, 2_352, 4_752), streamed.map { it.frame })
    }

    @Test
    fun compliantRateScaledWith200To400msLeadingSilenceIsNotMisclassified() {
        val sr = 24_000
        val textLen = 48
        val rates = listOf(0.85f, 1.25f, 1.40f)
        val leadSilenceFramesList = listOf(4_800, 7_200, 9_600) // 200 ms, 300 ms, 400 ms

        for (rate in rates) {
            for (lead in leadSilenceFramesList) {
                val activeSpan = 14_400 // 600 ms active speech
                val lastActive = lead + activeSpan
                val totalFrames = lastActive + 1_200
                val markers = listOf(
                    WordMarker(frame = lead, charStart = 0, charEnd = 6),
                    WordMarker(frame = lead + (activeSpan * 0.35).toInt(), charStart = 17, charEnd = 23),
                    WordMarker(frame = lead + (activeSpan * 0.72).toInt(), charStart = 35, charEnd = 47),
                )

                val result = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
                    markers = markers,
                    speechRate = rate,
                    firstActiveFrame = lead,
                    lastActiveFrameExclusive = lastActive,
                    totalRawFrames = totalFrames,
                    spokenTextLength = textLen,
                    sampleRateHz = sr,
                )
                assertEquals(
                    "Expected RATE_SCALED for rate=$rate lead=$lead",
                    MarkerTimebase.RATE_SCALED,
                    result.timebase,
                )
                assertEquals(
                    "Expected confident RATE_SCALED classification for rate=$rate lead=$lead",
                    TimebaseClassification.RATE_SCALED,
                    result.classification,
                )
                assertEquals(markers, result.markers)
            }
        }
    }

    @Test
    fun compliantRateScaledShort200msQuantizedClipsAt13xTo15xNeverMisclassifyAsUnscaled() {
        val sr = 24_000
        val firstActive = 480 // 20 ms
        val rates = listOf(1.3f, 1.4f, 1.5f)

        // 2-word short quantized clip: "Hello world" (len=11), both quantized into 200 ms bucket (4800)
        val twoWordQuantized = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 5),
            WordMarker(frame = 4_800, charStart = 6, charEnd = 11),
        )
        // 3-word short quantized clip: "Short test clip." (len=16), quantized to [4800, 4800, 9600]
        val threeWordQuantized = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 5),
            WordMarker(frame = 4_800, charStart = 6, charEnd = 10),
            WordMarker(frame = 9_600, charStart = 11, charEnd = 16),
        )

        for (rate in rates) {
            val res2 = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
                markers = twoWordQuantized,
                speechRate = rate,
                firstActiveFrame = firstActive,
                lastActiveFrameExclusive = 5_280,
                totalRawFrames = 5_600,
                spokenTextLength = 11,
                sampleRateHz = sr,
            )
            assertEquals("2-word quantized clip at ${rate}x must stay RATE_SCALED", MarkerTimebase.RATE_SCALED, res2.timebase)
            assertTrue("2-word quantized clip must not classify as UNSCALED_1X", res2.classification != TimebaseClassification.UNSCALED_1X)
            assertEquals(listOf(480, 2_640), res2.markers.map { it.frame })

            val res3 = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
                markers = threeWordQuantized,
                speechRate = rate,
                firstActiveFrame = firstActive,
                lastActiveFrameExclusive = 7_680,
                totalRawFrames = 8_400,
                spokenTextLength = 16,
                sampleRateHz = sr,
            )
            assertEquals("3-word quantized clip at ${rate}x must stay RATE_SCALED", MarkerTimebase.RATE_SCALED, res3.timebase)
            assertEquals(TimebaseClassification.RATE_SCALED, res3.classification)
            assertEquals(listOf(480, 2_880, 4_800), res3.markers.map { it.frame })
        }
    }

    @Test
    fun calibratesMildRatesAcross085xTo15xWithoutFalsePositivesOnRateScaledProsodyVariance() {
        val sr = 24_000
        val textLen = 60
        val firstActive = 960
        val activeSpan = 24_000
        val lastActive = firstActive + activeSpan
        val totalFrames = lastActive + 1_200
        val charStarts = listOf(0, 12, 24, 36, 48)
        val rates = listOf(0.85f, 0.90f, 0.95f, 1.05f, 1.10f, 1.15f, 1.25f, 1.50f)

        for (rate in rates) {
            // 1. UNSCALED_1X markers at rate: pre-stretch 1.0x frames = rate * actualFrame
            val unscaledMarkers = charStarts.map { cs ->
                val frac = cs.toDouble() / textLen.toDouble()
                val actualFrame = firstActive + (frac * activeSpan)
                WordMarker(
                    frame = kotlin.math.round(actualFrame * rate).toInt(),
                    charStart = cs,
                    charEnd = cs + 5,
                )
            }
            val unscaledRes = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
                markers = unscaledMarkers,
                speechRate = rate,
                firstActiveFrame = firstActive,
                lastActiveFrameExclusive = lastActive,
                totalRawFrames = totalFrames,
                spokenTextLength = textLen,
                sampleRateHz = sr,
            )
            assertEquals("Expected UNSCALED_1X at rate=$rate", MarkerTimebase.UNSCALED_1X, unscaledRes.timebase)
            assertEquals("Expected confident UNSCALED_1X at rate=$rate", TimebaseClassification.UNSCALED_1X, unscaledRes.classification)

            // 2. Compliant RATE_SCALED with realistic alternating prosody variance (+/-3.5% of span)
            val jitterFracs = listOf(0.0, -0.025, +0.030, -0.030, +0.020)
            val rateScaledWithProsody = charStarts.mapIndexed { idx, cs ->
                val frac = (cs.toDouble() / textLen.toDouble() + jitterFracs[idx]).coerceIn(0.0, 0.95)
                WordMarker(
                    frame = firstActive + (frac * activeSpan).toInt(),
                    charStart = cs,
                    charEnd = cs + 5,
                )
            }
            val scaledRes = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
                markers = rateScaledWithProsody,
                speechRate = rate,
                firstActiveFrame = firstActive,
                lastActiveFrameExclusive = lastActive,
                totalRawFrames = totalFrames,
                spokenTextLength = textLen,
                sampleRateHz = sr,
            )
            assertEquals("RATE_SCALED with prosody variance must not rescale at rate=$rate", MarkerTimebase.RATE_SCALED, scaledRes.timebase)
            assertTrue(
                "RATE_SCALED with prosody variance must never classify as UNSCALED_1X at rate=$rate",
                scaledRes.classification != TimebaseClassification.UNSCALED_1X,
            )
        }
    }

    @Test
    fun multiChunkUnscaled1xPreservesTimebaseAcrossShortOneWordHeading() {
        val sr = 24_000
        val rate = 1.4f
        val session = SessionMarkerTimebaseState()
        val processor = ChunkPostProcessor()

        fun buildToneSamples(leadFrames: Int, activeFrames: Int): ShortArray {
            val samples = ShortArray(leadFrames + activeFrames)
            for (i in 0 until activeFrames) {
                samples[leadFrames + i] =
                    (0.15 * 32_767.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 440.0 * i / sr)).toInt().toShort()
            }
            return samples
        }

        // Chunk 1: full UNSCALED_1X sentence at 1.4x establishes session UNSCALED_1X
        val c1Lead = 480
        val c1Samples = buildToneSamples(c1Lead, 24_000)
        val c1Markers = listOf(
            WordMarker(frame = 672, charStart = 0, charEnd = 5),
            WordMarker(frame = 17_472, charStart = 20, charEnd = 26),
            WordMarker(frame = 27_552, charStart = 32, charEnd = 39),
        )
        val p1 = processor.processShorts(
            samples = c1Samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = c1Markers,
            speechRate = rate,
            spokenTextLength = 40,
            fallbackTimebase = session.fallbackTimebase(rate),
        )
        assertEquals(TimebaseClassification.UNSCALED_1X, p1.markerTimebaseClassification)
        assertTrue(p1.calibratedFromUnscaled1x)
        session.recordChunkClassification(p1.markerTimebaseClassification, rate, c1Markers.isNotEmpty())
        assertTrue(session.detectedUnscaled1x)

        // Chunk 2: short 1-word heading ("Chapter.") -> INDETERMINATE coverage, MUST NOT wipe UNSCALED_1X!
        val c2Lead = 480
        val c2PreRoll = (sr * 18) / 1000 // 432
        val c2TrimLead = c2Lead - c2PreRoll // 48
        val c2Samples = buildToneSamples(c2Lead, 7_200)
        val headingMarkers = listOf(
            WordMarker(frame = 1_400, charStart = 0, charEnd = 8), // 1.0x frame -> 1000 at 1.4x
        )
        val p2 = processor.processShorts(
            samples = c2Samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = headingMarkers,
            speechRate = rate,
            spokenTextLength = 8,
            fallbackTimebase = session.fallbackTimebase(rate),
        )
        assertEquals(TimebaseClassification.INDETERMINATE, p2.markerTimebaseClassification)
        assertTrue("Short heading must fall back to UNSCALED_1X calibration", p2.calibratedFromUnscaled1x)
        assertEquals(listOf(1_000 - c2TrimLead), p2.wordMarkers.map { it.frame })

        session.recordChunkClassification(p2.markerTimebaseClassification, rate, headingMarkers.isNotEmpty())
        assertTrue("Short 1-word heading must preserve detectedUnscaled1x", session.detectedUnscaled1x)

        // Streaming cold-start fallback for subsequent document with unchanged settings still uses UNSCALED_1X
        assertEquals(MarkerTimebase.UNSCALED_1X, session.fallbackTimebase(rate))

        // Reset only when marker settings change / engine released
        session.reset()
        assertFalse(session.detectedUnscaled1x)
        assertEquals(MarkerTimebase.RATE_SCALED, session.fallbackTimebase(rate))
    }
}
