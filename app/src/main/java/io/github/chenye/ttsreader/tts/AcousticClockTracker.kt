package io.github.chenye.ttsreader.tts

import kotlin.math.abs
import kotlin.math.roundToInt

object AudioDeviceLatency {
    // Matches android.media.AudioDeviceInfo constants without requiring Android runtime in unit tests.
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_HEARING_AID = 23
    const val TYPE_BLE_HEADSET = 26
    const val TYPE_BLE_SPEAKER = 27
    const val TYPE_BLE_BROADCAST = 30

    const val DEFAULT_BLUETOOTH_LATENCY_MS = 180L
    const val DEFAULT_LOCAL_LATENCY_MS = 35L

    fun isBluetoothType(deviceType: Int): Boolean = when (deviceType) {
        TYPE_BLUETOOTH_SCO,
        TYPE_BLUETOOTH_A2DP,
        TYPE_HEARING_AID,
        TYPE_BLE_HEADSET,
        TYPE_BLE_SPEAKER,
        TYPE_BLE_BROADCAST -> true
        else -> false
    }

    fun defaultLatencyMs(deviceType: Int): Long =
        if (isBluetoothType(deviceType)) DEFAULT_BLUETOOTH_LATENCY_MS else DEFAULT_LOCAL_LATENCY_MS
}

class AcousticClockTracker(
    private val emaAlpha: Double = DEFAULT_EMA_ALPHA,
    private val timestampStaleNs: Long = TIMESTAMP_STALE_NS,
) {
    private val lock = Any()
    private var sampleRateHz: Int = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
    private var lastAcousticFrame: Long = 0L
    private var hasLockedLatency: Boolean = false
    private var smoothedLatencyFrames: Double = 0.0
    private var resetAtNanoTime: Long = 0L
    private val lastMeasuredLatencyMsByDeviceType = HashMap<Int, Long>()

    fun configure(sampleRateHz: Int) {
        synchronized(lock) {
            this.sampleRateHz = sampleRateHz.coerceAtLeast(8_000)
        }
    }

    fun resetForSeekOrFlush(baseFrame: Long = 0L, nowNs: Long = 0L) {
        synchronized(lock) {
            lastAcousticFrame = baseFrame.coerceAtLeast(0L)
            hasLockedLatency = false
            smoothedLatencyFrames = 0.0
            resetAtNanoTime = nowNs
        }
    }

    fun currentAcousticFrame(): Long = synchronized(lock) { lastAcousticFrame }

    fun hasLockedTimestampLatency(): Boolean = synchronized(lock) { hasLockedLatency }

    fun currentLatencyMs(deviceType: Int): Long = synchronized(lock) {
        if (hasLockedLatency) {
            ((smoothedLatencyFrames * 1_000.0) / sampleRateHz.toDouble()).toLong().coerceAtLeast(0L)
        } else {
            lastMeasuredLatencyMsByDeviceType[deviceType] ?: AudioDeviceLatency.defaultLatencyMs(deviceType)
        }
    }

    fun update(
        rawPlaybackHead: Long,
        totalWrittenFrames: Long,
        deviceType: Int,
        hasTimestamp: Boolean,
        timestampFramePosition: Long,
        timestampNanoTime: Long,
        nowNs: Long,
    ): Long = synchronized(lock) {
        val sr = sampleRateHz.coerceAtLeast(8_000)
        val safeWritten = totalWrittenFrames.coerceAtLeast(0L)
        val safeRawHead = rawPlaybackHead.coerceIn(0L, safeWritten)

        val jitterToleranceFrames = (TIMESTAMP_JITTER_TOLERANCE_MS * sr.toLong()) / 1_000L
        val ageNs = nowNs - timestampNanoTime
        val timestampFresh = hasTimestamp &&
            timestampNanoTime > 0L &&
            timestampNanoTime >= resetAtNanoTime &&
            timestampFramePosition >= 0L &&
            timestampFramePosition <= safeRawHead + jitterToleranceFrames &&
            (timestampFramePosition > 0L || safeRawHead > 0L) &&
            ageNs in 0L until timestampStaleNs

        var candidateAcoustic: Long? = null
        if (timestampFresh) {
            val extrapolatedFrames = (ageNs * sr.toLong()) / 1_000_000_000L
            val extrapolatedAcoustic = (timestampFramePosition + extrapolatedFrames)
                .coerceIn(0L, safeRawHead)
            val measuredLatency = (safeRawHead - extrapolatedAcoustic).coerceAtLeast(0L)
            val maxPlausibleLatencyFrames = (MAX_PLAUSIBLE_LATENCY_MS * sr.toLong()) / 1_000L
            if (measuredLatency <= maxPlausibleLatencyFrames) {
                smoothedLatencyFrames = if (!hasLockedLatency) {
                    measuredLatency.toDouble()
                } else {
                    (1.0 - emaAlpha) * smoothedLatencyFrames + emaAlpha * measuredLatency.toDouble()
                }
                hasLockedLatency = true
                lastMeasuredLatencyMsByDeviceType[deviceType] =
                    ((smoothedLatencyFrames * 1_000.0) / sr.toDouble()).toLong().coerceAtLeast(0L)
                candidateAcoustic = extrapolatedAcoustic
            }
        }

        if (candidateAcoustic == null) {
            val latencyFrames = if (hasLockedLatency) {
                smoothedLatencyFrames.toLong().coerceAtLeast(0L)
            } else {
                val initMs = lastMeasuredLatencyMsByDeviceType[deviceType]
                    ?: AudioDeviceLatency.defaultLatencyMs(deviceType)
                (initMs * sr.toLong()) / 1_000L
            }
            candidateAcoustic = (safeRawHead - latencyFrames).coerceAtLeast(0L)
        }

        val clamped = candidateAcoustic.coerceIn(lastAcousticFrame.coerceAtMost(safeWritten), safeWritten)
        lastAcousticFrame = clamped
        clamped
    }

    companion object {
        const val DEFAULT_EMA_ALPHA = 0.25
        const val TIMESTAMP_STALE_NS = 500_000_000L
        const val TIMESTAMP_JITTER_TOLERANCE_MS = 25L
        const val MAX_PLAUSIBLE_LATENCY_MS = 2_000L
    }
}

