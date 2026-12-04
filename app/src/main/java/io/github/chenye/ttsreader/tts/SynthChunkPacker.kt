package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.extract.NormalizedText
import io.github.chenye.ttsreader.extract.TextNormalizer
import io.github.chenye.ttsreader.extract.TextOffsetMapper
import io.github.chenye.ttsreader.model.SentenceSegment

data class SentenceSpan(
    val segmentIndex: Int,
    val spokenStart: Int,
    val spokenEnd: Int,
    val displayTextLength: Int,
    val offsetMapper: TextOffsetMapper,
) {
    val spokenLength: Int
        get() = (spokenEnd - spokenStart).coerceAtLeast(0)
}

data class ChunkPlaybackPosition(
    val segmentIndex: Int,
    val charOffsetInSentence: Int,
    val activeWordRange: IntRange?,
)

data class SynthChunk(
    val chunkIndex: Int,
    val spokenText: String,
    val isHeading: Boolean,
    val blockIndex: Int,
    val sentenceSpans: List<SentenceSpan>,
) {
    val firstSegmentIndex: Int
        get() = sentenceSpans.first().segmentIndex

    val lastSegmentIndex: Int
        get() = sentenceSpans.last().segmentIndex

    val segmentRange: IntRange
        get() = firstSegmentIndex..lastSegmentIndex

    fun containsSegment(segmentIndex: Int): Boolean =
        segmentIndex in firstSegmentIndex..lastSegmentIndex

    fun resolvePlaybackPosition(
        markers: List<WordMarker>,
        frame: Int,
        totalFrames: Int,
    ): ChunkPlaybackPosition {
        if (sentenceSpans.isEmpty()) {
            return ChunkPlaybackPosition(0, 0, null)
        }
        if (markers.isNotEmpty()) {
            val activeMarker = SentenceAudioBuffer.activeWordMarkerAtFrame(frame, markers)
                ?: return ChunkPlaybackPosition(
                    segmentIndex = firstSegmentIndex,
                    charOffsetInSentence = 0,
                    activeWordRange = null,
                )
            val span = findSpanForSpokenOffset(activeMarker.charStart)
            val localStart = (activeMarker.charStart - span.spokenStart).coerceIn(0, span.spokenLength)
            val localEnd = (activeMarker.charEnd - span.spokenStart).coerceIn(localStart, span.spokenLength)
            val displayRange = span.offsetMapper.mapSpokenSpanToDisplay(localStart, localEnd)
            val charOffset = displayRange?.first ?: estimateDisplayOffset(span, localStart)
            return ChunkPlaybackPosition(
                segmentIndex = span.segmentIndex,
                charOffsetInSentence = charOffset,
                activeWordRange = displayRange,
            )
        }

        if (totalFrames > 0 && spokenText.isNotEmpty()) {
            val clampedFrame = frame.coerceIn(0, totalFrames)
            val ratio = (clampedFrame.toDouble() / totalFrames.toDouble()).coerceIn(0.0, 1.0)
            val spokenOffset = (ratio * spokenText.length)
                .toInt()
                .coerceIn(0, (spokenText.length - 1).coerceAtLeast(0))
            val span = findSpanForSpokenOffset(spokenOffset)
            val localOffset = (spokenOffset - span.spokenStart).coerceIn(0, span.spokenLength)
            return ChunkPlaybackPosition(
                segmentIndex = span.segmentIndex,
                charOffsetInSentence = estimateDisplayOffset(span, localOffset),
                activeWordRange = null,
            )
        }

        return ChunkPlaybackPosition(
            segmentIndex = firstSegmentIndex,
            charOffsetInSentence = 0,
            activeWordRange = null,
        )
    }

    fun resolveByteOffsetForSentence(
        targetSegmentIndex: Int,
        markers: List<WordMarker>,
        totalFrames: Int,
        bytesPerFrame: Int,
    ): Int {
        val span = sentenceSpans.firstOrNull { it.segmentIndex == targetSegmentIndex } ?: return 0
        if (span === sentenceSpans.first()) return 0

        val bpf = bytesPerFrame.coerceAtLeast(1)
        if (markers.isNotEmpty()) {
            val matched = markers.firstOrNull { it.charStart >= span.spokenStart }
            if (matched != null) {
                return (matched.frame.coerceAtLeast(0) * bpf)
            }
        }

        if (totalFrames > 0 && spokenText.isNotEmpty()) {
            val ratio = (span.spokenStart.toDouble() / spokenText.length.toDouble()).coerceIn(0.0, 1.0)
            val frame = (ratio * totalFrames).toInt().coerceIn(0, totalFrames)
            return frame * bpf
        }
        return 0
    }

    private fun findSpanForSpokenOffset(spokenOffset: Int): SentenceSpan {
        if (sentenceSpans.size == 1) return sentenceSpans.first()
        for (span in sentenceSpans) {
            if (spokenOffset < span.spokenEnd) return span
        }
        return sentenceSpans.last()
    }

    private fun estimateDisplayOffset(span: SentenceSpan, localSpokenOffset: Int): Int {
        val mapped = span.offsetMapper.mapSpokenSpanToDisplay(localSpokenOffset, localSpokenOffset + 1)
        if (mapped != null) return mapped.first
        if (span.spokenLength <= 0 || span.displayTextLength <= 0) return 0
        val ratio = (localSpokenOffset.toDouble() / span.spokenLength.toDouble()).coerceIn(0.0, 1.0)
        return (ratio * span.displayTextLength).toInt().coerceIn(0, (span.displayTextLength - 1).coerceAtLeast(0))
    }
}

object SynthChunkPacker {

