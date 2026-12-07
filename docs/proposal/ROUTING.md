# Design: file-based routing

Status: **v1 built** (2026-11-23, §9); reviewed twice by Gemini (2026-11-23): the decisions in §6 and §8 are binding. Requested by the owner: "an awesome file-based routing like all web frameworks".

## 1. Prior art

| | Strength | Trade-offs for Crow |
|---|---|---|
| **Next.js App Router** | Folders are URLs; `layout`, `loading`, `error`, `not-found` files; route groups `(x)`; parallel (`@slot`) and intercepting (`(.)x`) routes for modals over lists | Web-only; typed links are experimental and params arrive as strings |
| **Expo Router** | The same model on mobile: stacks, tabs and drawers as layouts, deep links for free, typed routes via generated `.d.ts` | Types are generated text checked late; params are strings to parse; state and transitions are React Navigation's; layouts re-render |
| **TanStack Router** | Strong type safety (params and search params validated by schemas), loaders with caching, preloading on intent | Web-only; file routes rely on a separate codegen/dev-server step |
| **SvelteKit / Remix** | Loaders and actions colocated with the page; nested layouts | Web-only, string params |
| **Compose Navigation** (type-safe, 2.8+) | Routes are `@Serializable` classes | Code-registered `NavHost` graph rather than folder conventions; deep links registered per destination; no built-in layout/loader/error file conventions |

**Ours:** the folder tree *is* the navigation graph, inspired by Next.js App Router, Expo Router, and TanStack Router, with compile-time Kotlin parameter checking: a page's parameters are its function parameters (`Routes.Users.Id(id = 5)`, not `"/users/5"`), with deep links, saved state, back, transitions, loaders, loading and error boundaries derived from the files.

## 2. The convention

Pages live in a source folder, `src/main/routes/` (a normal Kotlin source set, so the IDE, refactoring and hot reload all work). The file path is the route:

```
src/main/routes/
  _layout.kt                 → root layout (a stack by default)
  index.kt                   → /
  settings.kt                → /settings
  (tabs)/_layout.kt          → a tab bar around its children; "(tabs)" adds no path segment
  (tabs)/feed.kt             → /feed
  (tabs)/profile.kt          → /profile
  users/[id].kt              → /users/{id}
  users/[id]/posts.kt        → /users/{id}/posts
  docs/[...path].kt          → /docs/** (catch-all, `path: List<String>`)
  @modal/photo/[id].kt       → a parallel slot: /photo/{id} shown as a modal over the current page
  _not-found.kt, _error.kt, _loading.kt   → per folder, inherited downward
```

A page is one `@Ui` function annotated `@Page`; its parameters are the route's:

```kotlin
// src/main/routes/users/[id].kt
@Page
@Ui
fun UserScreen(id: Long, tab: ProfileTab = ProfileTab.Posts) {   // `id` from the path, `tab` from the query
    val user = userQuery(id)
    …
    Link(Routes.Users.Id.Posts(id)) { Text("All posts") }       // typed, checked at compile time
}

val transition = SharedAxis.Z            // optional file-level settings, read by the plugin
val deepLinks = listOf("https://crow.app/u/{id}")
```

