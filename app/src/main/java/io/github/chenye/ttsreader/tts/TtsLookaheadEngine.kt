package io.github.chenye.ttsreader.tts

import android.content.Context
import io.github.chenye.ttsreader.model.SentenceSegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

class TtsLookaheadEngine internal constructor(
    private val platform: PlaybackPlatform,
) {
    constructor(context: Context) : this(AndroidPlaybackPlatform(context.applicationContext))

    private val scope = CoroutineScope(SupervisorJob() + platform.ioDispatcher)
    private val bufferModel = LookaheadBufferModel()
    private val postProcessor = ChunkPostProcessor()
    private val generationCounter = AtomicLong(0L)
    private val completionCounter = AtomicLong(0L)
    private val ttsLock = Any()
    private val stateLock = Any()
    private val audioTrackLock = Any()

    private val _state = MutableStateFlow(PlaybackEngineState())
    val state: StateFlow<PlaybackEngineState> = _state.asStateFlow()

    @Volatile
    private var segments: List<SentenceSegment> = emptyList()

    @Volatile
    private var chunks: List<SynthChunk> = emptyList()

    @Volatile
    private var chunkKeys: List<ChunkMatchKey> = emptyList()

    @Volatile
    private var chunksByKey: Map<ChunkMatchKey, SynthChunk> = emptyMap()

    @Volatile
    private var enginePackage: String? = null

    @Volatile
    private var voiceName: String? = null

    @Volatile
    private var speechRate: Float = 1.0f

    @Volatile
    private var pitch: Float = 1.0f

    @Volatile
    private var breathGroupChunkingEnabled: Boolean = true

    @Volatile
    private var targetChunkChars: Int = SynthChunkPacker.DEFAULT_TARGET_CHUNK_CHARS

    @Volatile
    private var currentChunkIndex = 0

    @Volatile
    private var currentSentenceIndex = 0

    @Volatile
    private var currentByteOffset = 0

    @Volatile
    private var audioTrack: AudioTrackHandle? = null
    private var trackSampleRate = 0
    private var trackEncoding = 0
    private var trackChannels = 0

    @Volatile
    private var activePlayWrittenTrackHead = 0L

    @Volatile
    private var activeColdDspGate: CompletableDeferred<Unit>? = null

    private val trackFrameTracker = AudioTrackFrameTracker()
    private val acousticClockTracker = AcousticClockTracker()
    private val audioTimeline = AudioTimeline()

    private var activePlaybackJob: Job? = null
    private val lookaheadController = LookaheadJobController(stateLock)

    @Volatile
    private var drainingGeneration: Long = -1L

    @Volatile
    private var lastRoutedDeviceType: Int = 0

    private val markerTimebaseState = SessionMarkerTimebaseState()

    internal sealed interface SynthEvent {
        data class Begin(val sampleRateHz: Int, val audioEncoding: Int, val channelCount: Int) : SynthEvent
        data class Chunk(val pcm: ByteArray) : SynthEvent
        data object Done : SynthEvent
        data class Error(val code: Int) : SynthEvent
        data object Stopped : SynthEvent
    }

    internal class ActiveUtterance(
        val spokenText: String,
        val isLookahead: Boolean,
        val queue: LinkedBlockingQueue<SynthEvent> = LinkedBlockingQueue(),
        val rangeDetector: RangeStartOrderDetector = RangeStartOrderDetector(spokenText.length, spokenText),
        val markers: MutableList<WordMarker> = Collections.synchronizedList(mutableListOf()),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    internal class UtteranceProgressRouter : TtsUtteranceCallbacks {
        private val activeUtterances = ConcurrentHashMap<String, ActiveUtterance>()

        fun register(utteranceId: String, utterance: ActiveUtterance) {
            activeUtterances[utteranceId] = utterance
        }

        fun remove(utteranceId: String) {
            activeUtterances.remove(utteranceId)
        }

        fun cancelUtterance(utteranceId: String) {
            activeUtterances[utteranceId]?.let { u ->
                u.cancelled.set(true)
                u.queue.offer(SynthEvent.Stopped)
            }
        }

        fun cancelAll() {
            for (u in activeUtterances.values) {
                u.cancelled.set(true)
                u.queue.offer(SynthEvent.Stopped)
            }
        }

        override fun onBeginSynthesis(
            utteranceId: String?,
            sampleRateInHz: Int,
            audioFormat: Int,
            channelCount: Int,
        ) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            u.queue.offer(SynthEvent.Begin(sampleRateInHz, audioFormat, channelCount))
        }

        override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
            if (audio == null || audio.isEmpty()) return
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            u.queue.offer(SynthEvent.Chunk(audio))
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            val emitted = u.rangeDetector.onRangeStart(start = start, end = end, frame = frame)
            if (emitted.isNotEmpty()) {
                synchronized(u.markers) {
                    u.markers.addAll(emitted)
                }
            }
        }

        override fun onDone(utteranceId: String?) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            val flushed = u.rangeDetector.finish()
            if (flushed.isNotEmpty()) {
                synchronized(u.markers) {
                    u.markers.addAll(flushed)
                }
            }
            u.queue.offer(SynthEvent.Done)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            u.queue.offer(SynthEvent.Error(errorCode))
        }

        override fun onStop(utteranceId: String?) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            u.queue.offer(SynthEvent.Stopped)
        }
    }

    internal data class InFlightSynthesis(
        val gen: Long,
        val chunkKey: ChunkMatchKey,
        val deferred: CompletableDeferred<SentenceAudioBuffer?>,
        val isColdPlayback: Boolean,
        val utteranceId: String,
    )

    private data class LookaheadTarget(
        val chunkIndex: Int,
        val chunk: SynthChunk,
        val chunkKey: ChunkMatchKey,
        val deferred: CompletableDeferred<SentenceAudioBuffer?>,
        val utteranceId: String,
        val priorDspGate: CompletableDeferred<Unit>?,
    )

    private sealed interface ColdStartGate {
        data object Aborted : ColdStartGate
        data object Dropped : ColdStartGate
        data class AlreadyBuffered(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val totalSegments: Int,
            val buffer: SentenceAudioBuffer,
        ) : ColdStartGate
        data class AlreadyInFlight(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val totalSegments: Int,
            val inFlight: InFlightSynthesis,
        ) : ColdStartGate
        data class Proceed(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val postProcessorState: ChunkPostProcessor.StateSnapshot,
            val chunkSpeechRate: Float,
            val fallbackTimebase: MarkerTimebase,
        ) : ColdStartGate
    }

    private sealed interface ColdChunkOutcome {
        data class Completed(val producedAudio: Boolean) : ColdChunkOutcome
        data object DroppedByRemap : ColdChunkOutcome
        data object RebindNeeded : ColdChunkOutcome
        data class AlreadyBuffered(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val totalSegments: Int,
            val buffer: SentenceAudioBuffer,
        ) : ColdChunkOutcome
        data class AlreadyInFlight(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val totalSegments: Int,
            val inFlight: InFlightSynthesis,
        ) : ColdChunkOutcome
        data object Failed : ColdChunkOutcome
    }

    private enum class BufferedWriteOutcome {
        Played,
        Empty,
        Failed,
    }

    private sealed interface SubmitSynthResult {
        data object Cancelled : SubmitSynthResult
        data object StaleBinding : SubmitSynthResult
        data class Submitted(val status: Int, val isFirstUtteranceOnBound: Boolean) : SubmitSynthResult
    }

    private data class LiveTrackState(
        val track: AudioTrackHandle,
        val sampleRate: Int,
        val encoding: Int,
        val channels: Int,
        val baseHeadFrames: Long,
        val streamingSession: ChunkPostProcessor.StreamingSession?,
    )

    private val utteranceRouter = UtteranceProgressRouter()
    private val inFlightSyntheses = mutableMapOf<Int, InFlightSynthesis>()
    private val bindCoordinator = TtsBindCoordinator<TtsBindingHandle>(
        ttsLock = ttsLock,
        scope = scope,
        createAndInit = { pkg -> platform.createAndInitTts(pkg, utteranceRouter) },
        stopInstance = { it.stop() },
        shutdownInstance = { it.shutdown() },
    )

    internal fun ttsBindStateForTests(): TtsBindState<TtsBindingHandle> = bindCoordinator.snapshotState()

    internal fun inFlightDeferredForTests(chunkIndex: Int): CompletableDeferred<SentenceAudioBuffer?>? =
        synchronized(stateLock) { inFlightSyntheses[chunkIndex]?.deferred }

    fun setDocument(newSegments: List<SentenceSegment>, startIndex: Int = 0) {
        val gen = generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        val clamped = synchronized(stateLock) {
            bufferModel.clear()
            postProcessor.reset()
            segments = newSegments
            val idx = if (newSegments.isEmpty()) 0 else startIndex.coerceIn(0, newSegments.lastIndex)
            val packed = SynthChunkPacker.pack(
                segments = newSegments,
                startIndex = idx,
                breathGroupEnabled = breathGroupChunkingEnabled,
                targetChunkChars = targetChunkChars,
            )
            val keys = SegmentRemapper.buildChunkKeys(packed, SegmentRemapper.buildKeys(newSegments))
            chunks = packed
            chunkKeys = keys
            chunksByKey = buildChunksByKey(packed, keys)
            currentChunkIndex = packed.indexOfFirst { it.containsSegment(idx) }.coerceAtLeast(0)
            currentSentenceIndex = idx
            currentByteOffset = 0
            transitionLocked(PlaybackAction.Reset) { cur ->
                cur.copy(
                    currentSentenceIndex = idx,
                    currentCharOffsetInSentence = 0,
                    activeWordRange = null,
                    bufferedAheadMs = 0L,
                    totalSentences = newSegments.size,
                )
            }
            idx
        }
        platform.logDebug(TAG, "setDocument segments=${newSegments.size} chunks=${chunks.size} start=$clamped gen=$gen")
    }

    fun updateDocumentSegmentsPreservingPlayback(newSegments: List<SentenceSegment>) {
        var wasActive = false
        var droppedTargetSentence: Int? = null
        var resetToEmpty = false
        var preservedActive = false
        var genBefore = -1L
        val cancelledLookaheadUtteranceIds = mutableListOf<String>()
        val completedDeferreds = mutableListOf<CompletableDeferred<SentenceAudioBuffer?>>()

        synchronized(stateLock) {
            val currentState = _state.value
            wasActive = currentState.isActive
            val oldSegments = segments
            if (oldSegments.isEmpty()) {
                segments = newSegments
                val packed = SynthChunkPacker.pack(
                    segments = newSegments,
                    startIndex = 0,
                    breathGroupEnabled = breathGroupChunkingEnabled,
                    targetChunkChars = targetChunkChars,
                )
                val keys = SegmentRemapper.buildChunkKeys(packed, SegmentRemapper.buildKeys(newSegments))
                chunks = packed
                chunkKeys = keys
                chunksByKey = buildChunksByKey(packed, keys)
                currentChunkIndex = 0
                currentSentenceIndex = 0
                currentByteOffset = 0
                transitionLocked(PlaybackAction.Reset) { cur ->
                    cur.copy(
                        currentSentenceIndex = 0,
                        currentCharOffsetInSentence = 0,
                        activeWordRange = null,
                        bufferedAheadMs = 0L,
                        totalSentences = newSegments.size,
                    )
                }
                return
            }

            if (newSegments.isEmpty()) {
                bufferModel.clear()
                resetToEmpty = true
            } else {
                val oldToNewSeg = SegmentRemapper.buildIndexMapping(oldSegments, newSegments)
                val clampedOldSeg = currentSentenceIndex.coerceIn(0, oldSegments.lastIndex)
                val newActiveSeg = oldToNewSeg[clampedOldSeg]

                if (newActiveSeg == null) {
                    val target = SegmentRemapper.findNearestSurvivingNewIndex(
                        oldIndex = clampedOldSeg,
                        oldSegmentsSize = oldSegments.size,
                        oldToNewIndex = oldToNewSeg,
                    )
                    bufferModel.clear()
                    postProcessor.reset()
                    for (entry in inFlightSyntheses.values) {
                        if (!entry.isColdPlayback) {
                            cancelledLookaheadUtteranceIds += entry.utteranceId
                        }
                        completedDeferreds += entry.deferred
                    }
                    inFlightSyntheses.clear()

                    val repacked = SynthChunkPacker.pack(
                        segments = newSegments,
                        startIndex = target,
                        breathGroupEnabled = breathGroupChunkingEnabled,
                        targetChunkChars = targetChunkChars,
                    )
                    val repackedKeys = SegmentRemapper.buildChunkKeys(repacked, SegmentRemapper.buildKeys(newSegments))
                    segments = newSegments
                    chunks = repacked
                    chunkKeys = repackedKeys
                    chunksByKey = buildChunksByKey(repacked, repackedKeys)
                    currentChunkIndex = repacked.indexOfFirst { it.containsSegment(target) }.coerceAtLeast(0)
                    currentSentenceIndex = target
                    currentByteOffset = 0
                    droppedTargetSentence = target
                } else {
                    val oldChunks = chunks
                    val oldChunkKeys = chunkKeys
                    val oldActiveChunk = oldChunks.getOrNull(currentChunkIndex)
                    val activeChunkAlreadyBufferedOrActive = oldActiveChunk != null &&
                        (bufferModel.get(currentChunkIndex) != null || wasActive || currentChunkIndex in inFlightSyntheses)

                    val preservedSpan = if (activeChunkAlreadyBufferedOrActive) {
                        val mappedSpans = oldActiveChunk.sentenceSpans.mapNotNull { span ->
                            oldToNewSeg[span.segmentIndex]
                        }
                        if (mappedSpans.size == oldActiveChunk.sentenceSpans.size &&
                            mappedSpans.isNotEmpty() &&
                            mappedSpans.last() - mappedSpans.first() == mappedSpans.size - 1
                        ) {
                            mappedSpans.first()..mappedSpans.last()
                        } else {
                            null
                        }
                    } else {
                        null
                    }

                    val newChunks = SynthChunkPacker.pack(
                        segments = newSegments,
                        startIndex = newActiveSeg,
                        breathGroupEnabled = breathGroupChunkingEnabled,
                        targetChunkChars = targetChunkChars,
                        preservedChunkRange = preservedSpan,
                    )
                    val newChunkKeys = SegmentRemapper.buildChunkKeys(
                        chunks = newChunks,
                        segmentKeys = SegmentRemapper.buildKeys(newSegments),
                    )
                    val oldChunkToNewChunk = SegmentRemapper.buildChunkIndexMapping(oldChunkKeys, newChunkKeys)
                    bufferModel.remapIndices(oldChunkToNewChunk)

                    val remappedInFlight = mutableMapOf<Int, InFlightSynthesis>()
                    for ((oldChunkIdx, entry) in inFlightSyntheses) {
                        val newChunkIdx = oldChunkToNewChunk[oldChunkIdx]
                        if (newChunkIdx != null) {
                            remappedInFlight[newChunkIdx] = entry
                        } else if (!entry.isColdPlayback) {
                            cancelledLookaheadUtteranceIds += entry.utteranceId
                            completedDeferreds += entry.deferred
                        }
                    }
                    inFlightSyntheses.clear()
                    inFlightSyntheses.putAll(remappedInFlight)

                    val newActiveChunkIdx = newChunks.indexOfFirst { it.containsSegment(newActiveSeg) }
                        .coerceAtLeast(0)
                    val activeChunkPreserved = oldChunkToNewChunk[currentChunkIndex] == newActiveChunkIdx

                    segments = newSegments
                    chunks = newChunks
                    chunkKeys = newChunkKeys
                    chunksByKey = buildChunksByKey(newChunks, newChunkKeys)
                    currentChunkIndex = newActiveChunkIdx
                    currentSentenceIndex = newActiveSeg
                    if (!activeChunkPreserved) {
                        currentByteOffset = 0
                    }

                    val updateFields: (PlaybackEngineState) -> PlaybackEngineState = { cur ->
                        cur.copy(
                            currentSentenceIndex = newActiveSeg,
                            currentCharOffsetInSentence = if (activeChunkPreserved) cur.currentCharOffsetInSentence else 0,
                            activeWordRange = if (activeChunkPreserved) cur.activeWordRange else null,
                            totalSentences = newSegments.size,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(newActiveChunkIdx, currentByteOffset),
                        )
                    }
                    if (currentState.phase is PlaybackPhase.Paused) {
                        transitionLocked(
                            action = PlaybackAction.Pause(newActiveSeg, currentByteOffset),
                            updateFields = updateFields,
                        )
                    } else {
                        _state.value = updateFields(currentState)
                    }
                    preservedActive = true
                    genBefore = generationCounter.get()
                    platform.logDebug(
                        TAG,
                        "updateDocumentSegmentsPreservingPlayback preserved seg=$newActiveSeg chunk=$newActiveChunkIdx " +
                            "total=${newSegments.size} chunks=${newChunks.size} buffered=${bufferModel.bufferedIndices()}",
                    )
                }
            }
        }

        for (uid in cancelledLookaheadUtteranceIds) {
            utteranceRouter.cancelUtterance(uid)
        }
        completedDeferreds.forEach { it.complete(null) }

        when {
            resetToEmpty -> setDocument(emptyList(), 0)
            preservedActive -> {
                if (wasActive) {
                    ensureLookaheadRunning(genBefore)
                }
            }
            droppedTargetSentence != null -> {
                val target = droppedTargetSentence
                platform.logDebug(
                    TAG,
                    "updateDocumentSegmentsPreservingPlayback active block dropped -> jumping to $target",
                )
                jumpToSentence(target, autoPlay = wasActive)
            }
        }
    }

    fun updateSettings(
        newEnginePackage: String?,
        newVoiceName: String?,
        newSpeechRate: Float,
        newPitch: Float,
        newBreathGroupChunkingEnabled: Boolean = breathGroupChunkingEnabled,
        newTargetChunkChars: Int = targetChunkChars,
    ) {
        val engineChanged = enginePackage != newEnginePackage
        val markerSettingsChanged = engineChanged ||
            voiceName != newVoiceName ||
            speechRate != newSpeechRate
        val configChanged = markerSettingsChanged ||
            pitch != newPitch ||
            breathGroupChunkingEnabled != newBreathGroupChunkingEnabled ||
            targetChunkChars != newTargetChunkChars
        if (!configChanged) return

        val wasActive = synchronized(stateLock) { _state.value.isActive }
        val gen = generationCounter.incrementAndGet()
        if (segments.isNotEmpty() || wasActive) {
            cancelJobsAndAudio()
        }
        if (engineChanged) {
            bindCoordinator.onEnginePackageChanged(newEnginePackage)
        }

        val targetChunkIdx = synchronized(stateLock) {
            if (markerSettingsChanged) {
                markerTimebaseState.reset()
            }
            enginePackage = newEnginePackage
            voiceName = newVoiceName
            speechRate = newSpeechRate
            pitch = newPitch
            breathGroupChunkingEnabled = newBreathGroupChunkingEnabled
            targetChunkChars = newTargetChunkChars

            if (segments.isEmpty()) {
                if (!wasActive && generationCounter.get() == gen && _state.value.phase is PlaybackPhase.Error) {
                    transitionIfGenLocked(gen, PlaybackAction.Reset)
                }
                -1
            } else {
                bufferModel.clear()
                postProcessor.reset()
                val clampedSeg = currentSentenceIndex.coerceIn(0, segments.lastIndex)
                val repacked = SynthChunkPacker.pack(
                    segments = segments,
                    startIndex = clampedSeg,
                    breathGroupEnabled = newBreathGroupChunkingEnabled,
                    targetChunkChars = newTargetChunkChars,
                )
                val keys = SegmentRemapper.buildChunkKeys(repacked, SegmentRemapper.buildKeys(segments))
                chunks = repacked
                chunkKeys = keys
                chunksByKey = buildChunksByKey(repacked, keys)
                val chunkIdx = repacked.indexOfFirst { it.containsSegment(clampedSeg) }.coerceAtLeast(0)
                currentChunkIndex = chunkIdx
                currentSentenceIndex = clampedSeg
                currentByteOffset = 0
                if (!wasActive && generationCounter.get() == gen) {
                    val curPhase = _state.value.phase
                    val update: (PlaybackEngineState) -> PlaybackEngineState = { cur ->
                        cur.copy(
                            currentSentenceIndex = clampedSeg,
                            currentCharOffsetInSentence = 0,
                            activeWordRange = null,
                            bufferedAheadMs = 0L,
                        )
                    }
                    when (curPhase) {
                        is PlaybackPhase.Paused -> transitionIfGenLocked(gen, PlaybackAction.Pause(clampedSeg, 0), update)
                        is PlaybackPhase.Error -> transitionIfGenLocked(gen, PlaybackAction.Reset, update)
                        else -> _state.value = update(_state.value)
                    }
                }
                chunkIdx
            }
        }
        if (wasActive && targetChunkIdx >= 0 && generationCounter.get() == gen) {
            playFromChunk(targetChunkIdx, 0)
        }
    }

    fun playOrResume() {
        val (startChunk, startOffset) = synchronized(stateLock) {
            if (segments.isEmpty() || chunks.isEmpty()) return
            if (_state.value.isActive) return
            currentChunkIndex to currentByteOffset
        }
        playFromChunk(startChunk, startOffset)
    }

    fun pause() {
        val activeBefore = synchronized(stateLock) { _state.value.isActive }
        if (!activeBefore) return
        val pausedGen = generationCounter.incrementAndGet()

        // Pause/flush AudioTrack and capture acousticFrameAtPause FIRST so playback stops
        // immediately on the calling thread without waiting on TTS Binder IPC.
        var acousticFrameAtPause: Long? = null
        var timelineEntryAtPause: AudioTimelineEntry? = null
        synchronized(audioTrackLock) {
            val track = audioTrack
            if (track != null) {
                if (track.isInitialized) {
                    val rawHead = track.readPlaybackHeadUnsigned(0L)
                    val totalWritten = trackFrameTracker.cumulativeWrittenFramesLong
                    val routedType = track.readRoutedDeviceType()
                    val deviceType = if (routedType != 0) {
                        lastRoutedDeviceType = routedType
                        routedType
                    } else {
                        lastRoutedDeviceType
                    }
                    val ts = AudioTimestampSample()
                    val hasTs = track.readTimestamp(ts)
                    val frame = acousticClockTracker.update(
                        rawPlaybackHead = rawHead,
                        totalWrittenFrames = totalWritten,
                        deviceType = deviceType,
                        hasTimestamp = hasTs,
                        timestampFramePosition = ts.framePosition,
                        timestampNanoTime = ts.nanoTime,
                        nowNs = System.nanoTime(),
                    )
                    acousticFrameAtPause = frame
                    timelineEntryAtPause = audioTimeline.entryAtFrame(frame)
                        ?: audioTimeline.lastEntry()?.takeIf { frame >= it.trackEndFrame }
                }
                track.pause()
                track.flush()
                val headAfterFlush = track.readPlaybackHeadUnsigned(0L).toInt()
                val headAfterFlushUnsigned = headAfterFlush.toLong() and 0xFFFF_FFFFL
                trackFrameTracker.onTrackFlushed(headAfterFlush, pausedGen)
                acousticClockTracker.resetForSeekOrFlush(headAfterFlushUnsigned, System.nanoTime())
                audioTimeline.clear()
                activePlayWrittenTrackHead = trackFrameTracker.cumulativeWrittenFramesLong
            } else {
                audioTimeline.clear()
            }
        }

        lookaheadController.cancelAndClear()?.cancel()
        clearInFlightSyntheses(cancelUtterances = true)
        utteranceRouter.cancelAll()

        val (curChunkIdx, pausedOffset, pos) = synchronized(stateLock) {
            if (generationCounter.get() != pausedGen) return
            val jobToCancel = activePlaybackJob
            activePlaybackJob = null
            jobToCancel?.cancel()

            val entry = timelineEntryAtPause
            val acousticFrame = acousticFrameAtPause
            when (entry) {
                is AudioTimelineEntry.SpeechEntry -> {
                    val liveChunk = chunksByKey[entry.chunkKey]
                    val chunkIdx = liveChunk?.chunkIndex ?: currentChunkIndex
                    val buf = bufferModel.get(chunkIdx) ?: entry.fallbackBuffer
                    if (buf != null && acousticFrame != null) {
                        val frameInChunk = (entry.startFrameInChunk + (acousticFrame - entry.trackStartFrame).toInt())
                            .coerceIn(0, buf.totalFrames)
                        val offsetBytes = (frameInChunk.toLong() * buf.bytesPerFrame.toLong())
                            .coerceIn(0L, buf.pcmData.size.toLong())
                            .toInt()
                        val resolved = liveChunk?.resolvePlaybackPosition(buf.wordMarkers, frameInChunk, buf.totalFrames)
                            ?: ChunkPlaybackPosition(currentSentenceIndex, 0, null)
                        currentChunkIndex = chunkIdx
                        currentByteOffset = offsetBytes
                        currentSentenceIndex = resolved.segmentIndex
                        Triple(chunkIdx, offsetBytes, resolved)
                    } else {
                        val fallbackSeg = liveChunk?.firstSegmentIndex ?: entry.startSegmentIndex
                        val resolved = ChunkPlaybackPosition(fallbackSeg, 0, null)
                        currentChunkIndex = chunkIdx
                        currentByteOffset = 0
                        currentSentenceIndex = fallbackSeg
                        Triple(chunkIdx, 0, resolved)
                    }
                }
                is AudioTimelineEntry.SilenceEntry -> {
                    val prevChunk = entry.associatedChunkKey?.let { chunksByKey[it] }
                    val prevChunkIdx = prevChunk?.chunkIndex ?: currentChunkIndex
                    val nextChunkIdx = (prevChunkIdx + 1).coerceAtMost((chunks.size - 1).coerceAtLeast(0))
                    val nextChunk = chunks.getOrNull(nextChunkIdx)
                    val targetSeg = nextChunk?.firstSegmentIndex
                        ?: prevChunk?.lastSegmentIndex
                        ?: entry.associatedSegmentIndex
                    val resolved = ChunkPlaybackPosition(targetSeg, 0, null)
                    currentChunkIndex = nextChunkIdx
                    currentByteOffset = 0
                    currentSentenceIndex = targetSeg
                    Triple(nextChunkIdx, 0, resolved)
                }
                null -> {
                    val chunkIdx = currentChunkIndex
                    val pausedBuf = bufferModel.get(chunkIdx)
                    val chunk = chunks.getOrNull(chunkIdx)
                    val effectiveOffset = if (pausedBuf != null) currentByteOffset else 0
                    currentByteOffset = effectiveOffset
                    val resolved = if (pausedBuf != null && chunk != null) {
                        val frame = effectiveOffset / pausedBuf.bytesPerFrame.coerceAtLeast(1)
                        chunk.resolvePlaybackPosition(pausedBuf.wordMarkers, frame, pausedBuf.totalFrames)
                    } else {
                        ChunkPlaybackPosition(currentSentenceIndex, 0, null)
                    }
                    currentSentenceIndex = resolved.segmentIndex
                    Triple(chunkIdx, effectiveOffset, resolved)
                }
            }.also { (resolvedChunkIdx, resolvedOffset, resolvedPos) ->
                transitionIfGenLocked(
                    gen = pausedGen,
                    action = PlaybackAction.Pause(resolvedPos.segmentIndex, resolvedOffset),
                    updateFields = { cur ->
                        cur.copy(
                            currentSentenceIndex = resolvedPos.segmentIndex,
                            currentCharOffsetInSentence = resolvedPos.charOffsetInSentence,
                            activeWordRange = resolvedPos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(resolvedChunkIdx, resolvedOffset),
                        )
                    },
                )
            }
        }

        // Stop abandoned synthesis asynchronously on IO so the caller (often Main) never blocks
        // on Binder IPC, while guarding against rapid pause() -> playOrResume() generation races.
        PauseSynthesisGuard.launchPauseStop(
            scope = scope,
            ioDispatcher = platform.ioDispatcher,
            ttsLock = ttsLock,
            pausedGen = pausedGen,
            currentGen = { generationCounter.get() },
            stopTts = { bindCoordinator.currentBoundInstanceLocked()?.stop() },
        )
        platform.logDebug(TAG, "pause chunk=$curChunkIdx sentence=${pos.segmentIndex} byteOffset=$pausedOffset")
    }

    fun stop() {
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        synchronized(stateLock) {
            currentChunkIndex = 0
            currentSentenceIndex = 0
            currentByteOffset = 0
            transitionLocked(PlaybackAction.Reset) { cur ->
                cur.copy(
                    currentSentenceIndex = 0,
                    currentCharOffsetInSentence = 0,
                    activeWordRange = null,
                    bufferedAheadMs = bufferModel.unplayedBufferedMs(0, 0),
                )
            }
        }
    }

    fun jumpToSentence(index: Int, autoPlay: Boolean = true) {
        val segList = segments
        if (segList.isEmpty()) return
        val clampedSeg = index.coerceIn(0, segList.lastIndex)
        val gen = generationCounter.incrementAndGet()
        cancelJobsAndAudio()

        val (targetChunkIdx, targetByteOffset) = synchronized(stateLock) {
            val existingChunk = chunks.firstOrNull { it.containsSegment(clampedSeg) }
            val cachedBuf = existingChunk?.let { bufferModel.get(it.chunkIndex) }
            if (existingChunk != null && cachedBuf != null) {
                val byteOff = existingChunk.resolveByteOffsetForSentence(
                    targetSegmentIndex = clampedSeg,
                    markers = cachedBuf.wordMarkers,
                    totalFrames = cachedBuf.totalFrames,
                    bytesPerFrame = cachedBuf.bytesPerFrame,
                )
                currentChunkIndex = existingChunk.chunkIndex
                currentSentenceIndex = clampedSeg
                currentByteOffset = byteOff
                bufferModel.pruneOutsideRetainedWindow(existingChunk.chunkIndex)
                val frame = byteOff / cachedBuf.bytesPerFrame.coerceAtLeast(1)
                val pos = existingChunk.resolvePlaybackPosition(cachedBuf.wordMarkers, frame, cachedBuf.totalFrames)
                if (!autoPlay && generationCounter.get() == gen) {
                    val inactiveAction = if (_state.value.phase is PlaybackPhase.Paused) {
                        PlaybackAction.Pause(pos.segmentIndex, byteOff)
                    } else {
                        PlaybackAction.Reset
                    }
                    transitionIfGenLocked(gen, inactiveAction) { cur ->
                        cur.copy(
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(existingChunk.chunkIndex, byteOff),
                            totalSentences = segList.size,
                        )
                    }
                }
                existingChunk.chunkIndex to byteOff
            } else {
                // Cold jump: re-pack so the target sentence is a 1-sentence chunk for fast TTFB
                bufferModel.clear()
                postProcessor.reset()
                val repacked = SynthChunkPacker.pack(
                    segments = segList,
                    startIndex = clampedSeg,
                    breathGroupEnabled = breathGroupChunkingEnabled,
                    targetChunkChars = targetChunkChars,
                )
                val keys = SegmentRemapper.buildChunkKeys(repacked, SegmentRemapper.buildKeys(segList))
                chunks = repacked
                chunkKeys = keys
                chunksByKey = buildChunksByKey(repacked, keys)
                val chunkIdx = repacked.indexOfFirst { it.containsSegment(clampedSeg) }.coerceAtLeast(0)
                currentChunkIndex = chunkIdx
                currentSentenceIndex = clampedSeg
                currentByteOffset = 0
                val pos = ChunkPlaybackPosition(clampedSeg, 0, null)
                if (!autoPlay && generationCounter.get() == gen) {
                    val inactiveAction = if (_state.value.phase is PlaybackPhase.Paused) {
                        PlaybackAction.Pause(pos.segmentIndex, 0)
                    } else {
                        PlaybackAction.Reset
                    }
                    transitionIfGenLocked(gen, inactiveAction) { cur ->
                        cur.copy(
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(chunkIdx, 0),
                            totalSentences = segList.size,
                        )
                    }
                }
                chunkIdx to 0
            }
        }

        if (autoPlay) {
            playFromChunk(targetChunkIdx, targetByteOffset)
        }
    }

    fun seekByAudioMs(deltaMs: Long) {
        val wasActive = synchronized(stateLock) { _state.value.isActive }
        val target = synchronized(stateLock) {
            val chunkList = chunks
            if (chunkList.isEmpty()) return
            bufferModel.resolveSeekByAudioMs(
                currentSentenceIndex = currentChunkIndex,
                currentByteOffset = currentByteOffset,
                deltaMs = deltaMs,
                totalSentences = chunkList.size,
            )
        }
        val gen = generationCounter.incrementAndGet()
        cancelJobsAndAudio()

        val (clampedChunkIdx, clampedByteOffset) = synchronized(stateLock) {
            if (chunks.isEmpty()) return
            val targetIdx = target.sentenceIndex.coerceIn(0, chunks.lastIndex)
            val buf = bufferModel.get(targetIdx)
            val targetOffset = if (buf != null) {
                target.byteOffset.coerceIn(0, buf.pcmData.size)
            } else {
                0
            }
            currentChunkIndex = targetIdx
            currentByteOffset = targetOffset
            bufferModel.pruneOutsideRetainedWindow(targetIdx)
            val chunk = chunks.getOrNull(targetIdx)
            val resolved = if (chunk != null && buf != null) {
                val frame = targetOffset / buf.bytesPerFrame.coerceAtLeast(1)
                chunk.resolvePlaybackPosition(buf.wordMarkers, frame, buf.totalFrames)
            } else {
                ChunkPlaybackPosition(chunk?.firstSegmentIndex ?: 0, 0, null)
            }
            currentSentenceIndex = resolved.segmentIndex
            if (!wasActive && generationCounter.get() == gen) {
                val inactiveAction = if (_state.value.phase is PlaybackPhase.Paused) {
                    PlaybackAction.Pause(resolved.segmentIndex, targetOffset)
                } else {
                    PlaybackAction.Reset
                }
                transitionIfGenLocked(gen, inactiveAction) { cur ->
                    cur.copy(
                        currentSentenceIndex = resolved.segmentIndex,
                        currentCharOffsetInSentence = resolved.charOffsetInSentence,
                        activeWordRange = resolved.activeWordRange,
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(targetIdx, targetOffset),
                    )
                }
            }
            targetIdx to targetOffset
        }
        if (wasActive) {
            playFromChunk(clampedChunkIdx, clampedByteOffset)
        }
    }

    fun release() {
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        synchronized(stateLock) {
            markerTimebaseState.reset()
            bufferModel.clear()
            postProcessor.reset()
            transitionLocked(PlaybackAction.Reset)
        }
        releaseAudioTrackImmediate()
        bindCoordinator.release()
    }

    private fun buildChunksByKey(
        packed: List<SynthChunk>,
        keys: List<ChunkMatchKey>,
    ): Map<ChunkMatchKey, SynthChunk> {
        if (packed.isEmpty() || keys.isEmpty()) return emptyMap()
        val map = HashMap<ChunkMatchKey, SynthChunk>(packed.size)
        for (i in packed.indices) {
            val key = keys.getOrNull(i) ?: continue
            map[key] = packed[i]
        }
        return map
    }

    private fun clearInFlightSyntheses(cancelUtterances: Boolean) {
        val entries = synchronized(stateLock) {
            val snapshot = inFlightSyntheses.values.toList()
            inFlightSyntheses.clear()
            bufferModel.clearAllInFlight()
            activeColdDspGate?.complete(Unit)
            activeColdDspGate = null
            snapshot
        }
        if (cancelUtterances) {
            for (entry in entries) {
                utteranceRouter.cancelUtterance(entry.utteranceId)
            }
        }
        for (entry in entries) {
            entry.deferred.complete(null)
        }
    }

    private fun cancelJobsAndAudio() {
        val jobToCancel = synchronized(stateLock) {
            val prev = activePlaybackJob
            activePlaybackJob = null
            prev
        }
        jobToCancel?.cancel()
        lookaheadController.cancelAndClear()?.cancel()
        clearInFlightSyntheses(cancelUtterances = false)
        utteranceRouter.cancelAll()
        synchronized(audioTrackLock) {
            audioTrack?.pause()
            audioTrack?.flush()
            val headAfterFlush = audioTrack?.readPlaybackHeadUnsigned(0L)?.toInt() ?: 0
            val headUnsigned = headAfterFlush.toLong() and 0xFFFF_FFFFL
            trackFrameTracker.onTrackFlushed(headAfterFlush, generationCounter.get())
            acousticClockTracker.resetForSeekOrFlush(headUnsigned, System.nanoTime())
            audioTimeline.clear()
            activePlayWrittenTrackHead = trackFrameTracker.cumulativeWrittenFramesLong
        }
        synchronized(ttsLock) {
            runCatching { bindCoordinator.currentBoundInstanceLocked()?.stop() }.let { }
        }
    }

    private fun playFromChunk(startChunkIndex: Int, startByteOffset: Int) {
        val jobToCancel: Job?
        val launchedJob: Job
        synchronized(stateLock) {
            val list = chunks
            if (list.isEmpty()) return
            val gen = generationCounter.incrementAndGet()
            currentChunkIndex = startChunkIndex.coerceIn(0, list.lastIndex)
            currentByteOffset = startByteOffset.coerceAtLeast(0)
            val startChunk = list[currentChunkIndex]
            if (!startChunk.containsSegment(currentSentenceIndex)) {
                currentSentenceIndex = startChunk.firstSegmentIndex
            }
            // Enter Buffering(Initial) synchronously BEFORE launching Dispatchers.IO so concurrent
            // observers (e.g. NanoBlockFilter / updateDocumentSegmentsPreservingPlayback) see active
            // playback and preserve autoplay even if block 0 drops before IO begins.
            transitionIfGenLocked(
                gen = gen,
                action = PlaybackAction.StartBuffering(BufferingReason.Initial),
                updateFields = { cur ->
                    cur.copy(
                        currentSentenceIndex = currentSentenceIndex,
                        currentCharOffsetInSentence = 0,
                        activeWordRange = null,
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(currentChunkIndex, currentByteOffset),
                        totalSentences = segments.size,
                    )
                },
            )
            jobToCancel = activePlaybackJob
            launchedJob = scope.launch(start = CoroutineStart.LAZY) {
                runPlaybackLoop(gen)
            }
            activePlaybackJob = launchedJob
        }
        jobToCancel?.cancel()
        launchedJob.start()
    }

    private suspend fun runPlaybackLoop(gen: Long) {
        val myJob = coroutineContext[Job]
        var lastPrunedChunkIdx = -1
        val trackClockJob = scope.launch {
            while (isActive && generationCounter.get() == gen) {
                val pollDelayMs = pollAudioClockAndUpdateState(gen) { newPrunedIdx ->
                    if (newPrunedIdx != lastPrunedChunkIdx) {
                        lastPrunedChunkIdx = newPrunedIdx
                        true
                    } else {
                        false
                    }
                }
                delay(pollDelayMs)
            }
        }

        var reachedEndOfDocument = false
        try {
            var previousFedChunk: SynthChunk? = null
            var previousFedChunkKey: ChunkMatchKey? = null
            var isFirstChunk = true
            var hasPlayedAudibleChunk = false

            while (coroutineContext.isActive && generationCounter.get() == gen) {
                val initialDecision = synchronized(stateLock) {
                    if (!coroutineContext.isActive || generationCounter.get() != gen) {
                        null
                    } else {
                        val list = chunks
                        val keys = chunkKeys
                        val idx = if (isFirstChunk) {
                            currentChunkIndex.coerceIn(0, list.size)
                        } else {
                            NextChunkResolver.resolveNextChunkIndex(
                                chunks = list,
                                chunkKeys = keys,
                                previousFedChunk = previousFedChunk,
                                previousFedChunkKey = previousFedChunkKey,
                                currentChunkIndex = currentChunkIndex,
                            )
                        }
                        if (idx >= list.size) {
                            InitialStepDecision.EndOfDocument
                        } else {
                            val resolvedChunk = list[idx]
                            val offset = if (isFirstChunk) currentByteOffset.coerceAtLeast(0) else 0
                            val key = keys.getOrNull(idx) ?: ChunkMatchKey(emptyList())
                            val prev = previousFedChunk
                            val pauseMs = if (hasPlayedAudibleChunk && prev != null && offset == 0) {
                                ChunkPostProcessor.computeSyntacticPauseMs(
                                    prevIsHeading = prev.isHeading,
                                    prevBlockIndex = prev.blockIndex,
                                    nextIsHeading = resolvedChunk.isHeading,
                                    nextBlockIndex = resolvedChunk.blockIndex,
                                    speechRate = speechRate,
                                )
                            } else {
                                0L
                            }
                            if (pauseMs > 0L && prev != null) {
                                InitialStepDecision.PauseThenReResolve(
                                    chunk = resolvedChunk,
                                    chunkKey = key,
                                    pauseMs = pauseMs,
                                    prevLastSegmentIndex = prev.lastSegmentIndex,
                                )
                            } else {
                                InitialStepDecision.PlayNow(
                                    NextChunkResolver.PostPauseStep.PlayChunk(
                                        chunkIndex = idx,
                                        chunk = resolvedChunk,
                                        chunkKey = key,
                                        offsetInChunk = offset,
                                        totalSegments = segments.size,
                                        cachedBuffer = bufferModel.get(idx),
                                        existingInFlight = inFlightSyntheses[idx]?.takeIf {
                                            it.gen == gen && it.chunkKey == key
                                        },
                                    ),
                                )
                            }
                        }
                    }
                } ?: break

                val stepToPlay = when (initialDecision) {
                    InitialStepDecision.EndOfDocument -> {
                        reachedEndOfDocument = true
                        break
                    }
                    is InitialStepDecision.PlayNow -> initialDecision.step
                    is InitialStepDecision.PauseThenReResolve -> {
                        val pausedOk = appendAndWriteSilencePause(
                            gen = gen,
                            durationMs = initialDecision.pauseMs,
                            associatedSegmentIndex = initialDecision.prevLastSegmentIndex,
                            associatedChunkKey = previousFedChunkKey,
                        )
                        if (!pausedOk || generationCounter.get() != gen) break

                        var postPauseEndOfDocument = false
                        val reResolved = synchronized(stateLock) {
                            if (!coroutineContext.isActive || generationCounter.get() != gen) {
                                null
                            } else {
                                when (
                                    val postPause = NextChunkResolver.resolvePostPauseStep(
                                        gen = gen,
                                        chunks = chunks,
                                        chunkKeys = chunkKeys,
                                        pausedChunk = initialDecision.chunk,
                                        pausedChunkKey = initialDecision.chunkKey,
                                        isFirstChunk = isFirstChunk,
                                        currentChunkIndex = currentChunkIndex,
                                        currentByteOffset = currentByteOffset,
                                        totalSegments = segments.size,
                                        bufferModel = bufferModel,
                                        inFlightSyntheses = inFlightSyntheses,
                                    )
                                ) {
                                    NextChunkResolver.PostPauseStep.EndOfDocument -> {
                                        postPauseEndOfDocument = true
                                        null
                                    }
                                    is NextChunkResolver.PostPauseStep.PlayChunk -> postPause
                                }
                            }
                        }
                        if (reResolved == null) {
                            if (postPauseEndOfDocument) {
                                reachedEndOfDocument = true
                            }
                            break
                        }
                        reResolved
                    }
                }

                var activeCIdx = stepToPlay.chunkIndex
                var activeChunk = stepToPlay.chunk
                var activeKey = stepToPlay.chunkKey
                var activeOffset = stepToPlay.offsetInChunk
                var activeTotalSegs = stepToPlay.totalSegments
                var activeCached = stepToPlay.cachedBuffer
                var activeInFlight = stepToPlay.existingInFlight
                var fedChunk = activeChunk
                var fedChunkKey = activeKey
                var chunkHandled = false
                var skipAdvancePrev = false
                var abortOuter = false
                var rebindAttempts = 0
                val maxAwaitHops = synchronized(stateLock) { chunks.size.coerceAtLeast(1) + 1 }
                var awaitHops = 0
                val seenInFlights = HashSet<CompletableDeferred<SentenceAudioBuffer?>>()

                while (!chunkHandled && coroutineContext.isActive && generationCounter.get() == gen) {
                    val cachedNow = activeCached
                    val inFlightNow = activeInFlight
                    if (cachedNow != null) {
                        val writeOutcome = writeBufferedChunkToTrack(
                            gen = gen,
                            chunkKey = activeKey,
                            buffer = cachedNow,
                            startByteOffset = activeOffset,
                            totalSegments = activeTotalSegs,
                            allowInitialCursorUpdate = !hasPlayedAudibleChunk,
                            onPlaybackPrimed = {
                                if (isFirstChunk || !hasPlayedAudibleChunk) {
                                    ensureLookaheadRunning(gen)
                                }
                            },
                        )
                        when (writeOutcome) {
                            BufferedWriteOutcome.Played -> {
                                hasPlayedAudibleChunk = true
                                fedChunk = activeChunk
                                fedChunkKey = activeKey
                                chunkHandled = true
                            }
                            BufferedWriteOutcome.Empty -> {
                                fedChunk = activeChunk
                                fedChunkKey = activeKey
                                chunkHandled = true
                            }
                            BufferedWriteOutcome.Failed -> {
                                abortOuter = true
                                break
                            }
                        }
                    } else if (inFlightNow != null) {
                        if (awaitHops >= maxAwaitHops || !seenInFlights.add(inFlightNow.deferred)) {
                            abortOuter = true
                            break
                        }
                        awaitHops++
                        if (!hasPlayedAudibleChunk) {
                            synchronized(stateLock) {
                                if (generationCounter.get() == gen) {
                                    currentSentenceIndex = activeChunk.firstSegmentIndex
                                    _state.value = _state.value.copy(
                                        currentSentenceIndex = activeChunk.firstSegmentIndex,
                                        currentCharOffsetInSentence = 0,
                                        activeWordRange = null,
                                        bufferedAheadMs = bufferModel.unplayedBufferedMs(activeCIdx, 0),
                                        totalSentences = activeTotalSegs,
                                    )
                                }
                            }
                            ensureLookaheadRunning(gen)
                        } else if (!inFlightNow.deferred.isCompleted) {
                            transitionIfGen(gen, PlaybackAction.StartBuffering(BufferingReason.MidPlaybackStall))
                        }
                        platform.logDebug(TAG, "playback attaching to in-flight lookahead chunk=$activeCIdx gen=$gen")
                        val awaited = inFlightNow.deferred.await()
                        if (!coroutineContext.isActive || generationCounter.get() != gen) {
                            abortOuter = true
                            break
                        }

                        var postAwaitEndOfDocument = false
                        val resolved = synchronized(stateLock) {
                            if (!coroutineContext.isActive || generationCounter.get() != gen) {
                                null
                            } else {
                                when (
                                    val postAwait = NextChunkResolver.resolvePostAwaitStep(
                                        gen = gen,
                                        chunks = chunks,
                                        chunkKeys = chunkKeys,
                                        awaitedChunk = activeChunk,
                                        awaitedChunkKey = inFlightNow.chunkKey,
                                        awaitedBuffer = awaited,
                                        isFirstChunk = isFirstChunk,
                                        currentChunkIndex = currentChunkIndex,
                                        currentByteOffset = currentByteOffset,
                                        totalSegments = segments.size,
                                        bufferModel = bufferModel,
                                        inFlightSyntheses = inFlightSyntheses,
                                    )
                                ) {
                                    NextChunkResolver.PostAwaitStep.EndOfDocument -> {
                                        postAwaitEndOfDocument = true
                                        null
                                    }
                                    is NextChunkResolver.PostAwaitStep.PlayChunk -> postAwait
                                }
                            }
                        }
                        if (resolved == null) {
                            if (postAwaitEndOfDocument) {
                                reachedEndOfDocument = true
                            }
                            abortOuter = true
                            break
                        }

                        activeCIdx = resolved.chunkIndex
                        activeChunk = resolved.chunk
                        activeKey = resolved.chunkKey
                        activeOffset = resolved.offsetInChunk
                        activeTotalSegs = resolved.totalSegments
                        fedChunk = resolved.chunk
                        fedChunkKey = resolved.chunkKey

                        if (resolved.readyBuffer != null) {
                            activeCached = resolved.readyBuffer
                            activeInFlight = null
                        } else if (resolved.existingInFlight != null) {
                            if (awaitHops >= maxAwaitHops || resolved.existingInFlight.deferred in seenInFlights) {
                                abortOuter = true
                                break
                            }
                            activeCached = null
                            activeInFlight = resolved.existingInFlight
                        } else {
                            activeCached = null
                            activeInFlight = null
                        }
                    } else {
                        if (!activeChunk.spokenText.isBlank()) {
                            val reason = if (!hasPlayedAudibleChunk) {
                                BufferingReason.ColdChunk
                            } else {
                                BufferingReason.MidPlaybackStall
                            }
                            transitionIfGen(gen, PlaybackAction.StartBuffering(reason)) { cur ->
                                if (!hasPlayedAudibleChunk) {
                                    currentSentenceIndex = activeChunk.firstSegmentIndex
                                    cur.copy(
                                        currentSentenceIndex = activeChunk.firstSegmentIndex,
                                        currentCharOffsetInSentence = 0,
                                        activeWordRange = null,
                                        bufferedAheadMs = bufferModel.unplayedBufferedMs(activeCIdx, 0),
                                        totalSentences = activeTotalSegs,
                                    )
                                } else {
                                    cur
                                }
                            }
                        }
                        when (
                            val outcome = streamAndBufferColdChunk(
                                gen = gen,
                                initialChunkIndex = activeCIdx,
                                chunk = activeChunk,
                                chunkKey = activeKey,
                                totalSegments = activeTotalSegs,
                                allowInitialCursorUpdate = !hasPlayedAudibleChunk,
                                onSynthesisEnqueued = { ensureLookaheadRunning(gen) },
                            )
                        ) {
                            is ColdChunkOutcome.Completed -> {
                                if (outcome.producedAudio) {
                                    hasPlayedAudibleChunk = true
                                }
                                fedChunk = activeChunk
                                fedChunkKey = activeKey
                                chunkHandled = true
                            }
                            ColdChunkOutcome.DroppedByRemap -> {
                                fedChunk = activeChunk
                                fedChunkKey = activeKey
                                skipAdvancePrev = isFirstChunk
                                chunkHandled = true
                            }
                            ColdChunkOutcome.RebindNeeded -> {
                                if (rebindAttempts++ < 1 && generationCounter.get() == gen) {
                                    // Engine binding was invalidated concurrently before submit; retry once via ensureBound.
                                } else {
                                    transitionIfGen(
                                        gen = gen,
                                        action = PlaybackAction.Fail("TTS synthesis failed (engine invalidated)"),
                                    )
                                    abortOuter = true
                                    break
                                }
                            }
                            is ColdChunkOutcome.AlreadyBuffered -> {
                                activeCIdx = outcome.chunkIndex
                                activeChunk = outcome.chunk
                                activeTotalSegs = outcome.totalSegments
                                activeCached = outcome.buffer
                                activeInFlight = null
                                fedChunk = outcome.chunk
                                fedChunkKey = activeKey
                                ensureLookaheadRunning(gen)
                            }
                            is ColdChunkOutcome.AlreadyInFlight -> {
                                if (awaitHops >= maxAwaitHops || outcome.inFlight.deferred in seenInFlights) {
                                    abortOuter = true
                                    break
                                }
                                activeCIdx = outcome.chunkIndex
                                activeChunk = outcome.chunk
                                activeTotalSegs = outcome.totalSegments
                                activeCached = null
                                activeInFlight = outcome.inFlight
                                fedChunk = outcome.chunk
                                fedChunkKey = activeKey
                                ensureLookaheadRunning(gen)
                            }
                            ColdChunkOutcome.Failed -> {
                                abortOuter = true
                                break
                            }
                        }
                    }
                }

                if (abortOuter || !chunkHandled || generationCounter.get() != gen) break

                if (!skipAdvancePrev) {
                    previousFedChunk = synchronized(stateLock) {
                        chunksByKey[fedChunkKey] ?: fedChunk
                    }
                    previousFedChunkKey = fedChunkKey
                    isFirstChunk = false
                }
            }

            if (reachedEndOfDocument && generationCounter.get() == gen) {
                val (expectedEndHead, srAtEnd) = synchronized(audioTrackLock) {
                    trackFrameTracker.cumulativeWrittenFramesLong to trackSampleRate
                }
                drainAndReleaseAudioTrack(
                    gen = gen,
                    expectedEndFrames = expectedEndHead,
                    sampleRateHz = srAtEnd,
                    onBeforeRelease = {
                        trackClockJob.cancelAndJoin()
                        if (generationCounter.get() == gen) {
                            pollAudioClockAndUpdateState(gen) { newPrunedIdx ->
                                if (newPrunedIdx != lastPrunedChunkIdx) {
                                    lastPrunedChunkIdx = newPrunedIdx
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    },
                )
                if (generationCounter.get() == gen) {
                    synchronized(audioTrackLock) {
                        if (generationCounter.get() == gen) {
                            audioTimeline.clear()
                            acousticClockTracker.resetForSeekOrFlush(0L, System.nanoTime())
                        }
                    }
                    synchronized(stateLock) {
                        if (generationCounter.get() == gen && activePlaybackJob === myJob) {
                            currentChunkIndex = 0
                            currentSentenceIndex = 0
                            currentByteOffset = 0
                            val token = completionCounter.incrementAndGet()
                            transitionIfGenLocked(
                                gen = gen,
                                action = PlaybackAction.Complete(token),
                                updateFields = { cur ->
                                    cur.copy(
                                        currentSentenceIndex = 0,
                                        currentCharOffsetInSentence = 0,
                                        activeWordRange = null,
                                        bufferedAheadMs = 0L,
                                    )
                                },
                            )
                        }
                    }
                }
            }
        } finally {
            trackClockJob.cancel()
            lookaheadController.cancelIfGen(gen)?.cancel()
            synchronized(stateLock) {
                if (generationCounter.get() == gen &&
                    activePlaybackJob === myJob &&
                    _state.value.phase.isActive
                ) {
                    transitionIfGenLocked(
                        gen = gen,
                        action = PlaybackAction.Fail("Audio playback stopped unexpectedly"),
                    )
                }
                if (activePlaybackJob === myJob) {
                    activePlaybackJob = null
                }
            }
        }
    }

    private fun pollAudioClockAndUpdateState(
        gen: Long,
        shouldPruneChunk: (Int) -> Boolean,
    ): Long {
        var pollDelayMs = 16L
        var sampledAcousticFrame: Long? = null
        var sampledTrackSampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        synchronized(audioTrackLock) {
            val track = audioTrack
            if (track != null &&
                track.isInitialized &&
                (track.isPlaying || drainingGeneration == gen) &&
                generationCounter.get() == gen
            ) {
                val rawHead = track.readPlaybackHeadUnsigned(0L)
                val totalWritten = trackFrameTracker.cumulativeWrittenFramesLong
                val routedType = track.readRoutedDeviceType()
                val deviceType = if (routedType != 0) {
                    lastRoutedDeviceType = routedType
                    routedType
                } else {
                    lastRoutedDeviceType
                }
                val ts = AudioTimestampSample()
                val hasTs = track.readTimestamp(ts)
                sampledAcousticFrame = acousticClockTracker.update(
                    rawPlaybackHead = rawHead,
                    totalWrittenFrames = totalWritten,
                    deviceType = deviceType,
                    hasTimestamp = hasTs,
                    timestampFramePosition = ts.framePosition,
                    timestampNanoTime = ts.nanoTime,
                    nowNs = System.nanoTime(),
                )
                sampledTrackSampleRate = trackSampleRate.coerceAtLeast(8_000)
            }
        }

        val acousticFrame = sampledAcousticFrame
        if (acousticFrame != null) {
            val entry = audioTimeline.entryAtFrame(acousticFrame)
                ?: audioTimeline.lastEntry()?.takeIf { acousticFrame >= it.trackEndFrame }
            if (entry != null) {
                synchronized(stateLock) {
                    val cur = _state.value
                    if (generationCounter.get() != gen || !cur.isActive) return pollDelayMs
                    when (entry) {
                        is AudioTimelineEntry.SpeechEntry -> {
                            val liveChunk = chunksByKey[entry.chunkKey] ?: return pollDelayMs
                            val liveBuffer = bufferModel.get(liveChunk.chunkIndex) ?: entry.fallbackBuffer
                            val frameInChunk = (
                                entry.startFrameInChunk +
                                    (acousticFrame - entry.trackStartFrame).toInt()
                                ).coerceAtLeast(0)
                            val markers = liveBuffer?.wordMarkers
                                ?: entry.liveMarkersProvider?.invoke()
                                ?: emptyList()
                            val totalFrames = liveBuffer?.totalFrames ?: entry.totalFrames
                            val pos = liveChunk.resolvePlaybackPosition(markers, frameInChunk, totalFrames)
                            val maxBytes = liveBuffer?.pcmData?.size ?: Int.MAX_VALUE
                            val bytePos = (frameInChunk.toLong() * entry.bytesPerFrame.toLong())
                                .coerceIn(0L, maxBytes.toLong())
                                .toInt()
                            currentChunkIndex = liveChunk.chunkIndex
                            currentByteOffset = bytePos
                            currentSentenceIndex = pos.segmentIndex
                            if (shouldPruneChunk(liveChunk.chunkIndex)) {
                                bufferModel.pruneOutsideRetainedWindow(liveChunk.chunkIndex)
                            }
                            _state.value = cur.copy(
                                currentSentenceIndex = pos.segmentIndex,
                                currentCharOffsetInSentence = pos.charOffsetInSentence,
                                activeWordRange = pos.activeWordRange,
                                bufferedAheadMs = bufferModel.unplayedBufferedMs(liveChunk.chunkIndex, bytePos),
                            )
                            pollDelayMs = WavAudioUtils.nextMarkerPollDelayMs(
                                markers = markers,
                                currentFrame = frameInChunk,
                                sampleRateHz = entry.sampleRateHz,
                            )
                        }
                        is AudioTimelineEntry.SilenceEntry -> {
                            val liveChunk = entry.associatedChunkKey?.let { chunksByKey[it] }
                            val trailingSeg = liveChunk?.lastSegmentIndex ?: entry.associatedSegmentIndex
                            if (liveChunk != null) {
                                currentChunkIndex = liveChunk.chunkIndex
                                bufferModel.get(liveChunk.chunkIndex)?.let { b ->
                                    currentByteOffset = b.pcmData.size
                                }
                                if (shouldPruneChunk(liveChunk.chunkIndex)) {
                                    bufferModel.pruneOutsideRetainedWindow(liveChunk.chunkIndex)
                                }
                            }
                            currentSentenceIndex = trailingSeg
                            _state.value = cur.copy(
                                currentSentenceIndex = trailingSeg,
                                currentCharOffsetInSentence = if (cur.currentSentenceIndex == trailingSeg) {
                                    cur.currentCharOffsetInSentence
                                } else {
                                    0
                                },
                                activeWordRange = null,
                                bufferedAheadMs = bufferModel.unplayedBufferedMs(currentChunkIndex, currentByteOffset),
                            )
                            val remainingSilenceFrames = (entry.trackEndFrame - acousticFrame).coerceAtLeast(0L)
                            val remainingMs = (remainingSilenceFrames * 1_000L) / sampledTrackSampleRate.toLong()
                            pollDelayMs = remainingMs.coerceIn(8L, 16L)
                        }
                    }
                }
            }
        }
        return pollDelayMs
    }

    private sealed interface InitialStepDecision {
        data object EndOfDocument : InitialStepDecision
        data class PlayNow(val step: NextChunkResolver.PostPauseStep.PlayChunk) : InitialStepDecision
        data class PauseThenReResolve(
            val chunk: SynthChunk,
            val chunkKey: ChunkMatchKey,
            val pauseMs: Long,
            val prevLastSegmentIndex: Int,
        ) : InitialStepDecision
    }

    private fun transitionLocked(
        action: PlaybackAction,
        updateFields: (PlaybackEngineState) -> PlaybackEngineState = { it },
    ): Boolean {
        val cur = _state.value
        val nextPhase = PlaybackStateReducer.reduce(cur.phase, action) ?: return false
        _state.value = updateFields(cur.copy(phase = nextPhase))
        return true
    }

    private fun transitionIfGenLocked(
        gen: Long,
        action: PlaybackAction,
        updateFields: (PlaybackEngineState) -> PlaybackEngineState = { it },
    ): Boolean {
        if (generationCounter.get() != gen) return false
        return transitionLocked(action, updateFields)
    }

    private inline fun transitionIfGen(
        gen: Long,
        action: PlaybackAction,
        crossinline updateFields: (PlaybackEngineState) -> PlaybackEngineState = { it },
    ): Boolean = synchronized(stateLock) {
        transitionIfGenLocked(gen, action) { updateFields(it) }
    }

    private suspend fun appendAndWriteSilencePause(
        gen: Long,
        durationMs: Long,
        associatedSegmentIndex: Int,
        associatedChunkKey: ChunkMatchKey?,
    ): Boolean = withContext(platform.ioDispatcher) {
        val (track, sr, enc, ch) = synchronized(audioTrackLock) {
            Quad(audioTrack, trackSampleRate, trackEncoding, trackChannels)
        }
        if (track == null || !track.isInitialized || sr <= 0) {
            delay(durationMs)
            return@withContext generationCounter.get() == gen
        }
        val silence = ChunkPostProcessor.generateSilencePcm(
            durationMs = durationMs,
            sampleRateHz = sr,
            audioEncoding = enc,
            channelCount = ch,
        )
        if (silence.isEmpty()) return@withContext generationCounter.get() == gen

        val bpf = WavAudioUtils.bytesPerFrame(enc, ch).coerceAtLeast(1)
        val silenceFrames = (silence.size / bpf).toLong()
        synchronized(audioTrackLock) {
            if (!coroutineContext.isActive ||
                generationCounter.get() != gen ||
                audioTrack !== track ||
                !trackFrameTracker.activateGeneration(gen)
            ) {
                return@withContext false
            }
            val startFrame = trackFrameTracker.cumulativeWrittenFramesLong
            audioTimeline.appendSilence(
                AudioTimelineEntry.SilenceEntry(
                    associatedSegmentIndex = associatedSegmentIndex,
                    associatedChunkKey = associatedChunkKey,
                    trackStartFrame = startFrame,
                    trackEndFrame = startFrame + silenceFrames,
                ),
            )
            if (!track.isPlaying && !track.play()) {
                return@withContext false
            }
        }

        val chunkSize = ((sr / 25) * bpf).coerceAtLeast(bpf)
        var offset = 0
        while (offset < silence.size) {
            if (!coroutineContext.isActive || generationCounter.get() != gen) return@withContext false
            val rawLen = minOf(chunkSize, silence.size - offset)
            val len = WavAudioUtils.alignedByteLength(rawLen, bpf)
            if (len <= 0) break
            val wrote = track.writeBlocking(silence, offset, len)
            if (wrote <= 0) return@withContext false
            synchronized(audioTrackLock) {
                if (!coroutineContext.isActive || generationCounter.get() != gen || audioTrack !== track) {
                    return@withContext false
                }
                val newHead = trackFrameTracker.onFramesWrittenIfGeneration(wrote / bpf, gen)
                    ?: return@withContext false
                activePlayWrittenTrackHead = newHead
            }
            offset += wrote
        }
        return@withContext generationCounter.get() == gen
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun acquireNextLookaheadTarget(gen: Long): LookaheadTarget? = synchronized(stateLock) {
        if (generationCounter.get() != gen) return null
        val list = chunks
        val candidate = bufferModel.nextSentenceToPrefetch(
            currentSentenceIndex = currentChunkIndex,
            currentByteOffset = currentByteOffset,
            totalSentences = list.size,
        ) ?: return null
        if (candidate in inFlightSyntheses) return null
        if (!bufferModel.markInFlight(candidate)) return null

        val chunk = list[candidate]
        val key = chunkKeys.getOrNull(candidate) ?: return null
        val utteranceId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<SentenceAudioBuffer?>()
        val priorGate = activeColdDspGate?.takeIf { !it.isCompleted }
        inFlightSyntheses[candidate] = InFlightSynthesis(
            gen = gen,
            chunkKey = key,
            deferred = deferred,
            isColdPlayback = false,
            utteranceId = utteranceId,
        )
        LookaheadTarget(
            chunkIndex = candidate,
            chunk = chunk,
            chunkKey = key,
            deferred = deferred,
            utteranceId = utteranceId,
            priorDspGate = priorGate,
        )
    }

    private fun finishLookaheadSynthesis(
        gen: Long,
        initialChunkIdx: Int,
        chunkKey: ChunkMatchKey,
        deferred: CompletableDeferred<SentenceAudioBuffer?>,
        result: SentenceAudioBuffer?,
    ) {
        val finalBuffer: SentenceAudioBuffer? = synchronized(stateLock) {
            val currentKey = inFlightSyntheses.entries
                .firstOrNull { it.value.deferred === deferred }
                ?.key
            if (currentKey != null) {
                inFlightSyntheses.remove(currentKey)
            }
            if (result != null && generationCounter.get() == gen) {
                val resolvedIdx = resolveChunkIndexLocked(chunkKey)
                if (resolvedIdx != null) {
                    val remapped = result.withSentenceIndex(resolvedIdx)
                    bufferModel.put(remapped)
                    remapped
                } else {
                    bufferModel.clearInFlight(currentKey ?: initialChunkIdx)
                    null
                }
            } else {
                bufferModel.clearInFlight(currentKey ?: initialChunkIdx)
                null
            }
        }
        deferred.complete(finalBuffer)
    }

    private fun resolveChunkIndexLocked(chunkKey: ChunkMatchKey): Int? {
        val idx = chunkKeys.indexOf(chunkKey)
        return if (idx >= 0) idx else null
    }

    private fun ensureLookaheadRunning(gen: Long) {
        lookaheadController.ensureRunning(
            gen = gen,
            currentGen = { generationCounter.get() },
            launchJob = {
                scope.launch {
                    try {
                        while (isActive && generationCounter.get() == gen) {
                            val target = acquireNextLookaheadTarget(gen)
                            if (target == null) {
                                delay(250L)
                                continue
                            }
                            platform.logDebug(
                                TAG,
                                "lookahead prefetch start chunk=${target.chunkIndex} segs=${target.chunk.segmentRange} " +
                                    "currentChunk=$currentChunkIndex gen=$gen",
                            )
                            var result: SentenceAudioBuffer? = null
                            try {
                                result = synthesizeChunkToBuffer(
                                    gen = gen,
                                    chunk = target.chunk,
                                    utteranceId = target.utteranceId,
                                    priorDspGate = target.priorDspGate,
                                )
                            } finally {
                                finishLookaheadSynthesis(
                                    gen = gen,
                                    initialChunkIdx = target.chunkIndex,
                                    chunkKey = target.chunkKey,
                                    deferred = target.deferred,
                                    result = result,
                                )
                            }
                            if (result != null && generationCounter.get() == gen) {
                                synchronized(stateLock) {
                                    val cur = _state.value
                                    if (generationCounter.get() == gen && cur.isActive) {
                                        _state.value = cur.copy(
                                            bufferedAheadMs = bufferModel.unplayedBufferedMs(
                                                currentChunkIndex,
                                                currentByteOffset,
                                            ),
                                        )
                                    }
                                }
                            } else if (generationCounter.get() == gen) {
                                delay(platform.lookaheadRetryDelayMs)
                            }
                        }
                    } finally {
                        lookaheadController.onJobFinished(gen)
                    }
                }
            },
        )
    }

    private suspend fun writeBufferedChunkToTrack(
        gen: Long,
        chunkKey: ChunkMatchKey,
        buffer: SentenceAudioBuffer,
        startByteOffset: Int,
        totalSegments: Int,
        allowInitialCursorUpdate: Boolean,
        onPlaybackPrimed: (() -> Unit)? = null,
    ): BufferedWriteOutcome = withContext(platform.ioDispatcher) {
        if (buffer.pcmData.isEmpty()) return@withContext BufferedWriteOutcome.Empty
        val bytesPerFrame = buffer.bytesPerFrame.coerceAtLeast(1)
        val alignedEndBytes = WavAudioUtils.alignedByteLength(buffer.pcmData.size, bytesPerFrame)
        if (alignedEndBytes <= 0) return@withContext BufferedWriteOutcome.Empty

        val alignedStart = ((startByteOffset.coerceIn(0, alignedEndBytes)) / bytesPerFrame) * bytesPerFrame
        val startFrameInChunk = alignedStart / bytesPerFrame
        val chunkFrames = alignedEndBytes / bytesPerFrame
        val framesToWrite = (chunkFrames - startFrameInChunk).coerceAtLeast(0)
        if (framesToWrite <= 0) return@withContext BufferedWriteOutcome.Empty

        val track = obtainAudioTrack(gen, buffer.sampleRateHz, buffer.audioEncoding, buffer.channelCount)
            ?: return@withContext BufferedWriteOutcome.Failed

        val liveChunk = synchronized(stateLock) { chunksByKey[chunkKey] }
        val startSegmentIndex = liveChunk?.firstSegmentIndex ?: 0

        synchronized(audioTrackLock) {
            if (!coroutineContext.isActive || generationCounter.get() != gen || audioTrack !== track) {
                return@withContext BufferedWriteOutcome.Failed
            }
            val rawHeadNow = track.readPlaybackHeadUnsigned(0L).toInt()
            val entryStartFrame = trackFrameTracker.resolveBaseHeadIfGeneration(rawHeadNow, gen)
                ?: return@withContext BufferedWriteOutcome.Failed
            audioTimeline.appendSpeech(
                AudioTimelineEntry.SpeechEntry(
                    chunkKey = chunkKey,
                    fallbackBuffer = buffer,
                    startFrameInChunk = startFrameInChunk,
                    totalFrames = chunkFrames,
                    sampleRateHz = buffer.sampleRateHz,
                    bytesPerFrame = bytesPerFrame,
                    startSegmentIndex = startSegmentIndex,
                    trackStartFrame = entryStartFrame,
                    trackEndFrame = entryStartFrame + framesToWrite.toLong(),
                    isStreaming = false,
                ),
            )
            activePlayWrittenTrackHead = entryStartFrame
            if (!track.isPlaying && !track.play()) {
                return@withContext BufferedWriteOutcome.Failed
            }
        }

        // Track is primed & started: transition Buffering -> Playing before entering blocking writes.
        synchronized(stateLock) {
            if (generationCounter.get() != gen) return@withContext BufferedWriteOutcome.Failed
            val resolvedChunk = chunksByKey[chunkKey] ?: liveChunk
            val shouldUpdateCursor = allowInitialCursorUpdate && _state.value.phase !is PlaybackPhase.Playing
            val pos = if (shouldUpdateCursor) {
                resolvedChunk?.resolvePlaybackPosition(
                    buffer.wordMarkers,
                    startFrameInChunk,
                    buffer.totalFrames,
                )
            } else {
                null
            }
            if (pos != null) {
                currentSentenceIndex = pos.segmentIndex
            }
            val chunkIdxForBuffer = resolvedChunk?.chunkIndex ?: currentChunkIndex
            transitionIfGenLocked(
                gen = gen,
                action = PlaybackAction.AudioReady,
                updateFields = { cur ->
                    if (pos != null) {
                        cur.copy(
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(chunkIdxForBuffer, alignedStart),
                            totalSentences = totalSegments,
                        )
                    } else {
                        cur.copy(
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(
                                currentChunkIndex,
                                currentByteOffset,
                            ),
                            totalSentences = totalSegments,
                        )
                    }
                },
            )
        }
        onPlaybackPrimed?.invoke()

        var writeOffset = alignedStart
        val chunkSize = ((buffer.sampleRateHz / 25) * bytesPerFrame).coerceAtLeast(bytesPerFrame)
        while (writeOffset < alignedEndBytes) {
            if (!coroutineContext.isActive || generationCounter.get() != gen) {
                return@withContext BufferedWriteOutcome.Failed
            }
            val rawLen = minOf(chunkSize, alignedEndBytes - writeOffset)
            val len = WavAudioUtils.alignedByteLength(rawLen, bytesPerFrame)
            if (len <= 0) break
            val written = track.writeBlocking(buffer.pcmData, writeOffset, len)
            if (written <= 0) {
                return@withContext BufferedWriteOutcome.Failed
            }
            val writtenFramesDelta = written / bytesPerFrame
            synchronized(audioTrackLock) {
                if (!coroutineContext.isActive || generationCounter.get() != gen || audioTrack !== track) {
                    return@withContext BufferedWriteOutcome.Failed
                }
                val newHead = trackFrameTracker.onFramesWrittenIfGeneration(writtenFramesDelta, gen)
                    ?: return@withContext BufferedWriteOutcome.Failed
                activePlayWrittenTrackHead = newHead
            }
            writeOffset += written
        }
        return@withContext if (generationCounter.get() == gen) {
            BufferedWriteOutcome.Played
        } else {
            BufferedWriteOutcome.Failed
        }
    }

    private suspend fun streamAndBufferColdChunk(
        gen: Long,
        initialChunkIndex: Int,
        chunk: SynthChunk,
        chunkKey: ChunkMatchKey,
        totalSegments: Int,
        allowInitialCursorUpdate: Boolean,
        onSynthesisEnqueued: () -> Unit,
    ): ColdChunkOutcome = withContext(platform.ioDispatcher) {
        if (chunk.spokenText.isBlank()) {
            val emptyBuf = SentenceAudioBuffer(
                sentenceIndex = initialChunkIndex,
                sampleRateHz = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = WavAudioUtils.DEFAULT_CHANNEL_COUNT,
                pcmData = ByteArray(0),
                wordMarkers = emptyList(),
            )
            val blankOutcome = synchronized(stateLock) {
                if (generationCounter.get() != gen) {
                    ColdChunkOutcome.Failed
                } else {
                    val resolvedIdx = resolveChunkIndexLocked(chunkKey)
                    if (resolvedIdx != null) {
                        bufferModel.put(emptyBuf.withSentenceIndex(resolvedIdx))
                        ColdChunkOutcome.Completed(producedAudio = false)
                    } else {
                        ColdChunkOutcome.DroppedByRemap
                    }
                }
            }
            if (blankOutcome is ColdChunkOutcome.Completed) {
                onSynthesisEnqueued()
            }
            return@withContext blankOutcome
        }

        val bindResult = bindCoordinator.ensureBound(enginePackage) ?: run {
            transitionIfGen(
                gen = gen,
                action = PlaybackAction.Fail("Unable to bind selected TTS engine"),
            )
            return@withContext ColdChunkOutcome.Failed
        }
        val engine = bindResult.instance

        val tempFile = platform.createTempWavFile("ttsreader_") ?: return@withContext ColdChunkOutcome.Failed

        val utteranceId = UUID.randomUUID().toString()
        val utterance = ActiveUtterance(spokenText = chunk.spokenText, isLookahead = false)
        val coldDeferred = CompletableDeferred<SentenceAudioBuffer?>()
        val coldDspGate = CompletableDeferred<Unit>()
        val gate = synchronized(stateLock) {
            when (
                val target = NextChunkResolver.resolveColdStartTarget(
                    expectedGen = gen,
                    currentGen = generationCounter.get(),
                    chunks = chunks,
                    chunkKeys = chunkKeys,
                    chunkKey = chunkKey,
                    bufferModel = bufferModel,
                    inFlightSyntheses = inFlightSyntheses,
                )
            ) {
                NextChunkResolver.ColdStartTarget.StaleGeneration -> ColdStartGate.Aborted
                NextChunkResolver.ColdStartTarget.Dropped -> ColdStartGate.Dropped
                is NextChunkResolver.ColdStartTarget.AlreadyBuffered -> {
                    ColdStartGate.AlreadyBuffered(
                        chunkIndex = target.chunkIndex,
                        chunk = chunks[target.chunkIndex],
                        totalSegments = segments.size,
                        buffer = target.buffer,
                    )
                }
                is NextChunkResolver.ColdStartTarget.AlreadyInFlight -> {
                    ColdStartGate.AlreadyInFlight(
                        chunkIndex = target.chunkIndex,
                        chunk = chunks[target.chunkIndex],
                        totalSegments = segments.size,
                        inFlight = target.existingInFlight,
                    )
                }
                is NextChunkResolver.ColdStartTarget.StartCold -> {
                    val liveIdx = target.chunkIndex
                    val liveChunk = chunks[liveIdx]
                    bufferModel.markInFlight(liveIdx)
                    inFlightSyntheses[liveIdx] = InFlightSynthesis(
                        gen = gen,
                        chunkKey = chunkKey,
                        deferred = coldDeferred,
                        isColdPlayback = true,
                        utteranceId = utteranceId,
                    )
                    activeColdDspGate?.complete(Unit)
                    activeColdDspGate = coldDspGate
                    val rateSnapshot = speechRate
                    ColdStartGate.Proceed(
                        chunkIndex = liveIdx,
                        chunk = liveChunk,
                        postProcessorState = postProcessor.snapshotState(),
                        chunkSpeechRate = rateSnapshot,
                        fallbackTimebase = markerTimebaseState.fallbackTimebase(rateSnapshot),
                    )
                }
            }
        }
        val (liveIdx, liveChunk, chunkStartState, chunkSpeechRate, initialFallbackTimebase) = when (gate) {
            ColdStartGate.Aborted -> {
                runCatching { tempFile.delete() }.let { }
                return@withContext ColdChunkOutcome.Failed
            }
            ColdStartGate.Dropped -> {
                runCatching { tempFile.delete() }.let { }
                return@withContext ColdChunkOutcome.DroppedByRemap
            }
            is ColdStartGate.AlreadyBuffered -> {
                runCatching { tempFile.delete() }.let { }
                return@withContext ColdChunkOutcome.AlreadyBuffered(
                    chunkIndex = gate.chunkIndex,
                    chunk = gate.chunk,
                    totalSegments = gate.totalSegments,
                    buffer = gate.buffer,
                )
            }
            is ColdStartGate.AlreadyInFlight -> {
                runCatching { tempFile.delete() }.let { }
                return@withContext ColdChunkOutcome.AlreadyInFlight(
                    chunkIndex = gate.chunkIndex,
                    chunk = gate.chunk,
                    totalSegments = gate.totalSegments,
                    inFlight = gate.inFlight,
                )
            }
            is ColdStartGate.Proceed -> gate
        }
        utteranceRouter.register(utteranceId, utterance)

        val pcmAccumulator = ByteArrayOutputStream()
        val preFormatBuffer = ByteArrayOutputStream()
        var formatKnown = false
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        val frameAligner = PcmFrameAligner(WavAudioUtils.bytesPerFrame(encoding, channels))
        val liveTrackState = AtomicReference<LiveTrackState?>(null)
        val wroteLiveAudio = AtomicBoolean(false)
        val streamingTimelineAppended = AtomicBoolean(false)
        var streamedLiveFrames = 0
        var streamedPcmBytes = 0L
        var completedBuffer: SentenceAudioBuffer? = null
        var deferLookaheadUntilBegin = false

        fun triggerDeferredLookaheadIfNeeded() {
            if (deferLookaheadUntilBegin) {
                deferLookaheadUntilBegin = false
                if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                    onSynthesisEnqueued()
                }
            }
        }

        suspend fun openAndPrimeTrack(sr: Int, enc: Int, ch: Int): LiveTrackState? {
            sampleRate = sr
            encoding = enc
            channels = ch
            val bpf = WavAudioUtils.bytesPerFrame(enc, ch).coerceAtLeast(1)
            frameAligner.updateBytesPerFrame(bpf)
            val existingSession = liveTrackState.get()?.streamingSession
            val session = existingSession ?: if (enc == WavAudioUtils.ENCODING_PCM_16BIT) {
                synchronized(stateLock) {
                    if (generationCounter.get() != gen) return null
                    postProcessor.createStreamingSession(sr, ch)
                }
            } else {
                null
            }
            val created = obtainAudioTrack(gen, sr, enc, ch) ?: return null
            val baseHead = synchronized(audioTrackLock) {
                if (generationCounter.get() != gen || audioTrack !== created) return null
                val rawHeadNow = created.readPlaybackHeadUnsigned(0L).toInt()
                val resolvedHead = trackFrameTracker.resolveBaseHeadIfGeneration(rawHeadNow, gen)
                    ?: return null
                activePlayWrittenTrackHead = resolvedHead
                if (!created.isPlaying && !created.play()) {
                    return null
                }
                resolvedHead
            }
            val published = LiveTrackState(
                track = created,
                sampleRate = sr,
                encoding = enc,
                channels = ch,
                baseHeadFrames = baseHead,
                streamingSession = session,
            )
            liveTrackState.set(published)
            return published
        }

        fun ensureStreamingTimelineAppended(live: LiveTrackState) {
            if (streamingTimelineAppended.compareAndSet(false, true)) {
                val bpf = WavAudioUtils.bytesPerFrame(live.encoding, live.channels).coerceAtLeast(1)
                synchronized(audioTrackLock) {
                    if (generationCounter.get() != gen || audioTrack !== live.track) return@synchronized
                    val startFrame = trackFrameTracker.cumulativeWrittenFramesLong
                    audioTimeline.appendSpeech(
                        AudioTimelineEntry.SpeechEntry(
                            chunkKey = chunkKey,
                            fallbackBuffer = null,
                            startFrameInChunk = 0,
                            totalFrames = 0,
                            sampleRateHz = live.sampleRate,
                            bytesPerFrame = bpf,
                            startSegmentIndex = liveChunk.firstSegmentIndex,
                            trackStartFrame = startFrame,
                            trackEndFrame = Long.MAX_VALUE,
                            isStreaming = true,
                            liveMarkersProvider = {
                                val session = liveTrackState.get()?.streamingSession
                                if (session != null && !session.speechDetected) {
                                    emptyList()
                                } else {
                                    val rawSorted = synchronized(utterance.markers) {
                                        utterance.markers.sortedBy { it.frame }
                                    }
                                    if (session != null) {
                                        AcousticSpanMarkerCalibrator.calibrateStreamingMarkers(
                                            markers = rawSorted,
                                            speechRate = chunkSpeechRate,
                                            firstActiveFrame = session.firstActiveFrame,
                                            trimmedLeadingFrames = session.trimmedLeadingFrames,
                                            sampleRateHz = live.sampleRate,
                                            knownUnscaled1x = markerTimebaseState.detectedUnscaled1x,
                                        )
                                    } else {
                                        rawSorted
                                    }
                                }
                            },
                        ),
                    )
                }
            }
        }

        fun writeAlignedToTrack(live: LiveTrackState, data: ByteArray, offset: Int, len: Int) {
            if (len <= 0) return
            val bpf = WavAudioUtils.bytesPerFrame(live.encoding, live.channels).coerceAtLeast(1)
            frameAligner.drainAligned(data, offset, len) { slice, sOff, sLen ->
                ensureStreamingTimelineAppended(live)
                val wrote = writeSliceToTrack(live.track, slice, sOff, sLen, gen)
                if (wrote <= 0) return@drainAligned false
                val becameAudible = synchronized(audioTrackLock) {
                    if (generationCounter.get() != gen || audioTrack !== live.track) {
                        return@drainAligned false
                    }
                    val wroteFrames = wrote / bpf
                    val newHead = trackFrameTracker.onFramesWrittenIfGeneration(wroteFrames, gen)
                        ?: return@drainAligned false
                    streamedLiveFrames += wroteFrames
                    activePlayWrittenTrackHead = newHead
                    wroteLiveAudio.compareAndSet(false, true)
                }
                if (becameAudible) {
                    transitionIfGen(gen, PlaybackAction.AudioReady)
                }
                wrote == sLen
            }
        }

        fun processAndStreamLiveChunk(live: LiveTrackState, rawBytes: ByteArray, off: Int, len: Int) {
            val session = live.streamingSession
            if (session == null) {
                writeAlignedToTrack(live, rawBytes, off, len)
                return
            }
            val slice = if (off == 0 && len == rawBytes.size) rawBytes else rawBytes.copyOfRange(off, off + len)
            val processed = session.processIncomingPcm(slice)
            if (processed.isNotEmpty()) {
                writeAlignedToTrack(live, processed, 0, processed.size)
            }
        }

        try {
            when (
                val submitResult = submitSynthesizeToFile(
                    engine = engine,
                    text = liveChunk.spokenText,
                    outFile = tempFile,
                    utteranceId = utteranceId,
                    expectedGen = gen,
                    utterance = utterance,
                )
            ) {
                SubmitSynthResult.Cancelled -> return@withContext ColdChunkOutcome.Failed
                SubmitSynthResult.StaleBinding -> return@withContext ColdChunkOutcome.RebindNeeded
                is SubmitSynthResult.Submitted -> {
                    if (submitResult.status != TtsStatusCodes.SUCCESS) {
                        if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                            bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                            transitionIfGen(
                                gen = gen,
                                action = PlaybackAction.Fail("TTS synthesis failed (code=${submitResult.status})"),
                            )
                        }
                        return@withContext ColdChunkOutcome.Failed
                    }
                    if (submitResult.isFirstUtteranceOnBound) {
                        // Cold-bound first utterance: defer lookahead until SynthEvent.Begin
                        // so Chunk 1 does not contend with Chunk 0 on a cold TTS queue.
                        deferLookaheadUntilBegin = true
                    } else {
                        onSynthesisEnqueued()
                    }
                }
            }

            while (coroutineContext.isActive && generationCounter.get() == gen && !utterance.cancelled.get()) {
                val event = utterance.queue.poll(platform.synthPollTimeoutMs, TimeUnit.MILLISECONDS)
                if (event == null) {
                    if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                        bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                        transitionIfGen(
                            gen = gen,
                            action = PlaybackAction.Fail("TTS synthesis timed out"),
                        )
                    }
                    return@withContext ColdChunkOutcome.Failed
                }
                when (event) {
                    is SynthEvent.Begin -> {
                        triggerDeferredLookaheadIfNeeded()
                        formatKnown = true
                        val live = liveTrackState.get()
                            ?: openAndPrimeTrack(event.sampleRateHz, event.audioEncoding, event.channelCount)
                        if (preFormatBuffer.size() > 0) {
                            val buffered = preFormatBuffer.toByteArray()
                            preFormatBuffer.reset()
                            streamedPcmBytes += buffered.size.toLong()
                            pcmAccumulator.write(buffered)
                            live?.let { processAndStreamLiveChunk(it, buffered, 0, buffered.size) }
                        }
                    }
                    is SynthEvent.Chunk -> {
                        if (!formatKnown) {
                            preFormatBuffer.write(event.pcm)
                            val preBytes = preFormatBuffer.toByteArray()
                            val headerWav = if (preBytes.size >= 44 &&
                                preBytes[0] == 'R'.code.toByte() &&
                                preBytes[1] == 'I'.code.toByte() &&
                                preBytes[2] == 'F'.code.toByte() &&
                                preBytes[3] == 'F'.code.toByte()
                            ) {
                                WavAudioUtils.parseWavBytes(preBytes)
                            } else {
                                null
                            }
                            if (headerWav != null) {
                                triggerDeferredLookaheadIfNeeded()
                                formatKnown = true
                                preFormatBuffer.reset()
                                val dataStart = headerWav.dataOffset.toInt().coerceIn(0, preBytes.size)
                                val pcmOnly = preBytes.copyOfRange(dataStart, preBytes.size)
                                val live = openAndPrimeTrack(
                                    headerWav.sampleRateHz,
                                    headerWav.audioEncoding,
                                    headerWav.channelCount,
                                )
                                if (pcmOnly.isNotEmpty()) {
                                    streamedPcmBytes += pcmOnly.size.toLong()
                                    pcmAccumulator.write(pcmOnly)
                                    live?.let { processAndStreamLiveChunk(it, pcmOnly, 0, pcmOnly.size) }
                                }
                            }
                        } else {
                            streamedPcmBytes += event.pcm.size.toLong()
                            pcmAccumulator.write(event.pcm)
                            liveTrackState.get()?.let { processAndStreamLiveChunk(it, event.pcm, 0, event.pcm.size) }
                        }
                    }
                    is SynthEvent.Done -> {
                        triggerDeferredLookaheadIfNeeded()
                        val wav = WavAudioUtils.parseWavFile(tempFile)
                        if (!formatKnown) {
                            formatKnown = true
                            sampleRate = wav?.sampleRateHz ?: sampleRate
                            encoding = wav?.audioEncoding ?: encoding
                            channels = wav?.channelCount ?: channels
                            if (preFormatBuffer.size() > 0) {
                                val preBytes = preFormatBuffer.toByteArray()
                                preFormatBuffer.reset()
                                val preWav = WavAudioUtils.parseWavBytes(preBytes)
                                val pcmPre = if (preWav != null) {
                                    preBytes.copyOfRange(
                                        preWav.dataOffset.toInt().coerceIn(0, preBytes.size),
                                        preBytes.size,
                                    )
                                } else {
                                    preBytes
                                }
                                if (pcmPre.isNotEmpty()) {
                                    streamedPcmBytes += pcmPre.size.toLong()
                                    pcmAccumulator.write(pcmPre)
                                }
                            }
                        }

                        if (wav != null && wav.dataSize > streamedPcmBytes) {
                            sampleRate = wav.sampleRateHz
                            encoding = wav.audioEncoding
                            channels = wav.channelCount
                            readTailBytes(tempFile, wav.dataOffset + streamedPcmBytes, wav.dataSize - streamedPcmBytes) { buf, len ->
                                pcmAccumulator.write(buf, 0, len)
                                if (wroteLiveAudio.get()) {
                                    liveTrackState.get()?.let { processAndStreamLiveChunk(it, buf, 0, len) }
                                }
                            }
                        }

                        // Flush held-back tail from StreamingSession (trims dead trailing silence + applies 7ms Hann fade-out)
                        liveTrackState.get()?.let { live ->
                            val session = live.streamingSession
                            if (session != null && ColdChunkDoneDecision.shouldStreamTailAndFinishSession(wroteLiveAudio.get())) {
                                val tailBytes = session.finish()
                                if (tailBytes.isNotEmpty()) {
                                    writeAlignedToTrack(live, tailBytes, 0, tailBytes.size)
                                }
                            }
                        }

                        val rawPcm = pcmAccumulator.toByteArray()
                        val bpf = WavAudioUtils.bytesPerFrame(encoding, channels).coerceAtLeast(1)
                        val alignedSize = WavAudioUtils.alignedByteLength(rawPcm.size, bpf)
                        val alignedRaw = if (alignedSize == rawPcm.size) rawPcm else rawPcm.copyOf(alignedSize)
                        val sortedMarkers = synchronized(utterance.markers) {
                            utterance.markers.sortedBy { it.frame }
                        }

                        val localProc = ChunkPostProcessor().apply { restoreState(chunkStartState) }
                        val processed = localProc.process(
                            pcmData = alignedRaw,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            wordMarkers = sortedMarkers,
                            speechRate = chunkSpeechRate,
                            spokenTextLength = liveChunk.spokenText.length,
                            fallbackTimebase = initialFallbackTimebase,
                        )

                        val savedBuffer = synchronized(stateLock) {
                            if (generationCounter.get() != gen) {
                                null
                            } else {
                                markerTimebaseState.recordChunkClassification(
                                    classification = processed.markerTimebaseClassification,
                                    speechRate = chunkSpeechRate,
                                    hasMarkers = sortedMarkers.isNotEmpty(),
                                )
                                postProcessor.restoreState(localProc.snapshotState())
                                val resolvedIdx = resolveChunkIndexLocked(chunkKey)
                                if (resolvedIdx != null) {
                                    val buf = SentenceAudioBuffer(
                                        sentenceIndex = resolvedIdx,
                                        sampleRateHz = sampleRate,
                                        audioEncoding = encoding,
                                        channelCount = channels,
                                        pcmData = processed.pcmData,
                                        wordMarkers = processed.wordMarkers,
                                    )
                                    bufferModel.put(buf)
                                    buf
                                } else {
                                    null
                                }
                            }
                        }
                        completedBuffer = savedBuffer
                        coldDspGate.complete(Unit)

                        platform.logDebug(
                            TAG,
                            "cold chunk $liveIdx done: streamedPcmBytes=$streamedPcmBytes " +
                                "wavBytes=${wav?.dataSize} pcmBytes=${processed.pcmData.size} " +
                                "trimLead=${processed.trimmedLeadingFrames} trimTail=${processed.trimmedTrailingFrames} " +
                                "gain=${"%.2f".format(processed.appliedGain)}",
                        )

                        if (wroteLiveAudio.get() && streamingTimelineAppended.get()) {
                            val finalTrackEnd = synchronized(audioTrackLock) { trackFrameTracker.cumulativeWrittenFramesLong }
                            audioTimeline.finalizeStreamingSpeech(
                                chunkKey = chunkKey,
                                finalizedBuffer = savedBuffer,
                                finalTrackEndFrame = finalTrackEnd,
                                finalTotalFrames = streamedLiveFrames,
                            )
                            return@withContext if (generationCounter.get() == gen) {
                                ColdChunkOutcome.Completed(producedAudio = true)
                            } else {
                                ColdChunkOutcome.Failed
                            }
                        }

                        if (ColdChunkDoneDecision.shouldFallbackToBufferedWrite(
                                wroteLiveAudio = wroteLiveAudio.get(),
                                streamingTimelineAppended = streamingTimelineAppended.get(),
                                processedPcmNotEmpty = processed.pcmData.isNotEmpty(),
                                hasSavedBuffer = savedBuffer != null,
                            ) && savedBuffer != null
                        ) {
                            return@withContext when (
                                writeBufferedChunkToTrack(
                                    gen = gen,
                                    chunkKey = chunkKey,
                                    buffer = savedBuffer,
                                    startByteOffset = 0,
                                    totalSegments = totalSegments,
                                    allowInitialCursorUpdate = allowInitialCursorUpdate,
                                )
                            ) {
                                BufferedWriteOutcome.Played -> ColdChunkOutcome.Completed(producedAudio = true)
                                BufferedWriteOutcome.Empty -> ColdChunkOutcome.Completed(producedAudio = false)
                                BufferedWriteOutcome.Failed -> ColdChunkOutcome.Failed
                            }
                        }
                        if (generationCounter.get() != gen) {
                            return@withContext ColdChunkOutcome.Failed
                        }
                        if (savedBuffer == null && synchronized(stateLock) { resolveChunkIndexLocked(chunkKey) == null }) {
                            return@withContext ColdChunkOutcome.DroppedByRemap
                        }
                        return@withContext ColdChunkOutcome.Completed(producedAudio = false)
                    }
                    is SynthEvent.Error -> {
                        if (event.code == TtsStatusCodes.ERROR_SERVICE || event.code == TtsStatusCodes.ERROR) {
                            bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                        }
                        if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                            transitionIfGen(
                                gen = gen,
                                action = PlaybackAction.Fail("TTS error (code=${event.code})"),
                            )
                        }
                        return@withContext ColdChunkOutcome.Failed
                    }
                    is SynthEvent.Stopped -> {
                        return@withContext ColdChunkOutcome.Failed
                    }
                }
            }
            return@withContext ColdChunkOutcome.Failed
        } finally {
            coldDspGate.complete(Unit)
            utteranceRouter.remove(utteranceId)
            runCatching { tempFile.delete() }.let { }
            synchronized(stateLock) {
                if (activeColdDspGate === coldDspGate) {
                    activeColdDspGate = null
                }
                val currentKey = inFlightSyntheses.entries
                    .firstOrNull { it.value.deferred === coldDeferred }
                    ?.key
                if (currentKey != null) {
                    inFlightSyntheses.remove(currentKey)
                    bufferModel.clearInFlight(currentKey)
                } else if (generationCounter.get() == gen) {
                    val cleanupIdx = resolveChunkIndexLocked(chunkKey)
                    if (cleanupIdx != null && cleanupIdx !in inFlightSyntheses) {
                        bufferModel.clearInFlight(cleanupIdx)
                    }
                }
            }
            coldDeferred.complete(completedBuffer)
        }
    }

    private suspend fun synthesizeChunkToBuffer(
        gen: Long,
        chunk: SynthChunk,
        utteranceId: String,
        priorDspGate: CompletableDeferred<Unit>?,
    ): SentenceAudioBuffer? = withContext(platform.ioDispatcher) {
        if (generationCounter.get() != gen) return@withContext null
        if (chunk.spokenText.isBlank()) {
            return@withContext SentenceAudioBuffer(
                sentenceIndex = chunk.chunkIndex,
                sampleRateHz = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = WavAudioUtils.DEFAULT_CHANNEL_COUNT,
                pcmData = ByteArray(0),
                wordMarkers = emptyList(),
            )
        }

        val engine = bindCoordinator.ensureBound(enginePackage)?.instance ?: return@withContext null
        val tempFile = platform.createTempWavFile("ttsreader_la_") ?: return@withContext null

        val utterance = ActiveUtterance(spokenText = chunk.spokenText, isLookahead = true)
        utteranceRouter.register(utteranceId, utterance)
        val chunkSpeechRate = synchronized(stateLock) { speechRate }

        val pcmAccumulator = ByteArrayOutputStream()
        val preFormatBuffer = ByteArrayOutputStream()
        var formatKnown = false
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        var streamedPcmBytes = 0L

        try {
            when (
                val submitResult = submitSynthesizeToFile(
                    engine = engine,
                    text = chunk.spokenText,
                    outFile = tempFile,
                    utteranceId = utteranceId,
                    expectedGen = gen,
                    utterance = utterance,
                )
            ) {
                SubmitSynthResult.Cancelled,
                SubmitSynthResult.StaleBinding,
                -> return@withContext null
                is SubmitSynthResult.Submitted -> {
                    if (submitResult.status != TtsStatusCodes.SUCCESS) {
                        if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                            bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                        }
                        return@withContext null
                    }
                }
            }

            while (coroutineContext.isActive && generationCounter.get() == gen && !utterance.cancelled.get()) {
                val event = utterance.queue.poll(platform.synthPollTimeoutMs, TimeUnit.MILLISECONDS)
                if (event == null) {
                    if (generationCounter.get() == gen && !utterance.cancelled.get()) {
                        bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                    }
                    return@withContext null
                }
                when (event) {
                    is SynthEvent.Begin -> {
                        formatKnown = true
                        sampleRate = event.sampleRateHz
                        encoding = event.audioEncoding
                        channels = event.channelCount
                        if (preFormatBuffer.size() > 0) {
                            val buffered = preFormatBuffer.toByteArray()
                            preFormatBuffer.reset()
                            streamedPcmBytes += buffered.size.toLong()
                            pcmAccumulator.write(buffered)
                        }
                    }
                    is SynthEvent.Chunk -> {
                        if (!formatKnown) {
                            preFormatBuffer.write(event.pcm)
                            val preBytes = preFormatBuffer.toByteArray()
                            val headerWav = if (preBytes.size >= 44 &&
                                preBytes[0] == 'R'.code.toByte() &&
                                preBytes[1] == 'I'.code.toByte() &&
                                preBytes[2] == 'F'.code.toByte() &&
                                preBytes[3] == 'F'.code.toByte()
                            ) {
                                WavAudioUtils.parseWavBytes(preBytes)
                            } else {
                                null
                            }
                            if (headerWav != null) {
                                formatKnown = true
                                preFormatBuffer.reset()
                                sampleRate = headerWav.sampleRateHz
                                encoding = headerWav.audioEncoding
                                channels = headerWav.channelCount
                                val dataStart = headerWav.dataOffset.toInt().coerceIn(0, preBytes.size)
                                val pcmOnly = preBytes.copyOfRange(dataStart, preBytes.size)
                                if (pcmOnly.isNotEmpty()) {
                                    streamedPcmBytes += pcmOnly.size.toLong()
                                    pcmAccumulator.write(pcmOnly)
                                }
                            }
                        } else {
                            streamedPcmBytes += event.pcm.size.toLong()
                            pcmAccumulator.write(event.pcm)
                        }
                    }
                    is SynthEvent.Done -> {
                        val wav = WavAudioUtils.parseWavFile(tempFile)
                        if (!formatKnown) {
                            formatKnown = true
                            sampleRate = wav?.sampleRateHz ?: sampleRate
                            encoding = wav?.audioEncoding ?: encoding
                            channels = wav?.channelCount ?: channels
                            if (preFormatBuffer.size() > 0) {
                                val preBytes = preFormatBuffer.toByteArray()
                                preFormatBuffer.reset()
                                val preWav = WavAudioUtils.parseWavBytes(preBytes)
                                val pcmPre = if (preWav != null) {
                                    preBytes.copyOfRange(
                                        preWav.dataOffset.toInt().coerceIn(0, preBytes.size),
                                        preBytes.size,
                                    )
                                } else {
                                    preBytes
                                }
                                if (pcmPre.isNotEmpty()) {
                                    streamedPcmBytes += pcmPre.size.toLong()
                                    pcmAccumulator.write(pcmPre)
                                }
                            }
                        }
                        if (wav != null && wav.dataSize > streamedPcmBytes) {
                            sampleRate = wav.sampleRateHz
                            encoding = wav.audioEncoding
                            channels = wav.channelCount
                            readTailBytes(tempFile, wav.dataOffset + streamedPcmBytes, wav.dataSize - streamedPcmBytes) { buf, len ->
                                pcmAccumulator.write(buf, 0, len)
                            }
                        }

                        // Wait for cold chunk DSP commit before running postProcessor to preserve sequential continuity.
                        priorDspGate?.await()
                        val (startSnapshot, fallbackTimebase) = synchronized(stateLock) {
                            if (!coroutineContext.isActive || generationCounter.get() != gen) return@withContext null
                            postProcessor.snapshotState() to markerTimebaseState.fallbackTimebase(chunkSpeechRate)
                        }

                        val rawPcm = pcmAccumulator.toByteArray()
                        val bpf = WavAudioUtils.bytesPerFrame(encoding, channels).coerceAtLeast(1)
                        val alignedSize = WavAudioUtils.alignedByteLength(rawPcm.size, bpf)
                        val alignedRaw = if (alignedSize == rawPcm.size) rawPcm else rawPcm.copyOf(alignedSize)
                        val sortedMarkers = synchronized(utterance.markers) {
                            utterance.markers.sortedBy { it.frame }
                        }
                        val localProc = ChunkPostProcessor().apply { restoreState(startSnapshot) }
                        val processed = localProc.process(
                            pcmData = alignedRaw,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            wordMarkers = sortedMarkers,
                            speechRate = chunkSpeechRate,
                            spokenTextLength = chunk.spokenText.length,
                            fallbackTimebase = fallbackTimebase,
                        )
                        val committed = synchronized(stateLock) {
                            if (!coroutineContext.isActive || generationCounter.get() != gen) {
                                false
                            } else {
                                postProcessor.restoreState(localProc.snapshotState())
                                markerTimebaseState.recordChunkClassification(
                                    classification = processed.markerTimebaseClassification,
                                    speechRate = chunkSpeechRate,
                                    hasMarkers = sortedMarkers.isNotEmpty(),
                                )
                                true
                            }
                        }
                        if (!committed) return@withContext null
                        return@withContext SentenceAudioBuffer(
                            sentenceIndex = chunk.chunkIndex,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            pcmData = processed.pcmData,
                            wordMarkers = processed.wordMarkers,
                        )
                    }
                    is SynthEvent.Error -> {
                        if (event.code == TtsStatusCodes.ERROR_SERVICE || event.code == TtsStatusCodes.ERROR) {
                            bindCoordinator.invalidateIfMatches(expectedInstance = engine)
                        }
                        return@withContext null
                    }
                    is SynthEvent.Stopped -> return@withContext null
                }
            }
            return@withContext null
        } finally {
            utteranceRouter.remove(utteranceId)
            runCatching { tempFile.delete() }.let { }
        }
    }

    private suspend fun submitSynthesizeToFile(
        engine: TtsBindingHandle,
        text: String,
        outFile: File,
        utteranceId: String,
        expectedGen: Long,
        utterance: ActiveUtterance,
    ): SubmitSynthResult = withContext(platform.mainDispatcher) {
        if (!PauseSynthesisGuard.shouldSubmitSynthesis(
                expectedGen = expectedGen,
                currentGen = generationCounter.get(),
                isUtteranceCancelled = utterance.cancelled.get(),
            )
        ) {
            return@withContext SubmitSynthResult.Cancelled
        }
        val wantedVoice = voiceName
        val wantedPkg = enginePackage
        val rate = speechRate
        val pitchVal = pitch
        synchronized(ttsLock) {
            if (!PauseSynthesisGuard.shouldSubmitSynthesis(
                    expectedGen = expectedGen,
                    currentGen = generationCounter.get(),
                    isUtteranceCancelled = utterance.cancelled.get(),
                )
            ) {
                return@withContext SubmitSynthResult.Cancelled
            }
            if (bindCoordinator.currentBoundInstanceLocked() !== engine) {
                return@withContext SubmitSynthResult.StaleBinding
            }
            val status = runCatching {
                engine.synthesizeToFile(
                    text = text,
                    outFile = outFile,
                    utteranceId = utteranceId,
                    voiceName = wantedVoice,
                    enginePackage = wantedPkg,
                    speechRate = rate,
                    pitch = pitchVal,
                )
            }.getOrDefault(TtsStatusCodes.ERROR)
            val isFirstOnBound = if (status == TtsStatusCodes.SUCCESS) {
                bindCoordinator.markFirstUtteranceSubmittedLocked(engine)
            } else {
                false
            }
            SubmitSynthResult.Submitted(status = status, isFirstUtteranceOnBound = isFirstOnBound)
        }
    }

    private suspend fun obtainAudioTrack(
        gen: Long,
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): AudioTrackHandle? {
        val (existingToDrain, drainEndFrames, drainSampleRateHz) = synchronized(audioTrackLock) {
            if (generationCounter.get() != gen) return null
            val existing = audioTrack
            if (existing != null &&
                trackSampleRate == sampleRateHz &&
                trackEncoding == audioEncoding &&
                trackChannels == channelCount &&
                existing.isInitialized
            ) {
                if (!trackFrameTracker.activateGeneration(gen)) return null
                acousticClockTracker.configure(sampleRateHz)
                return existing
            }
            Triple(existing, activePlayWrittenTrackHead, trackSampleRate)
        }

        if (existingToDrain != null) {
            drainAndReleaseAudioTrack(gen, drainEndFrames, drainSampleRateHz)
        }
        if (generationCounter.get() != gen) return null

        val created = platform.createAudioTrack(sampleRateHz, audioEncoding, channelCount) ?: return null

        val published = synchronized(audioTrackLock) {
            if (generationCounter.get() != gen) {
                false
            } else {
                audioTrack = created
                trackSampleRate = sampleRateHz
                trackEncoding = audioEncoding
                trackChannels = channelCount
                lastRoutedDeviceType = 0
                trackFrameTracker.reset(gen)
                acousticClockTracker.configure(sampleRateHz)
                acousticClockTracker.resetForSeekOrFlush(0L, System.nanoTime())
                audioTimeline.clear()
                activePlayWrittenTrackHead = 0L
                true
            }
        }
        if (!published) {
            created.release()
            return null
        }
        return created
    }

    private suspend fun drainAndReleaseAudioTrack(
        gen: Long,
        expectedEndFrames: Long,
        sampleRateHz: Int,
        onBeforeRelease: (suspend () -> Unit)? = null,
    ) {
        if (generationCounter.get() != gen) return
        val (track, lockSampleRate, initialDeviceType) = synchronized(audioTrackLock) {
            if (generationCounter.get() != gen) return
            val currentTrack = audioTrack ?: return
            drainingGeneration = gen
            val routedNow = if (currentTrack.isInitialized) {
                currentTrack.readRoutedDeviceType()
            } else {
                0
            }
            val resolvedInitial = if (routedNow != 0) {
                lastRoutedDeviceType = routedNow
                routedNow
            } else {
                lastRoutedDeviceType
            }
            Triple(currentTrack, trackSampleRate, resolvedInitial)
        }
        val sr = (if (sampleRateHz > 0) sampleRateHz else lockSampleRate).coerceAtLeast(8_000)
        val drainDeviceTracker = DrainDeviceTracker(
            acousticClockTracker = acousticClockTracker,
            initialDeviceType = initialDeviceType,
        )

        try {
            AudioTrackDrainHelper.drain(
                gen = gen,
                expectedEndFrames = expectedEndFrames,
                sampleRateHz = sr,
                defaultHalDrainMs = DEFAULT_HAL_DRAIN_MS,
                maxHalDrainMs = MAX_HAL_DRAIN_MS,
                currentGen = { generationCounter.get() },
                nowMs = { System.currentTimeMillis() },
                stopTrack = {
                    synchronized(audioTrackLock) {
                        if (audioTrack === track &&
                            generationCounter.get() == gen &&
                            track.isInitialized &&
                            track.isPlaying
                        ) {
                            track.stop()
                        }
                    }
                },
                readHead = {
                    if (!track.isInitialized) {
                        expectedEndFrames
                    } else {
                        track.readPlaybackHeadUnsigned(expectedEndFrames)
                    }
                },
                readDeviceLatencyInfo = {
                    val routedNow = synchronized(audioTrackLock) {
                        if (audioTrack === track && track.isInitialized) {
                            track.readRoutedDeviceType()
                        } else {
                            0
                        }
                    }
                    if (routedNow != 0) {
                        lastRoutedDeviceType = routedNow
                    }
                    drainDeviceTracker.currentLatencyInfo(routedNow)
                },
                sleepMs = { ms -> delay(ms) },
                onBeforeRelease = {
                    if (generationCounter.get() == gen) {
                        onBeforeRelease?.invoke()
                    }
                },
                releaseTrackIfSameGen = {
                    synchronized(audioTrackLock) {
                        if (generationCounter.get() != gen) return@synchronized
                        if (audioTrack === track) {
                            track.release()
                            audioTrack = null
                            trackSampleRate = 0
                            trackEncoding = 0
                            trackChannels = 0
                            lastRoutedDeviceType = 0
                            trackFrameTracker.reset(gen)
                            acousticClockTracker.resetForSeekOrFlush(0L, System.nanoTime())
                            audioTimeline.clear()
                            activePlayWrittenTrackHead = 0L
                        }
                    }
                },
            )
        } finally {
            synchronized(audioTrackLock) {
                if (drainingGeneration == gen) {
                    drainingGeneration = -1L
                }
            }
        }
    }

    private fun releaseAudioTrackImmediate() {
        synchronized(audioTrackLock) {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
            audioTrack = null
            trackSampleRate = 0
            trackEncoding = 0
            trackChannels = 0
            lastRoutedDeviceType = 0
            drainingGeneration = -1L
            trackFrameTracker.reset(generationCounter.get())
            acousticClockTracker.resetForSeekOrFlush(0L, System.nanoTime())
            audioTimeline.clear()
            activePlayWrittenTrackHead = 0L
        }
    }

    private fun writeSliceToTrack(
        track: AudioTrackHandle,
        data: ByteArray,
        startOffset: Int,
        length: Int,
        gen: Long,
    ): Int {
        var writtenTotal = 0
        var offset = startOffset
        val endOffset = startOffset + length
        while (offset < endOffset && generationCounter.get() == gen) {
            val written = track.writeBlocking(data, offset, endOffset - offset)
            if (written <= 0) break
            offset += written
            writtenTotal += written
        }
        return writtenTotal
    }

    private fun readTailBytes(
        file: File,
        startOffset: Long,
        byteCount: Long,
        onChunk: (ByteArray, Int) -> Unit,
    ) {
        if (byteCount <= 0L) return
        val buf = ByteArray(16_384)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            var remaining = byteCount
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                onChunk(buf, read)
                remaining -= read.toLong()
            }
        }
    }

    companion object {
        private const val TAG = "TtsLookaheadEngine"
        private const val DEFAULT_HAL_DRAIN_MS = 350L
        private const val MAX_HAL_DRAIN_MS = 1_500L
    }
}

