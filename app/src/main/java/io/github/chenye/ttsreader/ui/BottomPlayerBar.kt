package io.github.chenye.ttsreader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.service.PlaybackSnapshot
import io.github.chenye.ttsreader.tts.PlaybackPhase
import kotlin.math.roundToLong

internal enum class SeekBarStatusTone {
    SECONDARY,
    NEGATIVE,
}

internal data class SeekBarStatusPresentation(
    val leftText: String,
    val leftIsPrimary: Boolean,
    val rightText: String,
    val rightTone: SeekBarStatusTone,
    val isBufferingRequired: Boolean,
)

internal fun buildSeekBarStatusPresentation(
    playback: PlaybackSnapshot,
    hasDocument: Boolean,
    totalSegments: Int,
    displayPercent: Int,
): SeekBarStatusPresentation {
    if (!hasDocument) {
        return SeekBarStatusPresentation(
            leftText = "Ready to read",
            leftIsPrimary = false,
            rightText = "",
            rightTone = SeekBarStatusTone.SECONDARY,
            isBufferingRequired = false,
        )
    }

    val effectiveTotal = if (playback.totalSentences > 0) playback.totalSentences else totalSegments
    val total = effectiveTotal.coerceAtLeast(1)
    val currentSentence = (playback.currentSentenceIndex + 1).coerceIn(1, total)
    val clampedPercent = displayPercent.coerceIn(0, 100)
    val leftText = "Sentence $currentSentence of $total · $clampedPercent%"

    val bufferedSeconds = (playback.bufferedAheadMs / 1000L).coerceAtLeast(0L)
    val isBufferingRequired = when (playback.phase) {
        is PlaybackPhase.Buffering -> true
        PlaybackPhase.Playing -> playback.bufferedAheadMs <= 0L
        PlaybackPhase.Idle,
        is PlaybackPhase.Paused,
        is PlaybackPhase.Completed,
        is PlaybackPhase.Error,
        -> false
    }
    val statusError = playback.statusError

    val rightText = statusError ?: "${bufferedSeconds}s buffered"
    val rightTone = if (statusError != null || isBufferingRequired) {
        SeekBarStatusTone.NEGATIVE
    } else {
        SeekBarStatusTone.SECONDARY
    }

    return SeekBarStatusPresentation(
        leftText = leftText,
        leftIsPrimary = true,
        rightText = rightText,
        rightTone = rightTone,
        isBufferingRequired = isBufferingRequired,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BottomPlayerBar(
    playback: PlaybackSnapshot,
    hasDocument: Boolean,
    totalSegments: Int,
    onPlayPause: () -> Unit,
    onPrevSentence: () -> Unit,
    onNextSentence: () -> Unit,
    onRewind15s: () -> Unit,
    onForward15s: () -> Unit,
    onSeekPercent: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sliderState = rememberSliderState(
        value = playback.progressPercent.toFloat(),
        trackRange = 0f..100f,
    )

    LaunchedEffect(playback.progressPercent) {
        if (!sliderState.isDragging) {
            sliderState.value = playback.progressPercent.toFloat()
        }
    }

    val displayPercent = sliderState.value.roundToLong().coerceIn(0L, 100L).toInt()

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                val status = buildSeekBarStatusPresentation(
                    playback = playback,
                    hasDocument = hasDocument,
                    totalSegments = totalSegments,
                    displayPercent = displayPercent,
                )
                val tabularLabelStyle = MaterialTheme.typography.labelMedium.copy(
                    fontFeatureSettings = "tnum",
                )

                SeekBarMetaRow(
                    minHorizontalGap = 12.dp,
                    verticalGap = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = status.leftText,
                        style = if (status.leftIsPrimary) {
                            tabularLabelStyle
                        } else {
                            MaterialTheme.typography.labelMedium
                        },
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (status.leftIsPrimary) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )

                    if (status.rightText.isNotEmpty()) {
                        val rightColor = when (status.rightTone) {
                            SeekBarStatusTone.SECONDARY -> MaterialTheme.colorScheme.secondary
                            SeekBarStatusTone.NEGATIVE -> MaterialTheme.colorScheme.error
                        }
                        val rightModifier = if (status.isBufferingRequired && playback.statusError == null) {
                            Modifier.semantics { stateDescription = "Buffering" }
                        } else {
                            Modifier
                        }
                        Text(
                            text = status.rightText,
                            style = if (playback.statusError == null) {
                                tabularLabelStyle
                            } else {
                                MaterialTheme.typography.labelMedium
                            },
                            fontWeight = if (status.rightTone == SeekBarStatusTone.NEGATIVE) {
                                FontWeight.SemiBold
                            } else {
                                FontWeight.Medium
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = rightColor,
                            modifier = rightModifier,
                        )
                    }
                }

                Slider(
                    state = sliderState,
                    onValueChange = { value -> sliderState.value = value },
                    onValueChangeFinished = {
                        val target = sliderState.value.roundToLong().coerceIn(0L, 100L)
                        onSeekPercent(target)
                    },
                    enabled = hasDocument && totalSegments > 0,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onPrevSentence,
                        enabled = hasDocument,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_skip_previous),
                            contentDescription = "Previous sentence",
                        )
                    }

                    IconButton(
                        onClick = onRewind15s,
                        enabled = hasDocument,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_replay_15),
                            contentDescription = "Rewind 15 seconds",
                        )
                    }

                    val playPauseModifier = if (playback.phase is PlaybackPhase.Buffering) {
                        Modifier
                            .size(54.dp)
                            .semantics {
                                contentDescription = "Pause"
                                stateDescription = "Buffering"
                            }
                    } else {
                        Modifier.size(54.dp)
                    }

                    FilledIconButton(
                        onClick = onPlayPause,
                        enabled = hasDocument,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = playPauseModifier,
                    ) {
                        when (playback.phase) {
                            is PlaybackPhase.Buffering -> {
                                CircularProgressIndicator(
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            PlaybackPhase.Playing -> {
                                Icon(
                                    painter = painterResource(R.drawable.ic_pause),
                                    contentDescription = "Pause",
                                )
                            }
                            PlaybackPhase.Idle,
                            is PlaybackPhase.Paused,
                            is PlaybackPhase.Completed,
                            is PlaybackPhase.Error,
                            -> {
                                Icon(
                                    painter = painterResource(R.drawable.ic_play),
                                    contentDescription = "Play",
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = onForward15s,
                        enabled = hasDocument,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_forward_15),
                            contentDescription = "Forward 15 seconds",
                        )
                    }

                    IconButton(
                        onClick = onNextSentence,
                        enabled = hasDocument,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_skip_next),
                            contentDescription = "Next sentence",
                        )
                    }
                }
            }
        }
    }
}

