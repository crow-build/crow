# Design: process death (`savedState` and the vault)

Status: **steps 1–3 + encrypted vault built** (2026-11-23): runtime, Bundle-first Android save and restore, saved back stacks, and AES-256-GCM disk spillover (`Vault.kt`). Revised after Gemini's review: the Bundle is the primary store and the vault only spills large state (> 64 KB), atomically and encrypted; see the decisions there, which supersede §4 below where they differ. Implements RFC §14.2 and the "saved by default" list in §11/§14.

## 1. Goal

When Android kills the process in the background and the user returns, every screen comes back as it was: the back stack, each screen's saved values, scroll positions, text fields with their selection, tabs, pager pages. With no `Bundle`s, no `Saver` boilerplate for common types, no `SavedStateHandle`, and no 1 MB `TransactionTooLargeException` limit.

## 2. API

```kotlin
@Ui fun Search() {
    var query by savedState("")             // key: this function's structural path + "query"
    var page by savedState(1)
    val draft = textState(saved = true)     // text, selection and composition
}

class Checkout : StateHolder() {
    var coupon by savedState("")             // key: the holder's scope + "coupon"
}
```

- `savedState(initial): Signal<T>` (and the delegate form) behaves like `signal(initial)` while the process lives; its value survives process death.
- **Keys are structural, assigned by the compiler** (RFC §6.8): the owner path (host, nav entry id, `For`/lazy item key, `key("…") { }` blocks, the call-site declaration name for functions that allocate saved state) plus the property's name. Renaming a property drops its saved value, as it should. Two calls of a state-allocating function in one scope must be assigned to differently named `val`s or wrapped in `key()`; the compiler reports an error otherwise.
- **Types**, checked at compile time: primitives, `String`, enums, `List`/`Set`/`Map` of savable types, `@Serializable` (kotlinx.serialization, when on the classpath), `Parcelable` (Android), and anything with an explicit `saver = Saver(...)`. An unsavable type is a compile error at the `savedState` call, not a crash at save time.
- **Saved by default:** back stacks (routes must be savable; a non-savable route type is a compile error at `BackStack(...)` unless `saved = false`), lazy list and scroll positions, `textState(saved = true)`, tab and pager selections.

## 3. Runtime (pure JVM)

- A `SavedStateRegistry` per host: a map from key path to encoded value, plus a dirty set. `savedState` registers its key with the owner that created it; reading the registry at creation restores a value if one is waiting for that key (consumed once).
- Disposal removes a key unless the owner is dormant (a covered screen keeps its state) or the key belongs to a back-stack entry still in the stack.
- Encoding: a compact binary format (tag, length, payload) for the built-in types; `@Serializable` and `Parcelable` go through their own serializers into a byte payload. Values are encoded when dirty, in idle frame time, so saving is cheap when it happens.

## 4. Android: the vault

- `onSaveInstanceState`: serialize whatever is still dirty (main thread, microseconds to low milliseconds) and `write()` the changed entries to a per-host vault file in app-private no-backup storage. Data in the kernel page cache survives an `lmkd` kill, so no `fsync` on this path; `fsync` on `onStop` when cheap.
- The `Bundle` carries only the vault id, a generation number and a checksum, plus an inline copy of the back stacks (≤ 16 KB) so restoration degrades gracefully if the file is gone.
- Restore: `onCreate(savedInstanceState)` with a vault id loads the file, checks generation and checksum, and hands the registry to the host before `setContent`; screens rehydrate by key as they mount.
- Garbage collection: a vault is deleted when its activity finishes (`isFinishing`), and on start any vault older than the last boot (`Settings.Global.BOOT_COUNT`) or a TTL is removed.

## 5. Plan

1. Runtime: registry, keys, encoder for built-in types plus `Saver`, owner integration (dormant entries keep keys), JVM tests including a property test (random state trees, save, restore into a fresh runtime, compare).
2. Android: vault file, `Bundle` handshake, `CrowView` integration, Robolectric tests that recreate the activity, and an emulator check with `adb shell am kill` after backgrounding.
3. Router: back stack saving and restoration with entry ids preserved.
4. Compiler: automatic keys from declaration names and structural paths, savability checks, the duplicate-key error.
5. Saved-by-default for lazy positions, `textState`, tabs.

## 6. Open questions

1. Keys from declaration names make refactors (renames) drop state silently. Accept (it's what users expect from `rememberSaveable` keys) or warn when a saved key disappears between versions?
2. Should restored values that no mounted code claims (a screen removed in an app update) be dropped at the first idle frame, or kept until the vault's next GC?
3. Route savability: require `@Serializable` routes (adds kotlinx.serialization to apps) or offer a built-in route encoder for data classes and objects via the compiler?
4. Is the "page cache survives lmkd" claim safe enough without `fsync`, given some OEM kernels? What fallback if the file is torn (checksum mismatch: fall back to the Bundle's inline stack)?