internal class LookaheadJobController(
    private val lock: Any = Any(),
) {
    private var lookaheadJob: Job? = null
    private var lookaheadJobGen: Long = -1L

    fun currentGen(): Long = synchronized(lock) { lookaheadJobGen }

    fun cancelAndClear(): Job? = synchronized(lock) {
        val prev = lookaheadJob
        lookaheadJob = null
        lookaheadJobGen = -1L
        prev
    }

    fun cancelIfGen(gen: Long): Job? = synchronized(lock) {
        if (lookaheadJobGen != gen) return null
        val prev = lookaheadJob
        lookaheadJob = null
        lookaheadJobGen = -1L
        prev
    }

    fun ensureRunning(
        gen: Long,
        currentGen: () -> Long,
        launchJob: () -> Job,
    ): Boolean {
        val oldToCancel: Job?
        val started = synchronized(lock) {
            if (currentGen() != gen) return false
            if (lookaheadJobGen == gen && lookaheadJob?.isActive == true) {
                return false
            }
            oldToCancel = lookaheadJob
            lookaheadJobGen = gen
            lookaheadJob = launchJob()
            true
        }
        oldToCancel?.cancel()
        return started
    }

    fun onJobFinished(gen: Long) {
        synchronized(lock) {
            if (lookaheadJobGen == gen) {
                lookaheadJob = null
                lookaheadJobGen = -1L
            }
        }
    }
}

