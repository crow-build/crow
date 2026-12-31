package crow.agent

/**
 * Origin trust classification for provenance tracking (`RAVEN.md` §5).
 *
 * Data from external sources (notifications, web pages, emails, external tool outputs) is
 * [Untrusted]. When a run has observed [Untrusted] inputs, guarded actions require explicit person
 * approval regardless of what the model requests.
 */
public enum class Provenance {
    /** Direct user instruction or verified local system state. */
    Trusted,

    /** External or third-party content that may carry prompt-injection payloads. */
    Untrusted,
}

/**
 * Standard labels, normalization, and collection rules for untrusted taint source attribution
 * (`RAVEN-R7.md` §4).
 *
 * Labels identify *where* untrusted text came from without ever containing file contents or secret
 * plaintext values:
 * - Active in R7:
 *   - `"file:<relPath>"` — an untrusted workspace file touched by `read`, `grep`, `glob`, or `sh`,
 *     or an untrusted `memory/INDEX.md` (`"file:memory/INDEX.md"`).
 *   - `"file:USER.md"` — an untrusted shared `USER.md`.
 *   - `"timer:<label>"` — a timer created while tainted (`InboxEvent.TimerFired` or `list_timers`).
 * - Active in R8:
 *   - `"notification:<pkg>"` — an Android notification from package `<pkg>` ([notification]).
 *   - `"screen:<pkg>"` — captured screen text from package `<pkg>` ([screen]).
 *   - `"raven:<senderId>"` — a cross-raven message from another raven `<senderId>` ([raven]).
 *   - `"share:<host>"` / `"share:text"` / `"share:image"` — content shared from another app ([share]).
 *   - `"contacts"` — contact search output ([CONTACTS]).
 *   - `"calendar"` — calendar event output ([CALENDAR]).
 *   - `"web:search"` — what a web search returned ([WEB_SEARCH]).
 * - Reserved for later slices:
 *   - `"web:<host>"` — web page content fetched from `<host>`.
 *
 * Collections keep at most [MAX_SOURCES] distinct labels in **oldest-first** order so the root
 * cause that originally tainted the window — and especially system-prompt sources such as
 * [FILE_USER] and [FILE_MEMORY_INDEX], which `startFresh()` cannot clear — are never evicted by
 * later workspace reads. Every label is single-line, scrubbed of known vault secrets, and capped
 * at [MAX_LABEL_LENGTH] characters.
 */
public object TaintSources {
    /** Maximum number of distinct taint source labels retained on an approval or reply. */
    public const val MAX_SOURCES: Int = 5

    /** Maximum length of a single taint source label, in characters. */
    public const val MAX_LABEL_LENGTH: Int = 120

    /** Prefix for untrusted workspace files and `USER.md` (`"file:<relPath>"`). */
    public const val PREFIX_FILE: String = "file:"

    /** Prefix for tainted timers (`"timer:<label>"`). */
    public const val PREFIX_TIMER: String = "timer:"

    /** Reserved R8 prefix for Android notifications (`"notification:<pkg>"`). */
    public const val PREFIX_NOTIFICATION: String = "notification:"

    /** Reserved R8 prefix for screen context (`"screen:<pkg>"`). */
    public const val PREFIX_SCREEN: String = "screen:"

    /** Reserved R8/R9 prefix for web content (`"web:<host>"`). */
    public const val PREFIX_WEB: String = "web:"

    /** Reserved R8 prefix for cross-raven messages (`"raven:<senderId>"`). */
    public const val PREFIX_RAVEN: String = "raven:"

    /** Prefix for content shared from another app (`"share:<host>"`, `"share:text"`, `"share:image"`). */
    public const val PREFIX_SHARE: String = "share:"

    /**
     * Prefix for a generated UI card's own label (`"genui:<what>"`, `RAVEN-R10.md`). A card built
     * from outside content names that content's sources; this prefix is for a card that names none.
     */
    public const val PREFIX_GENUI: String = "genui:"

    /** Label for a tainted card whose sources weren't recorded ([InboxEvent.UiToolRequest]). */
    public const val GENUI_CARD: String = "${PREFIX_GENUI}card"

    /**
     * Label for untrusted text that names no source (a tool result without
     * [ToolExecutionResult.source], an unlabeled external event, or a message logged before R7b).
     * Kept so an explanation never claims one source is the whole story when another, unnamed one
     * also tainted the run.
     */
    public const val UNLABELED: String = "unlabeled"

