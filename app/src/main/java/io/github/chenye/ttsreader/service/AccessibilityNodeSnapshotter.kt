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

internal data class SnapshotWebExtras(
    val roleDescription: String? = null,
    val chromeRole: String? = null,
    val cssDisplay: String? = null,
    val targetUrl: String? = null,
    val clickableScore: Int? = null,
    val hasImage: Boolean = false,
    val offscreen: Boolean = false,
    val unclippedTop: Int? = null,
    val unclippedBottom: Int? = null,
)

internal interface SnapshotNodeSource {
    val identityKey: Any
    val windowId: Int
    val className: String
    val packageName: String
    val viewIdResourceName: String
    val text: String?
    val contentDescription: String?
    val hintText: String?
    val isVisibleToUser: Boolean
    val isFocused: Boolean
    val isClickable: Boolean
    val isEditable: Boolean
    val isScrollable: Boolean
    val isCheckable: Boolean
    val isHeading: Boolean
    val collectionRowCount: Int
    val hasHtmlElementAction: Boolean
    val childCount: Int
    fun getChild(index: Int): SnapshotNodeSource?
    fun getBoundsInScreen(): RectBounds
    fun readExtras(): SnapshotWebExtras
}

internal data class SnapshotWindowInfo(
    val id: Int,
    val type: Int,
    val width: Int,
    val height: Int,
    val isActive: Boolean,
    val rootProvider: () -> SnapshotNodeSource?,
)

object AccessibilityNodeSnapshotter {

    internal const val NATIVE_MAX_DEPTH = 48
    internal const val NATIVE_MAX_NODES = 4_000
    internal const val NATIVE_MAX_CHILDREN = 250

    internal const val WEB_MAX_DEPTH = 96
    internal const val WEB_MAX_NODES = 25_000
    internal const val WEB_MAX_CHILDREN = 2_000

    private const val URL_SCAN_MAX_DEPTH = 10
    private const val URL_SCAN_MAX_NODES = 80

    private const val WINDOW_TYPE_APPLICATION = AccessibilityWindowInfo.TYPE_APPLICATION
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
        val winRect = Rect()
        val windows = runCatching { service.windows.orEmpty() }
            .getOrDefault(emptyList())
            .mapNotNull { win ->
                if (win.type != WINDOW_TYPE_APPLICATION) return@mapNotNull null
                val initialRoot = runCatching { win.root }.getOrNull() ?: return@mapNotNull null
                if (initialRoot.packageName?.toString() == selfPackage) return@mapNotNull null
                win.getBoundsInScreen(winRect)
                SnapshotWindowInfo(
                    id = win.id,
                    type = win.type,
                    width = winRect.width().coerceAtLeast(0),
                    height = winRect.height().coerceAtLeast(0),
                    isActive = win.isActive,
                    rootProvider = { FrameworkNodeSource(initialRoot) },
                )
            }

