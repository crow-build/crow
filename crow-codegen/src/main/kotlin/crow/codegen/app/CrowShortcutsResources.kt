package crow.codegen.app

import crow.codegen.manifest.AndroidShareTargetConfig
import crow.codegen.manifest.AndroidShortcutConfig
import java.security.MessageDigest

/**
 * Generated XML and string resources for `crow.jsonc` `android.shortcuts` and
 * `android.shareTargets` (`docs/proposal/SHORTCUTS.md` §3.3).
 *
 * Android's `ShortcutService` parser rejects literal strings in `shortcuts.xml` (every label
 * attribute must be `@string/...`). Literal `shortLabel`, `longLabel`, and `disabledMessage`
 * entries are emitted into `res/values/crow_shortcuts_strings.xml` as
 * `crow_shortcut_<sanitizedId>_{short_label,long_label,disabled_message}`, while explicit
 * `@string/...` references pass through unchanged so apps can localize them across `values-<lang>/`.
 *
 * Both build paths (the `build.crow.app` Gradle plugin and `crow-build`) call [files] with the
 * resolved `applicationId` and qualified launcher `<activity>` class name so `checkBuildParity`
 * stays byte-identical and apps without shortcuts emit zero files.
 */
public object CrowShortcutsResources {
    /** Manifest `<meta-data>` name registering static shortcuts on the launcher `<activity>`. */
    public const val META_DATA_NAME: String = "android.app.shortcuts"

    /** Resource reference pointed at by `<meta-data android:name="android.app.shortcuts">`. */
    public const val RESOURCE_REF: String = "@xml/crow_shortcuts"

    /** Relative path of the generated shortcuts XML inside a `res/` directory. */
    public const val XML_FILE_PATH: String = "xml/crow_shortcuts.xml"

    /** Relative path of the generated shortcut strings XML inside a `res/` directory. */
    public const val STRINGS_FILE_PATH: String = "values/crow_shortcuts_strings.xml"

    /** Intent extra key carrying the tapped shortcut's identifier (`SHORTCUTS.md` §3.3, §4). */
    public const val EXTRA_SHORTCUT_ID: String = "crow.system.SHORTCUT_ID"

    /** Custom URI scheme used to encode relative route paths (`SHORTCUTS.md` §4). */
    public const val SHORTCUT_SCHEME: String = "crow-shortcut"

    /** Hard cap on static shortcuts declared in `crow.jsonc` (exceeds typical platform limits). */
    public const val MAX_STATIC_SHORTCUTS: Int = 10

    /** Launcher display budget above which [crow.codegen.manifest.ManifestValidator] emits a warning. */
    public const val RECOMMENDED_STATIC_SHORTCUTS: Int = 4

    /** Recommended maximum length for literal `shortLabel` values before launcher truncation. */
    public const val RECOMMENDED_SHORT_LABEL_LENGTH: Int = 10

    /** Recommended maximum length for literal `longLabel` values before launcher truncation. */
    public const val RECOMMENDED_LONG_LABEL_LENGTH: Int = 25

    /** Accepted static shortcut `id`: ASCII letter followed by up to 63 `[A-Za-z0-9_.-]` chars. */
    public val ID_PATTERN: Regex = Regex("""^[A-Za-z][A-Za-z0-9_.-]{0,63}$""")

    /** Accepted Android `@string/...` resource reference for shortcut labels and disabled messages. */
    public val STRING_REF_PATTERN: Regex = Regex("""^@string/[A-Za-z_][A-Za-z0-9_]*$""")

    /** Accepted relative route path starting with `/` (no whitespace or `#`). */
    public val RELATIVE_ROUTE_PATTERN: Regex = Regex("""^/[^\s#]*$""")

    /**
     * Accepted shortcut `route`: either a relative path starting with `/` (no whitespace or `#`) or
     * a full deep-link URI matching [CrowDeepLinks.PATTERN].
     */
    public val ROUTE_PATTERN: Regex =
        Regex("""^(/[^\s#]*|[a-z][a-z0-9+.-]*://[a-z0-9-]+(\.[a-z0-9-]+)*(/[^\s?#]*)?)$""")

