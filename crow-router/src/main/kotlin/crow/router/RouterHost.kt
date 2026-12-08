package crow.router

import crow.runtime.BackLayer
import crow.runtime.BackStack
import crow.runtime.Errored
import crow.runtime.LocalAppHost
import crow.runtime.LocalBack
import crow.runtime.LocalBackLayer
import crow.runtime.LocalEntryScope
import crow.runtime.LocalNavTransition
import crow.runtime.LocalSavedKeyPrefix
import crow.runtime.LocalSavedState
import crow.runtime.NavTransition
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.runtime.currentUiScope
import crow.runtime.invokeUi
import crow.runtime.navHost
import crow.runtime.onBack
import crow.runtime.savedEntry
import crow.signals.Owner
import crow.signals.contextOf
import crow.signals.currentOwner
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.untrack

/** The router of the enclosing [RouterHost], or null outside one. */
public val LocalRouter: crow.signals.Context<Router?> = contextOf(null)

private val LocalRouteNode: crow.signals.Context<RouteNode?> = contextOf(null)

/**
 * The router of the enclosing [RouterHost]. Works while a screen mounts and inside core
 * owner-restoring handlers (such as `Modifier.clickable`, `Modifier.drawBehind`,
 * `Modifier.onKeyEvent`, and `onBack`). In coroutines or third-party callbacks that run without a
 * UI owner, capture it once at mount (`val router = router()`) and use that reference. Throws
 * outside a [RouterHost].
 */
public fun router(): Router =
    untrack { LocalRouter.current }
        ?: throw IllegalStateException(
            "router() found no RouterHost: call it while the screen mounts (val router = router()) and capture the reference for coroutines or unowned callbacks"
        )

/**
 * Whether the page calling it is the one showing (its tab selected, nothing pushed over it).
 * Tracked: a camera or a video pauses when it turns false.
 */
public fun isRouteFocused(): Boolean {
    val router = untrack { LocalRouter.current } ?: return true
    val node = untrack { LocalRouteNode.current } ?: return true
    return router.currentNode === node
}

/**
 * Shows [router]'s stacks (ROUTING.md §8): pages, tabs layouts with a stack per tab, not-found
 * pages, and sheets and dialogs over everything. Saves every stack (entry ids, routes, selected
 * tabs) under [key] across process death and restores them before anything mounts; holds the
 * screens until `router.ready()` (showing [splash]); drops the pages whose guard turns false.
 *
 * [present] draws a page shown as a sheet, a dialog or a full-screen flow (a design system's sheet
 * chrome); by default the page draws itself.
 *
 * Transitions: [transitionFor] picks one for a change between two routes, the screen below and the
 * screen above, so it can depend on the screen being left as well as the one arriving (a photo
 * flies into a viewer only from the grid that holds it). A pop asks with the same pair as the push,
 * so a screen leaves the way it came. When it returns null, the arriving page's `routeConfig {
 * transition }` applies, then [transition]. A tabs layout counts as the page its selected tab
 * shows.
 */
@Ui
public fun RouterHost(
    @Once router: Router,
    @Once key: String = "router",
    @Once transition: NavTransition? = LocalNavTransition.current,
    @Once transitionFor: ((below: Route?, above: Route) -> NavTransition?)? = null,
    @Once handleDeepLinks: Boolean = true,
    @Once splash: @Ui () -> Unit = {},
    @Once
    present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit = { _, content ->
        content()
    },
) {
    // Restore before anything mounts; then the registry asks for the stacks whenever the host
    // saves.
    val restored = savedEntry(key, priority = true) { router.save() }
    if (restored != null) router.restore(restored)
    val prefix = untrack { LocalSavedKeyPrefix.current }
    router.root.keepSavedValuesUnder(
        if (prefix.isEmpty()) key else "$prefix/$key",
        untrack { LocalSavedState.current },
    )
    if (handleDeepLinks) {
        val host = untrack { LocalAppHost.current }
        if (host != null) {
            var cold = true
            host.onDeepLink { uri ->
                router.open(uri, cold = cold)
                cold = false
            }
            cold = false
        }
    }
    // Guards are signals: when one turns false, its pages leave every stack.
    renderEffect({ router.anyDenied() }) { denied, _ -> if (denied) router.enforceGuards() }
    renderEffect({ router.ready() }) { ready, _ -> if (ready) router.flushPending() }
    val pick = RouteTransitions(transitionFor)
    LocalRouter(router) { RouterContent(router, transition, pick, splash, present) }
}

@Ui
private fun RouterContent(
    @Once router: Router,
    @Once transition: NavTransition?,
    @Once pick: RouteTransitions,
    @Once splash: @Ui () -> Unit,
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
) {
    if (router.ready()) {
        Wrap(router.table.wrap) { RouteStackHost(router, router.root, transition, pick, present) }
    } else {
        splash()
    }
}

