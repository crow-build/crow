package crow.router

import crow.runtime.UiScope
import crow.signals.Read
import kotlin.reflect.KClass

// File-based routing (docs/proposal/ROUTING.md §7). The `build.crow.routes` Gradle plugin generates
// a
// `Routes` object, a renderer per page and a [RouteTable] from `src/main/routes`; this file is
// the contract that generated code targets, and what hand-written tables use too.
//
// Pages, layouts and boundaries are stored as mount functions, `(…, scope: UiScope) -> Unit`, the
// convention `navHost` and `uiSwitch` use for UI kept in data: a generated table wraps each page
// call in `invokeUi({ UserScreen(…) }, scope)`. The compiler lowers `@Ui` lambdas passed to
// functions, not ones stored in class properties.

/**
 * A typed destination. Generated route classes implement it (`Routes.Users.Id(id = 5)`): their
 * properties are the page's parameters, path params first, query params as nullable fields that
 * mean "the page's default" when null.
 */
public interface Route {
    /**
     * The route as a URL path with its query (`/users/5?tab=likes`): what deep links and saved
     * state use.
     */
    public val url: String
}

/**
 * A page: what a route class means, how to read and write it as a URL, where it lives in the
 * navigator tree, and how to show it. Generated; written by hand only for tables without codegen.
 */
public class RouteSpec<R : Route>(
    /** The page's file, from the routes folder (`users/_id`): stable, shown in errors and tools. */
    public val id: String,
    /** The URL pattern: `/users/{id}`, `/docs/{path...}` for a catch-all. */
    public val pattern: String,
    /** The route class this page's routes are instances of. */
    public val type: KClass<R>,
    /** The tabs layouts (and tab in each) between the root stack and this page, outermost first. */
    public val chain: List<TabStep> = emptyList(),
    /** The page's `routeConfig` (presentation, stack, deep link, parent, guard, tags, tab item). */
    public val config: RouteConfig<R> = RouteConfig(),
    /** Mounts the `_error` page around it, if any: a render error shows it instead of crashing. */
    public val error: ((error: Throwable, retry: () -> Unit, scope: UiScope) -> Unit)? = null,
    /**
     * Builds the route from a matched URL's path params (by name, percent-decoded), its query, and
     * a catch-all's segments; null when a value doesn't parse (`abc` for a `Long`), so the URL
     * doesn't match this page.
     */
    public val decode:
        (path: Map<String, String>, query: Map<String, String>, rest: List<String>) -> R?,
    /**
     * What makes two routes of this page the same screen: its path params (ROUTING.md decision 3).
     * Navigating to a route with the same identity updates the screen's query in place.
     */
    public val identity: (R) -> Any,
    /**
     * Mounts the page for a live route into `scope`: its query params change in place (passed to
     * the page as props, so it updates without remounting); its path params never do.
     */
    public val render: (route: Read<R>, scope: UiScope) -> Unit,
) {
    internal val segments: List<Segment> = parsePattern(pattern)

    /**
     * Static segments, then params, then catch-alls: the more specific page wins a URL (Next.js's
     * order).
     */
    internal val rank: Int = segments.sumOf {
        when (it) {
            is Segment.Static -> 0
            is Segment.Param -> 1
            is Segment.Rest -> 1000
        }
    }

    override fun toString(): String = "RouteSpec($id, $pattern)"
}

/** How a page is shown (ROUTING.md §8.8). */
public enum class Presentation {
    /** Pushed onto its stack, covering the screen below. */
    Push,

    /**
     * Over everything (the tab bar too), the screen below still showing and live: a design system
     * draws it as a sheet.
     */
    Sheet,

    /** Over everything, as a dialog. */
    Dialog,

    /** Over everything, full screen (a flow: sign-in, a camera). */
    FullScreen,
}

/** Which stack a page is pushed onto (ROUTING.md §8.4). */
public enum class RouteStack {
    /** Its own: the stack of the tab its folder is in, or the root stack. */
    Own,

    /**
     * The tab showing when it's opened (a profile opened from any tab keeps the tab bar), or the
     * root stack outside tabs.
     */
    ActiveTab,

    /** The root stack, over any tabs. */
    Root,
}

/** A tab's item in its tab bar, from its root page's `routeConfig { tab { … } }`. */
public class TabItem {
    /** The label. */
    public var title: String? = null

    /**
     * The icon, in the design system's type (a `Symbol` for Lens and Material): the layout draws
     * it.
     */
    public var icon: Any? = null

    /** A badge read live (`{ unread().takeIf { it > 0 }?.toString() }`), or none. */
    public var badge: (() -> String?)? = null
}