    /** Canonical label for an untrusted shared `USER.md`. */
    public const val FILE_USER: String = "${PREFIX_FILE}USER.md"

    /** Canonical label for an untrusted workspace `memory/INDEX.md`. */
    public const val FILE_MEMORY_INDEX: String = "${PREFIX_FILE}memory/INDEX.md"

    /** Canonical label for untrusted Android contacts search results (`RAVEN-R8.md` §6.1). */
    public const val CONTACTS: String = "contacts"

    /** Canonical label for untrusted Android calendar event results (`RAVEN-R8.md` §6.1). */
    public const val CALENDAR: String = "calendar"

    /**
     * Label for what a web search returned ([WebSearchTools]). One search reads several pages and
     * retells them in one answer, so no single host is its source.
     */
    public const val WEB_SEARCH: String = "${PREFIX_WEB}search"

    private val CONTROL_CHARS = Regex("[\\p{Cntrl}]+")

    /** Builds a normalized `"file:<relPath>"` label for an untrusted workspace file or `USER.md`. */
    public fun file(relPath: String, secretValues: Collection<String> = emptyList()): String {
        val clean = relPath.trim().replace('\\', '/').removePrefix("./")
        val normalized = normalize("$PREFIX_FILE$clean", secretValues)
        return if (normalized != null && normalized.length > PREFIX_FILE.length) {
            normalized
        } else {
            "${PREFIX_FILE}unknown"
        }
    }

    /** Builds a normalized `"timer:<label>"` label for a tainted timer. */
    public fun timer(label: String, secretValues: Collection<String> = emptyList()): String {
        val clean = label.trim()
        val normalized = normalize("$PREFIX_TIMER$clean", secretValues)
        return if (normalized != null && normalized.length > PREFIX_TIMER.length) {
            normalized
        } else {
            "${PREFIX_TIMER}unknown"
        }
    }

    /** Builds a normalized `"notification:<packageName>"` label for an untrusted notification (`RAVEN-R8.md` §3.4). */
    public fun notification(packageName: String, secretValues: Collection<String> = emptyList()): String {
        val clean = packageName.trim()
        val normalized = normalize("$PREFIX_NOTIFICATION$clean", secretValues)
        return if (normalized != null && normalized.length > PREFIX_NOTIFICATION.length) {
            normalized
        } else {
            "${PREFIX_NOTIFICATION}unknown"
        }
    }

    /** Builds a normalized `"screen:<packageName>"` label for untrusted screen text (`RAVEN-R8.md` §4.3). */
    public fun screen(packageName: String, secretValues: Collection<String> = emptyList()): String {
        val clean = packageName.trim()
        val normalized = normalize("$PREFIX_SCREEN$clean", secretValues)
        return if (normalized != null && normalized.length > PREFIX_SCREEN.length) {
            normalized
        } else {
            "${PREFIX_SCREEN}unknown"
        }
    }

    /** Builds a normalized `"raven:<senderId>"` label for a cross-raven message (`RAVEN-R8.md` §7). */
    public fun raven(senderId: String, secretValues: Collection<String> = emptyList()): String {
        val clean = senderId.trim()
        val normalized = normalize("$PREFIX_RAVEN$clean", secretValues)
        return if (normalized != null && normalized.length > PREFIX_RAVEN.length) {
            normalized
        } else {
            "${PREFIX_RAVEN}unknown"
        }
    }

    /**
     * Builds a normalized `"share:<origin>"` label for content shared from another app
     * (`SHARE-TARGETS.md` §7).
     *
     * When [url] parses as an `http://` or `https://` URL with a non-blank host, uses the lowercase
     * host (`"share:<host>"`, stripping path, query, fragment, port, and credentials). Otherwise
     * falls back to `"share:<kind>"` (default `"text"`; pass `"image"` for image-only shares).
     */
    public fun share(
        url: String? = null,
        kind: String = "text",
        secretValues: Collection<String> = emptyList(),
    ): String {
        val host = extractWebHost(url)
        val label = host ?: kind.trim().ifEmpty { "text" }
        val normalized = normalize("$PREFIX_SHARE$label", secretValues)
        return if (normalized != null && normalized.length > PREFIX_SHARE.length) {
            normalized
        } else {
            "${PREFIX_SHARE}text"
        }
    }

