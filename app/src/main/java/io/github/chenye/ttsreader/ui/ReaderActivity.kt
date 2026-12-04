package io.github.chenye.ttsreader.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.extract.NanoBlockFilter
import io.github.chenye.ttsreader.extract.NanoFilterOutcome
import io.github.chenye.ttsreader.extract.SentenceSplitter
import io.github.chenye.ttsreader.extract.ShareUrlExtractor
import io.github.chenye.ttsreader.model.AiCleanStatus
import io.github.chenye.ttsreader.model.DocumentRepository
import io.github.chenye.ttsreader.model.ExtractedBlock
import io.github.chenye.ttsreader.model.ExtractedDocument
import io.github.chenye.ttsreader.model.ExtractionMethod
import io.github.chenye.ttsreader.model.TextProgressMapper
import io.github.chenye.ttsreader.service.PlaybackSnapshot
import io.github.chenye.ttsreader.service.ReaderAccessibilityService
import io.github.chenye.ttsreader.service.ReaderPlaybackService
import io.github.chenye.ttsreader.service.ReaderTileService
import io.github.chenye.ttsreader.storage.ReaderPreferences
import io.github.chenye.ttsreader.ui.theme.TtsReaderTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class ReaderActivity : ComponentActivity() {

    private var lastHandledSharePayload: String? = null
    private var sheetResetToken by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        val preferences = ReaderPreferences.getInstance(applicationContext)
        DocumentRepository.ensureHydrated(applicationContext)
        handleIncomingIntent(intent, preferences)

        setContent {
            TtsReaderTheme {
                val isDark = isSystemInDarkTheme()
                ReaderSheetHost(
                    preferences = preferences,
                    sheetResetToken = sheetResetToken,
                    isDarkTheme = isDark,
                    onUpdateEdgeToEdge = { expanded ->
                        val statusStyle = if (!expanded || isDark) {
                            SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                        } else {
                            SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                        }
                        enableEdgeToEdge(
                            statusBarStyle = statusStyle,
                            navigationBarStyle = SystemBarStyle.auto(
                                AndroidColor.TRANSPARENT,
                                AndroidColor.TRANSPARENT,
                            ),
                        )
                    },
                    onOpenAccessibilitySettings = ::openAccessibilitySettings,
                    onRequestAddTile = ::requestQuickSettingsTile,
                    onDismissSheet = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent, ReaderPreferences.getInstance(applicationContext))
    }

    private fun handleIncomingIntent(intent: Intent?, preferences: ReaderPreferences) {
        if (intent == null) return
        if (intent.getBooleanExtra(EXTRA_OPEN_AS_SHEET, false)) {
            sheetResetToken++
        }
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (shared.isNotEmpty() && shared != lastHandledSharePayload) {
                lastHandledSharePayload = shared
                loadSharedOrPastedText(shared, preferences, isShareIntent = true)
            }
        } else if (intent.getBooleanExtra(EXTRA_PROMPT_ACCESSIBILITY_SETUP, false)) {
            DocumentRepository.publishNotice("Enable TTS Reader Capture in Accessibility settings to capture other apps.")
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }.let { }
    }

    private fun requestQuickSettingsTile(onResult: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusBarManager = getSystemService(StatusBarManager::class.java)
            statusBarManager?.requestAddTileService(
                ComponentName(this, ReaderTileService::class.java),
                getString(R.string.tile_label),
                Icon.createWithResource(this, R.drawable.ic_article),
                mainExecutor,
            ) { resultCode ->
                val msg = when (resultCode) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Added 'Read Screen' Quick Settings tile"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "'Read Screen' tile is already in Quick Settings"
                    else -> "You can add 'Read Screen' from the Quick Settings edit menu"
                }
                onResult(msg)
            }
        } else {
            onResult("Add 'Read Screen' from your Quick Settings edit panel.")
        }
    }

    companion object {
        const val EXTRA_PROMPT_ACCESSIBILITY_SETUP = "extra_prompt_accessibility_setup"
        const val EXTRA_OPEN_AS_SHEET = "extra_open_as_sheet"

        fun createSampleDocument(): ExtractedDocument {
            val sampleBlocks = listOf(
                ExtractedBlock(
                    id = 0,
                    text = "Designing Calm Reading Tools for Mobile",
                    isHeading = true,
                ),
                ExtractedBlock(
                    id = 1,
                    text = "Long-form reading on a phone often competes with navigation bars, floating banners, and autoplay widgets that interrupt focus.",
                ),
                ExtractedBlock(
                    id = 2,
                    text = "A good reading mode strips away page chrome deterministically first, preserving headings and paragraphs before any optional cleanup runs.",
                ),
                ExtractedBlock(
                    id = 3,
                    text = "Lookahead synthesis keeps the next forty-five seconds of speech buffered in memory so sentence transitions stay seamless and scrubbing responds instantly.",
                ),
            )
            return ExtractedDocument(
                title = sampleBlocks.first().text,
                sourceLabel = "Sample Console",
                extractionMethod = ExtractionMethod.PASTED_TEXT,
                blocks = sampleBlocks,
            )
        }
    }
}

