package crow.ui

import android.graphics.Paint
import android.graphics.Path
import crow.motion.Animatable
import crow.motion.Spring
import crow.runtime.BackEvent
import crow.runtime.DisplayCorners
import crow.runtime.NavTransition
import crow.runtime.ScreenChange
import crow.runtime.UiRegion
import crow.signals.detachedRoot
import crow.signals.renderEffect
import crow.ui.node.LNode
import crow.ui.node.PlatformCanvas
import crow.ui.node.hostInvalidateLayers
import crow.ui.node.hostOverlays

/**
 * Computed per-frame geometry, corner radii, uniform scale factors, and alpha values for one frame
 * of [ContainerTransformNavTransition]. Reused across frames to guarantee zero heap allocation.
 */
internal class ContainerFrameState {
    /** Morphing container bounds `[x, y, w, h]` in root pixels. */
    val containerRect: FloatArray = FloatArray(4)

    /** Morphing container corner radii `[tlX, tlY, trX, trY, brX, brY, blX, blY]` in pixels. */
    val containerRadii: FloatArray = FloatArray(8)

    /** Scrim alpha in `0..255` (`p * baseScrimAlpha`). */
    var scrimAlpha: Int = 0

    /** Uniform scale factor (`scaleX == scaleY`) applied to the source container content. */
    var sourceScale: Float = 1f

    /** Uniform scale factor (`scaleX == scaleY`) applied to the arriving screen content. */
    var arrivingScale: Float = 1f

    /** Opacity (`0f..1f`) of the arriving screen (`FADE_MODE_IN` over `[0, fadeEnd]`). */
    var arrivingAlpha: Float = 0f

    /**
     * Opacity (`0f..1f`) of the container surface fill (`1f` with source; fades in on fallback).
     */
    var containerFillAlpha: Float = 1f

    /** Whether source container content should be drawn on this frame. */
    var drawSource: Boolean = false

    /** Whether arriving screen content should be drawn on this frame. */
    var drawArriving: Boolean = false
}

/**
 * Pure, allocation-free frame evaluation for [ContainerTransformNavTransition]
 * (docs/proposal/CONTAINER-TRANSFORM.md §3).
 *
 * Content is only ever scaled uniformly (`scaleX == scaleY`); shape differences are expressed
 * through the morphed rounded-rectangle clip (`containerRect` + `containerRadii`).
 */
internal fun computeContainerFrame(
    rawP: Float,
    hasSource: Boolean,
    sourceRect: FloatArray,
    sourceRadii: FloatArray,
    targetRect: FloatArray,
    targetRadii: FloatArray,
    scrimColor: Int,
    fadeEnd: Float,
    fallbackScale: Float,
    out: ContainerFrameState,
) {
    val p = rawP.coerceIn(0f, 1f)
    val baseScrimAlpha = (scrimColor ushr 24) and 0xFF
    out.scrimAlpha = (baseScrimAlpha * p + 0.5f).toInt().coerceIn(0, 255)

    val tw = targetRect[2]
    val th = targetRect[3]
    if (tw <= 0f || th <= 0f) {
        out.drawSource = false
        out.drawArriving = false
        out.containerRect[0] = 0f
        out.containerRect[1] = 0f
        out.containerRect[2] = 0f
        out.containerRect[3] = 0f
        for (i in 0 until 8) out.containerRadii[i] = 0f
        return
    }

    val arrivingAlpha =
        if (fadeEnd <= 0f) {
            if (p > 0f) 1f else 0f
        } else {
            (p / fadeEnd).coerceIn(0f, 1f)
        }
    out.arrivingAlpha = arrivingAlpha

    if (hasSource && sourceRect[2] > 1f && sourceRect[3] > 1f) {
        SharedTransitionDraw.lerpRect(sourceRect, targetRect, p, out.containerRect)
        SharedTransitionDraw.lerpRadii8(sourceRadii, targetRadii, p, out.containerRadii)
        out.sourceScale = out.containerRect[2] / sourceRect[2]
        out.arrivingScale = out.containerRect[2] / tw
        out.containerFillAlpha = 1f
        out.drawSource = true
        out.drawArriving = arrivingAlpha > 0f
    } else {
        val fw = tw * fallbackScale
        val fh = th * fallbackScale
        val fx = targetRect[0] + (tw - fw) * 0.5f
        val fy = targetRect[1] + (th - fh) * 0.5f
        out.containerRect[0] = fx + (targetRect[0] - fx) * p
        out.containerRect[1] = fy + (targetRect[1] - fy) * p
        out.containerRect[2] = fw + (tw - fw) * p
        out.containerRect[3] = fh + (th - fh) * p
        for (i in 0 until 8) out.containerRadii[i] = targetRadii[i].coerceAtLeast(0f)
        out.sourceScale = 1f
        out.arrivingScale = out.containerRect[2] / tw
        out.containerFillAlpha = arrivingAlpha
        out.drawSource = false
        out.drawArriving = arrivingAlpha > 0f
    }
}

