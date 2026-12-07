package crow.raven.safety

import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultBinding
import crow.agent.VaultIds
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.VaultStore
import crow.agent.android.AndroidVaultStore
import crow.agent.android.VaultFieldReadResult
import crow.signals.Read
import crow.signals.Signal
import crow.signals.signal
import crow.store.SecretKeyTier
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reactive UI wrapper over [AndroidVaultStore] keeping every disk, WAL, and Keystore operation
 * strictly on [io] while notifying screens via [version] on [scope]'s thread (`RAVEN-R7.md` §§1,
 * 3, 6, 8).
 */
public class ReactiveVaultStore(
    /** Backing encrypted Android vault store. */
    public val delegate: AndroidVaultStore,
    private val scope: CoroutineScope,
    /** Background dispatcher used for all disk and crypto operations (default [Dispatchers.IO]). */
    public val io: CoroutineContext = Dispatchers.IO,
) : VaultStore, AutoCloseable {
    private val revision = AtomicLong(0L)
    private val _version: Signal<Long> = signal(0L)

    /** Monotonic revision bumped on [scope]'s thread after every mutation or audit append. */
    public val version: Read<Long>
        get() = _version

    override fun listDescriptors(agentId: String?): List<VaultItemDescriptor> =
        delegate.listDescriptors(agentId)

    override fun descriptor(id: String): VaultItemDescriptor? = delegate.descriptor(id)

    override fun updatePolicy(id: String, policy: VaultItemPolicy, bindings: VaultBinding?) {
        delegate.updatePolicy(id, policy, bindings)
        notifyChangedAsync()
    }

    override fun revokeAgentEverywhere(agentId: String) {
        delegate.revokeAgentEverywhere(agentId)
        notifyChangedAsync()
    }

    override fun delete(id: String) {
        delegate.delete(id)
        notifyChangedAsync()
    }

    override fun auditEntries(limit: Int): List<VaultAuditEntry> = delegate.auditEntries(limit)

    override fun close() {
        delegate.close()
    }

    /** Loads all (or [agentId]-permitted) descriptors on [io]. */
    public suspend fun loadDescriptors(agentId: String? = null): List<VaultItemDescriptor> =
        withContext(io) { delegate.listDescriptors(agentId) }

    /** Loads one descriptor on [io]. */
    public suspend fun loadDescriptor(id: String): VaultItemDescriptor? =
        withContext(io) { delegate.descriptor(id) }

    /** Loads up to [limit] audit entries newest-first on [io]. */
    public suspend fun loadAuditEntries(limit: Int = 200): List<VaultAuditEntry> =
        withContext(io) { delegate.auditEntries(limit) }

    /** Reads the [SecretKeyTier] of [id] on [io] without prompting for authentication. */
    public suspend fun keyTierOfAsync(id: String): SecretKeyTier? =
        withContext(io) { delegate.keyTierOf(id) }

    /** Prepares an `ENCRYPT_MODE` [Cipher] for [tier] on [io]. */
    public suspend fun prepareEncryptCipherAsync(tier: SecretKeyTier): Cipher? =
        withContext(io) { delegate.prepareEncryptCipher(tier) }

    /** Prepares a `DECRYPT_MODE` [Cipher] for [id] on [io]. */
    public suspend fun prepareDecryptCipherAsync(id: String): Cipher? =
        withContext(io) { delegate.prepareDecryptCipher(id) }

    /** Encrypts and persists an item on [io], bumping [version] on [scope]'s thread. */
    public suspend fun saveItemAsync(
        id: String,
        kind: VaultItemKind,
        label: String,
        fields: Map<String, String>,
        maskedHint: String = "",
        bindings: VaultBinding = VaultBinding(),
        policy: VaultItemPolicy = kind.defaultPolicy(),
        tier: SecretKeyTier = SecretKeyTier.Biometric,
        authenticatedCipher: Cipher? = null,
    ): VaultItemDescriptor {
        val saved =
            withContext(io) {
                delegate.saveItem(
                    id = id,
                    kind = kind,
                    label = label,
                    fields = fields,
                    maskedHint = maskedHint,
                    bindings = bindings,
                    policy = policy,
                    tier = tier,
                    authenticatedCipher = authenticatedCipher,
                )
            }
        notifyChangedAsync()
        return saved
    }

    /** Decrypts an item's fields on [io] and bumps [version] (audit / invalidation updates). */
    public suspend fun revealFieldsAsync(
        id: String,
        authenticatedCipher: Cipher? = null,
    ): VaultFieldReadResult {
        val result = withContext(io) { delegate.revealFields(id, authenticatedCipher) }
        notifyChangedAsync()
        return result
    }

    /** Updates [id]'s policy and optional bindings on [io] without touching locked blobs. */
    public suspend fun updatePolicyAsync(
        id: String,
        policy: VaultItemPolicy,
        bindings: VaultBinding? = null,
    ) {
        withContext(io) { delegate.updatePolicy(id, policy, bindings) }
        notifyChangedAsync()
    }

    /** Revokes [agentId] from every vault item on [io] and bumps [version]. */
    public suspend fun revokeAgentEverywhereAsync(agentId: String) {
        withContext(io) { delegate.revokeAgentEverywhere(agentId) }
        notifyChangedAsync()
    }

    /**
     * Process-scoped revocation of [agentId] across all vault items on [io], safe to invoke from
     * UI toggles without risking cancellation when the user presses Back (`RAVEN-R7.md` §3).
     */
    public fun revokeAgentEverywhereInBackground(agentId: String): Job =
        scope.launch {
            try {
                withContext(io) { delegate.revokeAgentEverywhere(agentId) }
                bumpVersionOnScopeThread()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort revocation; next load reconciles state.
            }
        }

    /**
     * Process-scoped atomic revocation of [agentId] from a single vault item [itemId] on [io].
     * Reads the latest persisted descriptor on [io] before updating so rapid concurrent revokes of
     * different agents on the same item never overwrite each other.
     */
    public fun revokeAgentFromItemInBackground(itemId: String, agentId: String): Job =
        scope.launch {
            try {
                val changed =
                    withContext(io) {
                        val current = delegate.descriptor(itemId) ?: return@withContext false
                        if (agentId !in current.policy.allowedAgents) return@withContext false
                        val nextPolicy =
                            current.policy.copy(allowedAgents = current.policy.allowedAgents - agentId)
                        delegate.updatePolicy(itemId, nextPolicy)
                        true
                    }
                if (changed) bumpVersionOnScopeThread()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort revocation; next load reconciles state.
            }
        }

    /** Deletes item [id] on [io] and bumps [version]. */
    public suspend fun deleteAsync(id: String) {
        withContext(io) { delegate.delete(id) }
        notifyChangedAsync()
    }

    /** Records an explicit audit entry on [io] and bumps [version]. */
    public suspend fun recordAuditAsync(entry: VaultAuditEntry) {
        withContext(io) { delegate.recordAudit(entry) }
        notifyChangedAsync()
    }

    private fun notifyChangedAsync() {
        val next = revision.incrementAndGet()
        scope.launch {
            if (_version.peek() < next) _version.value = next
        }
    }

    private fun bumpVersionOnScopeThread() {
        val next = revision.incrementAndGet()
        if (_version.peek() < next) _version.value = next
    }
}

