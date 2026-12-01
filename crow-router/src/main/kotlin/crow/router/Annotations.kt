package crow.router

// What the `build.crow.routes` Gradle plugin reads in the routes folder (docs/proposal/ROUTING.md
// §7-8).
// Source-only: the generated table is what the app runs; these mark what it's generated from.

/**
 * The page of a file in the routes folder: one `@Page @Ui fun` per file. Its parameters are the
 * route's: those named like a path segment (`_id.kt` → `id`) are path params, the rest are query
 * params with defaults. [path] overrides the URL the file's place gives it (`"/u/{id}"`).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class Page(val path: String = "")

/**
 * A `_layout.kt` wrapping the whole app (in the routes folder itself) or one tab (in the tab's
 * folder).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class Layout

/**
 * A `_layout.kt` showing tabs over its folder's children [tabs], in order (a `feed.kt` page or a
 * `feed/` folder with an `index.kt`), each with its own back stack. The function takes a
 * [TabsScope] and shows the selected tab with [SelectedTab].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.SOURCE)
public annotation class TabsLayout(vararg val tabs: String)
