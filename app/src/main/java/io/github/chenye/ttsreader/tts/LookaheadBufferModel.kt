package io.github.chenye.ttsreader.tts

class SentenceAudioBuffer(
    val sentenceIndex: Int,
    val sampleRateHz: Int,
    val audioEncoding: Int,
    val channelCount: Int,
    val pcmData: ByteArray,
    val wordMarkers: List<WordMarker>,
) {
    val bytesPerFrame: Int = WavAudioUtils.bytesPerFrame(audioEncoding, channelCount)

    val durationMs: Long = WavAudioUtils.bytesToDurationMs(
        byteCount = pcmData.size.toLong(),
        sampleRateHz = sampleRateHz,
        audioEncoding = audioEncoding,
        channelCount = channelCount,
    )

    fun remainingDurationMs(byteOffset: Int): Long {
        val remainingBytes = (pcmData.size - byteOffset.coerceIn(0, pcmData.size)).toLong()
        return WavAudioUtils.bytesToDurationMs(
            byteCount = remainingBytes,
            sampleRateHz = sampleRateHz,
            audioEncoding = audioEncoding,
            channelCount = channelCount,
        )
    }

    fun activeWordAtByteOffset(byteOffset: Int): IntRange? {
        if (wordMarkers.isEmpty()) return null
        val frame = byteOffset.coerceAtLeast(0) / bytesPerFrame.coerceAtLeast(1)
        return activeWordAtFrame(frame, wordMarkers)
    }

    companion object {
        fun activeWordAtFrame(frame: Int, markers: List<WordMarker>): IntRange? {
            if (markers.isEmpty()) return null
            var chosen: WordMarker? = null
            for (marker in markers) {
                if (marker.frame <= frame) {
                    chosen = marker
                } else {
                    break
                }
            }
            val active = chosen ?: markers.first()
            return active.charStart until active.charEnd
        }
    }
}

data class AudioSeekTarget(
    val sentenceIndex: Int,
    val byteOffset: Int,
)

