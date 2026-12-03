package io.github.chenye.ttsreader.extract

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import io.github.chenye.ttsreader.model.ExtractedBlock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class OcrBlockCandidate(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val medianLineHeight: Float,
)

object ScreenOcrExtractor {

    suspend fun extractBlocks(bitmap: Bitmap): List<ExtractedBlock> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val visionText = suspendCancellableCoroutine { cont ->
                val image = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(image)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { exc ->
                        if (cont.isActive) cont.resumeWithException(exc)
                    }
            }
            val candidates = visionText.textBlocks.mapNotNull { block ->
                val box = block.boundingBox ?: return@mapNotNull null
                val lineHeights = block.lines.mapNotNull { line ->
                    line.boundingBox?.height()?.toFloat()?.takeIf { it > 0f }
                }.sorted()
                val medianHeight = if (lineHeights.isEmpty()) {
                    box.height().toFloat()
                } else {
                    lineHeights[lineHeights.size / 2]
                }
                val mergedText = block.lines
                    .joinToString(" ") { it.text.trim() }
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (mergedText.isEmpty()) return@mapNotNull null
                OcrBlockCandidate(
                    text = mergedText,
                    left = box.left,
                    top = box.top,
                    right = box.right,
                    bottom = box.bottom,
                    medianLineHeight = medianHeight,
                )
            }
            distillOcrBlocks(candidates, bitmap.height)
        } finally {
            runCatching { recognizer.close() }.let { }
        }
    }

    internal fun distillOcrBlocks(
        candidates: List<OcrBlockCandidate>,
        imageHeight: Int,
    ): List<ExtractedBlock> {
        if (candidates.isEmpty()) return emptyList()
        val safeHeight = imageHeight.coerceAtLeast(1)

        val sorted = candidates
            .filter { candidate ->
                val topRatio = candidate.top.toFloat() / safeHeight
                val bottomRatio = candidate.bottom.toFloat() / safeHeight
                val inTopStatusBar = topRatio < 0.045f && candidate.text.length < 35
                val inBottomNavBar = bottomRatio > 0.945f && candidate.text.length < 35
                !inTopStatusBar && !inBottomNavBar
            }
            .sortedWith(compareBy<OcrBlockCandidate>({ it.top }, { it.left }))

        if (sorted.isEmpty()) return emptyList()

        // Weight line heights by character length so body text establishes the baseline even on short pages
        val bodyBaselineHeight = computeCharWeightedMedianHeight(sorted)

        val out = mutableListOf<ExtractedBlock>()
        var lastNorm = ""
        for (item in sorted) {
            val clean = item.text.replace(Regex("\\s+"), " ").trim()
            if (clean.length < 3) continue
            val norm = clean.lowercase()
            if (norm == lastNorm) continue
            lastNorm = norm

            val isHeading = bodyBaselineHeight > 0f &&
                item.medianLineHeight >= bodyBaselineHeight * 1.25f &&
                clean.length <= 120 &&
                !clean.endsWith('.')

            out += ExtractedBlock(
                id = out.size,
                text = clean,
                isHeading = isHeading,
                sourceTag = "ocr",
            )
        }
        return out
    }

    private fun computeCharWeightedMedianHeight(items: List<OcrBlockCandidate>): Float {
        val valid = items.filter { it.medianLineHeight > 0f }.sortedBy { it.medianLineHeight }
        if (valid.isEmpty()) return 0f
        val totalChars = valid.sumOf { it.text.length.coerceAtLeast(1) }
        val target = totalChars / 2
        var accum = 0
        for (item in valid) {
            accum += item.text.length.coerceAtLeast(1)
            if (accum >= target) return item.medianLineHeight
        }
        return valid.first().medianLineHeight
    }
}
