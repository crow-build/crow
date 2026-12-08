package crow.image

import android.graphics.Bitmap
import crow.ui.ADAPTIVE_ICON_DEFAULT_SIZE_PX
import crow.ui.compressToAdaptivePng
import crow.ui.toAdaptiveIconBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Loads [request] through this [ImageLoader] (reusing its memory cache, disk cache, HTTP cache,
 * EXIF rotation, and custom fetchers/decoders/transformations) and center-crops the decoded image
 * full-bleed into an `ARGB_8888` Android adaptive icon [Bitmap] ([sizePx] × [sizePx]).
 *
 * Forces software decoding (`allowHardware = false`) and runs the center-crop on
 * [Dispatchers.Default] so calling from a `Dispatchers.Crow` coroutine never blocks the UI thread
 * and never fails on hardware-backed bitmaps.
 *
 * @param request Typed `crow-image` request describing the source, headers, cache policies, or
 *   transformations.
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public suspend fun ImageLoader.loadAdaptiveIconBitmap(
    request: ImageRequest,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): Bitmap {
    require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
    val softwareRequest =
        if (request.allowHardware) {
            request.newBuilder().apply { allowHardware = false }.build()
        } else {
            request
        }
    val decoded = execute(softwareRequest, sizePx, sizePx)
    return withContext(Dispatchers.Default) { decoded.toAdaptiveIconBitmap(sizePx) }
}

/**
 * Loads [source] (an http(s) URL, drawable/raw resource id, `content://` or `file://` `Uri`,
 * `File`, [Bitmap], or [ImageRequest]) through this [ImageLoader] and center-crops it full-bleed
 * into an `ARGB_8888` Android adaptive icon [Bitmap] ([sizePx] × [sizePx]).
 *
 * See [loadAdaptiveIconBitmap] for threading and software-bitmap guarantees.
 *
 * @param source Any image source accepted by [ImageLoader].
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public suspend fun ImageLoader.loadAdaptiveIconBitmap(
    source: Any,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): Bitmap {
    require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
    return loadAdaptiveIconBitmap(normalizeRequest(source, allowHardware = false), sizePx)
}

/**
 * Loads [request] through this [ImageLoader], center-crops it full-bleed into a [sizePx] ×
 * [sizePx] adaptive icon canvas, and encodes it as PNG bytes suitable for
 * `ShortcutIcon.AdaptiveImage`.
 *
 * Decoding, center-cropping, and PNG compression all execute off the UI thread.
 *
 * @param request Typed `crow-image` request describing the source, headers, cache policies, or
 *   transformations.
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public suspend fun ImageLoader.loadAdaptiveIconPng(
    request: ImageRequest,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): ByteArray {
    val bitmap = loadAdaptiveIconBitmap(request, sizePx)
    return withContext(Dispatchers.Default) {
        try {
            bitmap.compressToAdaptivePng()
        } finally {
            bitmap.recycle()
        }
    }
}

/**
 * Loads [source] through this [ImageLoader], center-crops it full-bleed into a [sizePx] × [sizePx]
 * adaptive icon canvas, and encodes it as PNG bytes suitable for `ShortcutIcon.AdaptiveImage`.
 *
 * Decoding, center-cropping, and PNG compression all execute off the UI thread.
 *
 * @param source Any image source accepted by [ImageLoader].
 * @param sizePx Square output bitmap dimension in pixels (defaults to
 *   [ADAPTIVE_ICON_DEFAULT_SIZE_PX]).
 */
public suspend fun ImageLoader.loadAdaptiveIconPng(
    source: Any,
    sizePx: Int = ADAPTIVE_ICON_DEFAULT_SIZE_PX,
): ByteArray {
    val bitmap = loadAdaptiveIconBitmap(source, sizePx)
    return withContext(Dispatchers.Default) {
        try {
            bitmap.compressToAdaptivePng()
        } finally {
            bitmap.recycle()
        }
    }
}
