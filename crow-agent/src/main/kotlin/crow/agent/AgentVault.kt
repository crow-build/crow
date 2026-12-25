package crow.agent

import java.net.IDN
import java.util.Locale

/**
 * Category of a secret item stored in the encrypted vault (`RAVEN-R7.md` §6).
 *
 * High-value kinds ([Login] and [Card]) unconditionally lock `requireApproval = true`,
 * `requireBiometrics = true`, and `allowUnbound = false` regardless of caller or disk edits.
 */
public enum class VaultItemKind(
    /** `true` for credential/payment kinds whose approval, biometric, and binding locks cannot be relaxed. */
    public val isHighValue: Boolean,
    /** Default value for [VaultItemPolicy.requireBiometrics] when creating a new item of this kind. */
    public val defaultRequireBiometrics: Boolean,
    /** Canonical field names for this item kind. */
    public val standardFieldNames: List<String>,
) {
    /** Website or app sign-in credentials. */
    Login(
        isHighValue = true,
        defaultRequireBiometrics = true,
        standardFieldNames = listOf("username", "password", "notes"),
    ),

    /** Payment card details. */
    Card(
        isHighValue = true,
        defaultRequireBiometrics = true,
        standardFieldNames = listOf("holder_name", "number", "exp_month", "exp_year", "cvv", "billing_zip"),
    ),

    /** Personal identity details. */
    Identity(
        isHighValue = false,
        defaultRequireBiometrics = true,
        standardFieldNames = listOf("full_name", "email", "phone", "date_of_birth", "id_number"),
    ),

    /** Mailing or billing address. */
    Address(
        isHighValue = false,
        defaultRequireBiometrics = false,
        standardFieldNames = listOf("recipient", "line1", "line2", "city", "region", "postal_code", "country"),
    ),

    /** Free-form encrypted note. */
    SecureNote(
        isHighValue = false,
        defaultRequireBiometrics = true,
        standardFieldNames = listOf("body"),
    );

    /** Default value for [VaultItemPolicy.requireApproval] (always `true`, fail-closed). */
    public val defaultRequireApproval: Boolean
        get() = true

    /** Returns the least-privilege default [VaultItemPolicy] for a newly created item of this kind. */
    public fun defaultPolicy(): VaultItemPolicy =
        VaultItemPolicy(
            allowedAgents = emptySet(),
            requireApproval = defaultRequireApproval,
            requireBiometrics = defaultRequireBiometrics,
        )
}

/**
 * Whether an [AgentTool] may receive `{{vault:...}}` placeholders (`RAVEN-R7.md` §§6, 9).
 *
 * Every R7 tool defaults to [Forbidden]: [AgentRunner] rejects any invocation carrying a
 * `{{vault:...}}` placeholder immediately with a trusted tool error before approval or execution.
 * `BoundaryBound` arrives in R9 with `crow-browser`.
 */
public enum class VaultConsumerMode {
    /** Tool may never accept `{{vault:...}}` placeholders in its arguments. */
    Forbidden,
}

/**
 * Validation and placeholder formatting helpers for vault item slugs and field names
 * (`RAVEN-R7.md` §6).
 */
public object VaultIds {
    /** Maximum length of a vault item slug or field name. */
    public const val MAX_LENGTH: Int = 40

    private val SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,39}$")

    /** Returns `true` if [id] is a valid dot-free vault item slug (`[a-z0-9][a-z0-9_-]{0,39}`). */
    public fun isValidItemId(id: String): Boolean = SLUG_REGEX.matches(id)

    /** Validates [id] as a vault item slug and returns it, or throws [IllegalArgumentException]. */
    public fun requireValidItemId(id: String): String {
        require(isValidItemId(id)) {
            "Invalid vault item id '$id' (expected [a-z0-9][a-z0-9_-]{0,39}, no dots)"
        }
        return id
    }

    /** Returns `true` if [field] is a valid vault field name (`[a-z0-9][a-z0-9_-]{0,39}`). */
    public fun isValidFieldName(field: String): Boolean = SLUG_REGEX.matches(field)

    /** Validates [field] as a vault field name and returns it, or throws [IllegalArgumentException]. */
    public fun requireValidFieldName(field: String): String {
        require(isValidFieldName(field)) {
            "Invalid vault field name '$field' (expected [a-z0-9][a-z0-9_-]{0,39}, no dots)"
        }
        return field
    }

    /** Formats `{{vault:<itemId>}}` or `{{vault:<itemId>.<field>}}`. */
    public fun placeholder(itemId: String, field: String? = null): String {
        requireValidItemId(itemId)
        return if (field == null) {
            "{{vault:$itemId}}"
        } else {
            requireValidFieldName(field)
            "{{vault:$itemId.$field}}"
        }
    }
}

