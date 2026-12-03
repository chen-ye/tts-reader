package io.github.chenye.ttsreader.extract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityTreeDistillerTest {

    @Test
    fun prunesChromeControlsInvisibleAndZeroAreaNodes() {
        val root = DistillerNode(
            className = "android.widget.FrameLayout",
            children = listOf(
                DistillerNode(
                    className = "android.widget.Toolbar",
                    viewIdResourceName = "com.example:id/toolbar",
                    children = listOf(
                        DistillerNode(className = "android.widget.TextView", text = "Example App"),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.EditText",
                    text = "Search articles...",
                    isEditable = true,
                ),
                DistillerNode(
                    className = "android.widget.Button",
                    text = "Subscribe Now",
                    isClickable = true,
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    text = "Invisible promo banner that should never be read aloud.",
                    isVisibleToUser = false,
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    text = "Zero width node.",
                    bounds = RectBounds(0, 0, 0, 100),
                ),
                DistillerNode(
                    className = "android.widget.ScrollView",
                    viewIdResourceName = "com.example:id/article_content",
                    isScrollable = true,
                    bounds = RectBounds(0, 180, 1080, 2200),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            text = "Understanding Modern Compilers",
                            isHeading = true,
                            bounds = RectBounds(40, 200, 1040, 280),
                        ),
                        DistillerNode(
                            className = "android.widget.TextView",
                            text = "Modern optimizing compilers transform high-level abstractions into tight machine instructions without sacrificing safety.",
                            bounds = RectBounds(40, 300, 1040, 500),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertTrue(result.blocks[0].isHeading)
        assertEquals("Understanding Modern Compilers", result.blocks[0].text)
        assertFalse(result.blocks[1].isHeading)
        assertTrue(result.blocks[1].text.contains("Modern optimizing compilers"))
    }

    @Test
    fun collapsesSingleChildWrappersAndMergesInlineTextRuns() {
        val root = DistillerNode(
            className = "android.widget.FrameLayout",
            children = listOf(
                DistillerNode(
                    className = "android.widget.FrameLayout",
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.LinearLayout",
                            bounds = RectBounds(40, 300, 1040, 360),
                            children = listOf(
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    text = "Reading mode merges",
                                    bounds = RectBounds(40, 300, 420, 350),
                                ),
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    text = "inline spans into",
                                    bounds = RectBounds(430, 300, 740, 350),
                                    isClickable = true,
                                ),
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    text = "one clean sentence.",
                                    bounds = RectBounds(750, 300, 1040, 350),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(1, result.blocks.size)
        assertEquals("Reading mode merges inline spans into one clean sentence.", result.blocks.first().text)
    }

    @Test
    fun scoresProseContainerAboveLinkHeavyNavAndRepeatedBoilerplate() {
        val navSidebar = DistillerNode(
            className = "androidx.recyclerview.widget.RecyclerView",
            viewIdResourceName = "com.news:id/related_links",
            bounds = RectBounds(0, 1500, 1080, 2200),
            children = List(5) { idx ->
                DistillerNode(
                    className = "android.widget.LinearLayout",
                    isClickable = true,
                    bounds = RectBounds(0, 1500 + idx * 120, 1080, 1600 + idx * 120),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            text = "Sponsored link item number $idx with clickable teaser copy.",
                            isClickable = true,
                            bounds = RectBounds(20, 1510 + idx * 120, 900, 1560 + idx * 120),
                        ),
                        DistillerNode(
                            className = "android.widget.TextView",
                            text = "Read more",
                            isClickable = true,
                            bounds = RectBounds(910, 1510 + idx * 120, 1060, 1560 + idx * 120),
                        ),
                    ),
                )
            },
        )

        val articleBody = DistillerNode(
            className = "android.widget.ScrollView",
            viewIdResourceName = "com.news:id/story_body",
            isScrollable = true,
            bounds = RectBounds(0, 160, 1080, 1480),
            children = listOf(
                DistillerNode(
                    className = "android.widget.TextView",
                    viewIdResourceName = "com.news:id/headline",
                    text = "Solar Storage Reaches Grid Parity",
                    isHeading = true,
                    bounds = RectBounds(40, 180, 1040, 260),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    text = "Utility-scale battery installations doubled over the past twelve months, cutting peak evening curtailment across regional grids.",
                    bounds = RectBounds(40, 280, 1040, 480),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    text = "Engineers credit cheaper lithium-iron-phosphate cells and automated inverter dispatch software for the rapid drop in levelized cost.",
                    bounds = RectBounds(40, 500, 1040, 700),
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.widget.FrameLayout",
            children = listOf(articleBody, navSidebar),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals("Solar Storage Reaches Grid Parity", result.title)
        assertEquals(3, result.blocks.size)
        assertTrue(result.blocks.none { it.text.contains("Sponsored link") })
    }

    @Test
    fun deduplicatesConsecutiveAndMirroredParagraphs() {
        val paragraph = "This paragraph appears twice in some WebView accessibility implementations."
        val root = DistillerNode(
            className = "android.webkit.WebView",
            bounds = RectBounds(0, 100, 1080, 2200),
            children = listOf(
                DistillerNode(className = "android.view.View", text = paragraph),
                DistillerNode(className = "android.view.View", text = paragraph),
                DistillerNode(className = "android.view.View", text = "Second unique paragraph with real punctuation."),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertEquals(paragraph, result.blocks[0].text)
    }
}
