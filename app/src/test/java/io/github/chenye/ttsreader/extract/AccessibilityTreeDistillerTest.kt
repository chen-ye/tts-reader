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

    @Test
    fun assemblesChromeParagraphWithInlineClickableLinksAndLongWrappedText() {
        val chromeParagraph = DistillerNode(
            className = "android.view.View",
            chromeRole = "paragraph",
            isWebContent = true,
            bounds = RectBounds(48, 300, 1232, 620),
            children = listOf(
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    text = "A Democrat has flipped an",
                    bounds = RectBounds(48, 300, 720, 360),
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "link",
                    contentDescription = "Ohio",
                    isClickable = true,
                    bounds = RectBounds(725, 300, 840, 360),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Ohio",
                            bounds = RectBounds(725, 300, 840, 360),
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    text = "state house seat in a special election after election officials in the U.S.",
                    bounds = RectBounds(48, 364, 1232, 430),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    text = "county discovered more than two thousand uncounted early ballots during routine post-election verification checks across multiple precincts, " +
                        "marking a dramatic reversal in a closely watched legislative race that observers had previously assumed was settled by a narrow margin after certified county tallies were finalized.",
                    bounds = RectBounds(48, 434, 1232, 620),
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.widget.FrameLayout",
            viewIdResourceName = "com.android.chrome:id/action_bar_root",
            children = listOf(
                DistillerNode(
                    className = "android.webkit.WebView",
                    isWebContent = true,
                    bounds = RectBounds(0, 200, 1280, 2400),
                    children = listOf(chromeParagraph),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root), screenWidth = 1280, screenHeight = 2856)
        assertEquals(1, result.blocks.size)
        val text = result.blocks.first().text
        assertTrue(text.contains("A Democrat has flipped an Ohio state house seat"))
        assertEquals(1, Regex("\\bOhio\\b").findAll(text).count())
        assertTrue(text.contains("in the U.S. county discovered"))
        assertTrue(text.length > 400)
    }

    @Test
    fun preservesOffscreenWebViewParagraphsAcrossMultiSectionArticle() {
        val sectionOne = DistillerNode(
            className = "android.view.View",
            chromeRole = "region",
            isWebContent = true,
            bounds = RectBounds(0, 300, 1280, 2400),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "heading",
                    isHeading = true,
                    isWebContent = true,
                    bounds = RectBounds(48, 300, 1232, 420),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Democrat Flips State House Seat After Recount",
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "paragraph",
                    isWebContent = true,
                    bounds = RectBounds(48, 460, 1232, 700),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Opening paragraph visible on screen with enough prose to establish the lead of the story.",
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "paragraph",
                    isWebContent = true,
                    isVisibleToUser = false,
                    bounds = RectBounds(48, 2500, 1232, 2800),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Second offscreen paragraph using unclipped coordinates below the initial viewport fold.",
                            isVisibleToUser = false,
                        ),
                    ),
                ),
            ),
        )

        val sectionTwo = DistillerNode(
            className = "android.view.View",
            chromeRole = "region",
            isWebContent = true,
            isVisibleToUser = false,
            bounds = RectBounds(48, 3000, 1232, 5200),
            children = List(6) { idx ->
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "paragraph",
                    isWebContent = true,
                    isVisibleToUser = false,
                    bounds = RectBounds(48, 3000 + idx * 320, 1232, 3280 + idx * 320),
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Offscreen section two paragraph number $idx continues the reporting with detailed electoral analysis and certified vote counts.",
                            isVisibleToUser = false,
                        ),
                    ),
                )
            },
        )

        val relatedNoise = DistillerNode(
            className = "android.view.View",
            chromeRole = "complementary",
            viewIdResourceName = "related-stories",
            isWebContent = true,
            isVisibleToUser = false,
            bounds = RectBounds(48, 5300, 1232, 6000),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "paragraph",
                    isWebContent = true,
                    isVisibleToUser = false,
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "Read more related stories from our politics desk.",
                            isVisibleToUser = false,
                        ),
                    ),
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            bounds = RectBounds(0, 200, 1280, 2400),
            children = listOf(sectionOne, sectionTwo, relatedNoise),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root), screenWidth = 1280, screenHeight = 2856)
        assertEquals("Democrat Flips State House Seat After Recount", result.title)
        assertEquals(9, result.blocks.size)
        assertTrue(result.blocks.any { it.text.contains("Second offscreen paragraph") })
        assertTrue(result.blocks.any { it.text.contains("paragraph number 5") })
        assertTrue(result.blocks.none { it.text.contains("related stories") })
    }

    @Test
    fun prunesWebImageAltTextNodesFromArticleBody() {
        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.widget.Image",
                    chromeRole = "image",
                    contentDescription = "White statehouse",
                    isWebContent = true,
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "heading",
                    isHeading = true,
                    isWebContent = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "US Democrat flips Ohio house seat",
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "paragraph",
                    isWebContent = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            text = "A Democrat has flipped an Ohio state house seat after uncounted votes were found.",
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertTrue(result.blocks.none { it.text.contains("White statehouse") })
    }

    @Test
    fun stripsOpaqueUrlsAssetFilenamesZeroWidthSpacesAndCitationRoles() {
        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "article",
                    isWebContent = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "heading",
                            isHeading = true,
                            children = listOf(
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "link",
                                    contentDescription = "Copy link: Performance and memory improvements",
                                    isClickable = true,
                                ),
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    chromeRole = "staticText",
                                    text = "Performance and memory improvements",
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "paragraph",
                            children = listOf(
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    chromeRole = "staticText",
                                    text = "\u200BThe new pipeline processes input cleanly",
                                ),
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "docNoteRef",
                                    text = "[7]",
                                    isClickable = true,
                                ),
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    chromeRole = "staticText",
                                    text = "without leaking media URLs.",
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "link",
                            hasImage = true,
                            contentDescription = "https%3A%2F%2Fcdn.example.net%2Fpublic%2Fimages%2Fphoto_1920x1080.jpg",
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "paragraph",
                            children = listOf(
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    chromeRole = "staticText",
                                    text = "Hero_Banner_Photo_960x360 The prototype spacecraft sits in the cleanroom bay.",
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "paragraph",
                            children = listOf(
                                DistillerNode(
                                    className = "android.widget.TextView",
                                    chromeRole = "staticText",
                                    text = "otter-ground",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(3, result.blocks.size)
        assertEquals("Performance and memory improvements", result.blocks[0].text)
        assertTrue(result.blocks[0].isHeading)
        assertEquals("The new pipeline processes input cleanly without leaking media URLs.", result.blocks[1].text)
        assertEquals("The prototype spacecraft sits in the cleanroom bay.", result.blocks[2].text)
    }

    @Test
    fun joinsInlineCssDisplayLinksInsideProseWithoutSplittingSentences() {
        val bioContainer = DistillerNode(
            className = "android.view.View",
            chromeRole = "genericContainer",
            cssDisplay = "block",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "Eric is a senior editor covering aerospace policy and author of two books:",
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "link",
                    cssDisplay = "inline",
                    contentDescription = "Liftoff",
                    isClickable = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            cssDisplay = "inline",
                            text = "Liftoff",
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = ", about orbital startups; and",
                ),
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "link",
                    cssDisplay = "inline-block",
                    contentDescription = "Reentry",
                    isClickable = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.widget.TextView",
                            chromeRole = "staticText",
                            cssDisplay = "inline",
                            text = "Reentry",
                        ),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = ", on reusable booster development.",
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(bioContainer),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(1, result.blocks.size)
        assertEquals(
            "Eric is a senior editor covering aerospace policy and author of two books: Liftoff, about orbital startups; and Reentry, on reusable booster development.",
            result.blocks.first().text,
        )
    }

    @Test
    fun prunesHighLinkDensitySubContainersFormLandmarksAndTerminalSections() {
        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "article",
                    isWebContent = true,
                    children = listOf(
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "heading",
                            isHeading = true,
                            text = "Battery Recycling Advances",
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "paragraph",
                            text = "Hydrometallurgical recovery methods now reclaim over ninety-five percent of cathode metals from retired packs.",
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "form",
                            children = listOf(
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "paragraph",
                                    text = "Subscribe to receive notifications of new posts",
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "list",
                            children = listOf(
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "listItem",
                                    children = listOf(
                                        DistillerNode(chromeRole = "link", text = "Solar Grid Storage", isClickable = true),
                                    ),
                                ),
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "listItem",
                                    children = listOf(
                                        DistillerNode(chromeRole = "link", text = "Grid Inverters", isClickable = true),
                                    ),
                                ),
                                DistillerNode(
                                    className = "android.view.View",
                                    chromeRole = "listItem",
                                    children = listOf(
                                        DistillerNode(chromeRole = "link", text = "Heat Pumps", isClickable = true),
                                    ),
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "heading",
                            isHeading = true,
                            text = "Most read",
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "paragraph",
                            text = "1. Top unrelated story that should be pruned at terminal cutoff.",
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertEquals("Battery Recycling Advances", result.blocks[0].text)
        assertTrue(result.blocks[1].text.contains("Hydrometallurgical recovery methods"))
        assertFalse(result.collapsedSectionsDetected)
    }

    @Test
    fun detectsCollapsedAccordionSections() {
        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "main",
                    isWebContent = true,
                    children = listOf(
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "Jargon File"),
                        DistillerNode(
                            chromeRole = "paragraph",
                            text = "The Jargon File is a glossary and usage dictionary of slang used by computer programmers across early computing labs.",
                        ),
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "1975 to 1983"),
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "1983 to 1990"),
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "1990 and later"),
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "Impact and reception"),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertTrue(result.collapsedSectionsDetected)
    }
}
