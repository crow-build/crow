package crow.router

import crow.runtime.BackStack
import crow.runtime.ModalRoute
import crow.runtime.Saver
import crow.signals.Read
import crow.signals.Signal
import crow.signals.signal
import crow.signals.untrack

/**
 * One entry of a router's stacks: a page, a tabs layout holding a stack per tab, or a URL no page
 * matched. These are the routes of the router's [BackStack]s, which are the app's to read
 * (ROUTING.md §8, Navigation 3's ownership model).
 */
public sealed class RouteNode

/** A page with its live route: path params fixed (its identity), query params updated in place. */
public open class PageNode
internal constructor(
    public val spec: RouteSpec<Route>,
    initial: Route,
) : RouteNode() {
    private val current: Signal<Route> = signal(initial)

    /** The page's route now (its query can change in place). Tracked. */
    public val route: Route
        get() = current.value

    internal val live: Read<Route>
        get() = current

    /**
     * The page's path params: two routes of one page with the same identity are the same screen.
     */
    public val identity: Any = spec.identity(initial)

    internal fun update(route: Route) {
        current.value = route
    }

    /** Whether its page's guard denies it now. Tracked. */
    internal fun isDenied(): Boolean = spec.config.guard?.invoke() == false

    override fun toString(): String = "PageNode(${untrack { current.value.url }})"
}

/**
 * A page shown over the one below it (a sheet, a dialog, a full-screen flow): `navHost` keeps the
 * one below showing.
 */
internal class ModalPageNode(spec: RouteSpec<Route>, initial: Route) :
    PageNode(spec, initial), ModalRoute

/** A tabs layout: the selected tab and one stack per tab, each with its own history. */
public class TabsNode
internal constructor(
    public val spec: TabsSpec,
    roots: List<RouteNode>,
    selected: Int,
) : RouteNode() {
    private val selectedTab = signal(selected)
    private val reselected = signal(0)

    /** The selected tab. Tracked. */
    public val selected: Int
        get() = selectedTab.value

    /** One stack per tab, each starting at the tab's root. */
    public val stacks: List<BackStack<RouteNode>> = roots.map { BackStack(it) }

    /**
     * How many times the selected tab was tapped again at its root (scroll to top on change).
     * Tracked.
     */
    public val reselections: Int
        get() = reselected.value

    /**
     * Selects tab [index]. Selecting the tab that's already selected pops it to its root, and at
     * the root counts a reselection (iOS and Material both do this).
     */
    public fun select(index: Int) {
        require(index in stacks.indices) { "No tab $index in ${spec.id}" }
        if (selectedTab.peek() != index) {
            selectedTab.value = index
            return
        }
        val stack = stacks[index]
        if (untrack { stack.canPop }) {
            val first = untrack { stack.entries.first().route }
            stack.popTo { it === first }
        } else {
            reselected.value = reselected.peek() + 1
        }
    }

    internal fun selectQuietly(index: Int) {
        selectedTab.value = index
    }

    override fun toString(): String = "TabsNode(${spec.id}, tab ${untrack { selectedTab.value }})"
}

/**
 * A URL no page matched (or a restored page that no longer exists): shown by the nearest
 * `_not_found`.
 */
public class NotFoundNode
internal constructor(public val url: String, public val spec: NotFoundSpec?) : RouteNode()

/** What a router-wide guard decides about a navigation. */
public sealed class NavDecision {
    /** Go ahead. */
    public data object Allow : NavDecision()

    /** Don't navigate. */
    public data object Cancel : NavDecision()

    /** Go to [to] instead (a sign-in page with the original route to return to). */
    public data class Redirect(public val to: Route) : NavDecision()
}

/**
 * What back does on a tab's root (ROUTING.md §7): go to the first tab first (Android), or leave
 * (iOS).
 */
public enum class TabsBack {
    InitialTab,
    None,
}

