package crow.runtime

import kotlin.reflect.KClass

/**
 * Declares a live design-time preview of a top-level `@Ui` function (`TOOLING.md §3.2`).
 *
 * Previews render through Crow's real Android `crow-ui` renderer (on real Android devices or
 * emulators via `crow dev`, and headlessly via `crow-ui-test` Robolectric NATIVE PNG snapshots).
 * Repeatable on a single `@Ui` function to inspect multiple device sizes, themes, or directions
 * side by side.
 *
 * @param name Optional human-readable label for this preview configuration.
 * @param widthDp Logical preview viewport width in dp (defaults to phone width `390`).
 * @param heightDp Logical preview viewport height in dp (defaults to phone height `844`).
 * @param darkTheme Whether the preview host starts in dark theme.
 * @param fontScale User text scaling factor applied to the preview host (`1f` default).
 * @param rtl Whether the preview host uses right-to-left layout direction.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@Repeatable
public annotation class Preview(
    public val name: String = "",
    public val widthDp: Int = 390,
    public val heightDp: Int = 844,
    public val darkTheme: Boolean = false,
    public val fontScale: Float = 1f,
    public val rtl: Boolean = false,
)

/**
 * Associates a `@Preview` function with a `crow-inject` graph class (typically a fake or test
 * `@AppGraph`) mounted around the preview body (`TOOLING.md §3.2`).
 *
 * @param graph Graph class to instantiate and install for the preview session.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public annotation class PreviewGraph(public val graph: KClass<*>)
