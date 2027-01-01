package crow.lens

import crow.motion.Animatable
import crow.motion.Spring
import crow.motion.animateFloat
import crow.motion.bindToOwner
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.ui.Alignment
import crow.ui.Box
import crow.ui.Modifier
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.glass
import crow.ui.graphicsLayer
import crow.ui.shadow
import crow.ui.size
import kotlin.math.abs
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

/**
 * How a drop of glass gives as it moves: longer and flatter with speed, and as it stops it runs up
 * on itself, narrower and taller, before it's round again.
 *
 * [moving] is read each frame of the movement and says how fast it is, in px per second.
 */
internal class Stretch(density: Float, moving: () -> Float) {
    /** 1 at full speed, 0 at rest, below 0 while it runs up on itself. */
    private val amount by
        animateFloat(Recoil, threshold = 0.004f) {
            min(1f, abs(moving()) / (FullSpeed * density))
        }

    val x: Float
        get() = 1f + amount * if (amount > 0f) 0.09f else 0.4f

    val y: Float
        get() = 1f - amount * if (amount > 0f) 0.11f else 0.38f

    private companion object {
        /** dp per second. */
        const val FullSpeed = 1100f
        val Recoil = Spring(280.milliseconds, bounce = 0.62f)
    }
}

/**
 * The thumb of a [Switch] or a [Slider]: a white pill that turns into a clear lens, larger than its
 * track, while it's [held], and back as it lands. [at] is where its center is, in px.
 *
 * The sizes, and what [Stretch] does to them, are those of iOS 27's controls, measured.
 */
internal class LiquidThumb(density: Float, held: () -> Boolean, at: () -> Float) {
    /**
     * Follows the thumb closely, to know its speed whatever moves it: a finger, a spring, the app.
     */
    private val trail = Animatable(Float.NaN, threshold = 0.1f).bindToOwner()

    private val stretch =
        Stretch(density) {
            trail.value // each frame it moves
            trail.velocity
        }

    /** 0 for the solid pill, 1 for the lens lifted off its track. */
    val lift by
        animateFloat(GlidingLens.LiftSpring, threshold = 0.002f) {
            if (held() && GlidingLens.SeesThrough) 1f else 0f
        }

    val isUp: Boolean by derived { lift > 0.004f }

    /** How much larger it's drawn than the resting pill. */
    val scaleX: Float
        get() = (1f + (LiftedWidth / Width - 1f) * lift) * stretch.x

    val scaleY: Float
        get() = (1f + (LiftedHeight / Height - 1f) * lift) * stretch.y

    init {
        renderEffect(at) { to, _ ->
            when {
                to.isNaN() -> Unit
                trail.peek().isNaN() -> trail.snapTo(to)
                else -> trail.animateTo(to, Follow)
            }
        }
    }

    companion object {
        const val Width = 37f
        const val Height = 24f
        private const val LiftedWidth = 58.6f
        private const val LiftedHeight = 38f
        private val Follow = Spring(70.milliseconds)
    }
}

/** What [thumb] looks like, in a box the size of the resting pill. */
@Ui
internal fun LiquidThumbLook(@Once thumb: LiquidThumb, @Once modifier: Modifier = Modifier) {
    Box(
        modifier.size(LiquidThumb.Width.dp, LiquidThumb.Height.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (thumb.isUp) {
            Box(
                Modifier.fillMaxSize()
                    .glass(
                        { clearLens(thumb.lift, lip = 9f, dispersion = 0.02f) },
                        LensShape.Capsule,
                        morph = {
                            scaleX = thumb.scaleX
                            scaleY = thumb.scaleY
                        },
                    )
            )
        }
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer {
                    alpha = (1f - thumb.lift).coerceIn(0f, 1f)
                    scaleX = thumb.scaleX
                    scaleY = thumb.scaleY
                }
                .shadow(3.dp, LensShape.Capsule)
                .background(0xFFFFFFFF.toInt(), LensShape.Capsule)
        )
    }
}
