# Proposal: `crow-image` v2 — Pluggable Fetchers, Decoders, and Transformations

Status: proposal (ready for maintainer review) · Modules: `:crow-image` (pure-JVM core + pipeline contracts), `:crow-ui` (Android `Image` & default loaders), optional `:crow-image-ktor`, `:crow-image-okhttp`, `:crow-image-svg` · Extends: [ROADMAP.md](../ROADMAP.md) ("Images")

---

## 1. The bar, stated fairly

`:crow-image` v1 already ships a pure-JVM `ImageEngine<I>` (byte-budgeted LRU + weak cache, cover-size variant reuse, request coalescing, priority prefetching, `Resource` integration for `Loading` boundaries) plus Android `ImageDecoder` / hardware bitmaps / atomic disk cache / animated GIF & WebP. To match Coil 3's extensibility on Android, `:crow-image` needs a fuller **extension and request surface**.

| Capability | Coil 3 | `:crow-image` v1 today | `:crow-image` v2 target |
|---|---|---|---|
| **Typed request options** | `ImageRequest.Builder` (headers, cache policies, transforms, size, placeholders) | Ad-hoc `SoftwareSource(source)` wrapper; options scattered on `Image(...)` | Immutable `ImageRequest` value type carrying `data`, `size`, `memoryCachePolicy`, `diskCachePolicy`, `headers`, `transformations`, `allowHardware`, `extras`. |
| **Pluggable pipeline** | Ordered `Mapper` → `Keyer` → `Fetcher` → `Decoder` → `Transformation` chain | Single `@Volatile var fetcher: ImageFetcher?` returning synchronous `ByteArray?` | Suspending, ordered `ComponentRegistry` (`Mapper`, `Keyer`, `Fetcher`, `Decoder`, `Transformation`) with MIME/stream support and standalone non-UI usage. |
| **DI & scoping** | `SingletonImageLoader` or Compose `LocalImageLoader` | Process-wide static `ImageLoader.get(context)` | `LocalImageLoader: Context<ImageLoader>` + `ProcessKey<ImageLoader>` (`ProcessHost`), trivially injectable via `crow-inject` or overridden in headless tests. |
| **ContentScale & loader parity** | Coil 3 unified pipeline | Android `ContentScale` lacks `None` | Unified pure-JVM `ImageLoader` contract + Android hardware decoder; complete `ContentScale` (`Fit`, `Crop`, `FillBounds`, `Inside`, `None`). |
| **Reactive UI integration** | Async Compose recomposition on decode completion | Images join `Loading` boundaries & transitions, decode at measured node size, draw-phase swap with zero recomposition | Preserved and extended: shared-element flights never reload, lazy lists & router prefetch into the same `ImageEngine`, and transformed outputs share deterministic cache keys. |

---

## 2. What it looks like

```kotlin
// 1. Configure an ImageLoader once (e.g., via @Provides @Scoped(AppScope::class) or ProcessHost)
val imageLoader = ImageLoader.Builder()
    .memoryCacheMaxBytes(64L * 1024 * 1024)
    .diskCache(FileDiskCache(dir = processHost.cacheDir("crow-images"), maxBytes = 150L * 1024 * 1024))
    .components {
        add(KtorNetworkFetcher.Factory(httpClient)) // or OkHttpNetworkFetcher.Factory
        add(SvgDecoder.Factory())
        add(VideoFrameDecoder.Factory())
    }
    .build()

// 2. Provide ambiently
LocalImageLoader(imageLoader) {
    // Simple URL/URI/File/Drawable/Resource still works with zero boilerplate
    Image(source = pokemon.artworkUrl, contentDescription = pokemon.name)

    // Full typed request when you need headers, cache policies, or transformations
    Image(
        request = ImageRequest(avatarUrl) {
            header("Authorization", "Bearer $token")
            diskCachePolicy = CachePolicy.ReadOnly
            transformations(CircleCropTransformation(), BlurTransformation(radiusDp = 12f))
        },
        contentDescription = user.name,
        contentScale = ContentScale.Crop,
        modifier = Modifier.size(48.dp),
    )
}
```

---

## 3. Architecture & Semantics

### 3.1 `ImageRequest` & Cache Key Composition
- `ImageRequest` is an immutable, value-comparable object (`data: Any`, `memoryCacheKey: String?`, `diskCacheKey: String?`, `headers: Map<String, String>`, `memoryCachePolicy: CachePolicy`, `diskCachePolicy: CachePolicy`, `networkCachePolicy: CachePolicy`, `transformations: List<Transformation>`, `allowHardware: Boolean`, `extras: Extras`).
- `CachePolicy` enum: `Enabled`, `ReadOnly`, `WriteOnly`, `Disabled`.
- **Replacing `SoftwareSource`:** `ImageKey` gains a `keySuffix: String` (or structured `variantKey`) computed deterministically from `allowHardware` + ordered `transformations.map { it.cacheKey }` + `Keyer` output. `ImageEngine.satisfies(cached, requested)` requires matching `variantKey` before allowing larger-box variant reuse (so a blurred or circle-cropped bitmap is never returned for an untransformed request).
- Calling `Image(source = url, ...)` remains a zero-friction shorthand that builds a default `ImageRequest(url)` internally — 100% source-compatible with existing Crow apps.