/**
 * Pure-JVM host/domain and Android package-name normalization and matching for [VaultBinding]
 * (`RAVEN-R7.md` §§6, 8).
 *
 * Security invariants:
 * - Rejects schemes (`https://...`), userinfo (`amazon.com@example.com`), ports (`amazon.com:443`),
 *   paths/queries/fragments, wildcards (`*.amazon.com`), control characters, internal whitespace,
 *   leading/trailing/consecutive dots, and bare single-label TLDs (`com`).
 * - Normalizes internationalized domain names via IDNA (`USE_STD3_ASCII_RULES`) to lowercase ASCII
 *   punycode so Unicode and punycode spellings match identically.
 * - Matches DNS domains by exact host or proper subdomain (`host == d || host.endsWith(".$d")`),
 *   rejecting suffix spoofing (`evil-amazon.com`).
 * - Recognizes strict IPv4 and IPv6 literals and matches them **exact-only** (never subdomain
 *   matching) so an IP literal only matches when explicitly bound.
 */
public object VaultDomains {
    private val LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val PACKAGE_SEGMENT_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*$")
    private val FORBIDDEN_HOST_CHARS =
        setOf('@', '/', '\\', '?', '#', '*', '%', '!', '$', '&', '\'', '(', ')', '+', ',', ';', '=')

