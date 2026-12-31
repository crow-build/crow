package crow.raven.ravens

import crow.agent.AgentIdentity
import crow.color.toOklch
import crow.color.withAlpha
import crow.motion.Spring
import crow.motion.animateFloat
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.onSettled
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.AutoStories
import crow.symbols.rounded.Bedtime
import crow.symbols.rounded.Code
import crow.symbols.rounded.Eco
import crow.symbols.rounded.Exercise
import crow.symbols.rounded.Explore
import crow.symbols.rounded.Favorite
import crow.symbols.rounded.Flight
import crow.symbols.rounded.Home
import crow.symbols.rounded.MusicNote
import crow.symbols.rounded.Newspaper
import crow.symbols.rounded.Owl
import crow.symbols.rounded.Palette
import crow.symbols.rounded.Pets
import crow.symbols.rounded.PhotoCamera
import crow.symbols.rounded.Raven
import crow.symbols.rounded.Savings
import crow.symbols.rounded.School
import crow.symbols.rounded.Science
import crow.symbols.rounded.ShoppingCart
import crow.symbols.rounded.Skillet
import crow.symbols.rounded.SportsSoccer
import crow.symbols.rounded.Star
import crow.symbols.rounded.Work
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Brush
import crow.ui.Icon
import crow.ui.LinearGradient
import crow.ui.Modifier
import crow.ui.RadialGradient
import crow.ui.Stroke
import crow.ui.Symbol
import crow.ui.SymbolStyle
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.dp
import crow.ui.drawBehind
import crow.ui.graphicsLayer
import crow.ui.size
import kotlin.time.Duration.Companion.milliseconds

/**
 * A face a raven can wear. Its files keep the [emoji], so they read well in any editor and another
 * app can show them; Raven draws the [symbol].
 */
internal class RavenFace(val emoji: String, val name: String, val symbol: Symbol)

/** The faces offered when making or editing a raven, the default first. */
internal val RAVEN_FACES: List<RavenFace> =
    listOf(
        RavenFace("🐦‍⬛", "Raven", Symbols.Rounded.Raven),
        RavenFace("🦉", "Owl", Symbols.Rounded.Owl),
        RavenFace("🐾", "Paw", Symbols.Rounded.Pets),
        RavenFace("🌿", "Leaf", Symbols.Rounded.Eco),
        RavenFace("⭐", "Star", Symbols.Rounded.Star),
        RavenFace("🌙", "Moon", Symbols.Rounded.Bedtime),
        RavenFace("🏠", "Home", Symbols.Rounded.Home),
        RavenFace("💼", "Work", Symbols.Rounded.Work),
        RavenFace("🛒", "Shopping", Symbols.Rounded.ShoppingCart),
        RavenFace("💰", "Savings", Symbols.Rounded.Savings),
        RavenFace("🎓", "School", Symbols.Rounded.School),
        RavenFace("📚", "Books", Symbols.Rounded.AutoStories),
        RavenFace("🍳", "Cooking", Symbols.Rounded.Skillet),
        RavenFace("💪", "Exercise", Symbols.Rounded.Exercise),
        RavenFace("❤️", "Heart", Symbols.Rounded.Favorite),
        RavenFace("⚽", "Sports", Symbols.Rounded.SportsSoccer),
        RavenFace("✈️", "Travel", Symbols.Rounded.Flight),
        RavenFace("🧭", "Compass", Symbols.Rounded.Explore),
        RavenFace("📷", "Camera", Symbols.Rounded.PhotoCamera),
        RavenFace("🎨", "Art", Symbols.Rounded.Palette),
        RavenFace("🎵", "Music", Symbols.Rounded.MusicNote),
        RavenFace("📰", "News", Symbols.Rounded.Newspaper),
        RavenFace("💻", "Code", Symbols.Rounded.Code),
        RavenFace("🧪", "Science", Symbols.Rounded.Science),
    )

private val SYMBOL_BY_EMOJI: Map<String, Symbol> = RAVEN_FACES.associate { it.emoji to it.symbol }