/**
 * A page's settings (ROUTING.md §8.1): `val config = routeConfig<Routes.Users.Id> { … }` at the top
 * level of the page's file, found by the generator and evaluated at runtime, so any expression
 * works.
 */
public class RouteConfig<R : Route> {
    /**
     * How it's shown: pushed (the default), or over everything as a sheet, a dialog or a
     * full-screen flow.
     */
    public var presentation: Presentation = Presentation.Push

    /**
     * Which stack it's pushed onto; a presentation other than [Presentation.Push] always uses the
     * root stack.
     */
    public var stack: RouteStack = RouteStack.Own

    /** Whether external deep links (`Router.open`) may open it: opt-in (ROUTING.md decision 5). */
    public var deepLink: Boolean = false

    /**
     * The page under it when it's opened cold from a deep link (`/users/5/posts` → the user), or
     * none.
     */
    public var parent: ((R) -> Route?)? = null

    /**
     * Whether it may be shown, read live: when it turns false (a sign-out), its entries leave every
     * stack and, if it was showing, the router goes to `Router(onDenied)`'s route.
     */
    public var guard: (() -> Boolean)? = null

    /** Labels a router-wide guard can read (`"auth"`). */
    public var tags: Set<String> = emptySet()

    /**
     * Optional per-page transition overriding `RouterHost`'s default [crow.runtime.NavTransition].
     */
    public var transition: crow.runtime.NavTransition? = null

    internal var tab: TabItem? = null

    /** The page's item when it's a tab's root. */
    public fun tab(block: TabItem.() -> Unit) {
        tab = TabItem().apply(block)
    }

    internal val modal: Boolean
        get() = presentation != Presentation.Push
}

/**
 * A page's settings: see [RouteConfig]. Name the route class (`routeConfig<Routes.Settings> { … }`)
 * so [RouteConfig.parent] is typed.
 */
public fun <R : Route> routeConfig(block: RouteConfig<R>.() -> Unit): RouteConfig<R> =
    RouteConfig<R>().apply(block)

/** A step from a stack into a tabs layout: which layout, and which of its tabs. */
public data class TabStep(public val tabs: String, public val tab: Int)

/** A tabs layout (`@TabsLayout`): its tabs and how it draws them. */
public class TabsSpec(
    /** The layout's folder (`_group_tabs`). */
    public val id: String,
    /** The tabs, in order. */
    public val tabs: List<TabSpec>,
    /** The tabs layout this one sits in, if any (tabs inside a tab). */
    public val chain: List<TabStep> = emptyList(),
    /** Mounts the layout: the tab bar, and the selected tab where it calls `SelectedTab(tabs)`. */
    public val render: (tabs: TabsScope, scope: UiScope) -> Unit,
)

/**
 * One tab: its first screen, and a wrapper layout around its stack (a `_layout` in the tab's
 * folder).
 */
public class TabSpec(
    /** The tab's segment (`feed`). */
    public val name: String,
    /** The route the tab starts at (its page, or its folder's `index`). */
    public val root: Route,
    /** Mounts a wrapper around the tab's stack (a `_layout` in the tab's folder), if any. */
    public val wrap: ((content: (UiScope) -> Unit, scope: UiScope) -> Unit)? = null,
) {
    /** Its item (title, icon, badge), from the root page's `routeConfig`; set by [RouteTable]. */
    public var item: TabItem = TabItem()
        internal set

    /**
     * Display label for this tab: [TabItem.title] when configured in `routeConfig { tab { … } }`,
     * or [name] otherwise.
     */
    public val title: String
        get() = item.title ?: name
}

/** A `_not_found` page: shown for URLs under [prefix] that match no page. */
public class NotFoundSpec(
    /** The folder it covers (`/` for the whole app, `/users` under it). */
    public val prefix: String,
    /** Mounts the page for the URL that matched nothing. */
    public val render: (url: String, scope: UiScope) -> Unit,
)

/**
 * Every page of an app, matched by URL (`match`) or by route (`specOf`). Generated as
 * `Routes.table`.
 */
