package io.github.chenye.ttsreader.extract

import android.util.Log
import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.ExtractionMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dankito.readability4j.Readability4J
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

object ShareUrlExtractor {

    private const val TAG = "ReaderExtract"
    private const val MAX_HTML_BYTES = 5 * 1024 * 1024L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Pixel) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("https?://[^\\s<>\"'\\])]+", RegexOption.IGNORE_CASE)

    private val unlikelyCandidatesRegex = Regex(
        "(?:^|[-_\\s])(?:ad|ads|advert|advertisement|promo|newsletter|subscribe|related|" +
            "most-read|most-viewed|disqus|comment|comments|social|share|cookie|consent|" +
            "video-player|skip-link|sidebar|navbox|mw-jump-link)(?:$|[-_\\s0-9])|" +
            "most[-_]?read|most[-_]?viewed|video[-_]?player|skip[-_]?link",
        RegexOption.IGNORE_CASE,
    )

    private val okMaybeCandidateRegex = Regex(
        "(?:^|[-_\\s])(?:article|body|column|content|main|story|post|entry)(?:$|[-_\\s0-9])",
        RegexOption.IGNORE_CASE,
    )

    private val protectedContainerTags = setOf("html", "body", "article", "main")
    private val titleSuffixRegex = Regex("\\s+(?:\\||-|–|—|::|•)\\s+[^|\\-–—•]{2,48}$")
    private val spaceBeforePunctRegex = Regex("\\s+([.,;:!?%\\)\\]}])")
    private val spaceAfterOpenBracketRegex = Regex("([\\(\\[\\{])\\s+")
    private val invisibleCharsRegex = Regex("[\\u200B\\u200C\\u200D\\uFEFF\\u00AD]")
    private val inlineReferenceLinkRegex = Regex("^\\[(?:\\d+|[a-z]|citation needed|note \\d+)]$", RegexOption.IGNORE_CASE)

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

    internal fun preCleanDocument(rawDoc: Document): Document {
        val doc = rawDoc.clone()
        doc.outputSettings().prettyPrint(false)

        doc.select(
            "aside, nav, footer, form, dialog, script, style, noscript, template, " +
                "[aria-hidden=true], [hidden], " +
                "[role=banner], [role=navigation], [role=complementary], [role=contentinfo], " +
                "[role=search], [role=dialog], [role=alertdialog], " +
                "sup.reference, [role=doc-noteref], [role=doc-backlink], a[href^=\"#cite\"], .mw-editsection",
        ).remove()

        val allElements = doc.select("*").toList()
        for (el in allElements) {
            if (el.parent() == null) continue
            val tag = el.tagName().lowercase(Locale.ROOT)
            if (tag in protectedContainerTags) continue
            val marker = buildString {
                val id = el.id()
                val cls = el.className()
                if (id.isNotBlank()) append(id)
                if (cls.isNotBlank()) {
                    if (isNotEmpty()) append(' ')
                    append(cls)
                }
            }
            if (marker.isNotEmpty() &&
                unlikelyCandidatesRegex.containsMatchIn(marker) &&
                !okMaybeCandidateRegex.containsMatchIn(marker)
            ) {
                el.remove()
            }
        }
        return doc
    }

    internal fun extractPreferredTitle(
        rawDoc: Document,
        readabilityTitle: String?,
        url: String,
    ): String {
        val ogTitle = rawDoc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?.takeIf { it.length >= 4 }
        val twitterTitle = rawDoc.selectFirst("meta[name=twitter:title]")?.attr("content")?.trim()
            ?.takeIf { it.length >= 4 }
        val articleH1 = (rawDoc.selectFirst("article h1") ?: rawDoc.selectFirst("main h1"))
            ?.let { extractNormalizedElementText(it, isCodePre = false) }
            ?.takeIf { it.length >= 4 }
        val docTitle = rawDoc.title().trim().takeIf { it.isNotEmpty() }

        val rawCandidate = ogTitle
            ?: articleH1
            ?: twitterTitle
            ?: readabilityTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: docTitle
            ?: hostFromUrl(url)

        return stripTitleSuffix(rawCandidate).ifBlank { hostFromUrl(url) }
    }

    internal fun stripTitleSuffix(rawTitle: String): String {
        var current = rawTitle
            .replace(invisibleCharsRegex, "")
            .replace('\u00A0', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        repeat(2) {
            val match = titleSuffixRegex.find(current) ?: return@repeat
            val prefix = current.substring(0, match.range.first).trim()
            val wordCount = prefix.split(' ').count { it.isNotEmpty() }
            if (prefix.length >= 8 && (wordCount >= 2 || prefix.length >= 15)) {
                current = prefix
            } else {
                return@repeat
            }
        }
        return current
    }

    fun parseHtmlToDocument(
        url: String,
        html: String,
    ): ExtractedDocument {
        val startNs = System.nanoTime()
        val rawDoc = Jsoup.parse(html, url)
        val cleanedDoc = preCleanDocument(rawDoc)
        val cleanedHtml = cleanedDoc.outerHtml()

        val readability = Readability4J(url, cleanedHtml)
        val article = readability.parse()

        val title = extractPreferredTitle(
            rawDoc = rawDoc,
            readabilityTitle = article.title,
            url = url,
        )

        val rawBlocks = mutableListOf<ExtractedBlock>()
        val seenNorm = mutableSetOf<String>()
        val seenCaptions = mutableSetOf<String>()

        fun addBlock(text: String, isHeading: Boolean, tag: String?) {
            val isCode = tag == "pre"
            val cleaned = if (isHeading) {
                AccessibilityTreeDistiller.cleanHeadingText(text)
            } else {
                AccessibilityTreeDistiller.cleanProseString(
                    text,
                    preserveCodeTokens = isCode,
                    isStandaloneBlock = true,
                )
            }
            if (cleaned.isEmpty()) return
            if (!isHeading && !isCode && cleaned.length < 15) return
            val norm = cleaned.lowercase(Locale.ROOT)
            if (!seenNorm.add(norm)) return
            rawBlocks += ExtractedBlock(
                id = rawBlocks.size,
                text = cleaned,
                isHeading = isHeading,
                sourceTag = tag,
            )
        }

        addBlock(title, isHeading = true, tag = "title")

        val readabilityRoot: Element? = article.articleContent
        val contentRoot: Element? = selectBestContentRoot(readabilityRoot, cleanedDoc)
        if (contentRoot != null) {
            // Ensure no leftover citation/edit chrome survives inside fallback body or Readability output
            contentRoot.select(
                "sup.reference, [role=doc-noteref], [role=doc-backlink], a[href^=\"#cite\"], .mw-editsection",
            ).remove()

            val blockElements = contentRoot.select("h1, h2, h3, h4, h5, h6, p, li, blockquote, pre, figcaption")
            if (blockElements.isNotEmpty()) {
                for (el in blockElements) {
                    val tagName = el.tagName().lowercase(Locale.ROOT)
                    if (tagName != "figcaption" && el.parents().any { it.tagName().equals("figcaption", ignoreCase = true) }) {
                        continue
                    }
                    if (tagName != "pre" && el.parents().any { it.tagName().equals("pre", ignoreCase = true) }) {
                        continue
                    }

                    val isHeading = tagName.startsWith("h")
                    if (!isHeading && tagName != "figcaption" && tagName != "pre") {
                        val hasNestedBlocks = el.select("p, blockquote, h1, h2, h3, h4, h5, h6, pre").any { it !== el }
                        if (hasNestedBlocks) continue
                    }

                    val extractedText = if (tagName == "li" && el.select("> ul, > ol").isNotEmpty()) {
                        extractListItemOwnText(el)
                    } else {
                        extractNormalizedElementText(el, isCodePre = tagName == "pre")
                    }

                    if (tagName == "figcaption") {
                        val normCap = extractedText.lowercase(Locale.ROOT)
                        if (normCap.isEmpty() || !seenCaptions.add(normCap)) continue
                        // Avoid duplicating if sub-caption or identical phrase was just added as previous block
                        val prevNorm = rawBlocks.lastOrNull()?.text?.lowercase(Locale.ROOT)
                        if (prevNorm != null && (normCap == prevNorm || normCap.contains(prevNorm))) {
                            if (normCap.length > prevNorm.length && rawBlocks.lastOrNull()?.sourceTag == "figcaption") {
                                rawBlocks[rawBlocks.lastIndex] = rawBlocks.last().copy(text = extractedText)
                            }
                            continue
                        }
                    }

                    addBlock(extractedText, isHeading = isHeading, tag = tagName)
                }
            } else {
                val fallbackText = article.textContent ?: contentRoot.text()
                SentenceSplitter.splitPlainTextToBlocks(fallbackText).forEach { block ->
                    addBlock(block.text, isHeading = block.isHeading, tag = "text")
                }
            }
        }

        val blocks = AccessibilityTreeDistiller.pruneTerminalSectionsAndCarousels(rawBlocks)
        val durationMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val sentences = SentenceSplitter.splitBlocks(blocks).size
        val words = blocks.sumOf { block ->
            block.text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        }
        runCatching {
            Log.d(
                TAG,
                "method=${ExtractionMethod.SHARED_URL.name} durationMs=$durationMs blocks=${blocks.size} sentences=$sentences words=$words collapsed=false",
            )
        }.let { }

        return ExtractedDocument(
            title = title,
            sourceLabel = hostFromUrl(url),
            sourceUrl = url,
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = blocks,
        )
    }

    internal fun selectBestContentRoot(
        readabilityRoot: Element?,
        cleanedDoc: Document,
    ): Element? {
        if (readabilityRoot == null) return cleanedDoc.body()

        val readabilityProseChars = readabilityRoot.select("p, blockquote")
            .sumOf { it.text().trim().length }

        // Look for an explicit <article> or <main> container in the pre-cleaned DOM
        // that holds substantially more real article prose (e.g., when a mid-article ad/video
        // splits an <article> into multiple sibling prose divs and Readability scores only one div).
        val semanticCandidates = cleanedDoc.select("article, main, [role=article]")
        var bestSemantic: Element? = null
        var bestSemanticChars = 0

        for (candidate in semanticCandidates) {
            val paragraphs = candidate.select("p, blockquote")
                .filter { p -> p.parents().none { it.tagName().equals("figcaption", ignoreCase = true) } }
            val multiSentenceCount = paragraphs.count { p ->
                val len = p.text().trim().length
                len >= 80 && (p.text().contains('.') || p.text().contains('!') || p.text().contains('?'))
            }
            val totalPChars = paragraphs.sumOf { it.text().trim().length }
            if (multiSentenceCount < 3 || totalPChars < readabilityProseChars * 1.45 || totalPChars - readabilityProseChars < 400) {
                continue
            }
            val avgLen = totalPChars.toDouble() / paragraphs.size.coerceAtLeast(1).toDouble()
            val totalTextLen = candidate.text().trim().length.coerceAtLeast(1)
            val linkTextLen = candidate.select("a").sumOf { it.text().trim().length }
            val linkRatio = linkTextLen.toDouble() / totalTextLen.toDouble()
            if (avgLen >= 70.0 && linkRatio < 0.45 && totalPChars > bestSemanticChars) {
                bestSemantic = candidate
                bestSemanticChars = totalPChars
            }
        }

        return bestSemantic ?: readabilityRoot
    }

    private fun extractListItemOwnText(li: Element): String {
        val sb = StringBuilder()
        for (child in li.childNodes()) {
            if (child is Element && child.tagName().lowercase(Locale.ROOT) in setOf("ul", "ol")) {
                continue
            }
            appendNormalizedNodeText(child, sb, isCodePre = false)
        }
        return normalizeExtractedSpacing(sb.toString(), isCodePre = false)
    }

    internal fun extractNormalizedElementText(el: Element, isCodePre: Boolean): String {
        val sb = StringBuilder()
        appendNormalizedNodeText(el, sb, isCodePre = isCodePre)
        return normalizeExtractedSpacing(sb.toString(), isCodePre = isCodePre)
    }

    private fun appendNormalizedNodeText(node: Node, sb: StringBuilder, isCodePre: Boolean) {
        when (node) {
            is TextNode -> {
                val raw = node.wholeText
                    .replace(invisibleCharsRegex, "")
                    .replace('\u00A0', ' ')
                if (raw.isNotEmpty()) {
                    sb.append(raw)
                }
            }
            is Element -> {
                val tag = node.tagName().lowercase(Locale.ROOT)
                if (tag == "br") {
                    if (sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
                    return
                }
                if (tag == "sup" && inlineReferenceLinkRegex.matches(node.text().trim())) {
                    return
                }
                for (child in node.childNodes()) {
                    appendNormalizedNodeText(child, sb, isCodePre = isCodePre || tag == "pre" || tag == "code")
                }
            }
        }
    }

    private fun normalizeExtractedSpacing(raw: String, isCodePre: Boolean): String {
        var text = raw
            .replace(invisibleCharsRegex, "")
            .replace('\u00A0', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return ""
        if (!isCodePre) {
            text = text
                .replace(spaceBeforePunctRegex, "$1")
                .replace(spaceAfterOpenBracketRegex, "$1")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
        return text
    }

    private fun hostFromUrl(url: String): String {
        return runCatching {
            URI(url).host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: "Web Article"
    }
}
