package io.github.chenye.ttsreader

import android.app.Application
import io.github.chenye.ttsreader.tts.AndroidPlaybackPlatform
import io.github.chenye.ttsreader.tts.PlaybackPlatform

open class ReaderApplication : Application() {
    internal open fun createPlaybackPlatform(): PlaybackPlatform {
        return AndroidPlaybackPlatform(applicationContext)
    }
}
