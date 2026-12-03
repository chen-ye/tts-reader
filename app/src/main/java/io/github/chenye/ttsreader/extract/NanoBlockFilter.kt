package io.github.chenye.ttsreader.extract

import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import io.github.chenye.ttsreader.model.ExtractedBlock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

sealed interface NanoFilterOutcome {
    data class Applied(val keptBlockIds: Set<Int>) : NanoFilterOutcome
    data class Unavailable(val reason: String) : NanoFilterOutcome
    data class Fallback(val reason: String) : NanoFilterOutcome
}

object NanoBlockFilter {

    private const val MAX_CHUNK_CHARS = 8_500 // Safely under ~3,000 Gemini Nano tokens
    private const val MAX_OUTPUT_TOKENS = 512

    private val systemPrompt = SystemInstruction(
        "You clean extracted reading articles. Given numbered text blocks [id] text, " +
            "output ONLY a JSON array of the integer IDs to KEEP for continuous spoken reading. " +
            "Keep the title, section headings, and article body paragraphs. " +
            "Drop cookie banners, navigation menus, subscribe prompts, related-article teasers, " +
            "social share bars, author bio footers, and ad labels. " +
            "Example output: [0, 1, 2, 4]",
    )

    suspend fun filterBlocks(blocks: List<ExtractedBlock>): NanoFilterOutcome = withContext(Dispatchers.Default) {
        if (blocks.size <= 2) {
            return@withContext NanoFilterOutcome.Fallback("Too few blocks to filter")
        }

        val model = runCatching { Generation.getClient() }.getOrElse { exc ->
            runCatching { Log.w(TAG, "Nano client init failed", exc) }.let { }
            return@withContext NanoFilterOutcome.Unavailable(exc.message ?: "Client init failed")
        }

        try {
            var status = model.checkStatus()
            runCatching { Log.d(TAG, "Nano checkStatus=$status") }.let { }
            if (status == FeatureStatus.DOWNLOADABLE) {
                var downloaded = false
                withTimeoutOrNull(8_000L) {
                    model.download().collect { dlStatus ->
                        runCatching { Log.d(TAG, "Nano download=$dlStatus") }.let { }
                        if (dlStatus is DownloadStatus.DownloadCompleted) {
                            downloaded = true
                        }
                    }
                }
                if (downloaded) {
                    status = model.checkStatus()
                    runCatching { Log.d(TAG, "Nano post-download status=$status") }.let { }
                }
            }
            if (status != FeatureStatus.AVAILABLE) {
                return@withContext NanoFilterOutcome.Unavailable("Nano status=$status")
            }

            val chunks = chunkBlocksForPrompt(blocks, MAX_CHUNK_CHARS)
            val keptIds = linkedSetOf<Int>()

            for (chunk in chunks) {
                val promptText = formatPromptChunk(chunk)
                // Always use explicit Builder constructors (no Kotlin DSL / $default synthetic helpers).
                val request = GenerateContentRequest.Builder(systemPrompt, TextPart(promptText)).apply {
                    temperature = 0.0f
                    topK = 1
                    candidateCount = 1
                    maxOutputTokens = MAX_OUTPUT_TOKENS
                }.build()

                val response = model.generateContent(request)
                val rawText = response.candidates.firstOrNull()?.text.orEmpty()
                val validIds = chunk.map { it.id }.toSet()
                val parsed = parseKeptIds(rawText, validIds)
                if (parsed == null) {
                    // If a chunk returns unusable/empty output (e.g., safety filter), keep that chunk deterministically
                    keptIds.addAll(validIds)
                } else {
                    keptIds.addAll(parsed)
                }
            }

            val keptCharCount = blocks.filter { it.id in keptIds }.sumOf { it.text.length }
            val totalCharCount = blocks.sumOf { it.text.length }.coerceAtLeast(1)
            // Guard against catastrophic over-pruning by the model
            if (keptIds.isEmpty() || (totalCharCount >= 200 && keptCharCount < totalCharCount * 0.20)) {
                return@withContext NanoFilterOutcome.Fallback("Over-pruned safety fallback")
            }

            NanoFilterOutcome.Applied(keptIds)
        } catch (e: GenAiException) {
            runCatching { Log.w(TAG, "Nano GenAiException(${e.errorCode}): ${e.message}", e) }.let { }
            NanoFilterOutcome.Fallback("GenAiException(${e.errorCode}): ${e.message}")
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Nano failure: ${t.message}", t) }.let { }
            NanoFilterOutcome.Fallback("${t::class.java.simpleName}: ${t.message}")
        } finally {
            runCatching { model.close() }.let { }
        }
    }

    internal fun chunkBlocksForPrompt(
        blocks: List<ExtractedBlock>,
        maxChunkChars: Int = MAX_CHUNK_CHARS,
    ): List<List<ExtractedBlock>> {
        if (blocks.isEmpty()) return emptyList()
        val chunks = mutableListOf<List<ExtractedBlock>>()
        var current = mutableListOf<ExtractedBlock>()
        var currentChars = 0

        for (block in blocks) {
            val formattedLen = block.text.length + 12
            if (current.isNotEmpty() && currentChars + formattedLen > maxChunkChars) {
                chunks += current
                current = mutableListOf()
                currentChars = 0
            }
            current += block
            currentChars += formattedLen
        }
        if (current.isNotEmpty()) {
            chunks += current
        }
        return chunks
    }

    internal fun formatPromptChunk(blocks: List<ExtractedBlock>): String {
        return buildString {
            appendLine("Select block IDs to KEEP as a JSON array of integers:")
            for (block in blocks) {
                val prefix = if (block.isHeading) "[${block.id}] (H) " else "[${block.id}] "
                append(prefix)
                appendLine(block.text.take(1_500))
            }
        }
    }

    internal fun parseKeptIds(
        responseText: String,
        validIds: Set<Int>,
    ): Set<Int>? {
        if (responseText.isBlank()) return null
        val arrayMatch = Regex("\\[([0-9,\\s]+)]").find(responseText)
        val targetSlice = arrayMatch?.groupValues?.get(1) ?: responseText
        val parsed = Regex("\\b\\d+\\b")
            .findAll(targetSlice)
            .mapNotNull { it.value.toIntOrNull() }
            .filter { it in validIds }
            .toSet()
        return if (parsed.isEmpty()) null else parsed
    }

    private const val TAG = "NanoBlockFilter"
}
