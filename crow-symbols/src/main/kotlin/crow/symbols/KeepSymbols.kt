package crow.symbols

/**
 * Keeps Material Symbols glyphs chosen dynamically at runtime (for example, looked up by name from
 * server data) in the app's subsetted variable font.
 *
 * Crow's build scans compiled bytecode for calls to the generated `Symbols.Rounded.*`,
 * `Symbols.Outlined.*` and `Symbols.Sharp.*` getters. Symbols reached only by name or reflection
 * aren't visible to that scan; annotate any class or file with `@KeepSymbols` (or list them in
 * `symbolFonts { keep(...) }` in Gradle) so the subsetter retains their glyphs.
 *
 * [names] accepts either Material Symbols' snake_case names (`"home"`, `"arrow_back_ios_new"`,
 * `"10k"`) or the generated Kotlin property names (`"Home"`, `"ArrowBackIosNew"`, `"_10k"`).
 *
 * Stored in bytecode only (`BINARY`) so the build scanner reads it with zero runtime overhead.
 */
@Repeatable
@Target(AnnotationTarget.CLASS, AnnotationTarget.FILE)
@Retention(AnnotationRetention.BINARY)
public annotation class KeepSymbols(
    public val style: Symbols.Style,
    public vararg val names: String,
)