enum class RangeStartOrder {
    STANDARD,
    AOSP_SWAPPED,
}

class RangeStartOrderDetector(
    private val textLength: Int,
    private val spokenText: String? = null,
) {
    private data class PendingRawRange(
        val start: Int,
        val end: Int,
        val frame: Int,
    )

    private val lock = Any()
    private var detectedOrder: RangeStartOrder? = null
    private val pendingCalls = mutableListOf<PendingRawRange>()
    private val resolvedMarkers = mutableListOf<WordMarker>()

    fun currentOrder(): RangeStartOrder? = synchronized(lock) { detectedOrder }

    fun onRangeStart(start: Int, end: Int, frame: Int): List<WordMarker> = synchronized(lock) {
        if (textLength <= 0) return emptyList()
        val standardValid = start in 0 until end && end <= textLength && frame >= 0
        val swappedValid = end in 0 until frame && frame <= textLength && start >= 0

        if (!standardValid && !swappedValid) return emptyList()

        val locked = detectedOrder
        if (locked != null) {
            val validForOrder = when (locked) {
                RangeStartOrder.STANDARD -> standardValid
                RangeStartOrder.AOSP_SWAPPED -> swappedValid
            }
            if (!validForOrder) return emptyList()
            val marker = buildMarker(locked, start, end, frame)
            resolvedMarkers += marker
            return listOf(marker)
        }

        // Unambiguous single-mode detection
        if (standardValid && !swappedValid) {
            return lockAndFlushPending(RangeStartOrder.STANDARD, start, end, frame)
        }
        if (swappedValid && !standardValid) {
            return lockAndFlushPending(RangeStartOrder.AOSP_SWAPPED, start, end, frame)
        }

        // Both standardValid && swappedValid are true: try deterministic spokenText word-boundary check
        val text = spokenText
        if (text != null && text.length == textLength) {
            val stdClean = isCleanWordSpan(text, start, end)
            val swpClean = isCleanWordSpan(text, end, frame)
            if (stdClean && !swpClean) {
                return lockAndFlushPending(RangeStartOrder.STANDARD, start, end, frame)
            }
            if (swpClean && !stdClean) {
                return lockAndFlushPending(RangeStartOrder.AOSP_SWAPPED, start, end, frame)
            }
        }

        // Try monotonic disambiguation against any prior pending raw call
        val prev = pendingCalls.lastOrNull()
        if (prev != null) {
            val stdMonotonic = start >= prev.end && frame >= prev.frame
            val swpMonotonic = end >= prev.frame && start >= prev.start
            if (stdMonotonic && !swpMonotonic) {
                return lockAndFlushPending(RangeStartOrder.STANDARD, start, end, frame)
            }
            if (swpMonotonic && !stdMonotonic) {
                return lockAndFlushPending(RangeStartOrder.AOSP_SWAPPED, start, end, frame)
            }
        }

        // Still genuinely ambiguous: buffer until an unambiguous or monotonic call resolves order
        pendingCalls += PendingRawRange(start, end, frame)
        return emptyList()
    }

    fun finish(): List<WordMarker> = synchronized(lock) {
        if (pendingCalls.isEmpty()) return emptyList()
        val fallbackOrder = detectedOrder ?: inferOrderFromPending() ?: RangeStartOrder.STANDARD
        detectedOrder = fallbackOrder
        val flushed = ArrayList<WordMarker>(pendingCalls.size)
        for (raw in pendingCalls) {
            val valid = when (fallbackOrder) {
                RangeStartOrder.STANDARD -> raw.start in 0 until raw.end && raw.end <= textLength && raw.frame >= 0
                RangeStartOrder.AOSP_SWAPPED -> raw.end in 0 until raw.frame && raw.frame <= textLength && raw.start >= 0
            }
            if (valid) {
                val m = buildMarker(fallbackOrder, raw.start, raw.end, raw.frame)
                resolvedMarkers += m
                flushed += m
            }
        }
        pendingCalls.clear()
        flushed
    }

    fun snapshotMarkers(): List<WordMarker> = synchronized(lock) {
        resolvedMarkers.toList()
    }

    private fun lockAndFlushPending(
        order: RangeStartOrder,
        start: Int,
        end: Int,
        frame: Int,
    ): List<WordMarker> {
        detectedOrder = order
        val out = ArrayList<WordMarker>(pendingCalls.size + 1)
        for (raw in pendingCalls) {
            val valid = when (order) {
                RangeStartOrder.STANDARD -> raw.start in 0 until raw.end && raw.end <= textLength && raw.frame >= 0
                RangeStartOrder.AOSP_SWAPPED -> raw.end in 0 until raw.frame && raw.frame <= textLength && raw.start >= 0
            }
            if (valid) {
                val m = buildMarker(order, raw.start, raw.end, raw.frame)
                resolvedMarkers += m
                out += m
            }
        }
        pendingCalls.clear()
        val cur = buildMarker(order, start, end, frame)
        resolvedMarkers += cur
        out += cur
        return out
    }

    private fun inferOrderFromPending(): RangeStartOrder? {
        if (pendingCalls.size < 2) return null
        var stdOk = true
        var swpOk = true
        for (i in 1 until pendingCalls.size) {
            val a = pendingCalls[i - 1]
            val b = pendingCalls[i]
            if (b.start < a.end || b.frame < a.frame) stdOk = false
            if (b.end < a.frame || b.start < a.start) swpOk = false
        }
        return when {
            stdOk && !swpOk -> RangeStartOrder.STANDARD
            swpOk && !stdOk -> RangeStartOrder.AOSP_SWAPPED
            else -> null
        }
    }

    private fun buildMarker(
        order: RangeStartOrder,
        start: Int,
        end: Int,
        frame: Int,
    ): WordMarker = when (order) {
        RangeStartOrder.STANDARD -> WordMarker(frame = frame, charStart = start, charEnd = end)
        RangeStartOrder.AOSP_SWAPPED -> WordMarker(frame = start, charStart = end, charEnd = frame)
    }

    private fun isCleanWordSpan(text: String, charStart: Int, charEnd: Int): Boolean {
        if (charStart < 0 || charEnd <= charStart || charEnd > text.length) return false
        val sub = text.substring(charStart, charEnd)
        if (sub.any { it.isWhitespace() }) return false
        val leftBoundary = charStart == 0 || !text[charStart - 1].isLetterOrDigit()
        val rightBoundary = charEnd == text.length || !text[charEnd].isLetterOrDigit()
        return leftBoundary && rightBoundary
    }
}