        return captureFromWindows(
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            selfPackage = selfPackage,
            windows = windows,
            activeRootProvider = {
                runCatching { service.rootInActiveWindow }.getOrNull()?.let(::FrameworkNodeSource)
            },
        )
    }

    internal fun captureFromWindows(
        screenWidth: Int,
        screenHeight: Int,
        selfPackage: String,
        windows: List<SnapshotWindowInfo>,
        activeRootProvider: () -> SnapshotNodeSource?,
    ): AccessibilitySnapshot {
        val appWindows = windows.filter { it.type == WINDOW_TYPE_APPLICATION }
        val tallestWindow = appWindows.maxWithOrNull(
            compareBy<SnapshotWindowInfo> { it.height.coerceAtLeast(0) }
                .thenBy { it.width.toLong().coerceAtLeast(0L) * it.height.toLong().coerceAtLeast(0L) }
                .thenBy { it.isActive },
        )

        val roots = mutableListOf<DistillerNode>()
        var activeWindowId: Int? = null
        var sourcePackage = ""
        val nativeCounter = IntArray(1)
        val visited = HashSet<Any>()
        val capturedBrowserUrl = arrayOfNulls<String>(1)

        val tallestRoot = tallestWindow?.rootProvider?.invoke()
            ?.takeIf { it.packageName != selfPackage }

        if (tallestWindow != null && tallestRoot != null) {
            activeWindowId = tallestWindow.id
            sourcePackage = tallestRoot.packageName
            convertNodeSource(
                node = tallestRoot,
                depth = 0,
                nativeCounter = nativeCounter,
                webCounter = null,
                inWebView = false,
                visited = visited,
                capturedBrowserUrl = capturedBrowserUrl,
            )?.let { roots += it }
        } else {
            val activeRoot = activeRootProvider()
            if (activeRoot != null && activeRoot.packageName != selfPackage) {
                activeWindowId = activeRoot.windowId
                sourcePackage = activeRoot.packageName
                convertNodeSource(
                    node = activeRoot,
                    depth = 0,
                    nativeCounter = nativeCounter,
                    webCounter = null,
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
        node: SnapshotNodeSource,
        depth: Int = 0,
        scanBudget: IntArray = intArrayOf(URL_SCAN_MAX_NODES),
        visited: HashSet<Any> = HashSet(),
    ): String? {
        if (depth > URL_SCAN_MAX_DEPTH || scanBudget[0] <= 0 || !visited.add(node.identityKey)) return null
        scanBudget[0]--

        val viewId = node.viewIdResourceName
        val idShort = viewId.substringAfter(":id/", viewId)
        if (urlBarIdRegex.matches(idShort) && node.isVisibleToUser && !node.isFocused) {
            val normalized = normalizeBrowserUrl(node.text)
                ?: normalizeBrowserUrl(node.contentDescription)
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

    private fun convertNodeSource(
        node: SnapshotNodeSource,
        depth: Int,
        nativeCounter: IntArray,
        webCounter: IntArray?,
        inWebView: Boolean,
        visited: HashSet<Any>,
        capturedBrowserUrl: Array<String?>,
    ): DistillerNode? {
        if (!visited.add(node.identityKey)) return null

        val className = node.className
        val viewId = node.viewIdResourceName
        val isWebNode = inWebView ||
            className == "android.webkit.WebView" ||
            className.endsWith(".WebView") ||
            node.hasHtmlElementAction

        // Give each WebView subtree its own dedicated node counter (capped at WEB_MAX_NODES) and depth origin
        // so deep native Compose trees or an earlier sibling WebView in a pager cannot starve the active WebView.
        val effectiveDepth = if (!inWebView && isWebNode) 0 else depth
        val activeWebCounter = if (isWebNode) (webCounter ?: IntArray(1)) else null
        val activeCounter = activeWebCounter ?: nativeCounter
        val maxDepth = if (isWebNode) WEB_MAX_DEPTH else NATIVE_MAX_DEPTH
        val maxNodes = if (isWebNode) WEB_MAX_NODES else NATIVE_MAX_NODES
        val maxChildren = if (isWebNode) WEB_MAX_CHILDREN else NATIVE_MAX_CHILDREN

        if (effectiveDepth > maxDepth || activeCounter[0] >= maxNodes) return null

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

        activeCounter[0]++

        val extras = node.readExtras()
        val rawBounds = node.getBoundsInScreen()
        val rawTop = extras.unclippedTop ?: rawBounds.top
        val rawBottom = extras.unclippedBottom ?: rawBounds.bottom
        val sortedBounds = RectBounds(
            left = minOf(rawBounds.left, rawBounds.right),
            top = minOf(rawTop, rawBottom),
            right = maxOf(rawBounds.left, rawBounds.right),
            bottom = maxOf(rawTop, rawBottom),
        )

        val childCount = node.childCount.coerceIn(0, maxChildren)
        val children = if (childCount > 0) {
            val list = ArrayList<DistillerNode>(childCount)
            for (i in 0 until childCount) {
                if (activeCounter[0] >= maxNodes) break
                val child = node.getChild(i) ?: continue
                convertNodeSource(
                    node = child,
                    depth = effectiveDepth + 1,
                    nativeCounter = nativeCounter,
                    webCounter = activeWebCounter,
                    inWebView = isWebNode,
                    visited = visited,
                    capturedBrowserUrl = capturedBrowserUrl,
                )?.let { list += it }
            }
            list
        } else {
            emptyList()
        }

        return DistillerNode(
            className = className,
            packageName = node.packageName,
            viewIdResourceName = viewId,
            text = node.text,
            contentDescription = node.contentDescription,
            hintText = node.hintText,
            roleDescription = extras.roleDescription,
            bounds = sortedBounds,
            isVisibleToUser = node.isVisibleToUser,
            isClickable = node.isClickable,
            isEditable = node.isEditable,
            isScrollable = node.isScrollable,
            isCheckable = node.isCheckable,
            isHeading = node.isHeading,
            collectionItemCount = node.collectionRowCount,
            children = children,
            chromeRole = extras.chromeRole,
            isWebContent = isWebNode,
            cssDisplay = extras.cssDisplay,
            targetUrl = extras.targetUrl,
            clickableScore = extras.clickableScore,
            hasImage = extras.hasImage,
            offscreen = extras.offscreen,
            unclippedTop = extras.unclippedTop,
            unclippedBottom = extras.unclippedBottom,
        )
    }

    private class FrameworkNodeSource(
        private val info: AccessibilityNodeInfo,
    ) : SnapshotNodeSource {
        override val identityKey: Any get() = info
        override val windowId: Int get() = info.windowId
        override val className: String get() = info.className?.toString().orEmpty()
        override val packageName: String get() = info.packageName?.toString().orEmpty()
        override val viewIdResourceName: String get() = info.viewIdResourceName.orEmpty()
        override val text: String? get() = info.text?.toString()
        override val contentDescription: String? get() = info.contentDescription?.toString()
        override val hintText: String? get() = info.hintText?.toString()
        override val isVisibleToUser: Boolean get() = info.isVisibleToUser
        override val isFocused: Boolean get() = info.isFocused
        override val isClickable: Boolean get() = info.isClickable
        override val isEditable: Boolean get() = info.isEditable
        override val isScrollable: Boolean get() = info.isScrollable
        override val isCheckable: Boolean get() = info.isCheckable
        override val isHeading: Boolean get() = info.isHeading
        override val collectionRowCount: Int get() = info.collectionInfo?.rowCount ?: 0
        override val hasHtmlElementAction: Boolean
            get() = runCatching {
                info.actionList.any { it.id == ACTION_NEXT_HTML_ELEMENT_MASK }
            }.getOrDefault(false)
        override val childCount: Int get() = info.childCount
        override fun getChild(index: Int): SnapshotNodeSource? = info.getChild(index)?.let(::FrameworkNodeSource)
        override fun getBoundsInScreen(): RectBounds {
            val rect = Rect()
            info.getBoundsInScreen(rect)
            return RectBounds(rect.left, rect.top, rect.right, rect.bottom)
        }
        override fun readExtras(): SnapshotWebExtras {
            val extras = runCatching { info.extras }.getOrNull() ?: return SnapshotWebExtras()
            return SnapshotWebExtras(
                roleDescription = readStringExtra(extras, "AccessibilityNodeInfo.roleDescription"),
                chromeRole = readStringExtra(extras, "AccessibilityNodeInfo.chromeRole"),
                cssDisplay = readStringExtra(extras, "AccessibilityNodeInfo.cssDisplay"),
                targetUrl = readStringExtra(extras, "AccessibilityNodeInfo.targetUrl"),
                clickableScore = readIntExtra(extras, "AccessibilityNodeInfo.clickableScore"),
                hasImage = readBooleanExtra(extras, "AccessibilityNodeInfo.hasImage"),
                offscreen = readBooleanExtra(extras, "AccessibilityNodeInfo.offscreen"),
                unclippedTop = readIntExtra(extras, "AccessibilityNodeInfo.unclippedTop"),
                unclippedBottom = readIntExtra(extras, "AccessibilityNodeInfo.unclippedBottom"),
            )
        }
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
