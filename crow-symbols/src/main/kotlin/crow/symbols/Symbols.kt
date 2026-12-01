package crow.symbols

/**
 * Material Symbols in Crow: every symbol in three styles, as typed values for `Icon`.
 *
 * ```
 * import crow.symbols.rounded.Home
 * Icon(Symbols.Rounded.Home)
 * ```
 *
 * Each symbol is a getter that builds its value on first use, so a release build (R8) keeps only
 * the symbols an app actually references; the other ~11,000 cost nothing. Draw any of them in
 * Crow's soft style with `SymbolStyle.Soft`, animate them with `SymbolEffect`s, and swap between
 * them with a replace transition by changing `Icon`'s symbol.
 */
public object Symbols {
    /** The three Material Symbols variable-font styles, used by [KeepSymbols]. */
    public enum class Style {
        Rounded,
        Outlined,
        Sharp,
    }

    /** Material Symbols Rounded: soft terminals and corners (Lens's default). */
    public object Rounded

    /** Material Symbols Outlined: the classic Material look. */
    public object Outlined

    /** Material Symbols Sharp: square corners. */
    public object Sharp
}
