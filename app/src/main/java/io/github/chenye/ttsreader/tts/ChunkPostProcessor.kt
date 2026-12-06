package io.github.chenye.ttsreader.tts

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt
import kotlin.math.tanh

data class ProcessedChunkPcm(
    val pcmData: ByteArray,
    val wordMarkers: List<WordMarker>,
    val trimmedLeadingFrames: Int,
    val trimmedTrailingFrames: Int,
    val appliedGain: Double,
    val calibratedFromUnscaled1x: Boolean = false,
    val markerTimebaseClassification: TimebaseClassification = TimebaseClassification.INDETERMINATE,
)

data class ProcessedChunkShorts(
    val samples: ShortArray,
    val wordMarkers: List<WordMarker>,
    val trimmedLeadingFrames: Int,
    val trimmedTrailingFrames: Int,
    val appliedGain: Double,
    val calibratedFromUnscaled1x: Boolean = false,
    val markerTimebaseClassification: TimebaseClassification = TimebaseClassification.INDETERMINATE,
)

class ChunkPostProcessor {

    data class StateSnapshot(
        val prevX: DoubleArray,
        val prevY: DoubleArray,
        val hasPrevGain: Boolean,
        val prevGain: Double,
    )

    private var prevX = DoubleArray(1)
    private var prevY = DoubleArray(1)
    private var hasPrevGain = false
    private var prevGain = 1.0

    @Synchronized
    fun reset() {
        prevX = DoubleArray(1)
        prevY = DoubleArray(1)
        hasPrevGain = false
        prevGain = 1.0
    }

    @Synchronized
    fun snapshotState(): StateSnapshot = StateSnapshot(
        prevX = prevX.copyOf(),
        prevY = prevY.copyOf(),
        hasPrevGain = hasPrevGain,
        prevGain = prevGain,
    )

    @Synchronized
    fun restoreState(snapshot: StateSnapshot) {
        prevX = snapshot.prevX.copyOf()
        prevY = snapshot.prevY.copyOf()
        hasPrevGain = snapshot.hasPrevGain
        prevGain = snapshot.prevGain
    }

    @Synchronized
    fun currentGain(): Double = prevGain

    @Synchronized
    fun process(
        pcmData: ByteArray,
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
        wordMarkers: List<WordMarker> = emptyList(),
        speechRate: Float = 1.0f,
        spokenTextLength: Int = 0,
        fallbackTimebase: MarkerTimebase = MarkerTimebase.RATE_SCALED,
    ): ProcessedChunkPcm {
        if (pcmData.isEmpty() || audioEncoding != WavAudioUtils.ENCODING_PCM_16BIT) {
            return ProcessedChunkPcm(
                pcmData = pcmData,
                wordMarkers = wordMarkers,
                trimmedLeadingFrames = 0,
                trimmedTrailingFrames = 0,
                appliedGain = 1.0,
                calibratedFromUnscaled1x = false,
                markerTimebaseClassification = TimebaseClassification.INDETERMINATE,
            )
        }
        val shorts = bytesToShortsLe(pcmData)
        val result = processShorts(
            samples = shorts,
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            wordMarkers = wordMarkers,
            speechRate = speechRate,
            spokenTextLength = spokenTextLength,
            fallbackTimebase = fallbackTimebase,
        )
        return ProcessedChunkPcm(
            pcmData = shortsToBytesLe(result.samples),
            wordMarkers = result.wordMarkers,
            trimmedLeadingFrames = result.trimmedLeadingFrames,
            trimmedTrailingFrames = result.trimmedTrailingFrames,
            appliedGain = result.appliedGain,
            calibratedFromUnscaled1x = result.calibratedFromUnscaled1x,
            markerTimebaseClassification = result.markerTimebaseClassification,
        )
    }