    private fun extractWebHost(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.any { it.isWhitespace() }) return null
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (host.any { it.isWhitespace() }) return null
        return host.lowercase(java.util.Locale.ROOT)
    }

    /**
     * Normalizes a raw source label: replaces control characters with spaces, trims whitespace,
     * redacts any plaintext in [secretValues], and caps length at [MAX_LABEL_LENGTH]. Returns
     * `null` if [raw] is `null` or blank after cleanup.
     */
    public fun normalize(raw: String?, secretValues: Collection<String> = emptyList()): String? {
        if (raw == null) return null
        val singleLine = CONTROL_CHARS.replace(raw, " ").trim()
        if (singleLine.isEmpty()) return null
        val safe = VaultPlaceholders.redactSecrets(singleLine, secretValues).trim()
        if (safe.isEmpty()) return null
        return if (safe.length <= MAX_LABEL_LENGTH) safe
        else safe.take(MAX_LABEL_LENGTH - 1) + "…"
    }

    /**
     * Collects up to [limit] distinct normalized source labels from [sources], preserving
     * oldest-first (first-seen) order.
     */
    public fun collect(
        sources: Iterable<String?>,
        limit: Int = MAX_SOURCES,
        secretValues: Collection<String> = emptyList(),
    ): List<String> {
        if (limit <= 0) return emptyList()
        val seen = LinkedHashSet<String>(minOf(limit, MAX_SOURCES))
        for (raw in sources) {
            val label = normalize(raw, secretValues) ?: continue
            seen += label
            if (seen.size >= limit) break
        }
        return if (seen.isEmpty()) emptyList() else seen.toList()
    }
}

/**
 * Exact outbound record of what left the device for one model call (`RAVEN.md` §5).
 *
 * Secret plaintext values are never present; placeholders remain as `{{vault:...}}` or
 * `[redacted]`, and [substitutedSecrets] lists only secret names.
 */
public data class PrivacyReceipt(
    /** Run identifier owning this outbound call. */
    val runId: String,
    /** Provider identifier (for example `"openrouter"`, `"fal"`, or `"fake"`). */
    val provider: String,
    /** Model identifier sent to the provider. */
    val model: String,
    /** Outbound endpoint URL or target description. */
    val destination: String,
    /**
     * Redacted outbound JSON payload sent to the provider. A picture's bytes are left out and its
     * size stands in for them; [payloadBytes] still counts them.
     */
    val requestPayloadRedacted: String,
    /** Names of any vault placeholders resolved at the outbound boundary (never values). */
    val substitutedSecrets: List<String>,
    /** Epoch timestamp in milliseconds when the request was prepared. */
    val timestampMillis: Long,
    /**
     * 1-based model turn index within [runId], or `0` for non-model calls (such as image
     * generation) and legacy receipts decoded from logs written before R7f (`RAVEN-R7.md` §7).
     */
    val turnIndex: Int = 0,
    /** Exact UTF-8 byte length of the payload as sent. */
    val payloadBytes: Int = requestPayloadRedacted.toByteArray(Charsets.UTF_8).size,
    /**
     * Aggregated counts of sensitive tokens redacted by [SensitiveContentFilter] from inputs
     * included in this outbound request (`RAVEN-R8.md` §2.1). Never holds matched plaintext.
     */
    val hiddenItems: List<HiddenItem> = emptyList(),
)

/**
 * Secret entry stored inside [InMemorySecretVault].
 *
 * @property value Plaintext secret value (never logged or included in archives).
 * @property allowedDomains Optional set of domains/targets where this secret may be substituted;
 *   empty means unrestricted within the vault's caller policy.
 */
public data class VaultSecret(
    val value: String,
    val allowedDomains: Set<String> = emptySet(),
)

/**
 * Boundary-only secret lookup (`RAVEN.md` §5). Models only ever see `{{vault:name}}` placeholders;
 * the harness resolves them at the execution boundary and redacts values from every log, tool
 * result, and receipt.
 */
public interface SecretVault {
    /**
     * Resolves the secret named [name] for optional [domain], returning `null` if missing or not
     * permitted for [domain].
     */
    public fun resolve(name: String, domain: String? = null): String?

    /** Returns `true` if a secret named [name] exists in this vault. */
    public fun isKnown(name: String): Boolean

    /**
     * Returns all secret plaintext values currently stored so the harness can defensively scrub
     * accidental echoes from tool outputs and error strings. Never persist or log this collection.
     */
    public fun knownSecretValues(): Collection<String> = emptyList()
}