    const val DEFAULT_TARGET_CHUNK_CHARS = 360
    const val MIN_TARGET_CHUNK_CHARS = 150
    const val HARD_MAX_CHUNK_CHARS = 600
    const val SHORT_SENTENCE_THRESHOLD_CHARS = 90
    const val SHORT_SENTENCE_OVERFLOW_ALLOWANCE = 60

    fun pack(
        segments: List<SentenceSegment>,
        startIndex: Int = 0,
        breathGroupEnabled: Boolean = true,
        targetChunkChars: Int = DEFAULT_TARGET_CHUNK_CHARS,
        preservedChunkRange: IntRange? = null,
    ): List<SynthChunk> {
        if (segments.isEmpty()) return emptyList()

        val clampedStart = startIndex.coerceIn(0, segments.lastIndex)
        val validPreservedRange = preservedChunkRange?.takeIf { range ->
            range.first >= 0 &&
                range.last < segments.size &&
                range.first <= range.last &&
                segments[range.first].let { first ->
                    !first.isHeading && (range.first..range.last).all { idx ->
                        !segments[idx].isHeading && segments[idx].blockId == first.blockId
                    }
                }
        }
        val normalizedList: List<NormalizedText> = segments.map { seg ->
            TextNormalizer.normalize(seg.text, isHeading = seg.isHeading)
        }

        if (!breathGroupEnabled) {
            return segments.mapIndexed { idx, seg ->
                val norm = normalizedList[idx]
                SynthChunk(
                    chunkIndex = idx,
                    spokenText = norm.spokenText,
                    isHeading = seg.isHeading,
                    blockIndex = seg.blockId,
                    sentenceSpans = listOf(
                        SentenceSpan(
                            segmentIndex = seg.index,
                            spokenStart = 0,
                            spokenEnd = norm.spokenText.length,
                            displayTextLength = seg.text.length,
                            offsetMapper = norm.offsetMapper,
                        ),
                    ),
                )
            }
        }

        val target = targetChunkChars.coerceIn(MIN_TARGET_CHUNK_CHARS, HARD_MAX_CHUNK_CHARS)
        val shortMergeCeiling = minOf(target + SHORT_SENTENCE_OVERFLOW_ALLOWANCE, HARD_MAX_CHUNK_CHARS)

        val chunks = mutableListOf<SynthChunk>()
        var i = 0
        while (i < segments.size) {
            val firstSeg = segments[i]
            val firstNorm = normalizedList[i]

            if (validPreservedRange != null && i == validPreservedRange.first) {
                chunks += buildChunk(
                    chunkIndex = chunks.size,
                    segments = segments,
                    normalized = normalizedList,
                    fromIdx = validPreservedRange.first,
                    toIdxInclusive = validPreservedRange.last,
                )
                i = validPreservedRange.last + 1
                continue
            }

            if ((validPreservedRange == null && i == clampedStart) || firstSeg.isHeading) {
                chunks += buildChunk(
                    chunkIndex = chunks.size,
                    segments = segments,
                    normalized = normalizedList,
                    fromIdx = i,
                    toIdxInclusive = i,
                )
                i += 1
                continue
            }

            var currentSpokenLen = firstNorm.spokenText.length
            var endIdx = i

            var j = i + 1
            while (j < segments.size) {
                if (validPreservedRange == null && j == clampedStart) break
                if (validPreservedRange != null && j == validPreservedRange.first) break
                val nextSeg = segments[j]
                if (nextSeg.isHeading || nextSeg.blockId != firstSeg.blockId) break

                val nextNorm = normalizedList[j]
                val nextLen = nextNorm.spokenText.length
                val separatorLen = if (currentSpokenLen > 0 && nextLen > 0) 1 else 0
                val candidateLen = currentSpokenLen + separatorLen + nextLen

                if (candidateLen > HARD_MAX_CHUNK_CHARS) break

                val fitsTarget = candidateLen <= target
                val fitsShortSentenceAllowance = nextLen < SHORT_SENTENCE_THRESHOLD_CHARS &&
                    candidateLen <= shortMergeCeiling
                if (!fitsTarget && !fitsShortSentenceAllowance) break

                currentSpokenLen = candidateLen
                endIdx = j
                j++
            }

            chunks += buildChunk(
                chunkIndex = chunks.size,
                segments = segments,
                normalized = normalizedList,
                fromIdx = i,
                toIdxInclusive = endIdx,
            )
            i = endIdx + 1
        }
        return chunks
    }

    private fun buildChunk(
        chunkIndex: Int,
        segments: List<SentenceSegment>,
        normalized: List<NormalizedText>,
        fromIdx: Int,
        toIdxInclusive: Int,
    ): SynthChunk {
        val sb = StringBuilder()
        val spans = ArrayList<SentenceSpan>(toIdxInclusive - fromIdx + 1)

        for (idx in fromIdx..toIdxInclusive) {
            val seg = segments[idx]
            val norm = normalized[idx]
            val spoken = norm.spokenText
            if (sb.isNotEmpty() && spoken.isNotEmpty()) {
                sb.append(' ')
            }
            val start = sb.length
            sb.append(spoken)
            val end = sb.length

            spans += SentenceSpan(
                segmentIndex = seg.index,
                spokenStart = start,
                spokenEnd = end,
                displayTextLength = seg.text.length,
                offsetMapper = norm.offsetMapper,
            )
        }

        val first = segments[fromIdx]
        return SynthChunk(
            chunkIndex = chunkIndex,
            spokenText = sb.toString(),
            isHeading = first.isHeading,
            blockIndex = first.blockId,
            sentenceSpans = spans,
        )
    }
}
