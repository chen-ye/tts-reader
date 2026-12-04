package io.github.chenye.ttsreader.tts

import java.io.File
import java.io.RandomAccessFile

data class WordMarker(
    val frame: Int,
    val charStart: Int,
    val charEnd: Int,
)

data class WavHeader(
    val sampleRateHz: Int,
    val audioEncoding: Int,
    val channelCount: Int,
    val dataOffset: Long,
    val dataSize: Long,
)

object WavAudioUtils {

    // Matches android.media.AudioFormat.ENCODING_PCM_16BIT / 8BIT / FLOAT without Android runtime dependency
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_8BIT = 3
    const val ENCODING_PCM_FLOAT = 4

    const val DEFAULT_SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_CHANNEL_COUNT = 1

    fun bytesPerSample(audioEncoding: Int): Int = when (audioEncoding) {
        ENCODING_PCM_8BIT -> 1
        ENCODING_PCM_FLOAT -> 4
        else -> 2
    }

    fun bytesPerFrame(audioEncoding: Int, channelCount: Int): Int {
        return bytesPerSample(audioEncoding) * channelCount.coerceAtLeast(1)
    }

    fun bytesPerSecond(sampleRateHz: Int, audioEncoding: Int, channelCount: Int): Long {
        return sampleRateHz.coerceAtLeast(1).toLong() * bytesPerFrame(audioEncoding, channelCount).toLong()
    }

    fun bytesToDurationMs(
        byteCount: Long,
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): Long {
        val bps = bytesPerSecond(sampleRateHz, audioEncoding, channelCount)
        if (bps <= 0L || byteCount <= 0L) return 0L
        return (byteCount * 1_000L) / bps
    }