enum class MarkerTimebase {
    RATE_SCALED,
    UNSCALED_1X,
}

enum class TimebaseClassification {
    RATE_SCALED,
    UNSCALED_1X,
    INDETERMINATE,
}

data class MarkerCalibrationResult(
    val timebase: MarkerTimebase,
    val markers: List<WordMarker>,
    val classification: TimebaseClassification = when (timebase) {
        MarkerTimebase.RATE_SCALED -> TimebaseClassification.RATE_SCALED
        MarkerTimebase.UNSCALED_1X -> TimebaseClassification.UNSCALED_1X
    },
)

/**
 * Tracks the session's inferred marker timebase across chunks so short, low-coverage headings or
 * inconclusive clips fall back to the established session timebase without wiping it.
 */
class SessionMarkerTimebaseState {
    @Volatile
    var detectedUnscaled1x: Boolean = false
        private set

    fun fallbackTimebase(speechRate: Float): MarkerTimebase =
        if (detectedUnscaled1x && abs(speechRate - 1.0f) > AcousticSpanMarkerCalibrator.RATE_EPSILON) {
            MarkerTimebase.UNSCALED_1X
        } else {
            MarkerTimebase.RATE_SCALED
        }

    fun recordChunkClassification(
        classification: TimebaseClassification,
        speechRate: Float,
        hasMarkers: Boolean,
    ) {
        if (!hasMarkers || abs(speechRate - 1.0f) <= AcousticSpanMarkerCalibrator.RATE_EPSILON) {
            return
        }
        when (classification) {
            TimebaseClassification.UNSCALED_1X -> detectedUnscaled1x = true
            TimebaseClassification.RATE_SCALED -> detectedUnscaled1x = false
            TimebaseClassification.INDETERMINATE -> Unit
        }
    }

