package crow.ui

import crow.runtime.LocalNavTransition
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.PanelMode
import crow.runtime.PanelSlot
import crow.runtime.PanelState
import crow.runtime.TabSet
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.panelsHost
import crow.runtime.tabSetHost
import crow.signals.getValue
import crow.signals.renderEffect
import crow.signals.setValue
import crow.signals.signal
import crow.ui.node.LNode
import crow.ui.node.addRelativeDynamicPadding

/**
 * Adaptive 1-, 2-, and 3-pane navigation host (`Single` ↔ `Dual` ↔ `Triple`, NAVIGATION-MOTION.md
 * §6.1).
 *
 * Each panel (`Main`, `Detail`, `Extra`) mounts once inside its own persistent container slot.
 * Resizing the host across [dualBreakpoint] and [tripleBreakpoint] updates pane geometry via layout
 * margins and switches [PanelState.mode] **without ever destroying or remounting** any panel's
 * `Owner`, `StateHolder`, or scroll state.
 *
 * In [PanelMode.Single], all three panel slots occupy 100% of the host container so [transition]
 * (`CupertinoSlideTransition`, `StackedCardsTransition`, `MaterialPredictiveTransition`, etc.) and
 * interactive predictive-back gestures overlap seamlessly.
 *
 * @param state Reactive [PanelState] holding the main, optional detail, and optional extra entries.
 * @param modifier Modifier applied to the outer adaptive container.
 * @param dualBreakpoint Minimum container width to enter [PanelMode.Dual].
 * @param tripleBreakpoint Minimum container width to enter [PanelMode.Triple].
 * @param mainWeight Fraction of width allocated to `Main` in `Dual` and `Triple` modes
 *   (`0.15f..0.75f`).
 * @param extraWeight Fraction of width allocated to `Extra` in `Triple` mode (`0.15f..0.5f`).
 * @param autoMode When `true` (default), updates `state.mode` automatically from container width.
 *   Set `false` to drive `state.mode` manually.
 * @param transition Transition used for panel pushes/pops and predictive back in
 *   [PanelMode.Single].
 * @param main Content builder for the required `Main` panel.
 * @param detail Content builder for the optional `Detail` panel.
 * @param extra Content builder for the optional `Extra` panel.
 */