/** The colors a raven can have (ARGB), with the names TalkBack reads. The first is the default. */
internal val RAVEN_COLORS: List<Pair<Int, String>> =
    listOf(
        0xFF4F46E5.toInt() to "Indigo",
        0xFF0EA5E9.toInt() to "Sky",
        0xFF10B981.toInt() to "Emerald",
        0xFFF59E0B.toInt() to "Amber",
        0xFFEF4444.toInt() to "Red",
        0xFFEC4899.toInt() to "Pink",
        0xFF8B5CF6.toInt() to "Violet",
        0xFF64748B.toInt() to "Slate",
    )

/**
 * A raven's face, [sizeDp] across: its symbol in white on an orb of its color, lit from the top. An
 * emoji written into its file that Raven has no symbol for shows as it is.
 */
@Ui
internal fun RavenAvatar(
    identity: AgentIdentity,
    @Once sizeDp: Float = 44f,
    @Once modifier: Modifier = Modifier,
) {
    val symbol by { SYMBOL_BY_EMOJI[identity.avatar] }
    Box(modifier.size(sizeDp.dp).orb { identity.color }, contentAlignment = Alignment.Center) {
        if (symbol != null) {
            Icon(
                symbol = symbol ?: Symbols.Rounded.Raven,
                size = (sizeDp * 0.54f).dp,
                tint = 0xFFFFFFFF.toInt(),
                style = SymbolStyle.Filled,
                contentDescription = null,
            )
        } else {
            Text(identity.avatar, style = TextStyle(fontSizeSp = sizeDp * 0.46f))
        }
    }
}

/**
 * [RavenAvatar] as the center of a page: large, in a glow of its color that blooms as it appears and
 * then holds still. It never loops: a page left open would draw frames, and use the battery, for as
 * long as it's looked at.
 */
@Ui
internal fun RavenPortrait(
    identity: AgentIdentity,
    @Once sizeDp: Float = 96f,
    @Once modifier: Modifier = Modifier,
) {
    val shown = signal(false)
    onSettled { shown.value = true }
    val bloom = animateFloat(Spring(900.milliseconds, bounce = 0.25f)) { if (shown.value) 1f else 0f }
    Box(modifier.size(sizeDp.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(sizeDp.dp)
                .graphicsLayer {
                    val scale = 0.6f + 0.4f * bloom.value
                    scaleX = scale
                    scaleY = scale
                    alpha = bloom.value.coerceIn(0f, 1f)
                }
                .glow { identity.color }
        )
        RavenAvatar(identity = identity, sizeDp = sizeDp)
    }
}

/** A soft light of [tint] around the node, reaching almost as far out as the node is wide. */
private fun Modifier.glow(tint: () -> Int): Modifier = drawBehind {
    val color = tint()
    val radius = width * 1.15f
    drawCircle(
        brush =
            RadialGradient(
                colors =
                    listOf(
                        color.withAlpha(0.34f),
                        color.withAlpha(0.13f),
                        color.withAlpha(0.03f),
                        color.withAlpha(0f),
                    ),
                stops = listOf(0.36f, 0.6f, 0.82f, 1f),
                centerX = centerX,
                centerY = centerY,
                radius = radius,
            ),
        radius = radius,
    )
}

/**
 * An orb of [color]: lighter toward the top, deeper and slightly turned in hue below, with a thin
 * light along its upper edge.
 */
internal fun Modifier.orb(color: () -> Int): Modifier {
    return drawBehind {
        drawCircle(brush = orbFill(color()))
        val rim = 1.dp.toPx()
        drawCircle(
            brush =
                LinearGradient(
                    listOf(0x80FFFFFF.toInt(), 0x1AFFFFFF, 0x00FFFFFF),
                    listOf(0f, 0.5f, 1f),
                    endX = 0f,
                    endY = height,
                ),
            radius = (width - rim) / 2f,
            style = Stroke(rim),
        )
    }
}

private fun orbFill(color: Int): Brush {
    val base = color.toOklch()
    fun shade(lightness: Float, hue: Float): Int {
        val shifted = base.copy(l = (base.l + lightness).coerceIn(0f, 1f), h = base.h + hue)
        return shifted.withChroma(minOf(shifted.c, shifted.maxInGamutChroma())).toArgb()
    }
    return LinearGradient(listOf(shade(0.13f, -14f), color, shade(-0.12f, 12f)), listOf(0f, 0.5f, 1f))
}
