package io.github.chenye.ttsreader.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.storage.ReaderSettings
import io.github.chenye.ttsreader.tts.TtsEngineDiscovery
import io.github.chenye.ttsreader.tts.TtsEngineInfo
import io.github.chenye.ttsreader.tts.TtsVoiceInfo
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoicePickerSheet(
    settings: ReaderSettings,
    onSelectEngineAndVoice: (String?, String?) -> Unit,
    onRateChange: (Float) -> Unit,
    onPitchChange: (Float) -> Unit,
    onBreathGroupChunkingChange: (Boolean) -> Unit,
    onTargetChunkCharsChange: (Int) -> Unit,
    onResetProsody: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )

    val rateSliderState = rememberSliderState(
        value = settings.speechRate,
        trackRange = ReaderSettings.MIN_RATE..ReaderSettings.MAX_RATE,
    )
    LaunchedEffect(settings.speechRate) {
        if (!rateSliderState.isDragging) {
            rateSliderState.value = settings.speechRate
        }
    }

    val pitchSliderState = rememberSliderState(
        value = settings.pitch,
        trackRange = ReaderSettings.MIN_PITCH..ReaderSettings.MAX_PITCH,
    )
    LaunchedEffect(settings.pitch) {
        if (!pitchSliderState.isDragging) {
            pitchSliderState.value = settings.pitch
        }
    }

    val chunkSliderSteps = remember {
        (((ReaderSettings.MAX_TARGET_CHUNK_CHARS - ReaderSettings.MIN_TARGET_CHUNK_CHARS) /
            ReaderSettings.TARGET_CHUNK_CHARS_STEP) - 1).coerceAtLeast(0)
    }
    val initialChunkChars = settings.targetChunkChars.coerceIn(
        ReaderSettings.MIN_TARGET_CHUNK_CHARS,
        ReaderSettings.MAX_TARGET_CHUNK_CHARS,
    )
    val targetChunkSliderState = rememberSliderState(
        value = initialChunkChars.toFloat(),
        steps = chunkSliderSteps,
        trackRange = ReaderSettings.MIN_TARGET_CHUNK_CHARS.toFloat()..ReaderSettings.MAX_TARGET_CHUNK_CHARS.toFloat(),
    )
    LaunchedEffect(settings.targetChunkChars) {
        if (!targetChunkSliderState.isDragging) {
            targetChunkSliderState.value = settings.targetChunkChars.coerceIn(
                ReaderSettings.MIN_TARGET_CHUNK_CHARS,
                ReaderSettings.MAX_TARGET_CHUNK_CHARS,
            ).toFloat()
        }
    }

    val engines = remember(context) { TtsEngineDiscovery.discoverEngines(context.applicationContext) }
    val activeEnginePkg = settings.enginePackage
        ?: engines.firstOrNull { it.isSystemDefault }?.packageName
        ?: engines.firstOrNull()?.packageName

    var voices by remember { mutableStateOf<List<TtsVoiceInfo>>(emptyList()) }
    var loadingVoices by remember { mutableStateOf(false) }
    var refreshNonce by remember { mutableIntStateOf(0) }

    LaunchedEffect(activeEnginePkg, refreshNonce) {
        loadingVoices = true
        voices = TtsEngineDiscovery.discoverVoices(context.applicationContext, activeEnginePkg)
        loadingVoices = false
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Voice & Engine",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                TextButton(
                    onClick = onResetProsody,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Reset 1.0x")
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "prosody_controls") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = String.format(Locale.US, "Speed: %.2fx", settings.speechRate),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Slider(
                            state = rateSliderState,
                            onValueChange = { value ->
                                rateSliderState.value = value
                                onRateChange(value)
                            },
                        )

                        Text(
                            text = String.format(Locale.US, "Pitch: %.2fx", settings.pitch),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Slider(
                            state = pitchSliderState,
                            onValueChange = { value ->
                                pitchSliderState.value = value
                                onPitchChange(value)
                            },
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .toggleable(
                                    value = settings.breathGroupChunkingEnabled,
                                    role = Role.Switch,
                                    onValueChange = onBreathGroupChunkingChange,
                                )
                                .heightIn(min = 48.dp)
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "Breath-group chunking",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Merge short sentences within a paragraph up to ${ReaderSettings.MAX_TARGET_CHUNK_CHARS} chars (~9 s); keeps first chunk and long sentences intact",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = settings.breathGroupChunkingEnabled,
                                onCheckedChange = null,
                            )
                        }

                        AnimatedVisibility(visible = settings.breathGroupChunkingEnabled) {
                            val displayedChars = ReaderSettings.snapTargetChunkChars(
                                targetChunkSliderState.value.roundToInt(),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Target chunk size",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text = "$displayedChars chars",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Slider(
                                    state = targetChunkSliderState,
                                    enabled = settings.breathGroupChunkingEnabled,
                                    onValueChange = { value ->
                                        targetChunkSliderState.value = value
                                    },
                                    onValueChangeFinished = {
                                        val snapped = ReaderSettings.snapTargetChunkChars(
                                            targetChunkSliderState.value.roundToInt(),
                                        )
                                        targetChunkSliderState.value = snapped.toFloat()
                                        if (snapped != settings.targetChunkChars) {
                                            onTargetChunkCharsChange(snapped)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }

                item(key = "engines_divider") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            text = "TTS Engine",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                item(key = "engines_row") {
                    EngineSelectorList(
                        engines = engines,
                        selectedPackage = activeEnginePkg,
                        onSelectEngine = { pkg ->
                            onSelectEngineAndVoice(pkg, null)
                        },
                    )
                }

                item(key = "voices_header") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Voices (${voices.size})",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (loadingVoices) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        IconButton(
                            onClick = { refreshNonce++ },
                            enabled = !loadingVoices,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = "Refresh voices",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                if (!loadingVoices && voices.isEmpty()) {
                    item(key = "no_voices") {
                        Text(
                            text = "No voices reported for this engine; system default will be used.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                } else {
                    items(voices.take(40), key = { it.name }) { voice ->
                        val isSelected = settings.voiceName.equals(voice.name, ignoreCase = true)
                        Surface(
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                            contentColor = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onSelectEngineAndVoice(activeEnginePkg, voice.name)
                                }
                                .heightIn(min = 48.dp),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = voice.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val tags = buildList {
                                        add(voice.localeTag)
                                        if (voice.isStarVoice) add("Star")
                                        add(if (voice.isInstalled) "Installed" else "Not installed")
                                    }.joinToString(" • ")
                                    Text(
                                        text = tags,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_check),
                                        contentDescription = "Selected",
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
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
}

@Composable
private fun EngineSelectorList(
    engines: List<TtsEngineInfo>,
    selectedPackage: String?,
    onSelectEngine: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (engine in engines) {
            val selected = engine.packageName == selectedPackage
            FilterChip(
                selected = selected,
                onClick = { onSelectEngine(engine.packageName) },
                label = {
                    val suffix = if (engine.isSystemDefault) " (Default)" else ""
                    Text("${engine.label}$suffix", maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
            )
        }
    }
}
