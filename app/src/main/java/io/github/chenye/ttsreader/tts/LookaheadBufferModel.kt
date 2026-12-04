package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.SentenceSegment

class SentenceAudioBuffer(
    val sentenceIndex: Int,
    val sampleRateHz: Int,
    val audioEncoding: Int,
    val channelCount: Int,
    val pcmData: ByteArray,
    val wordMarkers: List<WordMarker>,
) {
    fun withSentenceIndex(newIndex: Int): SentenceAudioBuffer =
        if (sentenceIndex == newIndex) {
            this
        } else {
            SentenceAudioBuffer(
                sentenceIndex = newIndex,
                sampleRateHz = sampleRateHz,
                audioEncoding = audioEncoding,
                channelCount = channelCount,
                pcmData = pcmData,
                wordMarkers = wordMarkers,
            )
        }
    val bytesPerFrame: Int = WavAudioUtils.bytesPerFrame(audioEncoding, channelCount)

    val totalFrames: Int
        get() = pcmData.size / bytesPerFrame.coerceAtLeast(1)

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
        fun activeWordMarkerAtFrame(frame: Int, markers: List<WordMarker>): WordMarker? {
            if (markers.isEmpty()) return null
            var chosen: WordMarker? = null
            for (marker in markers) {
                if (marker.frame <= frame) {
                    chosen = marker
                } else {
                    break
                }
            }
            return chosen
        }

        fun activeWordAtFrame(frame: Int, markers: List<WordMarker>): IntRange? {
            val active = activeWordMarkerAtFrame(frame, markers) ?: return null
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
    val maxRetainedBytes: Long = MAX_RETAINED_BYTES,
) {
    private val buffers = linkedMapOf<Int, SentenceAudioBuffer>()
    private val inFlightIndices = mutableSetOf<Int>()
    private var refillActive = true

    @Synchronized
    fun clear() {
        buffers.clear()
        inFlightIndices.clear()
        refillActive = true
    }

    @Synchronized
    fun markInFlight(sentenceIndex: Int): Boolean {
        if (buffers.containsKey(sentenceIndex)) return false
        return inFlightIndices.add(sentenceIndex)
    }

    @Synchronized
    fun clearInFlight(sentenceIndex: Int) {
        inFlightIndices.remove(sentenceIndex)
    }

    @Synchronized
    fun clearAllInFlight() {
        inFlightIndices.clear()
    }

    @Synchronized
    fun inFlightIndices(): Set<Int> = inFlightIndices.toSet()

    @Synchronized
    fun put(buffer: SentenceAudioBuffer) {
        buffers[buffer.sentenceIndex] = buffer
        inFlightIndices.remove(buffer.sentenceIndex)
    }

    @Synchronized
    fun get(sentenceIndex: Int): SentenceAudioBuffer? = buffers[sentenceIndex]

    @Synchronized
    fun bufferedIndices(): Set<Int> = buffers.keys.toSet()

    @Synchronized
    fun remapIndices(oldToNewIndex: Map<Int, Int>) {
        val remappedBuffers = linkedMapOf<Int, SentenceAudioBuffer>()
        for ((oldIdx, buf) in buffers) {
            val newIdx = oldToNewIndex[oldIdx] ?: continue
            remappedBuffers[newIdx] = buf.withSentenceIndex(newIdx)
        }
        buffers.clear()
        buffers.putAll(remappedBuffers)

        val remappedInFlight = inFlightIndices.mapNotNullTo(mutableSetOf()) { oldIdx ->
            oldToNewIndex[oldIdx]
        }
        inFlightIndices.clear()
        inFlightIndices.addAll(remappedInFlight)
    }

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
        while (
            candidate < totalSentences &&
            (buffers.containsKey(candidate) || candidate in inFlightIndices)
        ) {
            candidate++
        }
        return if (candidate < totalSentences) candidate else null
    }

    @Synchronized
    fun totalBufferedBytes(): Long = buffers.values.sumOf { it.pcmData.size.toLong() }

    @Synchronized
    fun pruneOutsideRetainedWindow(currentSentenceIndex: Int) {
        val currentAndForwardBytes = buffers.entries
            .filter { it.key >= currentSentenceIndex }
            .sumOf { it.value.pcmData.size.toLong() }
        var retainedMs = 0L
        var retainedBytes = currentAndForwardBytes
        val keepFrom = run {
            var idx = currentSentenceIndex - 1
            var earliest = currentSentenceIndex
            while (idx >= 0) {
                val buf = buffers[idx] ?: break
                val bufBytes = buf.pcmData.size.toLong()
                if (retainedBytes + bufBytes > maxRetainedBytes) break
                retainedMs += buf.durationMs
                retainedBytes += bufBytes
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
        if (currentBuf == null) {
            if (deltaMs >= 0L) {
                return AudioSeekTarget((clampedCurrent + 1).coerceAtMost(totalSentences - 1), 0)
            }
            if (clampedCurrent <= 0) return AudioSeekTarget(0, 0)
            var remainingBackMs = -deltaMs
            var idx = clampedCurrent - 1
            while (idx >= 0) {
                val prevBuf = buffers[idx]
                if (prevBuf == null) {
                    return if (idx == clampedCurrent - 1) {
                        AudioSeekTarget((clampedCurrent - 1).coerceAtLeast(0), 0)
                    } else {
                        AudioSeekTarget(idx + 1, 0)
                    }
                }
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
                val prevBuf = buffers[idx]
                if (prevBuf == null) {
                    return if (idx == clampedCurrent - 1 && currentByteOffset <= 0) {
                        AudioSeekTarget((clampedCurrent - 1).coerceAtLeast(0), 0)
                    } else {
                        AudioSeekTarget(idx + 1, 0)
                    }
                }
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
        const val RETAINED_WINDOW_MS = 120_000L
        const val MAX_RETAINED_BYTES = 32L * 1024L * 1024L
    }
}

data class SegmentMatchKey(
    val blockId: Int,
    val text: String,
    val occurrenceInBlock: Int,
)

data class ChunkMatchKey(
    val segmentKeys: List<SegmentMatchKey>,
)

sealed interface LiveDocumentRemapPlan {
    data object ResetToEmpty : LiveDocumentRemapPlan

    data class PreservedActive(
        val newActiveIndex: Int,
        val oldToNewIndex: Map<Int, Int>,
        val droppedOldIndices: Set<Int>,
    ) : LiveDocumentRemapPlan

    data class ActiveBlockDropped(
        val nextSurvivingIndex: Int,
        val oldToNewIndex: Map<Int, Int>,
        val droppedOldIndices: Set<Int>,
    ) : LiveDocumentRemapPlan
}

object SegmentRemapper {
    fun buildKeys(segments: List<SentenceSegment>): List<SegmentMatchKey> {
        val counts = HashMap<Pair<Int, String>, Int>(segments.size)
        return segments.map { seg ->
            val pair = seg.blockId to seg.text
            val occ = counts[pair] ?: 0
            counts[pair] = occ + 1
            SegmentMatchKey(blockId = seg.blockId, text = seg.text, occurrenceInBlock = occ)
        }
    }

    fun buildChunkKeys(
        chunks: List<SynthChunk>,
        segmentKeys: List<SegmentMatchKey>,
    ): List<ChunkMatchKey> {
        return chunks.map { chunk ->
            ChunkMatchKey(
                segmentKeys = chunk.sentenceSpans.map { span ->
                    segmentKeys[span.segmentIndex]
                },
            )
        }
    }

    fun buildChunkIndexMapping(
        oldChunkKeys: List<ChunkMatchKey>,
        newChunkKeys: List<ChunkMatchKey>,
    ): Map<Int, Int> {
        if (oldChunkKeys.isEmpty() || newChunkKeys.isEmpty()) return emptyMap()
        val newKeyToIndex = HashMap<ChunkMatchKey, Int>(newChunkKeys.size)
        for (i in newChunkKeys.indices) {
            newKeyToIndex[newChunkKeys[i]] = i
        }
        val mapping = LinkedHashMap<Int, Int>(oldChunkKeys.size)
        for (oldIdx in oldChunkKeys.indices) {
            val newIdx = newKeyToIndex[oldChunkKeys[oldIdx]]
            if (newIdx != null) {
                mapping[oldIdx] = newIdx
            }
        }
        return mapping
    }

    fun buildIndexMapping(
        oldSegments: List<SentenceSegment>,
        newSegments: List<SentenceSegment>,
    ): Map<Int, Int> {
        if (oldSegments.isEmpty() || newSegments.isEmpty()) return emptyMap()
        val newKeys = buildKeys(newSegments)
        val newKeyToIndex = HashMap<SegmentMatchKey, Int>(newKeys.size)
        for (i in newKeys.indices) {
            newKeyToIndex[newKeys[i]] = i
        }
        val oldKeys = buildKeys(oldSegments)
        val mapping = LinkedHashMap<Int, Int>(oldKeys.size)
        for (oldIdx in oldKeys.indices) {
            val newIdx = newKeyToIndex[oldKeys[oldIdx]]
            if (newIdx != null) {
                mapping[oldIdx] = newIdx
            }
        }
        return mapping
    }

    fun findNearestSurvivingNewIndex(
        oldIndex: Int,
        oldSegmentsSize: Int,
        oldToNewIndex: Map<Int, Int>,
    ): Int {
        for (i in (oldIndex + 1) until oldSegmentsSize) {
            val mapped = oldToNewIndex[i]
            if (mapped != null) return mapped
        }
        for (i in (oldIndex - 1) downTo 0) {
            val mapped = oldToNewIndex[i]
            if (mapped != null) return mapped
        }
        return 0
    }

    fun planLiveUpdate(
        oldSegments: List<SentenceSegment>,
        newSegments: List<SentenceSegment>,
        currentSentenceIndex: Int,
        bufferModel: LookaheadBufferModel,
    ): LiveDocumentRemapPlan {
        if (newSegments.isEmpty()) {
            bufferModel.clear()
            return LiveDocumentRemapPlan.ResetToEmpty
        }
        val oldToNew = buildIndexMapping(oldSegments, newSegments)
        val droppedOldIndices = buildSet {
            for (i in oldSegments.indices) {
                if (i !in oldToNew) add(i)
            }
        }
        bufferModel.remapIndices(oldToNew)

        val clampedOld = currentSentenceIndex.coerceIn(0, (oldSegments.size - 1).coerceAtLeast(0))
        val remappedActive = oldToNew[clampedOld]
        return if (remappedActive != null) {
            LiveDocumentRemapPlan.PreservedActive(
                newActiveIndex = remappedActive,
                oldToNewIndex = oldToNew,
                droppedOldIndices = droppedOldIndices,
            )
        } else {
            val nextIdx = findNearestSurvivingNewIndex(clampedOld, oldSegments.size, oldToNew)
            LiveDocumentRemapPlan.ActiveBlockDropped(
                nextSurvivingIndex = nextIdx,
                oldToNewIndex = oldToNew,
                droppedOldIndices = droppedOldIndices,
            )
        }
    }
}
