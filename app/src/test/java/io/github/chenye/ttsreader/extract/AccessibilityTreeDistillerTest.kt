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

    @Test
    fun unblocksComposeViewFactoryHolderWebViewWhilePruningEmptyPanesAndInvisibleNativeSubtrees() {
        val hiddenListPane = DistillerNode(
            className = "android.view.View",
            viewIdResourceName = "me.ash.reader:id/list_pane",
            bounds = RectBounds(0, 0, 0, 0),
            isVisibleToUser = true,
            children = listOf(
                DistillerNode(
                    className = "androidx.compose.ui.viewinterop.ViewFactoryHolder",
                    isVisibleToUser = false,
                    bounds = RectBounds(0, 0, 0, 0),
                    children = listOf(
                        DistillerNode(
                            className = "android.webkit.WebView",
                            isWebContent = true,
                            bounds = RectBounds(0, 0, 0, 0),
                            children = listOf(
                                DistillerNode(
                                    chromeRole = "paragraph",
                                    isWebContent = true,
                                    text = "Collapsed zero-dp list pane web content that must stay pruned.",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val hiddenNativeSubtree = DistillerNode(
            className = "android.view.View",
            isVisibleToUser = false,
            bounds = RectBounds(0, 200, 1080, 800),
            children = listOf(
                DistillerNode(
                    className = "android.widget.TextView",
                    isVisibleToUser = false,
                    text = "Invisible native drawer item that has no WebView descendant.",
                    bounds = RectBounds(40, 220, 1000, 300),
                ),
            ),
        )

        val emptyBoundsWebViewWrapper = DistillerNode(
            className = "androidx.compose.ui.viewinterop.ViewFactoryHolder",
            isVisibleToUser = false,
            bounds = RectBounds(0, 200, 1080, 2200),
            children = listOf(
                DistillerNode(
                    className = "android.webkit.WebView",
                    isWebContent = true,
                    bounds = RectBounds(0, 200, 0, 200),
                    children = listOf(
                        DistillerNode(
                            chromeRole = "paragraph",
                            isWebContent = true,
                            text = "Exiting empty-bounds WebView content that must stay pruned.",
                        ),
                    ),
                ),
            ),
        )

        val readYouComposeRoot = DistillerNode(
            className = "androidx.compose.ui.platform.AndroidComposeView",
            bounds = RectBounds(0, 0, 1080, 2400),
            children = listOf(
                hiddenListPane,
                hiddenNativeSubtree,
                emptyBoundsWebViewWrapper,
                DistillerNode(
                    className = "android.view.View",
                    viewIdResourceName = "ReadingPage",
                    bounds = RectBounds(0, 100, 1080, 2400),
                    children = listOf(
                        DistillerNode(
                            className = "android.view.View",
                            isScrollable = true,
                            bounds = RectBounds(0, 100, 1080, 2400),
                            children = listOf(
                                DistillerNode(
                                    className = "androidx.compose.ui.viewinterop.ViewFactoryHolder",
                                    isVisibleToUser = false,
                                    text = "Hidden ViewFactoryHolder wrapper label",
                                    bounds = RectBounds(0, 180, 1080, 2320),
                                    children = listOf(
                                        DistillerNode(
                                            className = "android.widget.TextView",
                                            isVisibleToUser = false,
                                            text = "Invisible sibling inside ViewFactoryHolder.",
                                            bounds = RectBounds(0, 180, 1080, 240),
                                        ),
                                        DistillerNode(
                                            className = "android.webkit.WebView",
                                            isVisibleToUser = true,
                                            isWebContent = true,
                                            bounds = RectBounds(0, 180, 1080, 2320),
                                            children = listOf(
                                                DistillerNode(
                                                    className = "android.view.View",
                                                    chromeRole = "rootWebArea",
                                                    isWebContent = true,
                                                    children = listOf(
                                                        DistillerNode(
                                                            className = "android.view.View",
                                                            chromeRole = "main",
                                                            isWebContent = true,
                                                            children = listOf(
                                                                DistillerNode(
                                                                    className = "android.view.View",
                                                                    chromeRole = "article",
                                                                    isWebContent = true,
                                                                    children = listOf(
                                                                        DistillerNode(
                                                                            chromeRole = "heading",
                                                                            isHeading = true,
                                                                            text = "ReadYou Compose Article Title",
                                                                        ),
                                                                        DistillerNode(
                                                                            chromeRole = "paragraph",
                                                                            text = "Compose ViewFactoryHolder marks itself invisible to accessibility while hosting a visible WebView child.",
                                                                        ),
                                                                    ),
                                                                ),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(readYouComposeRoot))
        assertEquals("ReadYou Compose Article Title", result.title)
        assertEquals(2, result.blocks.size)
        assertEquals(
            "Compose ViewFactoryHolder marks itself invisible to accessibility while hosting a visible WebView child.",
            result.blocks[1].text,
        )
        assertTrue(result.blocks.none { it.text.contains("Collapsed zero-dp") })
        assertTrue(result.blocks.none { it.text.contains("Invisible native drawer") })
        assertTrue(result.blocks.none { it.text.contains("Exiting empty-bounds") })
        assertTrue(result.blocks.none { it.text.contains("Hidden ViewFactoryHolder") })
        assertTrue(result.blocks.none { it.text.contains("Invisible sibling inside") })
    }

    @Test
    fun mergeInlineRunsDoesNotPromoteLinkRoleOntoNonLinkProseBlocks() {
        val leadingLinkDiv1 = DistillerNode(
            className = "android.view.View",
            chromeRole = "genericContainer",
            cssDisplay = "block",
            isWebContent = true,
            bounds = RectBounds(40, 200, 1040, 280),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "link",
                    cssDisplay = "inline",
                    isClickable = true,
                    bounds = RectBounds(40, 200, 130, 240),
                    children = listOf(
                        DistillerNode(chromeRole = "staticText", text = "Alice"),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = " wrote a short note.",
                    bounds = RectBounds(136, 200, 500, 240),
                ),
            ),
        )

        val leadingLinkDiv2 = DistillerNode(
            className = "android.view.View",
            chromeRole = "genericContainer",
            cssDisplay = "block",
            isWebContent = true,
            bounds = RectBounds(40, 300, 1040, 380),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "link",
                    cssDisplay = "inline",
                    isClickable = true,
                    bounds = RectBounds(40, 300, 110, 340),
                    children = listOf(
                        DistillerNode(chromeRole = "staticText", text = "Bob"),
                    ),
                ),
                DistillerNode(
                    className = "android.widget.TextView",
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = " replied to it.",
                    bounds = RectBounds(116, 300, 420, 340),
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "genericContainer",
                    isWebContent = true,
                    children = listOf(
                        leadingLinkDiv1,
                        DistillerNode(chromeRole = "heading", isHeading = true, text = "Follow-up"),
                        leadingLinkDiv2,
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(3, result.blocks.size)
        assertEquals("Alice wrote a short note.", result.blocks[0].text)
        assertEquals("Follow-up", result.blocks[1].text)
        assertEquals("Bob replied to it.", result.blocks[2].text)
    }

    @Test
    fun joinsBionicReadingIntraWordInlineRunsWithoutMidWordSpaces() {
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
                            chromeRole = "paragraph",
                            isWebContent = true,
                            bounds = RectBounds(48, 300, 900, 360),
                            children = listOf(
                                DistillerNode(
                                    className = "android.view.View",
                                    cssDisplay = "inline",
                                    bounds = RectBounds(48, 300, 185, 350),
                                    children = listOf(
                                        DistillerNode(
                                            className = "android.view.View",
                                            cssDisplay = "inline",
                                            bounds = RectBounds(48, 300, 92, 350),
                                            children = listOf(
                                                DistillerNode(
                                                    chromeRole = "staticText",
                                                    text = "Re",
                                                    bounds = RectBounds(48, 300, 92, 350),
                                                ),
                                            ),
                                        ),
                                        DistillerNode(
                                            className = "android.view.View",
                                            cssDisplay = "inline",
                                            bounds = RectBounds(92, 300, 185, 350),
                                            children = listOf(
                                                DistillerNode(
                                                    chromeRole = "staticText",
                                                    text = "adYou",
                                                    bounds = RectBounds(92, 300, 185, 350),
                                                ),
                                            ),
                                        ),
                                    ),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = " formats ",
                                    bounds = RectBounds(185, 300, 320, 350),
                                ),
                                DistillerNode(
                                    className = "android.view.View",
                                    cssDisplay = "inline",
                                    bounds = RectBounds(320, 300, 440, 350),
                                    children = listOf(
                                        DistillerNode(
                                            chromeRole = "staticText",
                                            text = "Bio",
                                            bounds = RectBounds(320, 300, 368, 350),
                                        ),
                                        DistillerNode(
                                            chromeRole = "staticText",
                                            text = "nic",
                                            bounds = RectBounds(367, 300, 440, 350),
                                        ),
                                    ),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = " ",
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = "words.",
                                    bounds = RectBounds(440, 300, 560, 350),
                                ),
                            ),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            chromeRole = "genericContainer",
                            cssDisplay = "block",
                            isWebContent = true,
                            bounds = RectBounds(48, 400, 900, 460),
                            children = listOf(
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "Sp",
                                    bounds = RectBounds(48, 400, 88, 450),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "lit",
                                    bounds = RectBounds(88, 400, 140, 450),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = " ",
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "runs",
                                    bounds = RectBounds(150, 400, 230, 450),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "stay",
                                    bounds = RectBounds(238, 400, 310, 450),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "clear.",
                                    bounds = RectBounds(318, 400, 410, 450),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertEquals("ReadYou formats Bionic words.", result.blocks[0].text)
        assertEquals("Split runs stay clear.", result.blocks[1].text)
    }

    @Test
    fun negativeIdRegexAnchorsAdTokensWithoutCollidingOnLegitimateWords() {
        val benignIds = listOf(
            "com.example:id/read_more",
            "com.example:id/lead_body",
            "com.example:id/thread_content",
            "com.example:id/head_section",
            "com.example:id/feeds_list",
            "com.example:id/header",
            "com.example:id/shadow",
            "com.example:id/loader",
            "com.example:id/readMore",
            "com.example:id/threadContent",
            "com.example:id/headSection",
            "com.example:id/ADDRESS_FIELD",
            "com.example:id/ADAPTER_CONTAINER",
            "com.example:id/ADMIN_SECTION",
            "com.example:id/read_view",
            "com.example:id/head_container",
        )
        val adIds = listOf(
            "com.example:id/ad_banner",
            "com.example:id/ads_box",
            "com.example:id/top-ad",
            "com.example:id/ad-slot",
            "com.example:id/google_ads",
            "com.example:id/adBanner",
            "com.example:id/topAd",
            "com.example:id/googleAds",
            "com.example:id/ADSHeader",
            "com.example:id/ADHeader",
            "com.example:id/ad_view",
            "com.example:id/ad_container",
        )

        for (benignId in benignIds) {
            val mainArticle = DistillerNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = "com.example:id/article_content",
                bounds = RectBounds(0, 120, 1080, 1300),
                children = List(6) { idx ->
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Main article paragraph $idx with detailed engineering reporting and proper punctuation.",
                    )
                },
            )
            val benignSection = DistillerNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = benignId,
                bounds = RectBounds(0, 1320, 1080, 1700),
                children = listOf(
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Legitimate prose inside $benignId with complete sentences.",
                    ),
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Second sentence block inside $benignId for sibling merge check.",
                    ),
                ),
            )
            val adSection = DistillerNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = "com.example:id/top-ad",
                bounds = RectBounds(0, 1720, 1080, 2100),
                children = listOf(
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Promotional sponsor copy inside top-ad that should be excluded.",
                    ),
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Second promotional sponsor block inside top-ad for verification.",
                    ),
                ),
            )
            val root = DistillerNode(
                className = "android.widget.FrameLayout",
                children = listOf(mainArticle, benignSection, adSection),
            )
            val result = AccessibilityTreeDistiller.distill(listOf(root))
            assertTrue("Expected main article prose to be kept", result.blocks.any { it.text.contains("Main article paragraph") })
            assertTrue("Expected $benignId prose to be kept", result.blocks.any { it.text.contains(benignId) })
            assertTrue("Expected top-ad prose to be excluded vs $benignId", result.blocks.none { it.text.contains("top-ad") })
        }

        for (adId in adIds) {
            val proseSection = DistillerNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = "com.example:id/article_content",
                bounds = RectBounds(0, 120, 1080, 1300),
                children = List(6) { idx ->
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Primary prose block $idx with enough sentence detail to win cleanly against ad slots.",
                    )
                },
            )
            val adSection = DistillerNode(
                className = "android.widget.LinearLayout",
                viewIdResourceName = adId,
                bounds = RectBounds(0, 1320, 1080, 1800),
                children = listOf(
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Sponsored unit for $adId that negativeIdRegex must exclude.",
                    ),
                    DistillerNode(
                        className = "android.widget.TextView",
                        text = "Second sponsored unit for $adId so container is not collapsed.",
                    ),
                ),
            )
            val root = DistillerNode(
                className = "android.widget.FrameLayout",
                children = listOf(proseSection, adSection),
            )
            val result = AccessibilityTreeDistiller.distill(listOf(root))
            assertTrue("Expected primary prose to win over $adId", result.blocks.any { it.text.contains("Primary prose block") })
            assertTrue("Expected $adId to be excluded", result.blocks.none { it.text.contains(adId) })
        }
    }

    @Test
    fun prunesInvisibleWrapperHostingInvisibleWebViewAndOffscreenPagerWebView() {
        val exitingAnimatedContentWrapper = DistillerNode(
            className = "androidx.compose.ui.viewinterop.ViewFactoryHolder",
            isVisibleToUser = false,
            bounds = RectBounds(0, 180, 1080, 2320),
            children = listOf(
                DistillerNode(
                    className = "android.webkit.WebView",
                    isVisibleToUser = false,
                    isWebContent = true,
                    bounds = RectBounds(0, 180, 1080, 2320),
                    children = listOf(
                        DistillerNode(
                            chromeRole = "article",
                            isWebContent = true,
                            isVisibleToUser = false,
                            children = listOf(
                                DistillerNode(
                                    chromeRole = "paragraph",
                                    isWebContent = true,
                                    isVisibleToUser = false,
                                    text = "Exiting AnimatedContent WebView paragraph that must be pruned.",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val offscreenPagerWebView = DistillerNode(
            className = "android.webkit.WebView",
            isVisibleToUser = false,
            isWebContent = true,
            bounds = RectBounds(0, 180, 1080, 2320),
            children = listOf(
                DistillerNode(
                    chromeRole = "article",
                    isWebContent = true,
                    isVisibleToUser = false,
                    children = listOf(
                        DistillerNode(
                            chromeRole = "paragraph",
                            isWebContent = true,
                            isVisibleToUser = false,
                            text = "Offscreen ViewPager2 WebView article that must not leak into current page.",
                        ),
                    ),
                ),
            ),
        )

        val activePagerWebView = DistillerNode(
            className = "android.webkit.WebView",
            isVisibleToUser = true,
            isWebContent = true,
            bounds = RectBounds(0, 180, 1080, 2320),
            children = listOf(
                DistillerNode(
                    chromeRole = "article",
                    isWebContent = true,
                    isVisibleToUser = true,
                    children = listOf(
                        DistillerNode(
                            chromeRole = "heading",
                            isHeading = true,
                            isWebContent = true,
                            text = "Active Pager Article",
                        ),
                        DistillerNode(
                            chromeRole = "paragraph",
                            isWebContent = true,
                            isVisibleToUser = true,
                            text = "Visible active WebView lead paragraph in ViewPager2.",
                        ),
                        DistillerNode(
                            chromeRole = "paragraph",
                            isWebContent = true,
                            isVisibleToUser = false,
                            bounds = RectBounds(48, 2500, 1032, 2800),
                            text = "Offscreen web descendant inside active WebView must remain kept.",
                        ),
                    ),
                ),
            ),
        )

        val viewPager = DistillerNode(
            className = "androidx.viewpager2.widget.ViewPager2",
            isVisibleToUser = true,
            bounds = RectBounds(0, 180, 1080, 2320),
            children = listOf(offscreenPagerWebView, activePagerWebView),
        )

        val root = DistillerNode(
            className = "android.widget.FrameLayout",
            bounds = RectBounds(0, 0, 1080, 2400),
            children = listOf(exitingAnimatedContentWrapper, viewPager),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals("Active Pager Article", result.title)
        assertEquals(3, result.blocks.size)
        assertTrue(result.blocks.none { it.text.contains("Exiting AnimatedContent") })
        assertTrue(result.blocks.none { it.text.contains("Offscreen ViewPager2") })
        assertTrue(result.blocks.any { it.text.contains("Visible active WebView lead paragraph") })
        assertTrue(result.blocks.any { it.text.contains("Offscreen web descendant inside active WebView") })
    }

    @Test
    fun tracksLastPartAndLastRunBoundsOnMultiLineWrappedProse() {
        // On line 1, text reaches x=880. On line 2:
        // - "Bio" (48..120) and "nic" (120..200) touch and must join without a space ("Bionic").
        // - "gap" (215..300) and "aligned" (880..990) have a wide horizontal gap on line 2,
        //   even though aligned.left == line 1's right edge (880); they must NOT falsely join.
        val multiLineParagraph = DistillerNode(
            className = "android.view.View",
            chromeRole = "paragraph",
            isWebContent = true,
            bounds = RectBounds(48, 300, 1020, 420),
            children = listOf(
                DistillerNode(
                    chromeRole = "staticText",
                    text = "Wrapped line one reaches far right",
                    bounds = RectBounds(48, 300, 880, 350),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    text = "Bio",
                    bounds = RectBounds(48, 360, 120, 410),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    text = "nic",
                    bounds = RectBounds(120, 360, 200, 410),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    text = "gap",
                    bounds = RectBounds(215, 360, 300, 410),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    text = "aligned",
                    bounds = RectBounds(880, 360, 990, 410),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    text = "end.",
                    bounds = RectBounds(1000, 360, 1050, 410),
                ),
            ),
        )

        val multiLineGenericContainer = DistillerNode(
            className = "android.view.View",
            chromeRole = "genericContainer",
            cssDisplay = "block",
            isWebContent = true,
            bounds = RectBounds(48, 500, 1020, 620),
            children = listOf(
                DistillerNode(
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "Generic line one reaches far right",
                    bounds = RectBounds(48, 500, 880, 550),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "Sp",
                    bounds = RectBounds(48, 560, 96, 610),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "lit",
                    bounds = RectBounds(96, 560, 150, 610),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "wide",
                    bounds = RectBounds(165, 560, 250, 610),
                ),
                DistillerNode(
                    chromeRole = "staticText",
                    cssDisplay = "inline",
                    text = "edge.",
                    bounds = RectBounds(880, 560, 960, 610),
                ),
            ),
        )

        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            bounds = RectBounds(0, 200, 1080, 1000),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "article",
                    isWebContent = true,
                    bounds = RectBounds(48, 280, 1020, 700),
                    children = listOf(multiLineParagraph, multiLineGenericContainer),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(2, result.blocks.size)
        assertEquals(
            "Wrapped line one reaches far right Bionic gap aligned end.",
            result.blocks[0].text,
        )
        assertEquals(
            "Generic line one reaches far right Split wide edge.",
            result.blocks[1].text,
        )
    }

    @Test
    fun preservesTrailingWhitespaceOnlyChildAcrossWrapperCollapse() {
        val root = DistillerNode(
            className = "android.webkit.WebView",
            isWebContent = true,
            bounds = RectBounds(0, 200, 1080, 800),
            children = listOf(
                DistillerNode(
                    className = "android.view.View",
                    chromeRole = "genericContainer",
                    cssDisplay = "block",
                    isWebContent = true,
                    bounds = RectBounds(48, 300, 900, 360),
                    children = listOf(
                        DistillerNode(
                            className = "android.view.View",
                            bounds = RectBounds(48, 300, 140, 350),
                            children = listOf(
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "hello",
                                    bounds = RectBounds(48, 300, 140, 350),
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = " ",
                                ),
                            ),
                        ),
                        DistillerNode(
                            chromeRole = "staticText",
                            cssDisplay = "inline",
                            text = "world",
                            bounds = RectBounds(140, 300, 240, 350),
                        ),
                        DistillerNode(
                            className = "android.view.View",
                            bounds = RectBounds(240, 300, 320, 350),
                            children = listOf(
                                DistillerNode(
                                    chromeRole = "staticText",
                                    text = " ",
                                ),
                                DistillerNode(
                                    chromeRole = "staticText",
                                    cssDisplay = "inline",
                                    text = "today.",
                                    bounds = RectBounds(240, 300, 320, 350),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val result = AccessibilityTreeDistiller.distill(listOf(root))
        assertEquals(1, result.blocks.size)
        assertEquals("hello world today.", result.blocks.first().text)
    }
}
