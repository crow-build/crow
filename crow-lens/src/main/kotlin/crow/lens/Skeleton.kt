package crow.lens

import crow.runtime.Once
import crow.runtime.Ui
import crow.ui.Box
import crow.ui.ContinuousCornerShape
import crow.ui.Modifier
import crow.ui.Shape
import crow.ui.Unspecified
import crow.ui.background
import crow.ui.clip
import crow.ui.graphicsLayer
import crow.ui.loopingPhase
import crow.ui.node.LNode
import crow.ui.semantics
import kotlin.math.PI
import kotlin.math.cos
import kotlin.time.Duration.Companion.milliseconds

private val SkeletonPulsePeriod = 1200.milliseconds
// Phase where 0.45 + 0.50 * (0.5 - 0.5 * cos(2 * PI * phase)) == 0.65 (steady reduced-motion
// alpha).
private const val SKELETON_REDUCED_PHASE: Float = 0.2179529f

/**
 * Hardware-layer pulsing loading placeholder (`shadcn` Skeleton).
 *
 * Animates opacity strictly inside [Modifier.graphicsLayer] via core's [loopingPhase], triggering
 * zero re-measures and zero draw re-recordings per frame. Automatically holds a steady neutral tint
 * when reduced motion is active, pauses while its owner is inactive, and stops cleanly on unmount.
 */
@Ui
public fun Skeleton(
    @Once modifier: Modifier = Modifier,
    @Once shape: Shape = ContinuousCornerShape(LensRadius.sm),
    color: Int = Unspecified,
) {
    val phase =
        loopingPhase(period = SkeletonPulsePeriod, reducedMotionPhase = SKELETON_REDUCED_PHASE)

    Box(
        modifier
            .semantics { role = LNode.ROLE_NONE }
            .graphicsLayer {
                // Smooth cosine pulse between 0.45 and 0.95 entirely on the RenderNode layer.
                val wave = 0.5f - 0.5f * cos(phase.value * 2.0 * PI).toFloat()
                alpha = 0.45f + 0.50f * wave
            }
            .clip(shape)
            .background(if (color == Unspecified) Lens.colors.secondaryFill else color, shape)
    )
}
