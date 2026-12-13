package crow.bench.e1

import crow.material3.Button
import crow.material3.FilledTonalButton
import crow.material3.MaterialTheme
import crow.material3.OutlinedButton
import crow.material3.Switch
import crow.material3.TextButton
import crow.material3.darkColorScheme
import crow.material3.lightColorScheme
import crow.runtime.BackStack
import crow.runtime.Errored
import crow.runtime.For
import crow.runtime.GroupingTransformation
import crow.runtime.InputTransformation
import crow.runtime.Loading
import crow.runtime.LocalNavTransition
import crow.runtime.ModalRoute
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.PasswordTransformation
import crow.runtime.ResultRoute
import crow.runtime.TextRange
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.currentEntry
import crow.signals.contextOf
import crow.signals.derived
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.resource
import crow.signals.setValue
import crow.signals.signal
import crow.style.style
import crow.ui.Alignment
import crow.ui.AnimatedVisibility
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Brush
import crow.ui.ButtonBase
import crow.ui.Capitalization
import crow.ui.Circle
import crow.ui.CircleShape
import crow.ui.Column
import crow.ui.ContentScale
import crow.ui.FontWeight
import crow.ui.HorizontalScroll
import crow.ui.Image
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LazyColumn
import crow.ui.LazyRow
import crow.ui.LocalContentColor
import crow.ui.LocalTextStyle
import crow.ui.Modifier
import crow.ui.NestedScrollConnection
import crow.ui.NestedScrollSource
import crow.ui.Offset
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.ShaderBrush
import crow.ui.SlideNavTransition
import crow.ui.Text
import crow.ui.TextField
import crow.ui.TextStyle
import crow.ui.VerticalScroll
import crow.ui.VisibilityTransition
import crow.ui.appContext
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.graphicsLayer
import crow.ui.height
import crow.ui.imageResource
import crow.ui.imePadding
import crow.ui.nestedScroll
import crow.ui.onSizeChanged
import crow.ui.padding
import crow.ui.safeDrawingPadding
import crow.ui.size
import crow.ui.weight
import kotlinx.coroutines.delay

private val Heading = TextStyle(fontSizeSp = 18f, color = 0xFF1B1B1F.toInt())
private val Body = TextStyle(fontSizeSp = 15f, color = 0xFF5E5E66.toInt())
private val ShaderHeading =
    TextStyle(fontSizeSp = 17f, fontWeight = FontWeight.Medium, color = 0xFFFFFFFF.toInt())
private val ShaderBody = TextStyle(fontSizeSp = 13f, color = 0xE6FFFFFF.toInt())

private val GradientNoiseAgsl =
    """
    uniform float2 uResolution;
    uniform float uTime;
    layout(color) uniform half4 uColorA;
    layout(color) uniform half4 uColorB;
    layout(color) uniform half4 uAccent;

    float hash(float2 p) {
        return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453123);
    }

    float noise(float2 p) {
        float2 i = floor(p);
        float2 f = fract(p);
        float2 u = f * f * (3.0 - 2.0 * f);
        float a = hash(i);
        float b = hash(i + float2(1.0, 0.0));
        float c = hash(i + float2(0.0, 1.0));
        float d = hash(i + float2(1.0, 1.0));
        return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
    }

    float fbm(float2 p) {
        float v = 0.0;
        float amp = 0.5;
        for (int i = 0; i < 3; i++) {
            v += amp * noise(p);
            p = p * 2.03 + float2(1.7, 9.2);
            amp *= 0.5;
        }
        return v;
    }

    half4 main(float2 fragCoord) {
        float2 uv = fragCoord / max(uResolution, float2(1.0, 1.0));
        float t = uTime * 0.45;
        float2 warp = float2(
            fbm(uv * 2.4 + float2(t, -t * 0.6)),
            fbm(uv * 2.4 + float2(-t * 0.5, t * 0.8) + float2(4.2, 1.3))
        );
        float n = fbm(uv * 3.0 + warp * 1.4);
        half4 base = mix(uColorA, uColorB, clamp(uv.x * 0.6 + n * 0.65, 0.0, 1.0));
        float glow = smoothstep(0.45, 0.85, n);
        half4 col = mix(base, uAccent, glow * 0.72);
        return half4(col.rgb, 1.0);
    }
    """
        .trimIndent()

