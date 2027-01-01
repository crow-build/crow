package crow.ui

import crow.motion.Spring
import crow.ui.node.LNode
import crow.ui.node.TextChange
import crow.ui.node.TextNode
import kotlin.time.Duration.Companion.milliseconds

/** Which way glyphs travel when a text animated by [Modifier.animateText] changes. */
public enum class TextRoll {
    /** Up when the number in the text grows, down when it shrinks; up for a text without one. */
    Auto,

    /** New glyphs rise into place. */
    Up,

    /** New glyphs drop into place, for a countdown that shouldn't turn around when it restarts. */
    Down,

    /** Nothing travels: glyphs change in place through a blur. */
    None,
}

/** The default motion of [Modifier.animateText]: quick, with a touch of overshoot. */
public val TextChangeSpring: Spring = Spring(420.milliseconds, bounce = 0.12f)

/**
 * Animates a [Text] when what it says changes: glyphs both texts have slide to their new places,
 * and the others roll out and in, blurred and fading, one after another.
 *
 * ```kotlin
 * Text("$${cart.total}", modifier = Modifier.animateText())
 * ```
 *
 * Made for numbers: digits are matched by place value whatever the grouping, so going from 999 to
 * 1,000 rolls three digits and brings in a fourth. Times, prices, counters and short labels work
 * the same way. A new change continues from where the last one is, at its speed, and a value that
 * changes every frame (a slider's) stays readable: glyphs swap in place instead of starting over.
 *
 * It applies to one line of plain text up to 64 characters that reads left to right (digits do in
 * every language), on Android 10 and up; anything else changes at once, as it does with animations
 * turned off. To change
 * a paragraph, or one piece of UI for another, use [AnimatedContent].
 *
 * The text's width follows on the same [spring], so what is next to it moves along. Screen readers
 * get the new text immediately.
 */
public fun Modifier.animateText(
    spring: Spring = TextChangeSpring,
    roll: TextRoll = TextRoll.Auto,
): Modifier = AnimateTextModifier(this, spring, roll)

private class AnimateTextModifier(
    outer: Modifier,
    private val spring: Spring,
    private val roll: TextRoll,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        (node as? TextNode)?.let { it.textChange = TextChange(it, spring, roll) }
    }
}