@Ui
private fun RouteStackHost(
    @Once router: Router,
    @Once stack: BackStack<RouteNode>,
    @Once transition: NavTransition?,
    @Once pick: RouteTransitions,
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
) {
    // navHost, not NavHost: a DI host's per-entry scope (LocalEntryScope) wraps each page in
    // RoutePageBody, with its route; tabs layouts and not-found pages get none.
    navHost(currentUiScope(), stack, transition = transition, transitionFor = pick::between) {
        entry,
        scope ->
        invokeUi(
            {
                val node = entry.route
                LocalRouteNode(node) {
                    when (node) {
                        is PageNode -> RoutePage(router, node, present)
                        is NotFoundNode -> NotFoundPage(node)
                        is TabsNode -> RouteTabs(router, node, transition, pick, present)
                    }
                }
            },
            scope,
        )
    }
}

@Ui
private fun RoutePage(
    @Once router: Router,
    @Once node: PageNode,
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
) {
    val spec = node.spec
    val error = spec.error
    val presentation = spec.config.presentation
    if (presentation != Presentation.Push) {
        // The pages under a sheet stay visible, so they stay active, and a tab stack under it
        // registered its back handler after the root stack's: without a layer of its own, back
        // would pop that tab under the sheet instead of closing it. In a layer above the screens',
        // back closes this page first (its own content's handlers, registered later, still win).
        LocalBackLayer(BackLayer(MODAL_BACK_LAYER)) {
            if (untrack { LocalBack.current } != null)
                onBack { router.root.popTo(inclusive = true) { it === node } }
            Present(present, presentation) { RoutePageBody(node, error) }
        }
    } else {
        RoutePageBody(node, error)
    }
}

/**
 * How [RouterHost] picks a transition between two nodes of a stack: the host's `transitionFor` on
 * the routes they show, then the arriving page's `routeConfig { transition }`; null leaves the
 * host's default.
 */
private class RouteTransitions(
    private val transitionFor: ((below: Route?, above: Route) -> NavTransition?)?
) {
    fun between(below: RouteNode?, above: RouteNode): NavTransition? {
        if (transitionFor != null) {
            val aboveRoute = shownRoute(above)
            if (aboveRoute != null)
                transitionFor(below?.let(::shownRoute), aboveRoute)?.let {
                    return it
                }
        }
        return (above as? PageNode)?.spec?.config?.transition
    }

    /**
     * The route [node] shows: a page's own, a tabs layout's selected tab's top page; null when not
     * found.
     */
    private fun shownRoute(node: RouteNode): Route? = untrack {
        when (node) {
            is PageNode -> node.route
            is TabsNode -> shownRoute(node.stacks[node.selected].top.route)
            is NotFoundNode -> null
        }
    }
}

/**
 * Above the screens' handlers (no layer), below overlays the page opens (their orders count up from
 * here).
 */
private const val MODAL_BACK_LAYER = 1L

@Ui
private fun NotFoundPage(@Once node: NotFoundNode) {
    val spec = node.spec ?: return
    val url = node.url
    Mount { scope -> spec.render(url, scope) }
}

@Ui
private fun RoutePageBody(
    @Once node: PageNode,
    @Once error: ((error: Throwable, retry: () -> Unit, scope: UiScope) -> Unit)?,
) {
    // A DI host's per-entry scope (see LocalEntryScope) wraps the page and its error page, with the
    // route the page opened with: query changes in place don't rebuild what it made.
    val entryScope = untrack { LocalEntryScope.current }
    if (entryScope == null) PageBodyContent(node, error)
    else
        Mount { scope ->
            entryScope(untrack { node.route }, scope) { inner ->
                invokeUi({ PageBodyContent(node, error) }, inner)
            }
        }
}

@Ui
private fun PageBodyContent(
    @Once node: PageNode,
    @Once error: ((error: Throwable, retry: () -> Unit, scope: UiScope) -> Unit)?,
) {
    if (error != null) {
        Errored({ e, retry -> Mount { scope -> error(e, retry, scope) } }) {
            Mount { scope -> node.spec.render(node.live, scope) }
        }
    } else {
        Mount { scope -> node.spec.render(node.live, scope) }
    }
}