private val ShaderPalettes =
    listOf(
        intArrayOf(0xFF1D1148.toInt(), 0xFF6750A4.toInt(), 0xFFFF6B9D.toInt()),
        intArrayOf(0xFF0A2E38.toInt(), 0xFF007791.toInt(), 0xFF5CE1E6.toInt()),
        intArrayOf(0xFF3A1422.toInt(), 0xFFC2410C.toInt(), 0xFFFACC15.toInt()),
    )

/**
 * The home screen's theme: tokens read a signal, so switching recolors only what reads them
 * (backgrounds and text colors, draw phase), with no remount: local state and scroll survive.
 */
private class DemoTheme {
    var dark by signal(false)
    val surface: Int
        get() = if (dark) 0xFF1B1B1F.toInt() else 0xFFFFFFFF.toInt()

    val heading: Int
        get() = if (dark) 0xFFE6E1E5.toInt() else 0xFF1B1B1F.toInt()

    val body: Int
        get() = if (dark) 0xFFB0ABB4.toInt() else 0xFF5E5E66.toInt()

    val tonal: Int
        get() = if (dark) 0xFF4A4458.toInt() else 0xFFE8DEF8.toInt()

    val onTonal: Int
        get() = if (dark) 0xFFE8DEF8.toInt() else 0xFF1D192B.toInt()

    val fieldSurface: Int
        get() = if (dark) 0xFF2B2930.toInt() else 0xFFF0EEF6.toInt()
}

// crow-style (RFC §13): button looks as values, applied to the unstyled ButtonBase.
private val ButtonText = TextStyle(fontSizeSp = 15f, fontWeight = FontWeight.Medium)

private val FilledButton = style {
    background(0xFF6750A4.toInt())
    contentColor(0xFFFFFFFF.toInt())
    shape(RoundedCornerShape(20.dp))
    padding(horizontal = 24.dp, vertical = 10.dp)
    textStyle(ButtonText)
    pressed {
        scale(0.96f)
        overlay(0x29FFFFFF)
    }
    // A common disabled look: the theme's on-surface color at 12% (container) and 38% (content).
    disabled {
        background { withAlpha(LocalTheme.current.heading, 0.12f) }
        contentColor { withAlpha(LocalTheme.current.heading, 0.38f) }
    }
}

private fun withAlpha(color: Int, alpha: Float): Int =
    ((alpha * 255).toInt() shl 24) or (color and 0xFFFFFF)

/**
 * Reads the theme when applied, so a theme switch recolors it (and the dark theme gets its own
 * tonal colors).
 */
private val TonalButton = style {
    background { LocalTheme.current.tonal }
    contentColor { LocalTheme.current.onTonal }
    shape(RoundedCornerShape(20.dp))
    padding(horizontal = 24.dp, vertical = 10.dp)
    textStyle(ButtonText)
    pressed {
        scale(0.96f)
        overlay(0x1F1D192B)
    }
}

private val LocalTheme = contextOf(DemoTheme())

private sealed interface DemoRoute

private data object Home : DemoRoute

private data class Detail(val n: Int) : DemoRoute

private data object Confirm : DemoRoute, ModalRoute, ResultRoute<Boolean>

private data object Feed : DemoRoute

private data object Form : DemoRoute

private data object Gallery : DemoRoute

private data object Overlays : DemoRoute

private data object Scaffolds : DemoRoute

private data object Glass : DemoRoute

private data object LensDemo : DemoRoute

private data object LensNav : DemoRoute

private data object Guides : DemoRoute

private data object NativeViews : DemoRoute

private data object AnimatedContentRoute : DemoRoute

private data object FileRoutes : DemoRoute

