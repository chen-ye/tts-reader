package io.github.chenye.ttsreader.service

import io.github.chenye.ttsreader.extract.DistillerNode
import io.github.chenye.ttsreader.extract.RectBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityNodeSnapshotterTest {

    private class FakeSnapshotNode(
        override val windowId: Int = 1,
        override val className: String = "android.view.View",
        override val packageName: String = "me.ash.reader",
        override val viewIdResourceName: String = "",
        override val text: String? = null,
        override val contentDescription: String? = null,
        override val hintText: String? = null,
        override val isVisibleToUser: Boolean = true,
        override val isFocused: Boolean = false,
        override val isClickable: Boolean = false,
        override val isEditable: Boolean = false,
        override val isScrollable: Boolean = false,
        override val isCheckable: Boolean = false,
        override val isHeading: Boolean = false,
        override val collectionRowCount: Int = 0,
        override val hasHtmlElementAction: Boolean = false,
        private val bounds: RectBounds = RectBounds(0, 0, 1080, 2400),
        private val extras: SnapshotWebExtras = SnapshotWebExtras(),
        val childrenList: MutableList<FakeSnapshotNode> = mutableListOf(),
    ) : SnapshotNodeSource {
        override val identityKey: Any get() = this
        override val childCount: Int get() = childrenList.size
        override fun getChild(index: Int): SnapshotNodeSource? = childrenList.getOrNull(index)
        override fun getBoundsInScreen(): RectBounds = bounds
        override fun readExtras(): SnapshotWebExtras = extras
    }

    private fun countNodes(node: DistillerNode): Int =
        1 + node.children.sumOf { countNodes(it) }

    private fun buildNativeSubtree(nodeCount: Int): FakeSnapshotNode {
        val root = FakeSnapshotNode(className = "android.widget.LinearLayout")
        var remaining = nodeCount - 1
        while (remaining > 0) {
            if (remaining == 1) {
                root.childrenList += FakeSnapshotNode(
                    className = "android.widget.TextView",
                    text = "Native tail",
                )
                break
            }
            val group = FakeSnapshotNode(className = "android.widget.FrameLayout")
            remaining--
            val childrenInGroup = minOf(remaining, 100)
            repeat(childrenInGroup) { idx ->
                group.childrenList += FakeSnapshotNode(
                    className = "android.widget.TextView",
                    text = "Native item $idx",
                )
            }
            remaining -= childrenInGroup
            root.childrenList += group
        }
        return root
    }

    private fun buildWebViewSubtree(totalNodes: Int, markerText: String): FakeSnapshotNode {
        val webView = FakeSnapshotNode(
            className = "android.webkit.WebView",
            bounds = RectBounds(0, 180, 1080, 2320),
        )
        var remaining = totalNodes - 1
        while (remaining > 0) {
            if (remaining == 1) {
                webView.childrenList += FakeSnapshotNode(
                    className = "android.view.View",
                    extras = SnapshotWebExtras(chromeRole = "paragraph"),
                    text = markerText,
                )
                break
            }
            val section = FakeSnapshotNode(
                className = "android.view.View",
                extras = SnapshotWebExtras(chromeRole = "region"),
            )
            remaining--
            val batch = minOf(remaining, 500)
            repeat(batch) { idx ->
                val isLast = remaining - idx == 1
                section.childrenList += FakeSnapshotNode(
                    className = "android.view.View",
                    extras = SnapshotWebExtras(chromeRole = "paragraph"),
                    text = if (isLast) markerText else "Paragraph $idx",
                )
            }
            remaining -= batch
            webView.childrenList += section
        }
        return webView
    }

    @Test
    fun tallestWindowRootNullFallsBackToActiveRoot() {
        val activeRoot = FakeSnapshotNode(
            windowId = 77,
            packageName = "me.ash.reader",
            className = "android.widget.FrameLayout",
            childrenList = mutableListOf(
                FakeSnapshotNode(
                    className = "android.widget.TextView",
                    text = "Fallback active window article body text.",
                ),
            ),
        )

        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 42,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { null },
                ),
            ),
            activeRootProvider = { activeRoot },
        )

        assertEquals(77, snapshot.activeWindowId)
        assertEquals("me.ash.reader", snapshot.sourcePackage)
        assertEquals(1, snapshot.roots.size)
        assertEquals(
            "Fallback active window article body text.",
            snapshot.roots.first().children.first().text,
        )
    }

    @Test
    fun isolatesWebViewNodeCounterFromNativeTreeAndEarlierSiblingWebView() {
        val deepNativeFeed = buildNativeSubtree(3_500)
        val earlierWebView = buildWebViewSubtree(5_000, markerText = "Earlier pager article tail")
        val activeWebView = buildWebViewSubtree(6_000, markerText = "Active pager article tail")

        val pager = FakeSnapshotNode(
            className = "androidx.viewpager2.widget.ViewPager2",
            childrenList = mutableListOf(earlierWebView, activeWebView),
        )
        val root = FakeSnapshotNode(
            className = "androidx.compose.ui.platform.AndroidComposeView",
            childrenList = mutableListOf(deepNativeFeed, pager),
        )

        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 10,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { root },
                ),
            ),
            activeRootProvider = { null },
        )

        assertEquals(1, snapshot.roots.size)
        val capturedRoot = snapshot.roots.first()
        val capturedPager = capturedRoot.children[1]
        assertEquals(2, capturedPager.children.size)

        val capturedEarlierWebView = capturedPager.children[0]
        val capturedActiveWebView = capturedPager.children[1]
        assertEquals(5_000, countNodes(capturedEarlierWebView))
        assertEquals(6_000, countNodes(capturedActiveWebView))
        assertTrue(
            capturedActiveWebView.children.last().children.last().text == "Active pager article tail",
        )
    }

    @Test
    fun capsOversizedWebViewAtWebMaxNodesWithoutStarvingSiblingWebViewOrNativeSiblings() {
        val oversizedWebView = buildWebViewSubtree(26_000, markerText = "Beyond cap")
        val activeWebView = buildWebViewSubtree(200, markerText = "Active second WebView body")
        val trailingNative = FakeSnapshotNode(
            className = "android.widget.TextView",
            text = "Trailing native toolbar label",
        )

        val root = FakeSnapshotNode(
            className = "android.widget.FrameLayout",
            childrenList = mutableListOf(oversizedWebView, activeWebView, trailingNative),
        )

        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 11,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { root },
                ),
            ),
            activeRootProvider = { null },
        )

        val capturedRoot = snapshot.roots.first()
        assertEquals(3, capturedRoot.children.size)
        assertEquals(AccessibilityNodeSnapshotter.WEB_MAX_NODES, countNodes(capturedRoot.children[0]))
        assertEquals(200, countNodes(capturedRoot.children[1]))
        assertEquals("Trailing native toolbar label", capturedRoot.children[2].text)
    }

    @Test
    fun capsNativeNodesAtNativeMaxNodes() {
        val largeNativeRoot = buildNativeSubtree(4_500)
        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 12,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { largeNativeRoot },
                ),
            ),
            activeRootProvider = { null },
        )

        assertEquals(AccessibilityNodeSnapshotter.NATIVE_MAX_NODES, countNodes(snapshot.roots.first()))
    }

    @Test
    fun resetsWebViewDepthOriginPastDeepNativeAncestors() {
        val webRoot = FakeSnapshotNode(
            className = "android.webkit.WebView",
            bounds = RectBounds(0, 180, 1080, 2320),
        )
        var webCursor = webRoot
        // Build 97 web levels below WebView (depth 0..96 allowed by WEB_MAX_DEPTH=96, depth 97 pruned)
        repeat(97) { idx ->
            val child = FakeSnapshotNode(
                className = "android.view.View",
                extras = SnapshotWebExtras(chromeRole = if (idx == 95) "paragraph" else "genericContainer"),
                text = when (idx) {
                    59 -> "Web prose at web depth 60"
                    95 -> "Web prose at max web depth 96"
                    96 -> "Web prose beyond WEB_MAX_DEPTH 97"
                    else -> null
                },
            )
            webCursor.childrenList += child
            webCursor = child
        }

        // Wrap WebView inside 45 native ancestors (> 40, <= NATIVE_MAX_DEPTH=48)
        val nativeRoot = FakeSnapshotNode(className = "android.widget.FrameLayout")
        var nativeCursor = nativeRoot
        repeat(44) {
            val child = FakeSnapshotNode(className = "android.widget.FrameLayout")
            nativeCursor.childrenList += child
            nativeCursor = child
        }
        nativeCursor.childrenList += webRoot

        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 13,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { nativeRoot },
                ),
            ),
            activeRootProvider = { null },
        )

        fun collectTexts(node: DistillerNode, out: MutableList<String>) {
            node.text?.let { out += it }
            node.children.forEach { collectTexts(it, out) }
        }

        val capturedTexts = mutableListOf<String>()
        collectTexts(snapshot.roots.first(), capturedTexts)
        assertTrue(capturedTexts.contains("Web prose at web depth 60"))
        assertTrue(capturedTexts.contains("Web prose at max web depth 96"))
        assertTrue(capturedTexts.none { it == "Web prose beyond WEB_MAX_DEPTH 97" })
    }

    @Test
    fun nestedWebViewsShareSingleWebBudget() {
        val outerWebView = buildWebViewSubtree(15_000, markerText = "Outer WebView tail")
        val nestedWebView = buildWebViewSubtree(15_000, markerText = "Nested WebView tail beyond shared cap")
        outerWebView.childrenList += nestedWebView

        val root = FakeSnapshotNode(
            className = "android.widget.FrameLayout",
            childrenList = mutableListOf(outerWebView),
        )

        val snapshot = AccessibilityNodeSnapshotter.captureFromWindows(
            screenWidth = 1080,
            screenHeight = 2400,
            selfPackage = "io.github.chenye.ttsreader",
            windows = listOf(
                SnapshotWindowInfo(
                    id = 14,
                    type = 1,
                    width = 1080,
                    height = 2400,
                    isActive = true,
                    rootProvider = { root },
                ),
            ),
            activeRootProvider = { null },
        )

        val capturedOuterWebView = snapshot.roots.first().children.first()
        assertEquals(AccessibilityNodeSnapshotter.WEB_MAX_NODES, countNodes(capturedOuterWebView))
        assertEquals(15_000, countNodes(capturedOuterWebView) - countNodes(capturedOuterWebView.children.last()))
        assertEquals(10_000, countNodes(capturedOuterWebView.children.last()))
    }
}
