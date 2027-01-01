package crow.ui

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import crow.image.ImageHandle
import crow.image.ImageLoader
import crow.image.ImageRequest
import crow.runtime.LocalProcessHost
import crow.runtime.Once
import crow.runtime.Props
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.liveProp
import crow.signals.Context
import crow.signals.Read
import crow.signals.Resource
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.node.ImageNode
import crow.ui.node.crowProcessHost
import crow.ui.node.hasLayoutChain

/**
 * Ambient [ImageLoader] context used by [Image] and [imageResource] (IMAGE-V2.md §3.4).
 *
 * Resolution order when `LocalImageLoader.current` is `null`:
 * 1. If a [crow.runtime.ProcessHost] is active (`LocalProcessHost.current` or
 *    `context.crowProcessHost` under `CrowApplication`), lazily obtains and caches the loader on
 *    that `ProcessHost` via [ImageLoader.ProcessKey] (with automatic memory-pressure trimming).
 * 2. Otherwise (Tier 4 plain `android.app.Application` hosts), falls back gracefully to the
 *    `Context`-backed singleton [ImageLoader.get].
 *
 * Provide a custom loader explicitly via `LocalImageLoader(customLoader) { ... }` for DI
 * integration (`crow-inject`) or deterministic headless tests.
 */
public val LocalImageLoader: Context<ImageLoader?> = contextOf(null)

internal fun resolveImageLoader(context: android.content.Context): ImageLoader {
    LocalImageLoader.current?.let {
        return it
    }
    val processHost = LocalProcessHost.current ?: context.crowProcessHost
    if (processHost != null) {
        return processHost.getOrPut(ImageLoader.ProcessKey) {
            ImageLoader.createForProcess(context, processHost)
        }
    }
    return ImageLoader.get(context)
}

/**
 * Observes [source] (an http(s) URL, a drawable/raw resource id, a `content://` / `file://` `Uri`,
 * a `File`, or an [ImageRequest]), decoded to cover [widthPx] × [heightPx] px, as a [Resource] of
 * its [Bitmap] (RFC §11.2, §5.8).
 *
 * A cache hit settles synchronously at creation without holding a transition or showing a `Loading`
 * fallback; a cold load suspends under the nearest `Loading` boundary and shares the active
 * [ImageLoader]'s memory and disk caches, request coalescing and prefetch priority upgrades.
 * [source] is live: changing it loads the new image while holding the old one in a transition until
 * it lands. Pass `allowHardware = false` to read pixels from the resulting bitmap.
 */
@Ui
@Props
public fun imageResource(
    source: Any,
    @Once widthPx: Int,
    @Once heightPx: Int,
    @Once allowHardware: Boolean = true,
): Resource<Bitmap> {
    val scope = currentUiScope() as UiNodeScope
    val loader = resolveImageLoader(scope.env.context)
    val live = liveProp(source)
    return if (live == null) {
        loader.imageResource(untrack { source }, widthPx, heightPx, allowHardware)
    } else {
        loader.imageResource({ live.get() }, widthPx, heightPx, allowHardware)
    }
}

/**
 * Observes a typed [ImageRequest] (with custom headers, cache policies, transformations, or
 * extras), decoded to cover [widthPx] × [heightPx] px, as a [Resource] of its [Bitmap] (IMAGE-V2.md
 * §3.1).
 *
 * Resolves the active loader from [LocalImageLoader], `ProcessHost`, or `ImageLoader.get(context)`.
 */
@Ui
@Props
public fun imageResource(
    request: ImageRequest,
    @Once widthPx: Int,
    @Once heightPx: Int,
): Resource<Bitmap> {
    val scope = currentUiScope() as UiNodeScope
    val loader = resolveImageLoader(scope.env.context)
    val live = liveProp(request)
    return if (live == null) {
        loader.imageResource(untrack { request }, widthPx, heightPx)
    } else {
        loader.imageResource({ live.get() }, widthPx, heightPx)
    }
}

/**
 * Displays an image from [source] (RFC §11.2): an http(s) URL, a drawable/raw resource ID, a
 * `content://` or `file://` `Uri` (`file:///android_asset/…` names a file packed in the app's
 * `assets/`), a `File`, an [ImageRequest], a [Bitmap], a [Drawable], a [Read] / [Resource] (such as
 * from [imageResource]), or `null` (clears the image).
 *
 * [source] is live: changing it loads the new image while keeping the previous image visible until
 * the replacement arrives. All other parameters ([contentDescription], [modifier], [contentScale],
 * [placeholder], [error], [crossfade], [aspectRatio], [allowHardware], [onLoaded]) are `@Once` and
 * captured at mount.
 */
