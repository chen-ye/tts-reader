package io.github.chenye.ttsreader.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.chenye.ttsreader.extract.DistillerNode
import io.github.chenye.ttsreader.extract.RectBounds

data class AccessibilitySnapshot(
    val activeWindowId: Int?,
    val sourcePackage: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val roots: List<DistillerNode>,
)

object AccessibilityNodeSnapshotter {

    private const val MAX_DEPTH = 42
    private const val MAX_NODES = 4_000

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
            .sortedByDescending { it.isActive }

        val roots = mutableListOf<DistillerNode>()
        var activeWindowId: Int? = null
        var sourcePackage = ""
        val nodeCounter = IntArray(1)

        if (appWindows.isNotEmpty()) {
            val primary = appWindows.first()
            activeWindowId = primary.id
            val rootNode = primary.root
            if (rootNode != null) {
                sourcePackage = rootNode.packageName?.toString().orEmpty()
                convertNode(rootNode, 0, nodeCounter)?.let { roots += it }
            }
        } else {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null && activeRoot.packageName?.toString() != selfPackage) {
                activeWindowId = activeRoot.windowId
                sourcePackage = activeRoot.packageName?.toString().orEmpty()
                convertNode(activeRoot, 0, nodeCounter)?.let { roots += it }
            }
        }

        return AccessibilitySnapshot(
            activeWindowId = activeWindowId,
            sourcePackage = sourcePackage.ifBlank { "Active Screen" },
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            roots = roots,
        )
    }

    private fun convertNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
    ): DistillerNode? {
        if (depth > MAX_DEPTH || counter[0] >= MAX_NODES) return null
        counter[0]++

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val childCount = node.childCount.coerceIn(0, 200)
        val children = if (childCount > 0) {
            val list = ArrayList<DistillerNode>(childCount)
            for (i in 0 until childCount) {
                if (counter[0] >= MAX_NODES) break
                val child = node.getChild(i) ?: continue
                convertNode(child, depth + 1, counter)?.let { list += it }
            }
            list
        } else {
            emptyList()
        }

        val roleDesc = runCatching {
            node.extras?.getCharSequence("AccessibilityNodeInfo.roleDescription")?.toString()
        }.getOrNull()

        val headingFlag = node.isHeading

        val itemCount = node.collectionInfo?.rowCount ?: 0

        return DistillerNode(
            className = node.className?.toString().orEmpty(),
            packageName = node.packageName?.toString().orEmpty(),
            viewIdResourceName = node.viewIdResourceName.orEmpty(),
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
        )
    }
}
