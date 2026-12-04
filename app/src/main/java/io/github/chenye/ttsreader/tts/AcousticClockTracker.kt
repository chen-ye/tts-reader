package io.github.chenye.ttsreader.tts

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
