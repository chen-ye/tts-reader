package io.github.chenye.ttsreader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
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
    private val generationCounter = AtomicLong(0L)
    private val ttsLock = Any()

    private val _state = MutableStateFlow(PlaybackEngineState())
    val state: StateFlow<PlaybackEngineState> = _state.asStateFlow()

    @Volatile
    private var segments: List<SentenceSegment> = emptyList()

    @Volatile
    private var enginePackage: String? = null

    @Volatile
    private var voiceName: String? = null

    @Volatile
    private var speechRate: Float = 1.0f

    @Volatile
    private var pitch: Float = 1.0f

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var boundEnginePackage: String? = null

    @Volatile
    private var isPausedFlag = false

    @Volatile
    private var currentSentenceIndex = 0

    @Volatile
    private var currentByteOffset = 0

    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackEncoding = 0
    private var trackChannels = 0

    private var playbackJob: Job? = null
    private var lookaheadJob: Job? = null

    private sealed interface SynthEvent {
        data class Begin(val sampleRateHz: Int, val audioEncoding: Int, val channelCount: Int) : SynthEvent
        data class Chunk(val pcm: ByteArray) : SynthEvent
        data class Range(val marker: WordMarker) : SynthEvent
        data object Done : SynthEvent
        data class Error(val code: Int) : SynthEvent
        data object Stopped : SynthEvent
    }

    private class ActiveUtterance(
        val textLength: Int,
        val queue: LinkedBlockingQueue<SynthEvent> = LinkedBlockingQueue(),
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    private val activeUtterances = ConcurrentHashMap<String, ActiveUtterance>()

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
            u.queue.offer(SynthEvent.Range(marker))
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
        bufferModel.clear()
        segments = newSegments
        val clamped = if (newSegments.isEmpty()) 0 else startIndex.coerceIn(0, newSegments.lastIndex)
        currentSentenceIndex = clamped
        currentByteOffset = 0
        isPausedFlag = false
        _state.value = PlaybackEngineState(
            isPlaying = false,
            isBuffering = false,
            currentSentenceIndex = clamped,
            currentCharOffsetInSentence = 0,
            activeWordRange = null,
            bufferedAheadMs = 0L,
            totalSentences = newSegments.size,
            statusError = null,
        )
        Log.d(TAG, "setDocument segments=${newSegments.size} start=$clamped gen=$gen")
    }

    fun updateSettings(
        newEnginePackage: String?,
        newVoiceName: String?,
        newSpeechRate: Float,
        newPitch: Float,
    ) {
        val configChanged = enginePackage != newEnginePackage ||
            voiceName != newVoiceName ||
            speechRate != newSpeechRate ||
            pitch != newPitch
        enginePackage = newEnginePackage
        voiceName = newVoiceName
        speechRate = newSpeechRate
        pitch = newPitch

        if (configChanged && segments.isNotEmpty()) {
            val wasPlaying = _state.value.isPlaying
            val keepIndex = currentSentenceIndex
            generationCounter.incrementAndGet()
            cancelJobsAndAudio()
            bufferModel.clear()
            currentByteOffset = 0
            if (wasPlaying) {
                playFromSentence(keepIndex, 0)
            } else {
                _state.value = _state.value.copy(
                    currentSentenceIndex = keepIndex,
                    currentCharOffsetInSentence = 0,
                    activeWordRange = null,
                    bufferedAheadMs = 0L,
                )
            }
        }
    }

    fun playOrResume() {
        if (segments.isEmpty()) return
        if (_state.value.isPlaying) return
        if (isPausedFlag) {
            isPausedFlag = false
            playFromSentence(currentSentenceIndex, currentByteOffset)
        } else {
            playFromSentence(currentSentenceIndex, currentByteOffset)
        }
    }

    fun pause() {
        if (!_state.value.isPlaying && !isPausedFlag) return
        isPausedFlag = true
        generationCounter.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        runCatching { audioTrack?.pause() }.let { }
        _state.value = _state.value.copy(
            isPlaying = false,
            isBuffering = false,
        )
    }

    fun stop() {
        isPausedFlag = false
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        currentSentenceIndex = 0
        currentByteOffset = 0
        _state.value = _state.value.copy(
            isPlaying = false,
            isBuffering = false,
            currentSentenceIndex = 0,
            currentCharOffsetInSentence = 0,
            activeWordRange = null,
        )
    }

    fun jumpToSentence(index: Int, autoPlay: Boolean = true) {
        if (segments.isEmpty()) return
        val clamped = index.coerceIn(0, segments.lastIndex)
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        currentSentenceIndex = clamped
        currentByteOffset = 0
        bufferModel.pruneOutsideRetainedWindow(clamped)
        if (autoPlay) {
            isPausedFlag = false
            playFromSentence(clamped, 0)
        } else {
            isPausedFlag = true
            _state.value = _state.value.copy(
                isPlaying = false,
                isBuffering = false,
                currentSentenceIndex = clamped,
                currentCharOffsetInSentence = 0,
                activeWordRange = null,
                bufferedAheadMs = bufferModel.unplayedBufferedMs(clamped, 0),
            )
        }
    }

    fun seekByAudioMs(deltaMs: Long) {
        if (segments.isEmpty()) return
        val wasPlaying = _state.value.isPlaying
        val target = bufferModel.resolveSeekByAudioMs(
            currentSentenceIndex = currentSentenceIndex,
            currentByteOffset = currentByteOffset,
            deltaMs = deltaMs,
            totalSentences = segments.size,
        )
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        currentSentenceIndex = target.sentenceIndex
        currentByteOffset = target.byteOffset
        bufferModel.pruneOutsideRetainedWindow(target.sentenceIndex)
        if (wasPlaying) {
            isPausedFlag = false
            playFromSentence(target.sentenceIndex, target.byteOffset)
        } else {
            val buf = bufferModel.get(target.sentenceIndex)
            val wordRange = buf?.activeWordAtByteOffset(target.byteOffset)
            _state.value = _state.value.copy(
                currentSentenceIndex = target.sentenceIndex,
                currentCharOffsetInSentence = wordRange?.first ?: 0,
                activeWordRange = wordRange,
                bufferedAheadMs = bufferModel.unplayedBufferedMs(target.sentenceIndex, target.byteOffset),
            )
        }
    }

    fun release() {
        generationCounter.incrementAndGet()
        cancelJobsAndAudio()
        bufferModel.clear()
        releaseAudioTrack()
        synchronized(ttsLock) {
            runCatching { tts?.stop() }.let { }
            runCatching { tts?.shutdown() }.let { }
            tts = null
            boundEnginePackage = null
        }
    }

    private fun cancelJobsAndAudio() {
        playbackJob?.cancel()
        playbackJob = null
        lookaheadJob?.cancel()
        lookaheadJob = null
        for (u in activeUtterances.values) {
            u.cancelled.set(true)
            u.queue.offer(SynthEvent.Stopped)
        }
        synchronized(ttsLock) {
            runCatching { tts?.stop() }.let { }
        }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
        }.let { }
    }

    private fun playFromSentence(startIndex: Int, startByteOffset: Int) {
        val gen = generationCounter.incrementAndGet()
        val list = segments
        if (list.isEmpty()) return

        currentSentenceIndex = startIndex.coerceIn(0, list.lastIndex)
        currentByteOffset = startByteOffset.coerceAtLeast(0)

        playbackJob = scope.launch {
            var idx = currentSentenceIndex
            var offsetInSentence = currentByteOffset

            while (isActive && generationCounter.get() == gen && idx < list.size) {
                currentSentenceIndex = idx
                currentByteOffset = offsetInSentence
                bufferModel.pruneOutsideRetainedWindow(idx)

                val cached = bufferModel.get(idx)
                if (cached != null) {
                    _state.value = _state.value.copy(
                        isPlaying = true,
                        isBuffering = false,
                        currentSentenceIndex = idx,
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(idx, offsetInSentence),
                        statusError = null,
                    )
                    ensureLookaheadRunning(gen)
                    val completed = playBufferedSentence(gen, cached, offsetInSentence)
                    if (!completed || generationCounter.get() != gen) break
                } else {
                    _state.value = _state.value.copy(
                        isPlaying = true,
                        isBuffering = true,
                        currentSentenceIndex = idx,
                        currentCharOffsetInSentence = 0,
                        activeWordRange = null,
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(idx, 0),
                        statusError = null,
                    )
                    val completed = streamAndBufferColdSentence(gen, list[idx])
                    if (!completed || generationCounter.get() != gen) break
                    ensureLookaheadRunning(gen)
                }

                idx++
                offsetInSentence = 0
            }

            if (generationCounter.get() == gen && idx >= list.size) {
                // Finished full document cleanly
                currentSentenceIndex = 0
                currentByteOffset = 0
                isPausedFlag = false
                _state.value = _state.value.copy(
                    isPlaying = false,
                    isBuffering = false,
                    currentSentenceIndex = 0,
                    currentCharOffsetInSentence = 0,
                    activeWordRange = null,
                )
            }
        }
    }

    private fun ensureLookaheadRunning(gen: Long) {
        if (lookaheadJob?.isActive == true) return
        lookaheadJob = scope.launch {
            while (isActive && generationCounter.get() == gen) {
                val list = segments
                val nextIdx = bufferModel.nextSentenceToPrefetch(
                    currentSentenceIndex = currentSentenceIndex,
                    currentByteOffset = currentByteOffset,
                    totalSentences = list.size,
                )
                if (nextIdx == null) {
                    delay(250L)
                    continue
                }
                val result = synthesizeSentenceToBuffer(gen, list[nextIdx])
                if (result != null && generationCounter.get() == gen) {
                    bufferModel.put(result)
                    _state.value = _state.value.copy(
                        bufferedAheadMs = bufferModel.unplayedBufferedMs(currentSentenceIndex, currentByteOffset),
                    )
                } else {
                    delay(250L)
                }
            }
        }
    }

    private suspend fun playBufferedSentence(
        gen: Long,
        buffer: SentenceAudioBuffer,
        startByteOffset: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        if (buffer.pcmData.isEmpty()) return@withContext true
        val track = obtainAudioTrack(buffer.sampleRateHz, buffer.audioEncoding, buffer.channelCount)
            ?: return@withContext false

        val bytesPerFrame = buffer.bytesPerFrame.coerceAtLeast(1)
        val alignedStart = ((startByteOffset.coerceIn(0, buffer.pcmData.size)) / bytesPerFrame) * bytesPerFrame
        val baseHeadFrames = runCatching { track.playbackHeadPosition }.getOrDefault(0)
        val startFrameInSentence = alignedStart / bytesPerFrame
        val sentenceFrames = buffer.pcmData.size / bytesPerFrame

        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            track.play()
        }

        val markerJob = launch {
            while (isActive && generationCounter.get() == gen) {
                val headNow = runCatching { track.playbackHeadPosition }.getOrDefault(baseHeadFrames)
                val playedFrames = (headNow - baseHeadFrames).coerceAtLeast(0)
                val sentenceFrame = (startFrameInSentence + playedFrames).coerceIn(0, sentenceFrames)
                currentByteOffset = (sentenceFrame * bytesPerFrame).coerceIn(0, buffer.pcmData.size)

                val wordRange = SentenceAudioBuffer.activeWordAtFrame(sentenceFrame, buffer.wordMarkers)
                _state.value = _state.value.copy(
                    currentCharOffsetInSentence = wordRange?.first ?: 0,
                    activeWordRange = wordRange,
                    bufferedAheadMs = bufferModel.unplayedBufferedMs(buffer.sentenceIndex, currentByteOffset),
                )
                if (playedFrames >= sentenceFrames - startFrameInSentence) break
                delay(40L)
            }
        }

        try {
            var writeOffset = alignedStart
            val chunkSize = (buffer.sampleRateHz / 25) * bytesPerFrame // ~40ms chunks for fast cancellation/pause
            while (writeOffset < buffer.pcmData.size) {
                if (!isActive || generationCounter.get() != gen) {
                    return@withContext false
                }
                val len = minOf(chunkSize.coerceAtLeast(bytesPerFrame), buffer.pcmData.size - writeOffset)
                val written = track.write(buffer.pcmData, writeOffset, len, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    return@withContext false
                }
                writeOffset += written
            }
            // Wait until the queued audio frames for this sentence actually finish playing
            val expectedEndHead = baseHeadFrames + (sentenceFrames - startFrameInSentence)
            while (isActive && generationCounter.get() == gen) {
                val head = runCatching { track.playbackHeadPosition }.getOrDefault(expectedEndHead)
                if (head >= expectedEndHead) break
                delay(25L)
            }
            return@withContext generationCounter.get() == gen
        } finally {
            markerJob.cancel()
        }
    }

    private suspend fun streamAndBufferColdSentence(
        gen: Long,
        segment: SentenceSegment,
    ): Boolean = withContext(Dispatchers.IO) {
        val engine = ensureTtsBound() ?: run {
            _state.value = _state.value.copy(
                isPlaying = false,
                isBuffering = false,
                statusError = "Unable to bind selected TTS engine",
            )
            return@withContext false
        }

        val tempFile = runCatching {
            File.createTempFile("ttsreader_", ".wav", context.cacheDir)
        }.getOrNull() ?: return@withContext false

        val utteranceId = UUID.randomUUID().toString()
        val utterance = ActiveUtterance(textLength = segment.text.length)
        activeUtterances[utteranceId] = utterance

        val markers = Collections.synchronizedList(mutableListOf<WordMarker>())
        val pcmAccumulator = ByteArrayOutputStream()
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        var track: AudioTrack? = null
        var baseHeadFrames = 0
        var streamedBytes = 0L

        try {
            val enqueueStatus = submitSynthesizeToFile(engine, segment.text, tempFile, utteranceId)
            if (enqueueStatus != TextToSpeech.SUCCESS) {
                _state.value = _state.value.copy(
                    isPlaying = false,
                    isBuffering = false,
                    statusError = "TTS synthesis failed (code=$enqueueStatus)",
                )
                return@withContext false
            }

            val markerJob = launch {
                while (isActive && generationCounter.get() == gen) {
                    val activeTrack = track
                    if (activeTrack != null && markers.isNotEmpty()) {
                        val bpf = WavAudioUtils.bytesPerFrame(encoding, channels).coerceAtLeast(1)
                        val headNow = runCatching { activeTrack.playbackHeadPosition }.getOrDefault(baseHeadFrames)
                        val playedFrames = (headNow - baseHeadFrames).coerceAtLeast(0)
                        currentByteOffset = (playedFrames * bpf).coerceAtLeast(0)
                        val snapshot = synchronized(markers) { markers.toList() }
                        val wordRange = SentenceAudioBuffer.activeWordAtFrame(playedFrames, snapshot)
                        _state.value = _state.value.copy(
                            currentCharOffsetInSentence = wordRange?.first ?: 0,
                            activeWordRange = wordRange,
                        )
                    }
                    delay(40L)
                }
            }

            try {
                while (isActive && generationCounter.get() == gen && !utterance.cancelled.get()) {
                    val event = utterance.queue.poll(30_000L, TimeUnit.MILLISECONDS)
                        ?: break
                    when (event) {
                        is SynthEvent.Begin -> {
                            sampleRate = event.sampleRateHz
                            encoding = event.audioEncoding
                            channels = event.channelCount
                            if (track == null) {
                                track = obtainAudioTrack(sampleRate, encoding, channels)
                                if (track != null) {
                                    baseHeadFrames = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                        track.play()
                                    }
                                    _state.value = _state.value.copy(isBuffering = false)
                                }
                            }
                        }
                        is SynthEvent.Chunk -> {
                            if (track == null) {
                                track = obtainAudioTrack(sampleRate, encoding, channels)
                                if (track != null) {
                                    baseHeadFrames = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                        track.play()
                                    }
                                    _state.value = _state.value.copy(isBuffering = false)
                                }
                            }
                            pcmAccumulator.write(event.pcm)
                            streamedBytes += event.pcm.size.toLong()
                            val activeTrack = track
                            if (activeTrack != null) {
                                writeAllToTrack(activeTrack, event.pcm, gen)
                            }
                        }
                        is SynthEvent.Range -> {
                            synchronized(markers) { markers += event.marker }
                        }
                        is SynthEvent.Done -> {
                            val wav = WavAudioUtils.parseWavFile(tempFile)
                            if (wav != null && wav.dataSize > streamedBytes) {
                                sampleRate = wav.sampleRateHz
                                encoding = wav.audioEncoding
                                channels = wav.channelCount
                                if (track == null) {
                                    track = obtainAudioTrack(sampleRate, encoding, channels)
                                    if (track != null) {
                                        baseHeadFrames = runCatching { track.playbackHeadPosition }.getOrDefault(0)
                                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                            track.play()
                                        }
                                        _state.value = _state.value.copy(isBuffering = false)
                                    }
                                }
                                readTailBytes(tempFile, wav.dataOffset + streamedBytes, wav.dataSize - streamedBytes) { buf, len ->
                                    pcmAccumulator.write(buf, 0, len)
                                    val slice = if (len == buf.size) buf else buf.copyOf(len)
                                    track?.let { writeAllToTrack(it, slice, gen) }
                                }
                            }
                            val fullPcm = pcmAccumulator.toByteArray()
                            val sortedMarkers = synchronized(markers) { markers.sortedBy { it.frame } }
                            bufferModel.put(
                                SentenceAudioBuffer(
                                    sentenceIndex = segment.index,
                                    sampleRateHz = sampleRate,
                                    audioEncoding = encoding,
                                    channelCount = channels,
                                    pcmData = fullPcm,
                                    wordMarkers = sortedMarkers,
                                ),
                            )

                            val activeTrack = track
                            if (activeTrack != null && fullPcm.isNotEmpty()) {
                                val bpf = WavAudioUtils.bytesPerFrame(encoding, channels).coerceAtLeast(1)
                                val totalFrames = fullPcm.size / bpf
                                val expectedEnd = baseHeadFrames + totalFrames
                                while (isActive && generationCounter.get() == gen) {
                                    val head = runCatching { activeTrack.playbackHeadPosition }.getOrDefault(expectedEnd)
                                    if (head >= expectedEnd) break
                                    delay(25L)
                                }
                            }
                            return@withContext generationCounter.get() == gen
                        }
                        is SynthEvent.Error -> {
                            _state.value = _state.value.copy(
                                isPlaying = false,
                                isBuffering = false,
                                statusError = "TTS error (code=${event.code})",
                            )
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
        }
    }

    private suspend fun synthesizeSentenceToBuffer(
        gen: Long,
        segment: SentenceSegment,
    ): SentenceAudioBuffer? = withContext(Dispatchers.IO) {
        if (generationCounter.get() != gen) return@withContext null
        val engine = ensureTtsBound() ?: return@withContext null
        val tempFile = runCatching {
            File.createTempFile("ttsreader_la_", ".wav", context.cacheDir)
        }.getOrNull() ?: return@withContext null

        val utteranceId = UUID.randomUUID().toString()
        val utterance = ActiveUtterance(textLength = segment.text.length)
        activeUtterances[utteranceId] = utterance

        val pcmAccumulator = ByteArrayOutputStream()
        val markers = mutableListOf<WordMarker>()
        var sampleRate = WavAudioUtils.DEFAULT_SAMPLE_RATE_HZ
        var encoding = WavAudioUtils.ENCODING_PCM_16BIT
        var channels = WavAudioUtils.DEFAULT_CHANNEL_COUNT
        var streamedBytes = 0L

        try {
            val enqueueStatus = submitSynthesizeToFile(engine, segment.text, tempFile, utteranceId)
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
                    is SynthEvent.Range -> {
                        markers += event.marker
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
                        return@withContext SentenceAudioBuffer(
                            sentenceIndex = segment.index,
                            sampleRateHz = sampleRate,
                            audioEncoding = encoding,
                            channelCount = channels,
                            pcmData = pcmAccumulator.toByteArray(),
                            wordMarkers = markers.sortedBy { it.frame },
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

    private fun obtainAudioTrack(
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): AudioTrack? {
        val existing = audioTrack
        if (existing != null &&
            trackSampleRate == sampleRateHz &&
            trackEncoding == audioEncoding &&
            trackChannels == channelCount &&
            existing.state == AudioTrack.STATE_INITIALIZED
        ) {
            return existing
        }

        releaseAudioTrack()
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

        audioTrack = created
        trackSampleRate = sampleRateHz
        trackEncoding = audioEncoding
        trackChannels = channelCount
        return created
    }

    private fun releaseAudioTrack() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }.let { }
        audioTrack = null
        trackSampleRate = 0
        trackEncoding = 0
        trackChannels = 0
    }

    private fun writeAllToTrack(track: AudioTrack, data: ByteArray, gen: Long) {
        var offset = 0
        while (offset < data.size && generationCounter.get() == gen) {
            val written = track.write(data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) break
            offset += written
        }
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
    }
}