private fun loadSharedOrPastedText(
    rawInput: String,
    preferences: ReaderPreferences,
    isShareIntent: Boolean,
) {
    val prefs = preferences.settings.value
    val url = ShareUrlExtractor.extractFirstHttpUrl(rawInput)
    if (url != null) {
        val placeholder = ExtractedDocument(
            title = url,
            sourceLabel = "Loading article…",
            sourceUrl = url,
            extractionMethod = ExtractionMethod.SHARED_URL,
            blocks = listOf(ExtractedBlock(id = 0, text = "Fetching article from $url…")),
        )
        DocumentRepository.publishDocument(placeholder, aiCleanEnabled = prefs.aiCleanEnabled, autoPlay = false)
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                ShareUrlExtractor.fetchAndExtract(url)
            }.onSuccess { doc ->
                DocumentRepository.publishDocument(
                    document = doc,
                    aiCleanEnabled = prefs.aiCleanEnabled,
                    autoPlay = isShareIntent && prefs.autoPlayOnCapture,
                )
            }.onFailure { err ->
                DocumentRepository.publishNotice("Could not load URL: ${err.message ?: "Network error"}")
            }
        }
    } else {
        val blocks = SentenceSplitter.splitPlainTextToBlocks(rawInput)
        val title = blocks.firstOrNull()?.text?.take(80) ?: "Shared Text"
        val doc = ExtractedDocument(
            title = title,
            sourceLabel = if (isShareIntent) "Shared Text" else "Clipboard / Input",
            extractionMethod = if (isShareIntent) ExtractionMethod.SHARED_TEXT else ExtractionMethod.PASTED_TEXT,
            blocks = blocks,
        )
        DocumentRepository.publishDocument(
            document = doc,
            aiCleanEnabled = prefs.aiCleanEnabled,
            autoPlay = isShareIntent && prefs.autoPlayOnCapture,
        )
    }
}