@Ui
public fun <M : Any, D : Any, E : Any> PanelsHost(
    @Once state: PanelState<M, D, E>,
    modifier: Modifier = Modifier,
    @Once dualBreakpoint: Dp = 600.dp,
    @Once tripleBreakpoint: Dp = 1040.dp,
    @Once mainWeight: Float = 0.36f,
    @Once extraWeight: Float = 0.28f,
    @Once autoMode: Boolean = true,
    @Once transition: NavTransition? = LocalNavTransition.current,
    main: @Ui (route: @Once M) -> Unit,
    detail: @Ui (route: @Once D) -> Unit = {},
    extra: @Ui (route: @Once E) -> Unit = {},
) {
    require(mainWeight in 0.1f..0.8f) { "mainWeight must be in 0.1..0.8, was $mainWeight" }
    require(extraWeight in 0.1f..0.6f) { "extraWeight must be in 0.1..0.6, was $extraWeight" }
    require(mainWeight + extraWeight < 0.9f) {
        "mainWeight + extraWeight must leave room for Detail (< 0.9)"
    }

    val density = displayDensity()
    var widthPx by signal(0)

    fun slotInsets(slot: PanelSlot): Pair<Int, Int> {
        val w = widthPx
        if (w <= 0) return 0 to 0
        val mode = state.mode
        val hasD = state.detailEntry != null
        val hasE = state.extraEntry != null
        return when (mode) {
            PanelMode.Single -> 0 to 0
            PanelMode.Dual -> {
                val leftW = (w * mainWeight).toInt().coerceIn(0, w)
                when {
                    hasE && hasD ->
                        when (slot) {
                            PanelSlot.Detail -> 0 to (w - leftW)
                            PanelSlot.Extra -> leftW to 0
                            PanelSlot.Main -> 0 to 0
                        }
                    hasE ->
                        when (slot) {
                            PanelSlot.Main -> 0 to (w - leftW)
                            PanelSlot.Extra -> leftW to 0
                            PanelSlot.Detail -> 0 to 0
                        }
                    hasD ->
                        when (slot) {
                            PanelSlot.Main -> 0 to (w - leftW)
                            PanelSlot.Detail -> leftW to 0
                            PanelSlot.Extra -> 0 to 0
                        }
                    else -> 0 to 0
                }
            }
            PanelMode.Triple -> {
                val mainW = (w * mainWeight).toInt().coerceIn(0, w)
                val extraW = (w * extraWeight).toInt().coerceIn(0, (w - mainW).coerceAtLeast(0))
                when {
                    hasD && hasE ->
                        when (slot) {
                            PanelSlot.Main -> 0 to (w - mainW)
                            PanelSlot.Detail -> mainW to extraW
                            PanelSlot.Extra -> (w - extraW) to 0
                        }
                    hasD ->
                        when (slot) {
                            PanelSlot.Main -> 0 to (w - mainW)
                            PanelSlot.Detail -> mainW to 0
                            PanelSlot.Extra -> 0 to 0
                        }
                    hasE ->
                        when (slot) {
                            PanelSlot.Main -> 0 to extraW
                            PanelSlot.Extra -> (w - extraW) to 0
                            PanelSlot.Detail -> 0 to 0
                        }
                    else -> 0 to 0
                }
            }
        }
    }

    var mainScopeRef: crow.runtime.UiScope? = null
    var detailScopeRef: crow.runtime.UiScope? = null
    var extraScopeRef: crow.runtime.UiScope? = null

    Box(
        modifier.fillMaxSize().onSizeChanged { w, _ ->
            if (w != widthPx) widthPx = w
            if (autoMode && w > 0) {
                val widthDp = w / density.coerceAtLeast(1f)
                state.mode =
                    when {
                        widthDp >= tripleBreakpoint.value -> PanelMode.Triple
                        widthDp >= dualBreakpoint.value -> PanelMode.Dual
                        else -> PanelMode.Single
                    }
            }
        }
    ) {
        // Open a dedicated UiRegion inside each persistent Box while its pooled UiNodeScope points
        // at that Box, then hand its non-pooled `region.scope` to panelsHost so all three slots
        // mount into their own distinct inset containers rather than aliasing the last pooled
        // scope.
        Box(PanelInsetModifier(Modifier) { slotInsets(PanelSlot.Main) }.fillMaxSize()) {
            mainScopeRef = currentUiScope().openRegion().scope
        }
        Box(PanelInsetModifier(Modifier) { slotInsets(PanelSlot.Detail) }.fillMaxSize()) {
            detailScopeRef = currentUiScope().openRegion().scope
        }
        Box(PanelInsetModifier(Modifier) { slotInsets(PanelSlot.Extra) }.fillMaxSize()) {
            extraScopeRef = currentUiScope().openRegion().scope
        }
        panelsHost(
            mainScope = checkNotNull(mainScopeRef),
            detailScope = checkNotNull(detailScopeRef),
            extraScope = checkNotNull(extraScopeRef),
            state = state,
            transition = transition,
            mountMain = { entry, scope ->
                invokeUi(
                    {
                        val r = entry.route
                        main(r)
                    },
                    scope,
                )
            },
            mountDetail = { entry, scope ->
                invokeUi(
                    {
                        val r = entry.route
                        detail(r)
                    },
                    scope,
                )
            },
            mountExtra = { entry, scope ->
                invokeUi(
                    {
                        val r = entry.route
                        extra(r)
                    },
                    scope,
                )
            },
        )
    }
}

/**
 * Applies dynamic RTL-aware horizontal insets via [LNode.addDynamicPadding] on a persistent panel
 * wrapper `LNode`, shifting layout, drawing, clipping, and hit-testing cleanly without ever
 * remounting the panel's subtree.
 */
internal class PanelInsetModifier(
    outer: Modifier,
    private val insets: () -> Pair<Int, Int>,
) : Modifier(outer) {
    override fun applySelf(node: LNode, env: UiEnv) {
        val pad = node.addRelativeDynamicPadding()
        renderEffect({ insets() }) { (startPx, endPx), _ ->
            pad.set(startPx, 0, endPx, 0)
        }
    }
}

/**
 * Renders the active tab of a dynamic [TabSet] while keeping up to [TabSet.maxAlive] tabs mounted
 * dormant for instant switching (NAVIGATION-MOTION.md §6.4).
 *
 * @param tabSet Reactive [TabSet] managing open workspace tabs/documents.
 * @param modifier Modifier applied to the tab viewport container.
 * @param content Content builder mounted once per open tab entry.
 */
@Ui
public fun <K : Any, R : Any> TabSetHost(
    @Once tabSet: TabSet<K, R>,
    modifier: Modifier = Modifier,
    content: @Ui (key: @Once K, route: @Once R) -> Unit,
) {
    Box(modifier.fillMaxSize()) {
        tabSetHost(currentUiScope(), tabSet) { entry, scope ->
            invokeUi(
                {
                    val k = entry.key
                    val r = entry.route
                    content(k, r)
                },
                scope,
            )
        }
    }
}