/**
 * The navigation state of an app with file routes: a root stack of [RouteNode]s, tabs layouts
 * holding a stack per tab, and the verbs that move through them by typed route. Shown by
 * `RouterHost`; saved across process death by it.
 *
 * ```
 * val router = Router(Routes.table, onDenied = { Routes.Login(next = it.url) })
 * router.push(Routes.Users.Id(5))          // what Link does
 * router.navigate(Routes.Feed)              // switch to the feed tab (popping it to its root)
 * router.updateQuery<Routes.Search.Index> { it.copy(q = "crow") }
 * ```
 *
 * `beforeEnter` sees every navigation (not back) with typed routes and may cancel or redirect it
 * (at most 8 redirects in a row). [ready] holds the first screen and deep links while it's false
 * (auth still loading). `onDenied` is where a page goes when its `guard` turns false.
 */
public class Router(
    public val table: RouteTable,
    public val tabsBack: TabsBack = TabsBack.InitialTab,
    public val ready: () -> Boolean = { true },
    private val beforeEnter: ((to: Route, from: Route?) -> NavDecision)? = null,
    private val onDenied: (denied: Route) -> Route = { table.initial },
    private val onRestoreError: ((Throwable) -> Unit)? = null,
) {
    /** The root stack. Its entries are pages, tabs layouts and not-found pages. */
    public val root: BackStack<RouteNode> = BackStack(placeholder)

    init {
        resetTo(table.initial)
    }

    /**
     * The route of the page showing (the deepest selected one), or null for a not-found page.
     * Tracked.
     */
    public val current: Route?
        get() {
            var stack = root
            while (true) {
                when (val n = stack.top.route) {
                    is TabsNode -> stack = n.stacks[n.selected]
                    is PageNode -> return n.route
                    is NotFoundNode -> return null
                }
            }
        }

    /** The node showing (the deepest selected page or not-found entry). Tracked. */
    public val currentNode: RouteNode
        get() {
            var stack = root
            while (true) {
                val n = stack.top.route
                if (n is TabsNode) stack = n.stacks[n.selected] else return n
            }
        }

    /** Whether [back] would do something. Tracked. */
    public val canGoBack: Boolean
        get() =
            focusPath().any { (stack, tabs) -> stack.canPop || (tabs != null && canLeaveTab(tabs)) }

    /** Pushes [route] (what `Link` does), unless it equals the route showing (a double tap). */
    public fun push(route: Route): Boolean = go(route, Verb.Push)

    /**
     * Goes to [route] the way a tab bar or a "home" button does: switches to its tab, shows the
     * tab's root if it's a tab root (popping the tab), updates the top in place if it's the same
     * screen, and otherwise pushes it.
     */
    public fun navigate(route: Route): Boolean = go(route, Verb.Navigate)

    /** Replaces the screen showing in [route]'s stack with [route]. */
    public fun replace(route: Route): Boolean = go(route, Verb.Replace)

    /**
     * Goes back one step: the deepest stack that can pop, then a tab back to the first
     * ([tabsBack]).
     */
    public fun back(): Boolean {
        for ((stack, tabs) in focusPath().asReversed()) {
            if (untrack { stack.canPop }) return stack.pop()
            if (tabs != null && canLeaveTab(tabs)) {
                tabs.selectQuietly(0)
                return true
            }
        }
        return false
    }

    /**
     * Pops the focused stack back to the topmost entry of [route]'s page with [route]'s identity;
     * false if there's none.
     */
    public fun popTo(route: Route): Boolean {
        val spec = table.specOf(route)
        val id = spec.identity(route)
        val stack = focusPath().last().first
        return stack.popTo { it is PageNode && it.spec === spec && it.identity == id }
    }

    /**
     * Closes every sheet, dialog and full-screen page on the root stack (the end of a modal flow).
     */
    public fun dismiss(): Boolean {
        val entries = untrack { root.entries }
        val first = entries.indexOfFirst { it.route is ModalPageNode }
        if (first <= 0) return false
        val below = entries[first - 1].route
        return root.popTo { it === below }
    }

    /**
     * Changes the focused page's query in place (no push, no remount): [update] gets its route,
     * which must be an [R], and returns the new one, which must have the same path params.
     */
    public inline fun <reified R : Route> updateQuery(noinline update: (R) -> R): Boolean =
        updateQuery(R::class.simpleName ?: "route") { r ->
            if (r is R) update(r) else null
        }

    @PublishedApi
    internal fun updateQuery(what: String, update: (Route) -> Route?): Boolean {
        val node = untrack { currentNode } as? PageNode ?: return false
        val next = update(untrack { node.route }) ?: return false
        require(node.spec.identity(next) == node.identity) {
            "updateQuery changed $what's path params; navigate to it instead"
        }
        node.update(next)
        return true
    }

    /**
     * Goes to [url] (a path with a query) from inside the app: any page. A URL no page matches
     * shows `_not_found`.
     */
    public fun navigate(url: String): Boolean {
        val route = table.match(url) ?: return showNotFound(url)
        return navigate(route)
    }

    /**
     * Opens an external deep link (`https://crow.app/users/5`, `crow://users/5`): only pages with
     * `deepLink = true`. [cold] (the app was just started for it) rebuilds the stacks as the app's
     * home, the tab's root, the page's `parent` chain and the page, so back goes somewhere
     * sensible; otherwise (a link while running, `onNewIntent`) it navigates. While [ready] is
     * false the link waits, and opens once it turns true (`RouterHost` calls [flushPending]).
     */
    public fun open(url: String, cold: Boolean = false): Boolean {
        if (!untrack { ready() }) {
            pending = url to cold
            return true
        }
        val route = table.match(url)
        if (route == null || !table.specOf(route).config.deepLink)
            return if (route == null) showNotFound(url) else false
        if (!cold) return navigate(route)
        val chain = ArrayList<Route>()
        var at: Route? = route
        var guard = 0
        while (at != null && guard++ < 16) {
            chain.add(0, at)
            val parent = table.specOf(at).config.parent
            at = parent?.invoke(at)
        }
        resetTo(table.initial)
        for (r in chain) {
            if (!go(r, Verb.Navigate)) return false
        }
        return true
    }

    private var pending: Pair<String, Boolean>? = null

    /** Opens a deep link that waited for [ready]. */
    public fun flushPending() {
        val (url, cold) = pending ?: return
        if (!untrack { ready() }) return
        pending = null
        open(url, cold)
    }

    // --- Internals ---------------------------------------------------------------------------

    private enum class Verb {
        Push,
        Navigate,
        Replace,
    }

    private fun go(target: Route, verb: Verb): Boolean {
        var route = target
        var hops = 0
        while (true) {
            val decision = beforeEnter?.invoke(route, untrack { current }) ?: NavDecision.Allow
            route =
                when (decision) {
                    NavDecision.Allow -> break
                    NavDecision.Cancel -> return false
                    is NavDecision.Redirect -> decision.to
                }
            check(++hops <= 8) {
                "beforeEnter redirected 8 times in a row (last to ${route.url}): a redirect loop?"
            }
        }
        val spec = table.specOf(route)
        if (spec.config.guard?.let { untrack { it() } } == false)
            return go(onDenied(route), Verb.Navigate)
        return place(route, verb)
    }

    /**
     * Puts [route] in its stack by [verb], without guards (the app's own initial screen uses it
     * directly).
     */
    private fun place(route: Route, verb: Verb): Boolean {
        val spec = table.specOf(route)
        val stack = stackFor(spec)
        val top = untrack { stack.top.route }
        when (verb) {
            Verb.Push -> {
                if (top is PageNode && top.spec === spec && untrack { top.route } == route)
                    return true // a double tap
                stack.push(nodeFor(route))
            }
            Verb.Navigate -> {
                // A stack's root (a tab's first screen, the app's home) is popped back to, as a
                // tab bar or a home button does; any other page is updated if it's on top, else
                // pushed (never popped back to: ROUTING.md §8.6).
                val bottom = untrack { stack.entries.first().route }
                when {
                    bottom is PageNode &&
                        bottom.spec === spec &&
                        bottom.identity == spec.identity(route) -> {
                        stack.popTo { it === bottom }
                        bottom.update(route)
                    }
                    top is PageNode && top.spec === spec && top.identity == spec.identity(route) ->
                        top.update(route)
                    else -> stack.push(nodeFor(route))
                }
            }
            Verb.Replace -> stack.replace(nodeFor(route))
        }
        return true
    }

    /**
     * The stack a page goes on, entering (or creating) the tabs on its chain and selecting its tab.
     */
    private fun stackFor(spec: RouteSpec<Route>): BackStack<RouteNode> {
        if (spec.config.modal || spec.config.stack == RouteStack.Root) return root
        if (spec.config.stack == RouteStack.ActiveTab) return focusPath().last().first
        var stack = root
        for (step in spec.chain) {
            val tabs = enterTabs(stack, step)
            tabs.selectQuietly(step.tab)
            stack = tabs.stacks[step.tab]
        }
        return stack
    }

    private fun enterTabs(stack: BackStack<RouteNode>, step: TabStep): TabsNode {
        val entries = untrack { stack.entries }
        val top = entries.last().route
        if (top is TabsNode && top.spec.id == step.tabs) return top
        // Going "home" to tabs from a page pushed over them pops back to them.
        val lower = entries.lastOrNull { (it.route as? TabsNode)?.spec?.id == step.tabs }?.route
        if (lower is TabsNode) {
            stack.popTo { it === lower }
            return lower
        }
        val node = newTabs(table.tabsOf(step), step.tab)
        stack.push(node)
        return node
    }

    private fun newTabs(spec: TabsSpec, selected: Int): TabsNode =
        TabsNode(spec, spec.tabs.map { nodeFor(it.root) }, selected)

    internal fun nodeFor(route: Route): PageNode {
        val spec = table.specOf(route)
        return if (spec.config.modal) ModalPageNode(spec, route) else PageNode(spec, route)
    }

    private fun showNotFound(url: String): Boolean {
        val spec = table.notFoundFor(url) ?: return false
        focusPath().last().first.push(NotFoundNode(url, spec))
        return true
    }

    /**
     * The selected stacks from the root down, each with the tabs node it belongs to (null for the
     * root).
     */
    internal fun focusPath(): List<Pair<BackStack<RouteNode>, TabsNode?>> {
        val out = ArrayList<Pair<BackStack<RouteNode>, TabsNode?>>()
        var stack = root
        var tabs: TabsNode? = null
        while (true) {
            out += stack to tabs
            val n = stack.top.route as? TabsNode ?: return out
            tabs = n
            stack = n.stacks[n.selected]
        }
    }

    private fun canLeaveTab(tabs: TabsNode): Boolean =
        tabsBack == TabsBack.InitialTab && tabs.selected != 0

    /** Rebuilds the root stack around [route]: its tabs (selected), and the page. */
    private fun resetTo(route: Route) {
        val spec = table.specOf(route)
        if (spec.chain.isEmpty() || spec.config.modal || spec.config.stack == RouteStack.Root) {
            root.set(listOf(nodeFor(route)))
            return
        }
        // Inside tabs: the root holds the outermost tabs node; place() fills in the rest.
        val step = spec.chain.first()
        root.set(listOf(newTabs(table.tabsOf(step), step.tab)))
        place(route, Verb.Navigate)
    }

    // --- Saving (ROUTING.md §8.12) ---------------------------------------------------------

    /** The stacks as savable values: entry ids, URLs, selected tabs, and the table's schema. */
    internal fun save(): Any = listOf(SAVE_VERSION, table.schema, saveStack(root))

    private fun saveStack(stack: BackStack<RouteNode>): Any = untrack { stack.saveState(nodeSaver) }

    private val nodeSaver: Saver<RouteNode> =
        Saver(
            save = { node ->
                when (node) {
                    is PageNode -> untrack { node.route.url }
                    is NotFoundNode -> listOf("404", node.url)
                    is TabsNode ->
                        listOf(
                            "tabs",
                            node.spec.id,
                            untrack { node.selected },
                            node.stacks.map { saveStack(it) },
                        )
                }
            },
            restore = { saved -> restoreNode(saved) ?: Dropped },
        )

    private fun restoreNode(saved: Any?): RouteNode? =
        try {
            when (saved) {
                is String -> table.match(saved)?.let { nodeFor(it) }
                is List<*> ->
                    when (saved.firstOrNull()) {
                        "404" ->
                            (saved.getOrNull(1) as? String)?.let {
                                NotFoundNode(it, table.notFoundFor(it))
                            }
                        "tabs" -> {
                            val spec = table.tabs[saved.getOrNull(1) as? String]
                            val selected = (saved.getOrNull(2) as? Number)?.toInt() ?: 0
                            val stacks = saved.getOrNull(3) as? List<*>
                            if (spec == null || stacks == null) {
                                null
                            } else {
                                val node = newTabs(spec, selected.coerceIn(0, spec.tabs.lastIndex))
                                for ((i, s) in stacks.withIndex()) if (i < node.stacks.size)
                                    restoreStack(node.stacks[i], s)
                                node
                            }
                        }
                        else -> null
                    }
                else -> null
            }
        } catch (t: Throwable) {
            onRestoreError?.invoke(t)
            null
        }

    /**
     * Restores a stack, dropping entries whose page is gone (the survivors keep their ids, so their
     * screens find their saved values); a stack left with nothing keeps its fresh root.
     */
    private fun restoreStack(stack: BackStack<RouteNode>, saved: Any?) {
        val fresh = untrack { stack.entries.first().route }
        if (!stack.restoreState(saved, nodeSaver, onRestoreError)) return
        if (!stack.retain { it.route !== Dropped }) stack.set(listOf(fresh))
    }

    /**
     * Restores what [save] returned; false (and nothing changed) if it's from another table or
     * format.
     */
    internal fun restore(saved: Any?): Boolean {
        val parts = saved as? List<*> ?: return false
        if (parts.getOrNull(0) != SAVE_VERSION) return false
        restoreStack(root, parts.getOrNull(2))
        return true
    }

    /**
     * Removes the entries whose page's guard is false; if the one showing was removed, goes to
     * [onDenied]'s route.
     */
    internal fun enforceGuards() {
        var deniedShowing: Route? = null
        val showing = untrack { currentNode }
        for (stack in untrack { allStacks() }) {
            val entries = untrack { stack.entries }
            val denied = entries.filter { e -> (e.route as? PageNode)?.isDenied() == true }
            if (denied.isEmpty()) continue
            if (denied.any { it.route === showing })
                deniedShowing = untrack { (showing as PageNode).route }
            if (!stack.retain { it !in denied })
                stack.set(
                    listOf(nodeFor(onDenied(untrack { (denied.last().route as PageNode).route })))
                )
        }
        deniedShowing?.let { navigate(onDenied(it)) }
    }

    /**
     * Whether any page in any stack is denied now (read by `RouterHost`, tracked, to prune them).
     */
    internal fun anyDenied(): Boolean =
        allStacks().any { s -> s.entries.any { (it.route as? PageNode)?.isDenied() == true } }

    /** The root stack and every tab stack (tracked: read inside untrack where that matters). */
    internal fun allStacks(): List<BackStack<RouteNode>> {
        val out = ArrayList<BackStack<RouteNode>>()
        fun walk(s: BackStack<RouteNode>) {
            out += s
            for (e in s.entries) (e.route as? TabsNode)?.stacks?.forEach(::walk)
        }
        walk(root)
        return out
    }

    private companion object {
        const val SAVE_VERSION = 1

        /** A restored entry whose page no longer exists (pruned right after restoring). */
        val Dropped: RouteNode = NotFoundNode("", null)

        /** The root stack's first entry before [resetTo] runs. */
        val placeholder: RouteNode = NotFoundNode("/", null)
    }
}