/** Pure-JVM formatting, slugging, and non-secret masking helpers for the Vault UI (`RAVEN-R7.md` §6). */
internal object VaultMeta {
    fun kindLabel(kind: VaultItemKind): String =
        when (kind) {
            VaultItemKind.Login -> "Login"
            VaultItemKind.Card -> "Card"
            VaultItemKind.Identity -> "Identity"
            VaultItemKind.Address -> "Address"
            VaultItemKind.SecureNote -> "Secure note"
        }

    fun kindShortLabel(kind: VaultItemKind): String =
        when (kind) {
            VaultItemKind.Login -> "Login"
            VaultItemKind.Card -> "Card"
            VaultItemKind.Identity -> "Identity"
            VaultItemKind.Address -> "Address"
            VaultItemKind.SecureNote -> "Note"
        }

    fun fieldLabel(fieldName: String): String =
        when (fieldName) {
            "username" -> "Username"
            "password" -> "Password"
            "notes" -> "Notes"
            "holder_name" -> "Cardholder name"
            "number" -> "Card number"
            "exp_month" -> "Expiry month"
            "exp_year" -> "Expiry year"
            "cvv" -> "CVV"
            "billing_zip" -> "Billing ZIP"
            "full_name" -> "Full name"
            "email" -> "Email"
            "phone" -> "Phone"
            "date_of_birth" -> "Date of birth"
            "id_number" -> "ID number"
            "recipient" -> "Recipient"
            "line1" -> "Address line 1"
            "line2" -> "Address line 2"
            "city" -> "City"
            "region" -> "State / Region"
            "postal_code" -> "Postal code"
            "country" -> "Country"
            "body" -> "Note"
            else -> fieldName.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
        }