internal object NextChunkResolver {
    sealed interface PostAwaitResolution {
        data class PlayChunk(val chunkIndex: Int) : PostAwaitResolution
        data object EndOfDocument : PostAwaitResolution
    }

    sealed interface PostPauseStep {
        data class PlayChunk(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val chunkKey: ChunkMatchKey,
            val offsetInChunk: Int,
            val totalSegments: Int,
            val cachedBuffer: SentenceAudioBuffer?,
            val existingInFlight: TtsLookaheadEngine.InFlightSynthesis?,
        ) : PostPauseStep

        data object EndOfDocument : PostPauseStep
    }

    sealed interface PostAwaitStep {
        data class PlayChunk(
            val chunkIndex: Int,
            val chunk: SynthChunk,
            val chunkKey: ChunkMatchKey,
            val offsetInChunk: Int,
            val totalSegments: Int,
            val readyBuffer: SentenceAudioBuffer?,
            val existingInFlight: TtsLookaheadEngine.InFlightSynthesis?,
        ) : PostAwaitStep

        data object EndOfDocument : PostAwaitStep
    }

    sealed interface ColdStartTarget {
        data class StartCold(val chunkIndex: Int) : ColdStartTarget
        data class AlreadyBuffered(
            val chunkIndex: Int,
            val buffer: SentenceAudioBuffer,
        ) : ColdStartTarget
        data class AlreadyInFlight(
            val chunkIndex: Int,
            val existingInFlight: TtsLookaheadEngine.InFlightSynthesis,
        ) : ColdStartTarget
        data object Dropped : ColdStartTarget
        data object StaleGeneration : ColdStartTarget
    }

