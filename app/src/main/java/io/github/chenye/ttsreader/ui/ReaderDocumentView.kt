package io.github.chenye.ttsreader.ui

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.SentenceSegment
import java.net.URI
import kotlin.math.roundToInt

private data class BlockRenderItem(
    val block: ExtractedBlock,
    val sentences: List<SentenceSegment>,
)

private data class SentenceSpan(
    val sentenceIndex: Int,
    val start: Int,
    val end: Int,
)

private data class ParagraphAnnotated(
    val text: AnnotatedString,
    val spans: List<SentenceSpan>,
)

private data class ActiveBlockLayoutInfo(
    val lazyItemIndex: Int,
    val annotated: ParagraphAnnotated,
    val layout: TextLayoutResult,
    val textTopInItemPx: Float,
)

@Composable
fun ReaderDocumentView(
    document: ExtractedDocument?,
    segments: List<SentenceSegment>,
    activeSentenceIndex: Int,
    activeWordRange: IntRange?,
    statusNotice: String?,
    accessibilityEnabled: Boolean,
    accessibilityConnected: Boolean,
    tileAddedHint: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAddTile: () -> Unit,
    onDismissNotice: () -> Unit,
    onSentenceClick: (Int) -> Unit,
    onLoadSampleArticle: () -> Unit,
    onOpenPasteDialog: () -> Unit,
    modifier: Modifier = Modifier,
    activeCharOffsetInSentence: Int = 0,
) {
    val listState = rememberLazyListState()
    val density = LocalDensity.current

    val allBlockItems = remember(document, segments) {
        if (document == null) {
            emptyList()
        } else {
            val grouped = segments.groupBy { it.blockId }
            document.blocks.mapNotNull { block ->
                val blockSentences = grouped[block.id].orEmpty()
                if (blockSentences.isEmpty()) null else BlockRenderItem(block, blockSentences)
            }
        }
    }

    val headerTitleItem = remember(document, allBlockItems) {
        if (document == null) {
            null
        } else {
            allBlockItems.firstOrNull()?.takeIf { item ->
                item.block.isHeading && item.block.text.equals(document.title, ignoreCase = true)
            }
        }
    }

    val bodyBlockItems = remember(allBlockItems, headerTitleItem) {
        if (headerTitleItem != null) {
            allBlockItems.filterNot { it === headerTitleItem }
        } else {
            allBlockItems
        }
    }

    val activeBodyIndex = remember(bodyBlockItems, activeSentenceIndex) {
        bodyBlockItems.indexOfFirst { item ->
            item.sentences.any { it.index == activeSentenceIndex }
        }
    }

    var activeBlockLayoutInfo by remember(document?.id) { mutableStateOf<ActiveBlockLayoutInfo?>(null) }

    val expectedLazyItemIndex = when {
        headerTitleItem != null && headerTitleItem.sentences.any { it.index == activeSentenceIndex } -> 0
        activeBodyIndex >= 0 -> activeBodyIndex + 1
        else -> -1
    }

    val activeTargetLayout = activeBlockLayoutInfo?.takeIf { it.lazyItemIndex == expectedLazyItemIndex }
    val activeSpan = activeTargetLayout?.annotated?.spans?.firstOrNull { it.sentenceIndex == activeSentenceIndex }
    val activeCharOffsetInText = if (activeTargetLayout != null && activeSpan != null) {
        val localOffset = activeWordRange?.first ?: activeCharOffsetInSentence
        val maxOffset = (activeTargetLayout.layout.layoutInput.text.length - 1).coerceAtLeast(0)
        (activeSpan.start + localOffset.coerceAtLeast(0)).coerceIn(0, maxOffset)
    } else {
        0
    }
    val activeLineIndex = if (activeTargetLayout != null && activeTargetLayout.layout.layoutInput.text.isNotEmpty()) {
        activeTargetLayout.layout.getLineForOffset(activeCharOffsetInText)
    } else {
        -1
    }

    LaunchedEffect(document?.id, expectedLazyItemIndex, activeSentenceIndex, activeLineIndex) {
        if (expectedLazyItemIndex < 0) return@LaunchedEffect

        val layoutInfo = listState.layoutInfo
        val itemInfo = layoutInfo.visibleItemsInfo.firstOrNull { it.index == expectedLazyItemIndex }

        if (activeSentenceIndex <= 0 && expectedLazyItemIndex == 0 && itemInfo == null) {
            listState.animateScrollToItem(0)
            return@LaunchedEffect
        }

        if (itemInfo == null) {
            listState.animateScrollToItem(expectedLazyItemIndex.coerceAtLeast(0), 0)
            return@LaunchedEffect
        }

        val target = activeTargetLayout ?: return@LaunchedEffect
        if (target.layout.layoutInput.text.isEmpty()) return@LaunchedEffect

        val box = target.layout.getBoundingBox(activeCharOffsetInText)
        val lineTopLocal = if (box.bottom > box.top) {
            box.top
        } else {
            val line = target.layout.getLineForOffset(activeCharOffsetInText)
            target.layout.getLineTop(line)
        }
        val lineBottomLocal = if (box.bottom > box.top) {
            box.bottom
        } else {
            val line = target.layout.getLineForOffset(activeCharOffsetInText)
            target.layout.getLineBottom(line)
        }

        val lineTopInViewport = itemInfo.offset.toFloat() + target.textTopInItemPx + lineTopLocal
        val lineBottomInViewport = itemInfo.offset.toFloat() + target.textTopInItemPx + lineBottomLocal

        val viewportStart = layoutInfo.viewportStartOffset.toFloat()
        val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
        val viewportHeight = (viewportEnd - viewportStart).coerceAtLeast(1f)
        val topThreshold = viewportStart + viewportHeight * 0.15f
        val bottomThreshold = viewportStart + viewportHeight * 0.75f
        val targetViewportY = viewportStart + viewportHeight * 0.30f

        if (lineTopInViewport < topThreshold || lineBottomInViewport > bottomThreshold) {
            val delta = lineTopInViewport - targetViewportY
            if ((delta < 0f && listState.canScrollBackward) || (delta > 0f && listState.canScrollForward)) {
                listState.animateScrollBy(delta)
            }
        }
    }

    val wordCount = remember(document) {
        document?.blocks?.sumOf { block ->
            block.text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }
        } ?: 0
    }
    val readMinutes = remember(wordCount) {
        if (wordCount <= 0) 0 else (wordCount / 220.0).roundToInt().coerceAtLeast(1)
    }
    val displayDomain = remember(document) {
        val urlHost = document?.sourceUrl?.let { raw ->
            runCatching { URI(raw).host?.removePrefix("www.")?.takeIf { it.isNotBlank() } }.getOrNull()
        }
        urlHost ?: document?.sourceLabel.orEmpty()
    }

    val activeSentenceTint = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.34f)
    val activeWordBg = MaterialTheme.colorScheme.primaryContainer
    val activeWordInk = MaterialTheme.colorScheme.onPrimaryContainer

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp),
    ) {
        item(key = "setup_and_header") {
            var headerItemCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
            var titleTopInItemPx by remember { mutableFloatStateOf(0f) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { headerItemCoords = it },
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (document == null) {
                        SetupBanner(
                            accessibilityEnabled = accessibilityEnabled,
                            accessibilityConnected = accessibilityConnected,
                            tileAddedHint = tileAddedHint,
                            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                            onRequestAddTile = onRequestAddTile,
                        )
                    }

                    if (!statusNotice.isNullOrBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_warning_amber),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = statusNotice,
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                IconButton(
                                    onClick = onDismissNotice,
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = "Dismiss notice",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (document != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp, bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    shape = RoundedCornerShape(50),
                                ) {
                                    Text(
                                        text = document.extractionMethod.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }

                                val metaText = buildString {
                                    if (displayDomain.isNotBlank()) {
                                        append(displayDomain)
                                    }
                                    if (readMinutes > 0) {
                                        if (isNotEmpty()) append(" • ")
                                        append("$readMinutes min read")
                                    }
                                    if (wordCount > 0) {
                                        if (isNotEmpty()) append(" • ")
                                        append("$wordCount words")
                                    }
                                }
                                if (metaText.isNotBlank()) {
                                    Text(
                                        text = metaText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            val titleSentences = headerTitleItem?.sentences.orEmpty()
                            val isTitleActive = titleSentences.any { it.index == activeSentenceIndex }
                            val titleActiveSentenceIndex = if (isTitleActive) activeSentenceIndex else -1
                            val titleWordRange = if (isTitleActive) activeWordRange else null
                            val titleAnnotated = remember(
                                document.title,
                                titleSentences,
                                titleActiveSentenceIndex,
                                titleWordRange,
                                activeSentenceTint,
                                activeWordBg,
                                activeWordInk,
                            ) {
                                if (titleSentences.isEmpty()) {
                                    ParagraphAnnotated(
                                        text = buildAnnotatedString { append(document.title) },
                                        spans = emptyList(),
                                    )
                                } else {
                                    buildParagraphAnnotated(
                                        sentences = titleSentences,
                                        activeSentenceIndex = titleActiveSentenceIndex,
                                        activeWordRange = titleWordRange,
                                        sentenceTint = activeSentenceTint,
                                        wordHighlightBg = activeWordBg,
                                        wordHighlightInk = activeWordInk,
                                    )
                                }
                            }

                            var titleLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                            LaunchedEffect(isTitleActive, titleAnnotated, titleLayout, titleTopInItemPx) {
                                if (isTitleActive) {
                                    val layout = titleLayout
                                    if (layout != null) {
                                        activeBlockLayoutInfo = ActiveBlockLayoutInfo(
                                            lazyItemIndex = 0,
                                            annotated = titleAnnotated,
                                            layout = layout,
                                            textTopInItemPx = titleTopInItemPx,
                                        )
                                    }
                                }
                            }
                            Text(
                                text = titleAnnotated.text,
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    lineHeight = 32.sp,
                                ),
                                color = MaterialTheme.colorScheme.onSurface,
                                onTextLayout = { titleLayout = it },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned { coords ->
                                        val root = headerItemCoords
                                        if (root != null && root.isAttached && coords.isAttached) {
                                            titleTopInItemPx = root.localPositionOf(coords, Offset.Zero).y
                                        }
                                    }
                                    .pointerInput(titleAnnotated.spans, segments) {
                                        detectTapGestures { offset ->
                                            val layout = titleLayout
                                            val spans = titleAnnotated.spans
                                            if (layout != null && spans.isNotEmpty()) {
                                                val charOffset = layout.getOffsetForPosition(offset)
                                                val hit = findSentenceAtOffset(spans, charOffset)
                                                if (hit != null) {
                                                    onSentenceClick(hit.sentenceIndex)
                                                    return@detectTapGestures
                                                }
                                            }
                                            if (segments.isNotEmpty()) {
                                                onSentenceClick(0)
                                            }
                                        }
                                    },
                            )

                            HorizontalDivider(
                                modifier = Modifier.padding(top = 6.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                            )
                        }
                    }
                }
            }
        }

        if (document == null || allBlockItems.isEmpty()) {
            item(key = "empty_state") {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier
                            .widthIn(max = 680.dp)
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp, vertical = 8.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_article),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(34.dp),
                            )
                            Text(
                                text = "Quiet Reading Mode",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Share any article link from your browser, capture any screen via the Accessibility button or Quick Settings tile, or load a sample article below.",
                                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Button(
                                    onClick = onLoadSampleArticle,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp),
                                ) {
                                    Text("Sample Article")
                                }
                                OutlinedButton(
                                    onClick = onOpenPasteDialog,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp),
                                ) {
                                    Text("Paste Text / URL")
                                }
                            }
                        }
                    }
                }
            }
        } else {
            itemsIndexed(
                items = bodyBlockItems,
                key = { _, item -> "block_${item.block.id}" },
            ) { index, item ->
                val isBlockActive = item.sentences.any { it.index == activeSentenceIndex }
                val blockActiveSentenceIndex = if (isBlockActive) activeSentenceIndex else -1
                val blockWordRange = if (isBlockActive) activeWordRange else null

                val paragraphAnnotated = remember(
                    item,
                    blockActiveSentenceIndex,
                    blockWordRange,
                    activeSentenceTint,
                    activeWordBg,
                    activeWordInk,
                ) {
                    buildParagraphAnnotated(
                        sentences = item.sentences,
                        activeSentenceIndex = blockActiveSentenceIndex,
                        activeWordRange = blockWordRange,
                        sentenceTint = activeSentenceTint,
                        wordHighlightBg = activeWordBg,
                        wordHighlightInk = activeWordInk,
                    )
                }

                var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

                val textStyle = if (item.block.isHeading) {
                    MaterialTheme.typography.titleMedium.copy(
                        fontSize = 19.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                } else {
                    MaterialTheme.typography.bodyLarge.copy(
                        fontSize = 17.sp,
                        lineHeight = 27.2.sp, // 1.6x line height for calm editorial reading
                        letterSpacing = 0.1.sp,
                    )
                }

                val topSpacing = when {
                    index == 0 -> 14.dp
                    item.block.isHeading -> 24.dp
                    else -> 16.dp
                }
                val topSpacingPx = with(density) { topSpacing.toPx() }

                LaunchedEffect(isBlockActive, index, paragraphAnnotated, textLayoutResult, topSpacingPx) {
                    if (isBlockActive) {
                        val layout = textLayoutResult
                        if (layout != null) {
                            activeBlockLayoutInfo = ActiveBlockLayoutInfo(
                                lazyItemIndex = index + 1,
                                annotated = paragraphAnnotated,
                                layout = layout,
                                textTopInItemPx = topSpacingPx,
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Text(
                        text = paragraphAnnotated.text,
                        style = textStyle,
                        color = MaterialTheme.colorScheme.onSurface,
                        onTextLayout = { textLayoutResult = it },
                        modifier = Modifier
                            .widthIn(max = 680.dp)
                            .fillMaxWidth()
                            .padding(start = 22.dp, end = 22.dp, top = topSpacing)
                            .pointerInput(paragraphAnnotated.spans) {
                                detectTapGestures { offset ->
                                    val layout = textLayoutResult ?: return@detectTapGestures
                                    val charOffset = layout.getOffsetForPosition(offset)
                                    val hit = findSentenceAtOffset(paragraphAnnotated.spans, charOffset)
                                    if (hit != null) {
                                        onSentenceClick(hit.sentenceIndex)
                                    }
                                }
                            },
                    )
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }
}

private fun buildParagraphAnnotated(
    sentences: List<SentenceSegment>,
    activeSentenceIndex: Int,
    activeWordRange: IntRange?,
    sentenceTint: Color,
    wordHighlightBg: Color,
    wordHighlightInk: Color,
): ParagraphAnnotated {
    val spans = ArrayList<SentenceSpan>(sentences.size)
    val annotated = buildAnnotatedString {
        var cursor = 0
        for ((idx, sentence) in sentences.withIndex()) {
            if (idx > 0) {
                append(' ')
                cursor += 1
            }
            val start = cursor
            val end = start + sentence.text.length
            spans += SentenceSpan(
                sentenceIndex = sentence.index,
                start = start,
                end = end,
            )

            val isActiveSentence = sentence.index == activeSentenceIndex
            val validWord = if (isActiveSentence &&
                activeWordRange != null &&
                activeWordRange.first >= 0 &&
                activeWordRange.last < sentence.text.length &&
                activeWordRange.first <= activeWordRange.last
            ) {
                activeWordRange
            } else {
                null
            }

            if (!isActiveSentence) {
                append(sentence.text)
            } else if (validWord == null) {
                withStyle(SpanStyle(background = sentenceTint)) {
                    append(sentence.text)
                }
            } else {
                val wStart = validWord.first.coerceIn(0, sentence.text.length)
                val wEnd = (validWord.last + 1).coerceIn(wStart, sentence.text.length)
                if (wStart > 0) {
                    withStyle(SpanStyle(background = sentenceTint)) {
                        append(sentence.text.substring(0, wStart))
                    }
                }
                withStyle(
                    SpanStyle(
                        background = wordHighlightBg,
                        color = wordHighlightInk,
                        fontWeight = FontWeight.SemiBold,
                    ),
                ) {
                    append(sentence.text.substring(wStart, wEnd))
                }
                if (wEnd < sentence.text.length) {
                    withStyle(SpanStyle(background = sentenceTint)) {
                        append(sentence.text.substring(wEnd))
                    }
                }
            }
            cursor = end
        }
    }
    return ParagraphAnnotated(text = annotated, spans = spans)
}

private fun findSentenceAtOffset(
    spans: List<SentenceSpan>,
    charOffset: Int,
): SentenceSpan? {
    if (spans.isEmpty()) return null
    return spans.firstOrNull { charOffset in it.start..it.end }
        ?: spans.minByOrNull { span ->
            when {
                charOffset < span.start -> span.start - charOffset
                charOffset > span.end -> charOffset - span.end
                else -> 0
            }
        }
}
