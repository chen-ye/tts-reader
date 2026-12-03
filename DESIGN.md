---
name: TTS Reader
description: "The Quiet Console — a tonal Material Design 3 Reading Mode & Lookahead System TTS reader built on Deep Pine Teal and Mineral Mist."
colors:
  deep-pine-teal: "#0e6b5e"
  mint-container: "#a2f2e2"
  deep-pine-ink: "#00201b"
  muted-sage: "#4a635e"
  sage-container: "#cce8e1"
  sage-ink: "#06201b"
  steel-slate: "#436278"
  steel-container: "#c8e6ff"
  steel-ink: "#001e2e"
  recording-crimson: "#ba1a1a"
  crimson-container: "#ffdad6"
  crimson-ink: "#410002"
  mineral-mist: "#f5faf8"
  surface-container-lowest: "#ffffff"
  surface-container-low: "#eff5f2"
  surface-container: "#e9efed"
  surface-container-high: "#e3e9e7"
  surface-container-highest: "#dae5e1"
  ink-charcoal: "#171d1b"
  ink-muted: "#3f4946"
  outline-hairline: "#bfc9c5"
  night-pine-bg: "#0e1513"
  night-surface-low: "#171d1b"
  night-surface: "#1b211f"
  night-teal: "#86d6c6"
  night-teal-container: "#005046"
  night-coral: "#ffb4ab"
rounded:
  xs: "4px"
  sm: "8px"
  md: "10px"
  lg: "12px"
  xl: "16px"
  full: "9999px"
spacing:
  xs: "4px"
  sm: "6px"
  md: "8px"
  base: "10px"
  lg: "12px"
  gutter: "14px"
  xl: "16px"
  xxl: "24px"
---

# Design System: TTS Reader ("The Quiet Console")

- **Semantic Signal Rule**: Saturated `primary`, `tertiary`, and `error` containers are reserved strictly for active playback/word highlighting, AI Clean / readiness pills, and transport CTAs. Resting document surfaces and cards use neutral `surfaceContainer*` steps.
- **Dynamic-First Fallback Rule**: Composables strictly reference `MaterialTheme.colorScheme` roles (no hardcoded color literals in UI composables), enabling Material You dynamic color on Android 12+ with Pine-Teal / Mineral-Mist light and dark fallbacks.
- **Tonal Step Over Shadow Rule**: Separate reader setup banner, article surface, and bottom player console via `surfaceContainer*` tonal steps rather than drop shadows or heavy outlines.
- **Touch & Scale Discipline**: Maintain `>=48dp` minimum touch targets on all transport, scrub, sentence-tap, and picker controls with Material 3 typography scaling.
- **Platform Alignment (API 37.1 / Material 3)**: Built against `androidx.compose:compose-bom:2026.12.00`, `compileSdk = 37` (`compileSdkMinor = 1`), `targetSdk = 37`, `minSdk = 30`, `enableEdgeToEdge()`, `Scaffold` + `navigationBarsPadding()` / `imePadding()`, and predictive back enabled.