    fun resolveNextChunkIndex(
        chunks: List<SynthChunk>,
        chunkKeys: List<ChunkMatchKey>,
        previousFedChunk: SynthChunk?,
        previousFedChunkKey: ChunkMatchKey?,
        currentChunkIndex: Int,
    ): Int {
        val prevIdx = previousFedChunkKey?.let { chunkKeys.indexOf(it) } ?: -1
        if (prevIdx >= 0) return prevIdx + 1

        val prevBlock = previousFedChunk?.blockIndex
        if (prevBlock != null) {
            val afterBlock = chunks.indexOfFirst { it.blockIndex > prevBlock }
            return if (afterBlock >= 0) afterBlock else chunks.size
        }
        return (currentChunkIndex + 1).coerceAtLeast(0)
    }

    fun resolvePostAwait(
        chunks: List<SynthChunk>,
        chunkKeys: List<ChunkMatchKey>,
        awaitedChunk: SynthChunk,
        awaitedChunkKey: ChunkMatchKey,
        currentChunkIndex: Int,
        isFirstChunk: Boolean,
    ): PostAwaitResolution {
        val exactIdx = chunkKeys.indexOf(awaitedChunkKey)
        if (exactIdx >= 0) {
            return PostAwaitResolution.PlayChunk(exactIdx)
        }
        val resolvedIdx = if (isFirstChunk) {
            currentChunkIndex.coerceIn(0, (chunks.size - 1).coerceAtLeast(0))
        } else {
            resolveNextChunkIndex(
                chunks = chunks,
                chunkKeys = chunkKeys,
                previousFedChunk = awaitedChunk,
                previousFedChunkKey = awaitedChunkKey,
                currentChunkIndex = currentChunkIndex,
            )
        }
        return if (resolvedIdx >= chunks.size) {
            PostAwaitResolution.EndOfDocument
        } else {
            PostAwaitResolution.PlayChunk(resolvedIdx)
        }
    }

