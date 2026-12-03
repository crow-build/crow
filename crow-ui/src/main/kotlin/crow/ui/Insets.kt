package crow.ui

import crow.runtime.IntrinsicModifier
import crow.runtime.LayoutDirection
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.node.LNode
import kotlin.jvm.JvmInline

/**
 * Bitmask identifying kinds of system window insets (RFC §9 & §17). Combine types with [or];
 * querying a combined type returns the maximum inset across its constituent kinds on each edge.
 */
@JvmInline
public value class WindowInsetsType internal constructor(internal val mask: Int) {
    /** Returns a [WindowInsetsType] representing the union of this type and [other]. */
    public infix fun or(other: WindowInsetsType): WindowInsetsType =
        WindowInsetsType(mask or other.mask)

    /** Standard system inset categories and common unions. */
    public companion object {
        /** Top status bar insets. */
        public val StatusBars: WindowInsetsType = WindowInsetsType(1)

        /** Bottom or side system navigation bar insets. */
        public val NavigationBars: WindowInsetsType = WindowInsetsType(1 shl 1)

        /** On-screen software keyboard (IME) insets (reported separately on API 30+). */
        public val Ime: WindowInsetsType = WindowInsetsType(1 shl 2)

        /** Display cutout (notch / punch-hole) safe insets (API 28+). */
        public val DisplayCutout: WindowInsetsType = WindowInsetsType(1 shl 3)

        /** Edge zones reserved for system gesture navigation (API 30+). */
        public val SystemGestures: WindowInsetsType = WindowInsetsType(1 shl 4)

        /** Combined [StatusBars] and [NavigationBars] insets. */
        public val SystemBars: WindowInsetsType = StatusBars or NavigationBars

        /**
         * Everything content must not be drawn under: system bars, the keyboard, and the display
         * cutout.
         */
        public val SafeDrawing: WindowInsetsType = SystemBars or Ime or DisplayCutout

        internal const val KINDS = 5
    }
}

/**
 * Reactive snapshot of the host window's current insets in pixels (RFC §17).
 *
 * Reading [left], [top], [right], or [bottom] is tracked: any binding or render effect that reads
 * them (such as [Modifier.windowInsetsPadding]) updates in place on the UI thread when insets
 * change (keyboard animation, rotation, or system bar visibility). On API < 30, only combined
 * system-window insets and display cutouts (API 28+) are available, so [WindowInsetsType.Ime] is
 * not reported separately from [WindowInsetsType.NavigationBars].
 */
public class WindowInsetsState
internal constructor(
    private val densityProvider: () -> Float = { 1f },
    private val hostDirectionProvider: () -> Read<LayoutDirection> = { LtrDirectionRead },
) {
    /** Per kind: left, top, right, bottom. */
    internal val values: IntArray = IntArray(WindowInsetsType.KINDS * 4)
    private val version = externalSignal(0, lane = Lane.Immediate)
    private val imeAnimatingSignal = externalSignal(false, lane = Lane.Immediate)
    private val imeProgressSignal = externalSignal(0f, lane = Lane.Immediate)

    /** Left inset in pixels for [type]. Tracked (`Lane.Immediate`). */
    public fun left(type: WindowInsetsType): Int = side(type, 0)

    /** Top inset in pixels for [type]. Tracked (`Lane.Immediate`). */
    public fun top(type: WindowInsetsType): Int = side(type, 1)

    /** Right inset in pixels for [type]. Tracked (`Lane.Immediate`). */
    public fun right(type: WindowInsetsType): Int = side(type, 2)

    /** Bottom inset in pixels for [type]. Tracked (`Lane.Immediate`). */
    public fun bottom(type: WindowInsetsType): Int = side(type, 3)

    /**
     * Exposes [type] insets as a reactive [PaddingValues] in dp, converting pixels using the host's
     * display density and mapping physical left/right insets to logical [PaddingValues.start] and
     * [PaddingValues.end] for the active layout direction (honoring [WithLayoutDirection] islands
     * and live host direction flips).
     *
     * Use this for scrollable `contentPadding` (combining with extra spacing via [plus]) or any
     * consumer that reads [PaddingValues], instead of reading pixel insets and dividing by density
     * manually. Every side reads live through this [WindowInsetsState] in `Lane.Immediate`, so IME
     * animations, system bar changes, and layout-direction flips update in place without
     * remounting.
     */
    public fun asPaddingValues(type: WindowInsetsType): PaddingValues {
        val direction: Read<LayoutDirection> =
            when (LocalExplicitLayoutDirection.current) {
                LayoutDirection.Ltr -> LtrDirectionRead
                LayoutDirection.Rtl -> RtlDirectionRead
                null -> hostDirectionProvider()
            }
        return InsetsPaddingValues(this, type, densityProvider, direction)
    }

    /**
     * `true` while the software keyboard (IME) has a non-zero bottom inset. Tracked
     * (`Lane.Immediate`).
     */
    public val isImeVisible: Boolean
        get() = bottom(WindowInsetsType.Ime) > 0

    /**
     * `true` while an API 30+ `WindowInsetsAnimation` for the IME is actively running. Tracked
     * (`Lane.Immediate`).
     */
    public val isImeAnimating: Boolean
        get() = imeAnimatingSignal.value

    /**
     * Interpolated progress (`0f..1f`) of the active API 30+ IME animation, or `1f` when the IME is
     * settled visible and `0f` when settled hidden. Tracked (`Lane.Immediate`).
     */
    public val imeAnimationProgress: Float
        get() = imeProgressSignal.value

    private fun side(type: WindowInsetsType, side: Int): Int {
        version.value // tracked
        var max = 0
        for (kind in 0 until WindowInsetsType.KINDS) {
            if (type.mask and (1 shl kind) != 0) max = maxOf(max, values[kind * 4 + side])
        }
        return max
    }

    internal fun applyValues(next: IntArray) {
        if (next.contentEquals(values)) return
        next.copyInto(values)
        version.value = version.peek() + 1
        if (!imeAnimatingSignal.peek()) {
            val visible = values[2 * 4 + 3] > 0
            imeProgressSignal.value = if (visible) 1f else 0f
        }
    }

    internal fun updateImeAnimation(animating: Boolean, progress: Float) {
        if (imeAnimatingSignal.peek() != animating) imeAnimatingSignal.value = animating
        val clamped = progress.coerceIn(0f, 1f)
        if (imeProgressSignal.peek() != clamped) imeProgressSignal.value = clamped
    }
}