    /** Accepted MIME type entry for `android.shareTargets[].mimeTypes`. */
    public val MIME_TYPE_PATTERN: Regex = Regex("""^[a-z0-9.+-]+/(\*|[a-z0-9.+-]+)$""")

    /** Validation message for an invalid shortcut `id`. */
    public const val ID_ERROR: String =
        "Must start with an ASCII letter and contain at most 64 letters, digits, '_', '.', or '-'"

    /** Validation message when two static shortcuts declare the same `id`. */
    public const val DUPLICATE_ID: String = "Duplicate shortcut id"

    /** Validation message when a label starting with `@` is not a valid `@string/...` reference. */
    public const val LABEL_REF_ERROR: String =
        "Must be a literal string or a valid @string/... resource reference (e.g. @string/shortcut_new_chat)"

    /** Validation message for an invalid shortcut `route`. */
    public const val ROUTE_ERROR: String =
        "Must be a relative path starting with '/' (no whitespace or '#') or a deep-link URI like raven://agent/primary"

    /** Validation message when two share targets declare the same `category`. */
    public const val DUPLICATE_CATEGORY: String = "Duplicate share target category"

    /** Validation message for an invalid share-target MIME type. */
    public const val MIME_TYPE_ERROR: String =
        "Must be a lowercase MIME type like text/plain or image/*"

    /** Advisory warning when literal `shortLabel` exceeds [RECOMMENDED_SHORT_LABEL_LENGTH] chars. */
    public const val SHORT_LABEL_TOO_LONG_WARNING: String =
        "Literal shortLabel is longer than 10 characters and may be truncated by Android launchers"

    /** Advisory warning when literal `longLabel` exceeds [RECOMMENDED_LONG_LABEL_LENGTH] chars. */
    public const val LONG_LABEL_TOO_LONG_WARNING: String =
        "Literal longLabel is longer than 25 characters and may be truncated by Android launchers"

    /** Advisory warning when more than [RECOMMENDED_STATIC_SHORTCUTS] static shortcuts are declared. */
    public const val TOO_MANY_SHORTCUTS_WARNING: String =
        "Android launchers typically display at most 4 shortcuts; extra static shortcuts may be hidden"

    /** Error when `android.shortcuts` or `android.shareTargets` is set without an `@CrowApp` entry point. */
    public const val NEEDS_CROW_APP: String =
        "android.shortcuts and android.shareTargets need an @CrowApp entry point (its generated launcher activity receives the shortcuts); without one, declare android.app.shortcuts on your own activity in AndroidManifest.xml"

    private val NON_RESOURCE_CHARS: Regex = Regex("""[^a-z0-9_]""")

    /**
     * Returns `true` when [value] is a non-blank literal label or a valid `@string/...` reference.
     */
    public fun isValidLabel(value: String): Boolean =
        value.isNotBlank() && (!value.startsWith("@") || STRING_REF_PATTERN.matches(value))

    /**
     * Returns `true` when [value] is a valid relative route path or full deep-link URI.
     */
    public fun isValidRoute(value: String): Boolean =
        value.isNotBlank() && ROUTE_PATTERN.matches(value)

    /**
     * Encodes a validated shortcut [route] into the `android:data` URI carried by the shortcut
     * `<intent>` (`SHORTCUTS.md` §4):
     * - `"/"` -> `"crow-shortcut:///"`
     * - `"/chat/new"` -> `"crow-shortcut://chat/new"`
     * - `"/chats/42?draft=hi"` -> `"crow-shortcut://chats/42?draft=hi"`
     * - `"raven://agent/primary"` -> `"raven://agent/primary"`
     */
    public fun encodeRouteUri(route: String): String {
        require(isValidRoute(route)) { "Invalid shortcut route '$route': $ROUTE_ERROR" }
        return when {
            route == "/" || route.startsWith("/?") -> "$SHORTCUT_SCHEME://$route"
            route.startsWith("/") -> "$SHORTCUT_SCHEME://${route.removePrefix("/")}"
            else -> route
        }
    }