    fun resolvePostPauseStep(
        gen: Long,
        chunks: List<SynthChunk>,
        chunkKeys: List<ChunkMatchKey>,
        pausedChunk: SynthChunk,
        pausedChunkKey: ChunkMatchKey,
        isFirstChunk: Boolean,
        currentChunkIndex: Int,
        currentByteOffset: Int,
        totalSegments: Int,
        bufferModel: LookaheadBufferModel,
        inFlightSyntheses: Map<Int, TtsLookaheadEngine.InFlightSynthesis>,
    ): PostPauseStep {
        return when (
            val resolution = resolvePostAwait(
                chunks = chunks,
                chunkKeys = chunkKeys,
                awaitedChunk = pausedChunk,
                awaitedChunkKey = pausedChunkKey,
                currentChunkIndex = currentChunkIndex,
                isFirstChunk = isFirstChunk,
            )
        ) {
            PostAwaitResolution.EndOfDocument -> PostPauseStep.EndOfDocument
            is PostAwaitResolution.PlayChunk -> {
                val resolvedIdx = resolution.chunkIndex
                val resolvedChunk = chunks.getOrNull(resolvedIdx) ?: return PostPauseStep.EndOfDocument
                val resolvedKey = chunkKeys.getOrNull(resolvedIdx) ?: return PostPauseStep.EndOfDocument
                val resolvedOffset = if (isFirstChunk) currentByteOffset.coerceAtLeast(0) else 0
                val cached = bufferModel.get(resolvedIdx)
                val existingInFlight = inFlightSyntheses[resolvedIdx]?.takeIf {
                    it.gen == gen && it.chunkKey == resolvedKey
                }
                PostPauseStep.PlayChunk(
                    chunkIndex = resolvedIdx,
                    chunk = resolvedChunk,
                    chunkKey = resolvedKey,
                    offsetInChunk = resolvedOffset,
                    totalSegments = totalSegments,
                    cachedBuffer = cached,
                    existingInFlight = existingInFlight,
                )
            }
        }
    }