/**
 * Seekable Material / hero **container-transform** [NavTransition] for `NavHost`, rendered in one
 * zero-allocation host overlay pass (docs/proposal/CONTAINER-TRANSFORM.md).
 *
 * Content is only ever scaled **uniformly** (`scaleX == scaleY`); the card-to-screen shape change
 * is a morphing rounded-rectangle clip interpolating from the source container's corner radii
 * (`Modifier.sharedContainer(key, cornerRadius)` or its own clip/background radii) to the device's
 * physical [DisplayCorners]. The arriving screen fades in over `p ∈ [0, fadeEnd]` (Material's
 * default `FADE_MODE_IN`) while a scrim dims the stationary underlying screen.
 *
 * On pop and predictive back (`seek`), the source container is re-resolved live by key from the
 * revealed screen so list scrolls, relayouts, and rotations always land back on the card's current
 * bounds. When no matching source container exists, falls back to a centered container morphing
 * from [fallbackScale] with the display's corner radii.
 *
 * @param spring Spring physics driving forward expansion, pop collapse, and gesture release.
 * @param sharedKey Optional explicit `Modifier.sharedContainer(key)` /
 *   `Modifier.sharedElement(key)` to anchor the container morph; when `null`, uses the first shared
 *   key present on both screens.
 * @param scrimColor ARGB scrim color drawn over the underlying screen at full expansion (`0`
 *   disables).
 * @param containerColor Opaque surface fill drawn inside the morphing rounded container (`0`
 *   disables).
 * @param fadeEnd Progress fraction (`0f..1f`, default `0.3f`) by which the arriving screen reaches
 *   full opacity (`FADE_MODE_IN`).
 * @param fallbackScale Starting uniform scale (`(0f, 1f]`) when no matching source container
 *   exists.
 */
