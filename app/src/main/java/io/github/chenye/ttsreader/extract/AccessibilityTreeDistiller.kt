package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

data class RectBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

data class DistillerNode(
    val className: String = "",
    val packageName: String = "",
    val viewIdResourceName: String = "",
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val roleDescription: String? = null,
    val bounds: RectBounds = RectBounds(0, 0, 1080, 2400),
    val isVisibleToUser: Boolean = true,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isScrollable: Boolean = false,
    val isCheckable: Boolean = false,
    val isHeading: Boolean = false,
    val collectionItemCount: Int = 0,
    val children: List<DistillerNode> = emptyList(),
)

data class DistilledResult(
    val title: String?,
    val blocks: List<ExtractedBlock>,
    val totalProseChars: Int,
    val winningContainerScore: Double,
)

object AccessibilityTreeDistiller {

    private val excludedPackages = setOf(
        "com.android.systemui",
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.android.launcher",
        "com.google.android.apps.nexuslauncher",
    )

    private val controlClassSuffixes = setOf(
        "EditText",
        "AutoCompleteTextView",
        "MultiAutoCompleteTextView",
        "Button",
        "ImageButton",
        "FloatingActionButton",
        "Switch",
        "SwitchCompat",
        "MaterialSwitch",
        "CheckBox",
        "RadioButton",
        "ToggleButton",
        "SeekBar",
        "Slider",
        "ProgressBar",
        "Spinner",
        "TabWidget",
        "TabLayout",
        "BottomNavigationView",
        "NavigationBarView",
        "NavigationRailView",
        "Toolbar",
        "ActionBar",
        "SearchView",
    )

    private val containerClassHints = setOf(
        "ScrollView",
        "NestedScrollView",
        "RecyclerView",
        "ListView",
        "WebView",
        "ViewPager",
        "ViewPager2",
        "ViewGroup",
        "FrameLayout",
        "LinearLayout",
        "RelativeLayout",
        "ConstraintLayout",
        "CoordinatorLayout",
        "ComposeView",
    )

    private val excludeIdOrRoleRegex = Regex(
        "(?:toolbar|action_bar|bottom_nav|bottom_bar|tab_bar|tab_layout|navigation_bar|nav_bar|" +
            "drawer|fab|floating_action|ad_view|ad_container|banner_ad|sponsored|promo|cookie|" +
            "consent|snackbar|toast|status_bar|search_bar|share_bar|menu_bar|overflow_menu|" +
            "bottom_sheet_handle|skip_button)",
        RegexOption.IGNORE_CASE,
    )

    private val positiveIdRegex = Regex(
        "(?:article|content|story|reader|body|post|entry|markdown|prose|document|webview|" +
            "detail|chapter|essay|feed_item_text|message_text)",
        RegexOption.IGNORE_CASE,
    )

    private val negativeIdRegex = Regex(
        "(?:sidebar|footer|header|related|comment|recommend|suggested|trending|social|" +
            "subscribe|newsletter|paywall|banner|promo|ad_|ads_)",
        RegexOption.IGNORE_CASE,
    )

    private val headingIdRegex = Regex(
        "(?:title|headline|subject|heading|h1|h2|h3)",
        RegexOption.IGNORE_CASE,
    )

    private val punctuationRegex = Regex("[.!?,;:。！？，；：]")
    private val sentencePunctRegex = Regex("[.!?。！？]")

