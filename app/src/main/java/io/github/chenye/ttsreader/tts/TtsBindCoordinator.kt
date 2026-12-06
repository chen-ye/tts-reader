package io.github.chenye.ttsreader.tts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

internal sealed interface TtsBindState<out T> {
    val bindGen: Long

    data class Unbound(override val bindGen: Long = 0L) : TtsBindState<Nothing>

    data class Binding<T>(
        val enginePackage: String?,
        override val bindGen: Long,
        val deferred: CompletableDeferred<TtsBindResult<T>?>,
    ) : TtsBindState<T>

    data class Bound<T>(
        val instance: T,
        val enginePackage: String?,
        override val bindGen: Long,
        val hasSubmittedUtterance: Boolean = false,
    ) : TtsBindState<T>

    data class Released(override val bindGen: Long) : TtsBindState<Nothing>
}

internal data class TtsBindResult<T>(
    val instance: T,
    val bindGen: Long,
)

internal class TtsBindCoordinator<T : Any>(
    private val ttsLock: Any,
    private val scope: CoroutineScope,
    private val createAndInit: suspend (enginePackage: String?) -> T?,
    private val stopInstance: (T) -> Unit,
    private val shutdownInstance: (T) -> Unit,
) {
    private var state: TtsBindState<T> = TtsBindState.Unbound(0L)

    fun snapshotState(): TtsBindState<T> = synchronized(ttsLock) { state }

    fun currentBoundInstanceLocked(): T? = (state as? TtsBindState.Bound<T>)?.instance

    suspend fun ensureBound(wantedPackage: String?): TtsBindResult<T>? {
        var toShutdown: T? = null
        var deferredToCancel: CompletableDeferred<TtsBindResult<T>?>? = null
        var startBind: Triple<String?, Long, CompletableDeferred<TtsBindResult<T>?>>? = null
        val awaitDeferred: CompletableDeferred<TtsBindResult<T>?>

        synchronized(ttsLock) {
            when (val cur = state) {
                is TtsBindState.Released -> return null
                is TtsBindState.Bound -> {
                    if (cur.enginePackage == wantedPackage) {
                        return TtsBindResult(cur.instance, cur.bindGen)
                    }
                    if (!scope.isActive) return null
                    toShutdown = cur.instance
                    val nextGen = cur.bindGen + 1L
                    val def = CompletableDeferred<TtsBindResult<T>?>()
                    state = TtsBindState.Binding(wantedPackage, nextGen, def)
                    startBind = Triple(wantedPackage, nextGen, def)
                    awaitDeferred = def
                }
                is TtsBindState.Binding -> {
                    if (cur.enginePackage == wantedPackage) {
                        awaitDeferred = cur.deferred
                    } else {
                        if (!scope.isActive) return null
                        deferredToCancel = cur.deferred
                        val nextGen = cur.bindGen + 1L
                        val def = CompletableDeferred<TtsBindResult<T>?>()
                        state = TtsBindState.Binding(wantedPackage, nextGen, def)
                        startBind = Triple(wantedPackage, nextGen, def)
                        awaitDeferred = def
                    }
                }
                is TtsBindState.Unbound -> {
                    if (!scope.isActive) return null
                    val nextGen = cur.bindGen + 1L
                    val def = CompletableDeferred<TtsBindResult<T>?>()
                    state = TtsBindState.Binding(wantedPackage, nextGen, def)
                    startBind = Triple(wantedPackage, nextGen, def)
                    awaitDeferred = def
                }
            }
        }

        toShutdown?.let { safeShutdown(it) }
        deferredToCancel?.complete(null)

        startBind?.let { (pkg, gen, def) ->
            val job = scope.launch {
                runSingleFlightBind(pkg, gen, def)
            }
            job.invokeOnCompletion { cause ->
                if (cause != null) {
                    synchronized(ttsLock) {
                        val cur = state
                        if (cur is TtsBindState.Binding && cur.bindGen == gen) {
                            state = TtsBindState.Unbound(bindGen = gen + 1L)
                        }
                    }
                    def.complete(null)
                }
            }
        }

        return awaitDeferred.await()
    }

    private suspend fun runSingleFlightBind(
        pkg: String?,
        myGen: Long,
        myDeferred: CompletableDeferred<TtsBindResult<T>?>,
    ) {
        var createdInstance: T? = null
        try {
            coroutineContext.ensureActive()
            val instance = createAndInit(pkg)
            createdInstance = instance
            if (instance == null) {
                synchronized(ttsLock) {
                    val cur = state
                    if (cur is TtsBindState.Binding && cur.bindGen == myGen) {
                        state = TtsBindState.Unbound(bindGen = myGen + 1L)
                    }
                }
                myDeferred.complete(null)
                return
            }

            var orphanedToShutdown: T? = null
            var boundResult: TtsBindResult<T>? = null
            synchronized(ttsLock) {
                val cur = state
                if (cur is TtsBindState.Binding && cur.bindGen == myGen && cur.enginePackage == pkg) {
                    state = TtsBindState.Bound(
                        instance = instance,
                        enginePackage = pkg,
                        bindGen = myGen,
                        hasSubmittedUtterance = false,
                    )
                    boundResult = TtsBindResult(instance, myGen)
                } else {
                    orphanedToShutdown = instance
                }
            }
            if (orphanedToShutdown != null) {
                safeShutdown(orphanedToShutdown)
                myDeferred.complete(null)
            } else {
                createdInstance = null
                myDeferred.complete(boundResult)
            }
        } catch (t: Throwable) {
            val toShutdown = createdInstance
            createdInstance = null
            synchronized(ttsLock) {
                val cur = state
                if (cur is TtsBindState.Binding && cur.bindGen == myGen) {
                    state = TtsBindState.Unbound(bindGen = myGen + 1L)
                }
            }
            if (toShutdown != null) {
                safeShutdown(toShutdown)
            }
            myDeferred.complete(null)
            if (t is CancellationException) throw t
        }
    }

    /**
     * Marks the first utterance as submitted on [instance] under [ttsLock].
     * Returns `true` if this was the first utterance on the current [TtsBindState.Bound].
     */
    fun markFirstUtteranceSubmittedLocked(instance: T): Boolean {
        val cur = state
        if (cur is TtsBindState.Bound && cur.instance === instance && !cur.hasSubmittedUtterance) {
            state = cur.copy(hasSubmittedUtterance = true)
            return true
        }
        return false
    }

    fun onEnginePackageChanged(newPackage: String?) {
        var toShutdown: T? = null
        var pendingDeferred: CompletableDeferred<TtsBindResult<T>?>? = null
        synchronized(ttsLock) {
            when (val cur = state) {
                is TtsBindState.Released,
                is TtsBindState.Unbound,
                -> Unit
                is TtsBindState.Binding -> {
                    if (cur.enginePackage != newPackage) {
                        pendingDeferred = cur.deferred
                        state = TtsBindState.Unbound(bindGen = cur.bindGen + 1L)
                    }
                }
                is TtsBindState.Bound -> {
                    if (cur.enginePackage != newPackage) {
                        toShutdown = cur.instance
                        state = TtsBindState.Unbound(bindGen = cur.bindGen + 1L)
                    }
                }
            }
        }
        pendingDeferred?.complete(null)
        toShutdown?.let { safeShutdown(it) }
    }

    fun invalidateIfMatches(
        expectedInstance: T? = null,
        expectedBindGen: Long? = null,
    ): Boolean {
        var toShutdown: T? = null
        var pendingDeferred: CompletableDeferred<TtsBindResult<T>?>? = null
        val invalidated = synchronized(ttsLock) {
            when (val cur = state) {
                is TtsBindState.Released,
                is TtsBindState.Unbound,
                -> false
                is TtsBindState.Binding -> {
                    if (expectedInstance == null && (expectedBindGen == null || cur.bindGen == expectedBindGen)) {
                        pendingDeferred = cur.deferred
                        state = TtsBindState.Unbound(bindGen = cur.bindGen + 1L)
                        true
                    } else {
                        false
                    }
                }
                is TtsBindState.Bound -> {
                    val instanceMatches = expectedInstance == null || cur.instance === expectedInstance
                    val genMatches = expectedBindGen == null || cur.bindGen == expectedBindGen
                    if (instanceMatches && genMatches) {
                        toShutdown = cur.instance
                        state = TtsBindState.Unbound(bindGen = cur.bindGen + 1L)
                        true
                    } else {
                        false
                    }
                }
            }
        }
        pendingDeferred?.complete(null)
        toShutdown?.let { safeStopAndShutdown(it) }
        return invalidated
    }

    fun release() {
        var toShutdown: T? = null
        var pendingDeferred: CompletableDeferred<TtsBindResult<T>?>? = null
        synchronized(ttsLock) {
            when (val cur = state) {
                is TtsBindState.Released -> return
                is TtsBindState.Unbound -> {
                    state = TtsBindState.Released(bindGen = cur.bindGen + 1L)
                }
                is TtsBindState.Binding -> {
                    pendingDeferred = cur.deferred
                    state = TtsBindState.Released(bindGen = cur.bindGen + 1L)
                }
                is TtsBindState.Bound -> {
                    toShutdown = cur.instance
                    state = TtsBindState.Released(bindGen = cur.bindGen + 1L)
                }
            }
        }
        pendingDeferred?.complete(null)
        toShutdown?.let { safeStopAndShutdown(it) }
    }

    private fun safeShutdown(instance: T) {
        runCatching { shutdownInstance(instance) }.let { }
    }

    private fun safeStopAndShutdown(instance: T) {
        runCatching { stopInstance(instance) }.let { }
        runCatching { shutdownInstance(instance) }.let { }
    }
}
