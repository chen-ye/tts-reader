package io.github.chenye.ttsreader.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class ChunkPostProcessorTest {

    @Test
    fun trimsLeadingAndTrailingDeadAirKeepsPreRollAndDecayTailAndShiftsWordMarkers() {
        val sr = 24_000
        // 200 ms leading silence (4800 frames), 300 ms active tone (7200 frames), 300 ms trailing silence (7200 frames)
        val leadFrames = 4_800
        val activeFrames = 7_200
        val trailFrames = 7_200
        val totalFrames = leadFrames + activeFrames + trailFrames
        val samples = ShortArray(totalFrames)
        for (i in 0 until activeFrames) {
            samples[leadFrames + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }

        val markers = listOf(
            WordMarker(frame = leadFrames + 500, charStart = 0, charEnd = 5),
            WordMarker(frame = 100, charStart = 0, charEnd = 1), // inside trimmed lead -> clamps to 0
        )

        val processor = ChunkPostProcessor()
        val result = processor.processShorts(
            samples = samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = markers,
        )

        // Expected pre-roll = 18 ms (432 frames), decay tail = 60 ms (1440 frames)
        val expectedPreRoll = (sr * 18) / 1000
        val expectedDecayTail = (sr * 60) / 1000
        assertEquals(leadFrames - expectedPreRoll, result.trimmedLeadingFrames)
        assertEquals(trailFrames - expectedDecayTail, result.trimmedTrailingFrames)
        assertEquals(expectedPreRoll + activeFrames + expectedDecayTail, result.samples.size)

        // Markers shifted by -trimmedLeadingFrames, clamped >= 0
        assertEquals(500 + expectedPreRoll, result.wordMarkers[0].frame)
        assertEquals(0, result.wordMarkers[1].frame)

        // 7 ms Hann fade-in & fade-out endpoints MUST be exact zero
        assertEquals(0.toShort(), result.samples.first())
        assertEquals(0.toShort(), result.samples.last())
    }

    @Test
    fun removesDcOffsetAcrossChunksViaContinuousStatefulHpf() {
        val sr = 24_000
        val frames = 24_000 // 1 second
        val samples = ShortArray(frames) { i ->
            val ac = 0.12 * sin(2.0 * PI * 300.0 * i / sr)
            val dc = 0.25
            ((dc + ac) * 32_767.0).roundToInt().toShort()
        }

        val processor = ChunkPostProcessor()
        val out = processor.processShorts(samples, sr, channelCount = 1)

        // Measure DC mean in the second half of the chunk after HPF settles
        val tail = out.samples.sliceArray(frames / 2 until frames)
        val meanNormalized = tail.map { it.toDouble() / 32_768.0 }.average()
        assertTrue("Expected DC offset < 0.005 after HPF, got $meanNormalized", abs(meanNormalized) < 0.005)
    }

    @Test
    fun levelsGatedActiveRmsWithUpwardCapGainSmoothingAndSoftClipCeiling() {
        val sr = 24_000
        val frames = 12_000 // 500 ms

        // Very quiet chunk (0.015 RMS) -> requires > +9 dB upward gain, so capped at +9 dB (~2.82x)
        val quiet = ShortArray(frames) { i ->
            (0.0212 * 32_767.0 * sin(2.0 * PI * 400.0 * i / sr)).roundToInt().toShort()
        }
        val processor = ChunkPostProcessor()
        val r0 = processor.processShorts(quiet, sr, channelCount = 1)
        val maxUp = 10.0.pow(9.0 / 20.0)
        assertEquals(maxUp, r0.appliedGain, 0.05)

        // Next chunk is suddenly loud (0.50 peak / ~0.35 RMS -> rawGain ~0.31)
        // Gain smoothing (0.7*prev + 0.3*target, max -2.5 dB step per chunk) must clamp the drop!
        val loud = ShortArray(frames) { i ->
            (0.50 * 32_767.0 * sin(2.0 * PI * 400.0 * i / sr)).roundToInt().toShort()
        }
        val r1 = processor.processShorts(loud, sr, channelCount = 1)
        val minStepRatio = 10.0.pow(-2.5 / 20.0)
        assertTrue(
            "Expected smoothed gain >= prev * -2.5dB (${r0.appliedGain * minStepRatio}), got ${r1.appliedGain}",
            r1.appliedGain >= r0.appliedGain * minStepRatio - 1e-4,
        )
        assertTrue("Expected gain to decrease toward target", r1.appliedGain < r0.appliedGain)

        // Soft clip ceiling: even if appliedGain * 0.50 > 1.0, samples never wrap or saturate at +/- 32767
        val maxSample = r1.samples.maxOf { abs(it.toInt()) }
        assertTrue("Soft-clipped peak must stay below 32767, got $maxSample", maxSample < 32_767)
        // Check softClip directly at extreme drive
        assertTrue(ChunkPostProcessor.softClip(3.0) < 1.0)
        assertEquals(0.5, ChunkPostProcessor.softClip(0.5), 1e-9)
    }

    @Test
    fun processesStereoLittleEndianBytesAndPreservesActiveRmsTarget() {
        val sr = 24_000
        val frames = 12_000
        val stereoShorts = ShortArray(frames * 2) { idx ->
            val f = idx / 2
            (0.08 * 32_767.0 * sin(2.0 * PI * 350.0 * f / sr)).roundToInt().toShort()
        }
        val pcmBytes = ChunkPostProcessor.shortsToBytesLe(stereoShorts)
        val processor = ChunkPostProcessor()
        val processed = processor.process(
            pcmData = pcmBytes,
            sampleRateHz = sr,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 2,
        )
        val outShorts = ChunkPostProcessor.bytesToShortsLe(processed.pcmData)
        // Skip fade-in/out edges and measure middle RMS
        val midStart = (sr * 20 / 1000) * 2
        val midEnd = outShorts.size - midStart
        var sumSq = 0.0
        for (i in midStart until midEnd) {
            val v = outShorts[i].toDouble() / 32_768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / (midEnd - midStart).toDouble())
        assertEquals(0.11, rms, 0.015)
    }

    @Test
    fun computesSyntacticPauseDurationsAndRateScaling() {
        assertEquals(300L, ChunkPostProcessor.computeSyntacticPauseMs(false, 1, false, 1, 1.0f))
        assertEquals(625L, ChunkPostProcessor.computeSyntacticPauseMs(false, 1, false, 2, 1.0f))
        assertEquals(800L, ChunkPostProcessor.computeSyntacticPauseMs(true, 0, false, 1, 1.0f))
        assertEquals(700L, ChunkPostProcessor.computeSyntacticPauseMs(false, 1, true, 2, 1.0f))

        // At 0.5x rate: 1/sqrt(0.5) = 1.414 -> clamped to 1.2x => 300 * 1.2 = 360 ms
        assertEquals(360L, ChunkPostProcessor.computeSyntacticPauseMs(false, 1, false, 1, 0.5f))
        // At 4.0x rate: 1/sqrt(4.0) = 0.5 -> clamped to 0.6x => 800 * 0.6 = 480 ms
        assertEquals(480L, ChunkPostProcessor.computeSyntacticPauseMs(true, 0, false, 1, 4.0f))
    }

    @Test
    fun dequantizes200msGridMarkersIdempotentlyAndPreservesUnquantizedMarkers() {
        val sr = 24_000
        val starMarkers = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 5),   // len=5
            WordMarker(frame = 4_800, charStart = 6, charEnd = 11),  // len=5
            WordMarker(frame = 9_600, charStart = 12, charEnd = 17), // len=5
            WordMarker(frame = 14_400, charStart = 18, charEnd = 24), // len=6
        )

        val dequantized = ChunkPostProcessor.dequantizeQuantizedMarkers(
            markers = starMarkers,
            firstActiveFrame = 960,
            sampleRateHz = sr,
        )
        assertEquals(
            listOf(
                WordMarker(frame = 960, charStart = 0, charEnd = 5),
                WordMarker(frame = 2_880, charStart = 6, charEnd = 11),
                WordMarker(frame = 4_800, charStart = 12, charEnd = 17),
                WordMarker(frame = 9_600, charStart = 18, charEnd = 24),
            ),
            dequantized,
        )

        // Idempotent: second pass leaves already-dequantized markers completely untouched
        val secondPass = ChunkPostProcessor.dequantizeQuantizedMarkers(
            markers = dequantized,
            firstActiveFrame = 960,
            sampleRateHz = sr,
        )
        assertEquals(dequantized, secondPass)

        // Already-unquantized markers (e.g. from patched genai-system-tts) are untouched
        val unquantized = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 5),
            WordMarker(frame = 2_400, charStart = 6, charEnd = 11),
            WordMarker(frame = 7_200, charStart = 12, charEnd = 17),
        )
        assertEquals(
            unquantized,
            ChunkPostProcessor.dequantizeQuantizedMarkers(unquantized, firstActiveFrame = 960, sampleRateHz = sr),
        )

        // Grid markers with +/-2 frame jitter still de-quantize cleanly
        val jittered = listOf(
            WordMarker(frame = 4_798, charStart = 0, charEnd = 4),
            WordMarker(frame = 4_802, charStart = 5, charEnd = 13),
            WordMarker(frame = 9_599, charStart = 14, charEnd = 18),
        )
        val dequantizedJittered = ChunkPostProcessor.dequantizeQuantizedMarkers(
            markers = jittered,
            firstActiveFrame = 960,
            sampleRateHz = sr,
        )
        assertEquals(960, dequantizedJittered[0].frame)
        assertEquals(960 + (4 * (4_800 - 960)) / 12, dequantizedJittered[1].frame)
        assertEquals(4_800, dequantizedJittered[2].frame)

        // < 80% grid-aligned (3/5 = 60%) -> untouched
        val belowThreshold = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 3),
            WordMarker(frame = 5_500, charStart = 4, charEnd = 7),
            WordMarker(frame = 7_100, charStart = 8, charEnd = 11),
            WordMarker(frame = 9_600, charStart = 12, charEnd = 15),
            WordMarker(frame = 14_400, charStart = 16, charEnd = 19),
        )
        assertEquals(
            belowThreshold,
            ChunkPostProcessor.dequantizeQuantizedMarkers(belowThreshold, firstActiveFrame = 960, sampleRateHz = sr),
        )
    }

    @Test
    fun processShortsDequantizesStarMarkersBeforeTrimmingAndLeavesPatchedMarkersUntouched() {
        val sr = 24_000
        // 40 ms leading silence (960 frames), 700 ms active tone (16,800 frames)
        val leadFrames = 960
        val activeFrames = 16_800
        val samples = ShortArray(leadFrames + activeFrames)
        for (i in 0 until activeFrames) {
            samples[leadFrames + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }

        val expectedPreRoll = (sr * 18) / 1000 // 432
        val expectedTrimmedLead = leadFrames - expectedPreRoll // 528

        val starMarkers = listOf(
            WordMarker(frame = 4_800, charStart = 0, charEnd = 5),
            WordMarker(frame = 4_800, charStart = 6, charEnd = 11),
            WordMarker(frame = 9_600, charStart = 12, charEnd = 17),
            WordMarker(frame = 14_400, charStart = 18, charEnd = 24),
        )
        val starResult = ChunkPostProcessor().processShorts(
            samples = samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = starMarkers,
        )
        assertEquals(expectedTrimmedLead, starResult.trimmedLeadingFrames)
        assertEquals(
            listOf(
                expectedPreRoll,              // 432
                2_880 - expectedTrimmedLead,  // 2352
                4_800 - expectedTrimmedLead,  // 4272
                9_600 - expectedTrimmedLead,  // 9072
            ),
            starResult.wordMarkers.map { it.frame },
        )

        val patchedMarkers = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 5),
            WordMarker(frame = 2_400, charStart = 6, charEnd = 11),
            WordMarker(frame = 7_200, charStart = 12, charEnd = 17),
        )
        val patchedResult = ChunkPostProcessor().processShorts(
            samples = samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = patchedMarkers,
        )
        assertEquals(
            listOf(
                960 - expectedTrimmedLead,
                2_400 - expectedTrimmedLead,
                7_200 - expectedTrimmedLead,
            ),
            patchedResult.wordMarkers.map { it.frame },
        )
    }

    @Test
    fun streamingSessionPreservesStereoAlignmentAcrossOddShortChunks() {
        val sr = 24_000
        val frames = 2_400 // 100 ms stereo 16-bit PCM (9,600 bytes)
        val stereoShorts = ShortArray(frames * 2) { idx ->
            val f = idx / 2
            val isLeft = (idx % 2) == 0
            val amp = if (isLeft) 0.30 else 0.04
            (amp * 32_767.0 * sin(2.0 * PI * 350.0 * f / sr)).roundToInt().toShort()
        }
        val fullBytes = ChunkPostProcessor.shortsToBytesLe(stereoShorts)

        val referenceSession = ChunkPostProcessor().createStreamingSession(sr, channelCount = 2)
        val refOut = referenceSession.processIncomingPcm(fullBytes)

        val chunkedSession = ChunkPostProcessor().createStreamingSession(sr, channelCount = 2)
        // Deliberately split at odd-short (2-byte) and odd-byte (1, 3, 5, 6, 7) stereo boundaries
        val sliceSizes = intArrayOf(6, 2, 1, 3, 5, 7, 10, 14, 1, 1, 2)
        val emitted = ArrayList<Byte>(fullBytes.size)
        var offset = 0
        var sliceIdx = 0
        while (offset < fullBytes.size) {
            val len = minOf(sliceSizes[sliceIdx % sliceSizes.size], fullBytes.size - offset)
            val out = chunkedSession.processIncomingPcm(fullBytes.copyOfRange(offset, offset + len))
            for (b in out) emitted += b
            offset += len
            sliceIdx++
        }
        val chunkedOut = emitted.toByteArray()

        assertEquals(refOut.size, chunkedOut.size)
        assertTrue(chunkedOut.isNotEmpty())
        assertEquals(0, chunkedOut.size % 4)
        for (i in refOut.indices) {
            assertEquals("Mismatch at byte $i", refOut[i], chunkedOut[i])
        }

        // Verify L/R channels did not swap (L RMS remains much larger than R RMS)
        val outShorts = ChunkPostProcessor.bytesToShortsLe(chunkedOut)
        var leftSumSq = 0.0
        var rightSumSq = 0.0
        val outFrames = outShorts.size / 2
        for (f in 0 until outFrames) {
            val l = outShorts[f * 2].toDouble() / 32_768.0
            val r = outShorts[f * 2 + 1].toDouble() / 32_768.0
            leftSumSq += l * l
            rightSumSq += r * r
        }
        val leftRms = sqrt(leftSumSq / outFrames.toDouble())
        val rightRms = sqrt(rightSumSq / outFrames.toDouble())
        assertTrue("Expected left RMS ($leftRms) >> right RMS ($rightRms)", leftRms > rightRms * 5.0)
    }

    @Test
    fun streamingSessionHoldsBackAndTrimsTrailingSilenceOnFinishWhilePreservingMidChunkPause() {
        val sr = 24_000
        val leadSilenceFrames = 1_200 // 50 ms
        val active1Frames = 4_800     // 200 ms
        val midPauseFrames = 2_400    // 100 ms mid-chunk pause
        val active2Frames = 4_800     // 200 ms
        val trailSilenceFrames = 16_320 // 680 ms trailing dead air

        val totalFrames = leadSilenceFrames + active1Frames + midPauseFrames + active2Frames + trailSilenceFrames
        val samples = ShortArray(totalFrames)
        for (i in 0 until active1Frames) {
            samples[leadSilenceFrames + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }
        val active2Start = leadSilenceFrames + active1Frames + midPauseFrames
        for (i in 0 until active2Frames) {
            samples[active2Start + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }
        val pcm = ChunkPostProcessor.shortsToBytesLe(samples)

        val session = ChunkPostProcessor().createStreamingSession(sr, channelCount = 1)
        val emitted = ArrayList<Byte>()
        // Feed in 200 ms slices
        val sliceBytes = (sr / 5) * 2
        var offset = 0
        while (offset < pcm.size) {
            val len = minOf(sliceBytes, pcm.size - offset)
            val chunkOut = session.processIncomingPcm(pcm.copyOfRange(offset, offset + len))
            for (b in chunkOut) emitted += b
            offset += len
        }
        // Trailing 680 ms dead air must NOT have been emitted yet!
        val preFinishFrames = emitted.size / 2
        val maxActiveAndMidFrames = (sr * 18 / 1000) + active1Frames + midPauseFrames + active2Frames
        assertTrue(
            "Expected trailing silence to be held back, preFinishFrames=$preFinishFrames max=$maxActiveAndMidFrames",
            preFinishFrames <= maxActiveAndMidFrames,
        )

        val finishBytes = session.finish()
        assertTrue(finishBytes.isNotEmpty())
        val finishShorts = ChunkPostProcessor.bytesToShortsLe(finishBytes)
        // Final sample after 7 ms Hann fade-out must be exact zero
        assertEquals(0.toShort(), finishShorts.last())

        for (b in finishBytes) emitted += b
        val totalOutFrames = emitted.size / 2
        val expectedDecayTail = (sr * 60) / 1000
        // Total output should include pre-roll + active1 + midPause + active2 + ~60ms decay tail (trimmed ~620ms trailing silence!)
        assertTrue(
            "Expected >= 600ms of trailing silence trimmed, trimmedTrailingFrames=${session.trimmedTrailingFrames}",
            session.trimmedTrailingFrames >= (sr * 600) / 1000,
        )
        assertTrue(
            "Expected totalOutFrames ($totalOutFrames) <= maxActiveAndMidFrames + decayTail (${maxActiveAndMidFrames + expectedDecayTail})",
            totalOutFrames <= maxActiveAndMidFrames + expectedDecayTail,
        )
        assertTrue(session.speechDetected)
        assertEquals(leadSilenceFrames, session.firstActiveFrame)
    }

    @Test
    fun primitiveStreamingSessionMatchesOfflineWindowAlignmentAcrossNonAlignedSlicesAndWrapAround() {
        val sr = 24_000
        // 300 ms leading silence (7,200 frames, exceeding preRoll+window so multiple aligned drops occur),
        // 400 ms active tone (9,600 frames), 100 ms trailing silence (2,400 frames)
        val leadFrames = 7_200
        val activeFrames = 9_600
        val trailFrames = 2_400
        val samples = ShortArray(leadFrames + activeFrames + trailFrames)
        for (i in 0 until activeFrames) {
            samples[leadFrames + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }
        val pcm = ChunkPostProcessor.shortsToBytesLe(samples)

        val singleShotSession = ChunkPostProcessor().createStreamingSession(sr, channelCount = 1)
        val singleOut = singleShotSession.processIncomingPcm(pcm) + singleShotSession.finish()

        val smallSliceSession = ChunkPostProcessor().createStreamingSession(sr, channelCount = 1)
        // Deliberately feed non-10ms-aligned slices (120 frames = 5 ms = 240 bytes, and 168 frames = 7 ms = 336 bytes)
        val sliceSizes = intArrayOf(240, 336, 19, 101, 240)
        val chunkedOutList = ArrayList<Byte>(pcm.size)
        var offset = 0
        var idx = 0
        while (offset < pcm.size) {
            val len = minOf(sliceSizes[idx % sliceSizes.size], pcm.size - offset)
            val out = smallSliceSession.processIncomingPcm(pcm.copyOfRange(offset, offset + len))
            for (b in out) chunkedOutList += b
            offset += len
            idx++
        }
        for (b in smallSliceSession.finish()) chunkedOutList += b
        val chunkedOut = chunkedOutList.toByteArray()

        assertEquals(leadFrames, singleShotSession.firstActiveFrame)
        assertEquals(leadFrames, smallSliceSession.firstActiveFrame)
        assertEquals(singleShotSession.trimmedLeadingFrames, smallSliceSession.trimmedLeadingFrames)
        assertEquals(singleShotSession.trimmedTrailingFrames, smallSliceSession.trimmedTrailingFrames)
        assertEquals(singleOut.size, chunkedOut.size)
        for (i in singleOut.indices) {
            assertEquals("Mismatch at byte $i", singleOut[i], chunkedOut[i])
        }
    }

    @Test
    fun softTrailingTrimPreservesQuietUnvoicedConsonantAtMinus52DbfsAnd60msDecayTail() {
        val sr = 24_000
        val vowelFrames = 4_800       // 200 ms voiced vowel at 0.15
        val stopGapFrames = 480       // 20 ms brief stop closure (silence)
        val consonantFrames = 1_200   // 50 ms trailing unvoiced consonant at -52 dBFS RMS
        val deadAirFrames = 7_200     // 300 ms trailing dead air

        val totalFrames = vowelFrames + stopGapFrames + consonantFrames + deadAirFrames
        val samples = ShortArray(totalFrames)
        for (i in 0 until vowelFrames) {
            samples[i] = (0.15 * 32_767.0 * sin(2.0 * PI * 220.0 * i / sr)).roundToInt().toShort()
        }
        // -52 dBFS RMS => peak amplitude = sqrt(2) * 10^(-52/20) ~= 0.00355 (~116 out of 32767)
        val consonantRms = 10.0.pow(-52.0 / 20.0)
        val consonantPeak = sqrt(2.0) * consonantRms
        val consonantStart = vowelFrames + stopGapFrames
        for (i in 0 until consonantFrames) {
            samples[consonantStart + i] =
                (consonantPeak * 32_767.0 * sin(2.0 * PI * 3_200.0 * i / sr)).roundToInt().toShort()
        }

        val processor = ChunkPostProcessor()
        val result = processor.processShorts(samples, sr, channelCount = 1)

        val expectedDecayTail = (sr * 60) / 1000
        val expectedTrimmedTrailing = deadAirFrames - expectedDecayTail
        assertEquals(expectedTrimmedTrailing, result.trimmedTrailingFrames)
        assertEquals(consonantStart + consonantFrames + expectedDecayTail, result.samples.size)

        // Quiet consonant region (well before the 7ms Hann fade-out) must retain non-zero energy
        val consonantSlice = result.samples.sliceArray(consonantStart until (consonantStart + consonantFrames))
        val maxConsonantSample = consonantSlice.maxOf { abs(it.toInt()) }
        assertTrue("Quiet -52 dBFS consonant must not be clipped, max=$maxConsonantSample", maxConsonantSample > 50)
        // Endpoint still fades smoothly to 0 for click-free chunk joins
        assertEquals(0.toShort(), result.samples.last())
    }

    @Test
    fun processShortsCalibratesUnscaledMarkersAndAccountsForLeadingTrimWithoutDoubleScalingRateScaled() {
        val sr = 24_000
        // 40 ms leading silence (960 frames at 2.0x), 1000 ms active tone (24,000 frames at 2.0x)
        val leadFrames = 960
        val activeFrames = 24_000
        val samples = ShortArray(leadFrames + activeFrames)
        for (i in 0 until activeFrames) {
            samples[leadFrames + i] = (0.15 * 32_767.0 * sin(2.0 * PI * 440.0 * i / sr)).roundToInt().toShort()
        }
        val expectedPreRoll = (sr * 18) / 1000 // 432
        val expectedTrimmedLead = leadFrames - expectedPreRoll // 528

        val textLen = 40
        // 1) Unscaled 1.0x markers emitted at 2.0x speed (2x frames)
        val unscaled1xMarkers = listOf(
            WordMarker(frame = 1_920, charStart = 0, charEnd = 5),
            WordMarker(frame = 12_000, charStart = 10, charEnd = 16),
            WordMarker(frame = 36_000, charStart = 30, charEnd = 39),
        )
        val calibrated = ChunkPostProcessor().processShorts(
            samples = samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = unscaled1xMarkers,
            speechRate = 2.0f,
            spokenTextLength = textLen,
        )
        assertTrue(calibrated.calibratedFromUnscaled1x)
        assertEquals(
            listOf(
                960 - expectedTrimmedLead,    // 432
                6_000 - expectedTrimmedLead,  // 5472
                18_000 - expectedTrimmedLead, // 17472
            ),
            calibrated.wordMarkers.map { it.frame },
        )

        // 2) Already rate-scaled markers at 2.0x speed MUST NOT be double-scaled!
        val rateScaledMarkers = listOf(
            WordMarker(frame = 960, charStart = 0, charEnd = 5),
            WordMarker(frame = 6_000, charStart = 10, charEnd = 16),
            WordMarker(frame = 18_000, charStart = 30, charEnd = 39),
        )
        val untouched = ChunkPostProcessor().processShorts(
            samples = samples,
            sampleRateHz = sr,
            channelCount = 1,
            wordMarkers = rateScaledMarkers,
            speechRate = 2.0f,
            spokenTextLength = textLen,
        )
        assertTrue(!untouched.calibratedFromUnscaled1x)
        assertEquals(calibrated.wordMarkers, untouched.wordMarkers)
    }

    @Test
    fun streamingSessionMatchesOfflineForMinus52DbfsTrailingConsonantAnd60msDecayTail() {
        val sr = 24_000
        val vowelFrames = 4_800       // 200 ms voiced vowel at 0.15
        val stopGapFrames = 480       // 20 ms brief stop closure (silence)
        val consonantFrames = 1_200   // 50 ms trailing unvoiced consonant at -52 dBFS RMS
        val deadAirFrames = 7_200     // 300 ms trailing dead air

        val totalFrames = vowelFrames + stopGapFrames + consonantFrames + deadAirFrames
        val samples = ShortArray(totalFrames)
        for (i in 0 until vowelFrames) {
            samples[i] = (0.15 * 32_767.0 * sin(2.0 * PI * 220.0 * i / sr)).roundToInt().toShort()
        }
        val consonantRms = 10.0.pow(-52.0 / 20.0)
        val consonantPeak = sqrt(2.0) * consonantRms
        val consonantStart = vowelFrames + stopGapFrames
        for (i in 0 until consonantFrames) {
            samples[consonantStart + i] =
                (consonantPeak * 32_767.0 * sin(2.0 * PI * 3_200.0 * i / sr)).roundToInt().toShort()
        }

        val offline = ChunkPostProcessor().processShorts(samples, sr, channelCount = 1)

        val pcm = ChunkPostProcessor.shortsToBytesLe(samples)
        val streaming = ChunkPostProcessor().createStreamingSession(sr, channelCount = 1)
        val emitted = ArrayList<Byte>(pcm.size)
        val sliceSizes = intArrayOf(960, 480, 1_920, 333, 627) // mix of 20ms, 10ms, 40ms, and unaligned byte slices
        var offset = 0
        var idx = 0
        while (offset < pcm.size) {
            val len = minOf(sliceSizes[idx % sliceSizes.size], pcm.size - offset)
            val chunkOut = streaming.processIncomingPcm(pcm.copyOfRange(offset, offset + len))
            for (b in chunkOut) emitted += b
            offset += len
            idx++
        }
        for (b in streaming.finish()) emitted += b

        val streamedShorts = ChunkPostProcessor.bytesToShortsLe(emitted.toByteArray())
        val expectedDecayTail = (sr * 60) / 1000
        assertEquals(offline.trimmedLeadingFrames, streaming.trimmedLeadingFrames)
        assertEquals(offline.trimmedTrailingFrames, streaming.trimmedTrailingFrames)
        assertEquals(deadAirFrames - expectedDecayTail, streaming.trimmedTrailingFrames)
        assertEquals(offline.samples.size, streamedShorts.size)
        assertEquals(consonantStart + consonantFrames + expectedDecayTail, streamedShorts.size)

        val consonantSlice = streamedShorts.sliceArray(consonantStart until (consonantStart + consonantFrames))
        val maxConsonantSample = consonantSlice.maxOf { abs(it.toInt()) }
        assertTrue(
            "StreamingSession must preserve -52 dBFS consonant without clipping, max=$maxConsonantSample",
            maxConsonantSample > 50,
        )
        assertEquals(0.toShort(), streamedShorts.last())
    }
}