    fun distill(
        roots: List<DistillerNode>,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
    ): DistilledResult {
        if (roots.isEmpty()) {
            return DistilledResult(title = null, blocks = emptyList(), totalProseChars = 0, winningContainerScore = 0.0)
        }

        // Pass 1: Prune controls/invisible nodes, merge inline text runs, collapse single-child wrappers
        val prunedRoots = roots.mapNotNull { pruneAndNormalize(it) }
        if (prunedRoots.isEmpty()) {
            return DistilledResult(title = null, blocks = emptyList(), totalProseChars = 0, winningContainerScore = 0.0)
        }

        // Collect global text frequency to penalize repeated boilerplate across cards/items
        val textFrequency = mutableMapOf<String, Int>()
        prunedRoots.forEach { collectTextFrequency(it, textFrequency) }

        // Pass 2: Score candidate containers
        val candidates = mutableListOf<ScoredContainer>()
        prunedRoots.forEach {
            collectCandidates(
                node = it,
                depth = 0,
                screenWidth = screenWidth.coerceAtLeast(1),
                screenHeight = screenHeight.coerceAtLeast(1),
                textFrequency = textFrequency,
                out = candidates,
            )
        }

        val bestCandidate = candidates.maxByOrNull { it.score }
        val winningNodes = if (bestCandidate != null && bestCandidate.score > 0.0) {
            listOf(bestCandidate.node)
        } else {
            prunedRoots
        }

        // Pass 3: Extract blocks, identify title/headings, deduplicate
        val rawExtracts = mutableListOf<RawExtract>()
        winningNodes.forEach { extractBlocksFromSubtree(it, textFrequency, rawExtracts) }

        val deduplicated = deduplicateAndClean(rawExtracts)
        val title = deduplicated.firstOrNull { it.isHeading }?.text
            ?: findFallbackTitle(prunedRoots)

        val blocks = deduplicated.mapIndexed { idx, item ->
            ExtractedBlock(
                id = idx,
                text = item.text,
                isHeading = item.isHeading,
                sourceTag = item.sourceTag,
            )
        }
        val totalProseChars = blocks.sumOf { it.text.length }

        return DistilledResult(
            title = title,
            blocks = blocks,
            totalProseChars = totalProseChars,
            winningContainerScore = bestCandidate?.score ?: 0.0,
        )
    }

    private fun pruneAndNormalize(node: DistillerNode): DistillerNode? {
        if (!node.isVisibleToUser || node.bounds.isEmpty) return null
        if (node.packageName in excludedPackages) return null
        if (node.isEditable || node.isCheckable) return null

        val simpleClass = node.className.substringAfterLast('.')
        if (simpleClass in controlClassSuffixes) return null

        if (excludeIdOrRoleRegex.containsMatchIn(node.viewIdResourceName) ||
            (!node.roleDescription.isNullOrBlank() && excludeIdOrRoleRegex.containsMatchIn(node.roleDescription))
        ) {
            return null
        }

        val normalizedOwnText = effectiveNodeText(node)
        val normalizedChildren = node.children.mapNotNull { pruneAndNormalize(it) }

        // Merge consecutive inline text runs BEFORE dropping short clickable inline links
        val mergedChildren = mergeInlineRuns(node, normalizedChildren)
            .filterNot { child ->
                // Drop surviving standalone short clickable chip/nav labels that weren't part of inline prose
                child.isClickable &&
                    child.children.isEmpty() &&
                    !child.isHeading &&
                    child.text.orEmpty().length < 25 &&
                    !sentencePunctRegex.containsMatchIn(child.text.orEmpty())
            }

        // Collapse single-child non-heading wrappers without own text
        if (normalizedOwnText.isNullOrBlank() && mergedChildren.size == 1 && !node.isHeading) {
            val child = mergedChildren.first()
            val keepWrapper = positiveIdRegex.containsMatchIn(node.viewIdResourceName) || node.isScrollable
            if (!keepWrapper) {
                return child
            }
        }

        if (normalizedOwnText.isNullOrBlank() && mergedChildren.isEmpty()) {
            return null
        }

        return node.copy(
            text = normalizedOwnText,
            children = mergedChildren,
        )
    }

    private fun mergeInlineRuns(
        parent: DistillerNode,
        children: List<DistillerNode>,
    ): List<DistillerNode> {
        if (children.size < 2) return children

        val merged = mutableListOf<DistillerNode>()
        var runBuffer: DistillerNode? = null

        for (child in children) {
            val isInlineTextLeaf = child.children.isEmpty() &&
                !child.text.isNullOrBlank() &&
                !child.isHeading &&
                !isLikelyHeading(child)

            val prev = runBuffer
            if (isInlineTextLeaf && prev != null) {
                val prevText = prev.text.orEmpty()
                val childText = child.text.orEmpty()
                val sameLineSideBySide = abs(prev.bounds.top - child.bounds.top) <= 18 &&
                    child.bounds.left >= prev.bounds.right - 24 &&
                    prev.bounds.width < parent.bounds.width
                val prevIncompleteInline = prevText.length <= 60 &&
                    !sentencePunctRegex.containsMatchIn(prevText.takeLast(2)) &&
                    (parent.bounds.width > parent.bounds.height || sameLineSideBySide)

                if ((sameLineSideBySide || prevIncompleteInline) &&
                    prevText.length + childText.length < 400
                ) {
                    val combinedText = joinInlineText(prevText, childText)
                    runBuffer = prev.copy(
                        text = combinedText,
                        bounds = RectBounds(
                            left = minOf(prev.bounds.left, child.bounds.left),
                            top = minOf(prev.bounds.top, child.bounds.top),
                            right = maxOf(prev.bounds.right, child.bounds.right),
                            bottom = maxOf(prev.bounds.bottom, child.bounds.bottom),
                        ),
                        isClickable = prev.isClickable && child.isClickable,
                    )
                    continue
                }
            }

            if (prev != null) {
                merged += prev
                runBuffer = null
            }
            if (isInlineTextLeaf) {
                runBuffer = child
            } else {
                merged += child
            }
        }
        if (runBuffer != null) {
            merged += runBuffer
        }
        return merged
    }