/** The demo app: a home screen, detail screens and a dialog, on Crow's router (RFC §16). */
@Ui
fun DemoScreen(@Once instantTransitions: Boolean = false, @Once quietHome: Boolean = false) {
    val stack = BackStack<DemoRoute>(Home)
    val switcher = SwitchableNavTransition(LocalNavTransition.current ?: SlideNavTransition())
    LocalTheme(DemoTheme()) {
        Box(Modifier.fillMaxSize()) {
            // instantTransitions: the A/B baseline for measuring what screen transitions cost.
            NavHost(stack, transition = if (instantTransitions) null else switcher) { route ->
                when (route) {
                    Home -> HomeScreen(stack, switcher, quietHome)
                    is Detail -> DetailScreen(route.n, stack)
                    Confirm -> ConfirmDialog()
                    Feed -> FeedScreen(stack)
                    Form -> FormScreen(stack)
                    Gallery -> MaterialGalleryScreen(onBack = { stack.pop() })
                    Overlays -> OverlaysDemo(onBack = { stack.pop() })
                    Scaffolds -> ScaffoldDemo(onBack = { stack.pop() })
                    Glass -> GlassDemo(onBack = { stack.pop() })
                    LensDemo -> LensGallery(onBack = { stack.pop() })
                    LensNav -> LensNavDemo(onBack = { stack.pop() })
                    Guides -> GuidesDemo(onBack = { stack.pop() })
                    NativeViews -> NativeViewDemoScreen(onBack = { stack.pop() })
                    AnimatedContentRoute -> AnimatedContentDemo(onBack = { stack.pop() })
                    FileRoutes -> FileRoutesDemo(onBack = { stack.pop() })
                }
            }
        }
    }
}

