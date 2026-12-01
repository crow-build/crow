# Splash screen: tap to first frame, owned by Crow

Status: maintainer design, 2026-11-30, revised the same day after Gemini's review (see "Changes after review"). It closes the ROADMAP Phase 1 item for a unified splash screen built directly on Android platform APIs (no AndroidX dependency).

## Motivation and platform constraints

**Crow today:**
- `android.background` colors the window and the Android 12+ splash (`CrowThemeResources`).
- `CrowActivity.keepSplashWhile()` holds it with a polled predicate.
- Nothing else: no icon control, no exit animation, nothing below API 31.
- The theme doesn't make the system bars transparent or extend under the notch, so on API 26–30 the first frame can jump.

**AndroidX `core-splashscreen`:**
- **Two looks:** an imitation on API 23–30 that doesn't match 12+.
- **Two themes:** a splash theme plus a `postSplashScreenTheme` swap, which can flash the wrong theme.
- **No timeout:** a hang freezes the splash.
- **A hand-written exit:** a `SplashScreenView` you animate yourself; the default is a fade, and the icon is often clipped.

## Goals

1. **One look on every version (API 26+)**, defined in `crow.jsonc`.
2. **No flashing frame, no jump, no second theme**, and never a splash where Android itself wouldn't show one.
3. **A reactive hold with a timeout.**
4. **The exit is a Crow animation:** a spring, or the icon flying into the first screen.
5. **Reduced motion respected; animated icons play honestly.**
6. **Measured** on a real phone against an AndroidX splash app.

## Design

### 1. The look, in `crow.jsonc`

```jsonc
"android": {
  "background": "#09090B",          // exists: window and splash background
  "backgroundDark": "#000000",      // optional: dark-mode background (window and splash)
  "splash": {
    "icon": "@drawable/splash_icon",        // a resource; defaults to android.icon, as Android 12+ does
    "iconBackground": "#1F1F23"             // optional circle behind the icon
  }
}
```

- **Resources, not file paths:** `icon` takes `@drawable/…` or `@mipmap/…`, like `android.icon`, so density buckets and `drawable-night` work. Both build paths validate it.
- **`backgroundDark`** sits next to `background`, so apps without a custom splash also get a dark window.
- **No branding image and no animated-icon timing in version 1** (see "Changes after review").

**Generated resources** (both build paths; `checkBuildParity` covers them):
- **The color:** `@color/crow_window_background` in `values/`, overridden in `values-night/` when `backgroundDark` is set. Every attribute below points at it, so dark mode works on API 29+ for free.
- **System bars and the notch**, so the first frame matches the starting window:
  - transparent `statusBarColor` and `navigationBarColor`;
  - `enforceStatusBarContrast` and `enforceNavigationBarContrast` set to false (v29);
  - `windowLayoutInDisplayCutoutMode` set to `shortEdges` (v28) and `always` (v30);
  - light or dark bar icons computed from the background's luminance at build time: `windowLightStatusBar` in `values` and `values-night`, `windowLightNavigationBar` in v27.
- **API 31+:**
  - `windowSplashScreenBackground`;
  - `windowSplashScreenAnimatedIcon` (the icon);
  - `windowSplashScreenIconBackgroundColor` when set;
  - `windowSplashScreenBehavior="icon_preferred"` in v33, so notification and deep-link cold starts show the icon too, instead of Android 13's plain-color default.
- **API 26–30:** `windowBackground` is a generated `layer-list`:
  - the background color;
  - the icon centered at Android 12's geometry: a **288 dp** canvas with a 192 dp visible circle without `iconBackground`, or **240 dp** with a 160 dp circle with it;
  - an oval ring in the background color drawn over the icon to clip it to that circle (from the circle out past the canvas corners), the same trick AndroidX uses.
- **Crow's own theme attributes** (`crowSplashIcon`, `crowSplashIconBackground`, `crowSplashBackground`, declared in `crow-ui`'s `attrs.xml`) carry the same values to runtime, so `CrowActivity` reads them from the theme. There's no reflection, and night and density variants come free.
- **A custom `android.theme`:** together with `android.splash`, it's a build error unless that theme inherits `Crow.Theme`. At runtime, if the active theme has no Crow splash attributes, Crow shows no splash overlay.
- There is still **one theme**.

### 2. When Crow shows a splash at all

Crow's overlay appears **only where Android itself showed a splash**, and never invents one:

| Launch | Android | Crow |
|---|---|---|
| Cold start from the launcher | Splash | Takes over and runs the exit |
| Cold start from a notification or deep link | Splash, icon included with `icon_preferred` (API 33+); API 31–32 may skip it | Takes over if `onSplashScreenExit` fires; otherwise nothing |
| Back from Recents after process death (`savedInstanceState != null`) | A screenshot of the last screen, no splash | Nothing |
| In-task launch from another app (`standard` launch mode) | Normal activity transition | Nothing |
| Warm start (process alive, activity recreated) | Splash, solid color or none | Follows whether `onSplashScreenExit` fires |
| Hot start / `onNewIntent` | Nothing | Nothing |

- **API 31+: strictly listener-driven.** The overlay exists only if `onSplashScreenExit` fires. If `iconView` is missing or empty (a solid-color splash), Crow fades the background only and never adds an icon. Nothing ever waits on a callback that may not come.
- **API 26–30:** the overlay is shown only for a fresh task-root launch (`savedInstanceState == null`, `isTaskRoot`), which is when the `windowBackground` splash was visible. Once it's up, the window background becomes a plain color, so the logo never shows behind resizes, rotation or the keyboard.

### 3. The handover and the exit