private class InsetsPaddingValues(
    private val insets: WindowInsetsState,
    private val type: WindowInsetsType,
    private val densityProvider: () -> Float,
    private val direction: Read<LayoutDirection>,
) : PaddingValues {
    private fun toDp(px: Int): Dp = Dp(px / densityProvider().coerceAtLeast(1e-3f))

    // Insets are physical; start/end are logical, so in RTL start reads the physical right inset.
    private fun horizontal(start: Boolean): Dp {
        val rtl = direction.value == LayoutDirection.Rtl
        return toDp(if (start != rtl) insets.left(type) else insets.right(type))
    }

    override val start: Dp
        get() = horizontal(start = true)

    override val top: Dp
        get() = toDp(insets.top(type))

    override val end: Dp
        get() = horizontal(start = false)

    override val bottom: Dp
        get() = toDp(insets.bottom(type))
}

/**
 * Returns the host window's reactive [WindowInsetsState] for reading live system-bar, cutout, and
 * 1:1 animated IME keyboard insets inside bindings, `Modifier.graphicsLayer`, or effects.
 */
@Ui public fun windowInsets(): WindowInsetsState = (currentUiScope() as UiNodeScope).env.insets

internal class InsetsPaddingModifier(outer: Modifier, private val type: WindowInsetsType) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) = applyInsetsPadding(node, env, type)
}

/**
 * Pads [node] by the window's [type] insets at this point of the modifier order, and follows them
 * as they change (a layout-phase update of this node only).
 *
 * Each inset is padded once down a branch: what the node's ancestors and its earlier modifiers
 * already pad by is left out, side by side (as Compose consumes insets). So
 * `safeDrawingPadding().imePadding()` counts the keyboard once, and an `imePadding()` under a
 * `navigationBarsPadding()` adds only how much taller the keyboard is than the navigation bar.
 */