    /**
     * Normalizes [raw] into a canonical lowercase ASCII/IDNA domain, strict IPv4 literal, or
     * canonical bracketed IPv6 literal (`[...]`), or returns `null` if [raw] is malformed or
     * contains userinfo, ports, schemes, paths, wildcards, or control characters.
     */
    public fun normalizeDomain(raw: String): String? {
        if (raw.isEmpty()) return null
        for (ch in raw) {
            val type = Character.getType(ch)
            if (type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt()) return null
        }
        val trimmed = raw.trim(' ')
        if (trimmed.isEmpty()) return null
        for (ch in trimmed) {
            if (ch.isWhitespace() || ch in FORBIDDEN_HOST_CHARS) return null
        }

        // Bracketed IPv6 literal (`[::1]`): brackets must wrap the entire input so `[::1]:443` fails.
        if ('[' in trimmed || ']' in trimmed) {
            if (!trimmed.startsWith('[') || !trimmed.endsWith(']')) return null
            val inner = trimmed.substring(1, trimmed.length - 1)
            if ('[' in inner || ']' in inner) return null
            return parseCanonicalIpv6(inner)?.let { "[$it]" }
        }

        // Unbracketed colon: a single colon is a host:port (rejected); 2+ colons may be bare IPv6.
        if (':' in trimmed) {
            val colons = trimmed.count { it == ':' }
            if (colons < 2) return null
            return parseCanonicalIpv6(trimmed)?.let { "[$it]" }
        }

        // Reject leading/trailing/empty labels before IDNA conversion (including Unicode dot forms).
        if (trimmed.startsWith('.') || trimmed.endsWith('.')) return null

        val ascii =
            try {
                IDN.toASCII(trimmed, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
            } catch (_: IllegalArgumentException) {
                return null
            }

        if (ascii.isEmpty() || ascii.length > 253) return null
        if (ascii.startsWith('.') || ascii.endsWith('.') || ".." in ascii) return null

        val labels = ascii.split('.')
        if (labels.any { it.isEmpty() || it.length > 63 }) return null

        // All-numeric final label is invalid as a DNS TLD (RFC 1123): accept ONLY strict IPv4.
        if (labels.last().all { it in '0'..'9' }) {
            return parseStrictIpv4(labels)
        }

        // Require at least two labels so a caller can never accidentally bind an entire TLD (`com`).
        if (labels.size < 2) return null
        for (label in labels) {
            if (!LABEL_REGEX.matches(label)) return null
            if (label.startsWith("xn--")) {
                val decoded =
                    try {
                        IDN.toUnicode(label, IDN.USE_STD3_ASCII_RULES)
                    } catch (_: IllegalArgumentException) {
                        return null
                    }
                if (decoded.none { it.code >= 0x80 }) return null
                val roundTrip =
                    try {
                        IDN.toASCII(decoded, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
                    } catch (_: IllegalArgumentException) {
                        return null
                    }
                if (roundTrip != label) return null
            }
        }
        return ascii
    }

    /** Returns `true` if an already-normalized host string is an IPv4 or IPv6 literal. */
    public fun isIpLiteral(normalizedHost: String): Boolean {
        if (normalizedHost.startsWith('[') && normalizedHost.endsWith(']')) return true
        val labels = normalizedHost.split('.')
        return labels.size == 4 && parseStrictIpv4(labels) != null
    }

    /**
     * Returns `true` iff [rawHost] is valid and matches [allowedDomain] under strict binding rules:
     * exact match or proper subdomain for DNS domains, and exact match only for IP literals.
     */
    public fun matchesDomain(rawHost: String, allowedDomain: String): Boolean {
        val host = normalizeDomain(rawHost) ?: return false
        val allowed = normalizeDomain(allowedDomain) ?: return false
        if (isIpLiteral(host) || isIpLiteral(allowed)) {
            return host == allowed
        }
        return host == allowed || host.endsWith(".$allowed")
    }

    /**
     * Validates and trims an Android application package name (at least two dot-separated Java
     * identifier segments), or returns `null` if invalid.
     */
    public fun normalizePackageName(raw: String): String? {
        if (raw.isEmpty()) return null
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
        }
        val trimmed = raw.trim(' ')
        if (trimmed.length < 3 || trimmed.length > 255) return null
        if (trimmed.startsWith('.') || trimmed.endsWith('.') || ".." in trimmed) return null
        val segments = trimmed.split('.')
        if (segments.size < 2) return null
        for (seg in segments) {
            if (!PACKAGE_SEGMENT_REGEX.matches(seg)) return null
        }
        return trimmed
    }

    private fun parseStrictIpv4(labels: List<String>): String? {
        if (labels.size != 4) return null
        for (label in labels) {
            if (label.isEmpty() || label.length > 3) return null
            if (label.length > 1 && label[0] == '0') return null // reject octal ambiguity
            if (!label.all { it in '0'..'9' }) return null
            val num = label.toIntOrNull() ?: return null
            if (num !in 0..255) return null
        }
        return labels.joinToString(".")
    }

    /**
     * Parses a strict RFC 4291 IPv6 literal (without zone IDs or brackets) and formats it in
     * deterministic RFC 5952 canonical lowercase form with zero DNS lookups.
     */
    private fun parseCanonicalIpv6(raw: String): String? {
        if (raw.isEmpty() || raw.length > 45) return null
        if (":::" in raw) return null
        val doubleColonIdx = raw.indexOf("::")
        if (doubleColonIdx != -1 && raw.indexOf("::", doubleColonIdx + 2) != -1) return null

        val parts =
            if (doubleColonIdx == -1) {
                parseIpv6Groups(raw, allowIpv4Tail = true) ?: return null
            } else {
                val leftStr = raw.substring(0, doubleColonIdx)
                val rightStr = raw.substring(doubleColonIdx + 2)
                val left =
                    if (leftStr.isEmpty()) emptyList()
                    else parseIpv6Groups(leftStr, allowIpv4Tail = false) ?: return null
                val right =
                    if (rightStr.isEmpty()) emptyList()
                    else parseIpv6Groups(rightStr, allowIpv4Tail = true) ?: return null
                val missing = 8 - left.size - right.size
                if (missing < 1) return null
                buildList(8) {
                    addAll(left)
                    repeat(missing) { add(0) }
                    addAll(right)
                }
            }
        if (parts.size != 8) return null
        return formatRfc5952(parts)
    }

    private fun parseIpv6Groups(segment: String, allowIpv4Tail: Boolean): List<Int>? {
        val tokens = segment.split(':')
        val out = ArrayList<Int>(tokens.size + 1)
        for ((index, token) in tokens.withIndex()) {
            if (token.isEmpty()) return null
            if ('.' in token) {
                // Embedded IPv4 tail is only permitted in the final token of the entire IPv6 address.
                if (!allowIpv4Tail || index != tokens.lastIndex) return null
                val v4Labels = token.split('.')
                if (parseStrictIpv4(v4Labels) == null) return null
                val o0 = v4Labels[0].toInt()
                val o1 = v4Labels[1].toInt()
                val o2 = v4Labels[2].toInt()
                val o3 = v4Labels[3].toInt()
                out += (o0 shl 8) or o1
                out += (o2 shl 8) or o3
            } else {
                if (token.length > 4) return null
                for (ch in token) {
                    val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
                    if (!isHex) return null
                }
                out += token.toInt(16)
            }
        }
        return out
    }

    private fun formatRfc5952(groups: List<Int>): String {
        // Find the longest run of consecutive 0 groups of length >= 2 (leftmost wins ties).
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in groups.indices) {
            if (groups[i] == 0) {
                if (curStart == -1) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return groups.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < groups.size) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
            } else {
                if (i > 0 && i != bestStart + bestLen) sb.append(':')
                sb.append(groups[i].toString(16))
                i++
            }
        }
        return sb.toString()
    }
}