public class RouteTable(
    pages: List<RouteSpec<*>>,
    tabs: List<TabsSpec> = emptyList(),
    notFound: List<NotFoundSpec> = emptyList(),
    /** Where the app starts: the root `index` page, or the first tab's root. */
    public val initial: Route,
    /** Mounts the root `_layout` (a wrapper around the whole app: a theme), if any. */
    public val wrap: ((content: (UiScope) -> Unit, scope: UiScope) -> Unit)? = null,
) {
    public val pages: List<RouteSpec<*>> = pages.sortedBy { it.rank }
    public val tabs: Map<String, TabsSpec> = tabs.associateBy { it.id }
    private val notFoundPages = notFound.sortedByDescending { it.prefix.length }
    private val byType: Map<KClass<*>, RouteSpec<*>> = pages.associateBy { it.type }
    private val allTabs = tabs
    private val allNotFound = notFound

    /**
     * A fingerprint of the pages' URLs, saved with the stacks: restored state from a table that
     * changed (an app update) is checked entry by entry instead of trusted.
     */
    public val schema: String = this.pages.joinToString("|") { it.pattern }.hashCode().toString(16)

    /**
     * This table with [other]'s pages, tabs and not-found pages (a feature module's routes, mounted
     * into the app's): this table's initial route and root layout are kept.
     */
    public operator fun plus(other: RouteTable): RouteTable =
        RouteTable(
            pages + other.pages,
            allTabs + other.allTabs,
            allNotFound + other.allNotFound,
            initial,
            wrap,
        )

    init {
        for (t in tabs) for (tab in t.tabs) {
            byType[tab.root::class]?.config?.tab?.let { tab.item = it }
        }
        val clash = pages.groupBy { it.pattern }.filter { it.value.size > 1 }
        require(clash.isEmpty()) {
            "Two pages share a URL: " +
                clash.entries.joinToString { (p, s) -> "$p (${s.joinToString { it.id }})" }
        }
        for (p in pages) for (step in p.chain) require(step.tabs in this.tabs) {
            "${p.id} is in tabs layout ${step.tabs}, which isn't in the table"
        }
    }

    /** The page [route] belongs to. Throws for a route class that isn't in this table. */
    @Suppress("UNCHECKED_CAST") // byType maps each class to its own spec
    public fun <R : Route> specOf(route: R): RouteSpec<R> =
        byType[route::class] as RouteSpec<R>?
            ?: throw IllegalArgumentException(
                "${route::class.simpleName} isn't a page of this app's routes"
            )

    /** The route [url] (a path with an optional query) names, or null if no page matches it. */
    public fun match(url: String): Route? {
        val (path, query) = splitUrl(url)
        val parts = path.split('/').filter { it.isNotEmpty() }.map(::percentDecode)
        val q = parseQuery(query)
        for (spec in pages) {
            val m = spec.segments.matchParts(parts) ?: continue
            spec.decode(m.first, q, m.second)?.let {
                return it
            }
        }
        return null
    }

    /** The `_not_found` page covering [url], if any. */
    public fun notFoundFor(url: String): NotFoundSpec? {
        val path = splitUrl(url).first.trimEnd('/').ifEmpty { "/" }
        return notFoundPages.firstOrNull {
            path == it.prefix || it.prefix == "/" || path.startsWith(it.prefix.trimEnd('/') + "/")
        }
    }

    /** The tabs layout [step] names. */
    public fun tabsOf(step: TabStep): TabsSpec = tabs.getValue(step.tabs)
}

internal sealed class Segment {
    data class Static(val text: String) : Segment()

    data class Param(val name: String) : Segment()

    data class Rest(val name: String) : Segment()
}

internal fun parsePattern(pattern: String): List<Segment> {
    require(pattern.startsWith("/")) { "A route pattern starts with /: $pattern" }
    val parts = pattern.split('/').filter { it.isNotEmpty() }
    return parts.mapIndexed { i, p ->
        when {
            p.startsWith("{") && p.endsWith("...}") -> {
                require(i == parts.lastIndex) { "A catch-all must be last: $pattern" }
                Segment.Rest(p.substring(1, p.length - 4))
            }
            p.startsWith("{") && p.endsWith("}") -> Segment.Param(p.substring(1, p.length - 1))
            else -> Segment.Static(p)
        }
    }
}

/**
 * Matches URL path [parts] against these segments: path params by name, and a catch-all's parts.
 */
private fun List<Segment>.matchParts(
    parts: List<String>
): Pair<Map<String, String>, List<String>>? {
    val params = HashMap<String, String>()
    for ((i, seg) in withIndex()) {
        when (seg) {
            is Segment.Rest -> return params to parts.drop(i)
            is Segment.Static -> if (parts.getOrNull(i) != seg.text) return null
            is Segment.Param -> params[seg.name] = parts.getOrNull(i) ?: return null
        }
    }
    return if (parts.size == size) params to emptyList() else null
}

internal fun splitUrl(url: String): Pair<String, String> {
    // A full URI keeps its path and query: https://crow.app/users/5 is /users/5, and for a
    // custom scheme the "host" is the first segment (crow://users/5 is /users/5, as apps mean it).
    var u = url.substringBefore('#')
    val scheme = u.indexOf("://")
    if (scheme >= 0) {
        val name = u.substring(0, scheme).lowercase()
        val rest = u.substring(scheme + 3)
        u =
            if (name == "http" || name == "https")
                rest.indexOf('/').let { if (it < 0) "/" else rest.substring(it) }
            else "/$rest"
    }
    val q = u.indexOf('?')
    return if (q < 0) u to "" else u.substring(0, q) to u.substring(q + 1)
}

