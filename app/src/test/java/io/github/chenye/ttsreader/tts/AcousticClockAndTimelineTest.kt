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
}