/**
 * Allowed destination constraints for a vault item (`RAVEN-R7.md` §§6, 9).
 *
 * Stored in R7d/R7e and enforced at substitution time in R9 (`crow-browser` / `AndroidApp`).
 * [VaultItemKind.Login] and [VaultItemKind.Card] unconditionally lock [allowUnbound] to `false`.
 */
public data class VaultBinding(
    /** Normalized lowercase ASCII/IDNA domains or explicit IP literals permitted to receive this item. */
    val allowedDomains: Set<String> = emptySet(),
    /** Exact Android package names permitted to receive this item. */
    val allowedApps: Set<String> = emptySet(),
    /** Whether substitution is allowed for targets not listed above; always `false` for `Login`/`Card`. */
    val allowUnbound: Boolean = false,
) {
    /** Returns `true` if [host] matches any domain in [allowedDomains]. */
    public fun matchesDomain(host: String): Boolean =
        allowedDomains.any { VaultDomains.matchesDomain(host, it) }

    /** Returns `true` if [packageName] is valid and explicitly present in [allowedApps]. */
    public fun matchesApp(packageName: String): Boolean {
        val normalized = VaultDomains.normalizePackageName(packageName) ?: return false
        return normalized in allowedApps
    }

    /**
     * Normalizes every entry in [allowedDomains] and [allowedApps] (throwing
     * [IllegalArgumentException] on any malformed entry) and enforces [kind]'s high-value lock on
     * [allowUnbound].
     */
    public fun enforcedFor(kind: VaultItemKind): VaultBinding {
        val domains =
            allowedDomains.mapTo(LinkedHashSet()) { raw ->
                VaultDomains.normalizeDomain(raw)
                    ?: throw IllegalArgumentException("Invalid vault bound domain: '$raw'")
            }
        val apps =
            allowedApps.mapTo(LinkedHashSet()) { raw ->
                VaultDomains.normalizePackageName(raw)
                    ?: throw IllegalArgumentException("Invalid vault bound Android package: '$raw'")
            }
        return VaultBinding(
            allowedDomains = domains,
            allowedApps = apps,
            allowUnbound = if (kind.isHighValue) false else allowUnbound,
        )
    }
}

