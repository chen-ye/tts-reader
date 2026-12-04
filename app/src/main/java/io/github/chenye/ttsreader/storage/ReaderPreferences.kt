package io.github.chenye.ttsreader.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

data class ReaderSettings(
    val enginePackage: String? = null,
    val voiceName: String? = null,
    val speechRate: Float = DEFAULT_SPEECH_RATE,
    val pitch: Float = DEFAULT_PITCH,
    val aiCleanEnabled: Boolean = true,
    val autoPlayOnCapture: Boolean = true,
    val breathGroupChunkingEnabled: Boolean = DEFAULT_BREATH_GROUP_CHUNKING_ENABLED,
    val targetChunkChars: Int = DEFAULT_TARGET_CHUNK_CHARS,
) {
    companion object {
        const val DEFAULT_SPEECH_RATE = 1.0f
        const val DEFAULT_PITCH = 1.0f
        const val MIN_RATE = 0.5f
        const val MAX_RATE = 2.5f
        const val MIN_PITCH = 0.5f
        const val MAX_PITCH = 2.0f
        const val DEFAULT_BREATH_GROUP_CHUNKING_ENABLED = true
        const val DEFAULT_TARGET_CHUNK_CHARS = 360
        const val MIN_TARGET_CHUNK_CHARS = 150
        const val MAX_TARGET_CHUNK_CHARS = 600
        const val TARGET_CHUNK_CHARS_STEP = 30

        fun snapTargetChunkChars(chars: Int): Int {
            val clamped = chars.coerceIn(MIN_TARGET_CHUNK_CHARS, MAX_TARGET_CHUNK_CHARS)
            val steps = ((clamped - MIN_TARGET_CHUNK_CHARS).toFloat() / TARGET_CHUNK_CHARS_STEP.toFloat()).roundToInt()
            return (MIN_TARGET_CHUNK_CHARS + steps * TARGET_CHUNK_CHARS_STEP)
                .coerceIn(MIN_TARGET_CHUNK_CHARS, MAX_TARGET_CHUNK_CHARS)
        }
    }
}

class ReaderPreferences(
    private val prefs: SharedPreferences,
) {
    private val _settings = MutableStateFlow(readSnapshot())
    val settings: StateFlow<ReaderSettings> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = readSnapshot()
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    fun setEngineAndVoice(enginePackage: String?, voiceName: String?) {
        val cleanPkg = enginePackage?.trim()?.takeIf { it.isNotEmpty() }
        val cleanVoice = voiceName?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit {
            if (cleanPkg == null) remove(KEY_ENGINE_PACKAGE) else putString(KEY_ENGINE_PACKAGE, cleanPkg)
            if (cleanVoice == null) remove(KEY_VOICE_NAME) else putString(KEY_VOICE_NAME, cleanVoice)
        }
        _settings.value = readSnapshot()
    }

    fun setSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(ReaderSettings.MIN_RATE, ReaderSettings.MAX_RATE)
        prefs.edit { putFloat(KEY_SPEECH_RATE, clamped) }
        _settings.value = readSnapshot()
    }

    fun setPitch(pitch: Float) {
        val clamped = pitch.coerceIn(ReaderSettings.MIN_PITCH, ReaderSettings.MAX_PITCH)
        prefs.edit { putFloat(KEY_PITCH, clamped) }
        _settings.value = readSnapshot()
    }

    fun setAiCleanEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AI_CLEAN_ENABLED, enabled) }
        _settings.value = readSnapshot()
    }

    fun setAutoPlayOnCapture(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_PLAY_CAPTURE, enabled) }
        _settings.value = readSnapshot()
    }

    fun setBreathGroupChunkingEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BREATH_GROUP_CHUNKING_ENABLED, enabled) }
        _settings.value = readSnapshot()
    }

    fun setTargetChunkChars(chars: Int) {
        val snapped = ReaderSettings.snapTargetChunkChars(chars)
        prefs.edit { putInt(KEY_TARGET_CHUNK_CHARS, snapped) }
        _settings.value = readSnapshot()
    }

    private fun readSnapshot(): ReaderSettings {
        val engine = prefs.getString(KEY_ENGINE_PACKAGE, null)?.trim()?.takeIf { it.isNotEmpty() }
        val voice = prefs.getString(KEY_VOICE_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
        val rate = prefs.getFloat(KEY_SPEECH_RATE, ReaderSettings.DEFAULT_SPEECH_RATE)
            .coerceIn(ReaderSettings.MIN_RATE, ReaderSettings.MAX_RATE)
        val pitch = prefs.getFloat(KEY_PITCH, ReaderSettings.DEFAULT_PITCH)
            .coerceIn(ReaderSettings.MIN_PITCH, ReaderSettings.MAX_PITCH)
        val aiClean = prefs.getBoolean(KEY_AI_CLEAN_ENABLED, true)
        val autoPlay = prefs.getBoolean(KEY_AUTO_PLAY_CAPTURE, true)
        val breathGroup = prefs.getBoolean(
            KEY_BREATH_GROUP_CHUNKING_ENABLED,
            ReaderSettings.DEFAULT_BREATH_GROUP_CHUNKING_ENABLED,
        )
        val targetChunkChars = ReaderSettings.snapTargetChunkChars(
            prefs.getInt(KEY_TARGET_CHUNK_CHARS, ReaderSettings.DEFAULT_TARGET_CHUNK_CHARS),
        )
        return ReaderSettings(
            enginePackage = engine,
            voiceName = voice,
            speechRate = rate,
            pitch = pitch,
            aiCleanEnabled = aiClean,
            autoPlayOnCapture = autoPlay,
            breathGroupChunkingEnabled = breathGroup,
            targetChunkChars = targetChunkChars,
        )
    }

    companion object {
        private const val PREFS_NAME = "tts_reader_prefs"
        private const val KEY_ENGINE_PACKAGE = "engine_package"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_SPEECH_RATE = "speech_rate"
        private const val KEY_PITCH = "pitch"
        private const val KEY_AI_CLEAN_ENABLED = "ai_clean_enabled"
        private const val KEY_AUTO_PLAY_CAPTURE = "auto_play_capture"
        private const val KEY_BREATH_GROUP_CHUNKING_ENABLED = "breath_group_chunking_enabled"
        private const val KEY_TARGET_CHUNK_CHARS = "target_chunk_chars"

        @Volatile
        private var instance: ReaderPreferences? = null

        fun getInstance(context: Context): ReaderPreferences {
            return instance ?: synchronized(this) {
                instance ?: ReaderPreferences(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ).also { instance = it }
            }
        }
    }
}