    fun reset() {
        detectedUnscaled1x = false
    }
}

/**
 * Provider-generic acoustic-span guard for TTS engines whose `onRangeStart(start, end, frame)`
 * callbacks diverge in timebase at `speechRate != 1.0`.
 *
 * Background:
 * - Compliant / neural engines (e.g., GenAI System TTS) emit `frame` values already scaled to the
 *   synthesized PCM duration (`[0, totalRawFrames]`).
 * - Time-stretched engines (e.g., direct `com.google.android.tts`) emit pre-stretch 1.0x frame
 *   positions against rate-stretched PCM (`actualFrame ≈ unscaled1xFrame / speechRate`), causing
 *   progressive highlight lag at `rate > 1.0` and premature highlight completion at `rate < 1.0`.
 *
 * Boundary Math (for `|speechRate - 1.0| > RATE_EPSILON`):
 * 1. Let `rate = speechRate`, `activeStart = firstActiveFrame`,
 *    `activeSpan = (lastActiveFrameExclusive - firstActiveFrame).coerceAtLeast(1)`,
 *    `maxFrame = max(marker.frame)`, and `margin = max(80ms, 200ms if 200ms-grid quantized else 0)`.
 * 2. Overflow Guard (`rate > 1.02`): If `maxFrame > lastActiveFrameExclusive + margin` AND
 *    `maxFrame / rate <= totalRawFrames + margin`, `RATE_SCALED` is physically impossible, so classify
 *    confident `UNSCALED_1X`.
 * 3. Feasibility Gate: If `maxFrame / rate > totalRawFrames + feasibilityMargin` (notably when
 *    `rate < 1.0` and markers already span the full PCM), scaling by `1 / rate` would push markers
 *    past the audio buffer, so classify confident `RATE_SCALED` (preventing double-scaling).
 * 4. Span-Fit Hypothesis Test (handles `rate < 1.0` and in-bounds `rate > 1.0`): Requiring character
 *    coverage `max(charStart) / textLen >= 0.55` (and `>= 0.65` for single-marker utterances;
 *    otherwise `INDETERMINATE`), dequantize 200ms-grid markers under EACH hypothesis before
 *    normalizing against `activeSpan`, and compare weighted L1 error `|obs - charStart/L|` under
 *    `scale = 1.0` (`errScaled`) vs `scale = 1 / rate` (`errUnscaled`) with an adaptive separation
 *    threshold `(0.30 * |1 - 1/rate|).coerceIn(0.022, 0.08)` and `0.60x` error factor. Inconclusive
 *    chunks return `INDETERMINATE` and fall back to the session's established timebase.
 */