/**
 * Per-item access and confirmation policy (`RAVEN-R7.md` §§6, 9).
 *
 * Defaults to least privilege ([allowedAgents] empty: no raven can see the item exists until
 * explicitly granted) with [requireApproval] and [requireBiometrics] both `true`.
 * [VaultItemKind.Login] and [VaultItemKind.Card] lock both booleans to `true`.
 */
public data class VaultItemPolicy(
    /** Agent identifiers permitted to reference this vault item. */
    val allowedAgents: Set<String> = emptySet(),
    /** Whether using this item always pauses for person approval; locked `true` for `Login`/`Card`. */
    val requireApproval: Boolean = true,
    /** Whether unlocking/revealing this item requires biometrics or screen lock; locked `true` for `Login`/`Card`. */
    val requireBiometrics: Boolean = true,
) {
    /**
     * Cleans blank agent IDs and enforces [kind]'s immutable high-value locks (`requireApproval`
     * and `requireBiometrics` locked `true` for [VaultItemKind.Login] and [VaultItemKind.Card]).
     */
    public fun enforcedFor(kind: VaultItemKind): VaultItemPolicy {
        val agents = allowedAgents.mapNotNullTo(LinkedHashSet()) { it.trim().ifEmpty { null } }
        return if (kind.isHighValue) {
            VaultItemPolicy(
                allowedAgents = agents,
                requireApproval = true,
                requireBiometrics = true,
            )
        } else {
            VaultItemPolicy(
                allowedAgents = agents,
                requireApproval = requireApproval,
                requireBiometrics = requireBiometrics,
            )
        }
    }
}

/**
 * Non-secret descriptor of one encrypted vault item (`RAVEN-R7.md` §§6, 9).
 *
 * Stored in `meta.json` so policy, bindings, and UI labels can be inspected or updated without
 * decrypting secret payloads or prompting for biometrics. Never holds secret field values.
 */
public data class VaultItemDescriptor(
    /** Dot-free item slug matching `[a-z0-9][a-z0-9_-]{0,39}`. */
    val id: String,
    /** Item kind governing standard field names and high-value policy locks. */
    val kind: VaultItemKind,
    /** Human-readable display title (for example `"Visa main"` or `"Amazon login"`). */
    val label: String,
    /** Optional non-secret UI hint (for example `"•••• 4242"`); never shown to models. */
    val maskedHint: String = "",
    /** Bound domains and Android apps permitted for this item. */
    val bindings: VaultBinding = VaultBinding(),
    /** Per-item agent allow-list and approval/biometric requirements. */
    val policy: VaultItemPolicy = VaultItemPolicy(),
    /** Names of encrypted fields stored in this item's blob (never their values). */
    val fieldNames: Set<String> = emptySet(),
    /** `true` when the Keystore key protecting this item was permanently invalidated and needs re-entry. */
    val keyInvalidated: Boolean = false,
    /** Epoch creation timestamp in milliseconds. */
    val createdAtMillis: Long = 0L,
    /** Epoch last-modification timestamp in milliseconds. */
    val updatedAtMillis: Long = 0L,
)

/** Outcome recorded in the vault's tamper-evident audit log (`RAVEN-R7.md` §§6, 9). */
public enum class VaultAuditOutcome {
    /** A new vault item was created. */
    Created,

    /** An existing item's fields, policy, or bindings were updated. */
    Updated,

    /** A vault item was deleted. */
    Deleted,

    /** The person revealed fields inside the Vault UI (behind biometrics when required). */
    RevealedInUi,

    /** A placeholder was substituted at a trusted execution boundary (R9+). */
    Substituted,

    /** Access was blocked by item policy or missing agent permission. */
    BlockedPolicy,

    /** Access was blocked because the target domain/app did not match [VaultBinding]. */
    BlockedTarget,

    /** Access was blocked due to untrusted taint escalation rules. */
    BlockedTainted,

    /** Biometric or screen-lock confirmation failed or was cancelled. */
    BiometricFailed,
}

