package io.github.chenye.ttsreader.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale

internal interface TtsUtteranceCallbacks {
    fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int)
    fun onAudioAvailable(utteranceId: String?, audio: ByteArray?)
    fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int)
    fun onDone(utteranceId: String?)
    fun onError(utteranceId: String?, errorCode: Int)
    fun onStop(utteranceId: String?)
}

internal interface TtsBindingHandle {
    fun stop(): Boolean
    fun shutdown()
    fun synthesizeToFile(
        text: String,
        outFile: File,
        utteranceId: String,
        voiceName: String?,
        enginePackage: String?,
        speechRate: Float,
        pitch: Float,
    ): Int
}

internal interface AudioTrackHandle {
    val isInitialized: Boolean
    val isPlaying: Boolean
    fun play(): Boolean
    fun pause()
    fun flush()
    fun stop()
    fun release()
    fun writeBlocking(data: ByteArray, offset: Int, length: Int): Int
    fun readPlaybackHeadUnsigned(fallback: Long): Long
    fun readRoutedDeviceType(): Int
    fun readTimestamp(out: AudioTimestampSample): Boolean
}

internal data class AudioTimestampSample(
    var framePosition: Long = 0L,
    var nanoTime: Long = 0L,
)

internal interface PlaybackPlatform {
    val ioDispatcher: CoroutineDispatcher
    val mainDispatcher: CoroutineDispatcher
    val synthPollTimeoutMs: Long
    val lookaheadRetryDelayMs: Long
        get() = 250L
    fun logDebug(tag: String, message: String)
    fun createTempWavFile(prefix: String): File?
    suspend fun createAndInitTts(
        enginePackage: String?,
        listener: TtsUtteranceCallbacks,
    ): TtsBindingHandle?
    fun createAudioTrack(
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): AudioTrackHandle?
}

internal object TtsStatusCodes {
    const val SUCCESS = 0
    const val ERROR = -1
    const val ERROR_SYNTHESIS = -3
    const val ERROR_SERVICE = -4
}

