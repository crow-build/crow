package crow.ui.node

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import crow.signals.Owner

/**
 * Leaf node that renders a static [Bitmap] or an animated [Drawable] (`AnimatedImageDrawable` on
 * API 28+) scaled by [contentScale] (RFC §11.2).
 *
 * Until an image arrives (and underneath it during crossfade), [placeholderColor] fills the content
 * box. When the node has a fixed size, `FILL`, or an [aspectRatio], image arrival is a draw-phase
 * update only; when the box sizes itself from the image's intrinsic dimensions (or an ancestor
 * queried intrinsics), arrival invalidates layout. Whenever the measured content box changes,
 * [onBoxSize] is notified so an [crow.image.ImageLoader] can decode at the measured size.
 *
 * Animated drawables automatically run while [isVisibleOnScreen] is `true` and pause when dormant,
 * hidden, detached, or scrolled out of view. All members are main-thread only.
 */
public class ImageNode : LNode(IMAGE) {
    /**
     * Currently displayed [Bitmap], or `null` while loading (showing [placeholderColor]). For
     * animated images on API 28+, holds the decoded first frame alongside [drawable].
     */
    public var bitmap: Bitmap? = null
        private set

    /**
     * Currently displayed animated [Drawable] (`AnimatedImageDrawable` on API 28+), or `null` for
     * static bitmaps or while loading.
     */
    public val drawable: Drawable?
        get() = anim?.drawable

    /**
     * Whether an animated [drawable] is currently running (`false` when static, paused, off-screen,
     * or dormant).
     */
    public val isAnimating: Boolean
        get() = (anim?.drawable as? Animatable)?.isRunning == true

    /** The component owner that mounted this node, if any (checked for activity and disposal). */
    internal var owner: Owner? = null

    /**
     * How the image is scaled inside the content box: [FIT], [CROP], [FILL_BOUNDS], [INSIDE], or
     * [NONE]. Changing this triggers a draw-phase invalidation only.
     */
    public var contentScale: Int = FIT
        set(value) {
            if (field == value) return
            field = value
            invalidateDraw()
        }

