package io.github.chenye.ttsreader.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class PlaybackStateMachineTest {

    @Test
    fun reducerAllowsAllValidPlaybackLifecycleTransitions() {
        var phase: PlaybackPhase = PlaybackPhase.Idle
        assertFalse(phase.isActive)

        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.StartBuffering(BufferingReason.Initial))!!
        assertEquals(PlaybackPhase.Buffering(BufferingReason.Initial), phase)
        assertTrue(phase.isActive)

        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.StartBuffering(BufferingReason.ColdChunk))!!
        assertEquals(PlaybackPhase.Buffering(BufferingReason.ColdChunk), phase)
        assertTrue(phase.isActive)

        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.AudioReady)!!
        assertEquals(PlaybackPhase.Playing, phase)
        assertTrue(phase.isActive)

        // Idempotent AudioReady while Playing
        assertEquals(
            PlaybackPhase.Playing,
            PlaybackStateReducer.reduce(phase, PlaybackAction.AudioReady),
        )

        // Mid-playback stall -> back to Playing
        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.StartBuffering(BufferingReason.MidPlaybackStall))!!
        assertEquals(PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall), phase)
        assertTrue(phase.isActive)

        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.AudioReady)!!
        assertEquals(PlaybackPhase.Playing, phase)

        // Pause and resume
        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.Pause(sentenceIndex = 3, byteOffset = 960))!!
        assertEquals(PlaybackPhase.Paused(sentenceIndex = 3, byteOffset = 960), phase)
        assertFalse(phase.isActive)

        // Seek while paused updates Paused coordinates
        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.Pause(sentenceIndex = 1, byteOffset = 0))!!
        assertEquals(PlaybackPhase.Paused(sentenceIndex = 1, byteOffset = 0), phase)

        // Resume -> Complete
        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.StartBuffering(BufferingReason.Initial))!!
        phase = PlaybackStateReducer.reduce(phase, PlaybackAction.Complete(completionToken = 1L))!!
        assertEquals(PlaybackPhase.Completed(completionToken = 1L), phase)
        assertFalse(phase.isActive)

        // Complete straight from Buffering(Initial) (all-blank document)
        val initialBuffering = PlaybackPhase.Buffering(BufferingReason.Initial)
        assertEquals(
            PlaybackPhase.Completed(completionToken = 2L),
            PlaybackStateReducer.reduce(initialBuffering, PlaybackAction.Complete(completionToken = 2L)),
        )

        // Error from Buffering or Playing -> Idle on Reset
        val failed = PlaybackStateReducer.reduce(initialBuffering, PlaybackAction.Fail("bind failed"))!!
        assertEquals(PlaybackPhase.Error("bind failed"), failed)
        assertFalse(failed.isActive)
        assertEquals(PlaybackPhase.Idle, PlaybackStateReducer.reduce(failed, PlaybackAction.Reset))
    }

    @Test
    fun reducerRejectsInvalidTransitionsAndNeverOverwritesInactivePhases() {
        val inactivePhases = listOf(
            PlaybackPhase.Idle,
            PlaybackPhase.Paused(sentenceIndex = 2, byteOffset = 480),
            PlaybackPhase.Completed(completionToken = 5L),
            PlaybackPhase.Error("prior error"),
        )

        for (inactive in inactivePhases) {
            assertNull(
                "AudioReady must be rejected from $inactive",
                PlaybackStateReducer.reduce(inactive, PlaybackAction.AudioReady),
            )
            assertNull(
                "ColdChunk must be rejected from $inactive",
                PlaybackStateReducer.reduce(inactive, PlaybackAction.StartBuffering(BufferingReason.ColdChunk)),
            )
            assertNull(
                "MidPlaybackStall must be rejected from $inactive",
                PlaybackStateReducer.reduce(inactive, PlaybackAction.StartBuffering(BufferingReason.MidPlaybackStall)),
            )
            assertNull(
                "Complete must be rejected from $inactive",
                PlaybackStateReducer.reduce(inactive, PlaybackAction.Complete(completionToken = 99L)),
            )
            assertNull(
                "Fail must be rejected from $inactive (never overwrite inactive phase)",
                PlaybackStateReducer.reduce(inactive, PlaybackAction.Fail("Audio playback stopped unexpectedly")),
            )
        }

        // Pause is rejected from Idle, Completed, Error (only allowed from active or Paused)
        assertNull(PlaybackStateReducer.reduce(PlaybackPhase.Idle, PlaybackAction.Pause(0, 0)))
        assertNull(PlaybackStateReducer.reduce(PlaybackPhase.Completed(1L), PlaybackAction.Pause(0, 0)))
        assertNull(PlaybackStateReducer.reduce(PlaybackPhase.Error("err"), PlaybackAction.Pause(0, 0)))
    }

    @Test
    fun playbackEngineStateConvenienceGettersDeriveStrictlyFromPhase() {
        val idle = PlaybackEngineState(phase = PlaybackPhase.Idle)
        assertFalse(idle.isActive)
        assertFalse(idle.isPlaying)
        assertFalse(idle.isBuffering)
        assertNull(idle.statusError)
        assertEquals(0L, idle.completionToken)

        val buffering = PlaybackEngineState(phase = PlaybackPhase.Buffering(BufferingReason.MidPlaybackStall))
        assertTrue(buffering.isActive)
        assertFalse(buffering.isPlaying)
        assertTrue(buffering.isBuffering)
        assertNull(buffering.statusError)
        assertEquals(0L, buffering.completionToken)

        val playing = PlaybackEngineState(phase = PlaybackPhase.Playing)
        assertTrue(playing.isActive)
        assertTrue(playing.isPlaying)
        assertFalse(playing.isBuffering)
        assertNull(playing.statusError)
        assertEquals(0L, playing.completionToken)

        val paused = PlaybackEngineState(phase = PlaybackPhase.Paused(4, 128))
        assertFalse(paused.isActive)
        assertFalse(paused.isPlaying)
        assertFalse(paused.isBuffering)

        val completed = PlaybackEngineState(phase = PlaybackPhase.Completed(42L))
        assertFalse(completed.isActive)
        assertFalse(completed.isPlaying)
        assertFalse(completed.isBuffering)
        assertEquals(42L, completed.completionToken)

        val err = PlaybackEngineState(phase = PlaybackPhase.Error("boom"))
        assertFalse(err.isActive)
        assertFalse(err.isPlaying)
        assertFalse(err.isBuffering)
        assertEquals("boom", err.statusError)
    }

    private class FakeTtsInstance(val id: Int, val pkg: String?) {
        val stopped = AtomicInteger(0)
        val shutdown = AtomicInteger(0)
    }

    @Test
    fun ttsBindCoordinatorCoalescesConcurrentCallersOntoSingleBinding() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ttsLock = Any()
            val createCount = AtomicInteger(0)
            val initGate = CompletableDeferred<Unit>()
            val initStarted = CompletableDeferred<Unit>()
            val coordinator = TtsBindCoordinator<FakeTtsInstance>(
                ttsLock = ttsLock,
                scope = scope,
                createAndInit = { pkg ->
                    val n = createCount.incrementAndGet()
                    initStarted.complete(Unit)
                    initGate.await()
                    FakeTtsInstance(n, pkg)
                },
                stopInstance = { it.stopped.incrementAndGet() },
                shutdownInstance = { it.shutdown.incrementAndGet() },
            )

            val caller1 = async { coordinator.ensureBound("pkg.a") }
            initStarted.await()
            assertTrue(coordinator.snapshotState() is TtsBindState.Binding)

            // Coalescing callers while Binding is in flight
            val caller2 = async { coordinator.ensureBound("pkg.a") }
            val caller3 = async { coordinator.ensureBound("pkg.a") }

            initGate.complete(Unit)
            val r1 = caller1.await()
            val r2 = caller2.await()
            val r3 = caller3.await()

            assertNotNull(r1)
            assertSame(r1!!.instance, r2!!.instance)
            assertSame(r1.instance, r3!!.instance)
            assertEquals(1, createCount.get())
            assertTrue(coordinator.snapshotState() is TtsBindState.Bound)

            // First utterance flag is consumed only once per Bound instance
            synchronized(ttsLock) {
                assertTrue(coordinator.markFirstUtteranceSubmittedLocked(r1.instance))
                assertFalse(coordinator.markFirstUtteranceSubmittedLocked(r1.instance))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ttsBindCoordinatorFencesStaleBindOnEngineChangeAndReleaseWithoutLockContention() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ttsLock = Any()
            val pkgAGate = CompletableDeferred<Unit>()
            val pkgAStarted = CompletableDeferred<Unit>()
            val pkgBGate = CompletableDeferred<Unit>()
            val shutdownLog = CopyOnWriteArrayList<FakeTtsInstance>()
            val nextId = AtomicInteger(0)

            val coordinator = TtsBindCoordinator<FakeTtsInstance>(
                ttsLock = ttsLock,
                scope = scope,
                createAndInit = { pkg ->
                    val id = nextId.incrementAndGet()
                    if (pkg == "pkg.a") {
                        pkgAStarted.complete(Unit)
                        pkgAGate.await()
                    } else if (pkg == "pkg.b") {
                        pkgBGate.await()
                    }
                    // Verify createAndInit does NOT hold ttsLock
                    assertFalse(Thread.holdsLock(ttsLock))
                    FakeTtsInstance(id, pkg)
                },
                stopInstance = {
                    assertFalse(Thread.holdsLock(ttsLock))
                    it.stopped.incrementAndGet()
                },
                shutdownInstance = {
                    assertFalse(Thread.holdsLock(ttsLock))
                    it.shutdown.incrementAndGet()
                    shutdownLog.add(it)
                },
            )

            // 1. Start bind for pkg.a, suspend inside createAndInit
            val bindA = async { coordinator.ensureBound("pkg.a") }
            pkgAStarted.await()
            val bindingStateA = coordinator.snapshotState() as TtsBindState.Binding
            assertEquals("pkg.a", bindingStateA.enginePackage)

            // 2. Switch enginePackage to pkg.b while pkg.a is still suspended in init
            val bindB = async { coordinator.ensureBound("pkg.b") }
            pkgBGate.complete(Unit)
            val resultB = bindB.await()
            assertNotNull(resultB)
            assertEquals("pkg.b", resultB!!.instance.pkg)
            assertTrue(resultB.bindGen > bindingStateA.bindGen)

            // 3. Stale pkg.a bind finishes: must return null to caller A, shut down orphaned A, and NOT overwrite Bound(pkg.b)
            pkgAGate.complete(Unit)
            assertNull(bindA.await())
            // Give single-flight cleanup a moment to finish
            val deadline = System.currentTimeMillis() + 2_000L
            while (shutdownLog.none { it.pkg == "pkg.a" } && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, shutdownLog.count { it.pkg == "pkg.a" })
            val boundAfterStale = coordinator.snapshotState() as TtsBindState.Bound
            assertSame(resultB.instance, boundAfterStale.instance)
            assertEquals(0, resultB.instance.shutdown.get())

            // 4. invalidateIfMatches with wrong instance does NOT touch Bound(pkg.b); with matching instance invalidates
            assertFalse(coordinator.invalidateIfMatches(expectedInstance = FakeTtsInstance(999, "pkg.x")))
            assertTrue(coordinator.snapshotState() is TtsBindState.Bound)
            assertTrue(coordinator.invalidateIfMatches(expectedInstance = resultB.instance))
            assertTrue(coordinator.snapshotState() is TtsBindState.Unbound)
            assertEquals(1, resultB.instance.shutdown.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ttsBindCoordinatorReleaseShutsDownInFlightBindWhenItCompletes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ttsLock = Any()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val shutdownLog = CopyOnWriteArrayList<FakeTtsInstance>()

            val coordinator = TtsBindCoordinator<FakeTtsInstance>(
                ttsLock = ttsLock,
                scope = scope,
                createAndInit = { pkg ->
                    started.complete(Unit)
                    gate.await()
                    FakeTtsInstance(1, pkg)
                },
                stopInstance = { it.stopped.incrementAndGet() },
                shutdownInstance = {
                    it.shutdown.incrementAndGet()
                    shutdownLog.add(it)
                },
            )

            val bindDeferred = async { coordinator.ensureBound("pkg.a") }
            started.await()

            coordinator.release()
            assertTrue(coordinator.snapshotState() is TtsBindState.Released)
            assertNull(bindDeferred.await())

            // In-flight bind finishes -> orphaned instance is shut down cleanly, state stays Released
            gate.complete(Unit)
            val deadline = System.currentTimeMillis() + 2_000L
            while (shutdownLog.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, shutdownLog.size)
            assertTrue(coordinator.snapshotState() is TtsBindState.Released)
            assertNull(coordinator.ensureBound("pkg.a"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ttsBindCoordinatorRecoversToUnboundAndRebindsWhenCreateAndInitReturnsNullOrThrows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ttsLock = Any()
            val attempt = AtomicInteger(0)
            val coordinator = TtsBindCoordinator<FakeTtsInstance>(
                ttsLock = ttsLock,
                scope = scope,
                createAndInit = { pkg ->
                    when (attempt.incrementAndGet()) {
                        1 -> null
                        2 -> throw IllegalStateException("TTS service bind crashed")
                        else -> FakeTtsInstance(attempt.get(), pkg)
                    }
                },
                stopInstance = { it.stopped.incrementAndGet() },
                shutdownInstance = { it.shutdown.incrementAndGet() },
            )

            // 1. Null return -> Binding transitions back to Unbound and allows subsequent rebind
            assertNull(coordinator.ensureBound("pkg.a"))
            assertTrue(coordinator.snapshotState() is TtsBindState.Unbound)

            // 2. Exception thrown -> Binding transitions back to Unbound and allows subsequent rebind
            assertNull(coordinator.ensureBound("pkg.a"))
            assertTrue(coordinator.snapshotState() is TtsBindState.Unbound)

            // 3. Subsequent ensureBound succeeds cleanly
            val bound = coordinator.ensureBound("pkg.a")
            assertNotNull(bound)
            assertEquals(3, bound!!.instance.id)
            assertTrue(coordinator.snapshotState() is TtsBindState.Bound)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ttsBindCoordinatorOnEnginePackageChangedMidBindingCancelsAndOrphansStaleBind() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val ttsLock = Any()
            val pkgAStarted = CompletableDeferred<Unit>()
            val pkgAGate = CompletableDeferred<Unit>()
            val shutdownLog = CopyOnWriteArrayList<FakeTtsInstance>()
            val nextId = AtomicInteger(0)

            val coordinator = TtsBindCoordinator<FakeTtsInstance>(
                ttsLock = ttsLock,
                scope = scope,
                createAndInit = { pkg ->
                    val id = nextId.incrementAndGet()
                    if (pkg == "pkg.a") {
                        pkgAStarted.complete(Unit)
                        pkgAGate.await()
                    }
                    FakeTtsInstance(id, pkg)
                },
                stopInstance = { it.stopped.incrementAndGet() },
                shutdownInstance = {
                    it.shutdown.incrementAndGet()
                    shutdownLog.add(it)
                },
            )

            val bindA = async { coordinator.ensureBound("pkg.a") }
            pkgAStarted.await()
            assertTrue(coordinator.snapshotState() is TtsBindState.Binding)

            // Same-package notification mid-Binding must be a no-op
            coordinator.onEnginePackageChanged("pkg.a")
            assertTrue(coordinator.snapshotState() is TtsBindState.Binding)

            // Different-package notification mid-Binding resets Binding -> Unbound and fails caller with null
            coordinator.onEnginePackageChanged("pkg.b")
            assertTrue(coordinator.snapshotState() is TtsBindState.Unbound)
            assertNull(bindA.await())

            // When the in-flight pkg.a bind later finishes, its orphaned instance is shut down without overwriting state
            pkgAGate.complete(Unit)
            val deadline = System.currentTimeMillis() + 2_000L
            while (shutdownLog.none { it.pkg == "pkg.a" } && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(1, shutdownLog.count { it.pkg == "pkg.a" })
            assertTrue(coordinator.snapshotState() is TtsBindState.Unbound)

            // Rebinding to pkg.b succeeds cleanly
            val boundB = coordinator.ensureBound("pkg.b")
            assertNotNull(boundB)
            assertEquals("pkg.b", boundB!!.instance.pkg)
            assertTrue(coordinator.snapshotState() is TtsBindState.Bound)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ttsBindCoordinatorEnsureBoundOnCancelledScopeNeverSticksInBinding() = runBlocking {
        // Case 1: Scope already cancelled before ensureBound
        val preCancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        preCancelledScope.cancel()
        val createCalls = AtomicInteger(0)
        val preCancelledCoordinator = TtsBindCoordinator<FakeTtsInstance>(
            ttsLock = Any(),
            scope = preCancelledScope,
            createAndInit = { pkg ->
                createCalls.incrementAndGet()
                FakeTtsInstance(1, pkg)
            },
            stopInstance = {},
            shutdownInstance = {},
        )
        assertNull(preCancelledCoordinator.ensureBound("pkg.a"))
        assertEquals(0, createCalls.get())
        assertTrue(preCancelledCoordinator.snapshotState() is TtsBindState.Unbound)

        // Case 2: Scope cancelled after ensureBound transitions to Binding but before dispatched coroutine runs
        val queuedTasks = CopyOnWriteArrayList<Runnable>()
        val manualDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queuedTasks.add(block)
            }
        }
        val midCancelScope = CoroutineScope(SupervisorJob() + manualDispatcher)
        val midCancelCalls = AtomicInteger(0)
        val midCancelCoordinator = TtsBindCoordinator<FakeTtsInstance>(
            ttsLock = Any(),
            scope = midCancelScope,
            createAndInit = { pkg ->
                midCancelCalls.incrementAndGet()
                FakeTtsInstance(1, pkg)
            },
            stopInstance = {},
            shutdownInstance = {},
        )

        val caller = async(Dispatchers.IO) { midCancelCoordinator.ensureBound("pkg.a") }
        val deadline = System.currentTimeMillis() + 2_000L
        while (queuedTasks.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(1, queuedTasks.size)
        assertTrue(midCancelCoordinator.snapshotState() is TtsBindState.Binding)

        // Cancel scope before the queued dispatch runs, then drain the task
        midCancelScope.cancel()
        queuedTasks.forEach { it.run() }

        assertNull(caller.await())
        assertEquals(0, midCancelCalls.get())
        assertTrue(midCancelCoordinator.snapshotState() is TtsBindState.Unbound)
    }
}