/** Reactive control flow on device: branches, async, a keyed list, an error boundary. */
@Ui
private fun HomeScreen(
    @Once stack: BackStack<DemoRoute>,
    @Once switcher: SwitchableNavTransition,
    @Once quietHome: Boolean,
) {
    val theme = LocalTheme.current
    var expanded by signal(false)
    var taps by signal(0)
    var cardWidth by signal(0)
    var cardHeight by signal(0)
    val cardShape = RoundedCornerShape(16.dp)
    // Scrolls: the demo links outgrew one screen.
    VerticalScroll(Modifier.fillMaxSize().background(theme.surface)) {
        Column(
            Modifier.fillMaxWidth()
                .safeDrawingPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp)
        ) {
            // Live text styles: the theme recolors texts in place (draw phase), nothing remounts.
            Text(
                if (theme.dark) "[light theme]" else "[dark theme]",
                style = Heading,
                modifier = Modifier.padding(vertical = 8.dp).clickable { theme.dark = !theme.dark },
                color = theme.heading,
            )
            // Unstyled buttons styled by crow-style: pressed, disabled and the label's color come
            // from the style.
            var saves by signal(0)
            var canSave by signal(true)
            Row(
                Modifier.padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ButtonBase(onClick = { saves++ }, style = FilledButton, enabled = canSave) {
                    Text("Save ($saves)")
                }
                ButtonBase(onClick = { canSave = !canSave }, style = TonalButton) {
                    Text(if (canSave) "Disable save" else "Enable save")
                }
            }
            // The optional Material 3 design system (crow-material3) over the same unstyled
            // components; its scheme
            // switches in place with the demo's theme, so only the bindings reading changed roles
            // update.
            val material = lightColorScheme()
            renderEffect({ theme.dark }) { dark, _ ->
                material.applyFrom(if (dark) darkColorScheme() else lightColorScheme())
            }
            var wifi by signal(true)
            MaterialTheme(colorScheme = material) {
                Row(
                    Modifier.padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = { saves++ }) { Text("Filled") }
                    FilledTonalButton(onClick = { saves++ }) { Text("Tonal") }
                }
                Row(
                    Modifier.padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { saves++ }, enabled = canSave) { Text("Outlined") }
                    TextButton(onClick = { saves++ }) { Text("Text") }
                    Switch(
                        checked = wifi,
                        onCheckedChange = { wifi = it },
                        modifier = Modifier.contentDescription("Wi-Fi"),
                    )
                }
            }
            // AGSL shader card (API 33+ animated gradient noise; linear gradient fallback below
            // 33).
            var paletteIndex by signal(0)
            val animatedBrush =
                ShaderBrush(
                    agsl = GradientNoiseAgsl,
                    fallback =
                        Brush.linearGradient(
                            listOf(0xFF1D1148.toInt(), 0xFF6750A4.toInt(), 0xFFFF6B9D.toInt())
                        ),
                ) {
                    val colors = ShaderPalettes[paletteIndex]
                    float2("uResolution", width, height)
                    color("uColorA", colors[0])
                    color("uColorB", colors[1])
                    color("uAccent", colors[2])
                }
            // quietHome (transitions A/B): the static fallback, so the animated noise doesn't keep
            // the GPU busy on every frame of the measurement.
            val shaderBrush: Brush = if (quietHome) animatedBrush.fallback else animatedBrush
            Column(
                Modifier.padding(vertical = 8.dp)
                    .fillMaxWidth()
                    .background(shaderBrush, shape = cardShape)
                    .clickable { paletteIndex = (paletteIndex + 1) % ShaderPalettes.size }
                    .padding(all = 16.dp)
            ) {
                Text("AGSL Gradient Noise", style = ShaderHeading)
                Text(
                    "uTime via Motion.clock · tap to shift palette (${paletteIndex + 1}/${ShaderPalettes.size})",
                    style = ShaderBody,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            // clip, border and onSizeChanged at their places in the chain; the card stays light in
            // both themes.
            Column(
                Modifier.fillMaxWidth()
                    .clip(cardShape)
                    .background(0xFFF3F0FA.toInt())
                    .border(2.dp, if (expanded) LikedRed else 0xFF6750A4.toInt(), cardShape)
                    .onSizeChanged { w, h ->
                        cardWidth = w
                        cardHeight = h
                    }
                    .padding(all = 16.dp)
            ) {
                Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
                    Image(
                        "https://raw.githubusercontent.com/PokeAPI/sprites/master/sprites/pokemon/25.png",
                        contentDescription = null,
                        modifier =
                            Modifier.size(56.dp)
                                .clip(CircleShape)
                                .background(0xFFE2DCF0.toInt())
                                .border(
                                    2.dp,
                                    if (expanded) LikedRed else 0xFF6750A4.toInt(),
                                    CircleShape,
                                ),
                        contentScale = ContentScale.Crop,
                        placeholder = 0xFFE2DCF0.toInt(),
                    )
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(if (expanded) "Hide details" else "Show details", style = Heading)
                        Text("Card size: $cardWidth × $cardHeight px", style = Body)
                    }
                }
                if (expanded) {
                    Text(
                        "Details are mounted only while visible.",
                        style = Body,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    Row(Modifier.clickable { taps++ }.padding(top = 8.dp)) {
                        Text("Tapped $taps times (tap me)", style = Heading)
                    }
                } else {
                    Text(
                        "Tap the card above to expand.",
                        style = Body,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
            Text(
                "Footer: stays below the branch",
                style = Body,
                modifier = Modifier.padding(top = 12.dp),
                color = theme.body,
            )
            TransitionSwitcher(switcher)
            Text(
                "Open details →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Detail(1)) },
                color = theme.heading,
            )
            Text(
                "Open feed (10,000 lazy rows) →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Feed) },
                color = theme.heading,
            )
            Text(
                "Open form (text input) →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Form) },
                color = theme.heading,
            )
            Text(
                "Open the Material 3 gallery →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Gallery) },
                color = theme.heading,
            )
            Text(
                "Open overlays (dialog, menu) →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Overlays) },
                color = theme.heading,
            )
            Text(
                "Open scaffold (collapsing bars) →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Scaffolds) },
                color = theme.heading,
            )
            Text(
                "Open liquid glass →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Glass) },
                color = theme.heading,
            )
            Text(
                "Open Lens design system →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(LensDemo) },
                color = theme.heading,
            )
            Text(
                "Open Lens navigation and sheets →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(LensNav) },
                color = theme.heading,
            )
            Text(
                "Open balloons and spotlights →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Guides) },
                color = theme.heading,
            )
            Text(
                "Open NativeView interop (EditText, WebView) →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(NativeViews) },
                color = theme.heading,
            )
            Text(
                "Open animated content (counter, tabs) →",
                style = Heading,
                modifier =
                    Modifier.padding(vertical = 12.dp).clickable {
                        stack.push(AnimatedContentRoute)
                    },
                color = theme.heading,
            )
            Text(
                "Open file-based routing →",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(FileRoutes) },
                color = theme.heading,
            )

            // Async (RFC §5.8): content waits under Loading; page changes hold the old page until
            // the new one lands.
            var page by signal(1)
            val profile =
                resource(key = { page }) { p ->
                    delay(1500) // a slow network
                    "Page $p loaded"
                }
            Loading(fallback = { Text("Loading…", style = Heading, color = theme.heading) }) {
                Row(Modifier.clickable { page++ }.padding(vertical = 16.dp)) {
                    Text(
                        profile.value + " (tap: next page)",
                        style = Heading,
                        color = theme.heading,
                    )
                }
                Text(
                    if (profile.isPending) "refreshing…" else "up to date",
                    style = Body,
                    color = theme.body,
                )
            }

            // Keyed list (RFC §7.2): entries move, never rebuild; a changed item updates its entry
            // in place.
            var fruits by signal(listOf(Fruit(1, "Apple"), Fruit(2, "Banana"), Fruit(3, "Cherry")))
            var nextId by signal(4)
            Row(Modifier.padding(vertical = 8.dp)) {
                Text(
                    "[add]  ",
                    style = Heading,
                    modifier =
                        Modifier.clickable {
                            fruits = fruits + Fruit(nextId, "Fruit $nextId")
                            nextId++
                        },
                    color = theme.heading,
                )
                Text(
                    "[rotate]  ",
                    style = Heading,
                    modifier =
                        Modifier.clickable {
                            if (fruits.isNotEmpty()) fruits = fruits.drop(1) + fruits.first()
                        },
                    color = theme.heading,
                )
                Text(
                    "[drop first]",
                    style = Heading,
                    modifier = Modifier.clickable { fruits = fruits.drop(1) },
                    color = theme.heading,
                )
            }
            For(fruits, key = { it.id }) { fruit ->
                var taps by signal(0)
                Text(
                    "${fruit.name}: tapped $taps",
                    style = Body,
                    modifier = Modifier.clickable { taps++ },
                    color = theme.body,
                )
            }

            var broken by signal(false)
            Errored(
                fallback = { error, retry ->
                    Row(
                        Modifier.clickable {
                                broken = false
                                retry()
                            }
                            .padding(vertical = 16.dp)
                    ) {
                        Text(
                            "Failed: ${error.message} (tap to retry)",
                            style = Heading,
                            color = theme.heading,
                        )
                    }
                }
            ) {
                Row(Modifier.clickable { broken = true }.padding(vertical = 16.dp)) {
                    Text(
                        if (broken) error("the widget broke") else "Working (tap to break)",
                        style = Heading,
                        color = theme.heading,
                    )
                }
            }

            // Motion (RFC §12): content that comes and goes on a spring; tapping again mid-way
            // turns it around.
            var banner by signal(false)
            Text(
                if (banner) "Hide the animated banner" else "Show an animated banner",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { banner = !banner },
                color = theme.heading,
            )
            AnimatedVisibility(banner, VisibilityTransition.Rise) {
                Box(
                    Modifier.fillMaxWidth()
                        .background(0xFF6750A4.toInt(), RoundedCornerShape(12.dp))
                        .padding(all = 16.dp)
                ) {
                    Text(
                        "Rises and fades in on a spring, moving only layers.",
                        style = TextStyle(fontSizeSp = 15f, color = 0xFFFFFFFF.toInt()),
                    )
                }
            }
        }
    }
}