    private fun joinInlineText(left: String, right: String): String {
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left
        val noSpaceBefore = right.first() in charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '”', '’')
        val noSpaceAfter = left.last() in charArrayOf('(', '[', '“', '‘')
        return if (noSpaceBefore || noSpaceAfter) "$left$right" else "$left $right"
    }

    private fun effectiveNodeText(node: DistillerNode): String? {
        val primary = node.text?.replace(Regex("\\s+"), " ")?.trim()
        if (!primary.isNullOrBlank()) return primary
        val desc = node.contentDescription?.replace(Regex("\\s+"), " ")?.trim()
        if (!desc.isNullOrBlank() && desc != node.hintText && desc.length >= 3) {
            return desc
        }
        return null
    }

    private fun collectTextFrequency(
        node: DistillerNode,
        freq: MutableMap<String, Int>,
    ) {
        val text = node.text
        if (!text.isNullOrBlank()) {
            val key = text.lowercase(Locale.ROOT)
            freq[key] = (freq[key] ?: 0) + 1
        }
        node.children.forEach { collectTextFrequency(it, freq) }
    }

    private data class SubtreeMetrics(
        val totalChars: Int,
        val proseChars: Int,
        val clickableChars: Int,
        val punctuationCount: Int,
        val paragraphCount: Int,
        val repeatedChars: Int,
    )

    private data class ScoredContainer(
        val node: DistillerNode,
        val score: Double,
        val metrics: SubtreeMetrics,
    )

    private fun collectCandidates(
        node: DistillerNode,
        depth: Int,
        screenWidth: Int,
        screenHeight: Int,
        textFrequency: Map<String, Int>,
        out: MutableList<ScoredContainer>,
    ): SubtreeMetrics {
        val childMetrics = node.children.map {
            collectCandidates(it, depth + 1, screenWidth, screenHeight, textFrequency, out)
        }

        val ownText = if (node.children.isEmpty()) node.text.orEmpty() else ""
        val ownLen = ownText.length
        val ownPunct = if (ownLen > 0) punctuationRegex.findAll(ownText).count() else 0
        val ownClickable = if (node.isClickable) ownLen else 0
        val ownProse = if (ownLen >= 40 || sentencePunctRegex.containsMatchIn(ownText)) ownLen else 0
        val ownParagraphs = if (ownLen >= 60) 1 else 0
        val ownRepeated = if (ownLen > 0 && ownLen < 80 && (textFrequency[ownText.lowercase(Locale.ROOT)] ?: 0) >= 3) {
            ownLen
        } else {
            0
        }

        val totalChars = ownLen + childMetrics.sumOf { it.totalChars }
        val proseChars = ownProse + childMetrics.sumOf { it.proseChars }
        val clickableChars = ownClickable + childMetrics.sumOf { it.clickableChars }
        val punctuationCount = ownPunct + childMetrics.sumOf { it.punctuationCount }
        val paragraphCount = ownParagraphs + childMetrics.sumOf { it.paragraphCount }
        val repeatedChars = ownRepeated + childMetrics.sumOf { it.repeatedChars }

        val metrics = SubtreeMetrics(
            totalChars = totalChars,
            proseChars = proseChars,
            clickableChars = clickableChars,
            punctuationCount = punctuationCount,
            paragraphCount = paragraphCount,
            repeatedChars = repeatedChars,
        )

        val simpleClass = node.className.substringAfterLast('.')
        val isContainer = node.isScrollable ||
            simpleClass in containerClassHints ||
            node.children.size >= 2 ||
            depth == 0

        if (isContainer && totalChars >= 40) {
            val clickableRatio = clickableChars.toDouble() / totalChars.coerceAtLeast(1).toDouble()
            val repeatedRatio = repeatedChars.toDouble() / totalChars.coerceAtLeast(1).toDouble()
            val punctDensity = punctuationCount.toDouble() / (totalChars / 100.0).coerceAtLeast(1.0)

            val widthRatio = (node.bounds.width.toDouble() / screenWidth).coerceIn(0.0, 1.0)
            val heightRatio = (node.bounds.height.toDouble() / screenHeight).coerceIn(0.0, 1.0)
            val geometryMultiplier = when {
                widthRatio < 0.35 || heightRatio < 0.08 -> 0.45
                widthRatio >= 0.70 && heightRatio >= 0.30 -> 1.25
                else -> 1.0
            }

            val semanticBonus = when {
                positiveIdRegex.containsMatchIn(node.viewIdResourceName) -> 1.35
                negativeIdRegex.containsMatchIn(node.viewIdResourceName) -> 0.35
                simpleClass == "WebView" -> 1.25
                node.isScrollable -> 1.15
                else -> 1.0
            }

            val rawContentScore = (proseChars * 1.2 + totalChars * 0.4 + paragraphCount * 45.0) *
                (1.0 + punctDensity.coerceAtMost(4.0) * 0.15) *
                sqrt(node.children.size.coerceAtLeast(1).toDouble()).coerceAtMost(4.0)

            val linkPenalty = (1.0 - clickableRatio * 0.85).coerceIn(0.15, 1.0)
            val boilerplatePenalty = (1.0 - repeatedRatio * 0.8).coerceIn(0.2, 1.0)
            val depthBonus = 1.0 + (depth.coerceAtMost(6) * 0.04)

            val score = rawContentScore * geometryMultiplier * semanticBonus * linkPenalty * boilerplatePenalty * depthBonus
            out += ScoredContainer(node = node, score = score, metrics = metrics)
        }

        return metrics
    }

    private data class RawExtract(
        val text: String,
        val isHeading: Boolean,
        val sourceTag: String?,
        val isClickable: Boolean,
    )

    private fun extractBlocksFromSubtree(
        node: DistillerNode,
        textFrequency: Map<String, Int>,
        out: MutableList<RawExtract>,
    ) {
        val text = node.text
        if (!text.isNullOrBlank() && node.children.isEmpty()) {
            val lower = text.lowercase(Locale.ROOT)
            val freq = textFrequency[lower] ?: 1
            if (freq >= 3 && text.length < 40 && !sentencePunctRegex.containsMatchIn(text)) {
                return
            }
            val heading = isLikelyHeading(node)
            if ((heading && text.length >= 3) || text.length >= 15 || sentencePunctRegex.containsMatchIn(text)) {
                out += RawExtract(
                    text = text,
                    isHeading = heading,
                    sourceTag = node.viewIdResourceName.takeIf { it.isNotBlank() },
                    isClickable = node.isClickable,
                )
            }
            return
        }

        if (!text.isNullOrBlank() && node.children.isNotEmpty()) {
            val childTexts = node.children.mapNotNull { it.text }.toSet()
            if (text !in childTexts && text.length >= 15) {
                out += RawExtract(
                    text = text,
                    isHeading = isLikelyHeading(node),
                    sourceTag = node.viewIdResourceName.takeIf { it.isNotBlank() },
                    isClickable = node.isClickable,
                )
            }
        }

        node.children.forEach { extractBlocksFromSubtree(it, textFrequency, out) }
    }

    private fun isLikelyHeading(node: DistillerNode): Boolean {
        if (node.isHeading) return true
        if (node.roleDescription?.contains("heading", ignoreCase = true) == true) return true
        val text = node.text.orEmpty()
        if (text.length in 4..110 &&
            headingIdRegex.containsMatchIn(node.viewIdResourceName) &&
            !text.endsWith('.')
        ) {
            return true
        }
        return false
    }

    private fun deduplicateAndClean(items: List<RawExtract>): List<RawExtract> {
        if (items.isEmpty()) return emptyList()
        val result = mutableListOf<RawExtract>()
        val seenBodyHashes = mutableSetOf<String>()
        var lastText: String? = null

        for (item in items) {
            val clean = item.text.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) continue
            val norm = clean.lowercase(Locale.ROOT)
            if (norm == lastText) continue
            if (clean.length >= 25 && !seenBodyHashes.add(norm)) continue
            lastText = norm
            result += item.copy(text = clean)
        }
        return result
    }

    private fun findFallbackTitle(roots: List<DistillerNode>): String? {
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val text = current.text
            if (!text.isNullOrBlank() && isLikelyHeading(current)) {
                return text
            }
            current.children.forEach { queue.addLast(it) }
        }
        return null
    }
}
