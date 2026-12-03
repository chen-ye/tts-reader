# TTS Reader (Android)

An Android Reading Mode & Lookahead System Text-to-Speech reader built with Material Design 3 ("The Quiet Console"), Readability-style Accessibility tree distillation, single-viewport ML Kit OCR fallback, Share-sheet Readability4J URL extraction, optional Gemini Nano block cleaning, watermarked PCM lookahead streaming, and a `0..100` text-progress `MediaSession`.

## Architecture

- **Triggers & Extraction**:
  - `ReaderAccessibilityService`: Accessibility button & Quick Settings tile companion trigger; snapshots `rootInActiveWindow` + `windows`, runs `AccessibilityTreeDistiller`, and falls back to single-viewport screenshot + ML Kit OCR (`com.google.mlkit:text-recognition:16.0.1`) only when extracted prose `< 80` chars.
  - `ReaderTileService`: Quick Settings tile (`TileService`) linked to `ReaderAccessibilityService`.
  - `ShareUrlExtractor`: Handles `ACTION_SEND` (`text/plain`) URLs/text via OkHttp + `Readability4J`.
  - `NanoBlockFilter`: Optional non-blocking foreground cleanup via ML Kit `genai-prompt:1.0.0-beta5` with automatic silent fallback.
- **Lookahead Audio & MediaSession**:
  - `SentenceSplitter`: `BreakIterator.getSentenceInstance()` segmenting blocks into `SentenceSegment`s with global character offsets.
  - `TtsLookaheadEngine` + `LookaheadBufferModel`: `synthesizeToFile` PCM streaming directly into `AudioTrack`, RIFF/WAVE tail recovery, `onRangeStart` `(frame, start, end)` vs `(start, end, frame)` normalization for word highlighting, and **15s low / 45s high watermark** buffering with retained played audio window.
  - `ReaderPlaybackService`: `foregroundServiceType="mediaPlayback"` service exposing `MediaSessionCompat` (`DURATION = 100L`, `position = 0..100`, `speed = 0.0f`), 500 ms debounced seek, `Prev`/`Next` sentence, `±15s` custom actions, and `AudioFocus` handling.

## Toolchain & SDK

- **Gradle**: `9.9.3` (JDK 21)
- **Android Gradle Plugin**: `9.5.3` (AGP built-in Kotlin; `org.jetbrains.kotlin.android` is not applied)
- **Kotlin / Compose Compiler**: `2.5.0` (`org.jetbrains.kotlin.plugin.compose`)
- **Android SDK**: `compileSdk = 37` (`compileSdkMinor = 1`, `platforms;android-37.1`), `targetSdk = 37`, `minSdk = 30`
- **Compose & AndroidX**: `androidx.compose:compose-bom:2026.12.00`, `androidx.core:core-ktx:1.19.1`, `androidx.lifecycle:lifecycle-runtime-ktx:2.11.1`, `androidx.activity:activity-compose:1.13.0`, `kotlinx-coroutines-android:1.11.0`, `androidx.media:media:1.8.0`

## Build & Verify

```bash
./gradlew clean testDebugUnitTest lintDebug assembleDebug --console=plain
```

With Android Studio's bundled JBR on macOS:

```bash
./gradlew -Dorg.gradle.java.home="/Applications/Android Studio.app/Contents/jbr/Contents/Home" clean testDebugUnitTest lintDebug assembleDebug --console=plain
```