@PublishedApi
internal fun applyInsetsPadding(node: LNode, env: UiEnv, type: WindowInsetsType) {
    // Ancestors apply their modifiers before their children exist, so this is complete at mount.
    var above = 0
    var n: LNode? = node
    while (n != null) {
        above = above or n.paddedInsets
        n = n.parent
    }
    node.paddedInsets = node.paddedInsets or type.mask
    val pad = node.addDynamicPadding()
    val insets = env.insets
    val padded = WindowInsetsType(above)
    fun sides(): Long =
        if (above == 0) {
            packSides(insets.left(type), insets.top(type), insets.right(type), insets.bottom(type))
        } else {
            packSides(
                (insets.left(type) - insets.left(padded)).coerceAtLeast(0),
                (insets.top(type) - insets.top(padded)).coerceAtLeast(0),
                (insets.right(type) - insets.right(padded)).coerceAtLeast(0),
                (insets.bottom(type) - insets.bottom(padded)).coerceAtLeast(0),
            )
        }
    // The current insets at mount, so the first layout is already right; then follow changes.
    val initial = untrack { sides() }
    pad.set(side(initial, 0), side(initial, 1), side(initial, 2), side(initial, 3))
    renderEffect({ sides() }) { packed, _ ->
        pad.set(side(packed, 0), side(packed, 1), side(packed, 2), side(packed, 3))
    }
}

// Four sides in one Long (16 bits each; insets are far below 65,536 px), so the effect compares one
// value.
private fun packSides(left: Int, top: Int, right: Int, bottom: Int): Long =
    (left.toLong() and 0xFFFF) or
        ((top.toLong() and 0xFFFF) shl 16) or
        ((right.toLong() and 0xFFFF) shl 32) or
        ((bottom.toLong() and 0xFFFF) shl 48)

private fun side(packed: Long, index: Int): Int = ((packed ushr (16 * index)) and 0xFFFF).toInt()

/**
 * Pads the node by the window's [type] insets at this point in the modifier chain (RFC §9 & §17).
 * Applies the current insets synchronously at mount and tracks subsequent changes in a layout-phase
 * binding scoped to the node's owner.
 */
@IntrinsicModifier("fuseWindowInsetsPadding")
public fun Modifier.windowInsetsPadding(type: WindowInsetsType): Modifier =
    InsetsPaddingModifier(this, type)

/**
 * Pads the node by [WindowInsetsType.SafeDrawing] so content stays clear of system bars, the
 * on-screen keyboard, and display cutouts. Updates in the layout phase as insets change.
 */
@IntrinsicModifier("fuseSafeDrawingPadding")
public fun Modifier.safeDrawingPadding(): Modifier =
    InsetsPaddingModifier(this, WindowInsetsType.SafeDrawing)

/**
 * Pads the node by [WindowInsetsType.SystemBars] (status and navigation bars). Updates in the
 * layout phase as insets change.
 */
@IntrinsicModifier("fuseSystemBarsPadding")
public fun Modifier.systemBarsPadding(): Modifier =
    InsetsPaddingModifier(this, WindowInsetsType.SystemBars)

/** Pads the node by [WindowInsetsType.StatusBars]. Updates in the layout phase as insets change. */
@IntrinsicModifier("fuseStatusBarsPadding")
public fun Modifier.statusBarsPadding(): Modifier =
    InsetsPaddingModifier(this, WindowInsetsType.StatusBars)

/**
 * Pads the node by [WindowInsetsType.NavigationBars]. Updates in the layout phase as insets change.
 */
@IntrinsicModifier("fuseNavigationBarsPadding")
public fun Modifier.navigationBarsPadding(): Modifier =
    InsetsPaddingModifier(this, WindowInsetsType.NavigationBars)

/**
 * Pads the node by [WindowInsetsType.Ime] (software keyboard). Updates in the layout phase as the
 * keyboard opens or closes (API 30+).
 */
@IntrinsicModifier("fuseImePadding")
public fun Modifier.imePadding(): Modifier = InsetsPaddingModifier(this, WindowInsetsType.Ime)

@PublishedApi
internal fun fuseWindowInsetsPadding(node: LNode, env: UiEnv, type: WindowInsetsType): Unit =
    applyInsetsPadding(node, env, type)

@PublishedApi
internal fun fuseSafeDrawingPadding(node: LNode, env: UiEnv): Unit =
    applyInsetsPadding(node, env, WindowInsetsType.SafeDrawing)

@PublishedApi
internal fun fuseSystemBarsPadding(node: LNode, env: UiEnv): Unit =
    applyInsetsPadding(node, env, WindowInsetsType.SystemBars)

@PublishedApi
internal fun fuseStatusBarsPadding(node: LNode, env: UiEnv): Unit =
    applyInsetsPadding(node, env, WindowInsetsType.StatusBars)

@PublishedApi
internal fun fuseNavigationBarsPadding(node: LNode, env: UiEnv): Unit =
    applyInsetsPadding(node, env, WindowInsetsType.NavigationBars)

@PublishedApi
internal fun fuseImePadding(node: LNode, env: UiEnv): Unit =
    applyInsetsPadding(node, env, WindowInsetsType.Ime)