- **Params are typed by the function:** `Int`, `Long`, `String`, `Boolean`, enums, value classes, `List<T>` for catch-alls, and any `@Serializable` type for query params. A path segment without a matching parameter, or a parameter without a default that the path doesn't provide, is a **compile error pointing at the file**. Defaults make query params optional.
- **Layouts** (`_layout.kt`) are `@Layout @Ui fun TabsLayout(content: @Ui () -> Unit)` with a navigator kind: `Stack` (default), `Tabs(…)`, `Drawer(…)`, `Split` (list-detail on wide windows). Each layout keeps its own back stack (tabs keep their own histories, like iOS), and the scaffold's adaptive navigation reads the tab layout's items, so a `(tabs)` folder becomes a bottom bar on phones and a rail on tablets with no extra code.
- **Loaders:** `suspend fun load(id: Long): User` next to the page runs before the page shows (on a `crow-query` cache, so it's deduped and revalidated), is **preloaded** when a `Link` is pressed down or scrolled into view, and its result reaches the page as a parameter (`fun UserScreen(id: Long, user: User)`). With a loader, the page never shows a spinner for data it needs to render.
- **Boundaries by file:** `_loading.kt` wraps the folder's pages in `Loading(fallback)`, `_error.kt` in `ErrorBoundary`, `_not-found.kt` catches unmatched deep links under it.
- **Modals and intercepted routes:** an `@modal` slot renders over the page that opened it (a photo grid opening `/photo/3` as a sheet with a shared-element flight), while the same URL opened cold (a deep link) shows the full page, as Next.js's intercepting routes do.

## 3. What gets generated (compile time, no runtime reflection)

The Gradle plugin (`build.crow`) scans `src/main/routes`, and the compiler plugin checks and lowers what it finds:

1. **A typed route tree:** `sealed interface Route` with a data class per page (`Routes.Users.Id(val id: Long, val tab: ProfileTab = …)`), nested by folder, plus `Routes.root`.
2. **The navigation graph:** layouts and pages wired into `NavHost`s (the existing router, back stacks and transitions), with per-route transitions from the file settings and predictive back everywhere.
3. **Saved state:** routes are serializable (generated encoders), so the whole stack, across tabs, survives process death with no `RouteSaver`.
4. **Deep links:** a matcher for every route (`/users/{id}` parses `id` as a `Long`, rejecting `abc` to `_not-found`), plus the manifest `intent-filter`s and the `assetlinks.json` for App Links, generated by the Gradle plugin from the paths and `deepLinks` lists.
5. **Typed navigation everywhere:** `navigate(Routes.Users.Id(5))`, `Link(route) { }`, `replace`, `popTo<Routes.Feed>()`, results (`navigateForResult(Routes.Pick) : Photo`), and `currentRoute` as a signal.
6. **Tooling:** `crow inspect` shows the route tree and the live stack; renaming a file renames its route class (an IDE quick-fix updates call sites); hot reload picks up new pages.

## 4. Why it beats the alternatives

- **Correct by construction:** every link, deep link and parameter is checked by the compiler. TanStack checks types in TypeScript but parses strings at runtime; Expo generates declarations; Next has no typed params.
- **No registration at all**, unlike Compose Navigation, while still being plain Kotlin functions you can call and test (`headless { UserScreen(id = 5) }`).
- **Mobile-native layouts:** tabs with separate histories, adaptive bar/rail/drawer, list-detail panes, sheets as routes, predictive back, shared-element transitions per route, all from folders.
- **Data before pixels:** loaders with preloading on press, and deduplicated caches, so navigating feels instant.
- **Survives process death** for free, which no web router has to solve and Compose Navigation solves only for serializable arguments.

## 5. Open questions for review

1. `src/main/routes` as its own source set, or a package (`app.routes`) in `src/main/kotlin`? Proposal: its own source set (the path is the route; no package clutter), with an opt-in package mode for multi-module apps.
2. Feature modules: each module contributes a subtree (`:feature-users` mounts at `/users`)? Proposal: yes, through a `routes { mount(":feature-users", at = "users") }` Gradle block.
3. Should the explicit API (hand-written `NavHost`) stay first-class? Proposal: yes; file routing generates exactly that code, so the two mix.

## 6. Maintainer's self-review (Gemini's review pending)

Gemini couldn't be reached on 2026-11-22 (the agy CLI returned "User location is not supported"); its review replaces this section when it can run. My own pass:

1. **Process death and stale deep links:** a restored stack may hold a route whose file was deleted in an update. The generated decoder must map unknown routes to `_not-found` instead of crashing, and route classes need a schema version.
2. **Parameter types must be URL-safe both ways:** every param type gets a generated encoder and decoder; `@Serializable` query params encode as compact JSON in one query key. Path params are limited to scalars and value classes (no objects in paths).
3. **Loaders and process death:** a page restored after process death runs its loader again (cache permitting) behind `_loading`; loaders never receive non-serializable inputs.
4. **Answers:** (1) its own source set, as proposed; (2) feature modules mount subtrees, as proposed, with collisions reported at build time; (3) hand-written `NavHost`s stay first-class.

## Decisions after review (Gemini, 2026-11-23)

Binding, superseding §2–§3 where they differ:
1. Routes are generated by a **Gradle codegen step** into ordinary sources (not discovered by the compiler plugin from the filesystem), so the IDE indexes, autocompletes and renames them; the compiler plugin only checks.
2. **Kotlin-legal file and folder names**: `_id.kt` for `[id]`, `__path.kt` for `[...path]`, `_group_tabs/` for `(tabs)`, `_slot_modal/` for `@modal`, or `@Page(path = "…")` overrides.
3. **Path params are identity** (a new path is a new screen instance); **query params are signals** that update the same screen in place.
4. **Results survive process death**: a result registry keyed by request, saved with the stack and observed reactively, not a `suspend` return value.
5. **Deep links are opt-in** (`@DeepLink`), with explicit parent synthesis for cold deep links; `assetlinks.json` is documented as needing the Play signing certificate.
6. **Guards and redirects** (`beforeEnter`), **pending thresholds** (`pendingMs`, `pendingMinMs`) against loading flashes, route schema versions with unknown restored routes going to `_not-found`.
7. The **back stack is a first-class signal list** (Navigation 3's ownership model) that file routing compiles down to; feature modules publish small route-contract modules so siblings link without depending on each other's UI.
8. Per-file settings are typed builders evaluated at runtime (`val route = routeConfig { transition = … }`), not arbitrary `val`s read at compile time.

## 7. Implementation plan v1 (2026-11-23, for Gemini's second review)

What gets built now, within the binding decisions above.

**Files.** `src/main/routes/` is a Kotlin source set; a file's `package` line is its own (folders are only the URL). Names, all Kotlin-legal:

| File or folder | Route |
|---|---|
| `index.kt` | the folder's path |
| `settings.kt`, `user_settings.kt` | `/settings`, `/user-settings` (inner `_` → `-`) |
| `_id.kt`, folder `_id/` | `/{id}` |
| `__path.kt` | `/**` (catch-all, `path: List<String>`) |
| folder `_group_tabs/` | no segment (a group, usually with a tabs layout) |
| `_layout.kt` | the folder's layout |
| `_not_found.kt` | unmatched URLs at or under its folder |

A page is one `@Page @Ui fun` per file. A layout is `@Layout` (a wrapper around every page under the folder, e.g. a theme) or `@TabsLayout("feed", "search", "profile")` (tabs over the named child segments, in that order; each tab's root is its `.kt` page or its folder's `index.kt`).

**Parameters.** A page parameter whose name is a path segment's (`_id` → `id`) is a **path param**: identity. Every other parameter is a **query param** and must have a default (or be nullable, defaulting to null). Types: `String`, `Int`, `Long`, `Float`, `Double`, `Boolean`, enums, `List<String>` for catch-alls. A page that asks for a missing path param, or a path param the page doesn't declare, fails the build at the file and line.

**Generated (Gradle task `generateRoutes`, plugin `crow.routes` in a new included build `build-logic`).**
- `object Routes`, nested by folder: a `data class` per page with its path params and its query params as nullable fields defaulting to null ("the page's default"), so `Routes.Users.Id(5)` and `Routes.Users.Id(5, tab = ProfileTab.Likes)` both type-check. Each implements `Route` with `url` (`/users/5?tab=likes`).
- One renderer per page, generated in the page's package with the page file's imports (so the page's default expressions resolve): path params read once (`@Once`), **query params passed as live props**, so a query change re-renders in place without remounting (decision 3 falls out of Crow's prop model).
- `RouteTable`: per page its URL pattern, its navigator chain, its wrapper layouts, `modal`, `deepLink`, `tags`; a matcher (static segments beat params beat catch-alls, like Next); typed decoders (`/users/abc` for a `Long` id doesn't match).
- With `crowRoutes { deepLinks { activity = "…"; hosts("https://crow.app"); scheme("crow") } }`: an `<intent-filter>` manifest overlay for `@Page(deepLink = true)` pages only (decision 5).

**Runtime (`crow.router`, pure JVM).**
- **State is data the app owns** (decision 7): a root `BackStack` whose entries are page nodes or tabs nodes; a tabs node holds the selected tab (a signal) and one `BackStack` per tab (each tab keeps its own history, as on iOS). `router.root`, `router.current` (the focused route, a signal), and every stack are public.
- **Navigation:** `navigate(route)` walks the route's navigator chain: at each stack it reuses the tabs node on top (or pops back to one lower down, or pushes a new one), selects the tab, and at the last stack pops back to an entry with the same identity if there is one (updating its query in place) or pushes. `push` always pushes; `replace`, `back`, `popToRoot`; `navigate(url)` for internal strings; `open(uri)` for external deep links (only `deepLink` pages).
- **Back:** inner stacks first (navHost's nested back handlers); a tab at its root goes back to the first tab, then out (`TabsBack.InitialTab`, or `None` for iOS behavior).
- **Guards** (decision 6): `Router(beforeEnter = { from, to -> to.redirectIf(…) })` sees typed routes and their `tags`; it can allow, redirect (`Routes.Login(next = to.url)`) or cancel.
- **Not found:** unmatched URLs, and restored routes that no longer exist after an app update, go to the nearest `_not_found` page.
- **Cold deep links** synthesize the stack from the URL's ancestors that are pages (`/users/5/posts` gets `/`, `/users/5` under it) and the tab chain.
- **Process death:** the whole tree (every stack, the selected tabs, the query of every entry) is saved as URLs, as one priority key, and restored before anything mounts; screens' own saved values keep their entry ids.
- **Rendering:** `RouterHost(router)` shows the root stack with `navHost`; a tabs node calls its layout function with a `TabsScope` (`tabs`, `selected`, `select(i)`, `Content()`), and `Content()` keeps every visited tab mounted (dormant when not selected), so switching tabs is instant and keeps scroll positions.
- `Link(route) { … }` (in `crow-ui`: a click target with link semantics).

**Deferred (v2):** loaders with preload-on-press and `pendingMs` (today's `navHost` hold already shows a pushed screen once its data is ready, up to 150 ms); parallel slots and intercepted routes (v1 has `@Page(modal = true)`); cross-module route contracts; the compiler-plugin checks; IDE quick-fixes; results across stacks (today's `resultLauncher` works within a stack).

## 8. Decisions after the second review (Gemini, 2026-11-23)

Binding for v1, superseding §7 where they differ:

1. **`routeConfig { }` per page** (decision 8 restored): a top-level `val config = routeConfig { … }` in the page file, evaluated at runtime, carries `presentation` (`Push`, `Sheet`, `Dialog`, `FullScreen`), `stack` (`Own`, `ActiveTab`, `Root`), `deepLink`, `parent` (a typed function giving the cold-link parent), `guard`, `tags` and `tab { title; icon; badge }`. `@Page` keeps only `path = "…"` (an override).
2. **Defaults live on the route classes:** a query param's default must be a literal, a constant or an enum entry (checked by the generator), copied with fully qualified names onto the generated field. No null-means-default.
3. **One grammar:** `_name` is a param, `__name` a catch-all, `_group_name` a group, and `_layout`, `_not_found`, `_error` are reserved (no param may use those names or start with `group_`); inner `_` in a static name becomes `-`. A folder is an `object` namespace and its `index.kt` is `Index` (`Routes.Users.Index`, `Routes.Users.Id.Posts`); a page file next to a folder of the same name is an error ("move it to index.kt"). `Route` stays an open interface; `RouteTable`s merge with `+` (feature modules, v2).
4. **Shared routes:** `stack = ActiveTab` pushes a page onto whichever tab is showing, keeping the tab bar.
5. **Tabs:** typed tab items from each tab root's `routeConfig` (title, icon, a reactive badge); re-tapping the selected tab pops it to its root, and at the root bumps `reselections` (scroll to top).
6. **Verbs:** `push` (what `Link` does) ignores a push equal to the top (double taps); `navigate` switches tabs and reuses an equal top; `popTo`, `replace`, `dismiss` (all modals) are explicit; `updateQuery<R> { it.copy(…) }` changes the focused page's query in place.
7. **Reactive guards:** a page's `guard` is a signal read: when it turns false, the page's entries leave every stack and, if it was showing, the router goes to `Router(onDenied = …)`'s redirect. `Router(ready = { … })` holds the first screen and deep links until it's true. Redirects stop after 8 hops.
8. **Presentations:** non-`Push` pages go on the root stack (over the tab bar) as `ModalRoute`s, the page below stays live; `RouterHost(present = …)` lets a skin draw sheets and dialogs (v2 adds a split scene the same way).
9. **Dormancy, as `navHost` already does it:** a tab that isn't selected keeps its screens mounted with their owners inactive (effects wait), out of layout, input, focus and TalkBack; `isRouteFocused()` tells a screen whether it's the one showing.
10. **Predictive back:** the back handlers' `enabled` are signals already (the host tells the system when nothing will handle back, so back-to-home previews).
11. **Deep links:** cold links get `[home] + tab root + explicit parent chain + target`; warm links (`onNewIntent`) navigate; `scheme://host/path` normalizes to `/host/path` for custom schemes and `/path` for http(s); manifest filters are separate per scheme, `autoVerify` only on https.
12. **Process death:** stacks are saved with their entry ids (as `BackStack.saveState` does) and a table schema; restored entries whose page no longer exists are dropped (a tab whose root is gone falls back to its new root; a top that's gone shows `_not_found`). `_error.kt` wraps the pages under it in an error boundary.

Not taken: the Kotlin compiler's parser for the generator. It costs a 60 MB dependency tied to Gradle's embedded Kotlin version; the generator reads only package, imports, annotations, one function signature and one `val` name, with a real tokenizer (comments, strings, nested brackets) and tests over multiline and commented signatures.

## 9. What v1 is (2026-11-23)

Built as §7–§8 say, with these specifics and deviations:

- **Modules.** `crow-router` (pure JVM): `Route`, `RouteSpec`/`RouteTable`/`TabsSpec`, `routeConfig`, `Router` (state and verbs), `RouterHost`, `TabsScope`/`SelectedTab`, `@Page`/`@Layout`/`@TabsLayout`. `crow-ui`: `Link(route)` (role `ROLE_LINK`, announced as a link). `build-logic`: the `crow.routes` Gradle plugin (`crowRoutes { packageName = … }`), which adds `src/main/routes` to the Kotlin sources and generates `Routes.kt` (route classes and the table) for Android apps and Kotlin/JVM projects. The rename makes it `crow.routes`.
- **Pages are stored as mount functions** (`(route, scope) -> Unit`), as `navHost`'s are: the compiler lowers `@Ui` lambdas passed to functions, not ones kept in class properties. Generated code wraps each page call in `invokeUi`. Building this found and fixed a compiler bug (a `@Ui` lambda with a `@Ui` slot parameter).
- **Names.** Param names are camelCase (`_user_id` → `userId`, `{userId}`); class names PascalCase. A group adds no namespace (`_group_tabs/feed.kt` is `Routes.Feed`). A file named like a type (`Styles.kt`) is plain Kotlin the pages share, not a route. Every routes file has a package line; page parameters can't be named `url`. Query param types other than `String`, `Int`, `Long`, `Float`, `Double` and `Boolean` are enums.
- **Defaults** are literals, constants or enum entries, qualified through the file's explicit imports, then Kotlin's built-ins, then the file's package (a star-imported name isn't resolved: import it explicitly). Nullable query params default to null.
- **Back.** Sheets and dialogs get a back layer of their own (without it, back popped the tab under a sheet). Dormant tabs' handlers are skipped because their owners are inactive; at the first tab's root nothing handles back, so the system previews back-to-home.
- **`router()`** is read while a screen mounts, not in click handlers (contexts aren't readable there yet; the input-owner gap in ROADMAP).
- **Layouts.** `@Layout` wraps the whole app (`routes/_layout.kt`) or one tab (in the tab's folder); other folders are an error until v2. `_not_found` covers static folders only.
- **Not in v1:** filters generated from the routes and `assetlinks.json` (apps list their links in `crow.jsonc` `android.deepLinks`, since 2026-12-07, and `Router.open` handles the URLs), loaders and `pendingMs`, transitions per page, compiler-plugin checks, feature-module tables (`RouteTable.plus` exists; the plugin doesn't merge yet), results across stacks.
- **Verified:** `RouterTest` (19) and `RouterHostTest` (9) in crow-router, the generator's own tests (11, `gradle -p build-logic test`), and `FileRoutesDemoTest` (5), which drives the e1 demo generated from `benchmarks/e1/src/main/routes` headlessly: tab histories, a link opening in the tab showing, queries updated in place, a sheet closed by back, a page covering the tabs, a catch-all, not-found.

