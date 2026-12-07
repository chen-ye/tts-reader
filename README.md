# TTS Reader (Android)

An Android Reading Mode & Lookahead System Text-to-Speech reader built with Material Design 3 ("The Quiet Console"), a translucent-scrim popover sheet, continuous prose with word-level highlighting, Readability-style Accessibility tree distillation, single-viewport ML Kit OCR fallback, Share-sheet Readability4J URL extraction, optional Gemini Nano block cleaning, watermarked PCM lookahead streaming, and a `0..100` text-progress `MediaSession`.

<p align="center">
  <img src="docs/screenshots/pixel-11-pro.png" width="340" alt="TTS Reader popover sheet on Pixel 11 Pro showing extracted article prose with active word highlighting and lookahead playback controls" />
</p>

## Architecture

- **Popover Sheet & Continuous Prose UI**:
  - `ReaderActivity` (`Theme.Reader.Sheet`, `singleTask`, `excludeFromRecents`): Launches as a translucent-scrim popover sheet (`28dp` rounded top corners, drag handle, tap-scrim or swipe-down to dismiss, and swipe-up or expand toggle for full-screen reading with predictive back collapse).
  - `ReaderDocumentView`: Renders an editorial header (extraction method pill, source app/domain, read time & word count, headline) above continuous flowing prose (`AnnotatedString` paragraphs constrained to `680dp` max width, tap-any-sentence to jump/play, subtle active-sentence tint, and bold `primaryContainer` word highlighting).
  - `BottomPlayerBar`: `0..100` text-progress scrub bar, live sentence counter & lookahead buffer telemetry, and 5-action transport (`Prev`, `-15s`, `Play/Pause`, `+15s`, `Next`).
  - `VoicePickerSheet`: Discovers installed Android TTS engines (such as [`GenAI System TTS`](https://github.com/chen-ye/genai-system-tts) and Google TTS) and voices with `0.5x`–`2.5x` speed and `0.5x`–`2.0x` pitch controls.
- **Triggers & Extraction**:
  - `ReaderAccessibilityService` & `ReaderTileService`: Accessibility button and Quick Settings tile companion trigger; enables Chromium `kAXModeComplete` via `reader_accessibility_service.xml` event types, snapshots `rootInActiveWindow` + `windows` (including `chromeRole`, `cssDisplay`, and unclipped bounds extras via `AccessibilityNodeSnapshotter`), runs `AccessibilityTreeDistiller`, and falls back to single-viewport `takeScreenshotOfWindow` / `takeScreenshot` + ML Kit OCR (`com.google.mlkit:text-recognition:16.0.1`) only when extracted prose is `< 80` chars.
  - `ShareUrlExtractor`: Handles `ACTION_SEND` (`text/plain`) URLs/text via OkHttp + Jsoup DOM pre-cleaning (`preCleanDocument`, `selectBestContentRoot`) + `Readability4J`.
  - `NanoBlockFilter`: Optional non-blocking foreground cleanup via ML Kit `genai-prompt:1.0.0-beta5` (on-device Gemini Nano via AICore on supported devices such as Pixel 11 Pro) with automatic silent fallback.
- **Lookahead Audio & MediaSession**:
  - `SentenceSplitter`: `BreakIterator.getSentenceInstance()` segmenting blocks into `SentenceSegment`s with global character offsets.
  - `TtsLookaheadEngine` + `LookaheadBufferModel`: `synthesizeToFile` PCM streaming directly into `AudioTrack` (`MODE_STREAM`), RIFF/WAVE tail recovery, `onRangeStart` `(frame, start, end)` vs `(start, end, frame)` normalization for word highlighting, and **15s low / 45s high watermark** buffering with retained played audio window.
  - `ReaderPlaybackService`: `foregroundServiceType="mediaPlayback"` service exposing framework `android.media.session.MediaSession` (`DURATION = 100L`, `position = 0..100`, `speed = 0.0f`), 500 ms debounced seek, `Prev`/`Next` sentence, `±15s` custom actions, and `AudioFocus` handling.

## Engine & Platform Quirks

See [`QUIRKS.md`](QUIRKS.md) for provider-generic mitigations covering unscaled `1.0x` `onRangeStart` calibration (`AcousticSpanMarkerCalibrator`), `150`-char breath-group ceilings (`SynthChunkPacker`), `-54 dBFS` / `7 ms` Hann boundary DSP (`ChunkPostProcessor`), non-blocking `pause()` (`PauseSynthesisGuard`), Bluetooth-aware `AudioTrack` HAL drain (`AudioTrackDrainHelper`), and Chromium `kAXModeComplete` extraction. For engine-side synthesis quirks, see [`genai-system-tts/QUIRKS.md`](https://github.com/chen-ye/genai-system-tts/blob/main/QUIRKS.md). See [`DESIGN.md`](DESIGN.md) for the UI design system and [`AGENTS.md`](AGENTS.md) for engineering invariants.

## Toolchain & SDK

- **Gradle**: `9.9.3` (JDK 25 LTS; works on JDK 21+)
- **Android Gradle Plugin**: `9.5.3` (AGP built-in Kotlin; `org.jetbrains.kotlin.android` is not applied)
- **Kotlin / Compose Compiler**: `2.5.0` (`org.jetbrains.kotlin.plugin.compose`)
- **Android SDK**: `compileSdk = 37` (`compileSdkMinor = 1`, `platforms;android-37.1`), `targetSdk = 37`, `minSdk = 30`
- **Compose & AndroidX**: `androidx.compose:compose-bom:2026.12.00`, `androidx.core:core-ktx:1.19.1`, `androidx.lifecycle:lifecycle-runtime-ktx:2.11.1`, `androidx.activity:activity-compose:1.13.0`, `kotlinx-coroutines-android:1.11.0`
- **Extraction & ML Kit**: `okhttp:5.5.1`, `readability4j:1.0.8`, `jsoup:1.24.1`, `com.google.mlkit:text-recognition:16.0.1`, `com.google.mlkit:genai-prompt:1.0.0-beta5`

## Build & Verify

```bash
./gradlew clean testDebugUnitTest lintDebug assembleDebug --console=plain
```

If no system JDK or `JAVA_HOME` is configured on macOS, you can fall back to Android Studio's bundled JBR with `JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew ...` (so both the `gradlew` wrapper and Gradle daemon use Studio's JBR).

### Testing (Robolectric UI & Instrumented E2E)

- **Robolectric Compose UI tests**: Unit tests under `app/src/test/` run on Robolectric `4.18.1` with `@Config(sdk = [35])` and `unitTests.isIncludeAndroidResources = true`; `debugImplementation("androidx.compose.ui:ui-test-manifest")` isolates test activity manifest entries from `release` builds.
- **Instrumented E2E tests**: `TestReaderRunner` swaps `ReaderApplication` for `TestReaderApplication` to inject test `PlaybackPlatform` doubles, `TestHostApp` + `TestHostAppComponentFactory` host the embedded Compose `WebViewTestHostActivity`, and `UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` keeps `ReaderAccessibilityService` active during instrumentation. Run on an emulator with:

```bash
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest --console=plain
```

### Same-key local debug install (1Password)

To build and install a local `debug` APK signed with the same key as GitHub Releases (updating in place over `prerelease` or tagged release installs without uninstalling):

```bash
./scripts/install-debug.sh
```

By default this runs `installDebug`; pass any Gradle tasks to override (for example `./scripts/install-debug.sh assembleDebug`). It resolves `signing.env.op` and the keystore attachment via the 1Password CLI (`OP_ACCOUNT` defaults to `my.1password.com`).