private data class Fruit(val id: Int, val name: String)

/**
 * A pushed screen: local state that survives being covered, deeper pushes and a dialog with a
 * result.
 */
@Ui
private fun DetailScreen(@Once n: Int, @Once stack: BackStack<DemoRoute>) {
    var taps by signal(0)
    var answer by signal("none yet")
    val ask =
        stack.resultLauncher<Boolean> { yes ->
            answer =
                when (yes) {
                    true -> "yes"
                    false -> "no"
                    null -> "dismissed"
                }
        }
    Column(
        Modifier.fillMaxSize()
            .background(0xFFF3F0FA.toInt())
            .safeDrawingPadding()
            .padding(horizontal = 24.dp, vertical = 16.dp)
    ) {
        Text("Detail $n", style = Heading)
        Text(
            "Tapped $taps times (tap me)",
            style = Body,
            modifier = Modifier.padding(vertical = 12.dp).clickable { taps++ },
        )
        Text(
            "Open detail ${n + 1} →",
            style = Heading,
            modifier = Modifier.padding(vertical = 12.dp).clickable { stack.push(Detail(n + 1)) },
        )
        Text(
            "Ask (dialog) → answer: $answer",
            style = Heading,
            modifier = Modifier.padding(vertical = 12.dp).clickable { ask.launch(Confirm) },
        )
        Text(
            "← Back",
            style = Heading,
            modifier = Modifier.padding(vertical = 12.dp).clickable { stack.pop() },
        )
        var lastTapped by signal(-1)
        Text("Last tapped line: $lastTapped", style = Body)
        // A collapsing header: nested scroll takes the lines' scroll to shrink it before they move,
        // and gives it back when they are pulled down at the top. Its height is a live size, so
        // collapsing only re-measures (layout phase), never remounts.
        val density = appContext().resources.displayMetrics.density
        val maxHeader = 160f * density
        val minHeader = 56f * density
        var headerPx by signal(maxHeader)
        val collapse =
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (available.y >= 0f) return Offset.Zero
                    val take = maxOf(available.y, minHeader - headerPx)
                    headerPx += take
                    return Offset(0f, take)
                }

                override fun onPostScroll(
                    consumed: Offset,
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (available.y <= 0f) return Offset.Zero
                    val give = minOf(available.y, maxHeader - headerPx)
                    headerPx += give
                    return Offset(0f, give)
                }
            }
        val scrollState = ScrollState()
        Column(Modifier.weight(1f).nestedScroll(collapse)) {
            Box(
                Modifier.fillMaxWidth()
                    .height { (headerPx / density).dp }
                    .background(0xFF6750A4.toInt())
                    .padding(all = 16.dp)
            ) {
                Text(
                    "Collapsing header (scroll the lines)",
                    style = Heading,
                    color = 0xFFFFFFFF.toInt(),
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                VerticalScroll(Modifier.fillMaxSize(), state = scrollState) {
                    repeat(60) { i ->
                        Text(
                            "Line $i (drag to scroll, tap to select)",
                            style = Heading,
                            modifier =
                                Modifier.padding(vertical = 10.dp).clickable { lastTapped = i },
                        )
                    }
                }
                Box(
                    Modifier.fillMaxSize().padding(all = 12.dp).graphicsLayer {
                        alpha = (scrollState.value / (40f * density)).coerceIn(0f, 1f)
                    },
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Button(
                        onClick = {
                            scrollState.animateScrollTo(0)
                            headerPx = maxHeader
                        }
                    ) {
                        Text("↑ Back to top")
                    }
                }
            }
        }
    }
}

