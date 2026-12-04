package io.github.chenye.ttsreader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import io.github.chenye.ttsreader.model.SentenceSegment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

data class PlaybackEngineState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val currentSentenceIndex: Int = 0,
    val currentCharOffsetInSentence: Int = 0,
    val activeWordRange: IntRange? = null,
    val bufferedAheadMs: Long = 0L,
    val totalSentences: Int = 0,
    val statusError: String? = null,
)

class TtsLookaheadEngine(
    private val context: Context,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bufferModel = LookaheadBufferModel()
    private val postProcessor = ChunkPostProcessor()
    private val generationCounter = AtomicLong(0L)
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
    private var tts: TextToSpeech? = null

    @Volatile
    private var boundEnginePackage: String? = null

    @Volatile
    private var isPausedFlag = false

    @Volatile
    private var currentChunkIndex = 0

    @Volatile
    private var currentSentenceIndex = 0

    @Volatile
    private var currentByteOffset = 0

    @Volatile
    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackEncoding = 0
    private var trackChannels = 0

    @Volatile
    private var activePlayBaseHeadFrames = 0L

    @Volatile
    private var activePlayStartFrame = 0

    @Volatile
    private var activePlayWrittenFrames = 0

    @Volatile
    private var activePlayMaxFrame = 0

    @Volatile
    private var activePlayBytesPerFrame = 2

    @Volatile
    private var activePlayWrittenTrackHead = 0L

    private val trackFrameTracker = AudioTrackFrameTracker()

    private var playbackJob: Job? = null
    private var lookaheadJob: Job? = null

    private sealed interface SynthEvent {
        data class Begin(val sampleRateHz: Int, val audioEncoding: Int, val channelCount: Int) : SynthEvent
        data class Chunk(val pcm: ByteArray) : SynthEvent
        data object Done : SynthEvent
        data class Error(val code: Int) : SynthEvent
        data object Stopped : SynthEvent
    }

    private class ActiveUtterance(
        val textLength: Int,
        val isLookahead: Boolean,
        val queue: LinkedBlockingQueue<SynthEvent> = LinkedBlockingQueue(),
        val markers: MutableList<WordMarker> = Collections.synchronizedList(mutableListOf()),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private data class InFlightSynthesis(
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
    )

    private data class LiveTrackState(
        val track: AudioTrack,
        val sampleRate: Int,
        val encoding: Int,
        val channels: Int,
        val baseHeadFrames: Long,
        val streamingSession: ChunkPostProcessor.StreamingSession?,
    )

    private val activeUtterances = ConcurrentHashMap<String, ActiveUtterance>()
    private val inFlightSyntheses = mutableMapOf<Int, InFlightSynthesis>()

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onBeginSynthesis(
            utteranceId: String?,
            sampleRateInHz: Int,
            audioFormat: Int,
            channelCount: Int,
        ) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Begin(sampleRateInHz, audioFormat, channelCount))
        }

        override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
            if (audio == null || audio.isEmpty()) return
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Chunk(audio))
        }

        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            if (u.cancelled.get()) return
            val marker = WavAudioUtils.normalizeRangeStart(
                textLength = u.textLength,
                start = start,
                end = end,
                frame = frame,
            ) ?: return
            synchronized(u.markers) {
                u.markers.add(marker)
            }
        }

        override fun onDone(utteranceId: String?) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Done)
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Error(TextToSpeech.ERROR_SYNTHESIS))
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Error(errorCode))
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            val u = utteranceId?.let { activeUtterances[it] } ?: return
            u.queue.offer(SynthEvent.Stopped)
        }
    }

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
            chunks = packed
            chunkKeys = SegmentRemapper.buildChunkKeys(packed, SegmentRemapper.buildKeys(newSegments))
            currentChunkIndex = packed.indexOfFirst { it.containsSegment(idx) }.coerceAtLeast(0)
            currentSentenceIndex = idx
            currentByteOffset = 0
            isPausedFlag = false
            _state.value = PlaybackEngineState(
                isPlaying = false,
                isBuffering = false,
                currentSentenceIndex = idx,
                currentCharOffsetInSentence = 0,
                activeWordRange = null,
                bufferedAheadMs = 0L,
                totalSentences = newSegments.size,
                statusError = null,
            )
            idx
        }
        Log.d(TAG, "setDocument segments=${newSegments.size} chunks=${chunks.size} start=$clamped gen=$gen")
    }

    fun updateDocumentSegmentsPreservingPlayback(newSegments: List<SentenceSegment>) {
        val currentState = _state.value
        val wasPlaying = currentState.isPlaying
        val wasPaused = isPausedFlag

        var droppedTargetSentence: Int? = null
        var resetToEmpty = false
        var preservedActive = false
        val cancelledLookaheadUtteranceIds = mutableListOf<String>()
        val completedDeferreds = mutableListOf<CompletableDeferred<SentenceAudioBuffer?>>()

        synchronized(stateLock) {
            val oldSegments = segments
            if (oldSegments.isEmpty()) {
                segments = newSegments
                val packed = SynthChunkPacker.pack(
                    segments = newSegments,
                    startIndex = 0,
                    breathGroupEnabled = breathGroupChunkingEnabled,
                    targetChunkChars = targetChunkChars,
                )
                chunks = packed
                chunkKeys = SegmentRemapper.buildChunkKeys(packed, SegmentRemapper.buildKeys(newSegments))
                currentChunkIndex = 0
                currentSentenceIndex = 0
                currentByteOffset = 0
                _state.value = PlaybackEngineState(
                    isPlaying = false,
                    isBuffering = false,
                    currentSentenceIndex = 0,
                    currentCharOffsetInSentence = 0,
                    activeWordRange = null,
                    bufferedAheadMs = 0L,
                    totalSentences = newSegments.size,
                    statusError = null,
                )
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
                    segments = newSegments
                    droppedTargetSentence = SegmentRemapper.findNearestSurvivingNewIndex(
                        oldIndex = clampedOldSeg,
                        oldSegmentsSize = oldSegments.size,
                        oldToNewIndex = oldToNewSeg,
                    )
                } else {
                    val oldChunks = chunks
                    val oldChunkKeys = chunkKeys
                    val oldActiveChunk = oldChunks.getOrNull(currentChunkIndex)
                    val activeChunkAlreadyBufferedOrActive = oldActiveChunk != null &&
                        (bufferModel.get(currentChunkIndex) != null || wasPlaying || currentChunkIndex in inFlightSyntheses)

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
                    currentChunkIndex = newActiveChunkIdx
                    currentSentenceIndex = newActiveSeg
                    if (!activeChunkPreserved) {
                        currentByteOffset = 0
                    }

                    _state.update { cur ->
                        cur.copy(
                            currentSentenceIndex = newActiveSeg,
                            totalSentences = newSegments.size,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(newActiveChunkIdx, currentByteOffset),
                        )
                    }
                    preservedActive = true
                    Log.d(
                        TAG,
                        "updateDocumentSegmentsPreservingPlayback preserved seg=$newActiveSeg chunk=$newActiveChunkIdx " +
                            "total=${newSegments.size} chunks=${newChunks.size} buffered=${bufferModel.bufferedIndices()}",
                    )
                }
            }
        }

        for (uid in cancelledLookaheadUtteranceIds) {
            activeUtterances[uid]?.let { u ->
                u.cancelled.set(true)
                u.queue.offer(SynthEvent.Stopped)
            }
        }
        completedDeferreds.forEach { it.complete(null) }

        when {
            resetToEmpty -> setDocument(emptyList(), 0)
            preservedActive -> {
                if (wasPlaying) {
                    ensureLookaheadRunning(generationCounter.get())
                }
            }
            droppedTargetSentence != null -> {
                val target = droppedTargetSentence
                Log.d(
                    TAG,
                    "updateDocumentSegmentsPreservingPlayback active block dropped -> jumping to $target",
                )
                jumpToSentence(target, autoPlay = wasPlaying)
                if (!wasPlaying && !wasPaused) {
                    isPausedFlag = false
                }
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
        val configChanged = enginePackage != newEnginePackage ||
            voiceName != newVoiceName ||
            speechRate != newSpeechRate ||
            pitch != newPitch ||
            breathGroupChunkingEnabled != newBreathGroupChunkingEnabled ||
            targetChunkChars != newTargetChunkChars
        enginePackage = newEnginePackage
        voiceName = newVoiceName
        speechRate = newSpeechRate
        pitch = newPitch
        breathGroupChunkingEnabled = newBreathGroupChunkingEnabled
        targetChunkChars = newTargetChunkChars

        if (configChanged && segments.isNotEmpty()) {
            val wasPlaying = _state.value.isPlaying
            val keepSentenceIndex = currentSentenceIndex
            val gen = generationCounter.incrementAndGet()
            cancelJobsAndAudio()
            val targetChunkIdx = synchronized(stateLock) {
                bufferModel.clear()
                postProcessor.reset()
                val clampedSeg = keepSentenceIndex.coerceIn(0, segments.lastIndex)
                val repacked = SynthChunkPacker.pack(
                    segments = segments,
                    startIndex = clampedSeg,
                    breathGroupEnabled = newBreathGroupChunkingEnabled,
                    targetChunkChars = newTargetChunkChars,
                )
                chunks = repacked
                chunkKeys = SegmentRemapper.buildChunkKeys(repacked, SegmentRemapper.buildKeys(segments))
                val chunkIdx = repacked.indexOfFirst { it.containsSegment(clampedSeg) }.coerceAtLeast(0)
                currentChunkIndex = chunkIdx
                currentSentenceIndex = clampedSeg
                currentByteOffset = 0
                if (!wasPlaying && generationCounter.get() == gen) {
                    _state.update { cur ->
                        cur.copy(
                            currentSentenceIndex = clampedSeg,
                            currentCharOffsetInSentence = 0,
                            activeWordRange = null,
                            bufferedAheadMs = 0L,
                        )
                    }
                }
                chunkIdx
            }
            if (wasPlaying) {
                playFromChunk(targetChunkIdx, 0)
            }
        }
    }

    fun playOrResume() {
        if (segments.isEmpty() || chunks.isEmpty()) return
        if (_state.value.isPlaying) return
        if (isPausedFlag) {
            isPausedFlag = false
        }
        playFromChunk(currentChunkIndex, currentByteOffset)
    }

    fun pause() {
        if (!_state.value.isPlaying && !isPausedFlag) return
        isPausedFlag = true
        val pausedGen = generationCounter.incrementAndGet()
        clearInFlightSyntheses(cancelUtterances = true)
        playbackJob?.cancel()
        playbackJob = null

        val computedPausedOffset = synchronized(audioTrackLock) {
            val track = audioTrack
            if (track != null) {
                runCatching { track.pause() }.let { }
                val headNow = readPlaybackHeadUnsigned(track, activePlayBaseHeadFrames)
                val computed = WavAudioUtils.computePausedByteOffset(
                    playbackHeadFrames = headNow,
                    baseHeadFrames = activePlayBaseHeadFrames,
                    startFrameInSentence = activePlayStartFrame,
                    writtenFramesInSentence = activePlayWrittenFrames,
                    totalSentenceFrames = activePlayMaxFrame,
                    bytesPerFrame = activePlayBytesPerFrame,
                )
                runCatching { track.flush() }.let { }
                val headAfterFlush = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                trackFrameTracker.onTrackFlushed(headAfterFlush, pausedGen)
                activePlayWrittenTrackHead = trackFrameTracker.cumulativeWrittenFramesLong
                computed
            } else {
                null
            }
        }

        val (curChunkIdx, pausedOffset, pos) = synchronized(stateLock) {
            val chunkIdx = currentChunkIndex
            val hasBuffered = bufferModel.get(chunkIdx) != null
            val effectiveOffset = if (hasBuffered) {
                computedPausedOffset ?: currentByteOffset
            } else {
                0
            }
            currentByteOffset = effectiveOffset
            val pausedBuf = bufferModel.get(chunkIdx)
            val chunk = chunks.getOrNull(chunkIdx)
            val resolved = if (pausedBuf != null && chunk != null) {
                val frame = effectiveOffset / pausedBuf.bytesPerFrame.coerceAtLeast(1)
                chunk.resolvePlaybackPosition(pausedBuf.wordMarkers, frame, pausedBuf.totalFrames)
            } else {
                ChunkPlaybackPosition(currentSentenceIndex, 0, null)
            }
            currentSentenceIndex = resolved.segmentIndex
            _state.update { cur ->
                cur.copy(
                    isPlaying = false,
                    isBuffering = false,
                    currentSentenceIndex = resolved.segmentIndex,
                    currentCharOffsetInSentence = resolved.charOffsetInSentence,
                    activeWordRange = resolved.activeWordRange,
                    bufferedAheadMs = bufferModel.unplayedBufferedMs(chunkIdx, effectiveOffset),
                )
            }
            Triple(chunkIdx, effectiveOffset, resolved)
        }
        Log.d(TAG, "pause chunk=$curChunkIdx sentence=${pos.segmentIndex} byteOffset=$pausedOffset")
    }

    fun stop() {
        isPausedFlag = false
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        synchronized(stateLock) {
            currentChunkIndex = 0
            currentSentenceIndex = 0
            currentByteOffset = 0
            _state.update { cur ->
                cur.copy(
                    isPlaying = false,
                    isBuffering = false,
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
                    isPausedFlag = true
                    _state.update { cur ->
                        cur.copy(
                            isPlaying = false,
                            isBuffering = false,
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(existingChunk.chunkIndex, byteOff),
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
                chunks = repacked
                chunkKeys = SegmentRemapper.buildChunkKeys(repacked, SegmentRemapper.buildKeys(segList))
                val chunkIdx = repacked.indexOfFirst { it.containsSegment(clampedSeg) }.coerceAtLeast(0)
                currentChunkIndex = chunkIdx
                currentSentenceIndex = clampedSeg
                currentByteOffset = 0
                val pos = ChunkPlaybackPosition(clampedSeg, 0, null)
                if (!autoPlay && generationCounter.get() == gen) {
                    isPausedFlag = true
                    _state.update { cur ->
                        cur.copy(
                            isPlaying = false,
                            isBuffering = false,
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(chunkIdx, 0),
                        )
                    }
                }
                chunkIdx to 0
            }
        }

        if (autoPlay) {
            isPausedFlag = false
            playFromChunk(targetChunkIdx, targetByteOffset)
        }
    }

    fun seekByAudioMs(deltaMs: Long) {
        val chunkList = chunks
        if (chunkList.isEmpty()) return
        val wasPlaying = _state.value.isPlaying
        val target = bufferModel.resolveSeekByAudioMs(
            currentSentenceIndex = currentChunkIndex,
            currentByteOffset = currentByteOffset,
            deltaMs = deltaMs,
            totalSentences = chunkList.size,
        )
        val gen = generationCounter.incrementAndGet()
        cancelJobsAndAudio()

        synchronized(stateLock) {
            currentChunkIndex = target.sentenceIndex
            currentByteOffset = target.byteOffset
            bufferModel.pruneOutsideRetainedWindow(target.sentenceIndex)
            val chunk = chunks.getOrNull(target.sentenceIndex)
            val buf = bufferModel.get(target.sentenceIndex)
            val resolved = if (chunk != null && buf != null) {
                val frame = target.byteOffset / buf.bytesPerFrame.coerceAtLeast(1)
                chunk.resolvePlaybackPosition(buf.wordMarkers, frame, buf.totalFrames)
            } else {
                ChunkPlaybackPosition(chunk?.firstSegmentIndex ?: 0, 0, null)
            }
            currentSentenceIndex = resolved.segmentIndex
            if (!wasPlaying && generationCounter.get() == gen) {
                _state.update { cur ->
                    cur.copy(
                        currentSentenceIndex = resolved.segmentIndex,
                        currentCharOffsetInSentence = resolved.charOffsetInSentence,
                        activeWordRange = resolved.activeWordRange,
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(target.sentenceIndex, target.byteOffset),
                    )
                }
            }
        }
        if (wasPlaying) {
            isPausedFlag = false
            playFromChunk(target.sentenceIndex, target.byteOffset)
        }
    }

    fun release() {
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        synchronized(stateLock) {
            bufferModel.clear()
            postProcessor.reset()
        }
        releaseAudioTrackImmediate()
        synchronized(ttsLock) {
            runCatching { tts?.stop() }.let { }
            runCatching { tts?.shutdown() }.let { }
            tts = null
            boundEnginePackage = null
        }
    }

    private fun clearInFlightSyntheses(cancelUtterances: Boolean) {
        val entries = synchronized(stateLock) {
            val snapshot = inFlightSyntheses.values.toList()
            inFlightSyntheses.clear()
            bufferModel.clearAllInFlight()
            snapshot
        }
        if (cancelUtterances) {
            for (entry in entries) {
                activeUtterances[entry.utteranceId]?.let { u ->
                    u.cancelled.set(true)
                    u.queue.offer(SynthEvent.Stopped)
                }
            }
        }
        for (entry in entries) {
            entry.deferred.complete(null)
        }
    }

    private fun cancelJobsAndAudio() {
        playbackJob?.cancel()
        playbackJob = null
        lookaheadJob?.cancel()
        lookaheadJob = null
        clearInFlightSyntheses(cancelUtterances = false)
        for (u in activeUtterances.values) {
            u.cancelled.set(true)
            u.queue.offer(SynthEvent.Stopped)
        }
        synchronized(ttsLock) {
            runCatching { tts?.stop() }.let { }
        }
        synchronized(audioTrackLock) {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
            }.let { }
            val headAfterFlush = runCatching { audioTrack?.playbackHeadPosition ?: 0 }.getOrDefault(0)
            trackFrameTracker.onTrackFlushed(headAfterFlush, generationCounter.get())
            activePlayWrittenTrackHead = trackFrameTracker.cumulativeWrittenFramesLong
            activePlayStartFrame = 0
            activePlayWrittenFrames = 0
            activePlayMaxFrame = 0
        }
    }

    private fun playFromChunk(startChunkIndex: Int, startByteOffset: Int) {
        val gen = generationCounter.incrementAndGet()
        synchronized(stateLock) {
            val list = chunks
            if (list.isEmpty()) return
            currentChunkIndex = startChunkIndex.coerceIn(0, list.lastIndex)
            currentByteOffset = startByteOffset.coerceAtLeast(0)
            val startChunk = list[currentChunkIndex]
            if (!startChunk.containsSegment(currentSentenceIndex)) {
                currentSentenceIndex = startChunk.firstSegmentIndex
            }
        }

        playbackJob = scope.launch {
            var previousPlayedChunk: SynthChunk? = null
            while (isActive && generationCounter.get() == gen) {
                val (cIdx, chunkList, offsetInChunk, totalSegs) = synchronized(stateLock) {
                    val idx = currentChunkIndex
                    val list = chunks
                    val off = currentByteOffset
                    val segCount = segments.size
                    Quad(idx, list, off, segCount)
                }
                if (cIdx >= chunkList.size) break
                bufferModel.pruneOutsideRetainedWindow(cIdx)
                val chunk = chunkList[cIdx]

                if (previousPlayedChunk != null && offsetInChunk == 0) {
                    val pauseMs = ChunkPostProcessor.computeSyntacticPauseMs(
                        prevIsHeading = previousPlayedChunk.isHeading,
                        prevBlockIndex = previousPlayedChunk.blockIndex,
                        nextIsHeading = chunk.isHeading,
                        nextBlockIndex = chunk.blockIndex,
                        speechRate = speechRate,
                    )
                    if (pauseMs > 0L) {
                        activePlayStartFrame = 0
                        activePlayWrittenFrames = 0
                        activePlayMaxFrame = 0
                        val pausedOk = playSilencePause(gen, pauseMs)
                        if (!pausedOk || generationCounter.get() != gen) break
                    }
                }

                val cached = bufferModel.get(cIdx)
                if (cached != null) {
                    val frame = offsetInChunk / cached.bytesPerFrame.coerceAtLeast(1)
                    val pos = chunk.resolvePlaybackPosition(cached.wordMarkers, frame, cached.totalFrames)
                    updateStateIfGen(gen) { cur ->
                        currentSentenceIndex = pos.segmentIndex
                        cur.copy(
                            isPlaying = true,
                            isBuffering = false,
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(cIdx, offsetInChunk),
                            totalSentences = totalSegs,
                            statusError = null,
                        )
                    }
                    ensureLookaheadRunning(gen)
                    val completed = playBufferedChunk(gen, chunk, cached, offsetInChunk)
                    if (!completed || generationCounter.get() != gen) break
                } else {
                    val existingInFlight = synchronized(stateLock) {
                        inFlightSyntheses[cIdx]?.takeIf { it.gen == gen }
                    }
                    if (existingInFlight != null) {
                        updateStateIfGen(gen) { cur ->
                            currentSentenceIndex = chunk.firstSegmentIndex
                            cur.copy(
                                isPlaying = true,
                                isBuffering = true,
                                currentSentenceIndex = chunk.firstSegmentIndex,
                                currentCharOffsetInSentence = 0,
                                activeWordRange = null,
                                bufferedAheadMs = bufferModel.unplayedBufferedMs(cIdx, 0),
                                totalSentences = totalSegs,
                                statusError = null,
                            )
                        }
                        ensureLookaheadRunning(gen)
                        Log.d(TAG, "playback attaching to in-flight lookahead chunk=$cIdx gen=$gen")
                        val awaited = existingInFlight.deferred.await()
                        if (!isActive || generationCounter.get() != gen) break

                        val (resolvedCIdx, resolvedOffset, resolvedChunks, resolvedKey, resolvedTotalSegs) = synchronized(stateLock) {
                            Fifth(
                                currentChunkIndex,
                                currentByteOffset,
                                chunks,
                                chunkKeys.getOrNull(currentChunkIndex),
                                segments.size,
                            )
                        }
                        val resolvedChunk = resolvedChunks.getOrNull(resolvedCIdx) ?: break
                        val awaitedMatchesResolved = awaited != null && resolvedKey == existingInFlight.chunkKey
                        val readyBuffer = if (awaitedMatchesResolved) {
                            awaited
                        } else {
                            bufferModel.get(resolvedCIdx)
                        }
                        if (readyBuffer != null) {
                            val frame = resolvedOffset / readyBuffer.bytesPerFrame.coerceAtLeast(1)
                            val pos = resolvedChunk.resolvePlaybackPosition(
                                readyBuffer.wordMarkers,
                                frame,
                                readyBuffer.totalFrames,
                            )
                            updateStateIfGen(gen) { cur ->
                                currentSentenceIndex = pos.segmentIndex
                                cur.copy(
                                    isPlaying = true,
                                    isBuffering = false,
                                    currentSentenceIndex = pos.segmentIndex,
                                    currentCharOffsetInSentence = pos.charOffsetInSentence,
                                    activeWordRange = pos.activeWordRange,
                                    bufferedAheadMs = bufferModel.unplayedBufferedMs(resolvedCIdx, resolvedOffset),
                                    totalSentences = resolvedTotalSegs,
                                    statusError = null,
                                )
                            }
                            val completed = playBufferedChunk(gen, resolvedChunk, readyBuffer, resolvedOffset)
                            if (!completed || generationCounter.get() != gen) break
                        } else {
                            val key = resolvedKey
                                ?: SegmentRemapper.buildChunkKeys(listOf(resolvedChunk), SegmentRemapper.buildKeys(segments)).first()
                            val completed = streamAndBufferColdChunk(
                                gen = gen,
                                initialChunkIndex = resolvedCIdx,
                                chunk = resolvedChunk,
                                chunkKey = key,
                                onSynthesisEnqueued = { ensureLookaheadRunning(gen) },
                            )
                            if (!completed || generationCounter.get() != gen) break
                        }
                    } else {
                        updateStateIfGen(gen) { cur ->
                            currentSentenceIndex = chunk.firstSegmentIndex
                            cur.copy(
                                isPlaying = true,
                                isBuffering = true,
                                currentSentenceIndex = chunk.firstSegmentIndex,
                                currentCharOffsetInSentence = 0,
                                activeWordRange = null,
                                bufferedAheadMs = bufferModel.unplayedBufferedMs(cIdx, 0),
                                totalSentences = totalSegs,
                                statusError = null,
                            )
                        }
                        val key = synchronized(stateLock) { chunkKeys.getOrNull(cIdx) }
                            ?: ChunkMatchKey(emptyList())
                        val completed = streamAndBufferColdChunk(
                            gen = gen,
                            initialChunkIndex = cIdx,
                            chunk = chunk,
                            chunkKey = key,
                            onSynthesisEnqueued = { ensureLookaheadRunning(gen) },
                        )
                        if (!completed || generationCounter.get() != gen) break
                    }
                }

                previousPlayedChunk = synchronized(stateLock) {
                    chunks.getOrNull(currentChunkIndex) ?: chunk
                }
                synchronized(stateLock) {
                    if (generationCounter.get() == gen) {
                        currentChunkIndex += 1
                        currentByteOffset = 0
                        chunks.getOrNull(currentChunkIndex)?.let { nextChunk ->
                            currentSentenceIndex = nextChunk.firstSegmentIndex
                        }
                    }
                }
            }

            val finishedDocument = synchronized(stateLock) {
                generationCounter.get() == gen && currentChunkIndex >= chunks.size
            }
            if (finishedDocument) {
                drainAndReleaseAudioTrack(gen, activePlayWrittenTrackHead, trackSampleRate)
                synchronized(stateLock) {
                    if (generationCounter.get() == gen) {
                        currentChunkIndex = 0
                        currentSentenceIndex = 0
                        currentByteOffset = 0
                        isPausedFlag = false
                        _state.update { cur ->
                            if (generationCounter.get() != gen) cur
                            else cur.copy(
                                isPlaying = false,
                                isBuffering = false,
                                currentSentenceIndex = 0,
                                currentCharOffsetInSentence = 0,
                                activeWordRange = null,
                            )
                        }
                    }
                }
            }
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
    private data class Fifth<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
    )

    private inline fun updateStateIfGen(
        gen: Long,
        crossinline transform: (PlaybackEngineState) -> PlaybackEngineState,
    ) {
        synchronized(stateLock) {
            if (generationCounter.get() != gen) return
            _state.update { cur ->
                if (generationCounter.get() != gen) cur else transform(cur)
            }
        }
    }

    private fun readPlaybackHeadUnsigned(track: AudioTrack, fallback: Long): Long {
        return runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(fallback)
    }

    private suspend fun playSilencePause(gen: Long, durationMs: Long): Boolean = withContext(Dispatchers.IO) {
        val (track, sr, enc, ch) = synchronized(audioTrackLock) {
            Quad(audioTrack, trackSampleRate, trackEncoding, trackChannels)
        }
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED || sr <= 0) {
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
        val chunkSize = ((sr / 25) * bpf).coerceAtLeast(bpf)
        synchronized(audioTrackLock) {
            if (!isActive ||
                generationCounter.get() != gen ||
                audioTrack !== track ||
                !trackFrameTracker.activateGeneration(gen)
            ) {
                return@withContext false
            }
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
        }
        var offset = 0
        while (offset < silence.size) {
            if (!isActive || generationCounter.get() != gen) return@withContext false
            val rawLen = minOf(chunkSize, silence.size - offset)
            val len = WavAudioUtils.alignedByteLength(rawLen, bpf)
            if (len <= 0) break
            val wrote = track.write(silence, offset, len, AudioTrack.WRITE_BLOCKING)
            if (wrote <= 0) return@withContext false
            synchronized(audioTrackLock) {
                if (!isActive || generationCounter.get() != gen || audioTrack !== track) {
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
        if (lookaheadJob?.isActive == true) return
        lookaheadJob = scope.launch {
            while (isActive && generationCounter.get() == gen) {
                val target = acquireNextLookaheadTarget(gen)
                if (target == null) {
                    delay(250L)
                    continue
                }
                Log.d(
                    TAG,
                    "lookahead prefetch start chunk=${target.chunkIndex} segs=${target.chunk.segmentRange} " +
                        "currentChunk=$currentChunkIndex gen=$gen",
                )
                var result: SentenceAudioBuffer? = null
                try {
                    result = synthesizeChunkToBuffer(gen, target.chunk, target.utteranceId)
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
                    updateStateIfGen(gen) { cur ->
                        cur.copy(
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(currentChunkIndex, currentByteOffset),
                        )
                    }
                } else if (generationCounter.get() == gen) {
                    delay(250L)
                }
            }
        }
    }

    private suspend fun playBufferedChunk(
        gen: Long,
        chunk: SynthChunk,
        buffer: SentenceAudioBuffer,
        startByteOffset: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        if (buffer.pcmData.isEmpty()) return@withContext true
        val track = obtainAudioTrack(gen, buffer.sampleRateHz, buffer.audioEncoding, buffer.channelCount)
            ?: return@withContext false

        val bytesPerFrame = buffer.bytesPerFrame.coerceAtLeast(1)
        val alignedEndBytes = WavAudioUtils.alignedByteLength(buffer.pcmData.size, bytesPerFrame)
        if (alignedEndBytes <= 0) return@withContext true

        val alignedStart = ((startByteOffset.coerceIn(0, alignedEndBytes)) / bytesPerFrame) * bytesPerFrame
        val startFrameInChunk = alignedStart / bytesPerFrame
        val chunkFrames = alignedEndBytes / bytesPerFrame

        val baseHeadFrames = synchronized(audioTrackLock) {
            if (!isActive || generationCounter.get() != gen || audioTrack !== track) {
                return@withContext false
            }
            val rawHeadNow = runCatching { track.playbackHeadPosition }.getOrDefault(0)
            val resolvedHead = trackFrameTracker.resolveBaseHeadIfGeneration(rawHeadNow, gen)
                ?: return@withContext false
            activePlayBaseHeadFrames = resolvedHead
            activePlayStartFrame = startFrameInChunk
            activePlayWrittenFrames = startFrameInChunk
            activePlayMaxFrame = chunkFrames
            activePlayBytesPerFrame = bytesPerFrame
            activePlayWrittenTrackHead = resolvedHead
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            resolvedHead
        }

        val markerJob = launch {
            while (isActive && generationCounter.get() == gen) {
                val headNow = readPlaybackHeadUnsigned(track, baseHeadFrames)
                val playedFrames = (headNow - baseHeadFrames)
                    .coerceAtLeast(0L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
                val chunkFrame = (startFrameInChunk + playedFrames).coerceIn(startFrameInChunk, chunkFrames)
                val bytePos = (chunkFrame.toLong() * bytesPerFrame.toLong())
                    .coerceIn(0L, alignedEndBytes.toLong())
                    .toInt()
                if (!isActive || generationCounter.get() != gen) break
                val pos = chunk.resolvePlaybackPosition(buffer.wordMarkers, chunkFrame, chunkFrames)
                synchronized(stateLock) {
                    if (generationCounter.get() != gen) return@synchronized
                    currentByteOffset = bytePos
                    currentSentenceIndex = pos.segmentIndex
                    val curChunkIdx = currentChunkIndex
                    _state.update { cur ->
                        if (generationCounter.get() != gen) cur
                        else cur.copy(
                            currentSentenceIndex = pos.segmentIndex,
                            currentCharOffsetInSentence = pos.charOffsetInSentence,
                            activeWordRange = pos.activeWordRange,
                            bufferedAheadMs = bufferModel.unplayedBufferedMs(curChunkIdx, bytePos),
                        )
                    }
                }
                if (playedFrames >= chunkFrames - startFrameInChunk) break
                delay(WavAudioUtils.nextMarkerPollDelayMs(buffer.wordMarkers, chunkFrame, buffer.sampleRateHz))
            }
        }

        try {
            var writeOffset = alignedStart
            val chunkSize = ((buffer.sampleRateHz / 25) * bytesPerFrame).coerceAtLeast(bytesPerFrame)
            while (writeOffset < alignedEndBytes) {
                if (!isActive || generationCounter.get() != gen) {
                    return@withContext false
                }
                val rawLen = minOf(chunkSize, alignedEndBytes - writeOffset)
                val len = WavAudioUtils.alignedByteLength(rawLen, bytesPerFrame).coerceAtLeast(bytesPerFrame)
                val written = track.write(buffer.pcmData, writeOffset, len, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) {
                    return@withContext false
                }
                val writtenFramesDelta = written / bytesPerFrame
                synchronized(audioTrackLock) {
                    if (!isActive || generationCounter.get() != gen || audioTrack !== track) {
                        return@withContext false
                    }
                    val newHead = trackFrameTracker.onFramesWrittenIfGeneration(writtenFramesDelta, gen)
                        ?: return@withContext false
                    activePlayWrittenFrames += writtenFramesDelta
                    activePlayWrittenTrackHead = newHead
                }
                writeOffset += written
            }
            val expectedEndHead = baseHeadFrames + (chunkFrames - startFrameInChunk).toLong()
            synchronized(audioTrackLock) {
                if (generationCounter.get() != gen || audioTrack !== track) {
                    return@withContext false
                }
                activePlayWrittenTrackHead = expectedEndHead
            }
            while (isActive && generationCounter.get() == gen) {
                val head = readPlaybackHeadUnsigned(track, expectedEndHead)
                if (head >= expectedEndHead) break
                delay(25L)
            }
            return@withContext generationCounter.get() == gen
        } finally {
            markerJob.cancel()
        }
    }

    private suspend fun streamAndBufferColdChunk(
        gen: Long,
        initialChunkIndex: Int,
        chunk: SynthChunk,
        chunkKey: ChunkMatchKey,
        onSynthesisEnqueued: () -> Unit,
    ): Boolean = withContext(Dispatchers.IO) {
        if (chunk.spokenText.isBlank()) {
            val emptyBuf = SentenceAudioBuffer(
                sentenceIndex = initialChunkIndex,
                sampleRateHz = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ,
                audioEncoding = WavAudioUtils.ENCODING_PCM_16BIT,
                channelCount = WavAudioUtils.DEFAULT_CHANNEL_COUNT,
                pcmData = ByteArray(0),
                wordMarkers = emptyList(),
            )
            synchronized(stateLock) {
                val resolvedIdx = resolveChunkIndexLocked(chunkKey)
                if (resolvedIdx != null && generationCounter.get() == gen) {
                    bufferModel.put(emptyBuf.withSentenceIndex(resolvedIdx))
                }
            }
            onSynthesisEnqueued()
            return@withContext true
        }

        val engine = ensureTtsBound() ?: run {
            updateStateIfGen(gen) { cur ->
                cur.copy(
                    isPlaying = false,
                    isBuffering = false,
                    statusError = "Unable to bind selected TTS engine",
                )
            }
            return@withContext false
        }

        val tempFile = runCatching {
            File.createTempFile("ttsreader_", ".wav", context.cacheDir)
        }.getOrNull() ?: return@withContext false

        val utteranceId = UUID.randomUUID().toString()
        val utterance = ActiveUtterance(textLength = chunk.spokenText.length, isLookahead = false)
        val coldDeferred = CompletableDeferred<SentenceAudioBuffer?>()
        synchronized(stateLock) {
            bufferModel.markInFlight(initialChunkIndex)
            inFlightSyntheses[initialChunkIndex] = InFlightSynthesis(
                gen = gen,
                chunkKey = chunkKey,
                deferred = coldDeferred,
                isColdPlayback = true,
                utteranceId = utteranceId,
            )
        }
        activeUtterances[utteranceId] = utterance

        val pcmAccumulator = ByteArrayOutputStream()
        val preFormatBuffer = ByteArrayOutputStream()
        val chunkStartState = postProcessor.snapshotState()
        var formatKnown = false
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        val frameAligner = PcmFrameAligner(WavAudioUtils.bytesPerFrame(encoding, channels))
        val liveTrackState = AtomicReference<LiveTrackState?>(null)
        val wroteLiveAudio = AtomicBoolean(false)
        var streamedBytes = 0L
        var completedBuffer: SentenceAudioBuffer? = null

        suspend fun openAndPrimeTrack(sr: Int, enc: Int, ch: Int): LiveTrackState? {
            sampleRate = sr
            encoding = enc
            channels = ch
            val bpf = WavAudioUtils.bytesPerFrame(enc, ch).coerceAtLeast(1)
            frameAligner.updateBytesPerFrame(bpf)
            val existingSession = liveTrackState.get()?.streamingSession
            val session = existingSession ?: if (enc == WavAudioUtils.ENCODING_PCM_16BIT) {
                postProcessor.createStreamingSession(sr, ch)
            } else {
                null
            }
            val created = obtainAudioTrack(gen, sr, enc, ch) ?: return null
            val baseHead = synchronized(audioTrackLock) {
                if (generationCounter.get() != gen || audioTrack !== created) return null
                val rawHeadNow = runCatching { created.playbackHeadPosition }.getOrDefault(0)
                val resolvedHead = trackFrameTracker.resolveBaseHeadIfGeneration(rawHeadNow, gen)
                    ?: return null
                activePlayBaseHeadFrames = resolvedHead
                activePlayStartFrame = 0
                activePlayWrittenFrames = 0
                activePlayMaxFrame = Int.MAX_VALUE
                activePlayBytesPerFrame = bpf
                activePlayWrittenTrackHead = resolvedHead
                if (created.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    created.play()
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
            updateStateIfGen(gen) { cur -> cur.copy(isBuffering = false) }
            return published
        }

        fun writeAlignedToTrack(activeTrack: AudioTrack, data: ByteArray, offset: Int, len: Int) {
            frameAligner.drainAligned(data, offset, len) { slice, sOff, sLen ->
                val wrote = writeSliceToTrack(activeTrack, slice, sOff, sLen, gen)
                if (wrote <= 0) return@drainAligned false
                synchronized(audioTrackLock) {
                    if (generationCounter.get() != gen || audioTrack !== activeTrack) {
                        return@drainAligned false
                    }
                    val bpf = activePlayBytesPerFrame.coerceAtLeast(1)
                    val wroteFrames = wrote / bpf
                    val newHead = trackFrameTracker.onFramesWrittenIfGeneration(wroteFrames, gen)
                        ?: return@drainAligned false
                    activePlayWrittenFrames += wroteFrames
                    activePlayWrittenTrackHead = newHead
                    wroteLiveAudio.set(true)
                }
                wrote == sLen
            }
        }

        fun processAndStreamLiveChunk(live: LiveTrackState, rawBytes: ByteArray, off: Int, len: Int) {
            val session = live.streamingSession
            if (session == null) {
                writeAlignedToTrack(live.track, rawBytes, off, len)
                return
            }
            val slice = if (off == 0 && len == rawBytes.size) rawBytes else rawBytes.copyOfRange(off, off + len)
            val processed = session.processIncomingPcm(slice)
            if (processed.isNotEmpty()) {
                writeAlignedToTrack(live.track, processed, 0, processed.size)
            }
        }

        try {
            val enqueueStatus = submitSynthesizeToFile(engine, chunk.spokenText, tempFile, utteranceId)
            if (enqueueStatus != TextToSpeech.SUCCESS) {
                updateStateIfGen(gen) { cur ->
                    cur.copy(
                        isPlaying = false,
                        isBuffering = false,
                        statusError = "TTS synthesis failed (code=$enqueueStatus)",
                    )
                }
                return@withContext false
            }

            // Cold utterance is now at head of TTS queue: immediately start prefetching next chunk!
            onSynthesisEnqueued()

            val markerJob = launch {
                while (isActive && generationCounter.get() == gen) {
                    val live = liveTrackState.get()
                    var pollDelayMs = 16L
                    if (live != null && wroteLiveAudio.get()) {
                        val bpf = WavAudioUtils.bytesPerFrame(live.encoding, live.channels).coerceAtLeast(1)
                        val headNow = readPlaybackHeadUnsigned(live.track, live.baseHeadFrames)
                        val playedFrames = (headNow - live.baseHeadFrames)
                            .coerceAtLeast(0L)
                            .coerceAtMost(Int.MAX_VALUE.toLong())
                            .toInt()
                        val bytePos = (playedFrames.toLong() * bpf.toLong())
                            .coerceIn(0L, Int.MAX_VALUE.toLong())
                            .toInt()
                        if (!isActive || generationCounter.get() != gen) break
                        val trimLead = live.streamingSession?.trimmedLeadingFrames ?: 0
                        val shiftedSnapshot = synchronized(utterance.markers) {
                            utterance.markers
                                .sortedBy { it.frame }
                                .map { it.copy(frame = (it.frame - trimLead).coerceAtLeast(0)) }
                        }
                        synchronized(stateLock) {
                            if (generationCounter.get() != gen) return@synchronized
                            currentByteOffset = bytePos
                            if (shiftedSnapshot.isNotEmpty()) {
                                val pos = chunk.resolvePlaybackPosition(shiftedSnapshot, playedFrames, 0)
                                currentSentenceIndex = pos.segmentIndex
                                _state.update { cur ->
                                    if (generationCounter.get() != gen) cur
                                    else cur.copy(
                                        currentSentenceIndex = pos.segmentIndex,
                                        currentCharOffsetInSentence = pos.charOffsetInSentence,
                                        activeWordRange = pos.activeWordRange,
                                    )
                                }
                            }
                        }
                        pollDelayMs = WavAudioUtils.nextMarkerPollDelayMs(
                            markers = shiftedSnapshot,
                            currentFrame = playedFrames,
                            sampleRateHz = live.sampleRate,
                        )
                    }
                    delay(pollDelayMs)
                }
            }

            try {
                while (isActive && generationCounter.get() == gen && !utterance.cancelled.get()) {
                    val event = utterance.queue.poll(30_000L, TimeUnit.MILLISECONDS)
                        ?: break
                    when (event) {
                        is SynthEvent.Begin -> {
                            formatKnown = true
                            val live = liveTrackState.get()
                                ?: openAndPrimeTrack(event.sampleRateHz, event.audioEncoding, event.channelCount)
                            if (preFormatBuffer.size() > 0) {
                                val buffered = preFormatBuffer.toByteArray()
                                preFormatBuffer.reset()
                                pcmAccumulator.write(buffered)
                                live?.let { processAndStreamLiveChunk(it, buffered, 0, buffered.size) }
                            }
                        }
                        is SynthEvent.Chunk -> {
                            streamedBytes += event.pcm.size.toLong()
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
                                    val dataStart = headerWav.dataOffset.toInt().coerceIn(0, preBytes.size)
                                    val pcmOnly = preBytes.copyOfRange(dataStart, preBytes.size)
                                    val live = openAndPrimeTrack(
                                        headerWav.sampleRateHz,
                                        headerWav.audioEncoding,
                                        headerWav.channelCount,
                                    )
                                    if (pcmOnly.isNotEmpty()) {
                                        pcmAccumulator.write(pcmOnly)
                                        live?.let { processAndStreamLiveChunk(it, pcmOnly, 0, pcmOnly.size) }
                                    }
                                }
                            } else {
                                pcmAccumulator.write(event.pcm)
                                liveTrackState.get()?.let { processAndStreamLiveChunk(it, event.pcm, 0, event.pcm.size) }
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
                                        pcmAccumulator.write(pcmPre)
                                    }
                                }
                            }

                            if (wav != null && wav.dataSize > streamedBytes) {
                                sampleRate = wav.sampleRateHz
                                encoding = wav.audioEncoding
                                channels = wav.channelCount
                                readTailBytes(tempFile, wav.dataOffset + streamedBytes, wav.dataSize - streamedBytes) { buf, len ->
                                    pcmAccumulator.write(buf, 0, len)
                                    if (wroteLiveAudio.get()) {
                                        liveTrackState.get()?.let { processAndStreamLiveChunk(it, buf, 0, len) }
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
                            )
                            synchronized(postProcessor) {
                                if (!chunkStartState.hasPrevGain) {
                                    postProcessor.restoreState(localProc.snapshotState())
                                }
                            }

                            val savedBuffer = synchronized(stateLock) {
                                val resolvedIdx = resolveChunkIndexLocked(chunkKey)
                                if (resolvedIdx != null && generationCounter.get() == gen) {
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
                            completedBuffer = savedBuffer
                            Log.d(
                                TAG,
                                "cold chunk $initialChunkIndex done: streamedBytes=$streamedBytes " +
                                    "wavBytes=${wav?.dataSize} pcmBytes=${processed.pcmData.size} " +
                                    "trimLead=${processed.trimmedLeadingFrames} trimTail=${processed.trimmedTrailingFrames} " +
                                    "gain=${"%.2f".format(processed.appliedGain)}",
                            )

                            if (!wroteLiveAudio.get() && processed.pcmData.isNotEmpty() && savedBuffer != null) {
                                markerJob.cancel()
                                updateStateIfGen(gen) { cur -> cur.copy(isBuffering = false) }
                                val ok = playBufferedChunk(gen, chunk, savedBuffer, 0)
                                return@withContext ok
                            }

                            val live = liveTrackState.get()
                            if (live != null && wroteLiveAudio.get()) {
                                val expectedEnd = activePlayWrittenTrackHead
                                activePlayMaxFrame = (expectedEnd - live.baseHeadFrames)
                                    .coerceAtLeast(0L)
                                    .coerceAtMost(Int.MAX_VALUE.toLong())
                                    .toInt()
                                while (isActive && generationCounter.get() == gen) {
                                    val head = readPlaybackHeadUnsigned(live.track, expectedEnd)
                                    if (head >= expectedEnd) break
                                    delay(25L)
                                }
                            }
                            return@withContext generationCounter.get() == gen
                        }
                        is SynthEvent.Error -> {
                            updateStateIfGen(gen) { cur ->
                                cur.copy(
                                    isPlaying = false,
                                    isBuffering = false,
                                    statusError = "TTS error (code=${event.code})",
                                )
                            }
                            return@withContext false
                        }
                        is SynthEvent.Stopped -> {
                            return@withContext false
                        }
                    }
                }
                return@withContext false
            } finally {
                markerJob.cancel()
            }
        } finally {
            activeUtterances.remove(utteranceId)
            runCatching { tempFile.delete() }.let { }
            synchronized(stateLock) {
                val currentKey = inFlightSyntheses.entries
                    .firstOrNull { it.value.deferred === coldDeferred }
                    ?.key
                if (currentKey != null) {
                    inFlightSyntheses.remove(currentKey)
                }
                bufferModel.clearInFlight(currentKey ?: initialChunkIndex)
            }
            coldDeferred.complete(completedBuffer)
        }
    }

    private suspend fun synthesizeChunkToBuffer(
        gen: Long,
        chunk: SynthChunk,
        utteranceId: String,
    ): SentenceAudioBuffer? = withContext(Dispatchers.IO) {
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

        val engine = ensureTtsBound() ?: return@withContext null
        val tempFile = runCatching {
            File.createTempFile("ttsreader_la_", ".wav", context.cacheDir)
        }.getOrNull() ?: return@withContext null

        val utterance = ActiveUtterance(textLength = chunk.spokenText.length, isLookahead = true)
        activeUtterances[utteranceId] = utterance

        val pcmAccumulator = ByteArrayOutputStream()
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        var streamedBytes = 0L

        try {
            val enqueueStatus = submitSynthesizeToFile(engine, chunk.spokenText, tempFile, utteranceId)
            if (enqueueStatus != TextToSpeech.SUCCESS) return@withContext null

            while (isActive && generationCounter.get() == gen && !utterance.cancelled.get()) {
                val event = utterance.queue.poll(30_000L, TimeUnit.MILLISECONDS) ?: return@withContext null
                when (event) {
                    is SynthEvent.Begin -> {
                        sampleRate = event.sampleRateHz
                        encoding = event.audioEncoding
                        channels = event.channelCount
                    }
                    is SynthEvent.Chunk -> {
                        pcmAccumulator.write(event.pcm)
                        streamedBytes += event.pcm.size.toLong()
                    }
                    is SynthEvent.Done -> {
                        val wav = WavAudioUtils.parseWavFile(tempFile)
                        if (wav != null && wav.dataSize > streamedBytes) {
                            sampleRate = wav.sampleRateHz
                            encoding = wav.audioEncoding
                            channels = wav.channelCount
                            readTailBytes(tempFile, wav.dataOffset + streamedBytes, wav.dataSize - streamedBytes) { buf, len ->
                                pcmAccumulator.write(buf, 0, len)
                            }
                        }
                        val rawPcm = pcmAccumulator.toByteArray()
                        val bpf = WavAudioUtils.bytesPerFrame(encoding, channels).coerceAtLeast(1)
                        val alignedSize = WavAudioUtils.alignedByteLength(rawPcm.size, bpf)
                        val alignedRaw = if (alignedSize == rawPcm.size) rawPcm else rawPcm.copyOf(alignedSize)
                        val sortedMarkers = synchronized(utterance.markers) {
                            utterance.markers.sortedBy { it.frame }
                        }
                        val processed = postProcessor.process(
                            pcmData = alignedRaw,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            wordMarkers = sortedMarkers,
                        )
                        return@withContext SentenceAudioBuffer(
                            sentenceIndex = chunk.chunkIndex,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            pcmData = processed.pcmData,
                            wordMarkers = processed.wordMarkers,
                        )
                    }
                    is SynthEvent.Error, is SynthEvent.Stopped -> return@withContext null
                }
            }
            return@withContext null
        } finally {
            activeUtterances.remove(utteranceId)
            runCatching { tempFile.delete() }.let { }
        }
    }

    private suspend fun ensureTtsBound(): TextToSpeech? {
        val wantedPkg = enginePackage
        synchronized(ttsLock) {
            val existing = tts
            if (existing != null && boundEnginePackage == wantedPkg) {
                return existing
            }
            runCatching { existing?.shutdown() }.let { }
            tts = null
            boundEnginePackage = null
        }

        val deferred = CompletableDeferred<Int>()
        var created: TextToSpeech? = null
        withContext(Dispatchers.Main) {
            created = runCatching {
                if (wantedPkg.isNullOrBlank()) {
                    TextToSpeech(context.applicationContext) { status -> deferred.complete(status) }
                } else {
                    TextToSpeech(context.applicationContext, { status -> deferred.complete(status) }, wantedPkg)
                }
            }.getOrNull()
        }
        val instance = created ?: return null
        val status = withTimeoutOrNull(10_000L) { deferred.await() }
        if (status != TextToSpeech.SUCCESS) {
            withContext(Dispatchers.Main) { runCatching { instance.shutdown() }.let { } }
            return null
        }

        withContext(Dispatchers.Main) {
            instance.setOnUtteranceProgressListener(progressListener)
        }

        synchronized(ttsLock) {
            tts = instance
            boundEnginePackage = wantedPkg
        }
        return instance
    }

    private suspend fun submitSynthesizeToFile(
        engine: TextToSpeech,
        text: String,
        outFile: File,
        utteranceId: String,
    ): Int = withContext(Dispatchers.Main) {
        val wantedVoice = voiceName
        if (!wantedVoice.isNullOrBlank()) {
            val matched = runCatching {
                engine.voices.orEmpty().firstOrNull { it.name.equals(wantedVoice, ignoreCase = true) }
            }.getOrNull()
            if (matched != null) {
                runCatching { engine.setVoice(matched) }.let { }
            }
        } else {
            runCatching { engine.language = Locale.getDefault() }.let { }
        }
        runCatching { engine.setSpeechRate(speechRate) }.let { }
        runCatching { engine.setPitch(pitch) }.let { }

        val params = Bundle().apply {
            if (enginePackage == TtsEngineDiscovery.GOOGLE_TTS_PACKAGE && !wantedVoice.isNullOrBlank()) {
                putString(TtsEngineDiscovery.GOOGLE_DISABLE_FALLBACK_KEY, "true")
            }
        }
        runCatching {
            engine.synthesizeToFile(text, params, outFile, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
    }

    private suspend fun obtainAudioTrack(
        gen: Long,
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): AudioTrack? {
        val existingToDrain = synchronized(audioTrackLock) {
            if (generationCounter.get() != gen) return null
            val existing = audioTrack
            if (existing != null &&
                trackSampleRate == sampleRateHz &&
                trackEncoding == audioEncoding &&
                trackChannels == channelCount &&
                existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                if (!trackFrameTracker.activateGeneration(gen)) return null
                return existing
            }
            existing
        }

        if (existingToDrain != null) {
            drainAndReleaseAudioTrack(gen, activePlayWrittenTrackHead, trackSampleRate)
        }
        if (generationCounter.get() != gen) return null

        val channelMask = if (channelCount >= 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelMask, audioEncoding)
            .coerceAtLeast(4096)
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRateHz)
                        .setEncoding(audioEncoding)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        val published = synchronized(audioTrackLock) {
            if (generationCounter.get() != gen) {
                false
            } else {
                audioTrack = created
                trackSampleRate = sampleRateHz
                trackEncoding = audioEncoding
                trackChannels = channelCount
                trackFrameTracker.reset(gen)
                activePlayWrittenTrackHead = 0L
                true
            }
        }
        if (!published) {
            runCatching { created.release() }.let { }
            return null
        }
        return created
    }

    private suspend fun drainAndReleaseAudioTrack(
        gen: Long,
        expectedEndFrames: Long,
        sampleRateHz: Int,
    ) {
        val track = synchronized(audioTrackLock) { audioTrack } ?: return
        val sr = sampleRateHz.coerceAtLeast(8_000)

        while (generationCounter.get() == gen && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
            val head = readPlaybackHeadUnsigned(track, expectedEndFrames)
            if (head >= expectedEndFrames) break
            delay(20L)
        }

        if (generationCounter.get() != gen) {
            releaseAudioTrackImmediate()
            return
        }

        val ts = AudioTimestamp()
        var tailWaitMs = DEFAULT_HAL_DRAIN_MS
        if (runCatching { track.getTimestamp(ts) }.getOrDefault(false) && ts.framePosition >= 0L) {
            val lagFrames = (expectedEndFrames - ts.framePosition).coerceAtLeast(0L)
            if (lagFrames > 0L) {
                tailWaitMs = ((lagFrames * 1_000L) / sr.toLong()).coerceIn(DEFAULT_HAL_DRAIN_MS, MAX_HAL_DRAIN_MS)
            }
        }

        runCatching { track.stop() }.let { }

        val drainStartMs = System.currentTimeMillis()
        while (generationCounter.get() == gen) {
            val elapsed = System.currentTimeMillis() - drainStartMs
            if (elapsed >= tailWaitMs) break
            delay(25L)
        }

        if (generationCounter.get() != gen) {
            releaseAudioTrackImmediate()
            return
        }

        synchronized(audioTrackLock) {
            runCatching { track.release() }.let { }
            if (audioTrack === track) {
                audioTrack = null
                trackSampleRate = 0
                trackEncoding = 0
                trackChannels = 0
                trackFrameTracker.reset(generationCounter.get())
                activePlayWrittenTrackHead = 0L
            }
        }
    }

    private fun releaseAudioTrackImmediate() {
        synchronized(audioTrackLock) {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.release()
            }.let { }
            audioTrack = null
            trackSampleRate = 0
            trackEncoding = 0
            trackChannels = 0
            trackFrameTracker.reset(generationCounter.get())
            activePlayWrittenTrackHead = 0L
        }
    }

    private fun writeSliceToTrack(
        track: AudioTrack,
        data: ByteArray,
        startOffset: Int,
        length: Int,
        gen: Long,
    ): Int {
        var writtenTotal = 0
        var offset = startOffset
        val endOffset = startOffset + length
        while (offset < endOffset && generationCounter.get() == gen) {
            val written = track.write(data, offset, endOffset - offset, AudioTrack.WRITE_BLOCKING)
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
        private const val DEFAULT_HAL_DRAIN_MS = 160L
        private const val MAX_HAL_DRAIN_MS = 500L
    }
}
