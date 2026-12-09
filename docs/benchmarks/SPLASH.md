# Splash screen: Crow against AndroidX

Slice P4 of [the splash design](../proposal/SPLASH.md): does Crow's splash, built directly on platform APIs, cost start-up time, and does it hand over as cleanly as AndroidX's `core-splashscreen` on a real phone?

## Bench

Two apps with the same screen: `LabScreen` (a 96 dp logo, a title and 24 rows) behind a splash showing the same icon on `#09090B`, both holding the splash until a 400 ms load finishes.

- `benchmarks/splash-crow`: a `crow.jsonc` app (`android.splash.icon`), which holds with `SplashHold(until = { Startup.loaded.value })`. Crow's generated theme and `CrowActivity` do the rest.
- `benchmarks/splash-androidx`: an `android.application` with `Theme.SplashScreen`, `installSplashScreen()` and `setKeepOnScreenCondition { !Startup.loaded.value }`, rendering the same Crow UI in a `CrowView`. It calls `reportFullyDrawn()` after the first frame past the hold, which is what Crow does on its own.

Both are `release` R8 builds, compiled with `cmd package compile -m speed`.

## Phone: Snapdragon 695 (2026-12-09)

Xiaomi `2201116SG` (Snapdragon 695, Android 13 / API 33, MIUI), 20 cold starts per app, interleaved (`measure.sh <out> 20`). TTID is `am start -W` TotalTime, which here is the first frame after the hold. TTFD is the system's "Fully drawn" line. Raw output: [splash-phone-sd695-2026-12-09/cold-starts.jsonl](splash-phone-sd695-2026-12-09/cold-starts.jsonl).

| App | TTID p50 (p10–p90) ms | min–max ms | TTFD = TTID | APK |
|---|---:|---:|---:|---:|
| Crow | 626 (612–641) | 606–651 | 16 of 20 runs | 209,607 B |
| AndroidX | 617.5 (610–626) | 609–648 | 18 of 20 runs | 186,625 B |

**What it says:** both include the same 400 ms hold, so the start-up work itself is ~226 ms for Crow and ~218 ms for AndroidX. Crow is ~8 ms slower at the median with the same best case, and Crow's p90 is 15 ms higher. The 23 KB APK difference is what a `crow.jsonc` app brings beyond a plain `CrowView` activity (its generated activity, theme and app shell). It was not broken down further. The sizes are from the committed sources; the cold starts ran on builds that also carried a copied set of launcher PNGs, the same in both. TTFD matches TTID because both apps report fully drawn on the first frame after the hold; in the remaining runs the line arrived 5–15 ms later. That is one more frame, not more work.

These cold starts ran before the handover fix below. The fix changes two numbers in the overlay's first-frame geometry and adds no work.

## Recordings

The cases were screen-recorded on the same phone (MIUI records at 720×1280) and compared frame by frame. The recordings stay out of git.

- **Launcher tap:** the same through the hold. MIUI's open animation grows a window showing the platform splash, and the icon stays the same size until the content appears. Exits differ by design: Crow's icon grows and fades while the screen crossfades in (a `crow-motion` spring). AndroidX on MIUI fades the icon out over the background, then fades the screen in.
- **Recents, process alive:** Crow comes straight back to its screen with no splash, the same as AndroidX.
- **Recents, process killed:** both show a dark window, then the restored screen fades in. Neither shows the icon over a restored screen. Crow never holds a restored activity.
- **Notification, process killed:** both show a dark window, then the screen fades in, with no icon. This launcher (MIUI, API 33) shows no icon on the splash for a notification launch, for either app.

Not recorded: a deep-link launch, and API 26–30, where Crow draws its own splash and AndroidX uses its compat one (needs an older phone or an emulator image, [SPLASH.md §6](../proposal/SPLASH.md)).

## Found and fixed: the icon shrank at the handover

The first launcher recording showed Crow's icon jump to about two thirds of its size on the first Crow frame. On API 31+, Crow draws one frame identical to `SplashScreenView` before taking over. It read the icon's bounds from `SplashScreenView.iconView`, but that view reports the *visible* icon (192 dp without an icon background, 160 dp with one, on MIUI API 33 and the AOSP API 37 emulator), not the 1.5× canvas the icon is drawn in. Crow now grows those bounds by a quarter on each side (`SplashOverlayConfig.iconVisiblePx`). On the phone the icon's width in the recording then holds steady across the handover, as AndroidX's does. Tests: `SplashLaunchActivityTest.api31HandoverDrawsTheIconWhereAndAsBigAsThePlatformShowedIt` and `SplashOverlayHeadlessTest.iconVisiblePxMatchesApi31IconViewPlacement`, both failing against the old geometry.

## Reproduce

```bash
CROW_RELEASE_STORE_FILE=~/.android/debug.keystore CROW_RELEASE_STORE_PASSWORD=android \
CROW_RELEASE_KEY_ALIAS=androiddebugkey CROW_RELEASE_KEY_PASSWORD=android \
  gradle :benchmarks:splash-crow:assembleRelease :benchmarks:splash-androidx:assembleRelease
# install both APKs, then:
ANDROID_SERIAL=<serial> benchmarks/splash-lab/measure.sh docs/benchmarks/splash-<device>-YYYY-MM-DD/cold-starts.jsonl 20
```

Each app has an exported `crow.bench.splash.NotifyReceiver` that posts a notification opening it (for the notification case). MIUI asks to confirm the first USB install of a new package on the phone itself, and it won't start an app's process for a broadcast after repeated kills: post while the app is open, then kill it.
