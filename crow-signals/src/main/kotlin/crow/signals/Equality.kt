package crow.signals

/**
 * Decides whether a new value is the same as the previous one. When [areEqual] returns `true`,
 * dependents are not notified (equality cut-off, RFC §5.1).
 */
public fun interface Equality<in T> {
    /** Returns `true` if [a] and [b] should be treated as equal and suppress downstream updates. */
    public fun areEqual(a: T, b: T): Boolean

    /** Built-in equality policies. */
    public companion object {
        /** `a == b`. The default, matching Kotlin data classes and Compose's default policy. */
        public val Structural: Equality<Any?> = Equality { a, b -> a == b }

        /** `a === b`. */
        public val Referential: Equality<Any?> = Equality { a, b -> a === b }

        /** Never equal: every write notifies subscribers. */
        public val Never: Equality<Any?> = Equality { _, _ -> false }
    }
}