    /**
     * Generates the resource files (`xml/crow_shortcuts.xml` and, when any literal labels are
     * present, `values/crow_shortcuts_strings.xml`) keyed by path inside a `res/` directory.
     *
     * Returns an empty map when both [shortcuts] and [shareTargets] are empty.
     */
    public fun files(
        shortcuts: List<AndroidShortcutConfig>,
        shareTargets: List<AndroidShareTargetConfig> = emptyList(),
        applicationId: String,
        launcherActivityClass: String,
    ): Map<String, String> {
        if (shortcuts.isEmpty() && shareTargets.isEmpty()) return emptyMap()
        require(applicationId.isNotBlank()) { "applicationId must not be blank" }
        require(launcherActivityClass.isNotBlank()) { "launcherActivityClass must not be blank" }

        val sanitizedIds = assignSanitizedIds(shortcuts.map(AndroidShortcutConfig::id))
        val stringEntries = LinkedHashMap<String, String>()
        val seenIds = HashSet<String>(shortcuts.size)
        val seenCategories = HashSet<String>(shareTargets.size)

        fun resolveLabelRef(raw: String, sanitizedId: String, suffix: String): String {
            require(raw.isNotBlank()) { "Shortcut label must not be blank" }
            if (raw.startsWith("@")) {
                require(STRING_REF_PATTERN.matches(raw)) {
                    "Invalid shortcut label resource reference '$raw': $LABEL_REF_ERROR"
                }
                return raw
            }
            val resName = "crow_shortcut_${sanitizedId}_$suffix"
            stringEntries[resName] = raw
            return "@string/$resName"
        }

        val shortcutsXml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<!-- Generated by Crow from crow.jsonc android.shortcuts. Do not edit. -->\n")
            append("<shortcuts xmlns:android=\"http://schemas.android.com/apk/res/android\">\n")
            for (shortcut in shortcuts) {
                require(ID_PATTERN.matches(shortcut.id)) {
                    "Invalid shortcut id '${shortcut.id}': $ID_ERROR"
                }
                require(seenIds.add(shortcut.id)) {
                    "Duplicate shortcut id '${shortcut.id}': $DUPLICATE_ID"
                }
                val sanitizedId = sanitizedIds.getValue(shortcut.id)
                val shortRef = resolveLabelRef(shortcut.shortLabel, sanitizedId, "short_label")
                val longRef =
                    shortcut.longLabel?.let { resolveLabelRef(it, sanitizedId, "long_label") }
                val disabledRef =
                    shortcut.disabledMessage?.let {
                        resolveLabelRef(it, sanitizedId, "disabled_message")
                    }
                val iconRef = shortcut.icon?.also { icon ->
                    require(CrowThemeResources.isIconRef(icon)) {
                        "Invalid shortcut icon '$icon': ${CrowThemeResources.ICON_REF_ERROR}"
                    }
                }
                val dataUri = encodeRouteUri(shortcut.route)

                append("    <shortcut\n")
                append("        android:shortcutId=\"")
                    .append(escapeXml(shortcut.id))
                    .append("\"\n")
                append("        android:enabled=\"").append(shortcut.enabled).append("\"\n")
                if (iconRef != null) {
                    append("        android:icon=\"").append(escapeXml(iconRef)).append("\"\n")
                }
                append("        android:shortcutShortLabel=\"")
                    .append(escapeXml(shortRef))
                    .append("\"")
                if (longRef != null) {
                    append("\n        android:shortcutLongLabel=\"")
                        .append(escapeXml(longRef))
                        .append("\"")
                }
                if (disabledRef != null) {
                    append("\n        android:shortcutDisabledMessage=\"")
                        .append(escapeXml(disabledRef))
                        .append("\"")
                }
                append(">\n")

                append("        <intent\n")
                append("            android:action=\"android.intent.action.VIEW\"\n")
                append("            android:targetPackage=\"")
                    .append(escapeXml(applicationId))
                    .append("\"\n")
                append("            android:targetClass=\"")
                    .append(escapeXml(launcherActivityClass))
                    .append("\"\n")
                append("            android:data=\"").append(escapeXml(dataUri)).append("\">\n")
                append("            <extra\n")
                append("                android:name=\"").append(EXTRA_SHORTCUT_ID).append("\"\n")
                append("                android:value=\"")
                    .append(escapeXml(shortcut.id))
                    .append("\" />\n")
                append("        </intent>\n")

                for (category in shortcut.categories) {
                    require(category.isNotBlank()) { "Shortcut category must not be blank" }
                    append("        <categories android:name=\"")
                        .append(escapeXml(category))
                        .append("\" />\n")
                }
                append("    </shortcut>\n")
            }

            for (target in shareTargets) {
                require(target.category.isNotBlank()) { "Share target category must not be blank" }
                require(seenCategories.add(target.category)) {
                    "Duplicate share target category '${target.category}': $DUPLICATE_CATEGORY"
                }
                require(target.mimeTypes.isNotEmpty()) {
                    "Share target '${target.category}' must declare at least one MIME type"
                }
                append("    <share-target android:targetClass=\"")
                    .append(escapeXml(launcherActivityClass))
                    .append("\">\n")
                for (mime in target.mimeTypes) {
                    require(MIME_TYPE_PATTERN.matches(mime)) {
                        "Invalid share target MIME type '$mime': $MIME_TYPE_ERROR"
                    }
                    append("        <data android:mimeType=\"")
                        .append(escapeXml(mime))
                        .append("\" />\n")
                }
                append("        <category android:name=\"")
                    .append(escapeXml(target.category))
                    .append("\" />\n")
                append("    </share-target>\n")
            }
            append("</shortcuts>\n")
        }