    @Synchronized
    fun processShorts(
        samples: ShortArray,
        sampleRateHz: Int,
        channelCount: Int,
        wordMarkers: List<WordMarker> = emptyList(),
        speechRate: Float = 1.0f,
        spokenTextLength: Int = 0,
        fallbackTimebase: MarkerTimebase = MarkerTimebase.RATE_SCALED,
    ): ProcessedChunkShorts {
        val sr = sampleRateHz.coerceAtLeast(8_000)
        val ch = channelCount.coerceAtLeast(1)
        val totalFrames = samples.size / ch
        if (totalFrames <= 0) {
            return ProcessedChunkShorts(
                samples = ShortArray(0),
                wordMarkers = emptyList(),
                trimmedLeadingFrames = 0,
                trimmedTrailingFrames = 0,
                appliedGain = 1.0,
                calibratedFromUnscaled1x = false,
                markerTimebaseClassification = TimebaseClassification.INDETERMINATE,
            )
        }

        // 1. Edge dead-air trimming (-54 dBFS RMS over 10 ms frames)
        val analysisWindowFrames = ((sr * EDGE_ANALYSIS_WINDOW_MS) / 1000).coerceAtLeast(1)
        var firstActiveFrame = -1
        var lastActiveFrameExclusive = -1

        var frameStart = 0
        while (frameStart < totalFrames) {
            val frameEnd = minOf(frameStart + analysisWindowFrames, totalFrames)
            val rms = windowRmsNormalized(samples, frameStart, frameEnd, ch)
            if (rms > EDGE_SILENCE_RMS_THRESHOLD) {
                if (firstActiveFrame < 0) firstActiveFrame = frameStart
                lastActiveFrameExclusive = frameEnd
            }
            frameStart = frameEnd
        }

        if (firstActiveFrame < 0) {
            return ProcessedChunkShorts(
                samples = ShortArray(0),
                wordMarkers = emptyList(),
                trimmedLeadingFrames = totalFrames,
                trimmedTrailingFrames = 0,
                appliedGain = if (hasPrevGain) prevGain else 1.0,
            )
        }

        val preRollFrames = (sr * PRE_ROLL_MS) / 1000
        val decayTailFrames = (sr * DECAY_TAIL_MS) / 1000
        val trimStartFrame = (firstActiveFrame - preRollFrames).coerceAtLeast(0)
        val trimEndFrame = (lastActiveFrameExclusive + decayTailFrames).coerceAtMost(totalFrames)
        val trimmedFrames = (trimEndFrame - trimStartFrame).coerceAtLeast(0)
        val trimmedLeading = trimStartFrame
        val trimmedTrailing = totalFrames - trimEndFrame

        if (trimmedFrames <= 0) {
            return ProcessedChunkShorts(
                samples = ShortArray(0),
                wordMarkers = emptyList(),
                trimmedLeadingFrames = totalFrames,
                trimmedTrailingFrames = 0,
                appliedGain = if (hasPrevGain) prevGain else 1.0,
            )
        }

        val calibration = AcousticSpanMarkerCalibrator.calibrateAndDequantize(
            markers = wordMarkers,
            speechRate = speechRate,
            firstActiveFrame = firstActiveFrame,
            lastActiveFrameExclusive = lastActiveFrameExclusive,
            totalRawFrames = totalFrames,
            spokenTextLength = spokenTextLength,
            sampleRateHz = sr,
            fallbackTimebase = fallbackTimebase,
        )
        val shiftedMarkers = calibration.markers.map { marker ->
            marker.copy(frame = (marker.frame - trimmedLeading).coerceAtLeast(0))
        }

        // 2. Continuous stateful DC-blocking HPF: y[n] = x[n] - x[n-1] + 0.995 * y[n-1]
        ensureHpfChannels(ch)
        val hpfSignal = DoubleArray(trimmedFrames * ch)
        for (f in 0 until trimmedFrames) {
            val srcFrameBase = (trimStartFrame + f) * ch
            val dstFrameBase = f * ch
            for (c in 0 until ch) {
                val x = samples[srcFrameBase + c].toDouble() / SHORT_FULL_SCALE
                val y = x - prevX[c] + DC_HPF_POLE * prevY[c]
                prevX[c] = x
                prevY[c] = y
                hpfSignal[dstFrameBase + c] = y
            }
        }

        // 3. Gated active-speech RMS leveling (> -40 dBFS over 10 ms frames)
        var activeEnergySum = 0.0
        var activeSampleCount = 0L
        var wStart = 0
        while (wStart < trimmedFrames) {
            val wEnd = minOf(wStart + analysisWindowFrames, trimmedFrames)
            val sStart = wStart * ch
            val sEnd = wEnd * ch
            val count = sEnd - sStart
            var sumSq = 0.0
            for (k in sStart until sEnd) {
                val v = hpfSignal[k]
                sumSq += v * v
            }
            val windowRms = sqrt(sumSq / count.toDouble())
            if (windowRms > ACTIVE_GATE_RMS_THRESHOLD) {
                activeEnergySum += sumSq
                activeSampleCount += count.toLong()
            }
            wStart = wEnd
        }

        val appliedGain = if (activeSampleCount > 0L) {
            val activeRms = sqrt(activeEnergySum / activeSampleCount.toDouble())
            val rawGain = if (activeRms > 1e-6) {
                (TARGET_ACTIVE_RMS / activeRms).coerceIn(MIN_GAIN, MAX_UPWARD_GAIN)
            } else {
                1.0
            }
            val nextGain = if (!hasPrevGain) {
                rawGain
            } else {
                val smoothed = GAIN_SMOOTH_PREV_WEIGHT * prevGain + GAIN_SMOOTH_NEW_WEIGHT * rawGain
                smoothed.coerceIn(
                    prevGain * MAX_GAIN_STEP_DOWN_RATIO,
                    prevGain * MAX_GAIN_STEP_UP_RATIO,
                ).coerceIn(MIN_GAIN, MAX_UPWARD_GAIN)
            }
            hasPrevGain = true
            prevGain = nextGain
            nextGain
        } else {
            if (hasPrevGain) prevGain else 1.0
        }

        // 4. Gain + smooth tanh soft-clip ceiling above 0.80 (-1 dBTP)
        for (i in hpfSignal.indices) {
            hpfSignal[i] = softClip(hpfSignal[i] * appliedGain)
        }

        // 5. 7 ms Hann (raised-cosine) fade-in & fade-out at trimmed chunk edges
        val desiredFadeFrames = ((sr * HANN_FADE_MS) / 1000).coerceAtLeast(1)
        val effectiveFade = minOf(desiredFadeFrames, trimmedFrames / 2)
        if (effectiveFade > 0) {
            for (f in 0 until effectiveFade) {
                val weight = 0.5 * (1.0 - cos(PI * f.toDouble() / effectiveFade.toDouble()))
                val inBase = f * ch
                val outBase = (trimmedFrames - 1 - f) * ch
                for (c in 0 until ch) {
                    hpfSignal[inBase + c] *= weight
                    hpfSignal[outBase + c] *= weight
                }
            }
        } else if (trimmedFrames == 1) {
            for (c in 0 until ch) {
                hpfSignal[c] = 0.0
            }
        }

        val outShorts = ShortArray(trimmedFrames * ch)
        for (i in outShorts.indices) {
            outShorts[i] = (hpfSignal[i] * 32_767.0)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

        return ProcessedChunkShorts(
            samples = outShorts,
            wordMarkers = shiftedMarkers,
            trimmedLeadingFrames = trimmedLeading,
            trimmedTrailingFrames = trimmedTrailing,
            appliedGain = appliedGain,
            calibratedFromUnscaled1x = calibration.timebase == MarkerTimebase.UNSCALED_1X,
            markerTimebaseClassification = calibration.classification,
        )
    }

    fun createStreamingSession(
        sampleRateHz: Int,
        channelCount: Int,
    ): StreamingSession {
        val snapshot = snapshotState()
        return StreamingSession(
            sampleRateHz = sampleRateHz.coerceAtLeast(8_000),
            channelCount = channelCount.coerceAtLeast(1),
            initialGain = if (snapshot.hasPrevGain) snapshot.prevGain else 1.0,
            initialPrevX = snapshot.prevX,
            initialPrevY = snapshot.prevY,
        )
    }

    class StreamingSession internal constructor(
        private val sampleRateHz: Int,
        private val channelCount: Int,
        private val initialGain: Double,
        initialPrevX: DoubleArray,
        initialPrevY: DoubleArray,
    ) {
        private val analysisWindowFrames = ((sampleRateHz * EDGE_ANALYSIS_WINDOW_MS) / 1000).coerceAtLeast(1)
        private val preRollFrames = (sampleRateHz * PRE_ROLL_MS) / 1000
        private val decayTailFrames = (sampleRateHz * DECAY_TAIL_MS) / 1000
        private val fadeFrames = ((sampleRateHz * HANN_FADE_MS) / 1000).coerceAtLeast(1)

        private val hpfPrevX = DoubleArray(channelCount) { i -> initialPrevX.getOrElse(i) { 0.0 } }
        private val hpfPrevY = DoubleArray(channelCount) { i -> initialPrevY.getOrElse(i) { 0.0 } }

        private var emittedFadeFrames = 0
        private val pendingBuffer = ShortRingBuffer(maxOf(4096, (sampleRateHz * channelCount) / 4))
        private var droppedLeadingFrames = 0
        private var analyzedFramesInPending = 0
        private var lastActiveFrameInPending = 0

        private val bytesPerFrame = channelCount * 2
        private var carryBytes = ByteArray(bytesPerFrame)
        private var carryLen = 0

        @Volatile
        var speechDetected: Boolean = false
            private set

        @Volatile
        var firstActiveFrame: Int = 0
            private set

        @Volatile
        var trimmedLeadingFrames: Int = 0
            private set

        @Volatile
        var trimmedTrailingFrames: Int = 0
            private set

        fun processIncomingPcm(pcmChunk: ByteArray): ByteArray {
            if (pcmChunk.isEmpty()) return ByteArray(0)
            val combined = if (carryLen > 0) {
                ByteArray(carryLen + pcmChunk.size).apply {
                    System.arraycopy(carryBytes, 0, this, 0, carryLen)
                    System.arraycopy(pcmChunk, 0, this, carryLen, pcmChunk.size)
                    carryLen = 0
                }
            } else {
                pcmChunk
            }
            val usableBytes = (combined.size / bytesPerFrame) * bytesPerFrame
            val leftover = combined.size - usableBytes
            if (leftover > 0) {
                System.arraycopy(combined, usableBytes, carryBytes, 0, leftover)
                carryLen = leftover
            }
            if (usableBytes == 0) return ByteArray(0)

            val incomingFrames = usableBytes / bytesPerFrame
            if (incomingFrames <= 0) return ByteArray(0)

            pendingBuffer.appendBytesLe(combined, usableBytes)

            if (!speechDetected) {
                val pendingFrames = pendingBuffer.size / channelCount
                var checkFrame = 0
                var firstActiveOffset = -1
                while (checkFrame + analysisWindowFrames <= pendingFrames) {
                    val endFrame = checkFrame + analysisWindowFrames
                    if (pendingWindowRms(checkFrame, endFrame) > EDGE_SILENCE_RMS_THRESHOLD) {
                        firstActiveOffset = checkFrame
                        break
                    }
                    checkFrame = endFrame
                }

                if (firstActiveOffset < 0) {
                    val maxKeepFrames = preRollFrames + analysisWindowFrames
                    if (pendingFrames > maxKeepFrames) {
                        val rawDropFrames = pendingFrames - maxKeepFrames
                        val dropFrames = (rawDropFrames / analysisWindowFrames) * analysisWindowFrames
                        if (dropFrames > 0) {
                            pendingBuffer.consumeFront(dropFrames * channelCount)
                            droppedLeadingFrames += dropFrames
                            trimmedLeadingFrames = droppedLeadingFrames
                        }
                    }
                    return ByteArray(0)
                }

                firstActiveFrame = droppedLeadingFrames + firstActiveOffset
                val keepFromFrame = (firstActiveOffset - preRollFrames).coerceAtLeast(0)
                trimmedLeadingFrames = droppedLeadingFrames + keepFromFrame
                if (keepFromFrame > 0) {
                    pendingBuffer.consumeFront(keepFromFrame * channelCount)
                }
                val shiftedOnsetEnd = (firstActiveOffset - keepFromFrame) + analysisWindowFrames
                analyzedFramesInPending = shiftedOnsetEnd
                lastActiveFrameInPending = shiftedOnsetEnd
                speechDetected = true
            }

            val pendingFrames = pendingBuffer.size / channelCount
            while (analyzedFramesInPending + analysisWindowFrames <= pendingFrames) {
                val endFrame = analyzedFramesInPending + analysisWindowFrames
                if (pendingWindowRms(analyzedFramesInPending, endFrame) > EDGE_SILENCE_RMS_THRESHOLD) {
                    lastActiveFrameInPending = endFrame
                }
                analyzedFramesInPending = endFrame
            }

            val safeEmitFrames = (lastActiveFrameInPending - fadeFrames).coerceAtLeast(0)
            if (safeEmitFrames <= 0) return ByteArray(0)

            val emitSamples = safeEmitFrames * channelCount
            val emitShorts = pendingBuffer.copyFront(emitSamples)
            pendingBuffer.consumeFront(emitSamples)
            analyzedFramesInPending = (analyzedFramesInPending - safeEmitFrames).coerceAtLeast(0)
            lastActiveFrameInPending = (lastActiveFrameInPending - safeEmitFrames).coerceAtLeast(0)
            return shortsToBytesLe(applyDsp(emitShorts, safeEmitFrames, applyFadeOut = false))
        }

        fun finish(): ByteArray {
            carryLen = 0
            if (!speechDetected) {
                val droppedAll = pendingBuffer.size / channelCount
                trimmedLeadingFrames += droppedAll
                pendingBuffer.clear()
                return ByteArray(0)
            }
            val pendingFrames = pendingBuffer.size / channelCount
            if (pendingFrames <= 0) {
                pendingBuffer.clear()
                return ByteArray(0)
            }
            if (analyzedFramesInPending < pendingFrames) {
                if (pendingWindowRms(analyzedFramesInPending, pendingFrames) > EDGE_SILENCE_RMS_THRESHOLD) {
                    lastActiveFrameInPending = pendingFrames
                }
                analyzedFramesInPending = pendingFrames
            }
            val keepFrames = minOf(lastActiveFrameInPending + decayTailFrames, pendingFrames).coerceAtLeast(0)
            trimmedTrailingFrames += (pendingFrames - keepFrames).coerceAtLeast(0)
            if (keepFrames <= 0) {
                pendingBuffer.clear()
                return ByteArray(0)
            }
            val outShorts = pendingBuffer.copyFront(keepFrames * channelCount)
            pendingBuffer.clear()
            analyzedFramesInPending = 0
            lastActiveFrameInPending = 0
            return shortsToBytesLe(applyDsp(outShorts, keepFrames, applyFadeOut = true))
        }

        private fun pendingWindowRms(startFrame: Int, endFrame: Int): Double {
            val sStart = startFrame * channelCount
            val sEnd = minOf(endFrame * channelCount, pendingBuffer.size)
            val count = sEnd - sStart
            if (count <= 0) return 0.0
            var sumSq = 0.0
            for (i in sStart until sEnd) {
                val v = pendingBuffer[i].toDouble() / SHORT_FULL_SCALE
                sumSq += v * v
            }
            return sqrt(sumSq / count.toDouble())
        }

        private class ShortRingBuffer(initialCapacity: Int) {
            private var data = ShortArray(initialCapacity.coerceAtLeast(256))
            private var head = 0
            var size: Int = 0
                private set

            fun appendBytesLe(bytes: ByteArray, usableBytes: Int) {
                val addSamples = usableBytes / 2
                if (addSamples <= 0) return
                ensureCapacity(size + addSamples)
                val cap = data.size
                var writeIdx = head + size
                if (writeIdx >= cap) writeIdx -= cap
                var b = 0
                while (b < usableBytes) {
                    val lo = bytes[b].toInt() and 0xFF
                    val hi = bytes[b + 1].toInt() shl 8
                    data[writeIdx] = (lo or hi).toShort()
                    writeIdx++
                    if (writeIdx == cap) writeIdx = 0
                    b += 2
                }
                size += addSamples
            }

            operator fun get(index: Int): Short {
                val idx = head + index
                val cap = data.size
                return data[if (idx >= cap) idx - cap else idx]
            }

            fun consumeFront(sampleCount: Int) {
                val n = minOf(sampleCount, size)
                if (n <= 0) return
                if (n == size) {
                    head = 0
                    size = 0
                    return
                }
                val newHead = head + n
                val cap = data.size
                head = if (newHead >= cap) newHead - cap else newHead
                size -= n
            }

            fun copyFront(sampleCount: Int): ShortArray {
                val n = minOf(sampleCount, size).coerceAtLeast(0)
                val out = ShortArray(n)
                if (n == 0) return out
                val cap = data.size
                val firstPart = minOf(n, cap - head)
                System.arraycopy(data, head, out, 0, firstPart)
                val secondPart = n - firstPart
                if (secondPart > 0) {
                    System.arraycopy(data, 0, out, firstPart, secondPart)
                }
                return out
            }

            fun clear() {
                head = 0
                size = 0
            }

            private fun ensureCapacity(needed: Int) {
                if (needed <= data.size) return
                val newCap = maxOf(data.size * 2, needed)
                val newData = ShortArray(newCap)
                if (size > 0) {
                    val cap = data.size
                    val firstPart = minOf(size, cap - head)
                    System.arraycopy(data, head, newData, 0, firstPart)
                    val secondPart = size - firstPart
                    if (secondPart > 0) {
                        System.arraycopy(data, 0, newData, firstPart, secondPart)
                    }
                }
                data = newData
                head = 0
            }
        }

        private fun applyDsp(input: ShortArray, frames: Int, applyFadeOut: Boolean): ShortArray {
            val out = ShortArray(frames * channelCount)
            val effectiveFadeOut = if (applyFadeOut) minOf(fadeFrames, frames) else 0
            for (f in 0 until frames) {
                val fadeInWeight = if (emittedFadeFrames < fadeFrames) {
                    val w = 0.5 * (1.0 - cos(PI * emittedFadeFrames.toDouble() / fadeFrames.toDouble()))
                    emittedFadeFrames++
                    w
                } else {
                    1.0
                }
                val fadeOutWeight = if (applyFadeOut) {
                    if (frames == 1 && emittedFadeFrames <= 1) {
                        0.0
                    } else {
                        val distFromEnd = frames - 1 - f
                        if (distFromEnd < effectiveFadeOut && effectiveFadeOut > 0) {
                            0.5 * (1.0 - cos(PI * distFromEnd.toDouble() / effectiveFadeOut.toDouble()))
                        } else {
                            1.0
                        }
                    }
                } else {
                    1.0
                }
                val weight = fadeInWeight * fadeOutWeight
                val base = f * channelCount
                for (c in 0 until channelCount) {
                    val x = input[base + c].toDouble() / SHORT_FULL_SCALE
                    val y = x - hpfPrevX[c] + DC_HPF_POLE * hpfPrevY[c]
                    hpfPrevX[c] = x
                    hpfPrevY[c] = y
                    val processed = softClip(y * initialGain) * weight
                    out[base + c] = (processed * 32_767.0)
                        .roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }
            }
            return out
        }
    }

    private fun ensureHpfChannels(channels: Int) {
        if (prevX.size != channels) {
            prevX = prevX.copyOf(channels)
            prevY = prevY.copyOf(channels)
        }
    }

    private fun windowRmsNormalized(
        samples: ShortArray,
        startFrame: Int,
        endFrame: Int,
        channelCount: Int,
    ): Double {
        val sStart = startFrame * channelCount
        val sEnd = minOf(endFrame * channelCount, samples.size)
        val count = sEnd - sStart
        if (count <= 0) return 0.0
        var sumSq = 0.0
        for (i in sStart until sEnd) {
            val v = samples[i].toDouble() / SHORT_FULL_SCALE
            sumSq += v * v
        }
        return sqrt(sumSq / count.toDouble())
    }

    companion object {
        private const val SHORT_FULL_SCALE = 32_768.0
        private const val EDGE_ANALYSIS_WINDOW_MS = 10
        private const val PRE_ROLL_MS = 18
        private const val DECAY_TAIL_MS = 60
        private const val HANN_FADE_MS = 7
        private const val DC_HPF_POLE = 0.995
        private const val TARGET_ACTIVE_RMS = 0.11
        private const val SOFT_CLIP_THRESHOLD = 0.80
        private const val GAIN_SMOOTH_PREV_WEIGHT = 0.7
        private const val GAIN_SMOOTH_NEW_WEIGHT = 0.3
        private const val MIN_GAIN = 0.1

        val EDGE_SILENCE_RMS_THRESHOLD: Double = 10.0.pow(-54.0 / 20.0)
        val ACTIVE_GATE_RMS_THRESHOLD: Double = 10.0.pow(-40.0 / 20.0)
        val MAX_UPWARD_GAIN: Double = 10.0.pow(9.0 / 20.0)
        val MAX_GAIN_STEP_UP_RATIO: Double = 10.0.pow(2.5 / 20.0)
        val MAX_GAIN_STEP_DOWN_RATIO: Double = 10.0.pow(-2.5 / 20.0)

        const val PAUSE_INTRA_PARAGRAPH_MS = 300L
        const val PAUSE_PARAGRAPH_BREAK_MS = 625L
        const val PAUSE_AFTER_HEADING_MS = 800L
        const val PAUSE_BEFORE_HEADING_MS = 700L

        fun softClip(value: Double): Double {
            val mag = abs(value)
            if (mag <= SOFT_CLIP_THRESHOLD) return value
            val headroom = 1.0 - SOFT_CLIP_THRESHOLD
            val compressed = SOFT_CLIP_THRESHOLD + headroom * tanh((mag - SOFT_CLIP_THRESHOLD) / headroom)
            return if (value < 0.0) -compressed else compressed
        }

        fun isQuantized200msGrid(
            markers: List<WordMarker>,
            sampleRateHz: Int,
        ): Boolean {
            if (markers.size < 2 || sampleRateHz <= 0) return false
            val step = sampleRateHz / 5
            if (step <= 4) return false

            val sorted = markers.sortedBy { it.frame }
            if (sorted.first().frame < sampleRateHz / 6) return false

            var quantizedCount = 0
            for (marker in sorted) {
                if (marker.frame >= 0) {
                    val rem = marker.frame % step
                    val dist = minOf(rem, step - rem)
                    if (dist <= 2) {
                        quantizedCount++
                    }
                }
            }
            return quantizedCount * 5 >= sorted.size * 4
        }

        fun dequantizeQuantizedMarkers(
            markers: List<WordMarker>,
            firstActiveFrame: Int,
            sampleRateHz: Int,
        ): List<WordMarker> {
            if (!isQuantized200msGrid(markers, sampleRateHz)) return markers
            val step = sampleRateHz / 5
            val sorted = markers.sortedBy { it.frame }

            val anchorStart = firstActiveFrame.coerceAtLeast(0)
            val result = ArrayList<WordMarker>(sorted.size)
            var idx = 0
            var prevAssignedFrame = anchorStart
            var isFirstBucket = true

            while (idx < sorted.size) {
                val first = sorted[idx]
                val rem = if (first.frame >= 0) first.frame % step else -1
                val isGrid = rem >= 0 && minOf(rem, step - rem) <= 2

                if (!isGrid) {
                    val frame = maxOf(first.frame, prevAssignedFrame)
                    result += first.copy(frame = frame)
                    prevAssignedFrame = frame
                    idx++
                    continue
                }

                val bucketK = (first.frame + step / 2) / step
                val bucketEndRaw = bucketK * step
                var endIdx = idx + 1
                while (endIdx < sorted.size) {
                    val next = sorted[endIdx]
                    val nextRem = if (next.frame >= 0) next.frame % step else -1
                    val nextIsGrid = nextRem >= 0 && minOf(nextRem, step - nextRem) <= 2
                    if (!nextIsGrid) break
                    val nextK = (next.frame + step / 2) / step
                    if (nextK != bucketK) break
                    endIdx++
                }

                val bucketStart = if (isFirstBucket) {
                    anchorStart
                } else {
                    maxOf(bucketEndRaw - step, prevAssignedFrame)
                }
                val bucketEnd = maxOf(bucketStart, bucketEndRaw)
                val span = (bucketEnd - bucketStart).coerceAtLeast(0)

                var totalWeight = 0L
                for (i in idx until endIdx) {
                    val m = sorted[i]
                    totalWeight += (m.charEnd - m.charStart).coerceAtLeast(1).toLong()
                }
                val safeTotalWeight = totalWeight.coerceAtLeast(1L)

                var cumWeight = 0L
                for (i in idx until endIdx) {
                    val m = sorted[i]
                    val rawFrame = bucketStart + ((cumWeight * span.toLong()) / safeTotalWeight).toInt()
                    val assignedFrame = maxOf(rawFrame, prevAssignedFrame)
                    result += m.copy(frame = assignedFrame)
                    prevAssignedFrame = assignedFrame
                    cumWeight += (m.charEnd - m.charStart).coerceAtLeast(1).toLong()
                }

                isFirstBucket = false
                idx = endIdx
            }

            return result
        }

        fun computeSyntacticPauseMs(
            prevIsHeading: Boolean,
            prevBlockIndex: Int,
            nextIsHeading: Boolean,
            nextBlockIndex: Int,
            speechRate: Float,
        ): Long {
            val baseMs = when {
                prevIsHeading -> PAUSE_AFTER_HEADING_MS
                nextIsHeading -> PAUSE_BEFORE_HEADING_MS
                prevBlockIndex != nextBlockIndex -> PAUSE_PARAGRAPH_BREAK_MS
                else -> PAUSE_INTRA_PARAGRAPH_MS
            }
            val scale = (1.0 / sqrt(speechRate.toDouble().coerceAtLeast(0.1))).coerceIn(0.6, 1.2)
            return (baseMs * scale).roundToLong()
        }

        fun generateSilencePcm(
            durationMs: Long,
            sampleRateHz: Int,
            audioEncoding: Int,
            channelCount: Int,
        ): ByteArray {
            val byteCount = WavAudioUtils.durationMsToAlignedBytes(
                durationMs = durationMs,
                sampleRateHz = sampleRateHz,
                audioEncoding = audioEncoding,
                channelCount = channelCount,
            )
            if (byteCount <= 0) return ByteArray(0)
            return if (audioEncoding == WavAudioUtils.ENCODING_PCM_8BIT) {
                ByteArray(byteCount) { 0x80.toByte() }
            } else {
                ByteArray(byteCount)
            }
        }

        fun bytesToShortsLe(bytes: ByteArray, length: Int = bytes.size): ShortArray {
            val usable = (minOf(length, bytes.size) / 2) * 2
            val shorts = ShortArray(usable / 2)
            var i = 0
            var s = 0
            while (i < usable) {
                val lo = bytes[i].toInt() and 0xFF
                val hi = bytes[i + 1].toInt() shl 8
                shorts[s] = (lo or hi).toShort()
                i += 2
                s++
            }
            return shorts
        }

        fun shortsToBytesLe(shorts: ShortArray): ByteArray {
            val out = ByteArray(shorts.size * 2)
            var i = 0
            for (s in shorts) {
                val v = s.toInt()
                out[i] = (v and 0xFF).toByte()
                out[i + 1] = ((v ushr 8) and 0xFF).toByte()
                i += 2
            }
            return out
        }
    }
}
