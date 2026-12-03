package crow.showcase.glass

import crow.lens.Lens
import crow.lens.LensGlass
import crow.runtime.Ui
import crow.showcase.chrome.FloatingPillShape
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Bolt
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.Star
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.Draggable2DState
import crow.ui.FontWeight
import crow.ui.GlassGroup
import crow.ui.GlassStyle
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Offset
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ShaderBrush
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.align
import crow.ui.clickable
import crow.ui.displayDensity
import crow.ui.dp
import crow.ui.draggable2D
import crow.ui.drawBehind
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.glass
import crow.ui.hapticFeedback
import crow.ui.navigationBarsPadding
import crow.ui.offset
import crow.ui.padding
import crow.ui.size
import crow.ui.statusBarsPadding

private const val AURORA_AGSL =
    """
uniform float2 resolution;
uniform float2 touch;
uniform float phase;
half4 main(float2 coord) {
    float2 uv = coord / max(resolution, float2(1.0));
    float2 p = uv - touch;
    float r = length(p);
    float w1 = 0.5 + 0.5 * sin(uv.x * 5.2 + phase + cos(uv.y * 4.1 - phase * 0.6));
    float w2 = 0.5 + 0.5 * cos(uv.y * 6.0 - phase * 0.8 + sin(uv.x * 3.8));
    float glow = exp(-r * 3.4);
    half3 c1 = half3(0.06, 0.12, 0.34);
    half3 c2 = half3(0.10, 0.72, 0.78);
    half3 c3 = half3(0.68, 0.22, 0.92);
    half3 c4 = half3(1.00, 0.38, 0.62);
    half3 col = mix(c1, c2, w1 * 0.85);
    col = mix(col, c3, w2 * 0.75);
    col += c4 * glow * 0.85;
    // Crisp subtle grid lines so Liquid Glass refraction & magnification pop dramatically!
    float gx = smoothstep(0.95, 1.0, abs(sin(uv.x * 38.0)));
    float gy = smoothstep(0.95, 1.0, abs(sin(uv.y * 74.0)));
    col += half3(0.22) * max(gx, gy);
    return half4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val PLASMA_AGSL =
    """
uniform float2 resolution;
uniform float2 touch;
uniform float phase;
half4 main(float2 coord) {
    float2 uv = coord / max(resolution, float2(1.0));
    float v = sin(uv.x * 9.0 + phase)
            + sin(uv.y * 9.0 - phase * 0.7)
            + sin((uv.x + uv.y) * 7.0 + phase * 0.5)
            + sin(length(uv - touch) * 14.0 - phase * 1.4);
    half3 col = half3(
        0.52 + 0.45 * sin(v * 1.2 + 0.0),
        0.38 + 0.42 * sin(v * 1.2 + 2.1),
        0.65 + 0.34 * sin(v * 1.2 + 4.2)
    );
    return half4(clamp(col, 0.0, 1.0), 1.0);
}
"""

private const val RIPPLES_AGSL =
    """