public class ContainerTransformNavTransition(
    private val spring: Spring = Spring.Calm,
    private val sharedKey: Any? = null,
    private val scrimColor: Int = DEFAULT_SCRIM_COLOR,
    private val containerColor: Int = DEFAULT_CONTAINER_COLOR,
    private val fadeEnd: Float = DEFAULT_FADE_END,
    private val fallbackScale: Float = DEFAULT_FALLBACK_SCALE,
) : NavTransition {

    init {
        require(fadeEnd in 0f..1f) { "fadeEnd must be in 0..1, was $fadeEnd" }
        require(fallbackScale > 0f && fallbackScale <= 1f) {
            "fallbackScale must be in (0, 1], was $fallbackScale"
        }
    }

    /**
     * One active container-transform overlay driving both the underlying (`below`) and arriving or
     * exiting (`above`) regions from a single progress [Animatable] (`0f` = card, `1f` = full
     * screen).
     */
    private inner class ContainerSession(
        val above: NodeRegion,
        var below: NodeRegion?,
        var key: Any?,
        initialProgress: Float,
    ) : CancellableMotion {
        val progress: Animatable = Animatable(initialProgress, threshold = 0.0005f)
        var aboveDone: (() -> Unit)? = null
        var belowDone: (() -> Unit)? = null
        var seekPos: Float = Float.NaN
        var seekNanos: Long = 0L
        var seekVelocity: Float = 0f

        private val host = above.env.host ?: above.parentNode.hostOf(above.parentNode)
        private val aboveNodes = ArrayList<LNode>(4)
        private val belowNodes = ArrayList<LNode>(4)
        private var sourceNode: LNode? = null
        private var sourceHidden = false
        private var aboveHidden = false
        private var overlayRegistered = false
        private var finished = false
        private var publishedProgress = Float.NaN

        // Reused per-frame scratch buffers (zero heap allocation in drawAt).
        private val posScratch = IntArray(2)
        private val sourceRect = FloatArray(4)
        private val sourceInsets = FloatArray(2)
        private val sourceRadii = FloatArray(8)
        private val targetRect = FloatArray(4)
        private val targetRadii = FloatArray(8)
        private val clipPath = Path()
        private val frameState = ContainerFrameState()
        private val scrimPaint = Paint().apply { style = Paint.Style.FILL }
        private val containerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val overlay: (PlatformCanvas) -> Unit = { canvas -> drawAt(canvas) }
        private val stopFollowing: () -> Unit = detachedRoot { dispose ->
            renderEffect({ progress.value }) { p, _ -> onProgress(p) }
            dispose
        }

        fun attach() {
            hideAboveNodes()
            resolveAndHideSource()
            if (!overlayRegistered && host != null) {
                overlayRegistered = true
                host.hostOverlays.add(overlay)
                host.hostInvalidateLayers()
            }
        }

        fun attachBelow(region: NodeRegion) {
            // drawAt resolves late or detached sources. A repeated seek on the same region
            // already received its depth from onProgress.
            if (below === region) return
            if (below?.motion === this) {
                below?.motion = null
            }
            below = region
            region.motion = this
            region.depthSink?.invoke(progress.peek().coerceIn(0f, 1f))
            resolveAndHideSource()
            host?.hostInvalidateLayers()
        }

        fun animateTo(target: Float, onSettled: (finished: Boolean) -> Unit) {
            seekPos = Float.NaN
            progress.animateTo(target, spring) { ok ->
                if (!ok) return@animateTo
                val aDone = aboveDone
                val bDone = belowDone
                aboveDone = null
                belowDone = null
                onProgress(target)
                teardown()
                onSettled(true)
                aDone?.invoke()
                bDone?.invoke()
            }
        }

        fun seekTo(next: Float) {
            val now = UiClock.uptimeNanos()
            if (!seekPos.isNaN() && now > seekNanos) {
                val v = (next - seekPos) / ((now - seekNanos) / 1e9f)
                seekVelocity = 0.6f * v + 0.4f * seekVelocity
            } else {
                seekVelocity = 0f
            }
            seekPos = next
            seekNanos = now
            progress.snapTo(next, seekVelocity)
            onProgress(next)
        }

        override fun cancel() {
            val aDone = aboveDone
            val bDone = belowDone
            aboveDone = null
            belowDone = null
            progress.snapTo(progress.peek())
            teardown()
            aDone?.invoke()
            bDone?.invoke()
        }

        private fun onProgress(rawP: Float) {
            val p = rawP.coerceIn(0f, 1f)
            // Synchronous seeks and the following render flush refer to the same frame.
            if (p == publishedProgress) return
            publishedProgress = p
            above.depthSink?.invoke(-(1f - p))
            below?.depthSink?.invoke(p)
            host?.hostInvalidateLayers()
        }

        private fun hideAboveNodes() {
            aboveNodes.clear()
            above.collectNodes(aboveNodes)
            for (i in 0 until aboveNodes.size) {
                val n = aboveNodes[i]
                if (!n.isAnchor) n.setLayerProperties(alpha = 0f)
            }
            aboveHidden = aboveNodes.isNotEmpty()
        }

        private fun restoreAboveNodes() {
            if (!aboveHidden) return
            aboveHidden = false
            aboveNodes.clear()
            above.collectNodes(aboveNodes)
            for (i in 0 until aboveNodes.size) {
                val n = aboveNodes[i]
                if (!n.isAnchor) n.setLayerProperties(alpha = 1f)
            }
        }

        private fun hideSource(node: LNode?) {
            if (sourceNode === node && sourceHidden) return
            restoreSource()
            sourceNode = node
            if (node != null) {
                node.setLayerProperties(alpha = 0f)
                sourceHidden = true
            }
        }

        private fun restoreSource() {
            val prev = sourceNode
            if (prev != null && sourceHidden) {
                prev.setLayerProperties(alpha = 1f)
            }
            sourceHidden = false
            sourceNode = null
        }

        private fun isNodeAttached(node: LNode?): Boolean =
            node != null && node.hostOf(node) != null

        private fun resolveAndHideSource() {
            val belowRegion = below ?: return
            val resolved = findSourceNode(belowRegion, above, key, belowNodes, aboveNodes)
            if (resolved != null) {
                if (key == null) {
                    key = resolved.first
                    keyByRegion[above] = resolved.first
                }
                hideSource(resolved.second)
            } else {
                restoreSource()
            }
        }

        private fun teardown() {
            if (finished) return
            finished = true
            if (pendingExitSession === this) pendingExitSession = null
            if (activeSeekSession === this) activeSeekSession = null
            stopFollowing()
            if (overlayRegistered) {
                overlayRegistered = false
                host?.hostOverlays?.remove(overlay)
            }
            restoreSource()
            restoreAboveNodes()
            if (above.motion === this) above.motion = null
            if (below?.motion === this) below?.motion = null
            host?.hostInvalidateLayers()
        }

        private fun drawAt(canvas: PlatformCanvas) {
            if (finished) return
            val parentNode = above.parentNode
            val pw = parentNode.measuredWidth
            val ph = parentNode.measuredHeight
            if (pw > 0 && ph > 0) {
                parentNode.positionInRoot(posScratch)
                targetRect[0] = posScratch[0].toFloat()
                targetRect[1] = posScratch[1].toFloat()
                targetRect[2] = pw.toFloat()
                targetRect[3] = ph.toFloat()
            } else {
                targetRect[0] = 0f
                targetRect[1] = 0f
                targetRect[2] = above.env.widthPx.toFloat()
                targetRect[3] = above.env.heightPx.toFloat()
            }
            if (targetRect[2] <= 0f || targetRect[3] <= 0f) return

            // Re-resolve the source container if it was lazily materialized (e.g. LazyColumn) or
            // detached on relayout/rotation; when attached, read its live bounds directly.
            val belowRegion = below
            if (belowRegion != null && (sourceNode == null || !isNodeAttached(sourceNode))) {
                resolveAndHideSource()
            }
            val src = sourceNode
            var hasSource = false
            if (src != null) {
                SharedTransitionDraw.captureNodeGeometry(
                    node = src,
                    env = above.env,
                    posScratch = posScratch,
                    outRect = sourceRect,
                    outInsets = sourceInsets,
                    outRadii = sourceRadii,
                )
                hasSource = sourceRect[2] > 1f && sourceRect[3] > 1f
            }

            val corners = above.env.appHost?.config?.displayCorners?.peek() ?: DisplayCorners.Zero
            SharedTransitionDraw.fillDisplayCornerRadiiPx(
                corners,
                parentNode.effectiveRtl(),
                targetRadii,
            )

            computeContainerFrame(
                rawP = progress.peek(),
                hasSource = hasSource,
                sourceRect = sourceRect,
                sourceRadii = sourceRadii,
                targetRect = targetRect,
                targetRadii = targetRadii,
                scrimColor = scrimColor,
                fadeEnd = fadeEnd,
                fallbackScale = fallbackScale,
                out = frameState,
            )

            // 1. Scrim over the underlying screen.
            if (frameState.scrimAlpha > 0) {
                scrimPaint.color = (frameState.scrimAlpha shl 24) or (scrimColor and 0x00FFFFFF)
                canvas.drawRect(
                    targetRect[0],
                    targetRect[1],
                    targetRect[0] + targetRect[2],
                    targetRect[1] + targetRect[3],
                    scrimPaint,
                )
            }

            // 2. Morphing rounded container clip + surface fill.
            val cRect = frameState.containerRect
            if (cRect[2] <= 0f || cRect[3] <= 0f) return
            val containerSaved = canvas.save()
            SharedTransitionDraw.clipRoundedRect(canvas, clipPath, cRect, frameState.containerRadii)

            val baseContainerA = (containerColor ushr 24) and 0xFF
            if (baseContainerA > 0) {
                val fillA =
                    (baseContainerA * frameState.containerFillAlpha + 0.5f).toInt().coerceIn(0, 255)
                if (fillA > 0) {
                    containerPaint.color = (fillA shl 24) or (containerColor and 0x00FFFFFF)
                    canvas.drawRect(
                        cRect[0],
                        cRect[1],
                        cRect[0] + cRect[2],
                        cRect[1] + cRect[3],
                        containerPaint,
                    )
                }
            }

            // 3. Source container content, uniformly scaled to container width, top-aligned,
            // opaque.
            if (frameState.drawSource && src != null) {
                SharedTransitionDraw.drawNodeUniformFitWidth(
                    canvas = canvas,
                    node = src,
                    containerRect = cRect,
                    surfaceW = sourceRect[2],
                    surfaceH = sourceRect[3],
                    insetX = sourceInsets[0],
                    insetY = sourceInsets[1],
                    alpha = 1f,
                )
            }

            // 4. Arriving screen root nodes, uniformly scaled to container width, top-aligned,
            // fading in.
            if (frameState.drawArriving) {
                aboveNodes.clear()
                above.collectNodes(aboveNodes)
                SharedTransitionDraw.drawNodesUniformFitWidth(
                    canvas = canvas,
                    nodes = aboveNodes,
                    containerRect = cRect,
                    targetW = targetRect[2],
                    targetH = targetRect[3],
                    alpha = frameState.arrivingAlpha,
                )
            }

            canvas.restoreToCount(containerSaved)
        }
    }

    /** Covered region announced by `Cover` just before `Enter` on a forward push. */
    private var pendingBelow: NodeRegion? = null
    private var pendingBelowDone: (() -> Unit)? = null

    /** Exit session created by `Exit` just before `Reveal` on a pop. */
    private var pendingExitSession: ContainerSession? = null

    /** Active seek session created by `seek(Exit)` just before `seek(Reveal)`. */
    private var activeSeekSession: ContainerSession? = null

    /** Resolved shared key remembered per pushed foreground region for pop / predictive back. */
    private val keyByRegion: HashMap<UiRegion, Any> = HashMap()

    override fun bindDepth(region: UiRegion, onDepth: (Float) -> Unit) {
        (region as? NodeRegion)?.depthSink = onDepth
    }

    override fun animate(region: UiRegion, change: ScreenChange, modal: Boolean, done: () -> Unit) {
        val r = region as NodeRegion
        when (change) {
            ScreenChange.Cover -> handleCover(r, done)
            ScreenChange.Enter -> handleEnter(r, done)
            ScreenChange.Exit -> handleExit(r, done)
            ScreenChange.Reveal -> handleReveal(r, done)
        }
    }

    private fun handleCover(r: NodeRegion, done: () -> Unit) {
        // Predictive-back cancel calls Enter(above) first, then Cover(below) second: attach to
        // the already-running session instead of starting a new push.
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.below === r) {
            existing.belowDone?.let { prev ->
                existing.belowDone = null
                prev()
            }
            existing.belowDone = done
            return
        }
        cancelOtherMotion(r)
        // Flush any stale unconsumed pendingBelow before recording the new covered screen.
        pendingBelowDone?.let { stale ->
            pendingBelow = null
            pendingBelowDone = null
            stale()
        }
        pendingBelow = r
        pendingBelowDone = done
    }

    private fun handleEnter(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.above === r) {
            // Predictive-back cancel (or mid-flight reversal back to Enter).
            if (activeSeekSession === existing) activeSeekSession = null
            if (pendingExitSession === existing) pendingExitSession = null
            existing.aboveDone?.let { prev ->
                existing.aboveDone = null
                prev()
            }
            existing.aboveDone = done
            existing.animateTo(1f) {}
            return
        }

        cancelOtherMotion(r)
        val below = pendingBelow
        val belowDone = pendingBelowDone
        pendingBelow = null
        pendingBelowDone = null

        val key = sharedKey ?: keyByRegion[r]
        val session =
            ContainerSession(
                above = r,
                below = below,
                key = key,
                initialProgress = 0f,
            )
        r.motion = session
        below?.motion = session
        session.aboveDone = done
        session.belowDone = belowDone
        session.attach()
        session.animateTo(1f) {}
    }

    private fun handleExit(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.above === r) {
            // Commit after predictive-back seek, or pop interrupting a push mid-flight.
            if (activeSeekSession === existing) activeSeekSession = null
            existing.aboveDone?.let { prev ->
                existing.aboveDone = null
                prev()
            }
            existing.aboveDone = done
            pendingExitSession = existing
            existing.animateTo(0f) {
                keyByRegion.remove(r)
            }
            return
        }

        cancelOtherMotion(r)
        val key = sharedKey ?: keyByRegion[r]
        val session =
            ContainerSession(
                above = r,
                below = null,
                key = key,
                initialProgress = 1f,
            )
        r.motion = session
        session.aboveDone = done
        pendingExitSession = session
        session.attach()
        session.animateTo(0f) {
            keyByRegion.remove(r)
        }
    }

    private fun handleReveal(r: NodeRegion, done: () -> Unit) {
        val existing = r.motion as? ContainerSession
        if (existing != null && existing.below === r) {
            if (pendingExitSession === existing) pendingExitSession = null
            existing.belowDone?.let { prev ->
                existing.belowDone = null
                prev()
            }
            existing.belowDone = done
            return
        }
        val exitSession = pendingExitSession
        if (exitSession != null) {
            pendingExitSession = null
            cancelOtherMotion(r)
            exitSession.belowDone = done
            exitSession.attachBelow(r)
            return
        }
        // Exit already settled synchronously (e.g. Motion.timeScale == 0f): finish Reveal cleanly.
        cancelOtherMotion(r)
        r.depthSink?.invoke(0f)
        done()
    }

    override fun seek(region: UiRegion, change: ScreenChange, modal: Boolean, event: BackEvent) {
        val r = region as NodeRegion
        val next = (1f - event.progress.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        when (change) {
            ScreenChange.Exit -> {
                val existing = r.motion as? ContainerSession
                val session =
                    if (existing != null && existing.above === r) {
                        existing
                    } else {
                        cancelOtherMotion(r)
                        val key = sharedKey ?: keyByRegion[r]
                        ContainerSession(
                                above = r,
                                below = null,
                                key = key,
                                initialProgress = next,
                            )
                            .also {
                                r.motion = it
                                it.attach()
                            }
                    }
                session.aboveDone?.let { prev ->
                    session.aboveDone = null
                    prev()
                }
                activeSeekSession = session
                session.seekTo(next)
            }
            ScreenChange.Reveal -> {
                val session =
                    (r.motion as? ContainerSession)?.takeIf { it.below === r } ?: activeSeekSession
                if (session != null) {
                    session.belowDone?.let { prev ->
                        session.belowDone = null
                        prev()
                    }
                    session.attachBelow(r)
                }
            }
            ScreenChange.Enter,
            ScreenChange.Cover -> Unit
        }
    }

    override fun reset(region: UiRegion) {
        val r = region as NodeRegion
        if (pendingBelow === r) {
            val done = pendingBelowDone
            pendingBelow = null
            pendingBelowDone = null
            done?.invoke()
        }
        keyByRegion.remove(r)
        resetRegionLayers(r)
    }

    private fun cancelOtherMotion(r: NodeRegion) {
        val m = r.motion
        if (m is CancellableMotion) m.cancel()
    }

    private fun findSourceNode(
        from: NodeRegion,
        to: NodeRegion,
        explicitKey: Any?,
        fromScratch: ArrayList<LNode>,
        toScratch: ArrayList<LNode>,
    ): Pair<Any, LNode>? {
        val shared = from.env.sharedElements
        if (shared.isEmpty()) return null
        fromScratch.clear()
        from.collectNodes(fromScratch)
        toScratch.clear()
        to.collectNodes(toScratch)

        fun LNode.isInside(roots: ArrayList<LNode>): Boolean {
            var cur: LNode? = this
            while (cur != null) {
                for (i in 0 until roots.size) {
                    if (roots[i] === cur) return true
                }
                cur = cur.parent
            }
            return false
        }

        val keyToMatch = explicitKey ?: sharedKey
        if (keyToMatch != null) {
            val nodes = shared[keyToMatch] ?: return null
            val src =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isInside(fromScratch) }
                    ?: return null
            return keyToMatch to src
        }

        for ((k, nodes) in shared) {
            if (nodes.none { it.isInside(toScratch) }) continue
            val src =
                SharedTransitionDraw.pickNode(nodes, from.env) { it.isInside(fromScratch) }
                    ?: continue
            return k to src
        }
        return null
    }

    private companion object {
        const val DEFAULT_SCRIM_COLOR: Int = 0x52000000
        const val DEFAULT_CONTAINER_COLOR: Int = 0xFFFFFFFF.toInt()
        const val DEFAULT_FADE_END: Float = 0.3f
        const val DEFAULT_FALLBACK_SCALE: Float = 0.88f
    }
}