    /**
     * ARGB color drawn while no image is set and behind the image during crossfade (`0` for none).
     * Changing this triggers a draw-phase invalidation only.
     */
    public var placeholderColor: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidateDraw()
        }

    /**
     * Target `width / height` ratio used when width is bounded and height is unspecified (`<= 0f`
     * disables aspect-ratio sizing). Changing this invalidates layout.
     */
    public var aspectRatio: Float = 0f
        set(value) {
            if (field == value) return
            field = value
            invalidateLayout()
        }

    /**
     * Callback invoked on the main thread during layout whenever the measured content box (`width`,
     * `height` in pixels, excluding padding/margins) changes.
     */
    public var onBoxSize: ((width: Int, height: Int) -> Unit)? = null

    private var fadeStart = 0L
    private var fadeMillis = 0
    private var reportedWidth = -1
    private var reportedHeight = -1
    private var intrinsicQueried = false

    /**
     * Rarely needed animated-drawable and software-copy state, allocated lazily so static bitmap
     * nodes don't retain seven null fields and a scratch [RectF].
     */
    private class AnimState {
        var drawable: Drawable? = null
        var attachedRoot: LNode? = null
        var watchedHost: CrowView? = null
        var drawableCallback: Drawable.Callback? = null
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var attachListener: View.OnAttachStateChangeListener? = null
        var softwareCopy: Bitmap? = null
    }

    private var anim: AnimState? = null

    private fun anim(): AnimState = anim ?: AnimState().also { anim = it }

    /**
     * Displays [bitmap], optionally fading it in over [fadeMillis] ms (`0` draws at full opacity
     * immediately). Stops any running animated [drawable] and detaches host animation listeners.
     *
     * Invalidates draw only unless this node's size depends on intrinsic image dimensions. Must be
     * called on the main thread.
     */
    public fun setBitmap(bitmap: Bitmap?, fadeMillis: Int = 0) {
        if (anim?.drawable == null && this.bitmap === bitmap) return
        setDrawable(null, fadeMillis, bitmap)
    }

    /**
     * Displays [drawable] (such as an `AnimatedImageDrawable` on API 28+), fading it in over
     * [fadeMillis] ms (`0` draws immediately) and storing [bitmap] (its first frame, if available)
     * in [ImageNode.bitmap].
     *
     * Passing `drawable = null` stops any previous [Animatable] drawable and detaches host
     * pre-draw/attach listeners. Animated drawables play while [isVisibleOnScreen] is `true` and
     * pause automatically while dormant, hidden, detached, or scrolled off-screen. Invalidates draw
     * only unless the node's layout depends on intrinsic image dimensions. Main-thread only.
     */
    public fun setDrawable(
        drawable: Drawable?,
        fadeMillis: Int = 0,
        bitmap: Bitmap? = this.bitmap.takeIf { drawable != null },
    ) {
        val currentAnim = anim
        val prevDrawable = currentAnim?.drawable
        if (prevDrawable === drawable && this.bitmap === bitmap) return
        val oldW = intrinsicWidth()
        val oldH = intrinsicHeight()
        if (prevDrawable != null && prevDrawable !== drawable) {
            (prevDrawable as? Animatable)?.let { if (it.isRunning) it.stop() }
            if (prevDrawable.callback === currentAnim.drawableCallback) prevDrawable.callback = null
        }
        if (drawable != null) {
            anim().drawable = drawable
        } else if (currentAnim != null) {
            currentAnim.drawable = null
        }
        this.bitmap = bitmap
        anim?.softwareCopy = null
        val sizeChanges =
            sizeDependsOnBitmap() && (oldW != intrinsicWidth() || oldH != intrinsicHeight())
        this.fadeMillis = if (drawable == null && bitmap == null) 0 else fadeMillis
        fadeStart = SystemClock.uptimeMillis()
        if (drawable != null) {
            val state = anim()
            val cb =
                state.drawableCallback
                    ?: object : Drawable.Callback {
                            override fun invalidateDrawable(who: Drawable) {
                                if (who !== anim?.drawable) return
                                if (updateAnimation()) invalidateDraw()
                            }

                            override fun scheduleDrawable(
                                who: Drawable,
                                what: Runnable,
                                `when`: Long,
                            ) {
                                if (who !== anim?.drawable) return
                                if (updateAnimation()) {
                                    val h = hostOf(this@ImageNode)
                                    if (h != null) h.scheduleDrawable(who, what, `when`)
                                    else invalidateDraw()
                                }
                            }

                            override fun unscheduleDrawable(who: Drawable, what: Runnable) {
                                hostOf(this@ImageNode)?.unscheduleDrawable(who, what)
                            }
                        }
                        .also { state.drawableCallback = it }
            drawable.callback = cb
            syncHostListeners()
            updateAnimation()
        } else {
            detachHostListeners()
        }
        if (sizeChanges) invalidateLayout() else invalidateDraw()
    }

    private fun intrinsicWidth(): Int =
        drawable?.intrinsicWidth?.takeIf { it > 0 } ?: bitmap?.width ?: 0

    private fun intrinsicHeight(): Int =
        drawable?.intrinsicHeight?.takeIf { it > 0 } ?: bitmap?.height ?: 0

    private fun sizeDependsOnBitmap(): Boolean =
        intrinsicQueried ||
            (width < 0 && width != FILL) ||
            (height < 0 && height != FILL && aspectRatio <= 0f)

    /**
     * Returns whether this node is currently visible on screen: measured with a non-empty box,
     * neither it nor any ancestor is dormant or hidden, its reactive owner (if any) is active and
     * not disposed, its host view (when attached) is shown, and its bounds intersect every
     * enclosing scroll, lazy, and clipped container up to the root.
     *
     * Untracked query; must be called on the main thread.
     */
    public fun isVisibleOnScreen(): Boolean {
        if (isDormant || isHidden || isUnplaced) return false
        val o = owner
        if (o != null && (o.isDisposed || !o.isActive)) return false
        val curr = visibleRoot(includeMargins = false) ?: return false
        val state = anim
        if (state != null) {
            if (state.attachedRoot != null && curr !== state.attachedRoot) return false
            val rootHost = curr.host
            if (state.watchedHost != null && rootHost !== state.watchedHost) return false
            if (rootHost != null && rootHost.isAttachedToWindow && !rootHost.isShown) return false
        } else {
            val rootHost = curr.host
            if (rootHost != null && rootHost.isAttachedToWindow && !rootHost.isShown) return false
        }
        return true
    }

    /**
     * Starts or stops an [Animatable] [drawable] so its running state matches [isVisibleOnScreen].
     * Returns `true` if the drawable is animated and currently visible. Main-thread only.
     */
    public fun updateAnimation(): Boolean {
        val animatable = anim?.drawable as? Animatable ?: return false
        val visible = isVisibleOnScreen()
        if (visible) {
            if (!animatable.isRunning) animatable.start()
        } else {
            if (animatable.isRunning) animatable.stop()
        }
        return visible
    }

    private fun recordAttachment() {
        val state = anim ?: return
        var curr: LNode = this
        while (true) curr = curr.parent ?: break
        if (curr !== this) state.attachedRoot = curr
    }

    private fun syncHostListeners() {
        val state = anim ?: return
        if (state.drawable !is Animatable) {
            detachHostListeners()
            return
        }
        val h = hostOf(this)
        if (h === state.watchedHost) return
        detachHostListeners()
        if (h != null) {
            state.watchedHost = h
            val preDraw =
                state.preDrawListener
                    ?: ViewTreeObserver.OnPreDrawListener {
                            val animatable = anim?.drawable as? Animatable
                            if (animatable != null) {
                                val wasRunning = animatable.isRunning
                                val running = updateAnimation()
                                if (!wasRunning && running) invalidateDraw()
                            }
                            true
                        }
                        .also { state.preDrawListener = it }
            val attach =
                state.attachListener
                    ?: object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) {
                                if (updateAnimation()) invalidateDraw()
                            }

                            override fun onViewDetachedFromWindow(v: View) {
                                (anim?.drawable as? Animatable)?.let { if (it.isRunning) it.stop() }
                            }
                        }
                        .also { state.attachListener = it }
            h.viewTreeObserver.addOnPreDrawListener(preDraw)
            h.addOnAttachStateChangeListener(attach)
        }
    }

    private fun detachHostListeners() {
        val state = anim ?: return
        val h = state.watchedHost ?: return
        state.watchedHost = null
        state.preDrawListener?.let { listener ->
            val vto = h.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(listener)
        }
        state.attachListener?.let { h.removeOnAttachStateChangeListener(it) }
    }

    override fun intrinsicContentWidth(max: Boolean, maxHeight: Int): Int {
        if (aspectRatio > 0f && maxHeight != INFINITE) {
            return (maxHeight * aspectRatio).toInt()
        }
        intrinsicQueried = true
        val iw = intrinsicWidth()
        val ih = intrinsicHeight()
        if (iw <= 0 || ih <= 0) return 0
        if (maxHeight == INFINITE || ih <= maxHeight) return iw
        return (iw * (maxHeight.toFloat() / ih)).toInt()
    }

    override fun intrinsicContentHeight(max: Boolean, maxWidth: Int): Int {
        if (aspectRatio > 0f && maxWidth != INFINITE) {
            return (maxWidth / aspectRatio).toInt()
        }
        intrinsicQueried = true
        val iw = intrinsicWidth()
        val ih = intrinsicHeight()
        if (iw <= 0 || ih <= 0) return 0
        if (maxWidth == INFINITE || iw <= maxWidth) return ih
        return (ih * (maxWidth.toFloat() / iw)).toInt()
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        val iw = intrinsicWidth()
        val ih = intrinsicHeight()
        when {
            aspectRatio > 0f && maxWidth != INFINITE -> {
                contentWidth = maxWidth
                contentHeight = (maxWidth / aspectRatio).toInt()
            }
            iw <= 0 || ih <= 0 -> {
                contentWidth = 0
                contentHeight = 0
            }
            else -> {
                // The image's size, scaled down (never up) to fit the constraints.
                val scale =
                    minOf(
                        1f,
                        maxWidth.toFloat() / iw,
                        if (maxHeight == INFINITE) 1f else maxHeight.toFloat() / ih,
                    )
                contentWidth = (iw * scale).toInt()
                contentHeight = (ih * scale).toInt()
            }
        }
    }

    override fun measured() {
        recordAttachment()
        syncHostListeners()
        updateAnimation()
        val w = measuredWidth - contentInsetLeft - contentInsetRight
        val h = measuredHeight - contentInsetTop - contentInsetBottom
        if (w == reportedWidth && h == reportedHeight) return
        reportedWidth = w
        reportedHeight = h
        onBoxSize?.invoke(w, h)
    }

    override fun drawContent(canvas: Canvas, ox: Float, oy: Float) {
        // A static bitmap needs no per-frame host walk, including during shared-element flights.
        if (drawable is Animatable) {
            recordAttachment()
            syncHostListeners()
            updateAnimation()
        }
        val left = ox + contentInsetLeft
        val top = oy + contentInsetTop
        val boxW = (measuredWidth - contentInsetLeft - contentInsetRight).toFloat()
        val boxH = (measuredHeight - contentInsetTop - contentInsetBottom).toFloat()
        val d = drawable
        val b = bitmap
        val hasImage = d != null || b != null
        val alpha = fadeAlpha()
        if (placeholderColor != 0 && (!hasImage || alpha < 1f)) {
            placeholderPaint.color = placeholderColor
            canvas.drawRect(left, top, left + boxW, top + boxH, placeholderPaint)
        }
        if (!hasImage || boxW <= 0f || boxH <= 0f) return
        val iw = intrinsicWidth().toFloat()
        val ih = intrinsicHeight().toFloat()
        if (iw <= 0f || ih <= 0f) return
        val scale =
            when (contentScale) {
                CROP -> maxOf(boxW / iw, boxH / ih)
                INSIDE -> minOf(1f, boxW / iw, boxH / ih)
                FILL_BOUNDS -> 0f
                NONE -> 1f
                else -> minOf(boxW / iw, boxH / ih)
            }
        val dst = scratchDst
        if (contentScale == FILL_BOUNDS) {
            dst.set(left, top, left + boxW, top + boxH)
        } else {
            val w = iw * scale
            val h = ih * scale
            dst.set(
                left + (boxW - w) / 2,
                top + (boxH - h) / 2,
                left + (boxW + w) / 2,
                top + (boxH + h) / 2,
            )
        }
        val alphaInt = (alpha * 255).toInt()
        val clip =
            contentScale == CROP ||
                (contentScale == NONE && (dst.width() > boxW || dst.height() > boxH))
        val reach = DrawReach.current
        if (clip) reach?.add(canvas, left, top, left + boxW, top + boxH)
        else if (d == null || d.staysInBounds())
            reach?.add(canvas, dst.left, dst.top, dst.right, dst.bottom)
        else reach?.unknown()
        if (clip) {
            canvas.save()
            canvas.clipRect(left, top, left + boxW, top + boxH)
        }
        if (d != null) {
            val dw = d.intrinsicWidth
            val dh = d.intrinsicHeight
            d.alpha = alphaInt
            if (dw > 0 && dh > 0) {
                d.setBounds(0, 0, dw, dh)
                canvas.save()
                canvas.translate(dst.left, dst.top)
                canvas.scale(dst.width() / dw, dst.height() / dh)
                d.draw(canvas)
                canvas.restore()
            } else {
                d.setBounds(
                    dst.left.toInt(),
                    dst.top.toInt(),
                    dst.right.toInt(),
                    dst.bottom.toInt(),
                )
                d.draw(canvas)
            }
        } else if (b != null) {
            val paint = bitmapPaint
            paint.alpha = alphaInt
            canvas.drawBitmap(drawableFor(b, canvas), null, dst, paint)
        }
        if (clip) canvas.restore()
        if (alpha < 1f) invalidateDraw() // keep fading (draw phase only)
    }

    // A hardware bitmap can't be drawn on a software canvas (screenshots, software layers): draw a
    // copy.
    private fun drawableFor(b: Bitmap, canvas: Canvas): Bitmap {
        if (
            canvas.isHardwareAccelerated ||
                android.os.Build.VERSION.SDK_INT < 26 ||
                b.config != Bitmap.Config.HARDWARE
        )
            return b
        val state = anim()
        state.softwareCopy?.let { if (it.width == b.width && it.height == b.height) return it }
        return b.copy(Bitmap.Config.ARGB_8888, false).also { state.softwareCopy = it }
    }

    /** Whether a drawable is a picture: a custom one may draw past the bounds it is given. */
    private fun android.graphics.drawable.Drawable.staysInBounds(): Boolean =
        this is android.graphics.drawable.BitmapDrawable ||
            this is android.graphics.drawable.VectorDrawable ||
            this is android.graphics.drawable.ColorDrawable ||
            (android.os.Build.VERSION.SDK_INT >= 28 &&
                this is android.graphics.drawable.AnimatedImageDrawable)

    private fun fadeAlpha(): Float {
        if (fadeMillis <= 0) return 1f
        val t = (SystemClock.uptimeMillis() - fadeStart).toFloat() / fadeMillis
        return if (t >= 1f) {
            fadeMillis = 0
            1f
        } else {
            t.coerceAtLeast(0f)
        }
    }

    public companion object {
        /** Scales uniformly to fit entirely inside the content box, centered (may letterbox). */
        public const val FIT: Int = 0

        /**
         * Scales uniformly to cover the entire content box, centered and clipped to the box bounds.
         */
        public const val CROP: Int = 1

        /**
         * Stretches width and height independently to fill the content box without preserving
         * aspect ratio.
         */
        public const val FILL_BOUNDS: Int = 2

        /** Scales down uniformly only if larger than the content box; never upscales, centered. */
        public const val INSIDE: Int = 3

        /** Draws at 1:1 native pixel dimensions centered inside the content box without scaling. */
        public const val NONE: Int = 4

        private val placeholderPaint = Paint().apply { style = Paint.Style.FILL }
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val scratchDst = RectF()
    }
}
