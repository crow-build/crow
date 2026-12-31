package crow.ui

import crow.signals.renderEffect
import crow.signals.untrack
import crow.ui.node.LNode
import crow.ui.node.addMeasureHook
import crow.ui.node.addRelativeDynamicPadding

/**
 * Four-sided padding in dp that may be backed by reactive signals (for example, the content padding
 * produced by [ScaffoldBase] or consumed by a lazy list's `contentPadding`; RFC §8.2 & §9).
 *
 * Reading a side inside a reactive scope (such as [Modifier.padding] or a lazy layout) subscribes
 * to updates so changes re-run layout only on the affected node.
 *
 * [start] and [end] map to left and right edges (Crow UI lays out left-to-right by default).
 */
public interface PaddingValues {
    /** Padding on the start (left) edge. */
    public val start: Dp

    /** Padding on the top edge. */
    public val top: Dp

    /** Padding on the end (right) edge. */
    public val end: Dp

    /** Padding on the bottom edge. */
    public val bottom: Dp
}

private class FixedPadding(
    override val start: Dp,
    override val top: Dp,
    override val end: Dp,
    override val bottom: Dp,
) : PaddingValues {
    override fun toString(): String =
        "PaddingValues(start=${start.value}, top=${top.value}, end=${end.value}, bottom=${bottom.value})"
}

/** The same padding on every side. */
public fun PaddingValues(all: Dp = 0.dp): PaddingValues = FixedPadding(all, all, all, all)

/** [horizontal] on the start and end sides, [vertical] on the top and bottom. */
public fun PaddingValues(horizontal: Dp = 0.dp, vertical: Dp = 0.dp): PaddingValues =
    FixedPadding(horizontal, vertical, horizontal, vertical)

/** Each side on its own. */
public fun PaddingValues(
    start: Dp = 0.dp,
    top: Dp = 0.dp,
    end: Dp = 0.dp,
    bottom: Dp = 0.dp,
): PaddingValues = FixedPadding(start, top, end, bottom)

/** Both paddings added side by side; reads of the sum read both (so it stays live). */
public operator fun PaddingValues.plus(other: PaddingValues): PaddingValues {
    val a = this
    return object : PaddingValues {
        override val start: Dp
            get() = Dp(a.start.value + other.start.value)

        override val top: Dp
            get() = Dp(a.top.value + other.top.value)

        override val end: Dp
            get() = Dp(a.end.value + other.end.value)

        override val bottom: Dp
            get() = Dp(a.bottom.value + other.bottom.value)
    }
}

/**
 * Side padding that leaves a centered column of at most [maxWidth] in the window; none while the
 * window is narrower than that. It follows the window live (rotation, folding, split screen).
 *
 * On a tablet, lines and rows as wide as the screen are hard to read. Give this to a list as its
 * `contentPadding` instead of narrowing the list, so it still scrolls from anywhere on the screen:
 * ```kotlin
 * val window = windowSize()
 * LazyColumn(contentPadding = window.centeredPadding(720.dp) + PaddingValues(vertical = 24.dp)) { … }
 * ```
 * It measures the window, so use it for content that spans it, not inside a pane or a sheet.
 */
public fun WindowSize.centeredPadding(maxWidth: Dp): PaddingValues {
    val window = this
    return object : PaddingValues {
        private val side: Dp
            get() = Dp(((window.width.value - maxWidth.value) / 2f).coerceAtLeast(0f))

        override val start: Dp
            get() = side

        override val top: Dp
            get() = 0.dp

        override val end: Dp
            get() = side

        override val bottom: Dp
            get() = 0.dp
    }
}

internal class PaddingValuesModifier(outer: Modifier, private val values: PaddingValues) :
    Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val pad = node.addRelativeDynamicPadding()
        // Right at mount, so the first layout is already right; then follow changes. Also pulled
        // at each measure: values computed earlier in the same layout pass (a scaffold's bars)
        // apply in that pass, not a frame later.
        val pull = {
            untrack {
                pad.set(
                    env.px(values.start.value),
                    env.px(values.top.value),
                    env.px(values.end.value),
                    env.px(values.bottom.value),
                )
            }
        }
        pull()
        node.addMeasureHook(pull)
        renderEffect({
            packPadding(
                env.px(values.start.value),
                env.px(values.top.value),
                env.px(values.end.value),
                env.px(values.bottom.value),
            )
        }) { packed, _ ->
            pad.set(
                paddingSide(packed, 0),
                paddingSide(packed, 1),
                paddingSide(packed, 2),
                paddingSide(packed, 3),
            )
        }
    }
}

/**
 * Pads the node by [values] at this point in the modifier chain, tracking reactive updates in the
 * layout phase of this node only (RFC §8.2). Values updated earlier in the same layout pass (such
 * as [ScaffoldBase] bar heights) are also pulled at measure time so they take effect on the same
 * frame.
 *
 * ```kotlin
 * Column(Modifier.padding(scaffoldPadding)) { … }
 * ```
 */
public fun Modifier.padding(values: PaddingValues): Modifier = PaddingValuesModifier(this, values)

internal fun packPadding(left: Int, top: Int, right: Int, bottom: Int): Long =
    (left.coerceIn(0, 0xFFFF).toLong()) or
        (top.coerceIn(0, 0xFFFF).toLong() shl 16) or
        (right.coerceIn(0, 0xFFFF).toLong() shl 32) or
        (bottom.coerceIn(0, 0xFFFF).toLong() shl 48)

internal fun paddingSide(packed: Long, index: Int): Int =
    ((packed ushr (16 * index)) and 0xFFFF).toInt()