    fun resolvePostAwaitStep(
        gen: Long,
        chunks: List<SynthChunk>,
        chunkKeys: List<ChunkMatchKey>,
        awaitedChunk: SynthChunk,
        awaitedChunkKey: ChunkMatchKey,
        awaitedBuffer: SentenceAudioBuffer?,
        isFirstChunk: Boolean,
        currentChunkIndex: Int,
        currentByteOffset: Int,
        totalSegments: Int,
        bufferModel: LookaheadBufferModel,
        inFlightSyntheses: Map<Int, TtsLookaheadEngine.InFlightSynthesis>,
    ): PostAwaitStep {
        return when (
            val resolution = resolvePostAwait(
                chunks = chunks,
                chunkKeys = chunkKeys,
                awaitedChunk = awaitedChunk,
                awaitedChunkKey = awaitedChunkKey,
                currentChunkIndex = currentChunkIndex,
                isFirstChunk = isFirstChunk,
            )
        ) {
            PostAwaitResolution.EndOfDocument -> PostAwaitStep.EndOfDocument
            is PostAwaitResolution.PlayChunk -> {
                val resolvedIdx = resolution.chunkIndex
                val resolvedChunk = chunks.getOrNull(resolvedIdx) ?: return PostAwaitStep.EndOfDocument
                val resolvedKey = chunkKeys.getOrNull(resolvedIdx) ?: return PostAwaitStep.EndOfDocument
                val resolvedOffset = if (isFirstChunk) currentByteOffset.coerceAtLeast(0) else 0
                val awaitedMatchesResolved = awaitedBuffer != null && resolvedKey == awaitedChunkKey
                val readyBuffer = if (awaitedMatchesResolved) {
                    awaitedBuffer
                } else {
                    bufferModel.get(resolvedIdx)
                }
                val existingInFlight = if (readyBuffer == null) {
                    inFlightSyntheses[resolvedIdx]?.takeIf {
                        it.gen == gen && it.chunkKey == resolvedKey
                    }
                } else {
                    null
                }
                PostAwaitStep.PlayChunk(
                    chunkIndex = resolvedIdx,
                    chunk = resolvedChunk,
                    chunkKey = resolvedKey,
                    offsetInChunk = resolvedOffset,
                    totalSegments = totalSegments,
                    readyBuffer = readyBuffer,
                    existingInFlight = existingInFlight,
                )
            }
        }
    }

