# TTS Reader agent and engineering invariants

See `README.md` for the overview, build commands, and setup. This file records non-obvious runtime, ABI, extraction, audio, and verification invariants.

## 1. ML Kit GenAI Prompt (`genai-prompt:1.0.0-beta5`) ABI & Runtime Safety
- Avoid Kotlin DSL helpers (`generateContentRequest { ... }`, `modelConfig { ... }`) or default-argument constructors that may rely on `$default` stubs across ML Kit GenAI AAR updates. Always use explicit constructors/builders such as `GenerateContentRequest.Builder(SystemInstruction(...), TextPart(...)).apply { ... }.build()`.
- `NanoBlockFilter` runs strictly **non-blocking** in foreground `ReaderActivity` after deterministic extraction has already produced readable blocks. Never block playback start on Gemini Nano.
- Always catch `GenAiException` (`BACKGROUND_USE_BLOCKED`, `BUSY`, `NOT_AVAILABLE`, `NOT_SUPPORTED`, `REQUEST_TOO_LARGE`, etc.) and any unexpected runtime error, falling back silently to the deterministic blocks.

## 2. Accessibility Extraction & Single-Viewport OCR Invariants
- `AccessibilityTreeDistiller` is pure Kotlin with zero `android.*` imports so all three passes (prune/collapse/merge, candidate scoring, extraction/dedup) remain fast JVM-testable.
- Keep `typeViewSelected|typeViewScrolled|typeAnnouncement|typeWindowStateChanged|typeWindowContentChanged` in `res/xml/reader_accessibility_service.xml` so Chromium activates `kAXModeComplete` and `AccessibilityNodeSnapshotter` receives `AccessibilityNodeInfo.chromeRole`, `cssDisplay`, `targetUrl`, and `unclippedTop`/`unclippedBottom` extras.
- `ShareUrlExtractor.parseHtmlToDocument` runs Jsoup `preCleanDocument` before `Readability4J` and evaluates `selectBestContentRoot` against `<article>` / `<main>` / `[role=article]` before pruning terminal sections/carousels.
- Never hijack scrolling (`ACTION_SCROLL_FORWARD`) to scrape multi-page content. Triggered captures inspect `rootInActiveWindow` + `windows` once, and fall back to **single-viewport** `takeScreenshotOfWindow` (API 34+) or `takeScreenshot` (API 30+) + ML Kit OCR **only** when accessible prose is `< 80` chars.
- Respect Android's `333 ms` `takeScreenshot` cooldown (`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`) and handle `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` (`FLAG_SECURE`) cleanly.

## 3. Lookahead PCM Streaming (`TtsLookaheadEngine`) & `0..100` MediaSession
- Use `TextToSpeech.synthesizeToFile(..., params, tempFile, utteranceId)` targeting any user-selected engine (`io.github.chenye.genaitts`, `com.google.android.tts`, `app.marmalade.tts`, `com.brahmadeo.supertonic.tts`, etc.). When targeting `com.google.android.tts`, pass `Bundle("com.google.android.tts:DisableVoiceSelectionFallback" -> "true")` when a specific voice is selected.
- Stream `onAudioAvailable` PCM chunks directly into `AudioTrack` (`MODE_STREAM`) on the cold/active sentence, and inspect `WavAudioUtils.parseWavHeader(tempFile)` on `onDone` to recover any unstreamed PCM tail (so batch engines never truncate).
- Normalize `onRangeStart(start, end, frame)` with `WavAudioUtils.normalizeRangeStart` to handle both standard `(start, end, frame)` and AOSP `FileSynthesisCallback`'s swapped `(frame, start, end)` signature. Fall back gracefully to sentence-level highlighting if an engine emits zero `onRangeStart` markers.
- **Spoken `TextNormalizer` & `TextOffsetMapper`**: Keep `SentenceSegment.text` and `SegmentMatchKey` as clean display text; normalize spoken TTS text deterministically in `TextNormalizer` and map `onRangeStart` ranges back to display coordinates via piecewise `TextOffsetMapper` (returning `null` on pure insertions so UI falls back to sentence tint).
- **Asymmetric Breath-Group Chunking (`SynthChunkPacker`)**: When `breathGroupChunkingEnabled` is ON, keep the cold-start / post-seek chunk to 1 sentence for fast TTFB, then greedily pack adjacent sentences within the same `blockIndex` (never crossing headings/paragraphs) up to `targetChunkChars` (`150..600`, `+60` short-sentence `< 90`-char allowance, hard cap `600`). Estimate intra-chunk sentence boundaries proportionally when an engine emits 0 `onRangeStart` markers.
- **PCM `ChunkPostProcessor`**: Pure-Kotlin 16-bit PCM DSP (`-48 dBFS` edge dead-air trim preserving `18 ms` pre-roll / `25 ms` decay tail and shifting `WordMarker.frame` by `-trimmedLeadingFrames`, continuous `0.995`-pole DC-blocking HPF, `7 ms` Hann fade-in/out, gated `> -40 dBFS` RMS leveling to `0.11` with `+9 dB` cap / `0.7/0.3` `±2.5 dB` smoothing / `0.80` `tanh` soft-clip, and `300/625/800/700 ms` syntactic silence injection scaled by `(1f / sqrt(speechRate)).coerceIn(0.6f, 1.2f)`).
- Maintain **15s low / 45s high watermark** lookahead buffering and retain played PCM windows in `LookaheadBufferModel` for instant mid-sentence Pause/Resume and ±15s seeks without re-synthesis.
- **Scrub Model**: `ReaderPlaybackService` publishes `METADATA_KEY_DURATION = 100L`, `PlaybackStateCompat` `position = round(textProgress * 100)` (`0..100`), and `speed = 0.0f` so system scrub bars track text percentage without time drift. `onSeekTo` is debounced (500 ms) before jumping cleanly.

## 4. Compose & Build Rules
- **AGP 9 built-in Kotlin**: AGP `9.5.3` with Gradle `9.9.3` and Kotlin `2.5.0` via `org.jetbrains.kotlin.plugin.compose`. Do **not** apply `org.jetbrains.kotlin.android`.
- **SDK targets & Compose BOM**: `compileSdk = 37`, `compileSdkMinor = 1`, `targetSdk = 37`, `minSdk = 30`, `androidx.compose:compose-bom:2026.12.00`.
- **Kotlin 2.5.0 return-value checks**: Consume `Result` values from `runCatching { ... }` (e.g., `.let { }`).
- Avoid `material-icons-extended`; use curated vector drawables in `res/drawable/ic_*.xml`.
- **Launcher icon source of truth**: `scripts/generate_icon.py` generates `app/src/main/res/mipmap-anydpi/ic_launcher.xml` and `app/src/main/res/drawable/ic_launcher_{background,foreground,monochrome}.xml` (Direction B — Quiet Vessels). Do not hand-edit those XMLs; run `python3 scripts/generate_icon.py` to regenerate and `python3 scripts/generate_icon.py --check` to verify.
- Keep `>=48dp` minimum touch targets and `MaterialTheme.colorScheme` semantic roles (no hardcoded colors in composables).
- **Same-key debug signing**: `app/build.gradle.kts` configures `buildTypes.debug` to reuse `signingConfigs.release` when `hasReleaseSigning` is `true` (used by `./scripts/install-debug.sh` + `signing.env.op`), leaving the default debug keystore intact when signing env vars/properties are unset so CI and fresh checkouts work with zero setup.