private fun parseQuery(query: String): Map<String, String> {
    if (query.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val k = percentDecode(if (eq < 0) pair else pair.substring(0, eq), plusIsSpace = true)
        out[k] = if (eq < 0) "" else percentDecode(pair.substring(eq + 1), plusIsSpace = true)
    }
    return out
}

/**
 * Builds a URL from a [pattern], its path [params] (percent-encoded here) and [query] pairs (null
 * values left out): what generated `Route.url` getters call. Path params and catch-all parts must
 * not be empty (a URL can't carry an empty segment); a query value may be.
 */
public fun buildUrl(
    pattern: String,
    params: Map<String, String> = emptyMap(),
    rest: List<String> = emptyList(),
    query: List<Pair<String, String?>> = emptyList(),
): String {
    val sb = StringBuilder()
    for (seg in parsePattern(pattern)) {
        when (seg) {
            is Segment.Static -> sb.append('/').append(seg.text)
            is Segment.Param -> {
                val v = params.getValue(seg.name)
                require(v.isNotEmpty()) {
                    "Path param ${seg.name} of $pattern is empty: a URL can't carry an empty segment"
                }
                sb.append('/').append(percentEncode(v))
            }
            is Segment.Rest ->
                for (r in rest) {
                    require(r.isNotEmpty()) {
                        "A part of catch-all ${seg.name} of $pattern is empty: a URL can't carry an empty segment"
                    }
                    sb.append('/').append(percentEncode(r))
                }
        }
    }
    if (sb.isEmpty()) sb.append('/')
    var first = true
    for ((k, v) in query) {
        if (v == null) continue
        sb.append(if (first) '?' else '&')
            .append(percentEncode(k))
            .append('=')
            .append(percentEncode(v))
        first = false
    }
    return sb.toString()
}

private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
private const val HEX = "0123456789ABCDEF"

/** Percent-encodes [s] as UTF-8, leaving RFC 3986's unreserved characters as they are. */
public fun percentEncode(s: String): String {
    if (s.all { it in UNRESERVED }) return s
    val sb = StringBuilder()
    for (b in s.encodeToByteArray()) {
        val c = (b.toInt() and 0xFF)
        if (c < 0x80 && c.toChar() in UNRESERVED) sb.append(c.toChar())
        else sb.append('%').append(HEX[c shr 4]).append(HEX[c and 0xF])
    }
    return sb.toString()
}

/**
 * Decodes percent-encoded UTF-8 (and `+` as a space in a query); malformed escapes stay as they
 * are.
 */
public fun percentDecode(s: String, plusIsSpace: Boolean = false): String {
    if ('%' !in s && !(plusIsSpace && '+' in s)) return s
    val bytes = ArrayList<Byte>(s.length)
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c == '%' && i + 2 <= s.lastIndex) {
            val hi = HEX.indexOf(s[i + 1].uppercaseChar())
            val lo = HEX.indexOf(s[i + 2].uppercaseChar())
            if (hi >= 0 && lo >= 0) {
                bytes += ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        val piece = if (c == '+' && plusIsSpace) " " else c.toString()
        for (b in piece.encodeToByteArray()) bytes += b
        i++
    }
    return bytes.toByteArray().decodeToString()
}

/** Typed URL values for generated decoders and encoders: null when a value doesn't parse. */
public object RouteCodec {
    public fun int(v: String?): Int? = v?.toIntOrNull()

    public fun long(v: String?): Long? = v?.toLongOrNull()

    public fun float(v: String?): Float? = v?.toFloatOrNull()?.takeIf { it.isFinite() }

    public fun double(v: String?): Double? = v?.toDoubleOrNull()?.takeIf { it.isFinite() }

    public fun boolean(v: String?): Boolean? =
        when (v?.lowercase()) {
            "true",
            "1",
            "" -> true
            "false",
            "0" -> false
            else -> null
        }

    /** An enum entry by name, any case (`likes` or `Likes` for `Likes`). */
    public inline fun <reified E : Enum<E>> enum(v: String?): E? = v?.let { s ->
        enumValues<E>().firstOrNull { it.name.equals(s, ignoreCase = true) }
    }

    /** An enum entry as it appears in URLs: its name in lowercase. */
    public fun <E : Enum<E>> enumText(e: E?): String? = e?.name?.lowercase()
}
