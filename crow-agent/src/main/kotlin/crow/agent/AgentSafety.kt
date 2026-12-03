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
 * Exact outbound record of what left the device for one model call (`RAVEN.md` §5).
 *
 * Secret plaintext values are never present; placeholders remain as `{{vault:...}}` or
 * `[redacted]`, and [substitutedSecrets] lists only secret names.
 */
public data class PrivacyReceipt(
    /** Run identifier owning this outbound call. */
    val runId: String,
    /** Provider identifier (for example `"openrouter"` or `"fake"`). */
    val provider: String,
    /** Model identifier sent to the provider. */
    val model: String,
    /** Outbound endpoint URL or target description. */
    val destination: String,
    /** Redacted outbound JSON payload sent to the provider. */
    val requestPayloadRedacted: String,
    /** Names of any vault placeholders resolved at the outbound boundary (never values). */
    val substitutedSecrets: List<String>,
    /** Epoch timestamp in milliseconds when the request was prepared. */
    val timestampMillis: Long,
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
