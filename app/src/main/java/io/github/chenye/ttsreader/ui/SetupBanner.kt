package io.github.chenye.ttsreader.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.chenye.ttsreader.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SetupBanner(
    accessibilityEnabled: Boolean,
    accessibilityConnected: Boolean,
    tileAddedHint: Boolean,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAddTile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (accessibilityEnabled && accessibilityConnected && tileAddedHint) {
        return
    }

    val containerColor = if (accessibilityEnabled) {
        MaterialTheme.colorScheme.surfaceContainerLow
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = if (accessibilityEnabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    painter = painterResource(
                        if (accessibilityEnabled) R.drawable.ic_check_circle else R.drawable.ic_accessibility,
                    ),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            accessibilityConnected -> "Screen capture ready"
                            accessibilityEnabled -> "Service enabled — reconnect pending"
                            else -> "Enable Read-Aloud Trigger"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (accessibilityEnabled) {
                            "Tap the Accessibility button or Quick Settings 'Read Screen' tile in any app."
                        } else {
                            "Turn on TTS Reader Capture in Accessibility settings to read any app screen."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.85f),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!accessibilityEnabled || !accessibilityConnected) {
                    FilledTonalButton(
                        onClick = onOpenAccessibilitySettings,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text("Accessibility Settings")
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !tileAddedHint) {
                    OutlinedButton(
                        onClick = onRequestAddTile,
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = contentColor,
                        ),
                        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.5f)),
                    ) {
                        Text("Add Quick Tile")
                    }
                }
            }
        }
    }
}
