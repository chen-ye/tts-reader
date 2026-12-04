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
)

data class ProcessedChunkShorts(
    val samples: ShortArray,
    val wordMarkers: List<WordMarker>,
    val trimmedLeadingFrames: Int,
    val trimmedTrailingFrames: Int,
    val appliedGain: Double,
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
    ): ProcessedChunkPcm {
        if (pcmData.isEmpty() || audioEncoding != WavAudioUtils.ENCODING_PCM_16BIT) {
            return ProcessedChunkPcm(
                pcmData = pcmData,
                wordMarkers = wordMarkers,
                trimmedLeadingFrames = 0,
                trimmedTrailingFrames = 0,
                appliedGain = 1.0,
            )
        }
        val shorts = bytesToShortsLe(pcmData)
        val result = processShorts(
            samples = shorts,
            sampleRateHz = sampleRateHz,
            channelCount = channelCount,
            wordMarkers = wordMarkers,
        )
        return ProcessedChunkPcm(
            pcmData = shortsToBytesLe(result.samples),
            wordMarkers = result.wordMarkers,
            trimmedLeadingFrames = result.trimmedLeadingFrames,
            trimmedTrailingFrames = result.trimmedTrailingFrames,
            appliedGain = result.appliedGain,
        )
    }

    @Synchronized
    fun processShorts(
        samples: ShortArray,
        sampleRateHz: Int,
        channelCount: Int,
        wordMarkers: List<WordMarker> = emptyList(),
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
            )
        }

        // 1. Edge dead-air trimming (-48 dBFS RMS over 10 ms frames)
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

        val dequantizedMarkers = dequantizeQuantizedMarkers(
            markers = wordMarkers,
            firstActiveFrame = firstActiveFrame,
            sampleRateHz = sr,
        )
        val shiftedMarkers = dequantizedMarkers.map { marker ->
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
        private val fadeInFrames = ((sampleRateHz * HANN_FADE_MS) / 1000).coerceAtLeast(1)

        private val hpfPrevX = DoubleArray(channelCount) { i -> initialPrevX.getOrElse(i) { 0.0 } }
        private val hpfPrevY = DoubleArray(channelCount) { i -> initialPrevY.getOrElse(i) { 0.0 } }

        private var speechDetected = false
        private var emittedFadeFrames = 0
        private val pendingLeadingShorts = ArrayList<Short>()
        private val bytesPerFrame = channelCount * 2
        private var carryBytes = ByteArray(bytesPerFrame)
        private var carryLen = 0

        @Volatile
        var trimmedLeadingFrames: Int = 0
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

            val incomingShorts = bytesToShortsLe(combined, usableBytes)
            val incomingFrames = incomingShorts.size / channelCount
            if (incomingFrames <= 0) return ByteArray(0)

            if (speechDetected) {
                return shortsToBytesLe(applyDspAndFadeIn(incomingShorts, incomingFrames))
            }

            for (s in incomingShorts) {
                pendingLeadingShorts += s
            }

            val pendingFrames = pendingLeadingShorts.size / channelCount
            var checkFrame = 0
            var firstActiveOffset = -1
            while (checkFrame + analysisWindowFrames <= pendingFrames) {
                val endFrame = checkFrame + analysisWindowFrames
                var sumSq = 0.0
                val sStart = checkFrame * channelCount
                val sEnd = endFrame * channelCount
                for (i in sStart until sEnd) {
                    val v = pendingLeadingShorts[i].toDouble() / SHORT_FULL_SCALE
                    sumSq += v * v
                }
                val rms = sqrt(sumSq / (sEnd - sStart).toDouble())
                if (rms > EDGE_SILENCE_RMS_THRESHOLD) {
                    firstActiveOffset = checkFrame
                    break
                }
                checkFrame = endFrame
            }

            if (firstActiveOffset < 0) {
                // Retain up to preRollFrames + 1 analysis window while waiting for onset
                val maxKeepFrames = preRollFrames + analysisWindowFrames
                if (pendingFrames > maxKeepFrames) {
                    val dropFrames = pendingFrames - maxKeepFrames
                    val dropSamples = dropFrames * channelCount
                    pendingLeadingShorts.subList(0, dropSamples).clear()
                    trimmedLeadingFrames += dropFrames
                }
                return ByteArray(0)
            }

            speechDetected = true
            val keepFromFrame = (firstActiveOffset - preRollFrames).coerceAtLeast(0)
            trimmedLeadingFrames += keepFromFrame
            val startSample = keepFromFrame * channelCount
            val emitCount = pendingLeadingShorts.size - startSample
            val emitShorts = ShortArray(emitCount) { idx -> pendingLeadingShorts[startSample + idx] }
            pendingLeadingShorts.clear()
            return shortsToBytesLe(applyDspAndFadeIn(emitShorts, emitShorts.size / channelCount))
        }

        private fun applyDspAndFadeIn(input: ShortArray, frames: Int): ShortArray {
            val out = ShortArray(frames * channelCount)
            for (f in 0 until frames) {
                val fadeWeight = if (emittedFadeFrames < fadeInFrames) {
                    val w = 0.5 * (1.0 - cos(PI * emittedFadeFrames.toDouble() / fadeInFrames.toDouble()))
                    emittedFadeFrames++
                    w
                } else {
                    1.0
                }
                val base = f * channelCount
                for (c in 0 until channelCount) {
                    val x = input[base + c].toDouble() / SHORT_FULL_SCALE
                    val y = x - hpfPrevX[c] + DC_HPF_POLE * hpfPrevY[c]
                    hpfPrevX[c] = x
                    hpfPrevY[c] = y
                    val processed = softClip(y * initialGain) * fadeWeight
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
        private const val DECAY_TAIL_MS = 25
        private const val HANN_FADE_MS = 7
        private const val DC_HPF_POLE = 0.995
        private const val TARGET_ACTIVE_RMS = 0.11
        private const val SOFT_CLIP_THRESHOLD = 0.80
        private const val GAIN_SMOOTH_PREV_WEIGHT = 0.7
        private const val GAIN_SMOOTH_NEW_WEIGHT = 0.3
        private const val MIN_GAIN = 0.1

        val EDGE_SILENCE_RMS_THRESHOLD: Double = 10.0.pow(-48.0 / 20.0)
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

        fun dequantizeQuantizedMarkers(
            markers: List<WordMarker>,
            firstActiveFrame: Int,
            sampleRateHz: Int,
        ): List<WordMarker> {
            if (markers.size < 2 || sampleRateHz <= 0) return markers
            val step = sampleRateHz / 5
            if (step <= 4) return markers

            val sorted = markers.sortedBy { it.frame }
            if (sorted.first().frame < sampleRateHz / 6) return markers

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
            if (quantizedCount * 5 < sorted.size * 4) return markers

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
