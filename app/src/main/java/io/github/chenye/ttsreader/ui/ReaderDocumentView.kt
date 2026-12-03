package io.github.chenye.ttsreader.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.SentenceSegment

private data class BlockRenderItem(
    val block: ExtractedBlock,
    val sentences: List<SentenceSegment>,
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
) {
    val listState = rememberLazyListState()

    val blockItems = remember(document, segments) {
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

    val activeBlockListIndex = remember(blockItems, activeSentenceIndex) {
        blockItems.indexOfFirst { item ->
            item.sentences.any { it.index == activeSentenceIndex }
        }
    }

    LaunchedEffect(activeBlockListIndex) {
        if (activeBlockListIndex >= 0) {
            // +1 accounts for header item at index 0
            listState.animateScrollToItem((activeBlockListIndex + 1).coerceAtLeast(0))
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "setup_and_header") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SetupBanner(
                    accessibilityEnabled = accessibilityEnabled,
                    accessibilityConnected = accessibilityConnected,
                    tileAddedHint = tileAddedHint,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestAddTile = onRequestAddTile,
                )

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
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    shape = RoundedCornerShape(50),
                                ) {
                                    Text(
                                        text = document.extractionMethod.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                                Text(
                                    text = document.sourceLabel,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = document.title,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }

        if (document == null || blockItems.isEmpty()) {
            item(key = "empty_state") {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_article),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(36.dp),
                        )
                        Text(
                            text = "Quiet Reading Mode",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Share any article link from your browser, capture any screen via the Accessibility button or Quick Settings tile, or load a sample article below.",
                            style = MaterialTheme.typography.bodyMedium,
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
        } else {
            itemsIndexed(
                items = blockItems,
                key = { _, item -> "block_${item.block.id}" },
            ) { _, item ->
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    for (sentence in item.sentences) {
                        val isActive = sentence.index == activeSentenceIndex
                        val rowContainerColor = if (isActive) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerLowest
                        }

                        Surface(
                            color = rowContainerColor,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onSentenceClick(sentence.index) }
                                .heightIn(min = 48.dp),
                        ) {
                            val wordRange = if (isActive) activeWordRange else null
                            val annotated = buildHighlightedSentenceText(
                                text = sentence.text,
                                activeWordRange = wordRange,
                                highlightContainer = MaterialTheme.colorScheme.primaryContainer,
                                highlightInk = MaterialTheme.colorScheme.onPrimaryContainer,
                            )

                            val textStyle = if (item.block.isHeading) {
                                MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                            } else {
                                MaterialTheme.typography.bodyLarge
                            }

                            Text(
                                text = annotated,
                                style = textStyle,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun buildHighlightedSentenceText(
    text: String,
    activeWordRange: IntRange?,
    highlightContainer: androidx.compose.ui.graphics.Color,
    highlightInk: androidx.compose.ui.graphics.Color,
) = remember(text, activeWordRange, highlightContainer, highlightInk) {
    if (activeWordRange == null ||
        activeWordRange.first < 0 ||
        activeWordRange.last >= text.length ||
        activeWordRange.first > activeWordRange.last
    ) {
        buildAnnotatedString { append(text) }
    } else {
        val start = activeWordRange.first.coerceIn(0, text.length)
        val end = (activeWordRange.last + 1).coerceIn(start, text.length)
        buildAnnotatedString {
            if (start > 0) append(text.substring(0, start))
            withStyle(
                SpanStyle(
                    background = highlightContainer,
                    color = highlightInk,
                    fontWeight = FontWeight.SemiBold,
                ),
            ) {
                append(text.substring(start, end))
            }
            if (end < text.length) append(text.substring(end))
        }
    }
}
