package io.github.chenye.ttsreader.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.chenye.ttsreader.extract.DistillerNode
import io.github.chenye.ttsreader.extract.RectBounds
import java.net.URI

data class AccessibilitySnapshot(
    val activeWindowId: Int?,
    val sourcePackage: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val roots: List<DistillerNode>,
    val browserUrl: String? = null,
)

object AccessibilityNodeSnapshotter {

    private const val NATIVE_MAX_DEPTH = 48
    private const val NATIVE_MAX_NODES = 4_000
    private const val NATIVE_MAX_CHILDREN = 250

    private const val WEB_MAX_DEPTH = 96
    private const val WEB_MAX_NODES = 25_000
    private const val WEB_MAX_CHILDREN = 2_000

    private const val URL_SCAN_MAX_DEPTH = 10
    private const val URL_SCAN_MAX_NODES = 80

    private const val ACTION_NEXT_HTML_ELEMENT_MASK = AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT // 0x400

    private val browserChromeIdRegex = Regex(
        "^(?:toolbar|toolbar_container|control_container|location_bar|url_bar|omnibox.*|" +
            "tab_strip.*|tab_switcher.*|bottom_container|bottom_bar|bottom_nav|bottom_navigation|" +
            "navigation_bar|nav_bar|status_bar|find_toolbar|app_menu.*|overflow_menu|" +
            "action_bar_container|action_mode_bar|infobar_container|snackbar.*|toast.*|" +
            "cookie.*|consent.*|banner_ad|ad_container)$",
        RegexOption.IGNORE_CASE,
    )

    private val urlBarIdRegex = Regex(
        "^(?:url_bar|location_bar|omnibox.*|url_field|address_bar)$",
        RegexOption.IGNORE_CASE,
    )

    private val browserUrlScanContainerRegex = Regex(
        "^(?:toolbar|toolbar_container|control_container|location_bar|url_bar|omnibox.*)$",
        RegexOption.IGNORE_CASE,
    )

    private val invisibleCharsRegex = Regex("[\\u200B\\u200C\\u200D\\uFEFF\\u00AD]")
    private val hostPathPattern = Regex("^[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?::\\d{1,5})?(?:[/?#].*)?$")

    internal fun normalizeBrowserUrl(rawText: String?): String? {
        val cleaned = rawText
            ?.replace(invisibleCharsRegex, "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        if (cleaned.any { it.isWhitespace() }) return null
        val lower = cleaned.lowercase()
        if (lower.startsWith("chrome:") ||
            lower.startsWith("about:") ||
            lower.startsWith("file:") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("data:") ||
            lower.startsWith("content:")
        ) {
            return null
        }

        val candidate = when {
            lower.startsWith("https://") || lower.startsWith("http://") -> cleaned
            cleaned.contains("://") -> return null
            hostPathPattern.matches(cleaned) -> "https://$cleaned"
            else -> return null
        }

        return runCatching {
            val uri = URI(candidate)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            if ((scheme == "http" || scheme == "https") &&
                !host.isNullOrBlank() &&
                host.contains('.') &&
                !host.startsWith('.') &&
                !host.endsWith('.')
            ) {
                candidate
            } else {
                null
            }
        }.getOrNull()
    }

    fun capture(service: AccessibilityService): AccessibilitySnapshot {
        val metrics = service.resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val selfPackage = service.packageName

        val appWindows = runCatching { service.windows.orEmpty() }
            .getOrDefault(emptyList())
            .filter { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    win.root != null &&
                    win.root?.packageName?.toString() != selfPackage
            }

        val winRect = Rect()
        val tallestWindow = appWindows.maxWithOrNull(
            compareBy<AccessibilityWindowInfo> { win ->
                win.getBoundsInScreen(winRect)
                winRect.height().coerceAtLeast(0)
            }.thenBy { win ->
                win.getBoundsInScreen(winRect)
                winRect.width().toLong().coerceAtLeast(0L) * winRect.height().toLong().coerceAtLeast(0L)
            }.thenBy { it.isActive },
        )

        val roots = mutableListOf<DistillerNode>()
        var activeWindowId: Int? = null
        var sourcePackage = ""
        val nodeCounter = IntArray(1)
        val visited = HashSet<AccessibilityNodeInfo>()
        val capturedBrowserUrl = arrayOfNulls<String>(1)

        if (tallestWindow != null) {
            activeWindowId = tallestWindow.id
            val rootNode = tallestWindow.root
            if (rootNode != null) {
                sourcePackage = rootNode.packageName?.toString().orEmpty()
                convertNode(
                    node = rootNode,
                    depth = 0,
                    counter = nodeCounter,
                    inWebView = false,
                    visited = visited,
                    capturedBrowserUrl = capturedBrowserUrl,
                )?.let { roots += it }
            }
        } else {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null && activeRoot.packageName?.toString() != selfPackage) {
                activeWindowId = activeRoot.windowId
                sourcePackage = activeRoot.packageName?.toString().orEmpty()
                convertNode(
                    node = activeRoot,
                    depth = 0,
                    counter = nodeCounter,
                    inWebView = false,
                    visited = visited,
                    capturedBrowserUrl = capturedBrowserUrl,
                )?.let { roots += it }
            }
        }

        return AccessibilitySnapshot(
            activeWindowId = activeWindowId,
            sourcePackage = sourcePackage.ifBlank { "Active Screen" },
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            roots = roots,
            browserUrl = capturedBrowserUrl[0],
        )
    }