/**
 * Single immutable entry in the vault audit log (`audit.wal`, `RAVEN-R7.md` §§6, 9).
 *
 * Contains only identifiers, field names, target descriptors, and outcomes — **never secret values**.
 */
public data class VaultAuditEntry(
    /** Epoch timestamp in milliseconds when the event occurred. */
    val timestampMillis: Long,
    /** Vault item slug affected. */
    val itemId: String,
    /** Names of fields touched (never values). */
    val fields: List<String>,
    /** Agent ID involved, or `null` for direct person UI actions. */
    val agentId: String?,
    /** Run ID involved, or `null` outside an agent run. */
    val runId: String?,
    /** Tool call ID involved, or `null` outside a tool call. */
    val callId: String?,
    /** Optional target description (domain, package name, or UI action; never a secret value). */
    val target: String?,
    /** Result of the operation. */
    val outcome: VaultAuditOutcome,
)

/**
 * Pure-JVM metadata, policy, and audit interface for the encrypted vault (`RAVEN-R7.md` §§6, 9).
 *
 * Implemented on Android by `AndroidVaultStore` (`crow-agent-android`) backed by
 * `BiometricSecretStore`, atomic `meta.json`, and CRC32 `audit.wal`, and in pure-JVM tests by
 * [InMemoryVaultStore].
 */
public interface VaultStore {
    /**
     * Lists non-secret item descriptors. When [agentId] is non-null, returns **only** items whose
     * [VaultItemPolicy.allowedAgents] contains [agentId] (no existence oracle for other agents).
     */
    public fun listDescriptors(agentId: String? = null): List<VaultItemDescriptor>

    /** Returns the descriptor for [id], or `null` if no such item exists. */
    public fun descriptor(id: String): VaultItemDescriptor?

    /**
     * Updates [id]'s [policy] (and optionally [bindings]) without touching encrypted secret blobs
     * or prompting for biometrics. High-value locks for [VaultItemKind.Login] and
     * [VaultItemKind.Card] are always enforced.
     */
    public fun updatePolicy(id: String, policy: VaultItemPolicy, bindings: VaultBinding? = null)

    /**
     * Removes [agentId] from every vault item's [VaultItemPolicy.allowedAgents], typically invoked
     * when deleting an agent so a future agent reusing its slug inherits zero vault access.
     */
    public fun revokeAgentEverywhere(agentId: String)

    /** Deletes item [id] and its encrypted secret blob, recording [VaultAuditOutcome.Deleted]. */
    public fun delete(id: String)

    /**
     * Returns up to [limit] audit entries sorted newest-first. Entries never contain secret values.
     */
    public fun auditEntries(limit: Int = 200): List<VaultAuditEntry>

    /**
     * Keeps this store usable until the returned handle closes, even if the store's owner closes it
     * meanwhile. Take it before handing the store to work that outlives the caller, such as revoking
     * a deleted agent's grants in the background. Closing the handle twice is harmless.
     *
     * The default suits a store that never closes. A store that does close overrides this, and any
     * wrapper forwards it to the store it wraps.
     *
     * @throws IllegalStateException if the store is already closed.
     */
    public fun keepOpen(): AutoCloseable = AutoCloseable {}
}

/**
 * Thread-safe pure-JVM in-memory [VaultStore] for unit tests, host tools, and previews.
 *
 * Enforces the same slug validation, domain/package normalization, high-value policy locks, and
 * audit logging invariants as `AndroidVaultStore`.
 */
