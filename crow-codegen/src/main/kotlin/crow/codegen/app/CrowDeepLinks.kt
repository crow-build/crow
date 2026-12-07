package crow.codegen.app

/**
 * One `crow.jsonc` `android.deepLinks` entry, opened by the app's launch activity.
 *
 * @property scheme Lowercase URI scheme, such as `raven` or `https`.
 * @property host Lowercase host the link must name, such as `agent` or `example.com`.
 * @property pathPrefix Path the link must start with, or `null` for any path.
 */
public data class DeepLink(
    public val scheme: String,
    public val host: String,
    public val pathPrefix: String?,
) {
    /**
     * Whether Android should verify the app owns [host] (`android:autoVerify`), which only web
     * links can be: verified `http`/`https` links open the app without a chooser.
     */
    public val autoVerify: Boolean
        get() = scheme == "http" || scheme == "https"
}

/**
 * Parses and checks `android.deepLinks` (`scheme://host[/path]`). Both build paths (the Gradle
 * plugin and `crow-build`) turn each entry into a `VIEW` + `BROWSABLE` intent filter on the
 * generated launch activity, so an app needs no hand-written `AndroidManifest.xml` to open links.
 *
 * A host is required: a scheme-only filter would claim every link with that scheme. Scheme and host
 * are lowercase because Android matches them case-sensitively and normalizes incoming links to
 * lowercase. Queries and fragments can't be matched by an intent filter, so they are refused rather
 * than silently ignored.
 */
public object CrowDeepLinks {
    /** Accepted `android.deepLinks` entry, shared with `CrowManifestSchema`. */
    public val PATTERN: Regex =
        Regex("""[a-z][a-z0-9+.-]*://[a-z0-9-]+(\.[a-z0-9-]+)*(/[^\s?#]*)?""")

    /** Validation message for an entry that doesn't match [PATTERN]. */
    public const val ERROR: String =
        "Must be a link like raven://agent or https://example.com/app: a lowercase scheme and host, an optional path, no query or fragment"

    /** Error when `android.deepLinks` is set but the app has no `@CrowApp` launch activity. */
    public const val NEEDS_CROW_APP: String =
        "android.deepLinks needs an @CrowApp entry point (its generated activity receives the links); without one, declare the intent-filter on your own activity in AndroidManifest.xml"

    /** Parses [value], or returns `null` when it doesn't match [PATTERN]. */
    public fun parse(value: String): DeepLink? {
        if (!PATTERN.matches(value)) return null
        val scheme = value.substringBefore("://")
        val rest = value.substringAfter("://")
        val host = rest.substringBefore('/')
        val path = if ('/' in rest) "/" + rest.substringAfter('/') else null
        return DeepLink(scheme = scheme, host = host, pathPrefix = path?.takeUnless { it == "/" })
    }
}