    fun durationMsToAlignedBytes(
        durationMs: Long,
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): Int {
        if (durationMs <= 0L) return 0
        val bpf = bytesPerFrame(audioEncoding, channelCount)
        val raw = (durationMs * bytesPerSecond(sampleRateHz, audioEncoding, channelCount)) / 1_000L
        val aligned = (raw / bpf) * bpf
        return aligned.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun alignedByteLength(byteCount: Int, bytesPerFrame: Int): Int {
        val bpf = bytesPerFrame.coerceAtLeast(1)
        return (byteCount.coerceAtLeast(0) / bpf) * bpf
    }

    fun computePausedByteOffset(
        playbackHeadFrames: Int,
        baseHeadFrames: Int,
        startFrameInSentence: Int,
        writtenFramesInSentence: Int,
        totalSentenceFrames: Int,
        bytesPerFrame: Int,
    ): Int = computePausedByteOffset(
        playbackHeadFrames = playbackHeadFrames.toLong() and 0xFFFF_FFFFL,
        baseHeadFrames = baseHeadFrames.toLong() and 0xFFFF_FFFFL,
        startFrameInSentence = startFrameInSentence,
        writtenFramesInSentence = writtenFramesInSentence,
        totalSentenceFrames = totalSentenceFrames,
        bytesPerFrame = bytesPerFrame,
    )

    fun computePausedByteOffset(
        playbackHeadFrames: Long,
        baseHeadFrames: Long,
        startFrameInSentence: Int,
        writtenFramesInSentence: Int,
        totalSentenceFrames: Int,
        bytesPerFrame: Int,
    ): Int {
        val bpf = bytesPerFrame.coerceAtLeast(1)
        val clampedStart = startFrameInSentence.coerceAtLeast(0).toLong()
        val maxFrames = minOf(writtenFramesInSentence, totalSentenceFrames).toLong().coerceAtLeast(clampedStart)
        val playedSinceStart = (playbackHeadFrames - baseHeadFrames).coerceAtLeast(0L)
        val pausedFrame = (clampedStart + playedSinceStart).coerceIn(clampedStart, maxFrames)
        return (pausedFrame * bpf.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    fun normalizeRangeStart(
        textLength: Int,
        start: Int,
        end: Int,
        frame: Int,
    ): WordMarker? {
        if (textLength <= 0) return null
        // Standard UtteranceProgressListener contract: (start, end, frame).
        val standardValid = start in 0 until end && end <= textLength && frame >= 0
        // AOSP FileSynthesisCallback.rangeStart(markerInFrames, start, end) passes
        // (markerInFrames, start, end) directly into dispatchOnRangeStart(start, end, frame).
        val swappedValid = end in 0 until frame && frame <= textLength && start >= 0

        return when {
            swappedValid && !standardValid -> WordMarker(
                frame = start,
                charStart = end,
                charEnd = frame,
            )
            standardValid && !swappedValid -> WordMarker(
                frame = frame,
                charStart = start,
                charEnd = end,
            )
            standardValid && swappedValid -> {
                val standardWordLen = end - start
                val swappedWordLen = frame - end
                val clearlyStandardByLen = swappedWordLen > MAX_PLAUSIBLE_SWAPPED_WORD_LEN &&
                    standardWordLen <= MAX_PLAUSIBLE_SWAPPED_WORD_LEN
                val clearlyStandardByRatio = swappedWordLen > standardWordLen * 8 && frame > 200
                if (clearlyStandardByLen || clearlyStandardByRatio) {
                    WordMarker(frame = frame, charStart = start, charEnd = end)
                } else {
                    WordMarker(frame = start, charStart = end, charEnd = frame)
                }
            }
            else -> null
        }
    }

    private const val MAX_PLAUSIBLE_SWAPPED_WORD_LEN = 32

    fun nextMarkerPollDelayMs(
        markers: List<WordMarker>,
        currentFrame: Int,
        sampleRateHz: Int,
    ): Long {
        val nextMarker = markers.firstOrNull { it.frame > currentFrame } ?: return 33L
        val sr = sampleRateHz.coerceAtLeast(8_000).toLong()
        val remainingFrames = (nextMarker.frame - currentFrame).coerceAtLeast(0).toLong()
        val remainingMs = (remainingFrames * 1_000L) / sr
        return remainingMs.coerceIn(8L, 16L)
    }

    fun parseWavFile(file: File): WavHeader? {
        if (!file.isFile) return null
        val fileLength = file.length()
        if (fileLength < 12L) return null

        RandomAccessFile(file, "r").use { raf ->
            val riffHeader = readFullyOrNull(raf, 12) ?: return null
            if (!matchesFourCc(riffHeader, 0, "RIFF") || !matchesFourCc(riffHeader, 8, "WAVE")) {
                return null
            }

            var foundFmt = false
            var sampleRateHz = DEFAULT_SAMPLE_RATE_HZ
            var audioEncoding = ENCODING_PCM_16BIT
            var channelCount = DEFAULT_CHANNEL_COUNT
            var foundData = false
            var dataOffset = 0L
            var dataSize = 0L

            while (raf.filePointer + 8L <= fileLength) {
                val chunkHeader = readFullyOrNull(raf, 8) ?: break
                val chunkSize = readLeUInt32(chunkHeader, 4)
                val payloadOffset = raf.filePointer
                val remainingInFile = (fileLength - payloadOffset).coerceAtLeast(0L)

                if (matchesFourCc(chunkHeader, 0, "fmt ") && chunkSize >= 16L && remainingInFile >= 16L) {
                    val toRead = minOf(chunkSize, 26L).toInt()
                    val fmt = readFullyOrNull(raf, toRead)
                    if (fmt != null && fmt.size >= 16) {
                        val rawFormat = readLeUInt16(fmt, 0)
                        val channels = readLeUInt16(fmt, 2)
                        val sampleRate = readLeUInt32(fmt, 4).toInt()
                        val bitsPerSample = readLeUInt16(fmt, 14)
                        val effectiveFormat = if (rawFormat == 0xFFFE && fmt.size >= 26) {
                            readLeUInt16(fmt, 24)
                        } else {
                            rawFormat
                        }
                        if (sampleRate > 0) sampleRateHz = sampleRate
                        if (channels > 0) channelCount = channels
                        audioEncoding = when {
                            bitsPerSample == 8 -> ENCODING_PCM_8BIT
                            bitsPerSample == 32 && effectiveFormat == 3 -> ENCODING_PCM_FLOAT
                            else -> ENCODING_PCM_16BIT
                        }
                        foundFmt = true
                    }
                } else if (matchesFourCc(chunkHeader, 0, "data")) {
                    dataOffset = payloadOffset
                    dataSize = minOf(chunkSize, remainingInFile).coerceAtLeast(0L)
                    foundData = true
                }

                if (foundFmt && foundData) break

                val paddedSize = chunkSize + (chunkSize and 1L)
                val nextOffset = payloadOffset + paddedSize
                if (nextOffset <= payloadOffset || nextOffset > fileLength) break
                raf.seek(nextOffset)
            }

            if (!foundData) return null
            return WavHeader(
                sampleRateHz = sampleRateHz,
                audioEncoding = audioEncoding,
                channelCount = channelCount,
                dataOffset = dataOffset,
                dataSize = dataSize,
            )
        }
    }

    fun parseWavBytes(bytes: ByteArray): WavHeader? {
        if (bytes.size < 12) return null
        if (!matchesFourCc(bytes, 0, "RIFF") || !matchesFourCc(bytes, 8, "WAVE")) {
            return null
        }
        var offset = 12
        var foundFmt = false
        var sampleRateHz = DEFAULT_SAMPLE_RATE_HZ
        var audioEncoding = ENCODING_PCM_16BIT
        var channelCount = DEFAULT_CHANNEL_COUNT
        var foundData = false
        var dataOffset = 0L
        var dataSize = 0L

        while (offset + 8 <= bytes.size) {
            val chunkSize = readLeUInt32(bytes, offset + 4)
            val payloadOffset = offset + 8
            val remaining = (bytes.size - payloadOffset).coerceAtLeast(0).toLong()

            if (matchesFourCc(bytes, offset, "fmt ") && chunkSize >= 16L && remaining >= 16L) {
                val rawFormat = readLeUInt16(bytes, payloadOffset)
                val channels = readLeUInt16(bytes, payloadOffset + 2)
                val sampleRate = readLeUInt32(bytes, payloadOffset + 4).toInt()
                val bitsPerSample = readLeUInt16(bytes, payloadOffset + 14)
                val effectiveFormat = if (rawFormat == 0xFFFE && remaining >= 26L) {
                    readLeUInt16(bytes, payloadOffset + 24)
                } else {
                    rawFormat
                }
                if (sampleRate > 0) sampleRateHz = sampleRate
                if (channels > 0) channelCount = channels
                audioEncoding = when {
                    bitsPerSample == 8 -> ENCODING_PCM_8BIT
                    bitsPerSample == 32 && effectiveFormat == 3 -> ENCODING_PCM_FLOAT
                    else -> ENCODING_PCM_16BIT
                }
                foundFmt = true
            } else if (matchesFourCc(bytes, offset, "data")) {
                dataOffset = payloadOffset.toLong()
                dataSize = minOf(chunkSize, remaining).coerceAtLeast(0L)
                foundData = true
            }

            if (foundFmt && foundData) break
            val padded = (chunkSize + (chunkSize and 1L)).toInt()
            val next = payloadOffset + padded
            if (next <= payloadOffset || next > bytes.size) break
            offset = next
        }

        if (!foundData) return null
        return WavHeader(
            sampleRateHz = sampleRateHz,
            audioEncoding = audioEncoding,
            channelCount = channelCount,
            dataOffset = dataOffset,
            dataSize = dataSize,
        )
    }

    private fun readFullyOrNull(raf: RandomAccessFile, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = raf.read(buf, offset, len - offset)
            if (n < 0) return null
            offset += n
        }
        return buf
    }

    private fun matchesFourCc(buf: ByteArray, offset: Int, fourCc: String): Boolean {
        if (offset + 4 > buf.size || fourCc.length != 4) return false
        return buf[offset].toInt() == fourCc[0].code &&
            buf[offset + 1].toInt() == fourCc[1].code &&
            buf[offset + 2].toInt() == fourCc[2].code &&
            buf[offset + 3].toInt() == fourCc[3].code
    }

    private fun readLeUInt16(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readLeUInt32(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }
}

class PcmFrameAligner(initialBytesPerFrame: Int = 2) {
    private var bytesPerFrame: Int = initialBytesPerFrame.coerceAtLeast(1)
    private var carry = ByteArray(bytesPerFrame)
    private var carryLen = 0

    fun currentBytesPerFrame(): Int = bytesPerFrame

    fun pendingByteCount(): Int = carryLen

    fun reset() {
        carryLen = 0
    }

    fun updateBytesPerFrame(newBytesPerFrame: Int) {
        val clamped = newBytesPerFrame.coerceAtLeast(1)
        if (clamped == bytesPerFrame) return
        bytesPerFrame = clamped
        if (clamped > carry.size) {
            carry = carry.copyOf(clamped)
        }
        if (carryLen > clamped) {
            carryLen = clamped
        }
    }

    fun drainAligned(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        onAlignedSlice: (ByteArray, Int, Int) -> Boolean,
    ): Boolean {
        if (length <= 0) return true
        val bpf = bytesPerFrame
        var srcOffset = offset
        var remaining = length

        if (carryLen > 0) {
            val needed = minOf(bpf - carryLen, remaining)
            System.arraycopy(data, srcOffset, carry, carryLen, needed)
            carryLen += needed
            srcOffset += needed
            remaining -= needed
            if (carryLen == bpf) {
                if (!onAlignedSlice(carry, 0, bpf)) return false
                carryLen = 0
            }
        }

        val alignedLen = (remaining / bpf) * bpf
        if (alignedLen > 0) {
            if (!onAlignedSlice(data, srcOffset, alignedLen)) return false
        }

        val trailing = remaining - alignedLen
        if (trailing > 0) {
            System.arraycopy(data, srcOffset + alignedLen, carry, 0, trailing)
            carryLen = trailing
        }
        return true
    }
}

class AudioTrackFrameTracker {
    private val lock = Any()
    private var cumulativeFrames: Long = 0L
    private var currentGeneration: Long = 0L

    val cumulativeWrittenFrames: Int
        get() = synchronized(lock) { cumulativeFrames.toInt() }

    val cumulativeWrittenFramesLong: Long
        get() = synchronized(lock) { cumulativeFrames }

    fun reset(generation: Long = currentGeneration) {
        synchronized(lock) {
            currentGeneration = generation
            cumulativeFrames = 0L
        }
    }

    fun activateGeneration(generation: Long): Boolean {
        synchronized(lock) {
            if (generation < currentGeneration) return false
            currentGeneration = generation
            return true
        }
    }

    fun onTrackFlushed(playbackHeadAfterFlush: Int, newGeneration: Long = currentGeneration) {
        synchronized(lock) {
            currentGeneration = newGeneration
            cumulativeFrames = playbackHeadAfterFlush.toLong() and 0xFFFF_FFFFL
        }
    }

    fun onFramesWritten(frames: Int): Int {
        synchronized(lock) {
            if (frames > 0) {
                cumulativeFrames += frames.toLong()
            }
            return cumulativeFrames.toInt()
        }
    }

    fun onFramesWrittenIfGeneration(frames: Int, expectedGeneration: Long): Long? {
        synchronized(lock) {
            if (expectedGeneration != currentGeneration) return null
            if (frames > 0) {
                cumulativeFrames += frames.toLong()
            }
            return cumulativeFrames
        }
    }

    fun resolveBaseHead(currentPlaybackHead: Int): Int {
        synchronized(lock) {
            val headUnsigned = currentPlaybackHead.toLong() and 0xFFFF_FFFFL
            val resolved = maxOf(cumulativeFrames, headUnsigned)
            cumulativeFrames = resolved
            return resolved.toInt()
        }
    }

    fun resolveBaseHeadIfGeneration(currentPlaybackHead: Int, expectedGeneration: Long): Long? {
        synchronized(lock) {
            if (expectedGeneration != currentGeneration) return null
            val headUnsigned = currentPlaybackHead.toLong() and 0xFFFF_FFFFL
            val resolved = maxOf(cumulativeFrames, headUnsigned)
            cumulativeFrames = resolved
            return resolved
        }
    }
}