    /** Returns `true` for high-sensitivity fields masked during text entry in the editor. */
    fun isSecretInputField(fieldName: String): Boolean =
        fieldName == "password" || fieldName == "cvv" || fieldName == "id_number"

    /**
     * Computes a non-secret UI hint for locked cards (never passwords, CVVs, or note bodies; never
     * shown to models).
     */
    fun maskedHint(kind: VaultItemKind, fields: Map<String, String>): String =
        when (kind) {
            VaultItemKind.Card -> {
                val digits = fields["number"].orEmpty().filter { it in '0'..'9' }
                if (digits.length >= 4) "•••• ${digits.takeLast(4)}" else ""
            }
            VaultItemKind.Login -> fields["username"].orEmpty().trim().take(40)
            VaultItemKind.Identity ->
                fields["full_name"].orEmpty().trim().ifEmpty { fields["email"].orEmpty().trim() }.take(40)
            VaultItemKind.Address ->
                listOf(fields["city"].orEmpty().trim(), fields["region"].orEmpty().trim())
                    .filter { it.isNotEmpty() }
                    .joinToString(", ")
                    .take(40)
            VaultItemKind.SecureNote -> ""
        }

    /** Generates a unique dot-free slug matching `[a-z0-9][a-z0-9_-]{0,39}` from [label]. */
    fun generateSlug(label: String, kind: VaultItemKind, existingIds: Set<String>): String {
        val raw =
            label
                .lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(32)
                .ifEmpty { kind.name.lowercase(Locale.ROOT) }
        val base = if (VaultIds.isValidItemId(raw)) raw else "item"
        if (base !in existingIds) return base
        var n = 2
        while (true) {
            val suffix = "-$n"
            val candidate = base.take(VaultIds.MAX_LENGTH - suffix.length) + suffix
            if (candidate !in existingIds) return candidate
            n++
        }
    }

    /** Parses comma- or newline-separated host/app entries into a trimmed non-blank list. */
    fun splitEntries(raw: String): List<String> =
        raw.split(',', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** Human-readable description of a [VaultAuditEntry] (zero secret values). */
    fun formatAuditDescription(
        entry: VaultAuditEntry,
        itemLabels: Map<String, String>,
        ravenNames: Map<String, String>,
    ): String {
        val item = itemLabels[entry.itemId] ?: entry.itemId
        val agent = entry.agentId?.let { ravenNames[it] ?: it }
        val fieldsText =
            if (entry.fields.isEmpty()) "" else " (${entry.fields.joinToString(", ")})"
        val targetText =
            entry.target?.takeIf { it.isNotBlank() && it != "ui" }?.let { " on $it" }.orEmpty()
        return when (entry.outcome) {
            VaultAuditOutcome.Created -> "Added $item to vault"
            VaultAuditOutcome.Updated ->
                if (agent != null) "Revoked $agent from $item"
                else "Updated $item"
            VaultAuditOutcome.Deleted -> "Deleted $item from vault"
            VaultAuditOutcome.RevealedInUi -> "Revealed $item$fieldsText"
            VaultAuditOutcome.Substituted ->
                if (agent != null) "$agent used $item$targetText"
                else "Used $item$targetText"
            VaultAuditOutcome.BlockedPolicy ->
                if (agent != null) "Blocked $agent from $item (policy)"
                else "Blocked access to $item (policy)"
            VaultAuditOutcome.BlockedTarget ->
                if (agent != null) "Blocked $agent from $item$targetText (unbound)"
                else "Blocked access to $item$targetText (unbound)"
            VaultAuditOutcome.BlockedTainted ->
                if (agent != null) "Blocked $agent from $item (untrusted input)"
                else "Blocked access to $item (untrusted input)"
            VaultAuditOutcome.BiometricFailed ->
                "Biometric unlock failed for $item"
        }
    }
}
