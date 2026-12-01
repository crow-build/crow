package crow.ui

import crow.motion.Animatable
import crow.motion.Spring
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

/**
 * Layer-phase enter/exit motion specification for [AnimatedVisibility] (RFC §12).
 *
 * Content fades (when `fade` is `true`), scales from `scaleFrom`, and rises from `slideUpDp` below
 * its layout position on `spring`. Exiting content plays the same motion in reverse. Because all
 * animated properties are layer-phase `RenderNode` transforms, nothing re-measures or re-records.
 *
 * @param fade Whether opacity animates between `0f` and `1f`.
 * @param scaleFrom Starting uniform scale factor when hidden (`1f` disables scaling).
 * @param slideUpDp Starting vertical offset in dp below the resting layout position.
 * @param spring Spring physics driving both enter and exit motion.
 */
public class VisibilityTransition(
    public val fade: Boolean = true,
    public val scaleFrom: Float = 1f,
    public val slideUpDp: Float = 0f,
    public val spring: Spring = Spring.Default,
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
    }
}

/**
 * Mounts and displays [content] while [visible] is `true`, animating layer properties on enter and
 * exit (RFC §7.3 & §12).
 *
 * When [visible] turns `false`, the subtree becomes an inert *ghost* (still mounted and drawn,
 * taking no input) until the exit spring settles, at which point its owner and nodes are disposed.
 * If [visible] turns `true` again mid-exit, the same subtree and state animate back from its
 * current position and velocity. Content that is already visible on the first frame snaps in
 * without animating.
 *
 * Content keeps its layout bounds until disposed (size is not animated; use [AnimatedContent] for
 * animated size transitions). [visible] is live and tracked; [transition] is `@Once`. Must be
 * called on the UI thread inside a `@Ui` scope.
 *
 * ```kotlin
 * AnimatedVisibility(showDetails, VisibilityTransition.Rise) { Details() }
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
    val region = scope.openRegion() as NodeRegion
    val progress = Animatable(0f, threshold = 0.002f)
    var dispose: (() -> Unit)? = null
    val nodes = ArrayList<LNode>()
    val slidePx = region.env.px(transition.slideUpDp).toFloat()

    fun unmount() {
        dispose?.invoke()
        dispose = null
        region.clear()
    }

    renderEffect({ visible() }) { show, previous ->
        untrack {
            val first = previous == null
            if (show) {
                if (dispose == null) {
                    runWithOwner(parent) {
                        root { d ->
                            dispose = d
                            content(region.scope)
                        }
                    }
                }
                region.setInert(false)
                if (first) progress.snapTo(1f) else progress.animateTo(1f, transition.spring)
            } else if (dispose != null) {
                region.setInert(true) // an exit ghost takes no input
                progress.animateTo(0f, transition.spring) { finished -> if (finished) unmount() }
            }
        }
    }

    renderEffect({ progress.value }) { p, _ ->
        nodes.clear()
        region.collectNodes(nodes)
        val scale = transition.scaleFrom + (1f - transition.scaleFrom) * p
        for (node in nodes) {
            node.setLayerProperties(
                alpha = if (transition.fade) p else 1f,
                translationY = (1f - p) * slidePx,
                scaleX = scale,
                scaleY = scale,
            )
        }
    }

    onCleanup {
        progress.snapTo(progress.target)
        unmount()
    }
}
