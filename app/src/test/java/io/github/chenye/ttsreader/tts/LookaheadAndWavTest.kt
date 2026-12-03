package io.github.chenye.ttsreader.tts

import org.junit.Assert.assertEquals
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
