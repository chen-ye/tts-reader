package io.github.chenye.ttsreader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import io.github.chenye.ttsreader.R
import io.github.chenye.ttsreader.ReaderApplication
import io.github.chenye.ttsreader.model.DocumentRepository
import io.github.chenye.ttsreader.model.SentenceSegment
import io.github.chenye.ttsreader.model.TextProgressMapper
import io.github.chenye.ttsreader.storage.ReaderPreferences
import io.github.chenye.ttsreader.tts.PlaybackEngineState
import io.github.chenye.ttsreader.tts.PlaybackPhase
import io.github.chenye.ttsreader.tts.TtsLookaheadEngine
import io.github.chenye.ttsreader.ui.ReaderActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PlaybackSnapshot(
    val documentId: String? = null,
    val title: String = "",
    val phase: PlaybackPhase = PlaybackPhase.Idle,
    val currentSentenceIndex: Int = 0,
    val currentCharOffsetInSentence: Int = 0,
    val activeWordRange: IntRange? = null,
    val progressPercent: Int = 0,
    val bufferedAheadMs: Long = 0L,
    val totalSentences: Int = 0,
) {
    val isActive: Boolean get() = phase.isActive
    val isPlaying: Boolean get() = phase is PlaybackPhase.Playing
    val isBuffering: Boolean get() = phase is PlaybackPhase.Buffering
    val statusError: String? get() = (phase as? PlaybackPhase.Error)?.message
    val completionToken: Long get() = (phase as? PlaybackPhase.Completed)?.completionToken ?: 0L
}

class ReaderPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var preferences: ReaderPreferences
    private lateinit var engine: TtsLookaheadEngine
    private lateinit var mediaSession: MediaSession
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private var wasPlayingBeforeTransientLoss = false
    private var seekDebounceJob: Job? = null
    private var loadedDocumentKey: String? = null
    private var loadedDocumentId: String? = null
    @Volatile
    private var foregroundStarted = false
    private val serviceDestroyed = AtomicBoolean(false)
    private val foregroundGeneration = AtomicLong(0L)
    private val ipcResetNonce = AtomicLong(0L)
    private val lastForegroundNotificationKey = AtomicReference<NotificationKey?>(null)
    private val ipcChannel = Channel<PendingIpcUpdate>(Channel.CONFLATED)
    private var lastSeenCompletionToken = 0L
    private var lastProgressPersistElapsedMs = 0L

    private data class SessionStateKey(
        val stateCode: Int,
        val percent: Int,
        val errorMessage: String? = null,
    )

    private data class NotificationKey(
        val docId: String?,
        val isActive: Boolean,
        val sentenceIndex: Int,
        val percent: Int,
        val totalSentences: Int,
    )

    private data class PendingIpcUpdate(
        val engineState: PlaybackEngineState,
        val docId: String?,
        val notifTitle: String,
        val metaTitle: String,
        val metaArtist: String,
        val currentSentenceText: String?,
        val totalSentences: Int,
        val percent: Int,
        val foregroundAllowed: Boolean,
        val foregroundGen: Long,
        val resetNonce: Long,
    )

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                wasPlayingBeforeTransientLoss = false
                engine.pause()
                flushCursorNow(force = true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (engine.state.value.isActive) {
                    wasPlayingBeforeTransientLoss = true
                    engine.pause()
                    flushCursorNow(force = true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (wasPlayingBeforeTransientLoss) {
                    wasPlayingBeforeTransientLoss = false
                    engine.playOrResume()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        preferences = ReaderPreferences.getInstance(applicationContext)
        DocumentRepository.ensureHydrated(applicationContext)
        val platform = (application as? ReaderApplication)?.createPlaybackPlatform()
        engine = if (platform != null) {
            TtsLookaheadEngine(platform)
        } else {
            TtsLookaheadEngine(applicationContext)
        }
        audioManager = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureNotificationChannel()

        val sessionPendingIntent = PendingIntent.getActivity(
            applicationContext,
            10,
            Intent(applicationContext, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        mediaSession = MediaSession(applicationContext, "TtsReaderSession").apply {
            setSessionActivity(sessionPendingIntent)
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        handlePlay()
                    }

                    override fun onPause() {
                        handlePause()
                    }

                    override fun onStop() {
                        handleStop()
                    }

                    override fun onSkipToPrevious() {
                        handleSkipRelative(-1)
                    }

                    override fun onSkipToNext() {
                        handleSkipRelative(1)
                    }

                    override fun onSeekTo(pos: Long) {
                        scheduleDebouncedSeek(pos)
                    }

                    override fun onCustomAction(action: String, extras: Bundle?) {
                        when (action) {
                            ACTION_REWIND_15S -> {
                                engine.seekByAudioMs(-SEEK_STEP_MS)
                                flushCursorNow(force = true)
                            }
                            ACTION_FORWARD_15S -> {
                                engine.seekByAudioMs(SEEK_STEP_MS)
                                flushCursorNow(force = true)
                            }
                        }
                    }
                },
            )
            isActive = true
        }
        _sessionToken.value = mediaSession.sessionToken

        serviceScope.launch {
            preferences.settings.collectLatest { settings ->
                engine.updateSettings(
                    newEnginePackage = settings.enginePackage,
                    newVoiceName = settings.voiceName,
                    newSpeechRate = settings.speechRate,
                    newPitch = settings.pitch,
                    newBreathGroupChunkingEnabled = settings.breathGroupChunkingEnabled,
                    newTargetChunkChars = settings.targetChunkChars,
                )
            }
        }

        serviceScope.launch {
            DocumentRepository.state.collectLatest { docState ->
                syncDocument(
                    docId = docState.activeDocument?.id,
                    segments = docState.segments,
                    restoredSentenceIndex = docState.restoredSentenceIndex,
                )
            }
        }

        serviceScope.launch(Dispatchers.IO) {
            runIpcPublisherLoop()
        }

        serviceScope.launch {
            engine.state.collectLatest { engineState ->
                publishSessionAndUiState(engineState)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DocumentRepository.ensureHydrated(applicationContext)
        when (intent?.action) {
            ACTION_SYNC_AND_PLAY -> {
                syncFromRepository()
                handlePlay()
            }
            ACTION_TOGGLE_PLAY_PAUSE -> {
                if (engine.state.value.isActive) handlePause() else handlePlay()
            }
            ACTION_PLAY -> handlePlay()
            ACTION_PAUSE -> handlePause()
            ACTION_STOP -> handleStop()
            ACTION_PREV_SENTENCE -> handleSkipRelative(-1)
            ACTION_NEXT_SENTENCE -> handleSkipRelative(1)
            ACTION_REWIND_15S -> {
                engine.seekByAudioMs(-SEEK_STEP_MS)
                flushCursorNow(force = true)
            }
            ACTION_FORWARD_15S -> {
                engine.seekByAudioMs(SEEK_STEP_MS)
                flushCursorNow(force = true)
            }
            ACTION_JUMP_SENTENCE -> {
                syncFromRepository()
                val idx = intent.getIntExtra(EXTRA_SENTENCE_INDEX, 0)
                val autoPlay = intent.getBooleanExtra(EXTRA_AUTO_PLAY, true)
                if (autoPlay && !requestAudioFocus()) return START_NOT_STICKY
                if (autoPlay) ensureForegroundStarted()
                engine.jumpToSentence(idx, autoPlay = autoPlay)
                flushCursorNow(force = true)
            }
            ACTION_SEEK_PERCENT -> {
                syncFromRepository()
                val percent = intent.getLongExtra(EXTRA_PERCENT, 0L)
                val segments = DocumentRepository.state.value.segments
                val targetIdx = TextProgressMapper.resolveSentenceForPercent(segments, percent)
                val autoPlay = engine.state.value.isActive || requestAudioFocus()
                if (autoPlay) ensureForegroundStarted()
                engine.jumpToSentence(targetIdx, autoPlay = autoPlay)
                flushCursorNow(force = true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceDestroyed.set(true)
        foregroundStarted = false
        foregroundGeneration.incrementAndGet()
        lastForegroundNotificationKey.set(null)
        ipcChannel.close()
        seekDebounceJob?.cancel()
        val finalDocId = loadedDocumentId ?: DocumentRepository.state.value.activeDocument?.id
        val finalSentenceIndex = engine.state.value.currentSentenceIndex
        DocumentRepository.flushPlaybackCursor(
            context = applicationContext,
            documentId = finalDocId,
            sentenceIndex = finalSentenceIndex,
            force = true,
        )
        abandonAudioFocus()
        engine.release()
        runCatching { notificationManager.cancel(NOTIFICATION_ID) }.let { }
        _playbackSnapshot.value = PlaybackSnapshot()
        runCatching {
            mediaSession.isActive = false
            mediaSession.release()
        }.let { }
        serviceScope.cancel()
        _sessionToken.value = null
        super.onDestroy()
    }

    private fun syncFromRepository() {
        val docState = DocumentRepository.state.value
        syncDocument(
            docId = docState.activeDocument?.id,
            segments = docState.segments,
            restoredSentenceIndex = docState.restoredSentenceIndex,
        )
    }

    private fun syncDocument(
        docId: String?,
        segments: List<SentenceSegment>,
        restoredSentenceIndex: Int = 0,
    ) {
        val segmentSignature = segments.fold(0) { acc, seg ->
            31 * acc + (31 * seg.blockId + seg.text.hashCode())
        }
        val docKey = "${docId.orEmpty()}:${segments.size}:$segmentSignature"
        if (docKey == loadedDocumentKey) return
        val sameDocumentId = docId != null && docId == loadedDocumentId
        loadedDocumentKey = docKey
        loadedDocumentId = docId

        if (sameDocumentId) {
            engine.updateDocumentSegmentsPreservingPlayback(segments)
        } else {
            ipcResetNonce.incrementAndGet()
            engine.setDocument(segments, startIndex = restoredSentenceIndex)
        }
        publishSessionAndUiState(engine.state.value)
    }

    private fun handlePlay() {
        if (DocumentRepository.state.value.segments.isEmpty()) return
        if (!requestAudioFocus()) return
        ensureForegroundStarted()
        engine.playOrResume()
    }

    private fun handlePause() {
        wasPlayingBeforeTransientLoss = false
        engine.pause()
        publishSessionAndUiState(engine.state.value)
        flushCursorNow(force = true)
    }

    private fun handleStop() {
        wasPlayingBeforeTransientLoss = false
        abandonAudioFocus()
        foregroundStarted = false
        foregroundGeneration.incrementAndGet()
        lastForegroundNotificationKey.set(null)
        ipcResetNonce.incrementAndGet()
        engine.stop()
        flushCursorNow(force = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleSkipRelative(delta: Int) {
        val segments = DocumentRepository.state.value.segments
        if (segments.isEmpty()) return
        val next = (engine.state.value.currentSentenceIndex + delta).coerceIn(0, segments.lastIndex)
        val shouldPlay = engine.state.value.isActive || requestAudioFocus()
        if (shouldPlay) {
            ensureForegroundStarted()
        }
        engine.jumpToSentence(next, autoPlay = shouldPlay)
        flushCursorNow(force = true)
    }

    private fun scheduleDebouncedSeek(percentPos: Long) {
        seekDebounceJob?.cancel()
        seekDebounceJob = serviceScope.launch {
            delay(SEEK_DEBOUNCE_MS)
            val segments = DocumentRepository.state.value.segments
            if (segments.isEmpty()) return@launch
            val targetIdx = TextProgressMapper.resolveSentenceForPercent(segments, percentPos)
            val shouldPlay = engine.state.value.isActive || requestAudioFocus()
            if (shouldPlay) {
                ensureForegroundStarted()
            }
            engine.jumpToSentence(targetIdx, autoPlay = shouldPlay)
            flushCursorNow(force = true)
        }
    }

    private fun flushCursorNow(force: Boolean) {
        val docId = loadedDocumentId ?: DocumentRepository.state.value.activeDocument?.id
        val sentenceIdx = engine.state.value.currentSentenceIndex
        lastProgressPersistElapsedMs = SystemClock.elapsedRealtime()
        DocumentRepository.flushPlaybackCursor(
            context = applicationContext,
            documentId = docId,
            sentenceIndex = sentenceIdx,
            force = force,
        )
    }

    private fun publishSessionAndUiState(engineState: PlaybackEngineState) {
        val docState = DocumentRepository.state.value
        val doc = docState.activeDocument
        val segments = docState.segments
        val percent = TextProgressMapper.progressPercent(
            segments = segments,
            sentenceIndex = engineState.currentSentenceIndex,
            charOffsetInSentence = engineState.currentCharOffsetInSentence,
        )

        DocumentRepository.updatePlaybackCursor(doc?.id, engineState.currentSentenceIndex)
        val completedPhase = engineState.phase as? PlaybackPhase.Completed
        if (completedPhase != null && completedPhase.completionToken != lastSeenCompletionToken) {
            lastSeenCompletionToken = completedPhase.completionToken
            lastProgressPersistElapsedMs = SystemClock.elapsedRealtime()
            DocumentRepository.flushPlaybackCursor(
                context = applicationContext,
                documentId = doc?.id,
                sentenceIndex = engineState.currentSentenceIndex,
                force = true,
            )
        } else if (engineState.isActive) {
            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastProgressPersistElapsedMs >= PROGRESS_PERSIST_INTERVAL_MS) {
                lastProgressPersistElapsedMs = nowMs
                DocumentRepository.flushPlaybackCursor(
                    context = applicationContext,
                    documentId = doc?.id,
                    sentenceIndex = engineState.currentSentenceIndex,
                    force = false,
                )
            }
        }

        _playbackSnapshot.value = PlaybackSnapshot(
            documentId = doc?.id,
            title = doc?.title.orEmpty(),
            phase = engineState.phase,
            currentSentenceIndex = engineState.currentSentenceIndex,
            currentCharOffsetInSentence = engineState.currentCharOffsetInSentence,
            activeWordRange = engineState.activeWordRange,
            progressPercent = percent,
            bufferedAheadMs = engineState.bufferedAheadMs,
            totalSentences = segments.size,
        )

        val rawTitle = doc?.title.orEmpty()
        val rawSource = doc?.sourceLabel.orEmpty()
        ipcChannel.trySend(
            PendingIpcUpdate(
                engineState = engineState,
                docId = doc?.id,
                notifTitle = rawTitle.ifBlank { "TTS Reader" },
                metaTitle = rawTitle.ifBlank { "Reading Article" },
                metaArtist = rawSource.ifBlank { "TTS Reader" },
                currentSentenceText = segments.getOrNull(engineState.currentSentenceIndex)?.text,
                totalSentences = segments.size,
                percent = percent,
                foregroundAllowed = foregroundStarted,
                foregroundGen = foregroundGeneration.get(),
                resetNonce = ipcResetNonce.get(),
            ),
        ).let { }
    }

    private suspend fun runIpcPublisherLoop() {
        var bgLastMetadataKey: Pair<String, String>? = null
        var bgLastSessionStateKey: SessionStateKey? = null
        var bgLastNotificationKey: NotificationKey? = null
        var bgLastResetNonce = -1L

        for (req in ipcChannel) {
            if (serviceDestroyed.get()) break
            if (req.resetNonce != bgLastResetNonce) {
                bgLastResetNonce = req.resetNonce
                bgLastSessionStateKey = null
                bgLastNotificationKey = null
            }

            val metadataKey = req.metaTitle to req.metaArtist
            if (metadataKey != bgLastMetadataKey) {
                bgLastMetadataKey = metadataKey
                if (!serviceDestroyed.get()) {
                    runCatching {
                        mediaSession.setMetadata(
                            MediaMetadata.Builder()
                                .putString(MediaMetadata.METADATA_KEY_TITLE, req.metaTitle)
                                .putString(MediaMetadata.METADATA_KEY_ARTIST, req.metaArtist)
                                .putLong(MediaMetadata.METADATA_KEY_DURATION, SCRUB_MAX_DURATION)
                                .build(),
                        )
                    }.let { }
                }
            }

            val stateCode = when (req.engineState.phase) {
                is PlaybackPhase.Buffering -> PlaybackState.STATE_BUFFERING
                PlaybackPhase.Playing -> PlaybackState.STATE_PLAYING
                is PlaybackPhase.Paused -> PlaybackState.STATE_PAUSED
                is PlaybackPhase.Error -> PlaybackState.STATE_ERROR
                PlaybackPhase.Idle,
                is PlaybackPhase.Completed,
                -> if (req.totalSentences > 0) PlaybackState.STATE_PAUSED else PlaybackState.STATE_STOPPED
            }
            val errorMessage = (req.engineState.phase as? PlaybackPhase.Error)?.message
            val sessionKey = SessionStateKey(
                stateCode = stateCode,
                percent = req.percent,
                errorMessage = errorMessage,
            )
            if (sessionKey != bgLastSessionStateKey) {
                bgLastSessionStateKey = sessionKey
                val playbackState = buildPlaybackState(
                    stateCode = stateCode,
                    percent = req.percent,
                    errorMessage = errorMessage,
                )
                if (!serviceDestroyed.get()) {
                    runCatching {
                        mediaSession.setPlaybackState(playbackState)
                    }.let { }
                }
            }

            lastForegroundNotificationKey.getAndSet(null)?.let { fgKey ->
                bgLastNotificationKey = fgKey
            }

            if (req.foregroundAllowed &&
                foregroundStarted &&
                foregroundGeneration.get() == req.foregroundGen &&
                !serviceDestroyed.get()
            ) {
                val notificationKey = NotificationKey(
                    docId = req.docId,
                    isActive = req.engineState.isActive,
                    sentenceIndex = req.engineState.currentSentenceIndex,
                    percent = req.percent,
                    totalSentences = req.totalSentences,
                )
                if (notificationKey != bgLastNotificationKey) {
                    bgLastNotificationKey = notificationKey
                    val notification = buildNotification(
                        title = req.notifTitle,
                        currentSentence = req.currentSentenceText ?: "Ready to read (${req.percent}%)",
                        engineState = req.engineState,
                        percent = req.percent,
                        totalSentences = req.totalSentences,
                    )
                    if (foregroundStarted &&
                        foregroundGeneration.get() == req.foregroundGen &&
                        !serviceDestroyed.get()
                    ) {
                        runCatching {
                            notificationManager.notify(NOTIFICATION_ID, notification)
                        }.let { }
                        if (!foregroundStarted || serviceDestroyed.get()) {
                            runCatching {
                                notificationManager.cancel(NOTIFICATION_ID)
                            }.let { }
                        }
                    }
                }
            }
        }
    }

    private fun buildPlaybackState(
        stateCode: Int,
        percent: Int,
        errorMessage: String? = null,
    ): PlaybackState {
        val builder = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SKIP_TO_NEXT,
            )
            // 0..100 text-progress model with speed=0f so MediaSession never drifts in time.
            .setState(stateCode, percent.toLong(), 0.0f)
        if (stateCode == PlaybackState.STATE_ERROR && errorMessage != null) {
            builder.setErrorMessage(errorMessage)
        }
        return builder
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_REWIND_15S,
                    "-15s",
                    R.drawable.ic_replay_15,
                ).build(),
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_FORWARD_15S,
                    "+15s",
                    R.drawable.ic_forward_15,
                ).build(),
            )
            .build()
    }

    private fun ensureForegroundStarted() {
        if (foregroundStarted) return
        val engineState = engine.state.value
        val docState = DocumentRepository.state.value
        val doc = docState.activeDocument
        val percent = _playbackSnapshot.value.progressPercent
        val notifTitle = doc?.title?.ifBlank { "TTS Reader" } ?: "TTS Reader"
        val currentSentence = docState.segments.getOrNull(engineState.currentSentenceIndex)?.text
            ?: "Ready to read ($percent%)"
        val notification = buildNotification(
            title = notifTitle,
            currentSentence = currentSentence,
            engineState = engineState,
            percent = percent,
            totalSentences = docState.segments.size,
        )
        lastForegroundNotificationKey.set(
            NotificationKey(
                docId = doc?.id,
                isActive = engineState.isActive,
                sentenceIndex = engineState.currentSentenceIndex,
                percent = percent,
                totalSentences = docState.segments.size,
            ),
        )
        foregroundGeneration.incrementAndGet()
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        foregroundStarted = true
    }

    private fun buildNotification(
        title: String,
        currentSentence: String,
        engineState: PlaybackEngineState,
        percent: Int,
        totalSentences: Int,
    ): Notification {

        val openIntent = PendingIntent.getActivity(
            applicationContext,
            11,
            Intent(applicationContext, ReaderActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val rewindAction = Notification.Action.Builder(
            Icon.createWithResource(applicationContext, R.drawable.ic_replay_15),
            "-15s",
            servicePendingIntent(ACTION_REWIND_15S, 21),
        ).build()

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(applicationContext, R.drawable.ic_skip_previous),
            "Previous",
            servicePendingIntent(ACTION_PREV_SENTENCE, 22),
        ).build()

        val isActive = when (engineState.phase) {
            is PlaybackPhase.Buffering,
            PlaybackPhase.Playing,
            -> true
            PlaybackPhase.Idle,
            is PlaybackPhase.Paused,
            is PlaybackPhase.Completed,
            is PlaybackPhase.Error,
            -> false
        }

        val playPauseAction = if (isActive) {
            Notification.Action.Builder(
                Icon.createWithResource(applicationContext, R.drawable.ic_pause),
                "Pause",
                servicePendingIntent(ACTION_PAUSE, 23),
            ).build()
        } else {
            Notification.Action.Builder(
                Icon.createWithResource(applicationContext, R.drawable.ic_play),
                "Play",
                servicePendingIntent(ACTION_PLAY, 24),
            ).build()
        }

        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(applicationContext, R.drawable.ic_skip_next),
            "Next",
            servicePendingIntent(ACTION_NEXT_SENTENCE, 25),
        ).build()

        val forwardAction = Notification.Action.Builder(
            Icon.createWithResource(applicationContext, R.drawable.ic_forward_15),
            "+15s",
            servicePendingIntent(ACTION_FORWARD_15S, 26),
        ).build()

        return Notification.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_article)
            .setContentTitle(title)
            .setContentText(currentSentence)
            .setSubText("$percent% • ${engineState.currentSentenceIndex + 1}/${totalSentences.coerceAtLeast(1)}")
            .setContentIntent(openIntent)
            .setOngoing(isActive)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(rewindAction)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .addAction(forwardAction)
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(1, 2, 3),
            )
            .build()
    }

    private fun servicePendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(applicationContext, ReaderPlaybackService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            applicationContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.playback_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.playback_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun requestAudioFocus(): Boolean {
        if (hasAudioFocus) return true
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
            .also { focusRequest = it }

        val granted = audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        return granted
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }.let { }
        }
        hasAudioFocus = false
    }

    companion object {
        private const val CHANNEL_ID = "tts_reader_playback"
        private const val NOTIFICATION_ID = 401
        private const val SCRUB_MAX_DURATION = 100L
        private const val SEEK_STEP_MS = 15_000L
        private const val SEEK_DEBOUNCE_MS = 500L
        private const val PROGRESS_PERSIST_INTERVAL_MS = 3_000L

        const val ACTION_SYNC_AND_PLAY = "io.github.chenye.ttsreader.action.SYNC_AND_PLAY"
        const val ACTION_TOGGLE_PLAY_PAUSE = "io.github.chenye.ttsreader.action.TOGGLE_PLAY_PAUSE"
        const val ACTION_PLAY = "io.github.chenye.ttsreader.action.PLAY"
        const val ACTION_PAUSE = "io.github.chenye.ttsreader.action.PAUSE"
        const val ACTION_STOP = "io.github.chenye.ttsreader.action.STOP"
        const val ACTION_PREV_SENTENCE = "io.github.chenye.ttsreader.action.PREV_SENTENCE"
        const val ACTION_NEXT_SENTENCE = "io.github.chenye.ttsreader.action.NEXT_SENTENCE"
        const val ACTION_REWIND_15S = "io.github.chenye.ttsreader.action.REWIND_15S"
        const val ACTION_FORWARD_15S = "io.github.chenye.ttsreader.action.FORWARD_15S"
        const val ACTION_JUMP_SENTENCE = "io.github.chenye.ttsreader.action.JUMP_SENTENCE"
        const val ACTION_SEEK_PERCENT = "io.github.chenye.ttsreader.action.SEEK_PERCENT"

        const val EXTRA_SENTENCE_INDEX = "extra_sentence_index"
        const val EXTRA_AUTO_PLAY = "extra_auto_play"
        const val EXTRA_PERCENT = "extra_percent"

        private val _playbackSnapshot = MutableStateFlow(PlaybackSnapshot())
        val playbackSnapshot: StateFlow<PlaybackSnapshot> = _playbackSnapshot.asStateFlow()

        private val _sessionToken = MutableStateFlow<MediaSession.Token?>(null)
        internal val sessionToken: StateFlow<MediaSession.Token?> = _sessionToken.asStateFlow()

        fun dispatchAction(context: Context, action: String, block: (Intent.() -> Unit)? = null) {
            val intent = Intent(context.applicationContext, ReaderPlaybackService::class.java).apply {
                this.action = action
                block?.invoke(this)
            }
            if (action == ACTION_SYNC_AND_PLAY || action == ACTION_PLAY || action == ACTION_JUMP_SENTENCE) {
                context.applicationContext.startForegroundService(intent)
            } else {
                context.applicationContext.startService(intent)
            }
        }
    }
}