class LookaheadBufferModel(
    val lowWatermarkMs: Long = LOW_WATERMARK_MS,
    val highWatermarkMs: Long = HIGH_WATERMARK_MS,
    val retainedWindowMs: Long = RETAINED_WINDOW_MS,
) {
    private val buffers = linkedMapOf<Int, SentenceAudioBuffer>()
    private var refillActive = true

    @Synchronized
    fun clear() {
        buffers.clear()
        refillActive = true
    }

    @Synchronized
    fun put(buffer: SentenceAudioBuffer) {
        buffers[buffer.sentenceIndex] = buffer
    }

    @Synchronized
    fun get(sentenceIndex: Int): SentenceAudioBuffer? = buffers[sentenceIndex]

    @Synchronized
    fun bufferedIndices(): Set<Int> = buffers.keys.toSet()

    @Synchronized
    fun unplayedBufferedMs(
        currentSentenceIndex: Int,
        currentByteOffset: Int,
    ): Long {
        var total = 0L
        val current = buffers[currentSentenceIndex]
        if (current != null) {
            total += current.remainingDurationMs(currentByteOffset)
        }
        var idx = currentSentenceIndex + 1
        while (true) {
            val next = buffers[idx] ?: break
            total += next.durationMs
            idx++
        }
        return total
    }

    @Synchronized
    fun nextSentenceToPrefetch(
        currentSentenceIndex: Int,
        currentByteOffset: Int,
        totalSentences: Int,
    ): Int? {
        if (totalSentences <= 0) return null
        val unplayedMs = unplayedBufferedMs(currentSentenceIndex, currentByteOffset)
        if (unplayedMs < lowWatermarkMs) {
            refillActive = true
        } else if (unplayedMs >= highWatermarkMs) {
            refillActive = false
        }

        if (!refillActive) return null

        var candidate = currentSentenceIndex.coerceAtLeast(0)
        while (candidate < totalSentences && buffers.containsKey(candidate)) {
            candidate++
        }
        return if (candidate < totalSentences) candidate else null
    }

    @Synchronized
    fun pruneOutsideRetainedWindow(currentSentenceIndex: Int) {
        var retainedMs = 0L
        val keepFrom = run {
            var idx = currentSentenceIndex - 1
            var earliest = currentSentenceIndex
            while (idx >= 0) {
                val buf = buffers[idx] ?: break
                retainedMs += buf.durationMs
                earliest = idx
                if (retainedMs >= retainedWindowMs) break
                idx--
            }
            earliest
        }
        val toRemove = buffers.keys.filter { it < keepFrom }
        toRemove.forEach { buffers.remove(it) }
    }

    @Synchronized
    fun resolveSeekByAudioMs(
        currentSentenceIndex: Int,
        currentByteOffset: Int,
        deltaMs: Long,
        totalSentences: Int,
    ): AudioSeekTarget {
        if (totalSentences <= 0) return AudioSeekTarget(0, 0)
        val clampedCurrent = currentSentenceIndex.coerceIn(0, totalSentences - 1)
        val currentBuf = buffers[clampedCurrent]
            ?: return if (deltaMs < 0L) {
                AudioSeekTarget((clampedCurrent - 1).coerceAtLeast(0), 0)
            } else {
                AudioSeekTarget((clampedCurrent + 1).coerceAtMost(totalSentences - 1), 0)
            }

        if (deltaMs == 0L) {
            return AudioSeekTarget(clampedCurrent, currentByteOffset.coerceIn(0, currentBuf.pcmData.size))
        }

        if (deltaMs < 0L) {
            var remainingBackMs = -deltaMs
            val currentPlayedMs = WavAudioUtils.bytesToDurationMs(
                byteCount = currentByteOffset.coerceIn(0, currentBuf.pcmData.size).toLong(),
                sampleRateHz = currentBuf.sampleRateHz,
                audioEncoding = currentBuf.audioEncoding,
                channelCount = currentBuf.channelCount,
            )
            if (currentPlayedMs >= remainingBackMs) {
                val targetMs = currentPlayedMs - remainingBackMs
                val targetBytes = WavAudioUtils.durationMsToAlignedBytes(
                    durationMs = targetMs,
                    sampleRateHz = currentBuf.sampleRateHz,
                    audioEncoding = currentBuf.audioEncoding,
                    channelCount = currentBuf.channelCount,
                ).coerceIn(0, currentBuf.pcmData.size)
                return AudioSeekTarget(clampedCurrent, targetBytes)
            }

            remainingBackMs -= currentPlayedMs
            var idx = clampedCurrent - 1
            while (idx >= 0) {
                val prevBuf = buffers[idx] ?: return AudioSeekTarget(idx + 1, 0)
                if (prevBuf.durationMs >= remainingBackMs) {
                    val targetMs = prevBuf.durationMs - remainingBackMs
                    val targetBytes = WavAudioUtils.durationMsToAlignedBytes(
                        durationMs = targetMs,
                        sampleRateHz = prevBuf.sampleRateHz,
                        audioEncoding = prevBuf.audioEncoding,
                        channelCount = prevBuf.channelCount,
                    ).coerceIn(0, prevBuf.pcmData.size)
                    return AudioSeekTarget(idx, targetBytes)
                }
                remainingBackMs -= prevBuf.durationMs
                idx--
            }
            return AudioSeekTarget(0, 0)
        } else {
            var remainingForwardMs = deltaMs
            val currentRemainingMs = currentBuf.remainingDurationMs(currentByteOffset)
            if (currentRemainingMs > remainingForwardMs) {
                val currentPlayedMs = WavAudioUtils.bytesToDurationMs(
                    byteCount = currentByteOffset.coerceIn(0, currentBuf.pcmData.size).toLong(),
                    sampleRateHz = currentBuf.sampleRateHz,
                    audioEncoding = currentBuf.audioEncoding,
                    channelCount = currentBuf.channelCount,
                )
                val targetMs = currentPlayedMs + remainingForwardMs
                val targetBytes = WavAudioUtils.durationMsToAlignedBytes(
                    durationMs = targetMs,
                    sampleRateHz = currentBuf.sampleRateHz,
                    audioEncoding = currentBuf.audioEncoding,
                    channelCount = currentBuf.channelCount,
                ).coerceIn(0, currentBuf.pcmData.size)
                return AudioSeekTarget(clampedCurrent, targetBytes)
            }

            remainingForwardMs -= currentRemainingMs
            var idx = clampedCurrent + 1
            while (idx < totalSentences) {
                val nextBuf = buffers[idx] ?: return AudioSeekTarget(idx, 0)
                if (nextBuf.durationMs > remainingForwardMs) {
                    val targetBytes = WavAudioUtils.durationMsToAlignedBytes(
                        durationMs = remainingForwardMs,
                        sampleRateHz = nextBuf.sampleRateHz,
                        audioEncoding = nextBuf.audioEncoding,
                        channelCount = nextBuf.channelCount,
                    ).coerceIn(0, nextBuf.pcmData.size)
                    return AudioSeekTarget(idx, targetBytes)
                }
                remainingForwardMs -= nextBuf.durationMs
                idx++
            }
            return AudioSeekTarget((totalSentences - 1).coerceAtLeast(0), 0)
        }
    }

    companion object {
        const val LOW_WATERMARK_MS = 15_000L
        const val HIGH_WATERMARK_MS = 45_000L
        const val RETAINED_WINDOW_MS = 30_000L
    }
}
