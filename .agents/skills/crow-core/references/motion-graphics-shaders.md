# Crow Motion, Custom Drawing & AGSL Shaders Reference

Packages: `crow.motion` (`:crow-motion`, platform-free), `crow.ui` (`:crow-ui`).

## Analytic Springs & `Animatable` (`crow.motion`)

```kotlin
val spring = Spring(duration = 350.milliseconds, bounce = 0.2f) // duration > 0, bounce in (-1f, 1f)
// Presets: Spring.Snappy (250ms, 0), Spring.Default (300ms, 0), Spring.Calm (400ms, 0),
//          Spring.Bouncy (400ms, 0.25f), Spring.Gentle (500ms, 0)
```
- **`animateFloat` (preferred in `@Ui`):** Owner-scoped, auto-snaps on cleanup, never animates on frame 0, retargets with preserved velocity:
  ```kotlin
  val progress = animateFloat(spring = Spring.Bouncy) { if (expanded) 1f else 0f }
  Box(Modifier.graphicsLayer { scale = 0.92f + 0.08f * progress.value; alpha = progress.value }) { ... }
  ```
- **`Animatable(initial, threshold = 0.001f)`:** Imperative `Read<Float>` on `Lane.Immediate` (`externalSignal` — never held by transitions, never staged in `action`).
  - Methods: `animateTo(target, spring = Spring.Default, onEnd = { finished -> })`, `snapTo(value, velocity = 0f)`.
  - Properties: `value` (tracked), `peek()`, `isRunning` (tracked), `target`, `velocity`.
  - **Gotcha:** Not auto-bound to an `Owner` — register `onCleanup { anim.snapTo(anim.target) }` if created inside a component.
- **`Motion` global clock:** `Motion.timeScale` (`<= 0f` snaps springs immediately; respects Android animator duration scale & reduced motion).

## Presence & Content Transitions (`crow.ui`)

### `AnimatedVisibility` (with exit ghosts)
```kotlin
AnimatedVisibility(
    visible = showBanner, // live prop
    transition = VisibilityTransition.Rise, // Fade | Pop | Rise | VisibilityTransition(fade, scaleFrom, slideUpDp, spring)
) {
    Banner() // stays drawn (inert) while exiting; re-showing mid-exit reverses smoothly with velocity & state intact
}
```

### `AnimatedContent` & `Crossfade`
```kotlin
AnimatedContent(
    targetState = activeStep,
    transitionSpec = {
        (fadeIn() + slideInHorizontally { it / 4 }) togetherWith
            (fadeOut() + slideOutHorizontally { -it / 4 }) using
            SizeTransform(clip = true)
    },
    contentKey = { it.id },
) { step -> // @Once per key
    StepView(step)
}

Crossfade(targetState = mode, spring = Spring.Snappy) { currentMode -> ... }
```
- Enter/exit builders: `fadeIn`/`fadeOut`, `scaleIn`/`scaleOut`, `slideIn`/`slideOut`, `slideInHorizontally`/`slideOutHorizontally`, `slideInVertically`/`slideOutVertically`, `expandIn`/`expandHorizontally`/`expandVertically`, `shrinkOut`/`shrinkHorizontally`/`shrinkVertically`. Combine with `+`, pair with `togetherWith`, attach size spring with `using SizeTransform(...)`.

## Custom Drawing (`crow.ui`)

All draw lambdas run inside a reactive `reaction()` — reading a signal or `Animatable` re-records **only that single node's drawing**, with zero relayout and zero recomposition.

```kotlin
import crow.ui.Fill
import crow.ui.Stroke
import crow.ui.StrokeCap

// Dedicated canvas (must be sized):
Canvas(Modifier.size(64.dp)) {
    drawCircle(color = ringColor, radius = width / 2f - 4.dp.toPx(), style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
    drawArc(color = activeColor, startAngle = -90f, sweepAngle = 360f * progress.value, useCenter = false, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
}

// Layered behind or wrapping node content:
Box(Modifier.drawBehind { drawRoundRect(brush = grad, cornerRadius = 12.dp.toPx()) }) { ... }
Box(Modifier.drawWithContent {
    drawContent() // draws node text/image/children (excludes background/border)
    drawRect(color = scrim)
}) { ... }
```
- `DrawScope` members: `canvas`, `width`, `height`, `density`, `centerX`, `centerY`, `Dp.toPx()`, `drawRect`, `strokeRect`, `drawRoundRect`, `drawCircle`, `drawOval`, `drawLine`, `drawArc`, `drawPath` (all overloaded for ARGB `Int` and `Brush`), `translate`, `rotate`, `scale`, `clipRect`.
- `DrawStyle` (`crow.ui`): top-level `crow.ui.Fill` and `crow.ui.Stroke(width, cap = StrokeCap.Butt|Round|Square, join = StrokeJoin.Miter|Round|Bevel)` (top-level types, not nested under `DrawStyle`).
- At most one `drawWithContent` per node.

## Brushes & AGSL `ShaderBrush` (`crow.ui`)

```kotlin
// Built-in gradients:
val grad = Brush.verticalGradient(listOf(0xFF1A103D.toInt(), 0xFF0A0A12.toInt()))
// Also: Brush.solid(color), Brush.linearGradient(...), Brush.horizontalGradient(...), Brush.radialGradient(...)

// AGSL shader with required fallback (API 33+ hardware; fallback on API <33 or software/headless):
private val AuroraAgsl = """
    uniform float2 uResolution;
    uniform float uTime;
    uniform half4 uTint;
    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(uResolution, float2(1.0));
        float wave = 0.5 + 0.5 * sin(uv.x * 6.0 + uTime);
        return half4(uTint.rgb * wave, 1.0);
    }
""".trimIndent()

// Allocate ONCE outside draw blocks; reactive uniform reads happen inside the lambda:
val auroraBrush = ShaderBrush(
    agsl = AuroraAgsl,
    fallback = Brush.linearGradient(listOf(0xFF3A1C71.toInt(), 0xFFD76D77.toInt())),
) {
    float2("uResolution", width, height)
    color("uTint", accentColor.value) // tracked!
}

Box(Modifier.fillMaxWidth().height(180.dp).background(auroraBrush, RoundedCornerShape(20.dp))) { ... }
```
- **`uTime` auto-clock:** Declaring `uniform float uTime` or `uniform half uTime` in AGSL automatically feeds elapsed seconds from `Motion.clock` and **pauses automatically** while the node's owner is dormant or off-screen.
- **`ShaderUniforms` methods:** `width`, `height`, `float(name, v)`, `float2(name, x, y)`, `color(name, argb)`.
- **Headless testing note:** In Robolectric tests with active `uTime` shaders, `HeadlessApp.settle()` will time out because the shader requests every frame — use `app.frames(n)` instead (or gate `uTime` / set `Motion.timeScale = 0f`).