public class InMemoryVaultStore(
    private val clock: AgentClock = SystemAgentClock,
) : VaultStore {
    private val lock = Any()
    private val items = LinkedHashMap<String, VaultItemDescriptor>()
    private val audit = ArrayList<VaultAuditEntry>()

    /** Inserts or updates a descriptor in memory (useful for seeding tests and previews). */
    public fun upsertDescriptor(descriptor: VaultItemDescriptor): VaultItemDescriptor {
        VaultIds.requireValidItemId(descriptor.id)
        require(descriptor.label.isNotBlank()) { "Vault item label must not be blank" }
        val cleanFields =
            descriptor.fieldNames.mapTo(LinkedHashSet()) { VaultIds.requireValidFieldName(it) }
        val safeBindings = descriptor.bindings.enforcedFor(descriptor.kind)
        val safePolicy = descriptor.policy.enforcedFor(descriptor.kind)
        return synchronized(lock) {
            val now = clock.nowMillis()
            val existing = items[descriptor.id]
            val stored =
                descriptor.copy(
                    label = descriptor.label.trim(),
                    bindings = safeBindings,
                    policy = safePolicy,
                    fieldNames = cleanFields,
                    createdAtMillis =
                        existing?.createdAtMillis
                            ?: descriptor.createdAtMillis.takeIf { it > 0L }
                            ?: now,
                    updatedAtMillis = descriptor.updatedAtMillis.takeIf { it > 0L } ?: now,
                )
            items[stored.id] = stored
            audit +=
                VaultAuditEntry(
                    timestampMillis = now,
                    itemId = stored.id,
                    fields = cleanFields.sorted(),
                    agentId = null,
                    runId = null,
                    callId = null,
                    target = null,
                    outcome = if (existing == null) VaultAuditOutcome.Created else VaultAuditOutcome.Updated,
                )
            stored
        }
    }

    override fun listDescriptors(agentId: String?): List<VaultItemDescriptor> =
        synchronized(lock) {
            if (agentId == null) {
                items.values.toList()
            } else {
                items.values.filter { agentId in it.policy.allowedAgents }
            }
        }

    override fun descriptor(id: String): VaultItemDescriptor? = synchronized(lock) { items[id] }

    override fun updatePolicy(id: String, policy: VaultItemPolicy, bindings: VaultBinding?) {
        synchronized(lock) {
            val current =
                items[id] ?: throw IllegalArgumentException("Unknown vault item '$id'")
            val nextPolicy = policy.enforcedFor(current.kind)
            val nextBindings = bindings?.enforcedFor(current.kind) ?: current.bindings
            val now = clock.nowMillis()
            items[id] =
                current.copy(
                    policy = nextPolicy,
                    bindings = nextBindings,
                    updatedAtMillis = now,
                )
            audit +=
                VaultAuditEntry(
                    timestampMillis = now,
                    itemId = id,
                    fields = emptyList(),
                    agentId = null,
                    runId = null,
                    callId = null,
                    target = null,
                    outcome = VaultAuditOutcome.Updated,
                )
        }
    }

    override fun revokeAgentEverywhere(agentId: String) {
        if (agentId.isBlank()) return
        synchronized(lock) {
            val now = clock.nowMillis()
            for ((id, desc) in items.entries.toList()) {
                if (agentId in desc.policy.allowedAgents) {
                    val nextPolicy =
                        desc.policy
                            .copy(allowedAgents = desc.policy.allowedAgents - agentId)
                            .enforcedFor(desc.kind)
                    items[id] = desc.copy(policy = nextPolicy, updatedAtMillis = now)
                    audit +=
                        VaultAuditEntry(
                            timestampMillis = now,
                            itemId = id,
                            fields = emptyList(),
                            agentId = agentId,
                            runId = null,
                            callId = null,
                            target = null,
                            outcome = VaultAuditOutcome.Updated,
                        )
                }
            }
        }
    }

    override fun delete(id: String) {
        synchronized(lock) {
            val removed = items.remove(id) ?: return
            audit +=
                VaultAuditEntry(
                    timestampMillis = clock.nowMillis(),
                    itemId = removed.id,
                    fields = removed.fieldNames.sorted(),
                    agentId = null,
                    runId = null,
                    callId = null,
                    target = null,
                    outcome = VaultAuditOutcome.Deleted,
                )
        }
    }

    override fun auditEntries(limit: Int): List<VaultAuditEntry> {
        require(limit >= 0) { "limit must be non-negative: $limit" }
        if (limit == 0) return emptyList()
        return synchronized(lock) {
            audit.asReversed().take(limit)
        }
    }
}
