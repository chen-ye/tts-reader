package io.github.chenye.ttsreader.extract

import io.github.chenye.ttsreader.model.ExtractedBlock
import java.util.IdentityHashMap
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
    val chromeRole: String? = null,
    val isWebContent: Boolean = false,
    val cssDisplay: String? = null,
    val targetUrl: String? = null,
    val clickableScore: Int? = null,
    val hasImage: Boolean = false,
    val offscreen: Boolean = false,
    val unclippedTop: Int? = null,
    val unclippedBottom: Int? = null,
    internal val linkCharCount: Int = 0,
    internal val hadLeadingWhitespace: Boolean = false,
    internal val hadTrailingWhitespace: Boolean = false,
    internal val precededByWhitespaceNode: Boolean = false,
)

data class DistilledResult(
    val title: String?,
    val blocks: List<ExtractedBlock>,
    val totalProseChars: Int,
    val winningContainerScore: Double,
    val collapsedSectionsDetected: Boolean = false,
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

    private val proseBlockChromeRoles = setOf(
        "paragraph",
        "heading",
        "listItem",
        "blockquote",
        "pre",
        "caption",
        "figcaption",
    )

    private val inlineChromeRoles = setOf(
        "staticText",
        "inlineTextBox",
        "link",
        "emphasis",
        "strong",
        "code",
        "abbr",
        "time",
        "mark",
        "superscript",
        "subscript",
        "ruby",
        "rubyAnnotation",
    )

    private val inlineCssDisplays = setOf(
        "inline",
        "inline-block",
    )

    private val citationChromeRoles = setOf(
        "docNoteRef",
        "docBackLink",
        "docBiblioRef",
        "docFootnote",
        "docEndnote",
    )

    private val structuralBlockChromeRoles = setOf(
        "article",
        "main",
        "region",
        "list",
        "rootWebArea",
        "document",
        "table",
        "row",
    )

    private val webNoiseChromeRoles = setOf(
        "banner",
        "navigation",
        "complementary",
        "contentInfo",
        "form",
        "search",
        "dialog",
        "alertDialog",
        "menu",
        "menuBar",
        "tabList",
        "tab",
        "status",
        "tooltip",
        "button",
    )

    private val excludeIdOrRoleRegex = Regex(
        "(?:toolbar|action_bar(?!_root)|bottom_nav|bottom_bar|tab_bar|tab_layout|navigation_bar|nav_bar|" +
            "drawer|fab|floating_action|(?<![a-zA-Z0-9])ad_view|(?<![a-zA-Z0-9])ad_container|banner_ad|sponsored|promo|cookie|" +
            "consent|snackbar|toast|status_bar|search_bar|share_bar|menu_bar|overflow_menu|" +
            "bottom_sheet_handle|skip_button)",
        RegexOption.IGNORE_CASE,
    )

    private val positiveIdRegex = Regex(
        "(?:article|content|story|reader|body|post|entry|markdown|prose|document|webview|" +
            "detail|chapter|essay|feed_item_text|message_text|maincontent)",
        RegexOption.IGNORE_CASE,
    )

    private val negativeIdRegex = Regex(
        "(?i:sidebar|footer|related|comment|recommend|suggested|trending|social|" +
            "subscribe|newsletter|paywall|banner|promo)|" +
            "(?<![a-zA-Z0-9])(?i:ads?)(?![a-zA-Z0-9])|" +
            "(?<![a-zA-Z0-9])(?:[Aa]ds?(?=[A-Z])|ADS?(?=[A-Z][a-z]))|" +
            "(?<=[a-z0-9])Ads?(?![a-z])",
    )

    private val headingIdRegex = Regex(
        "(?:title|headline|subject|heading|h1|h2|h3)",
        RegexOption.IGNORE_CASE,
    )

    private val punctuationRegex = Regex("[.!?,;:。！？，；：]")
    private val sentencePunctRegex = Regex("[.!?。！？]")
    private val abbreviationEndRegex = Regex(
        "(?:\\b(?:U\\.S|U\\.K|E\\.U|Dr|Mr|Mrs|Ms|Prof|Sr|Jr|St|vs|etc|e\\.g|i\\.e|No|Fig|Jan|Feb|Mar|Apr|Aug|Sept|Oct|Nov|Dec))\\.$",
        RegexOption.IGNORE_CASE,
    )

    private val invisibleCharsRegex = Regex("[\\u200B\\u200C\\u200D\\uFEFF\\u00AD]")
    private val encodedUrlRegex = Regex("https?%3A%2F%2F\\S+", RegexOption.IGNORE_CASE)
    private val rawUrlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val mediaExtensionRegex = Regex("^\\S+\\.(?:png|jpe?g|webp|gif|svg|avif|mp4|webm|ico)$", RegexOption.IGNORE_CASE)
    private val underscoreAssetRegex = Regex("^[A-Za-z0-9-]+(?:_[A-Za-z0-9-]+)+$")
    private val kebabAssetWithDigitsRegex = Regex("^(?=.*\\d)[A-Za-z0-9]+(?:-[A-Za-z0-9]+){2,}$")
    private val standaloneLowerKebabRegex = Regex("^[a-z0-9]+(?:-[a-z0-9]+)+$")
    private val spaceBeforePunctRegex = Regex("\\s+([.,;:!?%\\)\\]}])")
    private val citationRefTextRegex = Regex("^(?:\\[(?:\\d+|[a-z]|citation needed|note \\d+)]|↑)$", RegexOption.IGNORE_CASE)
    private val headingCopyLinkPrefixRegex = Regex(
        "^(?:copy link|permalink|link to(?: this)?(?: section| heading)?)\\s*:\\s*",
        RegexOption.IGNORE_CASE,
    )
    private val headingAnchorGlyphRegex = Regex("^(?:#|¶|🔗)\\s+|\\s+(?:#|¶|🔗)$")
    private val headingAnchorOnlyRegex = Regex("^(?:copy link.*|permalink.*|link to.*|#|¶|🔗)$", RegexOption.IGNORE_CASE)

    private val inlineBoilerplateNoiseRegex = Regex(
        "^(?:advertising|advertisement|sponsored|from our sponsor\\b.*|unable to play media\\.?|" +
            "(?:skip past|after) newsletter promotion|loading\\.\\.\\.|share|print)$",
        RegexOption.IGNORE_CASE,
    )

    private val alwaysTerminalSectionRegex = Regex(
        "^(?:references|external links|further reading|bibliography|footnotes|" +
            "comments|disqus comments|join the discussion(?:\\.{3}|…)?|discussion about this post|" +
            "discuss online|powered by disqus|\\d+\\s+comments?|" +
            "most read|most viewed|trending(?: stories| now)?|" +
            "related(?: articles| stories| posts| links| tags| topics)?|" +
            "similar content(?: being viewed by others)?|" +
            "explore related subjects|explore more on these topics|" +
            "filed in(?:\\s*\\(.*\\))?|reuse this content|follow on social media)$",
        RegexOption.IGNORE_CASE,
    )

    private val carouselOrWidgetHeadingRegex = Regex(
        "^(?:similar content(?: being viewed by others)?|related(?: articles| stories| posts| links| tags| topics)?|" +
            "further reading|most read|most viewed|explore related subjects|explore more on these topics)$",
        RegexOption.IGNORE_CASE,
    )

    private val genericCtaTailRegex = Regex(
        "^(?:already a member\\b.*|log in (?:with|to hide).*|or sign up with .*|" +
            "powered by disqus|join the discussion.*|do not sell my (?:personal )?data|" +
            "please keep the conversation civil.*|unsubscribe|manage preferences|" +
            "privacy policy|terms of (?:service|use)|collection notice|" +
            "subscribe to receive.*|you must be logged in.*|sign in to comment.*)$",
        RegexOption.IGNORE_CASE,
    )

    private val citationLineRegex = Regex(
        "^(?:↑\\s|\\[\\d+]|\\d+\\.\\s+\\S+|(?:retrieved|archived)\\s+\\d{4})",
        RegexOption.IGNORE_CASE,
    )

    private val commentChromeLineRegex = Regex(
        "^(?:comment by\\s+|view\\s+.+'s profile|\\d+\\s+repl(?:y|ies)|\\d+\\s+more comments?|" +
            "log in with|or sign up with|powered by disqus|join the discussion|best|newest|oldest|" +
            "subscribe|privacy|do not sell my data)",
        RegexOption.IGNORE_CASE,
    )

    fun distill(
        roots: List<DistillerNode>,
        screenWidth: Int = 1080,
        screenHeight: Int = 2400,
    ): DistilledResult {
        if (roots.isEmpty()) {
            return DistilledResult(
                title = null,
                blocks = emptyList(),
                totalProseChars = 0,
                winningContainerScore = 0.0,
                collapsedSectionsDetected = false,
            )
        }

        // Pass 1: Prune controls/invisible nodes, assemble prose blocks & inline runs, collapse wrappers
        val webDescendantMemo = IdentityHashMap<DistillerNode, Boolean>()
        val prunedStep1 = roots.mapNotNull {
            pruneAndNormalize(it, inWebContent = false, webDescendantMemo = webDescendantMemo)
        }
        if (prunedStep1.isEmpty()) {
            return DistilledResult(
                title = null,
                blocks = emptyList(),
                totalProseChars = 0,
                winningContainerScore = 0.0,
                collapsedSectionsDetected = false,
            )
        }

        // Pass 1b: Prune high-link-density sub-containers (nav/related/tag/card lists)
        val prunedRoots = prunedStep1.mapNotNull { pruneHighLinkDensitySubtrees(it) }
        if (prunedRoots.isEmpty()) {
            return DistilledResult(
                title = null,
                blocks = emptyList(),
                totalProseChars = 0,
                winningContainerScore = 0.0,
                collapsedSectionsDetected = false,
            )
        }

        // Collect global text frequency to penalize repeated boilerplate across cards/items
        val textFrequency = mutableMapOf<String, Int>()
        prunedRoots.forEach { collectTextFrequency(it, textFrequency) }

        // Pass 2: Score candidate containers and merge high-prose sibling sections
        val candidates = mutableListOf<ScoredContainer>()
        val parentMap = IdentityHashMap<DistillerNode, DistillerNode>()
        val metricsMap = IdentityHashMap<DistillerNode, SubtreeMetrics>()
        prunedRoots.forEach {
            collectCandidates(
                node = it,
                parent = null,
                depth = 0,
                screenWidth = screenWidth.coerceAtLeast(1),
                screenHeight = screenHeight.coerceAtLeast(1),
                textFrequency = textFrequency,
                parentMap = parentMap,
                metricsMap = metricsMap,
                out = candidates,
            )
        }

        val bestCandidate = candidates.maxByOrNull { it.score }
        val winningNodes = selectWinningNodes(
            prunedRoots = prunedRoots,
            bestCandidate = bestCandidate,
            parentMap = parentMap,
            metricsMap = metricsMap,
        )

        // Pass 3: Extract blocks, identify title/headings, deduplicate, detect collapsed state, prune terminal noise
        val rawExtracts = mutableListOf<RawExtract>()
        winningNodes.forEach { extractBlocksFromSubtree(it, textFrequency, rawExtracts) }

        val deduplicated = deduplicateAndClean(rawExtracts)
        val prePrunedBlocks = deduplicated.mapIndexed { idx, item ->
            ExtractedBlock(
                id = idx,
                text = item.text,
                isHeading = item.isHeading,
                sourceTag = item.sourceTag,
            )
        }
        val collapsedDetected = detectCollapsedSections(prePrunedBlocks)
        val finalBlocks = pruneTerminalSectionsAndCarousels(prePrunedBlocks)
        val title = finalBlocks.firstOrNull { it.isHeading }?.text
            ?: findFallbackTitle(prunedRoots)
        val totalProseChars = finalBlocks.sumOf { it.text.length }

        return DistilledResult(
            title = title,
            blocks = finalBlocks,
            totalProseChars = totalProseChars,
            winningContainerScore = bestCandidate?.score ?: 0.0,
            collapsedSectionsDetected = collapsedDetected,
        )
    }

    private fun isImageOnlyNode(node: DistillerNode): Boolean {
        val simpleClass = node.className.substringAfterLast('.')
        val role = node.chromeRole
        if (simpleClass == "Image" || simpleClass == "ImageView" || role == "image") return true
        if (node.roleDescription?.equals("image", ignoreCase = true) == true ||
            node.roleDescription?.equals("graphic", ignoreCase = true) == true
        ) {
            return true
        }
        if (node.hasImage &&
            role != "figcaption" &&
            role !in proseBlockChromeRoles &&
            role !in structuralBlockChromeRoles &&
            (node.children.isEmpty() || node.children.all { isImageOnlyNode(it) })
        ) {
            return true
        }
        return false
    }

    private fun hasValidWebViewDescendant(
        node: DistillerNode,
        memo: IdentityHashMap<DistillerNode, Boolean>,
    ): Boolean {
        memo[node]?.let { return it }
        val result = computeHasValidWebViewDescendant(node, memo)
        memo[node] = result
        return result
    }

    private fun computeHasValidWebViewDescendant(
        node: DistillerNode,
        memo: IdentityHashMap<DistillerNode, Boolean>,
    ): Boolean {
        if (node.bounds.isEmpty) return false
        if (node.packageName in excludedPackages) return false
        if (node.isEditable || node.isCheckable) return false
        val simpleClass = node.className.substringAfterLast('.')
        if (simpleClass in controlClassSuffixes) return false
        if (isImageOnlyNode(node)) return false
        val role = node.chromeRole
        if (role != null && (role in webNoiseChromeRoles || role in citationChromeRoles)) return false

        val isSemanticContent = role in proseBlockChromeRoles ||
            role in setOf("article", "main") ||
            positiveIdRegex.containsMatchIn(node.viewIdResourceName)
        if (!isSemanticContent && (
                excludeIdOrRoleRegex.containsMatchIn(node.viewIdResourceName) ||
                    (!node.roleDescription.isNullOrBlank() && excludeIdOrRoleRegex.containsMatchIn(node.roleDescription))
                )
        ) {
            return false
        }

        if (node.isWebContent || simpleClass == "WebView" || !role.isNullOrBlank()) {
            return node.isVisibleToUser
        }

        return node.children.any { hasValidWebViewDescendant(it, memo) }
    }

    private fun pruneAndNormalize(
        node: DistillerNode,
        inWebContent: Boolean,
        webDescendantMemo: IdentityHashMap<DistillerNode, Boolean>,
    ): DistillerNode? {
        val simpleClass = node.className.substringAfterLast('.')
        val nowInWeb = inWebContent ||
            node.isWebContent ||
            simpleClass == "WebView" ||
            !node.chromeRole.isNullOrBlank()

        // Empty-bounds native nodes (e.g., collapsed 0.dp panes like ReadYou's hidden listPane)
        // and empty-bounds WebView roots are pruned before entering web content.
        if (!inWebContent && node.bounds.isEmpty) return null

        // Do not enter invisible/exiting/offscreen-pager WebView roots; once inside web content,
        // offscreen web descendants (isVisibleToUser = false or clipped bounds) remain kept.
        if (!inWebContent && nowInWeb && !node.isVisibleToUser) return null

        // Outside WebView, Compose AndroidViewHolder / ViewFactoryHolder sets isVisibleToUser = false
        // while holding non-empty bounds and a visible WebView child; allow only genuine WebView-hosting wrappers through.
        if (!nowInWeb && !node.isVisibleToUser && !hasValidWebViewDescendant(node, webDescendantMemo)) {
            return null
        }
        if (node.packageName in excludedPackages) return null
        if (node.isEditable || node.isCheckable) return null
        if (simpleClass in controlClassSuffixes) return null

        val role = node.chromeRole
        if (isImageOnlyNode(node)) return null
        if (role != null && (role in webNoiseChromeRoles || role in citationChromeRoles)) return null

        val isSemanticContent = role in proseBlockChromeRoles ||
            role in setOf("article", "main") ||
            positiveIdRegex.containsMatchIn(node.viewIdResourceName)

        if (!isSemanticContent && (
                excludeIdOrRoleRegex.containsMatchIn(node.viewIdResourceName) ||
                    (!node.roleDescription.isNullOrBlank() && excludeIdOrRoleRegex.containsMatchIn(node.roleDescription))
                )
        ) {
            return null
        }

        // Atomic prose/heading/listItem/blockquote block assembly inside WebView/Chrome
        if (role in proseBlockChromeRoles && !hasNestedBlockChildren(node)) {
            val assembled = collectInlineBlockResult(node, insideHeading = role == "heading")
            if (assembled != null) {
                val heading = role == "heading" || isLikelyHeading(node, assembled.text)
                val finalText = if (heading) cleanHeadingText(assembled.text) else assembled.text
                if (finalText.isNotEmpty() && !inlineBoilerplateNoiseRegex.matches(finalText)) {
                    return node.copy(
                        text = finalText,
                        children = emptyList(),
                        isHeading = heading,
                        isClickable = node.isClickable && !heading,
                        isWebContent = nowInWeb,
                        linkCharCount = assembled.linkChars,
                        hadLeadingWhitespace = assembled.hadLeadingWhitespace,
                        hadTrailingWhitespace = assembled.hadTrailingWhitespace,
                    )
                }
            }
            return null
        }

        // Collapse inline containers (links, emphasis, inline spans) cleanly into leaf runs
        val isInlineContainer = (role in inlineChromeRoles || node.cssDisplay in inlineCssDisplays) &&
            role !in proseBlockChromeRoles &&
            role !in structuralBlockChromeRoles &&
            node.children.isNotEmpty() &&
            !hasNestedBlockChildren(node)

        if (isInlineContainer) {
            val assembled = collectInlineBlockResult(node, insideHeading = false)
            if (assembled != null && !inlineBoilerplateNoiseRegex.matches(assembled.text)) {
                val resolvedBounds = if (!assembled.bounds.isEmpty && (node.bounds.isEmpty || assembled.bounds.area < node.bounds.area)) {
                    assembled.bounds
                } else {
                    node.bounds
                }
                return node.copy(
                    text = assembled.text,
                    bounds = resolvedBounds,
                    children = emptyList(),
                    isWebContent = nowInWeb,
                    linkCharCount = assembled.linkChars,
                    hadLeadingWhitespace = assembled.hadLeadingWhitespace,
                    hadTrailingWhitespace = assembled.hadTrailingWhitespace,
                )
            }
            return null
        }

        val effectiveOwn = if (!nowInWeb && !node.isVisibleToUser) {
            null
        } else {
            effectiveNodeTextWithWhitespace(node, isStandalone = node.children.isEmpty())
                ?.let { eff ->
                    val candidateText = if (isLikelyHeading(node, eff.text)) cleanHeadingText(eff.text) else eff.text
                    if (candidateText.isNotEmpty() && !inlineBoilerplateNoiseRegex.matches(candidateText)) {
                        eff.copy(text = candidateText)
                    } else {
                        null
                    }
                }
        }
        val normalizedOwnText = effectiveOwn?.text

        var sawWhitespaceNode = false
        val normalizedChildren = ArrayList<DistillerNode>(node.children.size)
        for (rawChild in node.children) {
            if (isWhitespaceOnlyNode(rawChild)) {
                sawWhitespaceNode = true
                continue
            }
            val prunedChild = pruneAndNormalize(rawChild, nowInWeb, webDescendantMemo)
            if (prunedChild != null) {
                normalizedChildren += if (sawWhitespaceNode) {
                    sawWhitespaceNode = false
                    prunedChild.copy(precededByWhitespaceNode = true)
                } else {
                    prunedChild
                }
            }
        }
        if (sawWhitespaceNode && normalizedChildren.isNotEmpty()) {
            val last = normalizedChildren.last()
            if (!last.hadTrailingWhitespace) {
                normalizedChildren[normalizedChildren.lastIndex] = last.copy(hadTrailingWhitespace = true)
            }
        }

        // Merge consecutive inline text & link runs BEFORE filtering standalone clickable chips
        val mergedChildren = mergeInlineRuns(node, normalizedChildren, nowInWeb)
            .filterNot { child ->
                // Never delete prose blocks, headings, or links inside prose; only drop standalone short UI chips
                child.isClickable &&
                    child.children.isEmpty() &&
                    !child.isHeading &&
                    child.chromeRole !in proseBlockChromeRoles &&
                    child.chromeRole != "link" &&
                    child.cssDisplay !in inlineCssDisplays &&
                    child.text.orEmpty().length < 25 &&
                    !sentencePunctRegex.containsMatchIn(child.text.orEmpty())
            }

        // Collapse single-child non-heading wrappers without own text
        if (normalizedOwnText.isNullOrBlank() && mergedChildren.size == 1 && !node.isHeading && role !in proseBlockChromeRoles) {
            val child = mergedChildren.first()
            val keepWrapper = positiveIdRegex.containsMatchIn(node.viewIdResourceName) ||
                node.isScrollable ||
                role in setOf("article", "main", "rootWebArea") ||
                simpleClass == "WebView"
            if (!keepWrapper) {
                val preceded = child.precededByWhitespaceNode || node.precededByWhitespaceNode
                val leading = child.hadLeadingWhitespace || node.hadLeadingWhitespace
                val trailing = child.hadTrailingWhitespace || node.hadTrailingWhitespace
                return if (preceded != child.precededByWhitespaceNode ||
                    leading != child.hadLeadingWhitespace ||
                    trailing != child.hadTrailingWhitespace
                ) {
                    child.copy(
                        precededByWhitespaceNode = preceded,
                        hadLeadingWhitespace = leading,
                        hadTrailingWhitespace = trailing,
                    )
                } else {
                    child
                }
            }
        }

        if (normalizedOwnText.isNullOrBlank() && mergedChildren.isEmpty()) {
            return null
        }

        return node.copy(
            text = normalizedOwnText,
            children = mergedChildren,
            isWebContent = nowInWeb,
            hadLeadingWhitespace = effectiveOwn?.hadLeadingWhitespace ?: false,
            hadTrailingWhitespace = effectiveOwn?.hadTrailingWhitespace ?: false,
        )
    }

    private fun hasNestedBlockChildren(node: DistillerNode): Boolean {
        for (child in node.children) {
            val r = child.chromeRole
            if (r in proseBlockChromeRoles || r in structuralBlockChromeRoles) return true
            if (child.cssDisplay == "block" &&
                r !in inlineChromeRoles &&
                child.children.any { it.chromeRole in proseBlockChromeRoles || it.chromeRole in structuralBlockChromeRoles }
            ) {
                return true
            }
            if (hasNestedBlockChildren(child)) return true
        }
        return false
    }

    private data class InlineAssembly(
        val text: String,
        val linkChars: Int,
        val bounds: RectBounds,
        val hadLeadingWhitespace: Boolean,
        val hadTrailingWhitespace: Boolean,
    )

    private fun collectInlineBlockResult(
        node: DistillerNode,
        insideHeading: Boolean,
        inClickableContext: Boolean = false,
    ): InlineAssembly? {
        if (node.packageName in excludedPackages) return null
        if (node.isEditable || node.isCheckable) return null
        val simpleClass = node.className.substringAfterLast('.')
        if (simpleClass in controlClassSuffixes) return null
        val role = node.chromeRole
        if (isImageOnlyNode(node)) return null
        if (role != null && (role in webNoiseChromeRoles || role in citationChromeRoles)) return null
        if (role !in proseBlockChromeRoles &&
            role !in inlineChromeRoles &&
            node.cssDisplay !in inlineCssDisplays &&
            !positiveIdRegex.containsMatchIn(node.viewIdResourceName) &&
            excludeIdOrRoleRegex.containsMatchIn(node.viewIdResourceName)
        ) {
            return null
        }

        val clickableHere = inClickableContext || node.isClickable || role == "link"
        val preserveCode = role == "code" || role == "pre"

        // Static text nodes already hold the full text; do not duplicate inlineTextBox line-wrap children
        if (role == "staticText") {
            val own = effectiveNodeTextWithWhitespace(node, isStandalone = false, preserveCodeTokens = preserveCode)
            if (own != null && own.text.isNotBlank()) {
                return InlineAssembly(
                    text = own.text,
                    linkChars = if (clickableHere) own.text.length else 0,
                    bounds = node.bounds,
                    hadLeadingWhitespace = own.hadLeadingWhitespace,
                    hadTrailingWhitespace = own.hadTrailingWhitespace,
                )
            }
        }

        if (node.children.isNotEmpty()) {
            val parts = mutableListOf<InlineAssembly>()
            val partPrecededByWhitespace = mutableListOf<Boolean>()
            var sawWhitespaceNode = false
            for (child in node.children) {
                if (isWhitespaceOnlyNode(child)) {
                    sawWhitespaceNode = true
                    continue
                }
                val part = collectInlineBlockResult(
                    node = child,
                    insideHeading = insideHeading,
                    inClickableContext = clickableHere,
                )
                if (part != null && part.text.isNotBlank()) {
                    if (insideHeading &&
                        (child.chromeRole == "link" || child.isClickable) &&
                        headingAnchorOnlyRegex.matches(part.text)
                    ) {
                        continue
                    }
                    if (child.chromeRole == "link" && citationRefTextRegex.matches(part.text)) {
                        continue
                    }
                    parts += part
                    partPrecededByWhitespace += sawWhitespaceNode
                    sawWhitespaceNode = false
                }
            }
            if (parts.isNotEmpty()) {
                val first = parts.first()
                var acc = first.text
                var accBounds = first.bounds
                var lastPartBounds = first.bounds
                var accTrailingWhitespace = first.hadTrailingWhitespace
                var totalLinkChars = first.linkChars
                for (i in 1 until parts.size) {
                    val p = parts[i]
                    if (insideHeading && acc.equals(p.text, ignoreCase = true)) continue
                    acc = joinInlineText(
                        left = acc,
                        right = p.text,
                        leftBounds = lastPartBounds,
                        rightBounds = p.bounds,
                        leftHadTrailingWhitespace = accTrailingWhitespace,
                        rightHadLeadingWhitespace = p.hadLeadingWhitespace,
                        hadWhitespaceBetween = partPrecededByWhitespace[i],
                    )
                    accBounds = combineBounds(accBounds, p.bounds)
                    lastPartBounds = p.bounds
                    accTrailingWhitespace = p.hadTrailingWhitespace
                    totalLinkChars += p.linkChars
                }
                val cleaned = cleanProseString(
                    acc,
                    preserveCodeTokens = preserveCode,
                    isStandaloneBlock = node.chromeRole in proseBlockChromeRoles,
                )
                if (cleaned.isNotEmpty()) {
                    val resolvedBounds = if (!node.bounds.isEmpty && (accBounds.isEmpty || node.bounds.area < accBounds.area)) {
                        node.bounds
                    } else {
                        accBounds
                    }
                    return InlineAssembly(
                        text = cleaned,
                        linkChars = totalLinkChars.coerceAtMost(cleaned.length),
                        bounds = resolvedBounds,
                        hadLeadingWhitespace = first.hadLeadingWhitespace || partPrecededByWhitespace.first(),
                        hadTrailingWhitespace = accTrailingWhitespace || sawWhitespaceNode,
                    )
                }
            }
            return null
        }

        val own = effectiveNodeTextWithWhitespace(
            node,
            isStandalone = node.chromeRole in proseBlockChromeRoles,
            preserveCodeTokens = preserveCode,
        ) ?: return null
        if (insideHeading && clickableHere && headingAnchorOnlyRegex.matches(own.text)) return null
        if (role == "link" && citationRefTextRegex.matches(own.text)) return null
        return InlineAssembly(
            text = own.text,
            linkChars = if (clickableHere) own.text.length else 0,
            bounds = node.bounds,
            hadLeadingWhitespace = own.hadLeadingWhitespace,
            hadTrailingWhitespace = own.hadTrailingWhitespace,
        )
    }

    private fun mergeInlineRuns(
        parent: DistillerNode,
        children: List<DistillerNode>,
        inWebContent: Boolean,
    ): List<DistillerNode> {
        if (children.size < 2) return children

        val merged = mutableListOf<DistillerNode>()
        var runBuffer: DistillerNode? = null
        var lastRunBounds = RectBounds(0, 0, 0, 0)

        for (child in children) {
            val isProseBlock = child.chromeRole in proseBlockChromeRoles
            val isInlineTextLeaf = child.children.isEmpty() &&
                !child.text.isNullOrBlank() &&
                !child.isHeading &&
                !isLikelyHeading(child) &&
                !isProseBlock

            val prev = runBuffer
            if (isInlineTextLeaf && prev != null) {
                val prevText = prev.text.orEmpty()
                val childText = child.text.orEmpty()
                val sameLineSideBySide = !lastRunBounds.isEmpty && !child.bounds.isEmpty &&
                    abs(lastRunBounds.top - child.bounds.top) <= 18 &&
                    child.bounds.left >= lastRunBounds.right - 24 &&
                    prev.bounds.width < parent.bounds.width

                val isInlineRolePair = prev.chromeRole in inlineChromeRoles ||
                    child.chromeRole in inlineChromeRoles ||
                    prev.cssDisplay in inlineCssDisplays ||
                    child.cssDisplay in inlineCssDisplays

                val bothExplicitBlocks = prev.cssDisplay == "block" &&
                    child.cssDisplay == "block" &&
                    prev.chromeRole !in inlineChromeRoles &&
                    child.chromeRole !in inlineChromeRoles

                val endsSentence = endsWithRealSentenceTerminator(prevText)
                val childContinuesClause = childText.firstOrNull()?.let { ch ->
                    ch.isLowerCase() || ch in charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '”', '’', '\'')
                } == true

                val shouldMerge = if (bothExplicitBlocks) {
                    sameLineSideBySide || childContinuesClause
                } else if (inWebContent) {
                    sameLineSideBySide ||
                        isInlineRolePair ||
                        !endsSentence ||
                        childContinuesClause
                } else {
                    val prevIncompleteInline = prevText.length <= 120 &&
                        !endsSentence &&
                        (parent.bounds.width > parent.bounds.height || sameLineSideBySide || childContinuesClause)
                    (sameLineSideBySide || prevIncompleteInline)
                }

                if (shouldMerge) {
                    val combinedText = joinInlineText(
                        left = prevText,
                        right = childText,
                        leftBounds = lastRunBounds,
                        rightBounds = child.bounds,
                        leftHadTrailingWhitespace = prev.hadTrailingWhitespace,
                        rightHadLeadingWhitespace = child.hadLeadingWhitespace,
                        hadWhitespaceBetween = child.precededByWhitespaceNode,
                    )
                    val prevClickableChars = maxOf(if (prev.isClickable || prev.chromeRole == "link") prevText.length else 0, prev.linkCharCount)
                    val childClickableChars = maxOf(if (child.isClickable || child.chromeRole == "link") childText.length else 0, child.linkCharCount)
                    // Never promote chromeRole="link" onto a merged non-link prose block.
                    val mergedRole = when {
                        prev.chromeRole == "link" && child.chromeRole == "link" -> "link"
                        prev.chromeRole != null && prev.chromeRole != "link" -> prev.chromeRole
                        child.chromeRole != null && child.chromeRole != "link" -> child.chromeRole
                        else -> null
                    }
                    runBuffer = prev.copy(
                        text = combinedText,
                        bounds = combineBounds(prev.bounds, child.bounds),
                        isClickable = prev.isClickable && child.isClickable,
                        chromeRole = mergedRole,
                        cssDisplay = prev.cssDisplay ?: child.cssDisplay,
                        isWebContent = prev.isWebContent || child.isWebContent,
                        linkCharCount = (prevClickableChars + childClickableChars).coerceAtMost(combinedText.length),
                        hadLeadingWhitespace = prev.hadLeadingWhitespace,
                        hadTrailingWhitespace = child.hadTrailingWhitespace,
                        precededByWhitespaceNode = prev.precededByWhitespaceNode,
                    )
                    lastRunBounds = child.bounds
                    continue
                }
            }

            if (prev != null) {
                merged += prev
                runBuffer = null
            }
            if (isInlineTextLeaf) {
                runBuffer = child
                lastRunBounds = child.bounds
            } else {
                merged += child
                lastRunBounds = RectBounds(0, 0, 0, 0)
            }
        }
        if (runBuffer != null) {
            merged += runBuffer
        }
        return merged
    }

    private fun pruneHighLinkDensitySubtrees(node: DistillerNode): DistillerNode? {
        val result = pruneHighLinkDensityRecursive(node)
        return result.node
    }

    private data class DensityPruneResult(
        val node: DistillerNode?,
        val totalChars: Int,
        val clickableChars: Int,
        val leafCount: Int,
        val nonLinkProseChars: Int,
    )

    private fun pruneHighLinkDensityRecursive(node: DistillerNode): DensityPruneResult {
        if (node.children.isEmpty()) {
            val txt = node.text.orEmpty()
            val len = txt.length
            val clickLen = if (len == 0) {
                0
            } else {
                maxOf(if (node.isClickable || node.chromeRole == "link") len else 0, node.linkCharCount)
            }
            val isRealNonLinkProse = len >= 80 &&
                clickLen < len * 0.50 &&
                sentencePunctRegex.containsMatchIn(txt)
            return DensityPruneResult(
                node = node,
                totalChars = len,
                clickableChars = clickLen,
                leafCount = if (len > 0) 1 else 0,
                nonLinkProseChars = if (isRealNonLinkProse) len else 0,
            )
        }

        val childResults = node.children.map { pruneHighLinkDensityRecursive(it) }
        val keptChildren = childResults.mapNotNull { it.node }
        val ownLen = if (keptChildren.isEmpty()) node.text.orEmpty().length else 0
        val totalChars = ownLen + childResults.sumOf { it.totalChars }
        val clickableChars = childResults.sumOf { it.clickableChars }
        val leafCount = (if (ownLen > 0) 1 else 0) + childResults.sumOf { it.leafCount }
        val nonLinkProseChars = childResults.sumOf { it.nonLinkProseChars }

        if (keptChildren.isEmpty() && node.text.isNullOrBlank()) {
            return DensityPruneResult(null, 0, 0, 0, 0)
        }

        val role = node.chromeRole
        val isProtectedRoot = role in setOf("article", "main", "rootWebArea", "document") ||
            role in proseBlockChromeRoles ||
            positiveIdRegex.containsMatchIn(node.viewIdResourceName)

        if (!isProtectedRoot && keptChildren.size >= 2 && totalChars >= 40 && leafCount >= 2) {
            val linkRatio = clickableChars.toDouble() / totalChars.toDouble()
            val avgLineLen = totalChars.toDouble() / leafCount.toDouble()
            if (linkRatio >= 0.50 && avgLineLen < 95.0 && nonLinkProseChars < totalChars * 0.35) {
                return DensityPruneResult(null, 0, 0, 0, 0)
            }
        }

        val updated = node.copy(children = keptChildren)
        return DensityPruneResult(
            node = updated,
            totalChars = totalChars,
            clickableChars = clickableChars,
            leafCount = leafCount,
            nonLinkProseChars = nonLinkProseChars,
        )
    }

    private fun combineBounds(a: RectBounds, b: RectBounds): RectBounds {
        if (a.isEmpty) return b
        if (b.isEmpty) return a
        return RectBounds(
            left = minOf(a.left, b.left),
            top = minOf(a.top, b.top),
            right = maxOf(a.right, b.right),
            bottom = maxOf(a.bottom, b.bottom),
        )
    }

    private fun endsWithRealSentenceTerminator(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val last = trimmed.last()
        if (last !in charArrayOf('.', '!', '?', '。', '！', '？')) return false
        if (last == '.' && abbreviationEndRegex.containsMatchIn(trimmed)) return false
        return true
    }

    private fun Char.isHtmlWhitespace(): Boolean = isWhitespace() || this == '\u00A0'

    private fun isWhitespaceOnlyNode(node: DistillerNode): Boolean {
        if (node.children.isNotEmpty()) return false
        val raw = node.text ?: return false
        if (raw.isEmpty()) return false
        val stripped = raw.replace(invisibleCharsRegex, "")
        return stripped.isNotEmpty() && stripped.all { it.isHtmlWhitespace() }
    }

    private fun areHorizontallyTouchingBounds(left: RectBounds, right: RectBounds): Boolean {
        if (left.isEmpty || right.isEmpty) return false
        val verticallyAligned = abs(left.top - right.top) <= 18 ||
            minOf(left.bottom, right.bottom) > maxOf(left.top, right.top)
        if (!verticallyAligned) return false
        val gap = right.left - left.right
        return gap in -4..2
    }

    private fun joinInlineText(
        left: String,
        right: String,
        leftBounds: RectBounds? = null,
        rightBounds: RectBounds? = null,
        leftHadTrailingWhitespace: Boolean = false,
        rightHadLeadingWhitespace: Boolean = false,
        hadWhitespaceBetween: Boolean = false,
    ): String {
        if (left.isEmpty()) return right
        if (right.isEmpty()) return left
        val rFirst = right.first()
        val lLast = left.last()
        val noSpaceBefore = rFirst in charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '”', '’', '%') ||
            ((rFirst == '\'' || rFirst == '’') && right.length >= 2 && right[1] in charArrayOf('s', 't', 'd', 'm', 'r', 'v', 'l', 'S', 'T', 'D', 'M'))
        val noSpaceAfter = lLast in charArrayOf('(', '[', '{', '“', '‘', '$', '£', '€')
        val intraWordTouching = !leftHadTrailingWhitespace &&
            !rightHadLeadingWhitespace &&
            !hadWhitespaceBetween &&
            leftBounds != null &&
            rightBounds != null &&
            areHorizontallyTouchingBounds(leftBounds, rightBounds) &&
            (lLast.isLetterOrDigit() || lLast == '-') &&
            (rFirst.isLetterOrDigit() || rFirst == '-')
        return if (noSpaceBefore || noSpaceAfter || intraWordTouching) "$left$right" else "$left $right"
    }

    private data class EffectiveText(
        val text: String,
        val hadLeadingWhitespace: Boolean,
        val hadTrailingWhitespace: Boolean,
    )

    private fun effectiveNodeTextWithWhitespace(
        node: DistillerNode,
        isStandalone: Boolean = false,
        preserveCodeTokens: Boolean = false,
    ): EffectiveText? {
        val rawPrimary = node.text
        if (!rawPrimary.isNullOrBlank()) {
            val cleaned = cleanProseString(
                rawPrimary,
                preserveCodeTokens = preserveCodeTokens || node.chromeRole == "code" || node.chromeRole == "pre",
                isStandaloneBlock = isStandalone,
            )
            if (cleaned.isNotEmpty() && cleaned != node.targetUrl) {
                val strippedInvisible = rawPrimary.replace(invisibleCharsRegex, "")
                return EffectiveText(
                    text = cleaned,
                    hadLeadingWhitespace = strippedInvisible.firstOrNull()?.isHtmlWhitespace() == true,
                    hadTrailingWhitespace = strippedInvisible.lastOrNull()?.isHtmlWhitespace() == true,
                )
            }
        }
        val rawDesc = node.contentDescription
        if (!rawDesc.isNullOrBlank() && rawDesc != node.hintText && rawDesc != node.targetUrl) {
            val cleaned = cleanProseString(
                rawDesc,
                preserveCodeTokens = preserveCodeTokens || node.chromeRole == "code" || node.chromeRole == "pre",
                isStandaloneBlock = isStandalone,
            )
            if (cleaned.length >= 3) {
                val strippedInvisible = rawDesc.replace(invisibleCharsRegex, "")
                return EffectiveText(
                    text = cleaned,
                    hadLeadingWhitespace = strippedInvisible.firstOrNull()?.isHtmlWhitespace() == true,
                    hadTrailingWhitespace = strippedInvisible.lastOrNull()?.isHtmlWhitespace() == true,
                )
            }
        }
        return null
    }

    internal fun cleanProseString(
        raw: String,
        preserveCodeTokens: Boolean = false,
        isStandaloneBlock: Boolean = false,
    ): String {
        var text = raw
            .replace(invisibleCharsRegex, "")
            .replace('\u00A0', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return ""

        if (!preserveCodeTokens) {
            text = text
                .replace(encodedUrlRegex, " ")
                .replace(rawUrlRegex, " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (text.isEmpty()) return ""

            val keptTokens = text.split(' ').filter { token ->
                val bare = token.trim(',', ';', '(', ')', '[', ']')
                if (bare.isEmpty()) return@filter true
                !mediaExtensionRegex.matches(bare) &&
                    !underscoreAssetRegex.matches(bare) &&
                    !kebabAssetWithDigitsRegex.matches(bare)
            }
            text = keptTokens.joinToString(" ").trim()
            if (text.isEmpty()) return ""

            if (isStandaloneBlock && !text.contains(' ') && standaloneLowerKebabRegex.matches(text)) {
                return ""
            }
        }

        return text
            .replace(spaceBeforePunctRegex, "$1")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    internal fun cleanHeadingText(raw: String): String {
        var text = cleanProseString(raw, isStandaloneBlock = true)
        if (text.isEmpty()) return ""
        text = text.replace(headingCopyLinkPrefixRegex, "").trim()
        text = text.replace(headingAnchorGlyphRegex, "").trim()
        if (text.isEmpty()) return ""

        val words = text.split(' ').filter { it.isNotEmpty() }
        if (words.size >= 2 && words.size % 2 == 0) {
            val half = words.size / 2
            val firstHalf = words.subList(0, half).joinToString(" ")
            val secondHalf = words.subList(half, words.size).joinToString(" ")
            if (firstHalf.equals(secondHalf, ignoreCase = true)) {
                text = firstHalf
            }
        }
        return text
    }

    internal fun detectCollapsedSections(blocks: List<ExtractedBlock>): Boolean {
        if (blocks.size < 3) return false
        val startIdx = if (blocks.firstOrNull()?.isHeading == true) 1 else 0
        var emptyHeadings = 0
        var headingCount = 0
        var proseBlockCount = 0

        for (i in startIdx until blocks.size) {
            val block = blocks[i]
            if (block.isHeading) {
                headingCount++
                val next = blocks.getOrNull(i + 1)
                if (next == null || next.isHeading) {
                    emptyHeadings++
                }
            } else if (block.text.length >= 40) {
                proseBlockCount++
            }
        }
        if (headingCount < 3) return false
        val proseToHeadingRatio = proseBlockCount.toDouble() / headingCount.toDouble()
        return emptyHeadings >= 3 && proseToHeadingRatio <= 1.0
    }

    internal fun pruneTerminalSectionsAndCarousels(blocks: List<ExtractedBlock>): List<ExtractedBlock> {
        if (blocks.isEmpty()) return emptyList()
        val kept = mutableListOf<ExtractedBlock>()
        var proseCharsSeen = 0
        var i = 0

        while (i < blocks.size) {
            val block = blocks[i]
            val trimmed = block.text.trim()

            if (inlineBoilerplateNoiseRegex.matches(trimmed) || genericCtaTailRegex.matches(trimmed)) {
                i++
                continue
            }

            val isDiscussionHeading = trimmed.equals("Discussion", ignoreCase = true)
            val isTerminalMarker = (trimmed.length <= 80 && alwaysTerminalSectionRegex.matches(trimmed)) ||
                isDiscussionHeading

            if (isTerminalMarker && (i >= 1 || proseCharsSeen >= 80)) {
                val tail = blocks.subList(i + 1, blocks.size)
                val substantiveProseBlocks = tail.filter { candidate ->
                    !candidate.isHeading &&
                        candidate.text.length >= 110 &&
                        !citationLineRegex.containsMatchIn(candidate.text) &&
                        !commentChromeLineRegex.containsMatchIn(candidate.text) &&
                        !genericCtaTailRegex.matches(candidate.text)
                }
                val substantiveProseCharsAhead = substantiveProseBlocks.sumOf { it.text.length }
                val hasCommentChromeAhead = tail.any { commentChromeLineRegex.containsMatchIn(it.text) }

                val isMidArticleCarousel = carouselOrWidgetHeadingRegex.matches(trimmed) &&
                    substantiveProseBlocks.size >= 2 &&
                    substantiveProseCharsAhead >= 220 &&
                    !hasCommentChromeAhead

                val isRealDiscussionSection = isDiscussionHeading &&
                    substantiveProseBlocks.isNotEmpty() &&
                    substantiveProseCharsAhead >= 180 &&
                    !hasCommentChromeAhead

                if (isMidArticleCarousel) {
                    // Skip only the mid-article related/similar carousel and its short card items
                    i++
                    while (i < blocks.size) {
                        val next = blocks[i]
                        val nextTrim = next.text.trim()
                        val isNextSubstantive = nextTrim.length >= 120 && !commentChromeLineRegex.containsMatchIn(nextTrim)
                        val isRealNextSectionHeading = next.isHeading &&
                            !carouselOrWidgetHeadingRegex.matches(nextTrim) &&
                            blocks.getOrNull(i + 1)?.let { !it.isHeading && it.text.length >= 110 } == true
                        if (isNextSubstantive || isRealNextSectionHeading) break
                        i++
                    }
                    continue
                } else if (!isRealDiscussionSection) {
                    // Trailing terminal section: truncate rest of document
                    break
                }
            }

            kept += block
            if (!block.isHeading) {
                proseCharsSeen += trimmed.length
            }
            i++
        }

        // Trim any trailing CTA/boilerplate blocks from the very tail
        while (kept.size > 1 && genericCtaTailRegex.matches(kept.last().text.trim())) {
            kept.removeAt(kept.lastIndex)
        }

        return kept.mapIndexed { idx, b -> b.copy(id = idx) }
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
        parent: DistillerNode?,
        depth: Int,
        screenWidth: Int,
        screenHeight: Int,
        textFrequency: Map<String, Int>,
        parentMap: IdentityHashMap<DistillerNode, DistillerNode>,
        metricsMap: IdentityHashMap<DistillerNode, SubtreeMetrics>,
        out: MutableList<ScoredContainer>,
    ): SubtreeMetrics {
        if (parent != null) {
            parentMap[node] = parent
        }
        val childMetrics = node.children.map {
            collectCandidates(
                node = it,
                parent = node,
                depth = depth + 1,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                textFrequency = textFrequency,
                parentMap = parentMap,
                metricsMap = metricsMap,
                out = out,
            )
        }

        val ownText = if (node.children.isEmpty()) node.text.orEmpty() else ""
        val ownLen = ownText.length
        val ownPunct = if (ownLen > 0) punctuationRegex.findAll(ownText).count() else 0
        val ownClickable = if (ownLen == 0) {
            0
        } else {
            maxOf(if (node.isClickable || node.chromeRole == "link") ownLen else 0, node.linkCharCount)
        }
        val ownProse = if (ownLen >= 30 || sentencePunctRegex.containsMatchIn(ownText) || node.chromeRole in proseBlockChromeRoles) {
            ownLen
        } else {
            0
        }
        val ownParagraphs = if (ownLen >= 50 || node.chromeRole in setOf("paragraph", "blockquote")) 1 else 0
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
        metricsMap[node] = metrics

        val simpleClass = node.className.substringAfterLast('.')
        val isWebContainer = node.isWebContent ||
            simpleClass == "WebView" ||
            node.chromeRole in setOf("rootWebArea", "article", "main", "region")
        val isContainer = node.isScrollable ||
            simpleClass in containerClassHints ||
            node.chromeRole in structuralBlockChromeRoles ||
            node.children.size >= 2 ||
            depth == 0

        if (isContainer && totalChars >= 40) {
            val clickableRatio = clickableChars.toDouble() / totalChars.coerceAtLeast(1).toDouble()
            val repeatedRatio = repeatedChars.toDouble() / totalChars.coerceAtLeast(1).toDouble()
            val punctDensity = punctuationCount.toDouble() / (totalChars / 100.0).coerceAtLeast(1.0)

            val widthRatio = (node.bounds.width.toDouble() / screenWidth).coerceIn(0.0, 1.0)
            val heightRatio = (node.bounds.height.toDouble() / screenHeight).coerceIn(0.0, 1.0)
            // Do not penalize WebView/web containers using clipped screen bounds.height
            val geometryMultiplier = when {
                isWebContainer -> if (widthRatio >= 0.70 || node.bounds.isEmpty) 1.20 else 1.0
                widthRatio < 0.35 || heightRatio < 0.08 -> 0.45
                widthRatio >= 0.70 && heightRatio >= 0.30 -> 1.25
                else -> 1.0
            }

            val semanticBonus = when {
                node.chromeRole in setOf("article", "main") -> 1.65
                positiveIdRegex.containsMatchIn(node.viewIdResourceName) -> 1.35
                negativeIdRegex.containsMatchIn(node.viewIdResourceName) -> 0.35
                simpleClass == "WebView" || node.chromeRole == "rootWebArea" -> 1.35
                node.isScrollable -> 1.15
                else -> 1.0
            }

            val rawContentScore = (proseChars * 1.2 + totalChars * 0.4 + paragraphCount * 45.0) *
                (1.0 + punctDensity.coerceAtMost(4.0) * 0.15) *
                sqrt(node.children.size.coerceAtLeast(1).toDouble()).coerceAtMost(4.0)

            val linkPenalty = (1.0 - clickableRatio * 0.85).coerceIn(0.15, 1.0)
            val boilerplatePenalty = (1.0 - repeatedRatio * 0.8).coerceIn(0.2, 1.0)
            val depthBonus = if (isWebContainer) 1.0 else 1.0 + (depth.coerceAtMost(4) * 0.02)

            val score = rawContentScore * geometryMultiplier * semanticBonus * linkPenalty * boilerplatePenalty * depthBonus
            out += ScoredContainer(node = node, score = score, metrics = metrics)
        }

        return metrics
    }

    private fun selectWinningNodes(
        prunedRoots: List<DistillerNode>,
        bestCandidate: ScoredContainer?,
        parentMap: IdentityHashMap<DistillerNode, DistillerNode>,
        metricsMap: IdentityHashMap<DistillerNode, SubtreeMetrics>,
    ): List<DistillerNode> {
        if (bestCandidate == null || bestCandidate.score <= 0.0) {
            return prunedRoots
        }

        // First, check if an ancestor is an explicit semantic content root (<article> or <main>)
        var current = bestCandidate.node
        var semanticRoot: DistillerNode? = null
        var cursor: DistillerNode? = current
        while (cursor != null) {
            val cm = metricsMap[cursor]
            val clickableRatio = if (cm != null && cm.totalChars > 0) {
                cm.clickableChars.toDouble() / cm.totalChars.toDouble()
            } else {
                0.0
            }
            if ((cursor.chromeRole in setOf("article", "main") ||
                    positiveIdRegex.containsMatchIn(cursor.viewIdResourceName)) &&
                !negativeIdRegex.containsMatchIn(cursor.viewIdResourceName) &&
                clickableRatio <= 0.45
            ) {
                semanticRoot = cursor
            }
            cursor = parentMap[cursor]
        }

        if (semanticRoot != null && semanticRoot !== current) {
            current = semanticRoot
        }

        // Next, check if parent(s) hold substantial sibling prose sections that would be cut off
        var selectedNodes = listOf(current)
        var walkUp: DistillerNode? = parentMap[current]
        while (walkUp != null) {
            val parentMetrics = metricsMap[walkUp] ?: break
            val selectedProse = selectedNodes.sumOf { metricsMap[it]?.proseChars ?: 0 }
            val parentClickableRatio = if (parentMetrics.totalChars > 0) {
                parentMetrics.clickableChars.toDouble() / parentMetrics.totalChars.toDouble()
            } else {
                0.0
            }

            if (parentMetrics.proseChars > selectedProse * 1.25 &&
                !negativeIdRegex.containsMatchIn(walkUp.viewIdResourceName) &&
                parentClickableRatio <= 0.50
            ) {
                val mergedSiblings = walkUp.children.filter { child ->
                    if (selectedNodes.any { it === child } || containsAny(child, selectedNodes)) {
                        true
                    } else {
                        val cm = metricsMap[child] ?: return@filter false
                        val childClickableRatio = if (cm.totalChars > 0) {
                            cm.clickableChars.toDouble() / cm.totalChars.toDouble()
                        } else {
                            0.0
                        }
                        val isNoise = negativeIdRegex.containsMatchIn(child.viewIdResourceName) ||
                            (child.chromeRole != null && child.chromeRole in webNoiseChromeRoles)
                        val isProseSibling = cm.proseChars >= 60 && childClickableRatio <= 0.45
                        val isHeadingSibling = (isLikelyHeading(child) || child.chromeRole == "heading") &&
                            !child.isClickable
                        !isNoise && (isProseSibling || isHeadingSibling)
                    }
                }
                if (mergedSiblings.size > 1) {
                    selectedNodes = mergedSiblings
                    current = walkUp
                    walkUp = parentMap[walkUp]
                    continue
                }
            }
            break
        }

        return selectedNodes
    }

    private fun containsAny(root: DistillerNode, targets: List<DistillerNode>): Boolean {
        for (t in targets) {
            if (root === t) return true
        }
        return root.children.any { containsAny(it, targets) }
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
            val heading = isLikelyHeading(node, text)
            val isAssembledProse = node.chromeRole in proseBlockChromeRoles || node.isWebContent
            if ((heading && text.length >= 2) ||
                (isAssembledProse && text.length >= 3) ||
                text.length >= 15 ||
                sentencePunctRegex.containsMatchIn(text)
            ) {
                out += RawExtract(
                    text = text,
                    isHeading = heading,
                    sourceTag = node.viewIdResourceName.takeIf { it.isNotBlank() } ?: node.chromeRole,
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
                    isHeading = isLikelyHeading(node, text),
                    sourceTag = node.viewIdResourceName.takeIf { it.isNotBlank() } ?: node.chromeRole,
                    isClickable = node.isClickable,
                )
            }
        }

        node.children.forEach { extractBlocksFromSubtree(it, textFrequency, out) }
    }

    private fun isLikelyHeading(node: DistillerNode, overrideText: String? = null): Boolean {
        if (node.isHeading) return true
        if (node.chromeRole == "heading") return true
        if (node.roleDescription?.contains("heading", ignoreCase = true) == true) return true
        val text = overrideText ?: node.text.orEmpty()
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