@Ui
public fun Image(
    source: Any?,
    @Once contentDescription: String?,
    @Once modifier: Modifier = Modifier,
    @Once contentScale: ContentScale = ContentScale.Fit,
    @Once placeholder: Int = 0,
    @Once error: Int = 0,
    @Once crossfade: Boolean = true,
    @Once aspectRatio: Float = 0f,
    @Once allowHardware: Boolean = true,
    @Once onLoaded: ((Bitmap) -> Unit)? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = ImageNode()
    node.owner = currentOwner()
    node.contentScale = contentScale.value
    node.placeholderColor = placeholder
    node.aspectRatio = aspectRatio
    node.contentDescription = contentDescription
    emit(scope, node, modifier)
    val live = liveProp(source)
    val initial = if (live == null) untrack { source } else null
    if (live == null && initial !is Read<*> && (initial is Bitmap || initial is Drawable)) {
        if (initial is Bitmap) {
            // A loader's first frame of an animated image keeps animating when passed back in.
            val animated = resolveImageLoader(scope.env.context).animatedDrawable(initial)
            if (animated != null) {
                node.setDrawable(animated, fadeMillis = 0, bitmap = initial)
            } else {
                node.setBitmap(initial, fadeMillis = 0)
            }
            onLoaded?.invoke(initial)
        } else {
            node.setDrawable(initial as Drawable, fadeMillis = 0, bitmap = null)
        }
        onCleanup { node.setBitmap(null) }
    } else {
        val loader = resolveImageLoader(scope.env.context)
        val fitDecode = contentScale == ContentScale.Fit || contentScale == ContentScale.Inside
        val binding =
            ImageBinding(
                node,
                loader,
                placeholder,
                error,
                crossfade,
                allowHardware,
                fitDecode,
                onLoaded,
            )
        // A size fixed by the modifiers on the fast path is known now; otherwise the first layout
        // reports it.
        if (!node.hasLayoutChain && node.width >= 0 && node.height >= 0) {
            binding.boxWidth = node.width - node.paddingLeft - node.paddingRight
            binding.boxHeight = node.height - node.paddingTop - node.paddingBottom
        }
        node.onBoxSize = binding
        if (live == null) {
            if (initial is Read<*>) {
                renderEffect({ initial.value }) { s, _ -> binding.show(s) }
            } else {
                binding.show(initial)
            }
        } else {
            renderEffect({
                val s = live.get()
                if (s is Read<*>) s.value else s
            }) { s, _ ->
                binding.show(s)
            }
        }
        onCleanup(binding)
    }
}

/**
 * Displays an image described by a typed [ImageRequest] (custom headers, cache policies,
 * transformations, hardware-bitmap preference, and extras) (IMAGE-V2.md §2 & §3.1).
 *
 * [request] is live: switching to a new [ImageRequest] loads the new image while keeping the
 * previous image visible until the replacement arrives. Passing `null` clears the image.
 */
@Ui
public fun Image(
    request: ImageRequest?,
    @Once contentDescription: String?,
    @Once modifier: Modifier = Modifier,
    @Once contentScale: ContentScale = ContentScale.Fit,
    @Once placeholder: Int = 0,
    @Once error: Int = 0,
    @Once crossfade: Boolean = true,
    @Once aspectRatio: Float = 0f,
    @Once onLoaded: ((Bitmap) -> Unit)? = null,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = ImageNode()
    node.owner = currentOwner()
    node.contentScale = contentScale.value
    node.placeholderColor = placeholder
    node.aspectRatio = aspectRatio
    node.contentDescription = contentDescription
    emit(scope, node, modifier)
    val loader = resolveImageLoader(scope.env.context)
    val fitDecode = contentScale == ContentScale.Fit || contentScale == ContentScale.Inside
    val binding =
        ImageBinding(
            node,
            loader,
            placeholder,
            error,
            crossfade,
            allowHardware = true,
            fitDecode = fitDecode,
            onLoaded = onLoaded,
        )
    if (!node.hasLayoutChain && node.width >= 0 && node.height >= 0) {
        binding.boxWidth = node.width - node.paddingLeft - node.paddingRight
        binding.boxHeight = node.height - node.paddingTop - node.paddingBottom
    }
    node.onBoxSize = binding
    val live = liveProp(request)
    if (live == null) {
        binding.show(untrack { request })
    } else {
        renderEffect({ live.get() }) { req, _ -> binding.show(req) }
    }
    onCleanup(binding)
}