internal class AndroidTtsBindingHandle(
    private val instance: TextToSpeech,
    private val cachedVoicesByLowerName: Map<String, Voice>,
) : TtsBindingHandle {

    private var appliedVoiceName: String? = null

    override fun stop(): Boolean {
        return runCatching { instance.stop() == TextToSpeech.SUCCESS }.getOrDefault(false)
    }

    override fun shutdown() {
        runCatching { instance.shutdown() }.let { }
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
        if (!voiceName.isNullOrBlank()) {
            val matched = cachedVoicesByLowerName[voiceName.lowercase(Locale.ROOT)]
            if (matched != null && appliedVoiceName != matched.name) {
                runCatching {
                    instance.setVoice(matched)
                    appliedVoiceName = matched.name
                }.let { }
            }
        } else if (appliedVoiceName != null) {
            runCatching {
                instance.language = Locale.getDefault()
                appliedVoiceName = null
            }.let { }
        }
        runCatching { instance.setSpeechRate(speechRate) }.let { }
        runCatching { instance.setPitch(pitch) }.let { }

        val params = Bundle().apply {
            if (enginePackage == TtsEngineDiscovery.GOOGLE_TTS_PACKAGE && !voiceName.isNullOrBlank()) {
                putString(TtsEngineDiscovery.GOOGLE_DISABLE_FALLBACK_KEY, "true")
            }
        }
        return runCatching {
            instance.synthesizeToFile(text, params, outFile, utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
    }
}

internal class AndroidAudioTrackHandle(
    private val track: AudioTrack,
) : AudioTrackHandle {
    private val timestampScratch = AudioTimestamp()

    override val isInitialized: Boolean
        get() = track.state == AudioTrack.STATE_INITIALIZED

    override val isPlaying: Boolean
        get() = track.playState == AudioTrack.PLAYSTATE_PLAYING

    override fun play(): Boolean =
        runCatching {
            track.play()
            true
        }.getOrDefault(false)

    override fun pause() {
        runCatching { track.pause() }.let { }
    }

    override fun flush() {
        runCatching { track.flush() }.let { }
    }

    override fun stop() {
        runCatching { track.stop() }.let { }
    }

    override fun release() {
        runCatching { track.release() }.let { }
    }

    override fun writeBlocking(data: ByteArray, offset: Int, length: Int): Int {
        return runCatching {
            track.write(data, offset, length, AudioTrack.WRITE_BLOCKING)
        }.getOrDefault(-1)
    }

    override fun readPlaybackHeadUnsigned(fallback: Long): Long {
        return runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(fallback)
    }

    override fun readRoutedDeviceType(): Int {
        return runCatching { track.routedDevice?.type ?: 0 }.getOrDefault(0)
    }

    override fun readTimestamp(out: AudioTimestampSample): Boolean {
        val ok = runCatching { track.getTimestamp(timestampScratch) }.getOrDefault(false)
        if (ok) {
            out.framePosition = timestampScratch.framePosition
            out.nanoTime = timestampScratch.nanoTime
        }
        return ok
    }
}

internal class AndroidPlaybackPlatform(
    private val appContext: Context,
) : PlaybackPlatform {
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main
    override val synthPollTimeoutMs: Long = 30_000L

    override fun logDebug(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun createTempWavFile(prefix: String): File? {
        return runCatching {
            File.createTempFile(prefix, ".wav", appContext.cacheDir)
        }.getOrNull()
    }

    override suspend fun createAndInitTts(
        enginePackage: String?,
        listener: TtsUtteranceCallbacks,
    ): TtsBindingHandle? {
        val deferred = CompletableDeferred<Int>()
        var created: TextToSpeech? = null
        return try {
            withContext(mainDispatcher) {
                created = runCatching {
                    if (enginePackage.isNullOrBlank()) {
                        TextToSpeech(appContext) { status -> deferred.complete(status) }
                    } else {
                        TextToSpeech(appContext, { status -> deferred.complete(status) }, enginePackage)
                    }
                }.getOrNull()
            }
            val instance = created ?: return null
            val status = withTimeoutOrNull(10_000L) { deferred.await() }
            if (status != TextToSpeech.SUCCESS) {
                withContext(NonCancellable + mainDispatcher) {
                    runCatching { instance.shutdown() }.let { }
                }
                created = null
                return null
            }

            val voiceMap = withContext(mainDispatcher) {
                instance.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit

                        override fun onBeginSynthesis(
                            utteranceId: String?,
                            sampleRateInHz: Int,
                            audioFormat: Int,
                            channelCount: Int,
                        ) = listener.onBeginSynthesis(utteranceId, sampleRateInHz, audioFormat, channelCount)

                        override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) =
                            listener.onAudioAvailable(utteranceId, audio)

                        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) =
                            listener.onRangeStart(utteranceId, start, end, frame)

                        override fun onDone(utteranceId: String?) =
                            listener.onDone(utteranceId)

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) =
                            listener.onError(utteranceId, TextToSpeech.ERROR_SYNTHESIS)

                        override fun onError(utteranceId: String?, errorCode: Int) =
                            listener.onError(utteranceId, errorCode)

                        override fun onStop(utteranceId: String?, interrupted: Boolean) =
                            listener.onStop(utteranceId)
                    },
                )
                runCatching {
                    instance.voices.orEmpty().associateBy { it.name.lowercase(Locale.ROOT) }
                }.getOrDefault(emptyMap())
            }

            val handle = AndroidTtsBindingHandle(instance, voiceMap)
            created = null
            handle
        } catch (t: Throwable) {
            created?.let { tts ->
                withContext(NonCancellable + mainDispatcher) {
                    runCatching { tts.shutdown() }.let { }
                }
            }
            throw t
        }
    }

    override fun createAudioTrack(
        sampleRateHz: Int,
        audioEncoding: Int,
        channelCount: Int,
    ): AudioTrackHandle? {
        val channelMask = if (channelCount >= 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val bpf = WavAudioUtils.bytesPerFrame(audioEncoding, channelCount).coerceAtLeast(1)
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelMask, audioEncoding)
            .coerceAtLeast(4096)
        val bufferSizeBytes = WavAudioUtils.alignedByteLength(
            maxOf(minBuf * 2, (sampleRateHz / 6) * bpf),
            bpf,
        ).coerceAtLeast(bpf)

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
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrNull() ?: return null
        return AndroidAudioTrackHandle(created)
    }
}