### 3.2 Pluggable Pipeline (`ComponentRegistry`)
All interfaces live in pure-JVM `:crow-image` (zero Android imports, usable standalone outside `crow-ui`):
1. **`Mapper<T : Any, V : Any>`:** `fun map(data: T, options: DecodeOptions): V?` — converts domain objects (e.g. `UserAvatar` → `String` URL or `FilePath`).
2. **`Keyer<T : Any>`:** `fun key(data: T, options: DecodeOptions): String?` — produces a stable memory/disk cache key segment.
3. **`Fetcher` + `Fetcher.Factory`:**
   ```kotlin
   public fun interface Fetcher {
       public suspend fun fetch(): FetchResult
       public fun interface Factory {
           public fun create(data: Any, options: DecodeOptions, loader: ImageLoader): Fetcher?
       }
   }
   ```
   `FetchResult` is a sealed hierarchy:
   - `SourceFetchResult(source: ImageSource, mimeType: String?, dataSource: DataSource)` — streaming bytes/file/descriptor (no forced eager `ByteArray` copy for large files).
   - `DecodedFetchResult(image: PlatformImage, isSampled: Boolean, dataSource: DataSource)` — for fetchers that already produce an image (Android drawable IDs, in-memory bitmaps, vector assets).
4. **`Decoder` + `Decoder.Factory`:**
   ```kotlin
   public fun interface Decoder {
       public suspend fun decode(): DecodeResult
       public fun interface Factory {
           public fun create(result: SourceFetchResult, options: DecodeOptions, loader: ImageLoader): Decoder?
       }
   }
   ```
   Runs on `ImageEngine`'s bounded worker dispatcher. Built-in decoders:
   - **Android:** `ImageDecoder` (API 28+, hardware bitmaps API 29+ with FD-guard, animated GIF/WebP) + `BitmapFactory` + EXIF fallback (API 26–27).
   - **Optional extension modules:** `:crow-image-svg` (SVG rasterization at exact target px size), `:crow-image-okhttp`, `:crow-image-ktor`, `:crow-image-video` (Android `MediaMetadataRetriever` frame extractor).
5. **`Transformation`:**
   ```kotlin
   public interface Transformation {
       public val cacheKey: String
       public suspend fun transform(input: PlatformImage, targetWidth: Int, targetHeight: Int): PlatformImage
   }
   ```
   Built-in implementations: `CircleCropTransformation`, `RoundedCornersTransformation`, `BlurTransformation` (Android API 31+ `RenderEffect` / Kawase fallback), `GrayscaleTransformation`.

### 3.3 Pure-JVM `DiskCache` & HTTP Caching
- Public `DiskCache` interface in `:crow-image` (`openSnapshot(key)`, `openEditor(key)`, `remove(key)`, `clear()`, `size`, `maxSize`).
- Default atomic LRU `FileDiskCache` implemented on the JVM (`java.io` / `java.nio.file`), using atomic temp-file rename + journal so crashes never yield half-written images.
- Built-in HTTP fetcher honors `Cache-Control` (`max-age`, `no-store`), `ETag` / `If-None-Match` (`304 Not Modified`), and custom `ImageRequest.headers`.

### 3.4 `LocalImageLoader`, `ProcessHost` & `ContentScale` Alignment
- `public val LocalImageLoader: Context<ImageLoader?> = contextOf(null)` in `crow-ui`. When not explicitly provided, falls back to a default loader lazily stored on `ProcessHost` via `ProcessKey<ImageLoader>` (auto-registers `onMemoryPressure` trim hooks!).
- Complete `ContentScale` in `crow-ui` (`Fit`, `Crop`, `FillBounds`, `Inside`, `None`) with a single consistent `Image(...)` signature (including `imageResource`, `placeholder`, `error`, `crossfade`, `onLoaded`).

---

## 4. What Crow adds that the others can't express

- **Single `ImageEngine` across Loading boundaries, Router prefetch & Lazy lists:** `imageResource(request)` participates in Crow's `Loading` boundaries and held transitions, so navigating to a detail screen with a cached/prefetched image renders the artwork on frame 0 with zero placeholder flash.
- **Zero-recomposition decode arrival:** When an async decode lands, `ImageNode` updates its drawable directly in the draw phase — no component re-runs.

---

## 5. Performance and build targets

| Metric | Target |
|---|---|
| In-memory cache hit latency | **≤ 5 µs** synchronous on UI thread (zero coroutine hop) |
| Variant-reuse & coalescing hit rate on shared-element flight | **100%** (zero duplicate network or decode work) |
| `:crow-image` core purity (`checkCorePurity`) | **Pass** (pure JVM, zero `android.*` imports) |

---

## 6. Interop and migration

- Existing `Image(source = ...)` and `imageResource(source, ...)` calls remain source-compatible.
- Existing `ImageLoader.fetcher` (from v1) is deprecated for one minor version and bridged internally into a `Fetcher.Factory` so existing tests and Pokédex continue working without immediate churn.
- `:crow-image` stays usable standalone without `:crow-ui` (for server tools, CLI, or custom renderers).

---

## 7. v1 scope and plan

- **Phase I1 (Core pipeline + `ImageRequest` + `ContentScale` unification):** `ImageRequest`, `CachePolicy`, `ComponentRegistry` (`Mapper`, `Keyer`, `Fetcher`, `Decoder`, `Transformation`), `DiskCache` interface + `FileDiskCache`, `LocalImageLoader` + `ProcessKey`, remove `SoftwareSource` hack, add `ContentScale.None`.
- **Phase I2 (Extension modules):** `:crow-image-ktor`, `:crow-image-okhttp`, `:crow-image-svg`, `:crow-image-video`, plus built-in `CircleCrop`/`RoundedCorners`/`Blur` transformations.
- **Later:** Progressive JPEG/AVIF streaming decode, BlurHash/ThumbHash placeholder decoder, automatic LazyList scroll-direction image prefetching hook.
