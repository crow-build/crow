# Crow Leak Guards, Property Testing & Android Emulator Verification Reference

## Subscriber Leak Guards (`crow.signals.subscriberCount`)

Verify that popping a screen, dismissing an overlay, or removing items from `For` / `LazyColumn` leaves **zero** lingering reactive subscriptions:

```kotlin
import crow.signals.subscriberCount

val backing = signal("hello")
val trackedLabel = derived(lazy = true) { "Label: ${backing.value}" }

headless {
    // Mount screen/row/overlay reading trackedLabel.value, then dismiss/pop/remove it...
}.use { app ->
    app.settle()
    // Trigger unmount (e.g., pop route, remove item, close dialog)
    app.settle()
    assertEquals(0, subscriberCount(trackedLabel), "binding outlived its unmounted owner")
    assertEquals(0, subscriberCount(backing))
}
```
See `crow-ui/src/test/kotlin/crow/ui/node/PerfGuardTest.kt` for complete patterns covering `For` rows, `NavHost` transitions, and `Overlay` exit ghosts.

## Property / Differential Testing Patterns

Crow uses deterministic seeded fuzzers for every stateful algorithm (see `LazyLayoutTest.randomOperationsKeepTheLayoutConsistent`, `crow-signals` E3 fuzzer, `crow-query` interleaving fuzzer, `crow-inject` disposal-order fuzzer, `crow-ui` modifier-chain Compose differential test):
- Always seed `Random(seed)` deterministically and include the failing `seed` and operation trace in assertion failure messages.
- Support `-Pcrow.fuzz.seeds=<N>` for CI stress runs while keeping default local runs fast.

## Android Emulator Visual Verification

Use the Android emulator whenever you change visuals, glass/AGSL shaders, gestures, elevation shadows, or add a new app/demo screen.

### 1. Check / Start Emulator (Share Existing Instance!)
```bash
adb devices
# If emulator-5554 is NOT running:
emulator -avd Pixel_10_Pro -no-window &
adb -s emulator-5554 wait-for-device
```
- **Always pass `-s emulator-5554`** (multiple devices may be connected).
- If the emulator is already running, share it and **do not shut it down** when finished.

### 2. Install, Launch, Screenshot & Check Logcat
```bash
# Example for e1 (crow.bench.e1) or Pokédex (crow.pokedex):
adb -s emulator-5554 install -r benchmarks/e1/build/outputs/apk/gap/release/e1-gap-release.apk
adb -s emulator-5554 logcat -c
adb -s emulator-5554 shell am start -W -n crow.bench.e1/.E1Activity --es framework demo
sleep 3

# Confirm your app is in the foreground right before capturing (shared emulator safety):
adb -s emulator-5554 shell dumpsys activity activities | grep topResumedActivity
adb -s emulator-5554 exec-out screencap -p > /tmp/crow-e1.png

# Verify zero crashes:
adb -s emulator-5554 logcat -d -s AndroidRuntime:E
```

### 3. Physical Device Safety Rule
Never install on or screenshot a physical phone unless a task explicitly asks for phone measurements with the owner present; always verify `topResumedActivity` before capturing and immediately delete any screenshot showing non-Crow content.
