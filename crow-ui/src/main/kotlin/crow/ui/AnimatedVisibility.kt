package crow.ui

import crow.motion.Animatable
import crow.motion.Motion
import crow.motion.Spring
import crow.runtime.LocalAppHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.signals.Owner
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack
import crow.ui.node.LNode
import kotlin.math.roundToInt

/**
 * Enter/exit motion specification for [AnimatedVisibility] (RFC §12).
 *
 * Content fades (when [fade] is `true`), scales from [scaleFrom], rises from [slideUpDp] below its
 * layout position, and optionally expands/collapses its vertical height between `0` and its natural
 * height (when [expandVertically] is `true`, clipping overflow while animating) on [spring].
 * Exiting content plays the same motion in reverse.
 *
 * When [expandVertically] is `false`, all animated properties are layer-phase `RenderNode`
 * transforms so nothing re-measures or re-records. Set [expandVertically] to `true` (or use
 * [ExpandVertically]) for inline disclosures, accordions, and trace details so siblings below
 * follow smoothly on both expand and collapse.
 *
 * @param fade Whether opacity animates between `0f` and `1f`.
 * @param scaleFrom Starting uniform scale factor when hidden (`1f` disables scaling).
 * @param slideUpDp Starting vertical offset in dp below the resting layout position.
 * @param spring Spring physics driving both enter and exit motion.
 * @param expandVertically Whether vertical layout height animates between `0` and natural height
 *   (clipped while animating) on enter and exit.
 */
public class VisibilityTransition(
    public val fade: Boolean = true,
    public val scaleFrom: Float = 1f,
    public val slideUpDp: Float = 0f,
    public val spring: Spring = Spring.Default,
    public val expandVertically: Boolean = false,
) {
    /** Built-in [VisibilityTransition] presets. */
    public companion object {
        /** Fades in and out. */
        public val Fade: VisibilityTransition = VisibilityTransition()

        /** Fades and grows from 92% (menus, popups, dialogs). */
        public val Pop: VisibilityTransition =
            VisibilityTransition(scaleFrom = 0.92f, spring = Spring.Snappy)

        /** Fades and rises 24 dp (banners, snackbars, list details). */
        public val Rise: VisibilityTransition = VisibilityTransition(slideUpDp = 24f)

        /**
         * Fades and smoothly expands/collapses vertical height between `0` and natural height while
         * clipping overflow (disclosures, accordions, trace details).
         */
        public val ExpandVertically: VisibilityTransition =
            VisibilityTransition(expandVertically = true)
    }
}

/**
 * Mounts and displays [content] while [visible] is `true`, animating enter and exit motion
 * specified by [transition] (RFC §7.3 & §12).
 *
 * When [visible] turns `false`, the subtree becomes an inert *ghost* (still mounted and drawn,
 * taking no input) until the exit spring settles, at which point its owner and nodes are disposed.
 * If [visible] turns `true` again mid-exit, the same subtree and state animate back from its
 * current position and velocity. Content that is already visible on the first frame — or when
 * reduced motion / zero [Motion.timeScale] is active — snaps immediately without animating.
 *
 * With [VisibilityTransition.expandVertically] disabled (the default [VisibilityTransition.Fade]),
 * content keeps its layout bounds until disposed and animates strictly in the layer phase. With
 * [VisibilityTransition.ExpandVertically] (or `expandVertically = true`), vertical height animates
 * smoothly between `0` and natural height on both enter and exit while clipping overflow so
 * following siblings follow every frame. To animate its height, the content is wrapped in one
 * node: a `Column` (keeping the parent's alignment) when the parent is a `Column`, otherwise a
 * `Box`, so give multi-child content outside a `Column` its own `Row` or `Column`. Height changes
 * re-measure layout each frame, so keep it for short disclosures rather than large lists.
 * [visible] is live and tracked; [transition] is `@Once`.
 * Must be called on the UI thread inside a `@Ui` scope.
 *
 * ```kotlin
 * AnimatedVisibility(showDetails, VisibilityTransition.ExpandVertically) { Details() }
 * ```
 */
@Ui
public fun AnimatedVisibility(
    visible: Boolean,
    @Once transition: VisibilityTransition = VisibilityTransition.Fade,
    content: @Ui () -> Unit,
) {
    animatedVisibility(currentUiScope(), { visible }, transition) { scope ->
        invokeUi(content, scope)
    }
}

/**
 * Low-level entry point behind [AnimatedVisibility] for manual UI construction without the compiler
 * plugin.
 *
 * Tracks [visible] inside a render effect owned by the current owner; when that owner disposes, any
 * active animation snaps to its target and the child owner is unmounted. Must be called on the UI
 * thread with a [UiNodeScope] and active owner.
 */
