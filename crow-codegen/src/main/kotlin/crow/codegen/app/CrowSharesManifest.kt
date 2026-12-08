package crow.codegen.app

import crow.codegen.manifest.AndroidSharesConfig

/**
 * Shared validation rules and manifest contributor for `crow.jsonc` `android.shares`
 * (`docs/proposal/SHARE-TARGETS.md` §3, §4, §10 decisions 2, 3 & 6).
 *
 * Emits the translucent `crow.system.CrowShareActivity` trampoline `<activity>` with `ACTION_SEND`
 * (and optional `ACTION_SEND_MULTIPLE` when `multipleMimeTypes` is non-empty) into the generated
 * manifest overlay so opt-out apps export nothing and both Gradle and `crow-build` produce
 * byte-identical output.
 */
public object CrowSharesManifest {
    /** Fully qualified translucent share trampoline activity hosted by `crow-system`. */
    public const val SHARE_ACTIVITY_CLASS: String = "crow.system.CrowShareActivity"

    /**
     * Accepted lowercase base MIME type pattern (all-wildcard, type-wildcard, or `type/subtype`
     * without parameters or whitespace). Rejects leading-wildcard subtypes, uppercase letters, and
     * `; charset=...`.
     */
    public val MIME_TYPE_PATTERN: Regex =
        Regex("""^(\*/\*|[a-z0-9][a-z0-9!#$&^_.+-]*/(\*|[a-z0-9][a-z0-9!#$&^_.+-]*))$""")

    /** Accepted Direct Share `<category android:name="..."/>` identifier pattern. */
    public val DIRECT_SHARE_CATEGORY_PATTERN: Regex = Regex("""^[A-Za-z][A-Za-z0-9_.-]{0,127}$""")

    /** Validation message for an invalid MIME type entry. */
    public const val MIME_TYPE_ERROR: String =
        "Must be a lowercase MIME type like 'text/plain', 'image/*', or '*/*' (no parameters or whitespace)"

    /** Validation message for a duplicate MIME type entry in a list. */
    public const val DUPLICATE_MIME_TYPE: String = "Duplicate MIME type"

    /** Advisory warning when the wildcard MIME type is declared as an incoming share type. */
    public const val BROAD_MIME_TYPE_WARNING: String =
        "Declaring '*/*' shows the app in every share sheet on the device; prefer specific MIME types like 'text/plain' or 'image/*'"

    /** Advisory warning when a `multipleMimeTypes` entry is not covered by `mimeTypes`. */
    public const val UNCOVERED_MULTIPLE_MIME_WARNING: String =
        "MIME type in multipleMimeTypes is not covered by mimeTypes (sharing a single item sends ACTION_SEND)"

    /** Validation message for an invalid Direct Share category name. */
    public const val DIRECT_SHARE_CATEGORY_ERROR: String =
        "Must start with an ASCII letter and contain at most 128 letters, digits, '_', '.', or '-'"

    /** Validation message for a duplicate Direct Share category entry. */
    public const val DUPLICATE_DIRECT_SHARE_CATEGORY: String = "Duplicate Direct Share category"

    /** Error when `android.shares` is declared without an `@CrowApp` entry point. */
    public const val NEEDS_CROW_APP: String =
        "android.shares needs an @CrowApp entry point (its generated launcher activity receives forwarded shares); without one, declare CrowShareActivity in AndroidManifest.xml"

    /**
     * Returns `true` when [pattern] covers [candidate] under Android's MIME filter matching rules
     * (all-wildcard covers all; a type-wildcard covers that type; `type/sub` covers only exact
     * `type/sub`).
     */
    public fun mimeCovers(pattern: String, candidate: String): Boolean {
        if (pattern == "*/*") return true
        if (pattern.endsWith("/*")) {
            val prefix = pattern.substringBefore('/')
            return candidate.substringBefore('/') == prefix
        }
        return pattern == candidate
    }

    /** Renders the `<activity>` manifest block for `crow.system.CrowShareActivity`. */
    public fun renderActivityElement(shares: AndroidSharesConfig): String {
        require(shares.mimeTypes.isNotEmpty()) {
            "android.shares.mimeTypes must contain at least 1 MIME type"
        }
        return buildString {
            appendLine("<activity")
            appendLine("    android:name=\"$SHARE_ACTIVITY_CLASS\"")
            appendLine("    android:exported=\"true\"")
            appendLine("    android:excludeFromRecents=\"true\"")
            appendLine("    android:noHistory=\"true\"")
            appendLine("    android:taskAffinity=\"\"")
            appendLine("    android:theme=\"@android:style/Theme.Translucent.NoTitleBar\">")
            appendLine("    <intent-filter>")
            appendLine("        <action android:name=\"android.intent.action.SEND\" />")
            appendLine("        <category android:name=\"android.intent.category.DEFAULT\" />")
            for (mime in shares.mimeTypes) {
                appendLine("        <data android:mimeType=\"${escapeXml(mime)}\" />")
            }
            appendLine("    </intent-filter>")
            if (shares.multipleMimeTypes.isNotEmpty()) {
                appendLine("    <intent-filter>")
                appendLine("        <action android:name=\"android.intent.action.SEND_MULTIPLE\" />")
                appendLine("        <category android:name=\"android.intent.category.DEFAULT\" />")
                for (mime in shares.multipleMimeTypes) {
                    appendLine("        <data android:mimeType=\"${escapeXml(mime)}\" />")
                }
                appendLine("    </intent-filter>")
            }
            append("</activity>")
        }
    }
}

/**
 * Built-in [CrowManifestContributor] emitting `crow.system.CrowShareActivity` when `android.shares`
 * is configured (`SHARE-TARGETS.md` §3, §10 decision 6).
 */
public class CrowSharesManifestContributor(public val shares: AndroidSharesConfig) :
    CrowManifestContributor {
    public override fun contribute(model: CrowManifestModel): CrowManifestModel {
        if (shares.mimeTypes.isEmpty()) return model
        if (model.extraActivities.any { CrowSharesManifest.SHARE_ACTIVITY_CLASS in it }) {
            return model
        }
        return model.copy(
            extraActivities = model.extraActivities + CrowSharesManifest.renderActivityElement(shares)
        )
    }
}