object AcousticSpanMarkerCalibrator {
    const val RATE_EPSILON = 0.02
    const val MIN_SPAN_COVERAGE = 0.55
    const val SINGLE_MARKER_MIN_COVERAGE = 0.65
    const val ERROR_IMPROVEMENT_FACTOR = 0.60
    const val MIN_ERROR_SEPARATION_FLOOR = 0.022
    const val MIN_ERROR_SEPARATION_CEIL = 0.08
    const val SEPARATION_RATE_FACTOR = 0.30
    const val BOUNDARY_MARGIN_MS = 80

    fun adaptiveErrorSeparation(rate: Double): Double {
        val rateDelta = abs(1.0 - 1.0 / rate.coerceAtLeast(0.1))
        return (SEPARATION_RATE_FACTOR * rateDelta)
            .coerceIn(MIN_ERROR_SEPARATION_FLOOR, MIN_ERROR_SEPARATION_CEIL)
    }

    fun classifyTimebase(
        markers: List<WordMarker>,
        speechRate: Float,
        firstActiveFrame: Int,
        lastActiveFrameExclusive: Int,
        totalRawFrames: Int,
        spokenTextLength: Int,
        sampleRateHz: Int,
    ): TimebaseClassification {
        if (abs(speechRate - 1.0f) <= RATE_EPSILON ||
            markers.isEmpty() ||
            totalRawFrames <= 0 ||
            lastActiveFrameExclusive <= firstActiveFrame
        ) {
            return TimebaseClassification.INDETERMINATE
        }

        val rate = speechRate.toDouble().coerceAtLeast(0.1)
        val sr = sampleRateHz.coerceAtLeast(8_000)
        val sorted = markers.sortedBy { it.frame }
        val maxFrame = sorted.maxOf { it.frame }
        val looksQuantized = ChunkPostProcessor.isQuantized200msGrid(sorted, sr)
        val baseMarginFrames = (sr * BOUNDARY_MARGIN_MS) / 1_000
        val quantizedMarginFrames = if (looksQuantized) sr / 5 else 0
        val marginFrames = maxOf(baseMarginFrames, quantizedMarginFrames)
        val feasibilityMarginFrames = if (looksQuantized && rate < 1.0) {
            maxOf(marginFrames, (quantizedMarginFrames.toDouble() / rate).roundToInt())
        } else {
            marginFrames
        }
        val scaledMaxFrame = maxFrame.toDouble() / rate

        if (rate > 1.0 + RATE_EPSILON &&
            maxFrame > lastActiveFrameExclusive + marginFrames &&
            scaledMaxFrame <= totalRawFrames.toDouble() + marginFrames.toDouble()
        ) {
            return TimebaseClassification.UNSCALED_1X
        }

        if (scaledMaxFrame > totalRawFrames.toDouble() + feasibilityMarginFrames.toDouble()) {
            return TimebaseClassification.RATE_SCALED
        }

        val effectiveTextLen = if (spokenTextLength > 0) {
            spokenTextLength
        } else {
            sorted.maxOf { it.charEnd }.coerceAtLeast(1)
        }
        val maxCharFrac = sorted.maxOf { it.charStart }.toDouble() / effectiveTextLen.toDouble()
        if (maxCharFrac < MIN_SPAN_COVERAGE) {
            return TimebaseClassification.INDETERMINATE
        }
        if (sorted.size < 2 && maxCharFrac < SINGLE_MARKER_MIN_COVERAGE) {
            return TimebaseClassification.INDETERMINATE
        }

        val activeStart = firstActiveFrame.toDouble()
        val activeSpan = (lastActiveFrameExclusive - firstActiveFrame).coerceAtLeast(1).toDouble()

        val scaledCandidates: List<WordMarker>
        val unscaled1xCandidates: List<WordMarker>
        if (looksQuantized) {
            scaledCandidates = ChunkPostProcessor.dequantizeQuantizedMarkers(
                markers = sorted,
                firstActiveFrame = firstActiveFrame,
                sampleRateHz = sr,
            )
            val anchor1x = (firstActiveFrame.coerceAtLeast(0).toDouble() * rate).roundToInt()
            unscaled1xCandidates = ChunkPostProcessor.dequantizeQuantizedMarkers(
                markers = sorted,
                firstActiveFrame = anchor1x,
                sampleRateHz = sr,
            )
        } else {
            scaledCandidates = sorted
            unscaled1xCandidates = sorted
        }

        var errScaledSum = 0.0
        var errUnscaledSum = 0.0
        var weightSum = 0.0

        for (i in sorted.indices) {
            val mScaled = scaledCandidates[i]
            val mUnscaled = unscaled1xCandidates[i]
            val expectedFrac = (mScaled.charStart.toDouble() / effectiveTextLen.toDouble()).coerceIn(0.0, 1.0)
            val weight = expectedFrac.coerceAtLeast(0.05)

            val obsScaled = (mScaled.frame.toDouble() - activeStart) / activeSpan
            val obsUnscaled = ((mUnscaled.frame.toDouble() / rate) - activeStart) / activeSpan

            errScaledSum += weight * abs(obsScaled - expectedFrac)
            errUnscaledSum += weight * abs(obsUnscaled - expectedFrac)
            weightSum += weight
        }

        if (weightSum <= 0.0) return TimebaseClassification.INDETERMINATE
        val errScaled = errScaledSum / weightSum
        val errUnscaled = errUnscaledSum / weightSum
        val minSeparation = adaptiveErrorSeparation(rate)

        return when {
            errUnscaled < errScaled * ERROR_IMPROVEMENT_FACTOR &&
                (errScaled - errUnscaled) >= minSeparation -> TimebaseClassification.UNSCALED_1X
            errScaled < errUnscaled * ERROR_IMPROVEMENT_FACTOR &&
                (errUnscaled - errScaled) >= minSeparation -> TimebaseClassification.RATE_SCALED
            else -> TimebaseClassification.INDETERMINATE
        }
    }

