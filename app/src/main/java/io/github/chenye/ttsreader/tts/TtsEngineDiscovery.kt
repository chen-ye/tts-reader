package io.github.chenye.ttsreader.tts

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

data class TtsEngineInfo(
    val packageName: String,
    val label: String,
    val isSystemDefault: Boolean,
)

data class TtsVoiceInfo(
    val name: String,
    val localeTag: String,
    val isInstalled: Boolean,
    val requiresNetwork: Boolean,
    val isStarVoice: Boolean,
)

object TtsEngineDiscovery {

    const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
    const val GENAI_TTS_PACKAGE = "io.github.chenye.genaitts"
    const val GOOGLE_DISABLE_FALLBACK_KEY = "com.google.android.tts:DisableVoiceSelectionFallback"

    private val preferredOrder = listOf(
        GENAI_TTS_PACKAGE,
        GOOGLE_TTS_PACKAGE,
        "app.marmalade.tts",
        "com.brahmadeo.supertonic.tts",
    )

    fun discoverEngines(context: Context): List<TtsEngineInfo> {
        val pm = context.packageManager
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        val services = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(intent, 0)
        }

        val defaultPkg = runCatching {
            @Suppress("DEPRECATION")
            Settings.Secure.getString(context.contentResolver, Settings.Secure.TTS_DEFAULT_SYNTH)
        }.getOrNull()?.trim()

        return services
            .mapNotNull { info ->
                val pkg = info.serviceInfo?.packageName ?: return@mapNotNull null
                val label = runCatching {
                    info.loadLabel(pm).toString().trim()
                }.getOrNull().orEmpty().ifEmpty { pkg }
                TtsEngineInfo(
                    packageName = pkg,
                    label = label,
                    isSystemDefault = pkg == defaultPkg,
                )
            }
            .distinctBy { it.packageName }
            .sortedWith(
                compareBy<TtsEngineInfo>(
                    {
                        val idx = preferredOrder.indexOf(it.packageName)
                        if (idx >= 0) idx else Int.MAX_VALUE
                    },
                    { !it.isSystemDefault },
                    { it.label.lowercase(Locale.ROOT) },
                ),
            )
    }

    suspend fun discoverVoices(
        context: Context,
        enginePackage: String?,
    ): List<TtsVoiceInfo> {
        val deferred = CompletableDeferred<Int>()
        var tts: TextToSpeech? = null
        val created = withContext(Dispatchers.Main) {
            runCatching {
                if (enginePackage.isNullOrBlank()) {
                    TextToSpeech(context.applicationContext) { status ->
                        deferred.complete(status)
                    }
                } else {
                    TextToSpeech(context.applicationContext, { status ->
                        deferred.complete(status)
                    }, enginePackage)
                }
            }.getOrNull()
        } ?: return emptyList()
        tts = created

        return try {
            val status = withTimeoutOrNull(8_000L) { deferred.await() }
            if (status != TextToSpeech.SUCCESS) return emptyList()

            val rawVoices = withContext(Dispatchers.Main) {
                runCatching { tts.voices.orEmpty() }.getOrDefault(emptySet())
            }
            rawVoices
                .map { voice ->
                    val features = voice.features ?: emptySet()
                    val installed = !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                    val isStar = voice.name.contains("star", ignoreCase = true)
                    TtsVoiceInfo(
                        name = voice.name,
                        localeTag = voice.locale?.toLanguageTag().orEmpty().ifEmpty { "und" },
                        isInstalled = installed,
                        requiresNetwork = voice.isNetworkConnectionRequired,
                        isStarVoice = isStar,
                    )
                }
                .sortedWith(
                    compareBy<TtsVoiceInfo>(
                        { !it.isInstalled },
                        { !it.isStarVoice },
                        { !it.localeTag.startsWith("en", ignoreCase = true) },
                        { it.requiresNetwork },
                        { it.localeTag },
                        { it.name.lowercase(Locale.ROOT) },
                    ),
                )
        } finally {
            withContext(Dispatchers.Main) {
                runCatching { tts.shutdown() }.let { }
            }
        }
    }
}
