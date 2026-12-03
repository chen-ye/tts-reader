package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.ExtractionMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dankito.readability4j.Readability4J
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

object ShareUrlExtractor {

    private const val MAX_HTML_BYTES = 5 * 1024 * 1024L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("https?://[^\\s<>\"'\\])]+", RegexOption.IGNORE_CASE)

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun extractFirstHttpUrl(rawText: String): String? {
        val match = urlRegex.find(rawText) ?: return null
        return match.value.trimEnd('.', ',', ';', ')', ']')
    }

    suspend fun fetchAndExtract(url: String): ExtractedDocument = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} ${response.message}")
            }
            val body = response.body
            val contentLength = body.contentLength()
            if (contentLength > MAX_HTML_BYTES) {
                throw IOException("Page too large (${contentLength / 1024} KB)")
            }
            val bytes = body.source().use { source ->
                source.request(MAX_HTML_BYTES + 1)
                val buffer = source.buffer
                if (buffer.size > MAX_HTML_BYTES) {
                    throw IOException("Page exceeds 5 MB limit")
                }
                buffer.readByteArray()
            }
            val html = bytes.toString(Charsets.UTF_8)
            val finalUrl = response.request.url.toString()
            parseHtmlToDocument(finalUrl, html)
        }
    }

    fun parseHtmlToDocument(
        url: String,
        html: String,
    ): ExtractedDocument {
        val readability = Readability4J(url, html)
        val article = readability.parse()

        val title = article.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: Jsoup.parse(html, url).title().trim().ifEmpty { hostFromUrl(url) }

        val blocks = mutableListOf<ExtractedBlock>()
        val seenNorm = mutableSetOf<String>()

        fun addBlock(text: String, isHeading: Boolean, tag: String?) {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return
            if (!isHeading && clean.length < 15) return
            val norm = clean.lowercase(Locale.ROOT)
            if (!seenNorm.add(norm)) return
            blocks += ExtractedBlock(
                id = blocks.size,
                text = clean,
                isHeading = isHeading,
                sourceTag = tag,
            )
        }

        addBlock(title, isHeading = true, tag = "title")

        val contentRoot: Element? = article.articleContent ?: Jsoup.parse(html, url).body()
        if (contentRoot != null) {
            val blockElements = contentRoot.select("h1, h2, h3, h4, h5, h6, p, li, blockquote, pre")
            if (blockElements.isNotEmpty()) {
                for (el in blockElements) {
                    val tagName = el.tagName().lowercase(Locale.ROOT)
                    val isHeading = tagName.startsWith("h")
                    // Avoid double-emitting parent block if it wraps child paragraphs
                    if (!isHeading && el.select("> p, > blockquote").isNotEmpty()) continue
                    addBlock(el.text(), isHeading = isHeading, tag = tagName)
                }
            } else {
                val fallbackText = article.textContent ?: contentRoot.text()
                SentenceSplitter.splitPlainTextToBlocks(fallbackText).forEach { block ->
                    addBlock(block.text, isHeading = block.isHeading, tag = "text")
                }
            }
        }

        return ExtractedDocument(
            title = title,
            sourceLabel = hostFromUrl(url),
            sourceUrl = url,
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = blocks,
        )
    }

    private fun hostFromUrl(url: String): String {
        return runCatching {
            URI(url).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "Web Article"
    }
}
