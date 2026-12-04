package io.github.chenye.ttsreader.model

import java.util.UUID
import kotlin.math.roundToInt

enum class ExtractionMethod(val label: String) {
    ACCESSIBILITY_TREE("Screen Tree"),
    SCREEN_OCR("Screen OCR"),
    SHARED_URL("Web Article"),
    SHARED_TEXT("Shared Text"),
    PASTED_TEXT("Pasted Text"),
}

data class ExtractedBlock(
    val id: Int,
    val text: String,
    val isHeading: Boolean = false,
    val sourceTag: String? = null,
)

data class ExtractedDocument(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val sourceLabel: String,
    val sourceUrl: String? = null,
    val extractionMethod: ExtractionMethod,
    val blocks: List<ExtractedBlock>,
    val statusNotice: String? = null,
    val collapsedSectionsDetected: Boolean = false,
) {
    val totalChars: Int
        get() = blocks.sumOf { it.text.length }
}

data class SentenceSegment(
    val index: Int,
    val blockId: Int,
    val text: String,
    val isHeading: Boolean,
    val globalCharStart: Int,
    val globalCharEnd: Int,
) {
    val length: Int
        get() = (globalCharEnd - globalCharStart).coerceAtLeast(0)
}

enum class AiCleanStatus(val label: String) {
    IDLE("AI Clean Ready"),
    CLEANING("AI Cleaning…"),
    APPLIED("AI Cleaned"),
    SKIPPED("Deterministic"),
    DISABLED("AI Clean Off"),
    UNAVAILABLE("Nano Unavailable"),
}

object TextProgressMapper {

    fun totalCharacterSpan(segments: List<SentenceSegment>): Int {
        if (segments.isEmpty()) return 0
        return segments.last().globalCharEnd.coerceAtLeast(1)
    }

    fun progressFraction(
        segments: List<SentenceSegment>,
        sentenceIndex: Int,
        charOffsetInSentence: Int = 0,
    ): Double {
        if (segments.isEmpty()) return 0.0
        val clampedIdx = sentenceIndex.coerceIn(0, segments.lastIndex)
        val segment = segments[clampedIdx]
        val total = totalCharacterSpan(segments)
        if (total <= 0) return 0.0
        val clampedOffset = charOffsetInSentence.coerceIn(0, segment.text.length)
        val globalPos = (segment.globalCharStart + clampedOffset).coerceIn(0, total)
        return (globalPos.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
    }

    fun progressPercent(
        segments: List<SentenceSegment>,
        sentenceIndex: Int,
        charOffsetInSentence: Int = 0,
    ): Int {
        return (progressFraction(segments, sentenceIndex, charOffsetInSentence) * 100.0)
            .roundToInt()
            .coerceIn(0, 100)
    }

    fun resolveSentenceForPercent(
        segments: List<SentenceSegment>,
        percent: Long,
    ): Int {
        if (segments.isEmpty()) return 0
        val clampedPercent = percent.coerceIn(0L, 100L)
        if (clampedPercent <= 0L) return 0
        if (clampedPercent >= 100L) return segments.lastIndex

        val total = totalCharacterSpan(segments)
        val targetChar = ((clampedPercent / 100.0) * total).roundToInt().coerceIn(0, total)
        val matched = segments.indexOfFirst { targetChar < it.globalCharEnd }
        return if (matched >= 0) matched else segments.lastIndex
    }
}
