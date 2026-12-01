# Crow Async Primitives, `crow-query` & Saved State Reference

Packages: `crow.signals`, `crow.runtime`, `crow.query`.

## Async Primitives (`crow.signals`)

### `resource`
- `resource(loadingValue: T? = null) { ... }: Resource<T>` — tracks signal reads **before the first suspension only**.
- `resource(key = { ... }, loadingValue: T? = null) { key -> ... }: Resource<T>` — tracks `key()` (structural `==`); `fetch` runs untracked.
- Requires active `Owner` (`NoOwnerException` otherwise). Starts `UNDISPATCHED` on the graph thread; synchronous return settles immediately with zero pending flash and no transition hold.
- `Resource<out T> : Read<T>`: `value` (throws `NotReady` if unsettled and `loadingValue == null`), `isPending` (Immediate lane), `error: Throwable?`, `reload()`, `suspend fun await(): T`.
- Re-running while already showing a value enters a held transition (`isTransitionPending == true`), keeping the committed UI stable until the new value settles.

### `action`, `optimistic` & `until`
- `action { arg: A -> ... }: Action<A, R>` — requires active `Owner` (disposal cancels in-flight jobs). Runs `UNDISPATCHED` so optimistic updates land in the same frame. Non-external signal writes are staged in `ActionTx`, committing atomically on return or reverting on throw/cancel.
- `Action<in A, out R>`: `invoke(arg): Deferred<R>`, `isPending: Boolean`, `error: Throwable?` (`CancellationException` does not set `error`).
- `optimistic(source: Read<T>): OptimisticSignal<T>` — `set(value)` (inside `action` only) overlays `source` immediately everywhere and disappears in the exact batch as commit/revert (zero flicker).
- `suspend fun <T : Any> until(timeout: Duration? = null, predicate: () -> T?): T` — evaluates in `View.Authoritative` (ignores optimistic overlays and staged writes so an action cannot self-acknowledge). Throws `TimeoutCancellationException` on timeout.

## UI Async Boundaries (`crow.runtime`)

- `Loading(fallback = { ... }) { ... }`: mounts content immediately (hidden, inert, effects/onSettled paused) while displaying `fallback`, reveals in one frame when ready, and **never re-shows `fallback`** after initial reveal.
- `Errored(fallback = { error, retry -> ... }) { ... }`: catches synchronous build throws (rethrowing `NotReady` to `Loading`) and reactive errors via `catchErrors`. Calling `retry()` remounts content.
- **Nesting order:** Put `Errored` outside `Loading` so errors inside the loading content are caught and retried cleanly.

## Server Cache & Queries (`crow.query`)

### `QueryClient` & `QueryPolicy`
```kotlin
val queryClient = QueryClient(maxEntries = 256, clock = QueryClock.Monotonic)
LocalQueryClient(queryClient) { /* app tree */ }
```
- `QueryClient`: `size` (untracked), `onForeground()`, `onReconnect()`, `trim()` (drops unobserved/unawaited), `clear()` (for logout: removes evictable, resets & refetches observed), `close()`.
- `QueryPolicy`: `staleTime = Duration.ZERO`, `gcTime = 5.minutes`, `retries = 3`, `retryDelay = ::exponentialBackoff` (`1s, 2s, 4s...` cap `30s`), `revalidateOnForeground = true`, `revalidateOnReconnect = true`.

### `Query<K, T>`
```kotlin
val UserQuery = query<Int, User>(QueryPolicy(staleTime = 2.minutes)) { id -> api.user(id) }
// Observe in @Ui:
val userRes = UserQuery(userId)            // static key
val liveRes = UserQuery { selectedId }     // reactive key (holds transition on uncached key switch)
// Unit-key shorthand: Query<Unit, T>()
```
- **`QueryResource<out T> : Resource<T>`:**
  - `isFetching: Boolean` — true for **any** active fetch, including background revalidation.
  - `isPending: Boolean` — true only on initial load / uncached key switch (background revalidation never holds a transition because cached entries back `externalSignal(..., Lane.Immediate)`).
  - `refreshError: Throwable?` — non-null when background revalidation fails while stale data remains visible.
- **Cache operations (pass `client = LocalQueryClient.current` from click handlers / coroutines!):**
  - `prefetch(key, client): Deferred<Unit>`
  - `invalidate(key, client): Deferred<Unit>` / `invalidateAll(client)` / `invalidateWhere(client) { predicate }`
  - `peek(key, client): T?` (untracked, never fetches)
  - `set(key, value, client)` (immediate write even inside `action`, cancels in-flight fetch, bumps mutation epoch)
  - `optimistic(key, client) { old -> next }` (no-op if uncached; throws outside `action`)
- **Mutation epochs:** `invalidate`, `set`, and `optimistic` increment a monotonic epoch and cancel superseded fetches so stale network responses can never overwrite newer mutations.

### `InfiniteQuery<K, C, P>`
```kotlin
val CatalogQuery = infiniteQuery<TvShowApi, Int, List<Show>>(
    initialCursor = { 0 },
    nextCursor = { page, pages -> if (page.isEmpty()) null else pages.size },
    policy = QueryPolicy(staleTime = 10.minutes),
) { api, page -> api.fetchCatalog(page) }

val pages = CatalogQuery(api) // InfiniteResource<List<Show>>
// pages.value: List<List<Show>>, pages.hasMore, pages.isLoadingMore, pages.loadMore(): Boolean
```
- `invalidate` refetches currently shown pages **sequentially** from `initialCursor` using `nextCursor` (prevents duplicates/skips when server items shift).
- `loadMore()` returns `false` if a full fetch or another append is already running; errors surface in `refreshError` without wiping loaded pages.

## Process-Death Saved State & Vault (`crow.runtime`, `crow-ui`)

- `var q by saved("")` (compiler-assigned structural key) or `var q by savedState("search_q", "")`.
- Custom types: `val MySaver = Saver<MyModel>(save = { listOf(it.id, it.name) }, restore = { ... })`; enums: `saved(MyEnum.A)` or `enumSaver<MyEnum>()`.
- `SavedCodec` natively supports: `null`, `Boolean`, `Int`, `Long`, `Float`, `Double`, `String`, `ByteArray`, `Enum`, `List`, `Set`, `Map`.
- `savedKey("section") { ... }` disambiguates repeated instances; duplicate keys throw `IllegalStateException`.
- `savedBackStack("nav", Route.Home, RouteSaver)` marks the back stack as a **priority key** (`priority = true`).
- **Automatic encrypted disk vault (internal to `crow-ui`, no public `SavedStateVault` class):**
  - `CrowView.saveInstanceState(outState)` keeps payloads `<= 64 KB` in Android's `Bundle` (zero disk I/O).
  - Above `64 KB`, priority keys + smallest entries stay in `Bundle` and remaining entries spill atomically to `noBackupFilesDir/crow-vault/` encrypted with AES-256-GCM (Android Keystore, AAD-bound to `appVersionCode`, `BOOT_COUNT`, `Build.FINGERPRINT`).
  - Calling `SavedStateRegistry.clear()` (e.g., on logout) deletes any associated vault files.