    fun resolveColdStartTarget(
        expectedGen: Long,
        currentGen: Long,
        chunks: List<SynthChunk>,
        chunkKeys: List<ChunkMatchKey>,
        chunkKey: ChunkMatchKey,
        bufferModel: LookaheadBufferModel,
        inFlightSyntheses: Map<Int, TtsLookaheadEngine.InFlightSynthesis>,
    ): ColdStartTarget {
        if (currentGen != expectedGen) return ColdStartTarget.StaleGeneration
        val liveIdx = chunkKeys.indexOf(chunkKey)
        if (liveIdx < 0 || liveIdx >= chunks.size) return ColdStartTarget.Dropped
        val existingBuffer = bufferModel.get(liveIdx)
        if (existingBuffer != null) {
            return ColdStartTarget.AlreadyBuffered(liveIdx, existingBuffer)
        }
        val existingInFlight = inFlightSyntheses[liveIdx]?.takeIf {
            it.gen == expectedGen && it.chunkKey == chunkKey
        }
        if (existingInFlight != null) {
            return ColdStartTarget.AlreadyInFlight(liveIdx, existingInFlight)
        }
        return ColdStartTarget.StartCold(liveIdx)
    }
}

internal object ColdChunkDoneDecision {
    fun shouldStreamTailAndFinishSession(wroteLiveAudio: Boolean): Boolean = wroteLiveAudio