/**
 * Places the start and end metadata labels on one baseline-centered row when they fit
 * with at least [minHorizontalGap] between them, wrapping cleanly onto two compact lines
 * at large font scales or with long status error copy so labels never collide or drop %.
 */
@Composable
private fun SeekBarMetaRow(
    minHorizontalGap: Dp,
    verticalGap: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(
        content = content,
        modifier = modifier,
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.minWidth, 0) {}
        }
        val childConstraints = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(childConstraints) }
        val maxWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            val gapPx = minHorizontalGap.roundToPx()
            placeables.sumOf { it.width } + gapPx * (placeables.size - 1).coerceAtLeast(0)
        }

        if (placeables.size == 1) {
            val only = placeables[0]
            return@Layout layout(maxWidth, only.height) {
                only.placeRelative(0, 0)
            }
        }

        val left = placeables[0]
        val right = placeables[1]
        val horizontalGapPx = minHorizontalGap.roundToPx()
        val fitsOnOneLine = left.width + horizontalGapPx + right.width <= maxWidth

        if (fitsOnOneLine) {
            val height = maxOf(left.height, right.height)
            layout(maxWidth, height) {
                left.placeRelative(0, (height - left.height) / 2)
                right.placeRelative(
                    (maxWidth - right.width).coerceAtLeast(0),
                    (height - right.height) / 2,
                )
            }
        } else {
            val verticalGapPx = verticalGap.roundToPx()
            val height = left.height + verticalGapPx + right.height
            layout(maxWidth, height) {
                left.placeRelative(0, 0)
                right.placeRelative(0, left.height + verticalGapPx)
            }
        }
    }
}
