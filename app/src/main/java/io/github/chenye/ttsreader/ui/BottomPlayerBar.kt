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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.service.PlaybackSnapshot
import kotlin.math.roundToLong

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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val effectiveTotal = if (playback.totalSentences > 0) playback.totalSentences else totalSegments
                    val total = effectiveTotal.coerceAtLeast(1)
                    val sentenceDisplay = if (hasDocument) {
                        "Sentence ${playback.currentSentenceIndex + 1} of $total"
                    } else {
                        "Ready to read"
                    }
                    Text(
                        text = sentenceDisplay,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    val bufferLabel = when {
                        !hasDocument -> ""
                        playback.statusError != null -> playback.statusError
                        playback.isBuffering -> "Synthesizing…"
                        playback.bufferedAheadMs > 0L -> "$displayPercent% • ${(playback.bufferedAheadMs / 1000L)}s ahead"
                        else -> "$displayPercent%"
                    }
                    Text(
                        text = bufferLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (playback.statusError != null) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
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

                    FilledIconButton(
                        onClick = onPlayPause,
                        enabled = hasDocument,
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                        modifier = Modifier.size(54.dp),
                    ) {
                        if (playback.isBuffering && playback.isPlaying) {
                            CircularProgressIndicator(
                                color = MaterialTheme.colorScheme.onPrimary,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(22.dp),
                            )
                        } else {
                            Icon(
                                painter = painterResource(
                                    if (playback.isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                                ),
                                contentDescription = if (playback.isPlaying) "Pause" else "Play",
                            )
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