@Ui
private fun RouteTabs(
    @Once router: Router,
    @Once node: TabsNode,
    @Once transition: NavTransition?,
    @Once pick: RouteTransitions,
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
) {
    // Each tab's screens keep their saved values under this tabs entry (stable across process
    // death).
    val entryKey = untrack { LocalSavedKeyPrefix.current }
    val registry = untrack { LocalSavedState.current }
    for ((i, stack) in node.stacks.withIndex()) stack.keepSavedValuesUnder(
        "$entryKey/tab:${node.spec.tabs[i].name}",
        registry,
    )
    // Back on a tab's root goes to the first tab (Android), before leaving the tabs.
    onBack(
        enabled = {
            router.tabsBack == TabsBack.InitialTab &&
                node.selected != 0 &&
                !node.stacks[node.selected].canPop
        }
    ) {
        node.select(0)
    }
    val tabs =
        TabsScope(node) { scope ->
            invokeUi({ TabsContent(node, transition, pick, present) }, scope)
        }
    Mount { scope -> node.spec.render(tabs, scope) }
}

@Ui
private fun TabsContent(
    @Once node: TabsNode,
    @Once transition: NavTransition?,
    @Once pick: RouteTransitions,
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
) {
    val router = router()
    tabsHost(currentUiScope(), node) { i, scope ->
        invokeUi(
            {
                Wrap(node.spec.tabs[i].wrap) {
                    RouteStackHost(router, node.stacks[i], transition, pick, present)
                }
            },
            scope,
        )
    }
}

/**
 * What a `@TabsLayout` function gets: the tabs with their items and the selection. Show the
 * selected tab's stack with [SelectedTab]. Every tab visited stays mounted, dormant while another
 * is selected (its effects wait; it takes no layout, input, focus or accessibility), so switching
 * back is instant and keeps scroll positions.
 *
 * ```
 * @TabsLayout("feed", "search", "profile")
 * @Ui fun MainTabs(@Once tabs: TabsScope) {
 *     Column(Modifier.fillMaxSize()) {
 *         Box(Modifier.weight(1f)) { SelectedTab(tabs) }
 *         TabBar(tabs.tabs.map { it.title }, tabs.selected, tabs::select)
 *     }
 * }
 * ```
 */
public class TabsScope
internal constructor(
    private val node: TabsNode,
    internal val content: (UiScope) -> Unit,
) {
    /** The tabs, in order, with their items (title, icon, badge). */
    public val tabs: List<TabSpec>
        get() = node.spec.tabs

    /** The selected tab. Tracked. */
    public val selected: Int
        get() = node.selected

    /** Re-taps of the selected tab at its root (scroll to top when it changes). Tracked. */
    public val reselections: Int
        get() = node.reselections

    /** Selects a tab; the selected one pops to its root, or at its root counts a reselection. */
    public fun select(index: Int): Unit = node.select(index)
}

/** Shows the selected tab's stack, where a tabs layout puts its content. */
@Ui
public fun SelectedTab(@Once tabs: TabsScope) {
    Mount(tabs.content)
}

/**
 * Mounts tab [TabsNode.selected]'s content the first time it's selected and keeps it mounted,
 * dormant (owner inactive, region skipped) while another tab is selected.
 */
private fun tabsHost(scope: UiScope, node: TabsNode, mount: (index: Int, scope: UiScope) -> Unit) {
    val parent: Owner? = currentOwner()
    val region = scope.openRegion()
    val mounted = HashMap<Int, MountedTab>()
    renderEffect({ node.selected }) { selected, _ ->
        if (selected !in mounted) {
            val r = region.openChild()
            runWithOwner(parent) {
                root { dispose ->
                    mounted[selected] =
                        MountedTab(
                            r,
                            requireNotNull(currentOwner()) {
                                "root() runs its block under a new owner"
                            },
                            dispose,
                        )
                    mount(selected, r.scope)
                }
            }
        }
        for ((i, m) in mounted) {
            val active = i == selected
            m.region.setDormant(!active)
            m.owner.setActive(active)
        }
    }
    onCleanup {
        for (m in mounted.values) m.dispose()
        mounted.clear()
    }
}

private class MountedTab(val region: UiRegion, val owner: Owner, val dispose: () -> Unit)

/** Mounts UI kept in data (a generated table's page or layout) where it's called. */
@Ui
private fun Mount(@Once mount: (UiScope) -> Unit) {
    mount(currentUiScope())
}

@Ui
private fun Wrap(
    @Once wrap: ((content: (UiScope) -> Unit, scope: UiScope) -> Unit)?,
    @Once content: @Ui () -> Unit,
) {
    if (wrap == null) content()
    else Mount { scope -> wrap({ inner -> invokeUi(content, inner) }, scope) }
}

@Ui
private fun Present(
    @Once present: @Ui (presentation: Presentation, content: @Ui () -> Unit) -> Unit,
    @Once presentation: Presentation,
    @Once content: @Ui () -> Unit,
) {
    present(presentation, content)
}
