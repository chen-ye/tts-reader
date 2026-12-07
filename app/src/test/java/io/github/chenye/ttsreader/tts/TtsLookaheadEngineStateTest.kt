package io.github.chenye.ttsreader.tts

import io.github.chenye.ttsreader.model.SentenceSegment
import io.github.chenye.ttsreader.model.TextProgressMapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.math.sin

class TtsLookaheadEngineStateTest {

    private class FakeAudioTrackHandle(
        private val onWriteSlice: ((totalWrittenBytes: Int) -> Unit)? = null,
        private val onReadPlaybackHead: ((writtenBytes: Int) -> Long)? = null,
    ) : AudioTrackHandle {
        @Volatile
        override var isInitialized: Boolean = true

        @Volatile
        override var isPlaying: Boolean = false

        val writtenBytes = AtomicInteger(0)
        private var bytesPerFrame = 2

        override fun play(): Boolean {
            isPlaying = true
            return true
        }

        override fun pause() {
            isPlaying = false
        }

        override fun flush() {
            // Reset head on flush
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
            onWriteSlice?.invoke(total)
            return length
        }

        override fun readPlaybackHeadUnsigned(fallback: Long): Long {
            val written = writtenBytes.get()
            return onReadPlaybackHead?.invoke(written) ?: (written / bytesPerFrame).toLong()
        }

        override fun readRoutedDeviceType(): Int = 0

        override fun readTimestamp(out: AudioTimestampSample): Boolean = false
    }

    private data class SynthRequest(
        val text: String,
        val outFile: File,
        val utteranceId: String,
        val engineId: Int,
        val listener: TtsUtteranceCallbacks,
    )

    private class FakeTtsHandle(
        val id: Int,
        private val listener: TtsUtteranceCallbacks,
        private val onShutdown: () -> Unit = {},
        private val onSynth: (SynthRequest) -> Int,
    ) : TtsBindingHandle {
        val stopCalls = AtomicInteger(0)
        val shutdownCalls = AtomicInteger(0)

        override fun stop(): Boolean {
            stopCalls.incrementAndGet()
            return true
        }

        override fun shutdown() {
            shutdownCalls.incrementAndGet()
            onShutdown()
        }

        override fun synthesizeToFile(
            text: String,
            outFile: File,
            utteranceId: String,
            voiceName: String?,
            enginePackage: String?,
            speechRate: Float,
            pitch: Float,
        ): Int {
            return onSynth(SynthRequest(text, outFile, utteranceId, id, listener))
        }
    }

    private class FakePlaybackPlatform(
        override val synthPollTimeoutMs: Long = 5_000L,
        override val lookaheadRetryDelayMs: Long = 250L,
        override val mainDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        private val onCreateTts: suspend (enginePackage: String?, id: Int) -> Unit = { _, _ -> },
        private val onShutdownTts: (id: Int) -> Unit = {},
        private val onWriteTrackSlice: ((totalWrittenBytes: Int) -> Unit)? = null,
        private val onReadPlaybackHead: ((writtenBytes: Int) -> Long)? = null,
        private val onSynth: (SynthRequest) -> Int,
    ) : PlaybackPlatform {
        override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        val tempDir: File = Files.createTempDirectory("tts_engine_test_").toFile()
        val createdHandles = CopyOnWriteArrayList<FakeTtsHandle>()
        val createdTracks = CopyOnWriteArrayList<FakeAudioTrackHandle>()
        private val nextHandleId = AtomicInteger(0)

        override fun logDebug(tag: String, message: String) = Unit

        override fun createTempWavFile(prefix: String): File? {
            return File.createTempFile(prefix, ".wav", tempDir)
        }

        override suspend fun createAndInitTts(
            enginePackage: String?,
            listener: TtsUtteranceCallbacks,
        ): TtsBindingHandle? {
            val id = nextHandleId.incrementAndGet()
            onCreateTts(enginePackage, id)
            val handle = FakeTtsHandle(id, listener, { onShutdownTts(id) }, onSynth)
            createdHandles += handle
            return handle
        }

        override fun createAudioTrack(
            sampleRateHz: Int,
            audioEncoding: Int,
            channelCount: Int,
        ): AudioTrackHandle {
            return FakeAudioTrackHandle(onWriteTrackSlice, onReadPlaybackHead).also { createdTracks += it }
        }

        fun cleanup() {
            tempDir.deleteRecursively()
        }
    }

    private fun buildAudiblePcm16(sampleRateHz: Int = 24_000, durationMs: Int = 120): ByteArray {
        val frames = (sampleRateHz * durationMs) / 1000
        val shorts = ShortArray(frames) { i ->
            (8_000.0 * sin(2.0 * Math.PI * 440.0 * i / sampleRateHz)).toInt().toShort()
        }
        return ChunkPostProcessor.shortsToBytesLe(shorts)
    }

    private fun emitStreamedAudio(req: SynthRequest, pcm: ByteArray, sampleRateHz: Int = 24_000) {
        req.listener.onBeginSynthesis(req.utteranceId, sampleRateHz, WavAudioUtils.ENCODING_PCM_16BIT, 1)
        req.listener.onAudioAvailable(req.utteranceId, pcm)
        req.listener.onDone(req.utteranceId)
    }