    fun shouldFallbackToBufferedWrite(
        wroteLiveAudio: Boolean,
        streamingTimelineAppended: Boolean,
        processedPcmNotEmpty: Boolean,
        hasSavedBuffer: Boolean,
    ): Boolean = !wroteLiveAudio && !streamingTimelineAppended && processedPcmNotEmpty && hasSavedBuffer
}

internal object PauseSynthesisGuard {
    fun shouldSubmitSynthesis(
        expectedGen: Long,
        currentGen: Long,
        isUtteranceCancelled: Boolean,
    ): Boolean = expectedGen == currentGen && !isUtteranceCancelled

    fun shouldStopTtsOnPause(
        pausedGen: Long,
        currentGen: Long,
    ): Boolean = pausedGen == currentGen

    fun launchPauseStop(
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher,
        ttsLock: Any,
        pausedGen: Long,
        currentGen: () -> Long,
        stopTts: () -> Unit,
    ): Job = scope.launch(ioDispatcher) {
        synchronized(ttsLock) {
            if (shouldStopTtsOnPause(pausedGen = pausedGen, currentGen = currentGen())) {
                stopTts()
            }
        }
    }
}

internal class DrainDeviceTracker(
    private val acousticClockTracker: AcousticClockTracker,
    initialDeviceType: Int,
) {
    @Volatile
    private var cachedDeviceType: Int = initialDeviceType

    fun currentDeviceType(routedNow: Int): Int {
        if (routedNow != 0) {
            cachedDeviceType = routedNow
        }
        return cachedDeviceType
    }

    fun currentLatencyInfo(routedNow: Int): AudioTrackDrainHelper.DeviceLatencyInfo {
        val deviceType = currentDeviceType(routedNow)
        return AudioTrackDrainHelper.DeviceLatencyInfo(
            latencyMs = acousticClockTracker.currentLatencyMs(deviceType),
            isCalibrated = acousticClockTracker.hasLockedTimestampLatency(),
            isBluetooth = AudioDeviceLatency.isBluetoothType(deviceType),
        )
    }
}

internal object AudioTrackDrainHelper {
    const val HEAD_STALL_TIMEOUT_MS = 1_000L
    const val HEAD_POLL_INTERVAL_MS = 20L
    const val TAIL_POLL_INTERVAL_MS = 25L
    const val CALIBRATED_TAIL_SAFETY_MARGIN_MS = 120L
    const val UNCALIBRATED_LOCAL_DRAIN_MS = 400L
    const val UNCALIBRATED_BLUETOOTH_DRAIN_MS = 650L
    const val UNCALIBRATED_TAIL_SAFETY_MARGIN_MS = 250L

    data class DeviceLatencyInfo(
        val latencyMs: Long,
        val isCalibrated: Boolean,
        val isBluetooth: Boolean,
    )

    enum class DrainOutcome {
        COMPLETED,
        HEAD_STALLED,
        DEADLINE_TIMEOUT,
        ABORTED_STALE_GEN,
    }

    fun computeHeadWaitDeadlineMs(
        nowMs: Long,
        initialHead: Long,
        expectedEndFrames: Long,
        sampleRateHz: Int,
        maxHalDrainMs: Long,
    ): Long {
        val sr = sampleRateHz.coerceAtLeast(8_000).toLong()
        val remainingFrames = (expectedEndFrames - initialHead).coerceAtLeast(0L)
        val expectedDurationMs = (remainingFrames * 1_000L) / sr
        return nowMs + expectedDurationMs + maxHalDrainMs
    }

    fun computeTailWaitMs(
        defaultHalDrainMs: Long,
        maxHalDrainMs: Long,
        deviceLatencyMs: Long,
        isLatencyCalibrated: Boolean = true,
        isBluetooth: Boolean = false,
    ): Long {
        val baseWait = if (isLatencyCalibrated) {
            maxOf(defaultHalDrainMs, deviceLatencyMs + CALIBRATED_TAIL_SAFETY_MARGIN_MS)
        } else {
            val uncalibratedFloor = if (isBluetooth) {
                UNCALIBRATED_BLUETOOTH_DRAIN_MS
            } else {
                UNCALIBRATED_LOCAL_DRAIN_MS
            }
            maxOf(defaultHalDrainMs, uncalibratedFloor, deviceLatencyMs + UNCALIBRATED_TAIL_SAFETY_MARGIN_MS)
        }
        return baseWait.coerceAtMost(maxHalDrainMs)
    }

    suspend fun drain(
        gen: Long,
        expectedEndFrames: Long,
        sampleRateHz: Int,
        defaultHalDrainMs: Long,
        maxHalDrainMs: Long,
        currentGen: () -> Long,
        nowMs: () -> Long,
        stopTrack: () -> Unit,
        readHead: () -> Long,
        readDeviceLatencyInfo: () -> DeviceLatencyInfo,
        sleepMs: suspend (Long) -> Unit,
        onBeforeRelease: suspend () -> Unit,
        releaseTrackIfSameGen: () -> Unit,
    ): DrainOutcome {
        if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN

        stopTrack()
        if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN

        val startMs = nowMs()
        var lastHead = readHead()
        var lastAdvanceMs = startMs
        val deadlineMs = computeHeadWaitDeadlineMs(
            nowMs = startMs,
            initialHead = lastHead,
            expectedEndFrames = expectedEndFrames,
            sampleRateHz = sampleRateHz,
            maxHalDrainMs = maxHalDrainMs,
        )

        var exitReason = DrainOutcome.COMPLETED
        while (currentGen() == gen && lastHead < expectedEndFrames) {
            val t = nowMs()
            if (t >= deadlineMs) {
                exitReason = DrainOutcome.DEADLINE_TIMEOUT
                break
            }
            if (t - lastAdvanceMs >= HEAD_STALL_TIMEOUT_MS) {
                exitReason = DrainOutcome.HEAD_STALLED
                break
            }
            sleepMs(HEAD_POLL_INTERVAL_MS)
            if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN
            val currentHead = readHead()
            if (currentHead > lastHead) {
                lastHead = currentHead
                lastAdvanceMs = nowMs()
            }
        }

        if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN

        val latencyInfo = readDeviceLatencyInfo()
        val tailWaitMs = computeTailWaitMs(
            defaultHalDrainMs = defaultHalDrainMs,
            maxHalDrainMs = maxHalDrainMs,
            deviceLatencyMs = latencyInfo.latencyMs,
            isLatencyCalibrated = latencyInfo.isCalibrated,
            isBluetooth = latencyInfo.isBluetooth,
        )
        val tailStartMs = nowMs()
        while (currentGen() == gen) {
            val elapsed = nowMs() - tailStartMs
            if (elapsed >= tailWaitMs) break
            sleepMs(minOf(TAIL_POLL_INTERVAL_MS, tailWaitMs - elapsed))
        }

        if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN

        onBeforeRelease()
        if (currentGen() != gen) return DrainOutcome.ABORTED_STALE_GEN

        releaseTrackIfSameGen()
        return exitReason
    }
}