- **API 31+, no gap:**
  1. In `onSplashScreenExit`, Crow reads `iconView`'s exact bounds (relative to `hostView`).
  2. It mounts its overlay underneath `SplashScreenView` at `t = 0`, flushes and draws one frame.
  3. Only after that frame is drawn does it remove `SplashScreenView` (`OnDrawListener` / `postOnAnimation`).
  4. Because the identical overlay is already painted underneath, no frame can be blank.
- **Animated icons (AVD):** Android 12+ plays them in a `SurfaceView` that Crow can't copy or resume. So Crow doesn't take over an animated icon. It keeps `SplashScreenView` for the icon's remaining animation time (none with reduced motion) and fades the platform view itself. The shared-element flight applies to static icons only. On API 26–30 a `windowBackground` can't animate, so animated icons are static there.
- **The default exit** is the same everywhere: the icon scales and fades on a `crow-motion` spring while the background dissolves.
- **The shared-element exit:** `Modifier.splashTarget()` marks where the icon should land.
  - The flight starts from the icon's **visible circle** (the canvas inset by a sixth on each side), not the padded canvas, so there's no size jump.
  - It uses a true crossfade (source fading out while the target fades in), not the opaque-photo flight shared elements use, so a transparent logo doesn't pop.
  - With no target mounted, or a zero-size one, it falls back to the default exit.
- **System bars during the overlay:** it registers `SystemBars(darkIcons = …)` from the splash background's luminance and releases it as the exit ends, so the first screen's own bar style takes over without a flash.
- **Input:** while held, the content under the overlay gets no touches, back presses or TalkBack focus. Touches pass through once the exit begins.
- **A configuration change mid-exit** (rotation, resize) finishes the exit at once instead of flying from stale coordinates.
- **Reduced motion:** a short crossfade.

### 4. The hold: reactive, with a timeout

```kotlin
@CrowApp
@Ui
fun App(store: AppStore) {
    SplashHold(until = { store.ready.value }, timeout = 3.seconds)
    …
}
```

- **The registry** lives in `WindowController` / `WindowStateModel` (`crow-runtime`, pure JVM), like `keepScreenOn`, with an `@Once` lambda. Disposing the owner releases the hold.
- **Holds release together:** the splash exits when every hold's `until` is true, observed after a flush. A hold that flips and mounts a screen with a second hold in the same flush keeps the splash up.
- **One-shot:** once the exit starts, later `SplashHold`s do nothing for the rest of the session.
- **The timeout** releases anyway and logs a warning in debug builds.
- **On API 31+** the first frame is held with a pre-draw listener that checks one cached boolean, while `until` itself is signal-tracked, not re-run each frame.
- **`reportFullyDrawn()`** is called only if at least one hold was registered, once, on the first frame drawn after release (a post-draw callback), so Play's time-to-full-display stays honest.
- **`keepSplashWhile()` is removed** (pre-1.0, unused in `apps/`).

### 5. Where the code lives (testability)

- **`crow-runtime`:** the hold registry, timeout and one-shot latch, fully tested on the JVM.
- **`crow-ui`:** the overlay and exit controller, attached to `CrowView`. `headless { }` gains an optional `splash` parameter, so `crow-ui-test` can render hold, exit, shared-element flight and reduced-motion frames and assert zero reactive leaks after it's gone.
- **`CrowActivity`:** only the Android hooks: `OnExitAnimationListener`, the pre-draw hold, `reportFullyDrawn`, the window-background swap, and reading the theme attributes. Robolectric tests on SDK 26, 29, 31, 33 and 35 cover the launch-type rules in §2.

### 6. Measured

- **Time to first frame (TTID) and to full display (TTFD)** on a real phone, release build, 20 runs each, raw `.jsonl` under `docs/benchmarks/`.
- **Compared against the same app on AndroidX `core-splashscreen`**, on the same API level with the same hold mechanism. Holding on 31+ delays TTID by design, so the comparison must hold the same way.
- **Frame-by-frame screen recordings** of both, from the launcher, a notification and Recents, to show there's no blank frame, no jump and no logo over a restored screen.
- **Emulator images:** API 29 or 30 (pre-12, dark mode, a notch), 31 (its non-launcher quirks) and 35 or 36 (`icon_preferred`).

## Slices

| Slice | What |
|---|---|
| P1 | `crow.jsonc` keys in both build paths; generated colors, bars, cutout, v31/v33 splash attributes, the API 26–30 `layer-list` with its ring, Crow's theme attributes, the custom-theme check; build parity |
| P2 | The hold registry in `crow-runtime`, `SplashHold`, the pre-draw hold, `reportFullyDrawn`; `keepSplashWhile` removed |
| P3 | The overlay and exit in `crow-ui` (default, shared element, reduced motion, bars, input, config change), the 31+ handover and the AVD path, the launch-type rules, the window-background swap |
| P4 | Measurement against AndroidX on a real phone, with recordings |

## Changes after review

Gemini reviewed the first draft on 2026-11-30. Taken in full:
- the icon geometry corrected (it was inverted);
- the listener-driven overlay, with no splash on Recents restores, in-task launches or skipped splashes, which the first draft got wrong;
- the one-frame-safe handover;
- the honest animated-icon path;
- bars, cutout and dark mode generated in the theme, on API 29+ too;
- the window-background swap;
- resource references and runtime theme attributes;
- the custom-theme check;
- the circular mask ring on API 26–30;
- the shared-element crossfade and visible-circle source;
- the hold's one-shot, chained-hold, disposal and input rules;
- honest `reportFullyDrawn`;
- the code split for headless tests.

**Cut from version 1:** the branding image (Android hides its view, and OEMs and window sizes treat it inconsistently) and automatic adaptive-icon foreground extraction (the default is `android.icon`, as Android 12+ uses).