    private suspend fun awaitTerminalOrCondition(
        engine: TtsLookaheadEngine,
        timeoutMs: Long = 10_000L,
        predicate: (PlaybackEngineState) -> Boolean,
    ): PlaybackEngineState {
        return withTimeoutOrNull(timeoutMs) {
            engine.state.first { predicate(it) }
        } ?: engine.state.value
    }

    @Test
    fun blankChunkZeroAdvancesToAudibleChunkOneWithoutLeakingBuffering() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val platform = FakePlaybackPlatform(
            onSynth = { req ->
                emitStreamedAudio(req, audiblePcm)
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { observedPhases += it.phase }
        }
        try {
            val segments = listOf(
                SentenceSegment(0, 0, "...", false, 0, 3), // normalizes blank!
                SentenceSegment(1, 1, "Hello audible world.", false, 4, 24),
            )
            engine.setDocument(segments, startIndex = 0)
            engine.playOrResume()

            // Synchronously enters Buffering(Initial) before IO finishes
            assertTrue(observedPhases.any { it == PlaybackPhase.Buffering(BufferingReason.Initial) })

            val finalState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${finalState.phase}", finalState.phase is PlaybackPhase.Completed)
            assertFalse(finalState.isBuffering)
            assertFalse(finalState.isPlaying)
            assertTrue("Should transition through Playing for chunk 1: $observedPhases", PlaybackPhase.Playing in observedPhases)
            assertTrue("AudioTrack must receive chunk 1 bytes", platform.createdTracks.sumOf { it.writtenBytes.get() } > 0)
        } finally {
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun silentTrimmedChunkZeroAndAllBlankDocumentCompleteCleanlyWithoutStuckBuffering() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val zeroPcm = ByteArray(24_000 * 2 / 5) // 200ms of pure digital silence -> trimmed to 0 bytes!
        val platform = FakePlaybackPlatform(
            onSynth = { req ->
                if (req.text.contains("Silence")) {
                    emitStreamedAudio(req, zeroPcm)
                } else {
                    emitStreamedAudio(req, audiblePcm)
                }
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { observedPhases += it.phase }
        }
        try {
            // 1. Silent-trimmed chunk 0 + audible chunk 1
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Silence.", false, 0, 8),
                    SentenceSegment(1, 1, "Real spoken sentence.", false, 9, 30),
                ),
            )
            engine.playOrResume()
            val afterMixed = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue(afterMixed.phase is PlaybackPhase.Completed)
            assertTrue(PlaybackPhase.Playing in observedPhases)

            // 2. All-blank document -> Buffering(Initial) -> Completed (never Error, never stuck in Buffering)
            observedPhases.clear()
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "...", false, 0, 3),
                    SentenceSegment(1, 1, "   ", false, 4, 7),
                ),
            )
            engine.playOrResume()
            assertTrue(
                "Expected Buffering(Initial) to be observed, got $observedPhases",
                PlaybackPhase.Buffering(BufferingReason.Initial) in observedPhases,
            )
            val afterAllBlank = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${afterAllBlank.phase}", afterAllBlank.phase is PlaybackPhase.Completed)
            assertFalse(afterAllBlank.isBuffering)
            assertFalse(observedPhases.any { it is PlaybackPhase.Error })

            // 3. All-silent-trimmed document -> Completed without flashing Playing or sticking in Buffering
            observedPhases.clear()
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Silence only.", false, 0, 13),
                ),
            )
            engine.playOrResume()
            val afterAllSilent = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${afterAllSilent.phase}", afterAllSilent.phase is PlaybackPhase.Completed)
            assertFalse(afterAllSilent.isBuffering)
            assertFalse(PlaybackPhase.Playing in observedPhases)
        } finally {
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun midPlaybackStallTransitionsPlayingToMidPlaybackStallAndBackToPlaying() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val chunk1Started = CompletableDeferred<SynthRequest>()
        val stallObserved = CompletableDeferred<Unit>()
        val platform = FakePlaybackPlatform(
            onSynth = { req ->
                if (req.text.contains("First")) {
                    emitStreamedAudio(req, audiblePcm)
                } else {
                    chunk1Started.complete(req)
                    // Hold chunk 1 until caller observes MidPlaybackStall!
                }
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { state ->
                observedPhases += state.phase
                if (state.phase == PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall)) {
                    stallObserved.complete(Unit)
                }
            }
        }
        try {
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "First sentence.", false, 0, 15),
                    SentenceSegment(1, 1, "Second stalled sentence.", false, 16, 40),
                ),
            )
            engine.playOrResume()

            val req1 = chunk1Started.await()
            // Wait until playback finishes chunk 0 and enters Buffering(MidPlaybackStall) waiting on chunk 1
            stallObserved.await()
            assertEquals(PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall), engine.state.value.phase)

            // Release chunk 1 -> must recover Playing -> Completed
            emitStreamedAudio(req1, audiblePcm)

            val done = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue(done.phase is PlaybackPhase.Completed)

            val idxFirstPlaying = observedPhases.indexOf(PlaybackPhase.Playing)
            val idxStall = observedPhases.indexOf(PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall))
            val idxSecondPlaying = observedPhases.lastIndexOf(PlaybackPhase.Playing)
            assertTrue("Expected Playing -> MidPlaybackStall -> Playing, got $observedPhases", idxFirstPlaying >= 0)
            assertTrue("Expected MidPlaybackStall after Playing, got $observedPhases", idxStall > idxFirstPlaying)
            assertTrue("Expected Playing after MidPlaybackStall, got $observedPhases", idxSecondPlaying > idxStall)
        } finally {
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun nanoBlockFilterDroppingBlockZeroDuringInitialBufferingPreservesAutoplay() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val initGate = CompletableDeferred<Unit>()
        val initEntered = CompletableDeferred<Unit>()
        val synthesizedTexts = CopyOnWriteArrayList<String>()

        val platform = FakePlaybackPlatform(
            onCreateTts = { _, _ ->
                initEntered.complete(Unit)
                initGate.await()
            },
            onSynth = { req ->
                synthesizedTexts += req.text
                emitStreamedAudio(req, audiblePcm)
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { observedPhases += it.phase }
        }
        try {
            val initialSegments = listOf(
                SentenceSegment(0, 0, "Cookie banner.", false, 0, 14),
                SentenceSegment(1, 1, "Surviving main article.", false, 15, 38),
            )
            engine.setDocument(initialSegments, startIndex = 0)
            engine.playOrResume()

            // Synchronously enters Buffering(Initial) and remains in active Buffering while TTS init is suspended
            assertTrue(
                "Expected Buffering(Initial) to be observed synchronously, got $observedPhases",
                PlaybackPhase.Buffering(BufferingReason.Initial) in observedPhases,
            )
            assertTrue(
                "Expected active Buffering phase while TTS init is suspended, got ${engine.state.value.phase}",
                engine.state.value.phase is PlaybackPhase.Buffering,
            )
            assertTrue(engine.state.value.isActive)
            initEntered.await()

            // NanoBlockFilter drops block 0 while playFromChunk is in Buffering(Initial)/ColdChunk
            val filteredSegments = listOf(
                SentenceSegment(0, 1, "Surviving main article.", false, 0, 23),
            )
            engine.updateDocumentSegmentsPreservingPlayback(filteredSegments)
            assertTrue("Autoplay must remain active after block 0 dropped", engine.state.value.isActive)

            initGate.complete(Unit)
            val finalState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${finalState.phase}", finalState.phase is PlaybackPhase.Completed)
            assertTrue(synthesizedTexts.any { it.contains("Surviving main article") })
        } finally {
            initGate.complete(Unit)
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun pauseAndStopFenceStalePlaybackJobFinallyFromOverwritingInactivePhase() = runBlocking {
        val initGate = CompletableDeferred<Unit>()
        val initEntered = CompletableDeferred<Unit>()
        val initFinished = CompletableDeferred<Unit>()
        val platform = FakePlaybackPlatform(
            onCreateTts = { _, _ ->
                initEntered.complete(Unit)
                initGate.await()
                initFinished.complete(Unit)
            },
            onSynth = { TtsStatusCodes.SUCCESS },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { observedPhases += it.phase }
        }
        try {
            engine.setDocument(listOf(SentenceSegment(0, 0, "Sentence one.", false, 0, 13)))
            engine.playOrResume()
            initEntered.await()

            // Pause while suspended in TTS init -> must stay Paused, never Error!
            engine.pause()
            initGate.complete(Unit)
            initFinished.await()
            kotlinx.coroutines.delay(50)
            assertTrue(engine.state.value.phase is PlaybackPhase.Paused)
            assertFalse(observedPhases.any { it is PlaybackPhase.Error })

            // Stop -> stays Idle
            engine.stop()
            assertEquals(PlaybackPhase.Idle, engine.state.value.phase)
            assertFalse(observedPhases.any { it is PlaybackPhase.Error })
        } finally {
            initGate.complete(Unit)
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun coldFirstUtteranceDefersLookaheadUntilBeginAndWarmSeekStartsImmediately() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val chunk0Submitted = CompletableDeferred<SynthRequest>()
        val chunk1SubmittedDuringCold = CompletableDeferred<SynthRequest>()
        val warmSeekChunkSubmitted = CompletableDeferred<SynthRequest>()
        val warmLookaheadSubmitted = CompletableDeferred<SynthRequest>()
        val chunk0BeginSent = AtomicInteger(0)
        val lookaheadBeforeBegin = AtomicInteger(0)

        val platform = FakePlaybackPlatform(
            onSynth = { req ->
                when {
                    req.text.contains("Chunk zero") -> chunk0Submitted.complete(req)
                    req.text.contains("Chunk one") -> {
                        if (chunk0BeginSent.get() == 0) {
                            lookaheadBeforeBegin.incrementAndGet()
                        }
                        chunk1SubmittedDuringCold.complete(req)
                    }
                    req.text.contains("Chunk two") -> warmSeekChunkSubmitted.complete(req)
                    req.text.contains("Chunk three") -> warmLookaheadSubmitted.complete(req)
                }
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        try {
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Chunk zero.", false, 0, 11),
                    SentenceSegment(1, 1, "Chunk one.", false, 12, 22),
                    SentenceSegment(2, 2, "Chunk two.", false, 23, 33),
                    SentenceSegment(3, 3, "Chunk three.", false, 34, 46),
                ),
            )
            engine.playOrResume()

            // Wait for Chunk 0 submission; lookahead MUST NOT have submitted Chunk 1 yet!
            val req0 = chunk0Submitted.await()
            kotlinx.coroutines.delay(80)
            assertEquals("Lookahead must wait for Chunk 0 Begin on cold bind", 0, lookaheadBeforeBegin.get())
            assertFalse(chunk1SubmittedDuringCold.isCompleted)

            // Deliver SynthEvent.Begin for Chunk 0 -> lookahead now starts Chunk 1!
            chunk0BeginSent.set(1)
            req0.listener.onBeginSynthesis(req0.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
            val req1 = chunk1SubmittedDuringCold.await()
            assertEquals(0, lookaheadBeforeBegin.get())

            // Finish Chunk 0 and keep Chunk 1 in-flight (Begin+Audio without Done) so lookahead
            // cannot pre-submit Chunk 2 before jumpToSentence(2) runs.
            req0.listener.onAudioAvailable(req0.utteranceId, audiblePcm)
            req0.listener.onDone(req0.utteranceId)
            req1.listener.onBeginSynthesis(req1.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
            req1.listener.onAudioAvailable(req1.utteranceId, audiblePcm)

            // Now TTS is warm (Bound). Jump to Chunk 2 (before emitting Begin for Chunk 2):
            // Warm seek must start lookahead for Chunk 3 immediately without waiting for Chunk 2 Begin!
            engine.jumpToSentence(2, autoPlay = true)
            val req2 = warmSeekChunkSubmitted.await()
            val req3 = warmLookaheadSubmitted.await()

            emitStreamedAudio(req2, audiblePcm)
            emitStreamedAudio(req3, audiblePcm)
            val done = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue(done.phase is PlaybackPhase.Completed)
        } finally {
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun synthTimeoutInvalidatesBoundTtsToUnboundAndNextPlayBindsFreshInstance() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val platform = FakePlaybackPlatform(
            synthPollTimeoutMs = 80L,
            onSynth = { req ->
                if (req.engineId == 1) {
                    // Engine 1 hangs (never emits Begin/Done) -> triggers poll timeout!
                    TtsStatusCodes.SUCCESS
                } else {
                    // Fresh Engine 2 succeeds normally
                    emitStreamedAudio(req, audiblePcm)
                    TtsStatusCodes.SUCCESS
                }
            },
        )
        val engine = TtsLookaheadEngine(platform)
        try {
            engine.setDocument(listOf(SentenceSegment(0, 0, "Hello timeout.", false, 0, 14)))
            engine.playOrResume()

            val errState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Error }
            assertTrue("Expected Error after timeout, got ${errState.phase}", errState.phase is PlaybackPhase.Error)
            assertEquals("TTS synthesis timed out", errState.statusError)

            // Bound TTS #1 must have been invalidated -> Unbound and shut down
            assertTrue(engine.ttsBindStateForTests() is TtsBindState.Unbound)
            assertEquals(1, platform.createdHandles.size)
            assertEquals(1, platform.createdHandles[0].shutdownCalls.get())

            // Next Play binds fresh Engine #2 and completes!
            engine.playOrResume()
            val doneState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed on retry, got ${doneState.phase}", doneState.phase is PlaybackPhase.Completed)
            assertEquals(2, platform.createdHandles.size)
            assertTrue(engine.ttsBindStateForTests() is TtsBindState.Bound)
        } finally {
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun deadBinderSynthesizeErrorInvalidatesBoundTtsAndRecoversOnNextPlay() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val platform = FakePlaybackPlatform(
            onSynth = { req ->
                if (req.engineId == 1) {
                    TtsStatusCodes.ERROR
                } else {
                    emitStreamedAudio(req, audiblePcm)
                    TtsStatusCodes.SUCCESS
                }
            },
        )
        val engine = TtsLookaheadEngine(platform)
        try {
            engine.setDocument(listOf(SentenceSegment(0, 0, "Dead binder test.", false, 0, 17)))
            engine.playOrResume()

            val errState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Error }
            assertEquals(PlaybackPhase.Error("TTS synthesis failed (code=-1)"), errState.phase)
            assertTrue(engine.ttsBindStateForTests() is TtsBindState.Unbound)
            assertEquals(1, platform.createdHandles[0].shutdownCalls.get())

            engine.playOrResume()
            val done = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue(done.phase is PlaybackPhase.Completed)
            assertEquals(2, platform.createdHandles.size)
        } finally {
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun coldFallbackMidPlaybackStallTransitionsPlayingToMidPlaybackStallAndBackToPlaying() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val chunk0Submitted = CompletableDeferred<SynthRequest>()
        val lookaheadChunk1Submitted = CompletableDeferred<SynthRequest>()
        val secondAttemptGate = CompletableDeferred<Unit>()
        val playingObserved = CompletableDeferred<Unit>()
        val stallObserved = CompletableDeferred<Unit>()
        val chunk1Attempts = AtomicInteger(0)
        val fallbackSynthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val platform = FakePlaybackPlatform(
            lookaheadRetryDelayMs = 5_000L,
            onSynth = { req ->
                if (req.text.contains("Chunk zero")) {
                    chunk0Submitted.complete(req)
                    TtsStatusCodes.SUCCESS
                } else {
                    val attempt = chunk1Attempts.incrementAndGet()
                    if (attempt == 1) {
                        // First attempt (lookahead) fails before Chunk 0 finishes so Chunk 1 falls back
                        // directly to streamAndBufferColdChunk with no inFlightSyntheses[1] entry.
                        lookaheadChunk1Submitted.complete(req)
                        TtsStatusCodes.SUCCESS
                    } else {
                        // Second attempt (cold fallback) succeeds after MidPlaybackStall is observed
                        fallbackSynthScope.launch {
                            stallObserved.await()
                            secondAttemptGate.await()
                            emitStreamedAudio(req, audiblePcm)
                        }
                        TtsStatusCodes.SUCCESS
                    }
                }
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { state ->
                observedPhases += state.phase
                when (state.phase) {
                    PlaybackPhase.Playing -> playingObserved.complete(Unit)
                    PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall) -> stallObserved.complete(Unit)
                    else -> Unit
                }
            }
        }
        try {
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Chunk zero.", false, 0, 11),
                    SentenceSegment(1, 1, "Chunk one fallback.", false, 12, 31),
                ),
            )
            engine.playOrResume()

            // Start Chunk 0 audio (transitions Buffering(Initial) -> Playing and starts lookahead Chunk 1)
            val req0 = chunk0Submitted.await()
            req0.listener.onBeginSynthesis(req0.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
            req0.listener.onAudioAvailable(req0.utteranceId, audiblePcm)
            playingObserved.await()

            // Wait for lookahead Chunk 1 submission, fail it, and await finishLookaheadSynthesis cleanup
            // before completing Chunk 0 so runPlaybackLoop hits the cold-fallback branch directly from Playing.
            val req1Lookahead = lookaheadChunk1Submitted.await()
            val lookaheadChunk1Deferred = engine.inFlightDeferredForTests(1)
            assertNotNull("Expected in-flight lookahead deferred for chunk 1", lookaheadChunk1Deferred)
            req1Lookahead.listener.onError(req1Lookahead.utteranceId, TtsStatusCodes.ERROR_SYNTHESIS)
            assertNull("Failed lookahead must resolve to null buffer", lookaheadChunk1Deferred!!.await())
            assertNull("inFlightSyntheses[1] must be cleared before Chunk 0 finishes", engine.inFlightDeferredForTests(1))

            // Finish Chunk 0 -> enters cold-fallback branch for Chunk 1 and transitions Playing -> MidPlaybackStall
            req0.listener.onDone(req0.utteranceId)
            stallObserved.await()
            secondAttemptGate.complete(Unit)

            val done = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${done.phase}", done.phase is PlaybackPhase.Completed)
            val phasesSnapshot = observedPhases.toList()
            val idxPlay1 = phasesSnapshot.indexOf(PlaybackPhase.Playing)
            val idxStall = phasesSnapshot.indexOf(PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall))
            val idxPlay2 = phasesSnapshot.lastIndexOf(PlaybackPhase.Playing)
            assertTrue("Expected Playing -> MidPlaybackStall -> Playing, got $phasesSnapshot", idxPlay1 >= 0 && idxStall > idxPlay1 && idxPlay2 > idxStall)
            assertFalse(
                "ColdChunk buffering must not appear after Playing: $phasesSnapshot",
                PlaybackPhase.Buffering(BufferingReason.ColdChunk) in phasesSnapshot.subList(idxPlay1, phasesSnapshot.size),
            )
            assertEquals(2, chunk1Attempts.get())
        } finally {
            secondAttemptGate.complete(Unit)
            playingObserved.complete(Unit)
            stallObserved.complete(Unit)
            chunk0Submitted.cancel()
            lookaheadChunk1Submitted.cancel()
            fallbackSynthScope.cancel()
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun rapidJumpToSentenceFencesOldJobFinallyFromNewGeneration() = runBlocking {
        val audiblePcm = buildAudiblePcm16()
        val gen1InitEntered = CompletableDeferred<Unit>()
        val gen1InitRelease = CompletableDeferred<Unit>()
        val initCount = AtomicInteger(0)

        val platform = FakePlaybackPlatform(
            onCreateTts = { _, _ ->
                if (initCount.incrementAndGet() == 1) {
                    gen1InitEntered.complete(Unit)
                    gen1InitRelease.await()
                }
            },
            onSynth = { req ->
                emitStreamedAudio(req, audiblePcm)
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val observedPhases = CopyOnWriteArrayList<PlaybackPhase>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { observedPhases += it.phase }
        }
        try {
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "First sentence.", false, 0, 15),
                    SentenceSegment(1, 1, "Second sentence.", false, 16, 32),
                ),
            )
            engine.playOrResume()
            gen1InitEntered.await()

            // Jump to sentence 1 while gen 1 is still suspended in init
            engine.jumpToSentence(1, autoPlay = true)
            gen1InitRelease.complete(Unit)

            val done = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${done.phase}", done.phase is PlaybackPhase.Completed)
            assertFalse("Stale job must never emit Error: $observedPhases", observedPhases.any { it is PlaybackPhase.Error })
        } finally {
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun updateDocumentSegmentsPreservingPlaybackWhilePausedAlignsPhaseAndWordHighlight() = runBlocking {
        // Case A: activeChunkPreserved == true -> Paused(sentenceIndex, byteOffset) tracks remapped index
        val audibleLong = buildAudiblePcm16(durationMs = 500)
        val shortPcm = buildAudiblePcm16(durationMs = 80)
        val trackGate = java.util.concurrent.CountDownLatch(1)
        val holdBufferedChunk1 = AtomicBoolean(false)
        val chunk1MidWriteReached = CompletableDeferred<Unit>()

        val platformA = FakePlaybackPlatform(
            onWriteTrackSlice = { totalBytes ->
                if (holdBufferedChunk1.get() && totalBytes >= 5_760) {
                    chunk1MidWriteReached.complete(Unit)
                    trackGate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
            onSynth = { req ->
                req.listener.onBeginSynthesis(req.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
                if (req.text.contains("Block zero")) {
                    req.listener.onAudioAvailable(req.utteranceId, shortPcm)
                } else {
                    req.listener.onRangeStart(req.utteranceId, 0, 6, 400)
                    req.listener.onRangeStart(req.utteranceId, 7, 12, 1_200)
                    req.listener.onRangeStart(req.utteranceId, 13, 21, 2_400)
                    req.listener.onAudioAvailable(req.utteranceId, audibleLong)
                }
                req.listener.onDone(req.utteranceId)
                TtsStatusCodes.SUCCESS
            },
        )
        val engineA = TtsLookaheadEngine(platformA)
        try {
            engineA.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Block zero.", false, 0, 11),
                    SentenceSegment(1, 1, "Second block sentence.", false, 12, 34),
                ),
            )
            // Play through once so Chunk 1 is cached with word markers in bufferModel
            engineA.playOrResume()
            awaitTerminalOrCondition(engineA) { it.phase is PlaybackPhase.Completed }

            // Jump to Chunk 1 (cached) and pause mid-chunk during buffered playback
            holdBufferedChunk1.set(true)
            engineA.jumpToSentence(1, autoPlay = true)
            chunk1MidWriteReached.await()
            engineA.pause()
            trackGate.countDown()

            val pausedBefore = engineA.state.value.phase as PlaybackPhase.Paused
            assertEquals(1, pausedBefore.sentenceIndex)
            assertTrue("Expected non-zero byteOffset when paused mid-chunk", pausedBefore.byteOffset > 0)

            // Drop block 0 while Paused -> active chunk (block 1) IS preserved at new index 0
            engineA.updateDocumentSegmentsPreservingPlayback(
                listOf(SentenceSegment(0, 1, "Second block sentence.", false, 0, 22)),
            )

            val stateAfterPreserved = engineA.state.value
            assertEquals(0, stateAfterPreserved.currentSentenceIndex)
            assertEquals(
                PlaybackPhase.Paused(sentenceIndex = 0, byteOffset = pausedBefore.byteOffset),
                stateAfterPreserved.phase,
            )
        } finally {
            trackGate.countDown()
            engineA.release()
            platformA.cleanup()
        }

        // Case B: activeChunkPreserved == false -> Paused resets byteOffset, charOffset, and activeWordRange
        val trackGateB = java.util.concurrent.CountDownLatch(1)
        val holdBufferedJump = AtomicBoolean(false)
        val bufferedJumpMidWrite = CompletableDeferred<Unit>()
        val platformB = FakePlaybackPlatform(
            onWriteTrackSlice = { totalBytes ->
                if (holdBufferedJump.get() && totalBytes >= 5_760) {
                    bufferedJumpMidWrite.complete(Unit)
                    trackGateB.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
            onSynth = { req ->
                req.listener.onBeginSynthesis(req.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
                if (req.text.contains("First.")) {
                    // Packed Chunk 1: "First. Second sentence here."
                    req.listener.onRangeStart(req.utteranceId, 0, 5, 400)
                    req.listener.onRangeStart(req.utteranceId, 7, 13, 1_800)
                    req.listener.onRangeStart(req.utteranceId, 14, 22, 3_000)
                    req.listener.onAudioAvailable(req.utteranceId, audibleLong)
                } else {
                    req.listener.onAudioAvailable(req.utteranceId, shortPcm)
                }
                req.listener.onDone(req.utteranceId)
                TtsStatusCodes.SUCCESS
            },
        )
        val engineB = TtsLookaheadEngine(platformB)
        try {
            val segmentsB = listOf(
                SentenceSegment(0, 0, "Intro.", false, 0, 6),
                SentenceSegment(1, 1, "First.", false, 7, 13),
                SentenceSegment(2, 1, "Second sentence here.", false, 14, 35),
            )
            engineB.setDocument(segmentsB, startIndex = 0)
            // First play through so packed Chunk 1 [1, 2] is cached with word markers in bufferModel
            engineB.playOrResume()
            awaitTerminalOrCondition(engineB) { it.phase is PlaybackPhase.Completed }

            // Jump to sentence 2 (cached in Chunk 1) -> writes via writeBufferedChunkToTrack with word highlight
            holdBufferedJump.set(true)
            engineB.jumpToSentence(2, autoPlay = true)
            bufferedJumpMidWrite.await()
            engineB.pause()
            trackGateB.countDown()

            val pausedB = engineB.state.value.phase as PlaybackPhase.Paused
            assertEquals(2, pausedB.sentenceIndex)
            assertTrue(pausedB.byteOffset > 0)

            // Drop sentence 1 ("First.") of block 1 -> packed chunk [1,2] cannot be preserved -> !activeChunkPreserved
            engineB.updateDocumentSegmentsPreservingPlayback(
                listOf(
                    SentenceSegment(0, 0, "Intro.", false, 0, 6),
                    SentenceSegment(1, 1, "Second sentence here.", false, 7, 28),
                ),
            )

            val afterUnpreserved = engineB.state.value
            assertEquals(1, afterUnpreserved.currentSentenceIndex)
            assertEquals(PlaybackPhase.Paused(sentenceIndex = 1, byteOffset = 0), afterUnpreserved.phase)
            assertEquals(0, afterUnpreserved.currentCharOffsetInSentence)
            assertNull(afterUnpreserved.activeWordRange)
        } finally {
            trackGateB.countDown()
            engineB.release()
            platformB.cleanup()
        }
    }

    @Test
    fun submitSynthesizeToFileSkipsCallWhenInstanceInvalidatedConcurrently() = runBlocking {
        val synthCalls = AtomicInteger(0)
        val chunk1Calls = AtomicInteger(0)
        val chunk0Submitted = CompletableDeferred<SynthRequest>()
        val chunk1MainDispatchCaptured = CompletableDeferred<Runnable>()
        val shutdownEntered = CompletableDeferred<Unit>()
        val allowShutdownExit = java.util.concurrent.CountDownLatch(1)
        val interceptNextMainDispatch = AtomicInteger(0)

        val controlledMainDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (interceptNextMainDispatch.compareAndSet(1, 2)) {
                    chunk1MainDispatchCaptured.complete(block)
                } else {
                    block.run()
                }
            }
        }

        val platform = FakePlaybackPlatform(
            mainDispatcher = controlledMainDispatcher,
            onShutdownTts = { id ->
                if (id == 1) {
                    shutdownEntered.complete(Unit)
                    allowShutdownExit.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
            onSynth = { req ->
                synthCalls.incrementAndGet()
                if (req.text.contains("Chunk zero")) {
                    chunk0Submitted.complete(req)
                } else if (req.text.contains("Chunk one")) {
                    chunk1Calls.incrementAndGet()
                }
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        try {
            engine.setDocument(
                listOf(
                    SentenceSegment(0, 0, "Chunk zero.", false, 0, 11),
                    SentenceSegment(1, 1, "Chunk one.", false, 12, 22),
                ),
            )
            engine.playOrResume()

            // Chunk 0 submits normally on cold handle #1
            val req0 = chunk0Submitted.await()
            assertEquals(1, synthCalls.get())

            // Hold Chunk 1's submitSynthesizeToFile dispatch after Chunk 1 receives handle #1 from ensureBound
            interceptNextMainDispatch.set(1)
            req0.listener.onBeginSynthesis(req0.utteranceId, 24_000, WavAudioUtils.ENCODING_PCM_16BIT, 1)
            val chunk1Dispatch = chunk1MainDispatchCaptured.await()

            // Concurrently invalidate handle #1 via ERROR_SERVICE on Chunk 0 (shutdown runs outside ttsLock)
            req0.listener.onError(req0.utteranceId, TtsStatusCodes.ERROR_SERVICE)
            shutdownEntered.await()

            // Now run Chunk 1's submitSynthesizeToFile while handle #1 is invalidated and gen has not yet advanced
            chunk1Dispatch.run()
            allowShutdownExit.countDown()

            val errState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Error }
            assertTrue("Expected Error after ERROR_SERVICE, got ${errState.phase}", errState.phase is PlaybackPhase.Error)
            assertEquals("Chunk 1 must skip synthesizeToFile on invalidated handle", 0, chunk1Calls.get())
            assertEquals("Only Chunk 0 should have called synthesizeToFile", 1, synthCalls.get())
        } finally {
            allowShutdownExit.countDown()
            engine.release()
            platform.cleanup()
        }
    }

    @Test
    fun multiChunk15xPlaybackDoesNotJumpCursorAheadOrDipProgressOnBufferedWrite() = runBlocking {
        val sampleRate = 24_000
        val speechRate = 1.5f
        val chunkPcm = buildAudiblePcm16(sampleRateHz = sampleRate, durationMs = 500) // 12,000 frames / 24,000 bytes
        val pauseAfterChunk0Ms = ChunkPostProcessor.computeSyntacticPauseMs(
            prevIsHeading = false,
            prevBlockIndex = 0,
            nextIsHeading = false,
            nextBlockIndex = 1,
            speechRate = speechRate,
        )
        val pauseAfterChunk0Bytes = WavAudioUtils.durationMsToAlignedBytes(
            durationMs = pauseAfterChunk0Ms,
            sampleRateHz = sampleRate,
            audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
            channelCount = 1,
        )
        val chunk1WriteStartThresholdBytes = chunkPcm.size + pauseAfterChunk0Bytes

        val chunk1WritingStarted = CompletableDeferred<Unit>()
        val chunk1HoldReleased = AtomicBoolean(false)
        val chunk1HoldGate = java.util.concurrent.CountDownLatch(1)
        val simulatedHeadFrames = java.util.concurrent.atomic.AtomicLong(2_000L)
        val pollsDuringChunk1Write = AtomicInteger(0)

        val platform = FakePlaybackPlatform(
            onWriteTrackSlice = { totalWrittenBytes ->
                if (totalWrittenBytes > chunk1WriteStartThresholdBytes &&
                    chunk1WritingStarted.complete(Unit)
                ) {
                    chunk1HoldGate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
            onReadPlaybackHead = { writtenBytes ->
                val writtenFrames = (writtenBytes / 2).toLong()
                if (!chunk1WritingStarted.isCompleted) {
                    minOf(writtenFrames, 2_000L)
                } else if (!chunk1HoldReleased.get()) {
                    val cur = simulatedHeadFrames.get()
                    val next = (cur + 1_500L).coerceAtMost(10_000L).coerceAtMost(writtenFrames)
                    simulatedHeadFrames.set(next)
                    if (pollsDuringChunk1Write.incrementAndGet() >= 4) {
                        chunk1HoldReleased.set(true)
                        chunk1HoldGate.countDown()
                    }
                    next
                } else {
                    val cur = simulatedHeadFrames.get()
                    val next = (cur + 2_500L).coerceAtMost(writtenFrames)
                    simulatedHeadFrames.set(next)
                    next
                }
            },
            onSynth = { req ->
                req.listener.onBeginSynthesis(req.utteranceId, sampleRate, WavAudioUtils.ENCODING_PCM_16BIT, 1)
                req.listener.onRangeStart(req.utteranceId, 0, 5, 800)
                req.listener.onRangeStart(req.utteranceId, 16, 25, 4_500)
                req.listener.onRangeStart(req.utteranceId, 35, 45, 8_500)
                req.listener.onAudioAvailable(req.utteranceId, chunkPcm)
                req.listener.onDone(req.utteranceId)
                TtsStatusCodes.SUCCESS
            },
        )
        val engine = TtsLookaheadEngine(platform)
        val segments = listOf(
            SentenceSegment(0, 0, "First paragraph sentence with enough characters to measure progress smoothly.", false, 0, 78),
            SentenceSegment(1, 1, "Second paragraph sentence that must not jump ahead prematurely.", false, 79, 142),
            SentenceSegment(2, 2, "Third paragraph sentence completing the test.", false, 143, 188),
        )
        val activeStates = CopyOnWriteArrayList<PlaybackEngineState>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectorScope.launch {
            engine.state.collect { state ->
                if (state.phase.isActive) {
                    activeStates += state
                }
            }
        }
        try {
            engine.updateSettings(
                newEnginePackage = null,
                newVoiceName = null,
                newSpeechRate = speechRate,
                newPitch = 1.0f,
            )
            engine.setDocument(segments, startIndex = 0)
            engine.playOrResume()

            chunk1WritingStarted.await()
            val finalState = awaitTerminalOrCondition(engine) { it.phase is PlaybackPhase.Completed }
            assertTrue("Expected Completed, got ${finalState.phase}", finalState.phase is PlaybackPhase.Completed)
            assertTrue("Expected at least 4 clock polls while Chunk 1 wrote ahead", pollsDuringChunk1Write.get() >= 4)

            val percents = activeStates.map {
                TextProgressMapper.progressPercent(segments, it.currentSentenceIndex, it.currentCharOffsetInSentence)
            }
            assertTrue("Expected multiple progress emissions, got $percents", percents.size >= 4)

            var maxSeen = 0
            for ((idx, pct) in percents.withIndex()) {
                assertTrue(
                    "Progress dipped backward at emission $idx: $pct < $maxSeen in $percents " +
                        "(sentences=${activeStates.map { it.currentSentenceIndex to it.currentCharOffsetInSentence }})",
                    pct >= maxSeen,
                )
                maxSeen = pct
            }
            assertTrue("Expected progress to advance near end before completion, got $percents", maxSeen >= 75)
        } finally {
            chunk1HoldReleased.set(true)
            chunk1HoldGate.countDown()
            collectJob.cancel()
            collectorScope.cancel()
            engine.release()
            platform.cleanup()
        }
    }
}
