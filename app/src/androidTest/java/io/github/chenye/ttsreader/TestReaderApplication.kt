package io.github.chenye.ttsreader

import io.github.chenye.ttsreader.tts.PlaybackPlatform

class TestReaderApplication : ReaderApplication() {
    @Volatile
    internal var testPlatformFactory: (() -> PlaybackPlatform)? = null

    override fun createPlaybackPlatform(): PlaybackPlatform {
        return testPlatformFactory?.invoke() ?: super.createPlaybackPlatform()
    }
}