uniform float2 resolution;
uniform float2 touch;
uniform float phase;
half4 main(float2 coord) {
    float2 uv = coord / max(resolution, float2(1.0));
    float d = length((uv - touch) * float2(1.0, resolution.y / max(resolution.x, 1.0)));
    float rings = 0.5 + 0.5 * cos(d * 42.0 - phase * 2.5);
    float fade = exp(-d * 1.8);
    half3 bg = mix(half3(0.05, 0.08, 0.18), half3(0.14, 0.25, 0.55), uv.y);
    half3 wave = mix(half3(0.10, 0.85, 0.95), half3(0.98, 0.42, 0.74), rings);
    half3 col = bg + wave * rings * fade * 0.95;
    return half4(clamp(col, 0.0, 1.0), 1.0);
}
"""

/**
 * Full-bleed interactive **Liquid Glass & AGSL Shader Studio**.
 *
 * - 1-finger drag on the shader canvas warps the live GPU AGSL shader (`Aurora` / `Plasma` /
 *   `Ripples`).
 * - 1-finger drag on either Liquid Glass orb moves it smoothly in 2D while staying swollen under
 *   your finger; bringing the orbs close melts them into one metaball shape inside [GlassGroup].
 * - Tapping `Clear` / `Regular` / `Frosted` / `Lens` updates the [GlassGroup] style LIVE in place.
 */
@Ui
internal fun GlassShaderStudio() {
    val haptics = hapticFeedback()
    val shaderIdx = signal(0) // 0=Aurora, 1=Plasma, 2=Ripples
    val glassIdx = signal(3) // 0=Clear, 1=Regular, 2=Frosted, 3=Lens
    val phase = signal(1.3f)
    val touchX = signal(0.52f)
    val touchY = signal(0.42f)

    val density = displayDensity()
    val initAX = -64f * density
    val initAY = -58f * density
    val initBX = 64f * density
    val initBY = 58f * density

    // 1-finger draggable offsets (px) for the two Liquid Glass orbs inside GlassGroup
    val orbAX = signal(initAX)
    val orbAY = signal(initAY)
    val orbBX = signal(initBX)
    val orbBY = signal(initBY)

    val canvasDrag = Draggable2DState { delta ->
        phase.value = phase.peek() + delta.x * 0.012f
        touchX.value = (touchX.peek() + delta.x * 0.0012f).coerceIn(0.05f, 0.95f)
        touchY.value = (touchY.peek() + delta.y * 0.0008f).coerceIn(0.05f, 0.95f)
    }
    val orbADrag = Draggable2DState { delta ->
        orbAX.value = (orbAX.peek() + delta.x).coerceIn(-160f * density, 160f * density)
        orbAY.value = (orbAY.peek() + delta.y).coerceIn(-240f * density, 240f * density)
    }
    val orbBDrag = Draggable2DState { delta ->
        orbBX.value = (orbBX.peek() + delta.x).coerceIn(-160f * density, 160f * density)
        orbBY.value = (orbBY.peek() + delta.y).coerceIn(-240f * density, 240f * density)
    }

    val auroraBrush =
        ShaderBrush(
            agsl = AURORA_AGSL,
            fallback =
                Brush.linearGradient(
                    listOf(0xFF0F172A.toInt(), 0xFF0891B2.toInt(), 0xFF9333EA.toInt())
                ),
        ) {
            float2("resolution", width, height)
            float2("touch", touchX.value, touchY.value)
            float("phase", phase.value)
        }
    val plasmaBrush =
        ShaderBrush(
            agsl = PLASMA_AGSL,
            fallback =
                Brush.linearGradient(
                    listOf(0xFF7C3AED.toInt(), 0xFFEC4899.toInt(), 0xFFF59E0B.toInt())
                ),
        ) {
            float2("resolution", width, height)
            float2("touch", touchX.value, touchY.value)
            float("phase", phase.value)
        }
    val ripplesBrush =
        ShaderBrush(
            agsl = RIPPLES_AGSL,
            fallback =
                Brush.linearGradient(
                    listOf(0xFF0C4A6E.toInt(), 0xFF06B6D4.toInt(), 0xFFEC4899.toInt())
                ),
        ) {
            float2("resolution", width, height)
            float2("touch", touchX.value, touchY.value)
            float("phase", phase.value)
        }

    val activeGlass by {
        when (glassIdx.value) {
            0 -> GlassStyle.Clear.copy(interactive = true)
            1 -> GlassStyle.Regular.copy(interactive = true)
            2 -> GlassStyle.Frosted.copy(interactive = true)
            else -> LensGlass.Lens
        }
    }

    val shaderNames = listOf("Aurora", "Plasma", "Ripples")
    val glassNames = listOf("Clear", "Regular", "Frosted", "Lens")

    Box(Modifier.fillMaxSize()) {
        // 1. Full-bleed 1-finger touch-reactive GPU AGSL Shader canvas
        Box(
            Modifier.fillMaxSize()
                .draggable2D(canvasDrag, startDragImmediately = false)
                .drawBehind {
                    val brush =
                        when (shaderIdx.value) {
                            0 -> auroraBrush
                            1 -> plasmaBrush
                            else -> ripplesBrush
                        }
                    drawRect(brush)
                }
        )

        // 2. Reactive GlassGroup — switches Clear/Regular/Frosted/Lens LIVE in place!
        GlassGroup(
            style = { activeGlass },
            modifier = Modifier.fillMaxSize(),
            spacing = 32.dp,
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                // Orb A (1-finger free 2D drag!)
                Box(
                    Modifier.offset { Offset(orbAX.value, orbAY.value) }
                        .size(124.dp)
                        .glass(shape = CircleShape)
                        .draggable2D(orbADrag, startDragImmediately = false)
                        .clickable {
                            haptics.perform(HapticType.Light)
                            phase.value = phase.peek() + 0.8f
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(Symbols.Rounded.Bolt, size = 28.dp, tint = 0xFFFFFFFF.toInt())
                        Text(
                            "1-Finger Drag",
                            style = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }

                // Orb B (1-finger free 2D drag!)
                Box(
                    Modifier.offset { Offset(orbBX.value, orbBY.value) }
                        .size(138.dp, 88.dp)
                        .glass(shape = RoundedCornerShape(999.dp))
                        .draggable2D(orbBDrag, startDragImmediately = false)
                        .clickable {
                            haptics.perform(HapticType.Light)
                            phase.value = phase.peek() - 0.8f
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(Symbols.Rounded.Star, size = 24.dp, tint = 0xFFFFFFFF.toInt())
                        Text(
                            "Drag to Merge",
                            style = TextStyle(fontSizeSp = 11f, fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }
            }
        }

        // 3. Top floating reactive Glass shader selector (each pill recolors live with accent!)
        Column(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 12.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((i, name) in shaderNames.withIndex()) {
                    val active by { shaderIdx.value == i }
                    val shape = FloatingPillShape
                    Box(
                        Modifier.glass(
                                style = {
                                    if (active) LensGlass.prominent(Lens.colors.accent)
                                    else LensGlass.Control
                                },
                                shape = shape,
                            )
                            .clickable {
                                haptics.perform(HapticType.Selection)
                                shaderIdx.value = i
                            }
                            .padding(horizontal = 16.dp, vertical = 9.dp)
                    ) {
                        Text(
                            name,
                            style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }

                Box(
                    Modifier.size(38.dp)
                        .glass(style = { LensGlass.Control }, shape = CircleShape)
                        .clickable {
                            haptics.perform(HapticType.Selection)
                            orbAX.value = initAX
                            orbAY.value = initAY
                            orbBX.value = initBX
                            orbBY.value = initBY
                            phase.value = 1.3f
                            touchX.value = 0.52f
                            touchY.value = 0.42f
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Symbols.Rounded.Refresh,
                        size = 18.dp,
                        tint = 0xFFFFFFFF.toInt(),
                        contentDescription = "Reset orbs",
                    )
                }
            }

            Text(
                "1-finger drag orbs together to merge · Drag background to warp AGSL",
                style = TextStyle(fontSizeSp = 12f, fontWeight = FontWeight.Medium),
                color = 0xE6FFFFFF.toInt(),
            )
        }

        // 4. Bottom floating reactive Glass material switcher (above TabBar)
        Box(
            Modifier.align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 86.dp, start = 16.dp, end = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((i, label) in glassNames.withIndex()) {
                    val active by { glassIdx.value == i }
                    val shape = FloatingPillShape
                    Box(
                        Modifier.glass(
                                style = {
                                    if (active) LensGlass.prominent(Lens.colors.accent)
                                    else LensGlass.Control
                                },
                                shape = shape,
                            )
                            .clickable {
                                haptics.perform(HapticType.Selection)
                                glassIdx.value = i
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text(
                            label,
                            style = TextStyle(fontSizeSp = 13f, fontWeight = FontWeight.SemiBold),
                            color = 0xFFFFFFFF.toInt(),
                        )
                    }
                }
            }
        }
    }
}
