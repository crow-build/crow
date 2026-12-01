package crow.routes.gradle

// Thin source-compatible delegates to crow-codegen (`crow.codegen.routes`).

/** A file under the routes folder: its path from the folder (`users/_id.kt`) and its text. */
public typealias RouteSource = crow.codegen.routes.RouteSource

/** The routes folder has problems; `errors` are `file:line: message`, sorted. */
public typealias RoutesException = crow.codegen.routes.RoutesException

/**
 * Generates `Routes.kt` in [packageName] from the routes folder's [sources]. Throws
 * [RoutesException].
 */
public fun generateRoutes(sources: List<RouteSource>, packageName: String): String =
    crow.codegen.routes.generateRoutes(sources, packageName)
