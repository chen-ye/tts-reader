package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.service.AccessibilityNodeSnapshotter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareUrlExtractorTest {

    @Test
    fun preCleansMidArticleVideoAndAdSplitsWithoutTruncatingMultiPartArticle() {
        val html = """
            <html>
              <head>
                <title>Otters in Orbit – Tech Magazine</title>
                <meta property="og:title" content="After seven years, a spacecraft company is releasing its Otters into the wild" />
              </head>
              <body>
                <header role="banner"><nav><a href="/">Home</a><a href="/space">Space</a></nav></header>
                <article>
                  <h1>After seven years, a spacecraft company is releasing its Otters into the wild</h1>
                  <div class="layout-block">
                    <div class="post-content post-content-double">
                      <p>First half paragraph one introduces the engineering team and their orbital servicing vision.</p>
                      <div class="ad-slot"><span>ADVERTISING</span></div>
                      <div class="video-player-wrapper" aria-hidden="true"><p>Unable to play media.</p></div>
                      <p>First half paragraph two explains why orbital debris mitigation matters for low-Earth constellations.</p>
                      <p>First half paragraph three gives detailed orbital mechanics context and spacecraft mass estimates.</p>
                    </div>
                  </div>
                  <aside class="promo-callout"><h3>Featured Video</h3><p>Watch an unrelated gaming video teaser.</p></aside>
                  <div class="layout-block">
                    <div class="post-content post-content-double">
                      <h2>A long and winding road</h2>
                      <p>Second half paragraph one covers early spacecraft demonstrations and thruster recovery tests across multiple test flights.</p>
                      <p>Second half paragraph two concludes with upcoming rendezvous and docking milestones for commercial orbital servicing missions.</p>
                      <p>Second half paragraph three adds final engineering quotes from the founders about preparing the next fleet of spacecraft.</p>
                    </div>
                  </div>
                  <section class="related-stories">
                    <h3>Most Read</h3>
                    <ul>
                      <li><a href="/1">1. Unrelated top story headline</a></li>
                      <li><a href="/2">2. Another unrelated story headline</a></li>
                    </ul>
                  </section>
                </article>
                <footer role="contentinfo"><p>Copyright 2026</p></footer>
              </body>
            </html>
        """.trimIndent()

        val doc = ShareUrlExtractor.parseHtmlToDocument("https://example.org/space/otters", html)
        assertEquals(
            "After seven years, a spacecraft company is releasing its Otters into the wild",
            doc.title,
        )
        assertTrue(doc.blocks.any { it.text.contains("First half paragraph one") })
        assertTrue(doc.blocks.any { it.text.contains("First half paragraph two") })
        assertTrue(doc.blocks.any { it.isHeading && it.text == "A long and winding road" })
        assertTrue(doc.blocks.any { it.text.contains("Second half paragraph two") })
        assertTrue(doc.blocks.none { it.text.contains("Unable to play media") })
        assertTrue(doc.blocks.none { it.text.contains("Unrelated top story") })
        assertTrue(doc.blocks.none { it.text.contains("Copyright 2026") })
    }

    @Test
    fun okMaybeCandidateProtectsArticleBodyWithCommentOrShareClass() {
        val html = """
            <html>
              <head><title>Protected Container Test | News</title></head>
              <body>
                <div class="article-content with-share-buttons">
                  <h1>Protected Container Test</h1>
                  <p>This main article paragraph sits inside a container whose class name mentions share buttons.</p>
                  <p>Readability pre-cleaning must preserve it because article and content are okMaybeItsACandidate tokens.</p>
                </div>
                <div class="share-widget">
                  <p>Share this story on social networks today.</p>
                </div>
              </body>
            </html>
        """.trimIndent()

        val doc = ShareUrlExtractor.parseHtmlToDocument("https://example.org/post", html)
        assertEquals("Protected Container Test", doc.title)
        assertTrue(doc.blocks.any { it.text.contains("main article paragraph sits inside") })
        assertTrue(doc.blocks.none { it.text.contains("Share this story on social networks") })
    }

    @Test
    fun preservesHeadingsCodeBlocksNormalizesInlinePunctuationAndDeduplicatesFigcaption() {
        val html = """
            <html>
              <head>
                <title>Rust Compiler Notes | Engineering Blog</title>
                <meta property="og:title" content="Rust Compiler Notes" />
              </head>
              <body>
                <article>
                  <h1>Rust Compiler Notes</h1>
                  <p>Use <code>cargo check</code> , or run <a href="/docs">the CLI tool</a> . References<sup class="reference"><a href="#cite_note-1">[1]</a></sup> should not leak.</p>
                  <h2>Try the toolchain<span class="mw-editsection">[edit]</span></h2>
                  <pre><code>npm install tsrs npx tsrs</code></pre>
                  <figure>
                    <img src="diagram.png" alt="architecture" />
                    <figcaption>
                      <p>The orbital servicing spacecraft during ground integration.</p>
                      <p>Credit: Flight Systems Team</p>
                    </figcaption>
                  </figure>
                  <blockquote><p>Fast feedback loops keep large codebases maintainable over years of active work.</p></blockquote>
                  <h2>References</h2>
                  <ol>
                    <li><a href="#cite_ref-1">^</a> First reference citation entry that should be pruned.</li>
                  </ol>
                  <h2>External links</h2>
                  <ul><li><a href="https://example.org">Official project portal</a></li></ul>
                </article>
              </body>
            </html>
        """.trimIndent()

        val doc = ShareUrlExtractor.parseHtmlToDocument("https://example.org/blog/compiler", html)
        assertEquals("Rust Compiler Notes", doc.title)
        val joined = doc.blocks.joinToString("\n") { it.text }
        assertTrue(joined.contains("Use cargo check, or run the CLI tool."))
        assertFalse(joined.contains("[1]"))
        assertFalse(joined.contains("[edit]"))
        assertTrue(doc.blocks.any { it.sourceTag == "pre" && it.text.contains("npm install tsrs npx tsrs") })
        assertEquals(1, doc.blocks.count { it.text.contains("ground integration") })
        assertTrue(doc.blocks.any { it.text.contains("Fast feedback loops") })
        assertTrue(doc.blocks.none { it.text.equals("References", ignoreCase = true) })
        assertTrue(doc.blocks.none { it.text.contains("First reference citation") })
        assertTrue(doc.blocks.none { it.text.contains("Official project portal") })
    }

    @Test
    fun keepsScientificDiscussionWhileSkippingMidArticleCarousel() {
        val html = """
            <html>
              <head><title>Animal Signal Study | Journal</title></head>
              <body>
                <article>
                  <h1>Animal Signal Study</h1>
                  <h2>Abstract</h2>
                  <p>Domestic animals respond reliably to gentle visual cues across repeated controlled household trials.</p>
                  <section>
                    <h2>Similar content being viewed by others</h2>
                    <p>Short related teaser one</p>
                  </section>
                  <h2>Introduction</h2>
                  <p>Companion species adapt their behavior over long periods of close interaction with human caregivers in domestic settings.</p>
                  <p>Prior observational studies documented vocal and postural cues, whereas subtle facial signals received less experimental attention.</p>
                  <h2>Discussion</h2>
                  <p>This study provides experimental evidence that slow blinking functions as a positive communicative signal between cats and humans across unfamiliar settings.</p>
                  <p>Approach-avoidance assays further indicate that neutral expressions evoke lower approach propensity than deliberate eye-narrowing sequences.</p>
                </article>
              </body>
            </html>
        """.trimIndent()

        val doc = ShareUrlExtractor.parseHtmlToDocument("https://example.org/paper", html)
        assertEquals("Animal Signal Study", doc.title)
        assertTrue(doc.blocks.none { it.text.contains("Similar content being viewed") })
        assertTrue(doc.blocks.any { it.isHeading && it.text == "Introduction" })
        assertTrue(doc.blocks.any { it.isHeading && it.text == "Discussion" })
        assertTrue(doc.blocks.any { it.text.contains("Approach-avoidance assays further indicate") })
    }

    @Test
    fun prefersOgTitleAndArticleH1AndStripsSiteSuffixes() {
        assertEquals(
            "Jargon File",
            ShareUrlExtractor.stripTitleSuffix("Jargon File - Online Encyclopedia"),
        )
        assertEquals(
            "Policy debate over industrial trade rules",
            ShareUrlExtractor.stripTitleSuffix("Policy debate over industrial trade rules | World Politics"),
        )
        assertEquals(
            "Valve Review: Gimmick or Game-Changer?",
            ShareUrlExtractor.stripTitleSuffix("Valve Review: Gimmick or Game-Changer? – Cycling Journal"),
        )
    }

    @Test
    fun normalizesBrowserUrlAndRejectsInvalidOmniboxText() {
        assertEquals(
            "https://example.org/wiki/Jargon_File",
            AccessibilityNodeSnapshotter.normalizeBrowserUrl("example.org/wiki/Jargon_File"),
        )
        assertEquals(
            "https://blog.example.com/rust-port/#why-rust",
            AccessibilityNodeSnapshotter.normalizeBrowserUrl("https://blog.example.com/rust-port/#why-rust"),
        )
        assertNull(AccessibilityNodeSnapshotter.normalizeBrowserUrl("Search or type web address"))
        assertNull(AccessibilityNodeSnapshotter.normalizeBrowserUrl("chrome://newtab"))
        assertNull(AccessibilityNodeSnapshotter.normalizeBrowserUrl("about:blank"))
        assertNull(AccessibilityNodeSnapshotter.normalizeBrowserUrl("just words"))
    }
}