        val out = LinkedHashMap<String, String>()
        out[XML_FILE_PATH] = shortcutsXml
        if (stringEntries.isNotEmpty()) {
            out[STRINGS_FILE_PATH] = buildString {
                append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
                append(
                    "<!-- Generated by Crow from crow.jsonc android.shortcuts. Do not edit. -->\n"
                )
                append("<resources>\n")
                for ((name, literal) in stringEntries) {
                    append("    <string name=\"")
                        .append(name)
                        .append("\" formatted=\"false\">")
                        .append(escapeAndroidString(literal))
                        .append("</string>\n")
                }
                append("</resources>\n")
            }
        }
        return out
    }

    /**
     * Escapes [value] for use inside an Android `<string>` resource element: XML special characters
     * plus Android `aapt2` escapes (`\\`, `\'`, `\"`, `\n`, `\r`, `\t`, and leading `?`/`@`).
     */
    internal fun escapeAndroidString(value: String): String = buildString(value.length) {
        for (i in value.indices) {
            val c = value[i]
            when {
                i == 0 && (c == '?' || c == '@') -> append('\\').append(c)
                c == '&' -> append("&amp;")
                c == '<' -> append("&lt;")
                c == '>' -> append("&gt;")
                c == '\\' -> append("\\\\")
                c == '\'' -> append("\\'")
                c == '"' -> append("\\\"")
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                c == '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    /**
     * Maps each distinct shortcut `id` to a valid, collision-free Android resource identifier
     * fragment (`[a-z0-9_]+`). Plain lowercase `[a-z0-9_]+` ids stay readable (`new_chat` ->
     * `new_chat`); when two ids normalize to the same base (for example `new_chat` and `new-chat`),
     * non-canonical entries receive a deterministic 8-hex SHA-256 suffix.
     */
    internal fun assignSanitizedIds(ids: List<String>): Map<String, String> {
        val baseById = ids.associateWith { id -> id.lowercase().replace(NON_RESOURCE_CHARS, "_") }
        val baseCounts = HashMap<String, Int>()
        for (base in baseById.values) {
            baseCounts[base] = (baseCounts[base] ?: 0) + 1
        }
        val assigned = LinkedHashMap<String, String>(ids.size)
        val used = HashSet<String>(ids.size)
        for (id in ids) {
            val base = baseById.getValue(id)
            val candidate =
                if ((baseCounts[base] ?: 0) == 1 || (id == base && base !in used)) {
                    base
                } else {
                    "${base}_${shortHash(id)}"
                }
            var unique = candidate
            var salt = 1
            while (!used.add(unique)) {
                unique = "${base}_${shortHash("$id#$salt")}"
                salt++
            }
            assigned[id] = unique
        }
        return assigned
    }

    private fun shortHash(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.encodeToByteArray())
        return buildString(8) {
            for (i in 0 until 4) {
                append("%02x".format(digest[i].toInt() and 0xFF))
            }
        }
    }
}