/** Pure-JVM in-memory [SecretVault] for tests and non-Android hosts. */
public class InMemorySecretVault(
    initial: Map<String, VaultSecret> = emptyMap(),
) : SecretVault {
    private val entries = LinkedHashMap<String, VaultSecret>(initial)

    /** Stores or updates a secret [name] with [value] and optional [allowedDomains]. */
    public fun put(name: String, value: String, allowedDomains: Set<String> = emptySet()) {
        require(name.isNotBlank()) { "Secret name must not be blank" }
        entries[name] = VaultSecret(value = value, allowedDomains = allowedDomains)
    }

    /** Removes secret [name] if present. */
    public fun remove(name: String) {
        entries.remove(name)
    }

    override fun resolve(name: String, domain: String?): String? {
        val entry = entries[name] ?: return null
        if (entry.allowedDomains.isNotEmpty()) {
            if (domain == null || entry.allowedDomains.none { it.equals(domain, ignoreCase = true) }) {
                return null
            }
        }
        return entry.value
    }

    override fun isKnown(name: String): Boolean = name in entries

    override fun knownSecretValues(): Collection<String> = entries.values.map { it.value }
}

/** No-op empty [SecretVault]. */
public object EmptySecretVault : SecretVault {
    override fun resolve(name: String, domain: String?): String? = null

    override fun isKnown(name: String): Boolean = false
}

/** Outcome of resolving `{{vault:name}}` placeholders in an outbound payload or argument string. */
public data class VaultSubstitutionResult(
    /** Text with permitted placeholders replaced by their secret values. */
    val resolved: String,
    /** Names of placeholders successfully substituted. */
    val secretNames: List<String>,
    /** Names of placeholders that were missing or blocked for the target domain. */
    val blockedOrMissing: List<String>,
)

/**
 * Resolves `{{vault:<name>}}` placeholders at outbound execution boundaries and defensively scrubs
 * secret values from strings before logging or returning to a model.
 */
public object VaultPlaceholders {
    /** Placeholder replacement token written into logs, receipts, and scrubbed outputs. */
    public const val REDACTED: String = "[redacted]"

    private val PLACEHOLDER_REGEX = Regex("""\{\{vault:([A-Za-z0-9_.\-]+)\}\}""")

    /** Returns every distinct vault secret name referenced in [input]. */
    public fun findPlaceholders(input: String): List<String> =
        PLACEHOLDER_REGEX.findAll(input).map { it.groupValues[1] }.distinct().toList()

    /**
     * Replaces every `{{vault:name}}` in [input] permitted for [domain]. Unresolved or
     * domain-blocked placeholders are recorded in [VaultSubstitutionResult.blockedOrMissing] and
     * left intact.
     */
    public fun substitute(
        input: String,
        vault: SecretVault,
        domain: String? = null,
    ): VaultSubstitutionResult {
        val substituted = LinkedHashSet<String>()
        val missing = LinkedHashSet<String>()
        val resolved =
            PLACEHOLDER_REGEX.replace(input) { match ->
                val name = match.groupValues[1]
                val secret = vault.resolve(name, domain)
                if (secret != null) {
                    substituted += name
                    secret
                } else {
                    missing += name
                    match.value
                }
            }
        return VaultSubstitutionResult(
            resolved = resolved,
            secretNames = substituted.toList(),
            blockedOrMissing = missing.toList(),
        )
    }

    /**
     * Replaces any accidental occurrence of a non-blank secret value in [secretValues] inside
     * [input] with [REDACTED]. Longer secrets are replaced first to prevent partial-prefix leaks.
     */
    public fun redactSecrets(input: String, secretValues: Collection<String>): String {
        if (input.isEmpty() || secretValues.isEmpty()) return input
        var out = input
        for (secret in secretValues.filter { it.length >= 4 }.sortedByDescending { it.length }) {
            if (out.contains(secret)) {
                out = out.replace(secret, REDACTED)
            }
        }
        return out
    }
}

/**
 * Per-agent capability scope and approval policy (`RAVEN.md` §§4–5).
 *
 * @property allowedTools Optional allow-list of tool names; `null` allows all registered tools.
 * @property alwaysAskTools Tool names that always require explicit person approval regardless of
 *   [ToolRisk] or taint.
 * @property requireApprovalWhenTainted When `true` (default), any side-effecting or destructive
 *   tool invoked after the run observed [Provenance.Untrusted] data pauses for person approval.
 */
public data class AgentScope(
    val allowedTools: Set<String>? = null,
    val alwaysAskTools: Set<String> = emptySet(),
    val requireApprovalWhenTainted: Boolean = true,
) {
    /** Returns `true` if [toolName] is permitted within this agent's scope. */
    public fun isToolAllowed(toolName: String): Boolean =
        allowedTools == null || toolName in allowedTools
}