/**
 * The loading state of one [Image]: its source or [ImageRequest], its box size, and the request in
 * flight.
 */
private class ImageBinding(
    private val node: ImageNode,
    private val loader: ImageLoader,
    private val placeholderColor: Int,
    private val errorColor: Int,
    private val crossfade: Boolean,
    private val allowHardware: Boolean,
    private val fitDecode: Boolean,
    private val onLoaded: ((Bitmap) -> Unit)?,
) : () -> Unit, (Int, Int) -> Unit {
    var boxWidth = -1
    var boxHeight = -1
    private var source: Any? = null
    private var hasSource = false
    private var handle: ImageHandle? = null

    /** Cleanup entry point (`onCleanup(binding)`): avoids a per-Image wrapper lambda. */
    override fun invoke() = dispose()

    /** Box-size callback (`node.onBoxSize = binding`): avoids a per-Image wrapper lambda. */
    override fun invoke(width: Int, height: Int) = resize(width, height)

    fun show(source: Any?) {
        this.source = source
        hasSource = true
        node.placeholderColor = placeholderColor
        if (source is Bitmap) {
            handle?.cancel()
            handle = null
            applyBitmap(source, fadeMillis = 0)
            return
        }
        if (source is Drawable) {
            handle?.cancel()
            handle = null
            node.setDrawable(source, fadeMillis = 0, bitmap = null)
            return
        }
        if (source is ImageRequest && source.data is Bitmap && source.transformations.isEmpty()) {
            handle?.cancel()
            handle = null
            applyBitmap(source.data as Bitmap, fadeMillis = 0)
            return
        }
        if (source is ImageRequest && source.data is Drawable && source.transformations.isEmpty()) {
            handle?.cancel()
            handle = null
            node.setDrawable(source.data as Drawable, fadeMillis = 0, bitmap = null)
            return
        }
        start()
    }

    fun resize(width: Int, height: Int) {
        if (width == boxWidth && height == boxHeight) return
        boxWidth = width
        boxHeight = height
        start()
    }

    private fun start() {
        val s = source
        if (s is Bitmap || s is Drawable) return
        if (
            s is ImageRequest &&
                (s.data is Bitmap || s.data is Drawable) &&
                s.transformations.isEmpty()
        )
            return
        if (!hasSource || boxWidth <= 0 || boxHeight <= 0) return
        handle?.cancel()
        handle = null
        if (s == null) {
            node.setBitmap(null)
            return
        }
        val request = loader.normalizeRequest(s, allowHardware, fitDecode)
        val key = loader.keyFor(request, boxWidth, boxHeight)
        val engine = loader.engine
        if (request.memoryCachePolicy.readEnabled) {
            engine.cached(key)?.let {
                applyBitmap(it, fadeMillis = 0) // on screen this frame: no placeholder, no fade
                return
            }
            // Meanwhile: the current image stays; or a smaller cached variant of this source.
            if (node.bitmap == null && node.drawable == null) {
                engine.placeholder(key)?.let { node.setBitmap(it) }
            }
        }
        val fadeIn = crossfade && node.bitmap == null && node.drawable == null
        handle =
            loader.request(request, boxWidth, boxHeight) { result ->
                handle = null
                result
                    .onSuccess {
                        applyBitmap(it, if (fadeIn) FADE_MILLIS else 0)
                    }
                    .onFailure { if (errorColor != 0) node.placeholderColor = errorColor }
            }
    }

    private fun applyBitmap(bitmap: Bitmap, fadeMillis: Int) {
        val drawable = loader.animatedDrawable(bitmap)
        if (drawable != null) {
            node.setDrawable(drawable, fadeMillis, bitmap)
        } else {
            node.setBitmap(bitmap, fadeMillis)
        }
        onLoaded?.invoke(bitmap)
    }

    fun dispose() {
        handle?.cancel()
        handle = null
        node.onBoxSize = null
        node.setBitmap(null)
    }
}

private const val FADE_MILLIS = 150

/**
 * Indeterminate circular progress spinner of diameter [size] and stroke color [color] (draw-phase
 * animation; RFC §8.4). All parameters are `@Once` and read at mount on the UI thread.
 */
@Ui
public fun CircularProgress(
    @Once color: Int = 0xFF6750A4.toInt(),
    @Once size: Dp = 40.dp,
    @Once modifier: Modifier = Modifier,
) {
    val scope = currentUiScope() as UiNodeScope
    val node = crow.ui.node.SpinnerNode()
    val px = scope.env.px(size)
    node.width = px
    node.height = px
    node.color = color
    node.strokeWidth = px / 10f
    emit(scope, node, modifier)
}