    private fun extractBrowserUrlFromSubtree(
        node: AccessibilityNodeInfo,
        depth: Int = 0,
        scanBudget: IntArray = intArrayOf(URL_SCAN_MAX_NODES),
        visited: HashSet<AccessibilityNodeInfo> = HashSet(),
    ): String? {
        if (depth > URL_SCAN_MAX_DEPTH || scanBudget[0] <= 0 || !visited.add(node)) return null
        scanBudget[0]--

        val viewId = node.viewIdResourceName.orEmpty()
        val idShort = viewId.substringAfter(":id/", viewId)
        if (urlBarIdRegex.matches(idShort) && node.isVisibleToUser && !node.isFocused) {
            val normalized = normalizeBrowserUrl(node.text?.toString())
                ?: normalizeBrowserUrl(node.contentDescription?.toString())
            if (normalized != null) return normalized
        }

        val count = node.childCount.coerceIn(0, 32)
        for (i in 0 until count) {
            if (scanBudget[0] <= 0) break
            val child = node.getChild(i) ?: continue
            val found = extractBrowserUrlFromSubtree(child, depth + 1, scanBudget, visited)
            if (found != null) return found
        }
        return null
    }

    private fun convertNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
        inWebView: Boolean,
        visited: HashSet<AccessibilityNodeInfo>,
        capturedBrowserUrl: Array<String?>,
    ): DistillerNode? {
        if (!visited.add(node)) return null

        val className = node.className?.toString().orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        val hasHtmlAction = runCatching {
            node.actionList.any { it.id == ACTION_NEXT_HTML_ELEMENT_MASK }
        }.getOrDefault(false)
        val isWebNode = inWebView ||
            className == "android.webkit.WebView" ||
            className.endsWith(".WebView") ||
            hasHtmlAction

        val maxDepth = if (isWebNode) WEB_MAX_DEPTH else NATIVE_MAX_DEPTH
        val maxNodes = if (isWebNode) WEB_MAX_NODES else NATIVE_MAX_NODES
        val maxChildren = if (isWebNode) WEB_MAX_CHILDREN else NATIVE_MAX_CHILDREN

        if (depth > maxDepth || counter[0] >= maxNodes) return null

        // Skip Chrome/browser toolbar and chrome subtrees before traversing so WebView article nodes aren't starved,
        // while capturing the visible non-focused browser URL from url_bar/location_bar/omnibox if present.
        if (!isWebNode && viewId.isNotEmpty()) {
            val idShort = viewId.substringAfter(":id/", viewId)
            if (capturedBrowserUrl[0] == null && browserUrlScanContainerRegex.matches(idShort)) {
                capturedBrowserUrl[0] = extractBrowserUrlFromSubtree(node)
            }
            if (browserChromeIdRegex.matches(idShort)) {
                return null
            }
        }

        counter[0]++

        val extras = runCatching { node.extras }.getOrNull()
        val roleDesc = readStringExtra(extras, "AccessibilityNodeInfo.roleDescription")
        val chromeRole = readStringExtra(extras, "AccessibilityNodeInfo.chromeRole")
        val cssDisplay = readStringExtra(extras, "AccessibilityNodeInfo.cssDisplay")
        val targetUrl = readStringExtra(extras, "AccessibilityNodeInfo.targetUrl")
        val clickableScore = readIntExtra(extras, "AccessibilityNodeInfo.clickableScore")
        val hasImage = readBooleanExtra(extras, "AccessibilityNodeInfo.hasImage")
        val offscreen = readBooleanExtra(extras, "AccessibilityNodeInfo.offscreen")
        val unclippedTop = readIntExtra(extras, "AccessibilityNodeInfo.unclippedTop")
        val unclippedBottom = readIntExtra(extras, "AccessibilityNodeInfo.unclippedBottom")

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (unclippedTop != null) rect.top = unclippedTop
        if (unclippedBottom != null) rect.bottom = unclippedBottom
        rect.sort()

        val childCount = node.childCount.coerceIn(0, maxChildren)
        val children = if (childCount > 0) {
            val list = ArrayList<DistillerNode>(childCount)
            for (i in 0 until childCount) {
                val cap = if (isWebNode) WEB_MAX_NODES else maxNodes
                if (counter[0] >= cap) break
                val child = node.getChild(i) ?: continue
                convertNode(
                    node = child,
                    depth = depth + 1,
                    counter = counter,
                    inWebView = isWebNode,
                    visited = visited,
                    capturedBrowserUrl = capturedBrowserUrl,
                )?.let { list += it }
            }
            list
        } else {
            emptyList()
        }

        val headingFlag = node.isHeading
        val itemCount = node.collectionInfo?.rowCount ?: 0

        return DistillerNode(
            className = className,
            packageName = node.packageName?.toString().orEmpty(),
            viewIdResourceName = viewId,
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hintText = node.hintText?.toString(),
            roleDescription = roleDesc,
            bounds = RectBounds(rect.left, rect.top, rect.right, rect.bottom),
            isVisibleToUser = node.isVisibleToUser,
            isClickable = node.isClickable,
            isEditable = node.isEditable,
            isScrollable = node.isScrollable,
            isCheckable = node.isCheckable,
            isHeading = headingFlag,
            collectionItemCount = itemCount,
            children = children,
            chromeRole = chromeRole,
            isWebContent = isWebNode,
            cssDisplay = cssDisplay,
            targetUrl = targetUrl,
            clickableScore = clickableScore,
            hasImage = hasImage,
            offscreen = offscreen,
            unclippedTop = unclippedTop,
            unclippedBottom = unclippedBottom,
        )
    }

    @Suppress("DEPRECATION")
    private fun readStringExtra(extras: Bundle?, key: String): String? {
        if (extras == null) return null
        return runCatching {
            when (val value = extras.get(key)) {
                is CharSequence -> value.toString()
                else -> value?.toString()
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun readIntExtra(extras: Bundle?, key: String): Int? {
        if (extras == null) return null
        return runCatching {
            when (val value = extras.get(key)) {
                is Int -> value
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull()
                else -> null
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun readBooleanExtra(extras: Bundle?, key: String): Boolean {
        if (extras == null) return false
        return runCatching {
            when (val value = extras.get(key)) {
                is Boolean -> value
                is String -> value.trim().equals("true", ignoreCase = true)
                is Number -> value.toInt() != 0
                else -> false
            }
        }.getOrDefault(false)
    }
}