@Composable
private fun ReaderSheetHost(
    preferences: ReaderPreferences,
    sheetResetToken: Int,
    isDarkTheme: Boolean,
    onUpdateEdgeToEdge: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAddTile: ((String) -> Unit) -> Unit,
    onDismissSheet: () -> Unit,
) {
    var isExpanded by remember { mutableStateOf(false) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(sheetResetToken) {
        if (sheetResetToken > 0) {
            isExpanded = false
            dragOffsetPx = 0f
        }
    }

    LaunchedEffect(isExpanded, isDarkTheme) {
        onUpdateEdgeToEdge(isExpanded)
    }

    BackHandler(enabled = isExpanded) {
        isExpanded = false
    }

    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val targetTopOffset = if (isExpanded) 0.dp else statusBarTop + 44.dp
    val animatedTopOffset by animateDpAsState(targetValue = targetTopOffset, label = "sheetTopOffset")
    val animatedCornerRadius by animateDpAsState(
        targetValue = if (isExpanded) 0.dp else 28.dp,
        label = "sheetCorners",
    )
    val scrimAlpha by animateFloatAsState(
        targetValue = if (isExpanded) 0f else 0.46f,
        label = "scrimAlpha",
    )

    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 96.dp.toPx() }
    val expandThresholdPx = with(density) { 56.dp.toPx() }

    Box(modifier = Modifier.fillMaxSize()) {
        // Translucent scrim behind popover sheet
        if (scrimAlpha > 0.01f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = scrimAlpha)),
            )
        }

        Column(modifier = Modifier.fillMaxSize()) {
            // Tap-scrim-to-dismiss area above the sheet
            if (animatedTopOffset > 0.dp) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(animatedTopOffset)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismissSheet,
                        ),
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(
                    topStart = animatedCornerRadius,
                    topEnd = animatedCornerRadius,
                ),
                tonalElevation = 1.dp,
                modifier = Modifier
                    .fillMaxSize()
                    .offset { IntOffset(0, dragOffsetPx.roundToInt().coerceAtLeast(0)) },
            ) {
                ReaderConsoleScreen(
                    preferences = preferences,
                    isExpanded = isExpanded,
                    onToggleExpanded = {
                        isExpanded = !isExpanded
                        dragOffsetPx = 0f
                    },
                    onDismissSheet = onDismissSheet,
                    onDragDelta = { delta ->
                        dragOffsetPx = (dragOffsetPx + delta).coerceAtLeast(-expandThresholdPx * 1.5f)
                    },
                    onDragEnd = {
                        when {
                            !isExpanded && dragOffsetPx > dismissThresholdPx -> onDismissSheet()
                            !isExpanded && dragOffsetPx < -expandThresholdPx -> {
                                isExpanded = true
                                dragOffsetPx = 0f
                            }
                            isExpanded && dragOffsetPx > dismissThresholdPx -> {
                                isExpanded = false
                                dragOffsetPx = 0f
                            }
                            else -> dragOffsetPx = 0f
                        }
                    },
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestAddTile = onRequestAddTile,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderConsoleScreen(
    preferences: ReaderPreferences,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    onDismissSheet: () -> Unit,
    onDragDelta: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAddTile: ((String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by preferences.settings.collectAsState()
    val docState by DocumentRepository.state.collectAsState()
    val playback by ReaderPlaybackService.playbackSnapshot.collectAsState()
    val a11yConnected by ReaderAccessibilityService.isRunning.collectAsState()

    var a11yEnabledInSettings by remember {
        mutableStateOf(isAccessibilityServiceEnabledInSettings(context))
    }
    var tileAddedHint by remember { mutableStateOf(false) }
    var showVoiceSheet by remember { mutableStateOf(false) }
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteInitialText by remember { mutableStateOf("") }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val lifecycleOwner = context as? LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        if (lifecycleOwner == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    a11yEnabledInSettings = isAccessibilityServiceEnabledInSettings(context)
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }
    }

    // Run non-blocking Gemini Nano block filter whenever a new deterministic document arrives
    val rawDoc = docState.rawDocument
    LaunchedEffect(rawDoc?.id, settings.aiCleanEnabled) {
        val doc = rawDoc ?: return@LaunchedEffect
        if (!settings.aiCleanEnabled) {
            DocumentRepository.setAiCleanEnabled(false)
            return@LaunchedEffect
        }
        if (doc.extractionMethod == ExtractionMethod.SHARED_URL && doc.sourceLabel == "Loading article…") {
            return@LaunchedEffect
        }
        if (docState.aiCleanStatus == AiCleanStatus.APPLIED ||
            docState.aiCleanStatus == AiCleanStatus.SKIPPED
        ) {
            return@LaunchedEffect
        }
        if (doc.blocks.size <= 2) return@LaunchedEffect

        DocumentRepository.updateAiCleanState(doc.id, AiCleanStatus.CLEANING)
        when (val outcome = NanoBlockFilter.filterBlocks(doc.blocks)) {
            is NanoFilterOutcome.Applied -> {
                DocumentRepository.updateAiCleanState(doc.id, AiCleanStatus.APPLIED, outcome.keptBlockIds)
            }
            is NanoFilterOutcome.Unavailable -> {
                DocumentRepository.updateAiCleanState(doc.id, AiCleanStatus.UNAVAILABLE)
            }
            is NanoFilterOutcome.Fallback -> {
                DocumentRepository.updateAiCleanState(doc.id, AiCleanStatus.SKIPPED)
            }
        }
    }

    // Auto-start playback when a triggered capture requests auto-play
    LaunchedEffect(docState.pendingAutoPlayToken) {
        if (docState.pendingAutoPlayToken > 0L && docState.segments.isNotEmpty()) {
            ensureNotificationPermissionIfNeeded()
            ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_SYNC_AND_PLAY)
        }
    }

    val activeDoc = docState.activeDocument
    val segments = docState.segments
    val effectivePlayback = remember(playback, activeDoc, segments, docState.restoredSentenceIndex) {
        if (activeDoc == null || playback.documentId == activeDoc.id) {
            playback
        } else {
            val clampedIdx = docState.restoredSentenceIndex.coerceIn(0, (segments.size - 1).coerceAtLeast(0))
            val percent = TextProgressMapper.progressPercent(segments, clampedIdx, 0)
            PlaybackSnapshot(
                documentId = activeDoc.id,
                title = activeDoc.title,
                isPlaying = false,
                isBuffering = false,
                currentSentenceIndex = clampedIdx,
                currentCharOffsetInSentence = 0,
                activeWordRange = null,
                progressPercent = percent,
                bufferedAheadMs = 0L,
                totalSentences = segments.size,
                statusError = null,
            )
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (isExpanded) Modifier.statusBarsPadding() else Modifier),
            ) {
                // Drag handle region (always draggable to collapse/dismiss or expand)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(isExpanded) {
                            detectVerticalDragGestures(
                                onDragEnd = onDragEnd,
                                onDragCancel = onDragEnd,
                                onVerticalDrag = { _, dragAmount -> onDragDelta(dragAmount) },
                            )
                        }
                        .padding(top = 10.dp, bottom = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.32f),
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .width(36.dp)
                            .height(4.dp),
                    ) {}
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 6.dp, end = 6.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onToggleExpanded,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(
                                if (isExpanded) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen,
                            ),
                            contentDescription = if (isExpanded) "Collapse to sheet" else "Expand fullscreen",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Text(
                        text = "Reader",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                    )

                    FilterChip(
                        selected = settings.aiCleanEnabled && docState.aiCleanStatus != AiCleanStatus.UNAVAILABLE,
                        onClick = {
                            val next = !settings.aiCleanEnabled
                            preferences.setAiCleanEnabled(next)
                            DocumentRepository.setAiCleanEnabled(next)
                        },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_auto_awesome),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        label = {
                            Text(
                                text = when {
                                    !settings.aiCleanEnabled -> "AI Off"
                                    docState.aiCleanStatus == AiCleanStatus.CLEANING -> "Cleaning"
                                    docState.aiCleanStatus == AiCleanStatus.APPLIED -> "AI Clean"
                                    docState.aiCleanStatus == AiCleanStatus.UNAVAILABLE -> "No Nano"
                                    else -> "AI Clean"
                                },
                                maxLines = 1,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    )

                    IconButton(
                        onClick = {
                            pasteInitialText = readClipboardText(context).orEmpty()
                            showPasteDialog = true
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_content_paste),
                            contentDescription = "Paste text or URL",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    IconButton(
                        onClick = { showVoiceSheet = true },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_settings),
                            contentDescription = "Voice and engine settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    IconButton(
                        onClick = onDismissSheet,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_close),
                            contentDescription = "Close reader",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                )
            }
        },
        bottomBar = {
            BottomPlayerBar(
                playback = effectivePlayback,
                hasDocument = segments.isNotEmpty(),
                totalSegments = segments.size,
                onPlayPause = {
                    ensureNotificationPermissionIfNeeded()
                    val action = if (effectivePlayback.isPlaying) {
                        ReaderPlaybackService.ACTION_PAUSE
                    } else {
                        ReaderPlaybackService.ACTION_SYNC_AND_PLAY
                    }
                    ReaderPlaybackService.dispatchAction(context, action)
                },
                onPrevSentence = {
                    ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_PREV_SENTENCE)
                },
                onNextSentence = {
                    ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_NEXT_SENTENCE)
                },
                onRewind15s = {
                    ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_REWIND_15S)
                },
                onForward15s = {
                    ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_FORWARD_15S)
                },
                onSeekPercent = { percent ->
                    ensureNotificationPermissionIfNeeded()
                    ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_SEEK_PERCENT) {
                        putExtra(ReaderPlaybackService.EXTRA_PERCENT, percent)
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (activeDoc?.sourceLabel == "Loading article…") {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp),
                    )
                }

                val fetchUrl = activeDoc?.sourceUrl?.takeIf {
                    it.isNotBlank() &&
                        activeDoc.extractionMethod != ExtractionMethod.SHARED_URL &&
                        activeDoc.sourceLabel != "Loading article…"
                }
                if (fetchUrl != null) {
                    val isCollapsed = activeDoc.collapsedSectionsDetected
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            modifier = Modifier
                                .widthIn(max = 680.dp)
                                .fillMaxWidth()
                                .padding(horizontal = 22.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FilterChip(
                                selected = isCollapsed,
                                onClick = {
                                    loadSharedOrPastedText(fetchUrl, preferences, isShareIntent = false)
                                },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_refresh),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                label = {
                                    Text(
                                        text = "Fetch Full Article",
                                        maxLines = 1,
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                ),
                            )
                            if (isCollapsed) {
                                Text(
                                    text = "Collapsed sections detected",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                ReaderDocumentView(
                    document = activeDoc,
                    segments = segments,
                    activeSentenceIndex = effectivePlayback.currentSentenceIndex,
                    activeWordRange = effectivePlayback.activeWordRange,
                    activeCharOffsetInSentence = effectivePlayback.currentCharOffsetInSentence,
                    statusNotice = docState.statusBannerMessage,
                    accessibilityEnabled = a11yEnabledInSettings,
                    accessibilityConnected = a11yConnected,
                    tileAddedHint = tileAddedHint,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestAddTile = {
                        onRequestAddTile { message ->
                            tileAddedHint = true
                            scope.launch {
                                snackbarHostState.showSnackbar(message)
                            }
                        }
                    },
                    onDismissNotice = { DocumentRepository.publishNotice(null) },
                    onSentenceClick = { index ->
                        ensureNotificationPermissionIfNeeded()
                        ReaderPlaybackService.dispatchAction(context, ReaderPlaybackService.ACTION_JUMP_SENTENCE) {
                            putExtra(ReaderPlaybackService.EXTRA_SENTENCE_INDEX, index)
                            putExtra(ReaderPlaybackService.EXTRA_AUTO_PLAY, true)
                        }
                    },
                    onLoadSampleArticle = {
                        val sample = ReaderActivity.createSampleDocument()
                        DocumentRepository.publishDocument(
                            document = sample,
                            aiCleanEnabled = settings.aiCleanEnabled,
                            autoPlay = false,
                        )
                    },
                    onOpenPasteDialog = {
                        pasteInitialText = readClipboardText(context).orEmpty()
                        showPasteDialog = true
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (showVoiceSheet) {
        VoicePickerSheet(
            settings = settings,
            onSelectEngineAndVoice = { engine, voice ->
                preferences.setEngineAndVoice(engine, voice)
            },
            onRateChange = { preferences.setSpeechRate(it) },
            onPitchChange = { preferences.setPitch(it) },
            onBreathGroupChunkingChange = { preferences.setBreathGroupChunkingEnabled(it) },
            onTargetChunkCharsChange = { preferences.setTargetChunkChars(it) },
            onResetProsody = {
                preferences.setSpeechRate(io.github.chenye.ttsreader.storage.ReaderSettings.DEFAULT_SPEECH_RATE)
                preferences.setPitch(io.github.chenye.ttsreader.storage.ReaderSettings.DEFAULT_PITCH)
            },
            onDismiss = { showVoiceSheet = false },
        )
    }

    if (showPasteDialog) {
        PasteInputDialog(
            initialText = pasteInitialText,
            onSubmit = { submitted ->
                showPasteDialog = false
                loadSharedOrPastedText(submitted, preferences, isShareIntent = false)
            },
            onDismiss = { showPasteDialog = false },
        )
    }
}

private fun isAccessibilityServiceEnabledInSettings(context: Context): Boolean {
    val enabledServices = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
    }.getOrNull().orEmpty()
    val expected = ComponentName(context, ReaderAccessibilityService::class.java).flattenToString()
    val shortExpected = "${context.packageName}/.${ReaderAccessibilityService::class.java.simpleName}"
    return enabledServices.split(':').any { entry ->
        entry.equals(expected, ignoreCase = true) || entry.equals(shortExpected, ignoreCase = true)
    }
}

private fun readClipboardText(context: Context): String? {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    val clip: ClipData = clipboard.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
}
