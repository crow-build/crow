package crow.ui

import android.util.DisplayMetrics
import android.util.TypedValue
import crow.signals.Signal
import crow.ui.node.CrowView
import crow.ui.node.LNode
import crow.ui.node.TextNodeStyle
import kotlin.time.Duration

/**
 * Shared display metrics, font-scaling cache, window insets, and application `context` for one
 * mounted Crow UI host (RFC §8.1).
 *
 * @param metrics Display metrics used for dp/sp conversions and initial window size seeding.
 * @param context Application [android.content.Context] (never an Activity context, preventing leaks
 *   across configuration changes).
 */
public class UiEnv(
    private val metrics: DisplayMetrics,
    public val context: android.content.Context,
) {
    /**
     * The host view mounting this tree, if any (used by `NativeView` for Activity context and eager
     * attach).
     */
    internal var host: CrowView? = null

    /**
     * The [crow.runtime.AppHost] mounted on this tree, if any (used to read `displayCorners`
     * outside owner scopes).
     */
    internal var appHost: crow.runtime.AppHost? = null

    /** The display's width in px (what full-width motion travels). */
    internal val widthPx: Int
        get() = metrics.widthPixels

    /** The display's height in px (what full-height vertical motion travels). */
    internal val heightPx: Int
        get() = metrics.heightPixels

    /**
     * The host window's size in dp, seeded from [metrics] and updated synchronously from
     * [CrowView.onMeasure] / [CrowView.onSizeChanged] before layout flushes.
     */
    internal val windowSize: WindowSize =
        WindowSize(
            initialWidth = (metrics.widthPixels / metrics.density.coerceAtLeast(1e-3f)).dp,
            initialHeight = (metrics.heightPixels / metrics.density.coerceAtLeast(1e-3f)).dp,
        )

    internal fun updateWindowSize(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        val d = metrics.density.coerceAtLeast(1e-3f)
        windowSize.update((widthPx / d).dp, (heightPx / d).dp)
    }

    /** Nodes marked with `Modifier.sharedElement` or `Modifier.sharedContainer`, by key. */
    internal val sharedElements: HashMap<Any, ArrayList<LNode>> = HashMap()

    /**
     * Per-node metadata recorded by `Modifier.sharedContainer` (corner radius in px, surface
     * stage).
     */
    internal val sharedContainers: HashMap<LNode, SharedContainerMeta> = HashMap()

    /** Elements marked with `Modifier.sharedBounds`, by key; an outer one before its parts. */
    internal val sharedBounds: LinkedHashMap<Any, SharedBoundsMatch> = LinkedHashMap()

    /**
     * Nodes marked with `Modifier.splashTarget()` for the splash shared-element exit (SPLASH.md
     * §3).
     */
    internal val splashTargets: ArrayList<LNode> = ArrayList(2)

    private val textStyles = HashMap<TextStyle, TextNodeStyle>()

    /**
     * Whether the system is in dark mode, kept current by the host when the activity handles
     * `uiMode` changes itself (otherwise the activity is recreated and this starts right). An
     * external signal: the outside world changed, so no transition holds it.
     */
    internal val systemDark: Signal<Boolean> =
        crow.signals.externalSignal(isNight(context.resources.configuration))

    private val fallbackLayoutDirection: Signal<crow.runtime.LayoutDirection> =
        crow.signals.externalSignal(
            if (
                context.resources.configuration.layoutDirection ==
                    android.view.View.LAYOUT_DIRECTION_RTL
            ) {
                crow.runtime.LayoutDirection.Rtl
            } else {
                crow.runtime.LayoutDirection.Ltr
            }
        )

    /**
     * Reactive host layout direction shared with [CrowView.layoutDirectionSignal] (falls back to
     * configuration-backed signal when [UiEnv] is constructed standalone without a host view).
     */
    internal val hostLayoutDirection: crow.signals.Read<crow.runtime.LayoutDirection>
        get() = host?.layoutDirectionSignal ?: fallbackLayoutDirection

    internal fun configurationChanged(config: android.content.res.Configuration) {
        systemDark.value = isNight(config)
        val dir =
            if (config.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL) {
                crow.runtime.LayoutDirection.Rtl
            } else {
                crow.runtime.LayoutDirection.Ltr
            }
        val h = host
        if (h != null) h.syncHostLayoutDirection(dir) else fallbackLayoutDirection.value = dir
    }

    private fun isNight(config: android.content.res.Configuration): Boolean =
        config.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** The host's overlay stack (dialogs, popups), made by `setContent`. */
    internal var overlays: OverlayHost? = null

    /** The window's insets (system bars, keyboard, cutout), kept current by the host. */
    public val insets: WindowInsetsState =
        WindowInsetsState(
            densityProvider = { this.density },
            hostDirectionProvider = { this.hostLayoutDirection },
        )

    /** The containers' scopes, one per nesting depth, reused (see [UiNodeScope]). */
    private var scopes = arrayOfNulls<UiNodeScope>(16)

    internal fun px(dp: Dp): Int = px(dp.value)

    /** Pixels per dp. */
    internal val density: Float
        get() = metrics.density

    /** Pixels per sp (1 sp converted via [TypedValue.COMPLEX_UNIT_SP]). */
    internal val scaledDensity: Float
        get() = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, metrics)

    /** [dp] density-independent pixels in px, rounded. */
    public fun px(dp: Float): Int = (dp * metrics.density + 0.5f).toInt()

    // sp must be converted per size: Android 14+ scales font sizes nonlinearly.
    // Brush is stripped from the cache key so brush-only style changes reuse the exact same
    // TextNodeStyle (no TextPaint allocation, no cache growth, and TextNode.setStyle skips layout).
    @PublishedApi
    internal fun textStyle(style: TextStyle): TextNodeStyle {
        val key = if (style.brush == null) style else style.copy(brush = null)
        return textStyles.getOrPut(key) {
            val sizePx =
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, key.fontSizeSp, metrics)
            val lineHeightPx =
                if (key.lineHeightSp.isNaN() || key.lineHeightSp <= 0f) {
                    0f
                } else {
                    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, key.lineHeightSp, metrics)
                }
            val letterSpacingEm =
                if (key.letterSpacingSp.isNaN() || key.letterSpacingSp == 0f || sizePx <= 0f) {
                    0f
                } else {
                    val sign = if (key.letterSpacingSp < 0f) -1f else 1f
                    val px =
                        TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_SP,
                            kotlin.math.abs(key.letterSpacingSp),
                            metrics,
                        )
                    (sign * px) / sizePx
                }
            TextNodeStyle(
                sizePx = sizePx,
                color = key.color,
                weight = key.fontWeight.weight,
                align = key.textAlign.value,
                lineHeightPx = lineHeightPx,
                letterSpacingEm = letterSpacingEm,
                strikethrough = key.strikethrough,
                monospace = key.monospace,
            )
        }
    }

    /** The scope of depth [depth], pointed into [node]. */
    internal fun scopeAt(depth: Int, node: LNode): UiNodeScope {
        if (depth >= scopes.size) scopes = scopes.copyOf(maxOf(depth + 1, scopes.size * 2))
        val scope =
            scopes[depth] ?: UiNodeScope(node, this, null, null, depth).also { scopes[depth] = it }
        scope.cursor = node
        return scope
    }

    internal fun timeoutScaler(): (duration: Duration, hasControls: Boolean) -> Duration =
        androidTimeoutScaler(context)
}
