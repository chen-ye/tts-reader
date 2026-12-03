package io.github.chenye.ttsreader.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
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
import io.github.chenye.ttsreader.service.ReaderAccessibilityService
import io.github.chenye.ttsreader.service.ReaderPlaybackService
import io.github.chenye.ttsreader.service.ReaderTileService
import io.github.chenye.ttsreader.storage.ReaderPreferences
import io.github.chenye.ttsreader.ui.theme.TtsReaderTheme
import kotlinx.coroutines.launch

class ReaderActivity : ComponentActivity() {

    private var lastHandledSharePayload: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val preferences = ReaderPreferences.getInstance(applicationContext)
        handleIncomingIntent(intent, preferences)

        setContent {
            TtsReaderTheme {
                Surface(
                    color = MaterialTheme.colorScheme.background,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    ReaderConsoleScreen(
                        preferences = preferences,
                        onOpenAccessibilitySettings = ::openAccessibilitySettings,
                        onRequestAddTile = ::requestQuickSettingsTile,
                    )
                }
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
        // Fetching runs via coroutine from UI or global scope; trigger lightweight loader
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReaderConsoleScreen(
    preferences: ReaderPreferences,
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

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "TTS Reader",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                actions = {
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
                        modifier = Modifier.heightIn(min = 48.dp),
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
                        )
                    }

                    IconButton(
                        onClick = { showVoiceSheet = true },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_settings),
                            contentDescription = "Voice and engine settings",
                        )
                    }
                },
            )
        },
        bottomBar = {
            BottomPlayerBar(
                playback = playback,
                hasDocument = segments.isNotEmpty(),
                totalSegments = segments.size,
                onPlayPause = {
                    ensureNotificationPermissionIfNeeded()
                    val action = if (playback.isPlaying) {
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
            if (activeDoc?.sourceLabel == "Loading article…") {
                LinearProgressIndicator(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 16.dp),
                )
            }

            ReaderDocumentView(
                document = activeDoc,
                segments = segments,
                activeSentenceIndex = playback.currentSentenceIndex,
                activeWordRange = playback.activeWordRange,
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
            )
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