public fun animatedVisibility(
    scope: UiScope,
    visible: () -> Boolean,
    transition: VisibilityTransition,
    content: (UiScope) -> Unit,
) {
    val parent: Owner? = currentOwner()
    val appHost = LocalAppHost.current
    val nodeScope = scope as UiNodeScope
    val region = scope.openRegion() as NodeRegion
    val progress = Animatable(0f, threshold = 0.002f)
    var dispose: (() -> Unit)? = null
    var expandSlot: ExpandVerticallyNode? = null
    val nodes = ArrayList<LNode>()
    val slidePx = region.env.px(transition.slideUpDp).toFloat()

    fun reducedMotion(): Boolean =
        (appHost?.config?.reducedMotion?.peek() == true) ||
            Motion.clock == null ||
            Motion.timeScale <= 0f

    fun applyProgress(p: Float) {
        val clamped = p.coerceIn(0f, 1f)
        val scale = transition.scaleFrom + (1f - transition.scaleFrom) * p
        val alpha = if (transition.fade) clamped else 1f
        val ty = (1f - p) * slidePx
        val slot = expandSlot
        if (slot != null) {
            if (slot.heightFraction != clamped) {
                slot.heightFraction = clamped
                slot.invalidateLayout()
            }
            slot.setLayerProperties(
                alpha = alpha,
                translationY = ty,
                scaleX = scale,
                scaleY = scale,
            )
        } else {
            nodes.clear()
            region.collectNodes(nodes)
            for (node in nodes) {
                node.setLayerProperties(
                    alpha = alpha,
                    translationY = ty,
                    scaleX = scale,
                    scaleY = scale,
                )
            }
        }
    }

    fun unmount() {
        expandSlot = null
        dispose?.invoke()
        dispose = null
        region.clear()
    }

    renderEffect({ visible() }) { show, previous ->
        untrack {
            val first = previous == null
            val snap = first || reducedMotion()
            if (show) {
                if (dispose == null) {
                    runWithOwner(parent) {
                        root { d ->
                            dispose = d
                            if (transition.expandVertically) {
                                val slotKind =
                                    if (region.parentNode.kind == LNode.COLUMN) LNode.COLUMN
                                    else LNode.BOX
                                val slot =
                                    ExpandVerticallyNode(slotKind).apply {
                                        if (slotKind == LNode.COLUMN) {
                                            contentAlignment = region.parentNode.contentAlignment
                                        }
                                        heightFraction =
                                            if (snap) 1f else progress.peek().coerceIn(0f, 1f)
                                        setClipActive(!snap)
                                    }
                                emit(region.scope as UiNodeScope, slot, Modifier)
                                Modifier.drawWithContent {
                                        if (slot.clipActive) {
                                            clipRect { drawContent() }
                                        } else {
                                            drawContent()
                                        }
                                    }
                                    .applyTo(slot, region.env)
                                expandSlot = slot
                                val slotScope =
                                    UiNodeScope(
                                        slot,
                                        region.env,
                                        anchor = null,
                                        region = null,
                                        depth = nodeScope.depth + 1,
                                        stampDirection = nodeScope.stampDirection,
                                    )
                                content(slotScope)
                            } else {
                                content(region.scope)
                            }
                        }
                    }
                }
                region.setInert(false)
                if (snap) {
                    expandSlot?.setClipActive(false)
                    progress.snapTo(1f)
                    applyProgress(1f)
                } else {
                    expandSlot?.setClipActive(true)
                    applyProgress(progress.peek())
                    progress.animateTo(1f, transition.spring) { finished ->
                        if (finished) {
                            expandSlot?.let { slot ->
                                slot.setClipActive(false)
                                if (slot.heightFraction != 1f) {
                                    slot.heightFraction = 1f
                                    slot.invalidateLayout()
                                }
                            }
                        }
                    }
                }
            } else if (dispose != null) {
                if (snap) {
                    progress.snapTo(0f)
                    unmount()
                } else {
                    region.setInert(true) // an exit ghost takes no input
                    expandSlot?.setClipActive(true)
                    progress.animateTo(0f, transition.spring) { finished -> if (finished) unmount() }
                }
            }
        }
    }

    renderEffect({ progress.value }) { p, _ -> applyProgress(p) }

    onCleanup {
        progress.snapTo(progress.target)
        unmount()
    }
}

private class ExpandVerticallyNode(kind: Int) : LNode(kind) {
    var heightFraction: Float = 1f
    var clipActive: Boolean = false
        private set

    fun setClipActive(active: Boolean) {
        if (clipActive == active) return
        clipActive = active
        invalidateDraw()
    }

    override fun measureContent(maxWidth: Int, maxHeight: Int) {
        super.measureContent(maxWidth, maxHeight)
        if (clipActive || heightFraction < 1f) {
            val fraction = heightFraction.coerceIn(0f, 1f)
            contentHeight = (contentHeight * fraction).roundToInt().coerceIn(0, maxHeight)
        }
    }
}