    fun calibrateAndDequantize(
        markers: List<WordMarker>,
        speechRate: Float,
        firstActiveFrame: Int,
        lastActiveFrameExclusive: Int,
        totalRawFrames: Int,
        spokenTextLength: Int,
        sampleRateHz: Int,
        forcedTimebase: MarkerTimebase? = null,
        fallbackTimebase: MarkerTimebase = MarkerTimebase.RATE_SCALED,
    ): MarkerCalibrationResult {
        if (markers.isEmpty()) {
            val resolved = forcedTimebase ?: fallbackTimebase
            val classification = when (forcedTimebase) {
                MarkerTimebase.UNSCALED_1X -> TimebaseClassification.UNSCALED_1X
                MarkerTimebase.RATE_SCALED -> TimebaseClassification.RATE_SCALED
                null -> TimebaseClassification.INDETERMINATE
            }
            return MarkerCalibrationResult(
                timebase = resolved,
                markers = emptyList(),
                classification = classification,
            )
        }
        val classification = when (forcedTimebase) {
            MarkerTimebase.UNSCALED_1X -> TimebaseClassification.UNSCALED_1X
            MarkerTimebase.RATE_SCALED -> TimebaseClassification.RATE_SCALED
            null -> classifyTimebase(
                markers = markers,
                speechRate = speechRate,
                firstActiveFrame = firstActiveFrame,
                lastActiveFrameExclusive = lastActiveFrameExclusive,
                totalRawFrames = totalRawFrames,
                spokenTextLength = spokenTextLength,
                sampleRateHz = sampleRateHz,
            )
        }
        val timebase = forcedTimebase ?: when (classification) {
            TimebaseClassification.UNSCALED_1X -> MarkerTimebase.UNSCALED_1X
            TimebaseClassification.RATE_SCALED -> MarkerTimebase.RATE_SCALED
            TimebaseClassification.INDETERMINATE -> fallbackTimebase
        }
        val rate = speechRate.toDouble().coerceAtLeast(0.1)
        return if (timebase == MarkerTimebase.UNSCALED_1X && abs(rate - 1.0) > RATE_EPSILON) {
            val anchor1x = (firstActiveFrame.coerceAtLeast(0).toDouble() * rate).roundToInt()
            val dequantized1x = ChunkPostProcessor.dequantizeQuantizedMarkers(
                markers = markers,
                firstActiveFrame = anchor1x,
                sampleRateHz = sampleRateHz,
            )
            val scaled = dequantized1x.map { marker ->
                marker.copy(frame = (marker.frame.toDouble() / rate).roundToInt().coerceAtLeast(0))
            }
            MarkerCalibrationResult(
                timebase = MarkerTimebase.UNSCALED_1X,
                markers = scaled,
                classification = classification,
            )
        } else {
            val dequantized = ChunkPostProcessor.dequantizeQuantizedMarkers(
                markers = markers,
                firstActiveFrame = firstActiveFrame,
                sampleRateHz = sampleRateHz,
            )
            MarkerCalibrationResult(
                timebase = MarkerTimebase.RATE_SCALED,
                markers = dequantized,
                classification = classification,
            )
        }
    }

    fun calibrateStreamingMarkers(
        markers: List<WordMarker>,
        speechRate: Float,
        firstActiveFrame: Int,
        trimmedLeadingFrames: Int,
        sampleRateHz: Int,
        knownUnscaled1x: Boolean,
    ): List<WordMarker> {
        if (markers.isEmpty()) return emptyList()
        val timebase = if (knownUnscaled1x && abs(speechRate - 1.0f) > RATE_EPSILON) {
            MarkerTimebase.UNSCALED_1X
        } else {
            MarkerTimebase.RATE_SCALED
        }
        val calibrated = calibrateAndDequantize(
            markers = markers,
            speechRate = speechRate,
            firstActiveFrame = firstActiveFrame,
            lastActiveFrameExclusive = firstActiveFrame + 1,
            totalRawFrames = Int.MAX_VALUE,
            spokenTextLength = 0,
            sampleRateHz = sampleRateHz,
            forcedTimebase = timebase,
        )
        val trimLead = trimmedLeadingFrames.coerceAtLeast(0)
        return calibrated.markers.map { marker ->
            marker.copy(frame = (marker.frame - trimLead).coerceAtLeast(0))
        }
    }
}
