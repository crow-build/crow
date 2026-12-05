package crow.codegen.manifest

/** A single syntax or missing-variable error discovered while inspecting `${env:...}` references. */
public data class EnvExpansionIssue(
    public val code: String,
    public val message: String,
    public val variableName: String? = null,
)

/**
 * Explicit environment-variable expansion for `crow.jsonc` / `crow.toml` string values
 * (`docs/proposal/FLAVORS.md` §5).
 *
 * Supported syntax:
 * - `${env:VAR}` — expands to `envLookup("VAR")`; errors with `missing_env_var` when unset/empty.
 * - `${env:VAR:-default}` — expands to `envLookup("VAR")` when set and non-empty, else `default`.
 */
public object ManifestEnvExpander {
    private val VAR_NAME_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private const val PREFIX = "\${env:"

    /** Returns `true` if [raw] contains any `${env:` reference token. */
    public fun containsEnvRef(raw: String): Boolean = raw.contains(PREFIX)

    /**
     * Returns all valid environment variable names referenced by `${env:VAR}` or
     * `${env:VAR:-default}` tokens in [raw], in encounter order.
     */
    public fun referencedVariables(raw: String): Set<String> {
        if (!containsEnvRef(raw)) return emptySet()
        val vars = LinkedHashSet<String>()
        var i = 0
        val n = raw.length
        while (i < n) {
            val start = raw.indexOf(PREFIX, i)
            if (start < 0) break
            val bodyStart = start + PREFIX.length
            val end = raw.indexOf('}', bodyStart)
            if (end < 0) break
            val body = raw.substring(bodyStart, end)
            val sep = body.indexOf(":-")
            val varName = if (sep >= 0) body.substring(0, sep) else body
            if (VAR_NAME_REGEX.matches(varName)) {
                vars += varName
            }
            i = end + 1
        }
        return vars
    }

    /**
     * Validates only the syntax of `${env:...}` references in [raw] (unterminated tokens or
     * invalid variable names) without resolving values or failing on unset environment variables.
     *
     * Used during manifest load, linting, LSP, and Gradle sync so unset secrets in inactive
     * flavors or release-only signing blocks never break unrelated workflows.
     */
    public fun validateSyntax(raw: String): List<EnvExpansionIssue> {
        if (!containsEnvRef(raw)) return emptyList()
        val issues = ArrayList<EnvExpansionIssue>()
        parseAndExpand(raw, envLookup = { "" }, issues = issues, checkMissing = false)
        return issues
    }

    /**
     * Validates all `${env:...}` references in [raw] against [envLookup], returning any syntax or
     * missing-variable issues without throwing.
     */
    public fun validate(
        raw: String,
        envLookup: (String) -> String? = System::getenv,
    ): List<EnvExpansionIssue> {
        if (!containsEnvRef(raw)) return emptyList()
        val issues = ArrayList<EnvExpansionIssue>()
        parseAndExpand(raw, envLookup, issues, checkMissing = true)
        return issues
    }

    /**
     * Expands all `${env:...}` references in [raw] using [envLookup]. Throws
     * [ManifestValidationException] if any reference is malformed or unset without a default.
     */
    public fun expand(
        raw: String,
        envLookup: (String) -> String? = System::getenv,
    ): String {
        if (!containsEnvRef(raw)) return raw
        val issues = ArrayList<EnvExpansionIssue>()
        val expanded = parseAndExpand(raw, envLookup, issues)
        if (issues.isNotEmpty()) {
            throw ManifestValidationException(
                errors = issues.map { it.message },
                issues =
                    issues.map {
                        ManifestValidationIssue(
                            path = emptyList(),
                            code = it.code,
                            message = it.message,
                        )
                    },
            )
        }
        return expanded
    }

    /**
     * Best-effort expansion that substitutes resolved/defaulted variables and leaves unresolved
     * references intact (useful when inspecting a partially valid manifest).
     */
    public fun expandLenient(
        raw: String,
        envLookup: (String) -> String? = System::getenv,
    ): String {
        if (!containsEnvRef(raw)) return raw
        return parseAndExpand(raw, envLookup, ArrayList())
    }

    private fun parseAndExpand(
        raw: String,
        envLookup: (String) -> String?,
        issues: MutableList<EnvExpansionIssue>,
        checkMissing: Boolean = true,
    ): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            val start = raw.indexOf(PREFIX, i)
            if (start < 0) {
                sb.append(raw, i, n)
                break
            }
            sb.append(raw, i, start)
            val bodyStart = start + PREFIX.length
            val end = raw.indexOf('}', bodyStart)
            if (end < 0) {
                issues +=
                    EnvExpansionIssue(
                        code = "invalid_env_ref",
                        message = "Unterminated environment variable reference starting at '${raw.substring(start)}'",
                    )
                sb.append(raw, start, n)
                break
            }
            val body = raw.substring(bodyStart, end)
            val sep = body.indexOf(":-")
            val varName: String
            val hasDefault: Boolean
            val defaultValue: String
            if (sep >= 0) {
                varName = body.substring(0, sep)
                hasDefault = true
                defaultValue = body.substring(sep + 2)
            } else {
                varName = body
                hasDefault = false
                defaultValue = ""
            }
            if (!VAR_NAME_REGEX.matches(varName)) {
                issues +=
                    EnvExpansionIssue(
                        code = "invalid_env_ref",
                        message =
                            "Invalid environment variable name '$varName' in '\${env:$body}' (expected [A-Za-z_][A-Za-z0-9_]*)",
                        variableName = varName.ifEmpty { null },
                    )
                sb.append(raw, start, end + 1)
            } else if (!checkMissing) {
                sb.append(raw, start, end + 1)
            } else {
                val resolved = envLookup(varName)
                if (!resolved.isNullOrEmpty()) {
                    sb.append(resolved)
                } else if (hasDefault) {
                    sb.append(defaultValue)
                } else {
                    issues +=
                        EnvExpansionIssue(
                            code = "missing_env_var",
                            message =
                                "Environment variable '$varName' is not set (use '\${env:$varName:-default}' to provide a fallback)",
                            variableName = varName,
                        )
                    sb.append(raw, start, end + 1)
                }
            }
            i = end + 1
        }
        return sb.toString()
    }
}
