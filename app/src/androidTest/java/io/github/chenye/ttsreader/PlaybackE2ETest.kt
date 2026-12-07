package io.github.chenye.ttsreader

import android.Manifest
import android.app.UiAutomation
import android.content.Context
import android.content.Intent
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.chenye.ttsreader.model.DocumentRepository
import io.github.chenye.ttsreader.model.PersistedReaderSessionStore
import io.github.chenye.ttsreader.service.ReaderPlaybackService
import io.github.chenye.ttsreader.storage.ReaderPreferences
import io.github.chenye.ttsreader.storage.ReaderSettings
import io.github.chenye.ttsreader.tts.AudioTimestampSample
import io.github.chenye.ttsreader.tts.AudioTrackHandle
import io.github.chenye.ttsreader.tts.ChunkPostProcessor
import io.github.chenye.ttsreader.tts.PlaybackPhase
import io.github.chenye.ttsreader.tts.PlaybackPlatform
import io.github.chenye.ttsreader.tts.TtsBindingHandle
import io.github.chenye.ttsreader.tts.TtsStatusCodes
import io.github.chenye.ttsreader.tts.TtsUtteranceCallbacks
import io.github.chenye.ttsreader.tts.WavAudioUtils
import io.github.chenye.ttsreader.ui.ReaderActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class PlaybackE2ETest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    private lateinit var testApp: TestReaderApplication
    private lateinit var targetContext: Context
    private val activePlatforms = CopyOnWriteArrayList<E2EFakePlaybackPlatform>()

    @Before
    fun resetAppState() {
        testApp = ApplicationProvider.getApplicationContext()
        targetContext = testApp
        InstrumentationRegistry.getInstrumentation()
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .grantRuntimePermission(targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        stopPlaybackServiceAndAwaitCleanup()
        testApp.testPlatformFactory = null
        DocumentRepository.resetForTests()
        File(targetContext.filesDir, PersistedReaderSessionStore.FILE_NAME).delete()
        File(targetContext.filesDir, PersistedReaderSessionStore.TMP_FILE_NAME).delete()
        ReaderPreferences.getInstance(targetContext).apply {
            setAutoPlayOnCapture(true)
            setSpeechRate(ReaderSettings.DEFAULT_SPEECH_RATE)
            setPitch(ReaderSettings.DEFAULT_PITCH)
            setBreathGroupChunkingEnabled(true)
            setTargetChunkChars(ReaderSettings.DEFAULT_TARGET_CHUNK_CHARS)
        }
    }

    @After
    fun tearDown() {
        stopPlaybackServiceAndAwaitCleanup()
        testApp.testPlatformFactory = null
        activePlatforms.forEach { it.cleanup() }
        activePlatforms.clear()
        DocumentRepository.resetForTests()
        ReaderPreferences.getInstance(targetContext).setSpeechRate(ReaderSettings.DEFAULT_SPEECH_RATE)
    }

    @Test
    fun actionSendWithLeadingBlankChunkMidPlaybackStallPauseResumeAndCompletedResetsCleanly(): Unit = runBlocking {
        val controllerReadyGate = CompletableDeferred<Unit>()
        val chunk3HoldGate = CompletableDeferred<Unit>()
        val chunk3SynthStarted = CompletableDeferred<Unit>()
        val chunk4WriteStarted = CompletableDeferred<Unit>()
        val chunk4WriteGate = CompletableDeferred<Unit>()
        val synthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val platform = E2EFakePlaybackPlatform(
            appContext = targetContext,
            sliceSleepMs = 20L,
            onWriteSlice = { dataSize, writtenBytes ->
                // Chunk 4 is synthesized at 6,000ms (288,000 bytes) so it is uniquely identifiable
                // above Chunk 2's 4,000ms (192,000 bytes) without racy lookahead tag sharing.
                if (dataSize >= 240_000 && writtenBytes >= 3_840) {
                    chunk4WriteStarted.complete(Unit)
                    runBlocking { chunk4WriteGate.await() }
                }
            },
            onSynthesize = { req ->
                when {
                    req.text.contains("First") -> {
                        synthScope.launch {
                            controllerReadyGate.await()
                            emitWordMarkedAudio(req, durationMs = 1_200)
                        }
                    }
                    req.text.contains("Second") -> emitWordMarkedAudio(req, durationMs = 4_000)
                    req.text.contains("Third") -> {
                        chunk3SynthStarted.complete(Unit)
                        synthScope.launch {
                            chunk3HoldGate.await()
                            emitWordMarkedAudio(req, durationMs = 1_200)
                        }
                    }
                    req.text.contains("Fourth") -> emitWordMarkedAudio(req, durationMs = 6_000)
                    else -> emitWordMarkedAudio(req, durationMs = 1_200)
                }
            },
        ).also { activePlatforms += it }
        testApp.testPlatformFactory = { platform }

        val sharedText = buildString {
            append("---\n\n")
            append("First paragraph introduces calm mobile reading without initial stalls.\n\n")
            append("Second paragraph builds healthy lookahead buffer ahead of playback.\n\n")
            append("Third paragraph triggers a controlled mid playback stall for verification.\n\n")
            append("Fourth paragraph finishes cleanly after pause and resume controls.")
        }

        val sendIntent = Intent(targetContext, ReaderActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, sharedText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val scenario = ActivityScenario.launch<ReaderActivity>(sendIntent)
        var controller: MediaController? = null
        val observedStates = CopyOnWriteArrayList<PlaybackState>()
        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (state != null) {
                    observedStates += state
                }
            }
        }

        try {
            val token = awaitSessionToken()
            controller = MediaController(targetContext, token)
            controller.registerCallback(callback, Handler(Looper.getMainLooper()))
            controllerReadyGate.complete(Unit)

            // (i) Blank leading "---" chunk advances cleanly to Playing and updates BottomPlayerBar
            awaitCondition(10_000L, "MediaSession STATE_PLAYING on initial invoke") {
                observedStates.any { it.state == PlaybackState.STATE_PLAYING } ||
                    controller.playbackState?.state == PlaybackState.STATE_PLAYING
            }
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodes(hasText("Sentence ", substring = true) and hasText("%", substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitUntil(10_000L) {
                val nodes = composeRule.onAllNodes(hasText("s buffered", substring = true))
                    .fetchSemanticsNodes()
                nodes.any { node ->
                    val txt = node.config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                        .joinToString("") { it.text }
                    val sec = txt.substringBefore("s buffered").toIntOrNull() ?: 0
                    sec >= 1
                }
            }

            // (ii) Controlled MidPlaybackStall drives STATE_BUFFERING + UI Buffering state, then recovers to STATE_PLAYING
            chunk3SynthStarted.await()
            awaitCondition(10_000L, "MediaSession STATE_BUFFERING during MidPlaybackStall") {
                controller.playbackState?.state == PlaybackState.STATE_BUFFERING &&
                    ReaderPlaybackService.playbackSnapshot.value.phase is PlaybackPhase.Buffering
            }
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodes(
                    hasContentDescription("Pause") and hasStateDescription("Buffering"),
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(
                hasContentDescription("Pause") and hasStateDescription("Buffering"),
            ).assertIsDisplayed()
            composeRule.onNode(
                hasText("0s buffered") and hasStateDescription("Buffering"),
            ).assertIsDisplayed()

            chunk3HoldGate.complete(Unit)
            awaitCondition(10_000L, "Recovery to STATE_PLAYING after MidPlaybackStall") {
                controller.playbackState?.state == PlaybackState.STATE_PLAYING &&
                    ReaderPlaybackService.playbackSnapshot.value.phase == PlaybackPhase.Playing
            }

            // (iv) Pause -> Resume -> Completed resets cleanly
            withTimeout(10_000L) { chunk4WriteStarted.await() }
            val pauseBaseIdx = observedStates.size
            composeRule.onNodeWithContentDescription("Pause").performClick()

            awaitCondition(10_000L, "MediaSession STATE_PAUSED after Pause click") {
                controller.playbackState?.state == PlaybackState.STATE_PAUSED &&
                    ReaderPlaybackService.playbackSnapshot.value.phase is PlaybackPhase.Paused &&
                    observedStates.drop(pauseBaseIdx).any { it.state == PlaybackState.STATE_PAUSED }
            }
            composeRule.onNodeWithContentDescription("Play").assertIsDisplayed()

            val resumeBaseIdx = observedStates.size
            composeRule.onNodeWithContentDescription("Play").performClick()
            chunk4WriteGate.complete(Unit)

            awaitCondition(10_000L, "MediaSession STATE_PLAYING after Resume click") {
                observedStates.drop(resumeBaseIdx).any { it.state == PlaybackState.STATE_PLAYING } ||
                    ReaderPlaybackService.playbackSnapshot.value.phase is PlaybackPhase.Completed
            }

            awaitCondition(15_000L, "PlaybackPhase.Completed reset") {
                ReaderPlaybackService.playbackSnapshot.value.phase is PlaybackPhase.Completed &&
                    controller.playbackState?.state == PlaybackState.STATE_PAUSED &&
                    controller.playbackState?.position == 0L
            }

            val completedSnap = ReaderPlaybackService.playbackSnapshot.value
            assertEquals(0, completedSnap.currentSentenceIndex)
            assertEquals(0, completedSnap.progressPercent)
            assertFalse(completedSnap.isBuffering)

            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodes(hasText("Sentence 1 of ", substring = true) and hasText("0%", substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("0s buffered").assertIsDisplayed()
            composeRule.onNodeWithContentDescription("Play").assertIsDisplayed()
        } finally {
            controllerReadyGate.complete(Unit)
            chunk3HoldGate.complete(Unit)
            chunk4WriteGate.complete(Unit)
            controller?.unregisterCallback(callback)
            synthScope.cancel()
            stopPlaybackServiceAndAwaitCleanup()
            scenario.close()
        }
    }

    @Test
    fun multiChunkPlaybackAt150xAdvancesMediaSessionPositionMonotonically(): Unit = runBlocking {
        ReaderPreferences.getInstance(targetContext).setSpeechRate(1.50f)
        val controllerReadyGate = CompletableDeferred<Unit>()
        val synthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val platform = E2EFakePlaybackPlatform(
            appContext = targetContext,
            sliceSleepMs = 15L,
            onSynthesize = { req ->
                if (req.text.contains("First")) {
                    synthScope.launch {
                        controllerReadyGate.await()
                        emitWordMarkedAudio(req, durationMs = 900)
                    }
                } else {
                    emitWordMarkedAudio(req, durationMs = 900)
                }
            },
        ).also { activePlatforms += it }
        testApp.testPlatformFactory = { platform }

        val sharedText = buildString {
            append("---\n\n")
            append("First paragraph sentence provides enough characters for clear monotonic progress tracking.\n\n")
            append("Second paragraph sentence continues seamlessly at one point five times speed.\n\n")
            append("Third paragraph sentence keeps advancing the media session scrub position.\n\n")
            append("Fourth paragraph sentence completes the fast playback run without backward dips.")
        }

        val sendIntent = Intent(targetContext, ReaderActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, sharedText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val scenario = ActivityScenario.launch<ReaderActivity>(sendIntent)
        var controller: MediaController? = null
        val activePositions = CopyOnWriteArrayList<Long>()

        val callback = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                if (state?.state == PlaybackState.STATE_PLAYING) {
                    activePositions += state.position
                }
            }
        }

        try {
            val token = awaitSessionToken()
            controller = MediaController(targetContext, token)
            controller.registerCallback(callback, Handler(Looper.getMainLooper()))
            controllerReadyGate.complete(Unit)

            awaitCondition(20_000L, "1.50x multi-chunk playback completion") {
                ReaderPlaybackService.playbackSnapshot.value.phase is PlaybackPhase.Completed
            }

            val positions = activePositions.toList()
            assertTrue("Expected >= 4 active MediaSession position updates, got $positions", positions.size >= 4)
            var maxSeen = 0L
            for ((idx, pos) in positions.withIndex()) {
                assertTrue(
                    "MediaSession PlaybackState.position dipped backward at index $idx: $pos < $maxSeen in $positions",
                    pos >= maxSeen,
                )
                maxSeen = pos
            }
            assertTrue("Expected MediaSession position to advance >= 60 before completion, got $positions", maxSeen >= 60L)
        } finally {
            controllerReadyGate.complete(Unit)
            controller?.unregisterCallback(callback)
            synthScope.cancel()
            stopPlaybackServiceAndAwaitCleanup()
            scenario.close()
        }
    }

    private suspend fun awaitSessionToken(): MediaSession.Token {
        composeRule.waitUntil(10_000L) {
            ReaderPlaybackService.sessionToken.value != null
        }
        return ReaderPlaybackService.sessionToken.value ?: error(
            "Timed out waiting for ReaderPlaybackService.sessionToken! " +
                "docId=${DocumentRepository.state.value.activeDocument?.id} " +
                "segs=${DocumentRepository.state.value.segments.size} " +
                "autoPlayToken=${DocumentRepository.state.value.pendingAutoPlayToken} " +
                "autoPlayPref=${ReaderPreferences.getInstance(targetContext).settings.value.autoPlayOnCapture} " +
                "snap=${ReaderPlaybackService.playbackSnapshot.value}",
        )
    }

    private suspend fun awaitCondition(
        timeoutMs: Long,
        description: String,
        predicate: () -> Boolean,
    ) {
        val ok = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            while (!predicate()) {
                delay(25L)
            }
            true
        } ?: false
        assertTrue(
            "Condition timed out after ${timeoutMs}ms: $description (snap=${ReaderPlaybackService.playbackSnapshot.value})",
            ok && predicate(),
        )
    }

    private fun stopPlaybackServiceAndAwaitCleanup() {
        runCatching {
            targetContext.stopService(Intent(targetContext, ReaderPlaybackService::class.java))
        }.let { }
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        while (ReaderPlaybackService.sessionToken.value != null && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(25L)
        }
    }

    private data class FakeSynthRequest(
        val text: String,
        val utteranceId: String,
        val listener: TtsUtteranceCallbacks,
    )

    private class E2EFakeAudioTrackHandle(
        private val sliceSleepMs: Long,
        private val onWriteSlice: (dataSize: Int, writtenBytes: Int) -> Unit,
    ) : AudioTrackHandle {
        @Volatile
        override var isInitialized: Boolean = true

        @Volatile
        override var isPlaying: Boolean = false

        private val writtenBytes = AtomicInteger(0)
        private val headFrames = AtomicLong(0L)

        override fun play(): Boolean {
            isPlaying = true
            return true
        }

        override fun pause() {
            isPlaying = false
        }

        override fun flush() {
            writtenBytes.set(0)
            headFrames.set(0L)
        }

        override fun stop() {
            isPlaying = false
        }

        override fun release() {
            isPlaying = false
            isInitialized = false
        }

        override fun writeBlocking(data: ByteArray, offset: Int, length: Int): Int {
            val total = writtenBytes.addAndGet(length)
            headFrames.set((total / 2).toLong())
            onWriteSlice(data.size, total)
            if (sliceSleepMs > 0L) {
                SystemClock.sleep(sliceSleepMs)
            }
            return length
        }

        override fun readPlaybackHeadUnsigned(fallback: Long): Long = headFrames.get()

        override fun readRoutedDeviceType(): Int = 0

        override fun readTimestamp(out: AudioTimestampSample): Boolean = false
    }

    private class E2EFakePlaybackPlatform(
        appContext: Context,
        private val sliceSleepMs: Long,
        private val onWriteSlice: (dataSize: Int, writtenBytes: Int) -> Unit = { _, _ -> },
        private val onSynthesize: (FakeSynthRequest) -> Unit,
    ) : PlaybackPlatform {
        override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
        override val synthPollTimeoutMs: Long = 10_000L
        override val lookaheadRetryDelayMs: Long = 50L

        private val tempDir = File(appContext.cacheDir, "e2e_tts_${System.nanoTime()}").apply { mkdirs() }

        override fun logDebug(tag: String, message: String) = Unit

        override fun createTempWavFile(prefix: String): File? {
            return File.createTempFile(prefix, ".wav", tempDir)
        }

        override suspend fun createAndInitTts(
            enginePackage: String?,
            listener: TtsUtteranceCallbacks,
        ): TtsBindingHandle {
            return object : TtsBindingHandle {
                override fun stop(): Boolean = true
                override fun shutdown() = Unit
                override fun synthesizeToFile(
                    text: String,
                    outFile: File,
                    utteranceId: String,
                    voiceName: String?,
                    enginePackage: String?,
                    speechRate: Float,
                    pitch: Float,
                ): Int {
                    onSynthesize(
                        FakeSynthRequest(
                            text = text,
                            utteranceId = utteranceId,
                            listener = listener,
                        ),
                    )
                    return TtsStatusCodes.SUCCESS
                }
            }
        }

        override fun createAudioTrack(
            sampleRateHz: Int,
            audioEncoding: Int,
            channelCount: Int,
        ): AudioTrackHandle {
            return E2EFakeAudioTrackHandle(
                sliceSleepMs = sliceSleepMs,
                onWriteSlice = onWriteSlice,
            )
        }

        fun cleanup() {
            tempDir.deleteRecursively()
        }
    }

    private fun emitWordMarkedAudio(
        req: FakeSynthRequest,
        sampleRateHz: Int = 24_000,
        durationMs: Int = 1_200,
    ) {
        val totalFrames = (sampleRateHz * durationMs) / 1000
        val shorts = ShortArray(totalFrames) { i ->
            (8_000.0 * sin(2.0 * Math.PI * 440.0 * i / sampleRateHz)).toInt().toShort()
        }
        val pcm = ChunkPostProcessor.shortsToBytesLe(shorts)

        req.listener.onBeginSynthesis(
            req.utteranceId,
            sampleRateHz,
            WavAudioUtils.ENCODING_PCM_16BIT,
            1,
        )

        val words = Regex("""\S+""").findAll(req.text).toList()
        val count = words.size.coerceAtLeast(1)
        for ((idx, match) in words.withIndex()) {
            val frame = ((idx.toDouble() / count.toDouble()) * totalFrames * 0.85).toInt()
            req.listener.onRangeStart(
                req.utteranceId,
                match.range.first,
                match.range.last + 1,
                frame,
            )
        }
        req.listener.onAudioAvailable(req.utteranceId, pcm)
        req.listener.onDone(req.utteranceId)
    }
}