/** A modal route: the screen below stays visible behind the scrim; finishing returns a result. */
@Ui
private fun ConfirmDialog() {
    val entry = currentEntry()
    Box(Modifier.fillMaxSize().background(0x66000000), contentAlignment = Alignment.Center) {
        Column(Modifier.background(0xFFFFFFFF.toInt()).padding(all = 24.dp)) {
            Text("Are you sure?", style = Heading)
            Text(
                "Yes",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { entry.finish(true) },
            )
            Text(
                "No",
                style = Heading,
                modifier = Modifier.padding(vertical = 12.dp).clickable { entry.finish(false) },
            )
        }
    }
}

private const val CAROUSEL_ID = Int.MIN_VALUE

private data class Post(val id: Int, val title: String)

private data class SpriteCard(val id: Int, val label: String)

private val SpriteCards = List(100) { SpriteCard(it + 1, "Sprite #${it + 1}") }
private val FeedTags =
    listOf(
        "All",
        "Kanto",
        "Fire",
        "Water",
        "Grass",
        "Electric",
        "Psychic",
        "Dragon",
        "Ghost",
        "Steel",
        "Fairy",
        "Ice",
    )

/** A virtualized list: only the rows on screen exist; each keeps local state while mounted. */
@Ui
private fun FeedScreen(@Once stack: BackStack<DemoRoute>) {
    var posts by
        signal(listOf(Post(CAROUSEL_ID, "Featured")) + List(10_000) { Post(it, "Post #$it") })
    var nextId by signal(-1)
    var activeTag by signal("All")
    var lastCard by signal(0)
    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).safeDrawingPadding()) {
        Row(Modifier.padding(horizontal = 24.dp, vertical = 12.dp)) {
            Text("← Back   ", style = Heading, modifier = Modifier.clickable { stack.pop() })
            Text(
                "[prepend]   ",
                style = Heading,
                modifier =
                    Modifier.clickable {
                        posts = listOf(Post(nextId, "New post $nextId")) + posts
                        nextId--
                    },
            )
            Text(if (lastCard > 0) "Card #$lastCard" else activeTag, style = Body)
        }
        HorizontalScroll(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            for (tag in FeedTags) {
                Box(
                    Modifier.padding(horizontal = 4.dp)
                        .background(
                            if (activeTag == tag) 0xFFE8DEF8.toInt() else 0xFFF2F0F7.toInt(),
                            RoundedCornerShape(16.dp),
                        )
                        .clickable { activeTag = tag }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(tag, style = Body)
                }
            }
        }
        LazyColumn(posts, key = { it.id }, modifier = Modifier.weight(1f)) { post ->
            if (post.id == CAROUSEL_ID) {
                var heroId by signal(151)
                val hero =
                    imageResource(
                        "https://raw.githubusercontent.com/PokeAPI/sprites/master/sprites/pokemon/$heroId.png",
                        widthPx = 160,
                        heightPx = 160,
                    )
                Column {
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 8.dp)
                            .background(0xFFF5F4FA.toInt(), RoundedCornerShape(12.dp))
                            .padding(all = 12.dp)
                    ) {
                        Image(
                            R.raw.animated_orb,
                            contentDescription = null,
                            modifier = Modifier.size(48.dp),
                        )
                        Column(Modifier.padding(start = 12.dp)) {
                            Text("Animated WebP + imageResource", style = Heading)
                            Errored(
                                fallback = { _, retry ->
                                    Row(
                                        Modifier.padding(top = 4.dp).clickable {
                                            hero.reload()
                                            retry()
                                        }
                                    ) {
                                        Text("Couldn't load #$heroId (tap to retry)", style = Body)
                                    }
                                }
                            ) {
                                Loading(
                                    fallback = {
                                        Text("Loading sprite under Loading…", style = Body)
                                    }
                                ) {
                                    Row(
                                        Modifier.padding(top = 4.dp).clickable {
                                            heroId = if (heroId <= 1) 151 else heroId - 1
                                        }
                                    ) {
                                        Image(
                                            hero.value,
                                            contentDescription = null,
                                            modifier = Modifier.size(36.dp),
                                        )
                                        Text(
                                            if (hero.isPending) "  #$heroId (holding…)"
                                            else "  #$heroId ready (tap: next)",
                                            style = Body,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    LazyRow(
                        SpriteCards,
                        key = { it.id },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    ) { card ->
                        var picked by signal(false)
                        Column(
                            Modifier.padding(horizontal = 6.dp)
                                .background(
                                    if (picked) 0xFFE8DEF8.toInt() else 0xFFF5F4FA.toInt(),
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable {
                                    picked = !picked
                                    lastCard = card.id
                                }
                                .padding(all = 10.dp)
                        ) {
                            Image(
                                "https://raw.githubusercontent.com/PokeAPI/sprites/master/sprites/pokemon/${card.id}.png",
                                contentDescription = null,
                                modifier = Modifier.size(64.dp),
                                placeholder = 0xFFEDEDF2.toInt(),
                            )
                            Row(Modifier.padding(top = 6.dp)) {
                                Circle(color = if (picked) LikedRed else Gray, size = 14.dp)
                                Text(" ${card.label}", style = Body)
                            }
                        }
                    }
                }
            } else {
                var liked by signal(false)
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { liked = !liked }
                        .padding(horizontal = 24.dp, vertical = 6.dp)
                ) {
                    Image(
                        "https://raw.githubusercontent.com/PokeAPI/sprites/master/sprites/pokemon/${post.id.mod(151) + 1}.png",
                        contentDescription = null,
                        modifier = Modifier.size(56.dp),
                        placeholder = 0xFFEDEDF2.toInt(),
                    )
                    Text("   ${post.title}   ", style = Heading)
                    Circle(color = if (liked) LikedRed else Gray, size = 20.dp)
                }
            }
        }
    }
}

/**
 * Text input: placeholders, a Signal<String> field, a grouped phone field, and a masked password
 * field.
 */
@Ui
private fun FormScreen(@Once stack: BackStack<DemoRoute>) {
    val theme = LocalTheme.current
    val contentColor = derived { theme.heading }
    val name = signal("")
    val phone =
        TextState().apply {
            maxLength = 10
            inputTransformation = InputTransformation { edit, before ->
                if (edit.any { !it.isDigit() })
                    edit.revertAllChanges(before, TextRange(before.length))
            }
        }
    val password = TextState()
    var fieldWidth by signal(0)
    var fieldHeight by signal(0)
    val fieldShape = RoundedCornerShape(8.dp)
    val phoneGrouping = GroupingTransformation(3, 3, 4)
    LocalContentColor(contentColor) {
        LocalTextStyle(TextStyle(fontSizeSp = 16f)) {
            Column(
                Modifier.fillMaxSize()
                    .background(theme.surface)
                    .safeDrawingPadding()
                    .imePadding()
                    .padding(horizontal = 24.dp, vertical = 12.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "← Back",
                        style = Heading,
                        color = theme.heading,
                        modifier = Modifier.clickable { stack.pop() },
                    )
                    Text(
                        if (theme.dark) "[light theme]" else "[dark theme]",
                        style = Heading,
                        color = theme.heading,
                        modifier = Modifier.clickable { theme.dark = !theme.dark },
                    )
                }
                Text(
                    "Name (field size: $fieldWidth × $fieldHeight px)",
                    style = Body,
                    color = theme.body,
                )
                TextField(
                    name,
                    Modifier.background(theme.fieldSurface, fieldShape)
                        .border(
                            2.dp,
                            if (name.value.isNotEmpty()) 0xFF6750A4.toInt() else 0xFFB8B3C8.toInt(),
                            fieldShape,
                        )
                        .onSizeChanged { w, h ->
                            fieldWidth = w
                            fieldHeight = h
                        }
                        .padding(all = 12.dp)
                        .contentDescription("Name"),
                    keyboardOptions =
                        KeyboardOptions(
                            capitalization = Capitalization.Words,
                            imeAction = ImeAction.Next,
                        ),
                    placeholder = { Text("Ada Lovelace") },
                )
                Text(
                    "Phone (digits only, grouped 3-3-4)",
                    style = Body,
                    color = theme.body,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                TextField(
                    phone,
                    Modifier.background(theme.fieldSurface, fieldShape)
                        .border(
                            2.dp,
                            if (phone.text.length == 10) 0xFF388E3C.toInt() else 0xFF6750A4.toInt(),
                            fieldShape,
                        )
                        .padding(all = 12.dp)
                        .contentDescription("Phone"),
                    keyboardOptions =
                        KeyboardOptions(type = KeyboardType.Phone, imeAction = ImeAction.Next),
                    placeholder = { Text("415 555 0199") },
                    outputTransformation = phoneGrouping,
                )
                Text(
                    "Password (masked with bullets)",
                    style = Body,
                    color = theme.body,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                TextField(
                    password,
                    Modifier.background(theme.fieldSurface, fieldShape)
                        .border(
                            2.dp,
                            if (password.text.length >= 6) 0xFF388E3C.toInt()
                            else 0xFF6750A4.toInt(),
                            fieldShape,
                        )
                        .padding(all = 12.dp)
                        .contentDescription("Password"),
                    keyboardOptions =
                        KeyboardOptions(
                            type = KeyboardType.Password,
                            autoCorrect = false,
                            imeAction = ImeAction.Done,
                        ),
                    placeholder = { Text("At least 6 characters") },
                    outputTransformation = PasswordTransformation,
                )
                Text(
                    "Hello, ${name.value.ifEmpty { "stranger" }}! (${phone.text.length}/10 digits, pw ${password.text.length} chars)",
                    style = Heading,
                    color = theme.heading,
                    modifier =
                        Modifier.padding(vertical = 16.dp).clickable {
                            name.value = if (name.value == "Ada") "" else "Ada"
                        },
                )
            }
        }
    }
}
