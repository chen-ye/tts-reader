# TTS Reader Quirks & Mitigations

This document records Android framework, TTS engine, audio-HAL, and web-extraction quirks discovered in `tts-reader`, along with the provider-generic mitigations implemented in the app.

For engine-side synthesis quirks in GenAI System TTS itself, see [`genai-system-tts/QUIRKS.md`](https://github.com/chen-ye/genai-system-tts/blob/main/QUIRKS.md). For UI/token rules see [`DESIGN.md`](DESIGN.md), and for engineering invariants see [`AGENTS.md`](AGENTS.md).

---

## 1. Why `tts-reader` Needs Provider-Generic Mitigations

`tts-reader` targets Android's standard `TextToSpeech.synthesizeToFile` / `UtteranceProgressListener` contract across arbitrary user-selected engines (`TtsEngineDiscovery.preferredOrder`: `io.github.chenye.genaitts`, `com.google.android.tts`, `app.marmalade.tts`, `com.brahmadeo.supertonic.tts`, or any system/third-party engine) and across local speaker, wired, and Bluetooth audio routes (`AudioDeviceLatency`).

Relying on engine-specific package checks alone is brittle:
- **Updated or mixed-behavior engines**: An engine can change callback behavior across updates (for example, fixed GenAI System TTS emits rate-scaled `onRangeStart` frames while older or third-party engines may emit unscaled `1.0x` frames or no markers at all).
- **Direct Google TTS & OEM engines**: Users frequently run `com.google.android.tts` directly, which exhibits unscaled `1.0x` word markers at non-`1.0x` speeds, 200 ms marker quantization, silent fallback to default voices unless `TtsEngineDiscovery.GOOGLE_DISABLE_FALLBACK_KEY` (`"com.google.android.tts:DisableVoiceSelectionFallback" -> "true"`) is set in `TtsLookaheadEngine.submitSynthesizeToFile`, and neural utterance length ceilings.
- **AOSP `FileSynthesisCallback` & batch engines**:
  - `RangeStartOrderDetector` (`app/src/main/java/io/github/chenye/ttsreader/tts/AcousticClockTracker.kt`) and `WavAudioUtils.normalizeRangeStart` (`app/src/main/java/io/github/chenye/ttsreader/tts/WavAudioUtils.kt`) disambiguate standard `onRangeStart(start, end, frame)` (`RangeStartOrder.STANDARD`) from AOSP `FileSynthesisCallback.rangeStart(markerInFrames, start, end)` (`RangeStartOrder.AOSP_SWAPPED`) using bounds checks, word-boundary alignment, and monotonicity.
  - `TtsLookaheadEngine` (`app/src/main/java/io/github/chenye/ttsreader/tts/TtsLookaheadEngine.kt`) streams `onAudioAvailable` chunks live and also parses the synthesized temp WAV via `WavAudioUtils.parseWavFile` / `WavAudioUtils.parseWavBytes` on `onDone` to recover any unstreamed PCM tail from batch engines.

---

## 2. Unscaled `1.0x` `onRangeStart` Timepoints at `!= 1.0x` Speed (`AcousticSpanMarkerCalibrator`)

**File**: [`app/src/main/java/io/github/chenye/ttsreader/tts/AcousticClockTracker.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/AcousticClockTracker.kt)

### Symptom
Time-stretched engines (notably direct `com.google.android.tts`) report `onRangeStart` `frame` offsets in **pre-stretch `1.0x` time** even when `speechRate != 1.0` produces rate-stretched PCM (`actualFrame ≈ unscaled1xFrame / speechRate`). Without correction, word highlighting lags progressively behind audio at `rate > 1.0x` and finishes prematurely at `rate < 1.0x`. Conversely, blindly dividing every engine's markers by `speechRate` would **double-scale** compliant rate-scaled engines such as fixed GenAI System TTS (`[0, totalRawFrames]`).

### Mitigation (`AcousticSpanMarkerCalibrator` + `SessionMarkerTimebaseState`)
When `abs(speechRate - 1.0) > AcousticSpanMarkerCalibrator.RATE_EPSILON` (`0.02`), `AcousticSpanMarkerCalibrator.classifyTimebase` evaluates each non-empty marker list against the chunk's active speech span from `ChunkPostProcessor.processShorts`:

1. **Active-span normalization & boundary margins**:
   - Normalizes marker frames against `activeStart = firstActiveFrame` and `activeSpan = (lastActiveFrameExclusive - firstActiveFrame).coerceAtLeast(1)` rather than `[0, totalRawFrames]`, isolating active speech from leading/trailing TTS silence.
   - Computes `marginFrames = maxOf(baseMarginFrames, quantizedMarginFrames)`, where `BOUNDARY_MARGIN_MS = 80` ms and `quantizedMarginFrames = sampleRateHz / 5` (`200` ms) when `ChunkPostProcessor.isQuantized200msGrid` is true (with `feasibilityMarginFrames = maxOf(marginFrames, (quantizedMarginFrames / rate).roundToInt())` when `rate < 1.0` on a quantized grid).
2. **Physical overflow & feasibility gates**:
   - **Overflow guard (`rate > 1.0 + RATE_EPSILON`)**: If `maxFrame > lastActiveFrameExclusive + marginFrames` and `maxFrame / rate <= totalRawFrames + marginFrames`, `RATE_SCALED` is physically impossible -> `TimebaseClassification.UNSCALED_1X`.
   - **Feasibility gate**: If `maxFrame / rate > totalRawFrames + feasibilityMarginFrames` (typically when `rate < 1.0` and markers already span the full synthesized PCM), scaling by `1 / rate` would push markers past the buffer -> `TimebaseClassification.RATE_SCALED` (preventing double-scaling).
3. **Coverage gate**:
   - Requires `max(charStart) / effectiveTextLen >= MIN_SPAN_COVERAGE` (`0.55`), and `>= SINGLE_MARKER_MIN_COVERAGE` (`0.65`) when fewer than 2 markers exist; shorter/partial utterances return `TimebaseClassification.INDETERMINATE`.
4. **Per-hypothesis `200 ms` dequantization & adaptive separation (`0.85x..1.5x`)**:
   - Some engines quantize `onRangeStart` frames onto a `200 ms` (`sampleRateHz / 5`) grid (`ChunkPostProcessor.isQuantized200msGrid`: `>= 4/5` of markers within `±2` frames of the grid and first marker `>= sampleRateHz / 6`).
   - `classifyTimebase` runs `ChunkPostProcessor.dequantizeQuantizedMarkers` under **each** hypothesis before normalizing against `activeSpan`:
     - `RATE_SCALED` candidate uses `firstActiveFrame` as its initial bucket anchor;
     - `UNSCALED_1X` candidate uses `anchor1x = (firstActiveFrame.coerceAtLeast(0).toDouble() * rate).roundToInt()`.
   - Compares weighted L1 error `|obs - expectedFrac|` (with `weight = expectedFrac.coerceAtLeast(0.05)`) for `obsScaled` vs `obsUnscaled`, requiring both:
     - `ERROR_IMPROVEMENT_FACTOR = 0.60` (`errWinner < errOther * 0.60`), and
     - `adaptiveErrorSeparation(rate) = (SEPARATION_RATE_FACTOR * abs(1.0 - 1.0 / rate)).coerceIn(MIN_ERROR_SEPARATION_FLOOR, MIN_ERROR_SEPARATION_CEIL)` (`0.30 * |1 - 1/rate|` clamped to `[0.022, 0.08]`), calibrating sensitivity cleanly across `0.85x..1.5x` and returning `INDETERMINATE` when inconclusive.
5. **Session-level `INDETERMINATE` preservation (`SessionMarkerTimebaseState`)**:
   - `SessionMarkerTimebaseState` tracks `detectedUnscaled1x` across chunks in `TtsLookaheadEngine`.
   - `recordChunkClassification` updates `detectedUnscaled1x` on confident `UNSCALED_1X` (`true`) or `RATE_SCALED` (`false`), and preserves the existing state on `TimebaseClassification.INDETERMINATE` (or `speechRate` near `1.0x` / empty markers), so short headings or inconclusive clips use `fallbackTimebase(speechRate)` without resetting the session's established timebase. Reset occurs only on `release` or `updateSettings` when `enginePackage`, `voiceName`, or `speechRate` changes.
6. **Live cold-streaming consistency**:
   - During cold-start streaming (`TtsLookaheadEngine.streamAndBufferColdChunk`), `AudioTimelineEntry.SpeechEntry.liveMarkersProvider` calls `AcousticSpanMarkerCalibrator.calibrateStreamingMarkers` with `session.firstActiveFrame`, `session.trimmedLeadingFrames`, and `knownUnscaled1x = markerTimebaseState.detectedUnscaled1x`, producing the same dequantized, rate-calibrated, trim-shifted `(marker.frame - trimmedLeadingFrames).coerceAtLeast(0)` coordinates as post-processed cached buffers.

---

## 3. Neural TTS Long-Utterance Ceilings (`SynthChunkPacker` & `ReaderSettings`)

**Files**:
- [`app/src/main/java/io/github/chenye/ttsreader/tts/SynthChunkPacker.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/SynthChunkPacker.kt)
- [`app/src/main/java/io/github/chenye/ttsreader/storage/ReaderPreferences.kt`](app/src/main/java/io/github/chenye/ttsreader/storage/ReaderPreferences.kt)

### Symptom
Neural on-device/cloud TTS voices impose hard per-utterance synthesis limits (e.g., Google VoiceLM caps utterances at ~11.8 s / ~283k frames at 24 kHz, truncating or failing longer multi-sentence inputs). At the same time, synthesizing tiny single-sentence chunks creates choppy prosody and extra Binder/synthesis overhead.

### Mitigation
`SynthChunkPacker.pack` and `ReaderSettings` implement asymmetric breath-group chunking bounded below the neural ceiling:
- **Configurable range (`90..150` chars)**:
  - `ReaderSettings.DEFAULT_BREATH_GROUP_CHUNKING_ENABLED = true`
  - `ReaderSettings.MIN_TARGET_CHUNK_CHARS = 90`, `DEFAULT_TARGET_CHUNK_CHARS = 150`, `MAX_TARGET_CHUNK_CHARS = 150` (`TARGET_CHUNK_CHARS_STEP = 15`, snapped via `snapTargetChunkChars`).
  - `SynthChunkPacker`: `MIN_TARGET_CHUNK_CHARS = 90`, `DEFAULT_TARGET_CHUNK_CHARS = 150`, `HARD_MAX_CHUNK_CHARS = 150` (~9 s of speech, safely below ~11.8 s).
- **Packing rules**:
  - Cold-start / post-seek target sentences (`clampedStart`) and headings (`isHeading`) are kept as 1-sentence chunks for minimal time-to-first-byte and clean prosodic boundaries.
  - Adjacent sentences within the same `blockId` (never crossing headings or paragraph boundaries) are greedily merged up to `targetChunkChars.coerceIn(90, 150)`, with a short-sentence overflow allowance (`SHORT_SENTENCE_OVERFLOW_ALLOWANCE = 30` when `nextLen < SHORT_SENTENCE_THRESHOLD_CHARS` (`60`)), still strictly bounded by `HARD_MAX_CHUNK_CHARS = 150`.
  - **Long single sentences (`> 150` chars) stay intact**: `SynthChunkPacker.pack` never splits an individual `SentenceSegment`; the `150`-char cap only stops greedy merging of *additional* sentences onto the chunk.
  - When an engine emits zero `onRangeStart` markers, `SynthChunk.resolvePlaybackPosition` and `resolveByteOffsetForSentence` estimate intra-chunk sentence boundaries proportionally by spoken character offset.

---

## 4. Audio Boundary, Queue & HAL Drain Quirks

### 4.1 Consonant/Tail Clipping Prevention (`ChunkPostProcessor`)
**File**: [`app/src/main/java/io/github/chenye/ttsreader/tts/ChunkPostProcessor.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/ChunkPostProcessor.kt)

- TTS engines often pad utterances with variable leading/trailing silence, while naive aggressive trimming clips soft unvoiced onset consonants (`/s/`, `/f/`, `/t/`) or trailing breath decay.
- `ChunkPostProcessor` (both `processShorts` and `StreamingSession`) scans 10 ms windows (`EDGE_ANALYSIS_WINDOW_MS = 10`) against `EDGE_SILENCE_RMS_THRESHOLD = -54 dBFS` (`10^(-54/20)`), preserving `PRE_ROLL_MS = 18` ms before `firstActiveFrame` and `DECAY_TAIL_MS = 60` ms after `lastActiveFrameExclusive`, then applies a `HANN_FADE_MS = 7` ms raised-cosine Hann fade-in and fade-out at the trimmed boundaries.
- Additional continuous DSP across chunks: stateful DC-blocking HPF (`DC_HPF_POLE = 0.995`), gated RMS leveling above `-40 dBFS` (`ACTIVE_GATE_RMS_THRESHOLD`) toward `TARGET_ACTIVE_RMS = 0.11` (`MAX_UPWARD_GAIN = +9 dB`, `0.7 / 0.3` gain smoothing clamped to `±2.5 dB` per chunk), `SOFT_CLIP_THRESHOLD = 0.80` `tanh` soft-clipping, and rate-scaled syntactic silence pauses (`computeSyntacticPauseMs`: `300 ms` intra-paragraph, `625 ms` paragraph break, `800 ms` after heading, `700 ms` before heading, scaled by `(1.0 / sqrt(speechRate)).coerceIn(0.6, 1.2)`).

### 4.2 Non-Blocking `pause()` & Single-Thread Synthesis Queue Stalls (`PauseSynthesisGuard`)
**File**: [`app/src/main/java/io/github/chenye/ttsreader/tts/TtsLookaheadEngine.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/TtsLookaheadEngine.kt)

- **Quirk**: Android `TextToSpeech` executes synthesis sequentially on an engine service thread, and `tts.stop()` performs synchronous Binder IPC that can block while an engine is mid-inference. Calling `tts.stop()` before pausing `AudioTrack`—or synchronously on the Main/caller thread—causes perceptible pause lag or ANRs.
- **Mitigation**:
  - `TtsLookaheadEngine.pause()` captures `acousticFrameAtPause` and `timelineEntryAtPause`, calls `track.pause()` and `track.flush()` **first** under `audioTrackLock` for instant audio stop, cancels playback/lookahead jobs, and marks utterances cancelled.
  - `tts.stop()` is then dispatched asynchronously on `Dispatchers.IO` via `PauseSynthesisGuard.launchPauseStop` under `ttsLock`, gated by `shouldStopTtsOnPause(pausedGen, currentGen)` so a rapid `pause() -> playOrResume()` sequence never lets an old pause stop a newer playback generation.
  - `submitSynthesizeToFile` similarly checks `PauseSynthesisGuard.shouldSubmitSynthesis(expectedGen, currentGen, utterance.cancelled.get())` before calling `engine.synthesizeToFile(...)`.

### 4.3 `AudioTrack` HAL Drain & Post-Stop `routedDevice` Nulling (`AudioTrackDrainHelper` + `DrainDeviceTracker`)
**File**: [`app/src/main/java/io/github/chenye/ttsreader/tts/TtsLookaheadEngine.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/TtsLookaheadEngine.kt)

- **Quirk**:
  1. `AudioTrack.routedDevice` returns `null` after `track.stop()` / release transitions, so inspecting output routing after stopping the track loses whether audio is playing over local speakers vs. Bluetooth A2DP/SCO/BLE.
  2. Calling `track.release()` immediately after `track.write` or `track.stop()` truncates the tail buffered in the Android audio HAL / Bluetooth encoder pipeline, whereas polling indefinitely hangs if a HAL stalls `playbackHeadPosition`.
- **Mitigation**:
  - `TtsLookaheadEngine.drainAndReleaseAudioTrack` snapshots `currentTrack.routedDevice?.type` **before** calling `AudioTrackDrainHelper.drain` (which invokes `track.stop()`), seeding `DrainDeviceTracker` (backed by `lastRoutedDeviceType`) and updating it whenever `routedDevice` is non-zero.
  - `AudioTrackDrainHelper.drain` waits for `playbackHeadPosition` to reach `expectedEndFrames` (polling every `HEAD_POLL_INTERVAL_MS = 20` ms) with a `HEAD_STALL_TIMEOUT_MS = 1_000` ms stall timeout and `computeHeadWaitDeadlineMs` set to `nowMs + expectedDurationMs + MAX_HAL_DRAIN_MS` (`1_500` ms headroom added on top of expected remaining audio duration), then waits a device-aware tail drain (`TAIL_POLL_INTERVAL_MS = 25` ms) via `computeTailWaitMs` (which caps the tail drain phase at `MAX_HAL_DRAIN_MS = 1_500` ms):
    - **Calibrated** (`AcousticClockTracker.hasLockedTimestampLatency() == true` via fresh `AudioTimestamp` EMA): `maxOf(defaultHalDrainMs, deviceLatencyMs + 120 ms)` (`DEFAULT_HAL_DRAIN_MS = 350` ms, `CALIBRATED_TAIL_SAFETY_MARGIN_MS = 120` ms), capped at `1_500` ms.
    - **Uncalibrated** (`hasLockedTimestampLatency() == false`): `maxOf(defaultHalDrainMs, uncalibratedFloor, deviceLatencyMs + 250 ms)` (`UNCALIBRATED_TAIL_SAFETY_MARGIN_MS = 250` ms), using `UNCALIBRATED_LOCAL_DRAIN_MS = 400` ms for local/wired routes and `UNCALIBRATED_BLUETOOTH_DRAIN_MS = 650` ms for Bluetooth/BLE/hearing-aid routes (`AudioDeviceLatency.isBluetoothType`), capped at `1_500` ms.

### 4.4 Single-Flight TTS Binding, Cold-Queue Deferral & State Fencing (`TtsBindCoordinator` + `PlaybackStateReducer`)
**Files**: [`app/src/main/java/io/github/chenye/ttsreader/tts/TtsBindCoordinator.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/TtsBindCoordinator.kt), [`app/src/main/java/io/github/chenye/ttsreader/tts/PlaybackStateMachine.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/PlaybackStateMachine.kt), [`app/src/main/java/io/github/chenye/ttsreader/tts/PlaybackPlatform.kt`](app/src/main/java/io/github/chenye/ttsreader/tts/PlaybackPlatform.kt)

- **Quirk**: Concurrent play/seek/settings calls race `TextToSpeech` async initialization (`onInit`) and `shutdown()`; submitting lookahead before a cold engine emits `onBeginSynthesis` stalls Chunk 0 behind Chunk 1 on single-thread engine queues; and synthesis timeouts or dead binders leave a `Bound` handle poisoned until explicit rebind.
- **Mitigation**:
  - `TtsBindCoordinator` serializes binding across `Unbound -> Binding -> Bound -> Released` while keeping `createAndInit` / `shutdown` outside `ttsLock`, cleanly shuts down orphaned/cancelled instances, and exposes `currentBoundInstanceLocked()` so `submitSynthesizeToFile` never calls `synthesizeToFile` on an invalidated instance.
  - On poll timeouts or `ERROR` / `ERROR_SERVICE`, `TtsLookaheadEngine` calls `invalidateIfMatches(expectedInstance = engine)` so the next play binds a fresh instance, and `markFirstUtteranceSubmittedLocked` defers lookahead on cold first utterances until `SynthEvent.Begin` (while warm seeks prefetch immediately).
  - `PlaybackStateReducer` + `generationCounter` fencing enforce valid `PlaybackPhase` transitions, with `PlaybackPlatform` providing the JVM test seam for `TtsLookaheadEngineStateTest` and `PlaybackStateMachineTest`.

---

## 5. Chrome / WebView Extraction Context

- **Chromium `kAXModeComplete` activation**: `app/src/main/res/xml/reader_accessibility_service.xml` keeps `typeViewSelected|typeViewScrolled|typeAnnouncement|typeWindowStateChanged|typeWindowContentChanged` in `accessibilityEventTypes` so Chromium activates full web accessibility trees (`kAXModeComplete`) and `AccessibilityNodeSnapshotter` (`app/src/main/java/io/github/chenye/ttsreader/service/AccessibilityNodeSnapshotter.kt`) receives `chromeRole`, `cssDisplay`, `targetUrl`, and `unclippedTop`/`unclippedBottom` extras.
- **Compose `ViewFactoryHolder` WebView wrappers & isolated snapshot budgets**:
  - Jetpack Compose's `AndroidViewHolder` / `ViewFactoryHolder` reports `isVisibleToUser = false` while holding non-empty bounds and a visible `WebView` child. `AccessibilityTreeDistiller.pruneAndNormalize` lets `!isVisibleToUser` native wrappers pass only when they have a valid WebView descendant along a non-empty-bounds path (`hasValidWebViewDescendant`), while still pruning empty-bounds `0.dp` panes and `!isVisibleToUser` native subtrees with no WebView descendant.
  - `AccessibilityNodeSnapshotter` isolates each `WebView` subtree's node budget (`WEB_MAX_NODES = 25_000`) and depth origin from `NATIVE_MAX_NODES = 4_000` and from sibling `WebView`s in pagers, and falls back to `service.rootInActiveWindow` if `tallestWindow.root` returns `null`.
- **Single-viewport OCR & Share-sheet fallback**: `ReaderAccessibilityService` (`app/src/main/java/io/github/chenye/ttsreader/service/ReaderAccessibilityService.kt`) never hijacks scrolling (`ACTION_SCROLL_FORWARD`); it falls back to single-viewport screenshot + ML Kit OCR (`ScreenOcrExtractor`) only when accessible prose is `< 80` chars, respecting Android's `333 ms` `takeScreenshot` cooldown and `FLAG_SECURE` windows. For shared URLs, `ShareUrlExtractor` runs `preCleanDocument(rawDoc)` before `Readability4J`, and `selectBestContentRoot(readabilityRoot, cleanedDoc)` after `Readability4J`. See [`AGENTS.md`](AGENTS.md) and [`README.md`](README.md) for the full extraction invariants.
