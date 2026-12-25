package crow.agent.android

import android.content.Context
import crow.agent.AgentClock
import crow.agent.SystemAgentClock
import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultBinding
import crow.agent.VaultIds
import crow.agent.VaultItemDescriptor
import crow.agent.VaultItemKind
import crow.agent.VaultItemPolicy
import crow.agent.VaultStore
import crow.schema.JsonParser
import crow.schema.JsonValue
import crow.schema.ParseResult
import crow.store.BiometricSecretStore
import crow.store.FileAppendOnlyLog
import crow.store.SecretKeyTier
import crow.store.SecretReadResult
import crow.store.openBiometricSecretStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher

/**
 * Result of revealing encrypted field values from [AndroidVaultStore] (`RAVEN-R7.md` §6).
 *
 * Plaintext field maps are never exposed via [toString].
 */
public sealed interface VaultFieldReadResult {
    /** Decryption succeeded; callers should avoid persisting or logging [fields]. */
    public data class Value(val fields: Map<String, String>) : VaultFieldReadResult {
        override fun toString(): String = "VaultFieldReadResult.Value(<redacted>)"
    }

    /** No vault item exists under the requested id. */
    public data object Missing : VaultFieldReadResult

    /**
     * The Keystore key protecting this item was permanently invalidated. The descriptor remains in
     * `meta.json` with [VaultItemDescriptor.keyInvalidated] set to `true` and sibling tiers remain
     * intact so the person can re-enter or delete the affected item.
     */
    public data object KeyInvalidated : VaultFieldReadResult

    /** Revealing this item requires fresh biometric or screen-lock confirmation. */
    public data object AuthRequired : VaultFieldReadResult
}

/**
 * Android encrypted [VaultStore] persisted under `context.noBackupFilesDir/crow-secret-vault/`
 * (`RAVEN-R7.md` §§1, 6, 8–9).
 *
 * Storage layout:
 * - `meta.json`: atomic temp+fsync+move non-secret descriptors (`id`, `kind`, `label`, `maskedHint`,
 *   normalized `bindings`, enforced `policy`, `fieldNames`, `keyInvalidated`, timestamps).
 * - `standard.bin` + `locked.bin`: AES-256-GCM encrypted per-item field blobs managed by
 *   [BiometricSecretStore]. Updating policies, bindings, or revoking agents touches only
 *   `meta.json` and `audit.wal` — never `locked.bin` or Keystore.
 * - `audit.wal`: CRC32-framed [FileAppendOnlyLog] recording every mutation, reveal, and failure
 *   with **zero secret values**.
 *
 * Lazy-loaded on first access so constructing on the UI thread performs zero disk I/O. Thread-safe.
 */
public class AndroidVaultStore(
    /** Backing directory (default `context.noBackupFilesDir/crow-secret-vault/`). */
    public val dir: File,
    private val secretStore: BiometricSecretStore,
    private val clock: AgentClock = SystemAgentClock,
    private val fsync: Boolean = true,
) : VaultStore, AutoCloseable {

    /** Opens the default encrypted vault under `context.noBackupFilesDir/crow-secret-vault/`. */
    public constructor(
        context: Context,
        clock: AgentClock = SystemAgentClock,
    ) : this(
        dir = File(context.noBackupFilesDir, VAULT_DIR_NAME),
        secretStore = openBiometricSecretStore(context),
        clock = clock,
        fsync = true,
    )

    private val metaFile: File = File(dir, META_FILE_NAME)
    private val auditFile: File = File(dir, AUDIT_FILE_NAME)

    private val lock = Any()
    private var metaLoaded: Boolean = false
    private val items = LinkedHashMap<String, VaultItemDescriptor>()
    private var auditLog: FileAppendOnlyLog? = null
    private var closed: Boolean = false

    // Guards the two fields below. Separate from [lock], which is held across disk writes: closing on
    // the UI thread must not wait for the background work that is keeping the store open.
    private val holdsLock = Any()
    private var holds: Int = 0
    private var closeRequested: Boolean = false

    override fun listDescriptors(agentId: String?): List<VaultItemDescriptor> =
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            if (agentId == null) {
                items.values.toList()
            } else {
                items.values.filter { agentId in it.policy.allowedAgents }
            }
        }

    override fun descriptor(id: String): VaultItemDescriptor? =
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            items[id]
        }

    override fun updatePolicy(id: String, policy: VaultItemPolicy, bindings: VaultBinding?) {
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val current = items[id] ?: throw IllegalArgumentException("Unknown vault item '$id'")
            val nextPolicy = policy.enforcedFor(current.kind)
            val currentTier = secretStore.tierOf(id)
            if (nextPolicy.requireBiometrics && currentTier == SecretKeyTier.Standard) {
                throw IllegalArgumentException(
                    "Vault item '$id' is stored in Standard tier; re-encrypt via saveItem(..., tier = Biometric/DeviceCredential) to require biometrics"
                )
            }
            if (!nextPolicy.requireBiometrics && currentTier != null && currentTier != SecretKeyTier.Standard) {
                throw IllegalArgumentException(
                    "Vault item '$id' is stored in $currentTier tier; unlock and re-save via saveItem(..., tier = Standard) to remove biometric protection"
                )
            }
            val nextBindings = bindings?.enforcedFor(current.kind) ?: current.bindings
            val now = clock.nowMillis()
            val updated =
                current.copy(
                    policy = nextPolicy,
                    bindings = nextBindings,
                    updatedAtMillis = now,
                )
            items[id] = updated
            try {
                persistMetaLocked()
            } catch (e: Exception) {
                items[id] = current
                throw e
            }
            appendAuditLocked(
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
            )
        }
    }

    override fun revokeAgentEverywhere(agentId: String) {
        if (agentId.isBlank()) return
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val now = clock.nowMillis()
            val snapshot = LinkedHashMap(items)
            val revokedIds = ArrayList<String>()
            for ((id, desc) in items.entries.toList()) {
                if (agentId in desc.policy.allowedAgents) {
                    val nextPolicy =
                        desc.policy
                            .copy(allowedAgents = desc.policy.allowedAgents - agentId)
                            .enforcedFor(desc.kind)
                    items[id] = desc.copy(policy = nextPolicy, updatedAtMillis = now)
                    revokedIds += id
                }
            }
            if (revokedIds.isEmpty()) return
            try {
                persistMetaLocked()
            } catch (e: Exception) {
                items.clear()
                items.putAll(snapshot)
                throw e
            }
            for (id in revokedIds) {
                appendAuditLocked(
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
                )
            }
        }
    }

    /**
     * Atomically removes [agentId] from item [id]'s [VaultItemPolicy.allowedAgents] under a single
     * store lock without touching encrypted secret blobs, returning `true` if access was removed.
     */
    public fun revokeAgentFromItem(id: String, agentId: String): Boolean {
        if (id.isBlank() || agentId.isBlank()) return false
        return synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val current = items[id] ?: return@synchronized false
            if (agentId !in current.policy.allowedAgents) return@synchronized false
            val now = clock.nowMillis()
            val nextPolicy =
                current.policy
                    .copy(allowedAgents = current.policy.allowedAgents - agentId)
                    .enforcedFor(current.kind)
            items[id] = current.copy(policy = nextPolicy, updatedAtMillis = now)
            try {
                persistMetaLocked()
            } catch (e: Exception) {
                items[id] = current
                throw e
            }
            appendAuditLocked(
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
            )
            true
        }
    }

    override fun delete(id: String) {
        if (id.isBlank()) return
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val removed = items.remove(id)
            if (removed == null) {
                secretStore.remove(id)
                return
            }
            try {
                persistMetaLocked()
            } catch (e: Exception) {
                items[id] = removed
                throw e
            }
            secretStore.remove(id)
            appendAuditLocked(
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
            )
        }
    }

    override fun auditEntries(limit: Int): List<VaultAuditEntry> {
        require(limit >= 0) { "limit must be non-negative: $limit" }
        if (limit == 0) return emptyList()
        return synchronized(lock) {
            checkNotClosedLocked()
            if (auditLog == null && !auditFile.isFile) return@synchronized emptyList()
            val rawEntries = ensureAuditLogLocked().readFrom(afterSeq = 0L)
            val decoded = ArrayList<VaultAuditEntry>(rawEntries.size)
            for (raw in rawEntries) {
                decodeAuditEntry(String(raw.payload, StandardCharsets.UTF_8))?.let { decoded += it }
            }
            decoded.asReversed().take(limit)
        }
    }

    /**
     * Returns the [SecretKeyTier] currently protecting [id]'s encrypted blob, or `null` if absent.
     * Never triggers Keystore authentication.
     */
    public fun keyTierOf(id: String): SecretKeyTier? =
        synchronized(lock) {
            checkNotClosedLocked()
            secretStore.tierOf(id)
        }

    /** Prepares an `ENCRYPT_MODE` [Cipher] for [SecretKeyTier.Biometric], or `null` for other tiers. */
    public fun prepareEncryptCipher(tier: SecretKeyTier): Cipher? =
        synchronized(lock) {
            checkNotClosedLocked()
            secretStore.prepareEncryptCipher(tier)
        }

    /**
     * Prepares a `DECRYPT_MODE` [Cipher] for [id] if stored in [SecretKeyTier.Biometric], or
     * returns `null` if absent, non-biometric, or permanently invalidated.
     */
    public fun prepareDecryptCipher(id: String): Cipher? =
        synchronized(lock) {
            checkNotClosedLocked()
            secretStore.prepareDecryptCipher(id)
        }

    /**
     * Encrypts [fields] under [tier] and persists non-secret metadata to `meta.json` atomically.
     *
     * High-value locks ([VaultItemKind.Login], [VaultItemKind.Card]) are enforced unconditionally,
     * and any item whose enforced policy requires biometrics refuses [SecretKeyTier.Standard].
     * Re-saving a previously invalidated item clears [VaultItemDescriptor.keyInvalidated].
     */
    public fun saveItem(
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
        VaultIds.requireValidItemId(id)
        require(label.isNotBlank()) { "Vault item label must not be blank" }
        require(fields.isNotEmpty()) { "Vault item must contain at least one field" }
        val normalizedFields = LinkedHashMap<String, String>(fields.size)
        for ((k, v) in fields) {
            VaultIds.requireValidFieldName(k)
            normalizedFields[k] = v
        }
        val enforcedPolicy = policy.enforcedFor(kind)
        val enforcedBindings = bindings.enforcedFor(kind)
        if (enforcedPolicy.requireBiometrics) {
            require(tier != SecretKeyTier.Standard) {
                "Vault item '$id' requires biometric or screen-lock protection and cannot use Standard tier"
            }
        }
        val encodedBytes = encodeFieldsJson(normalizedFields).toByteArray(StandardCharsets.UTF_8)
        return synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val existing = items[id]
            require(existing == null || existing.kind == kind) {
                "Cannot change vault item '$id' kind from ${existing?.kind} to $kind; delete and recreate instead"
            }
            try {
                secretStore.put(id, encodedBytes, tier, authenticatedCipher)
            } finally {
                encodedBytes.fill(0)
            }
            val now = clock.nowMillis()
            val descriptor =
                VaultItemDescriptor(
                    id = id,
                    kind = kind,
                    label = label.trim(),
                    maskedHint = sanitizeSingleLine(maskedHint),
                    bindings = enforcedBindings,
                    policy = enforcedPolicy,
                    fieldNames = normalizedFields.keys.toSet(),
                    keyInvalidated = false,
                    createdAtMillis = existing?.createdAtMillis ?: now,
                    updatedAtMillis = now,
                )
            items[id] = descriptor
            try {
                persistMetaLocked()
            } catch (e: Exception) {
                if (existing == null) {
                    items.remove(id)
                    try {
                        secretStore.remove(id)
                    } catch (_: Exception) {
                        // Best-effort rollback of orphaned ciphertext blob.
                    }
                } else {
                    items[id] = existing
                }
                throw e
            }
            appendAuditLocked(
                VaultAuditEntry(
                    timestampMillis = now,
                    itemId = id,
                    fields = descriptor.fieldNames.sorted(),
                    agentId = null,
                    runId = null,
                    callId = null,
                    target = null,
                    outcome = if (existing == null) VaultAuditOutcome.Created else VaultAuditOutcome.Updated,
                )
            )
            descriptor
        }
    }

    /**
     * Decrypts all fields of [id] for UI reveal, recording [VaultAuditOutcome.RevealedInUi] on
     * success (field names only, zero values) or [VaultAuditOutcome.BiometricFailed] when
     * authentication is missing.
     *
     * On [SecretReadResult.KeyInvalidated], marks `keyInvalidated = true` on [id]'s descriptor in
     * `meta.json` without wiping `meta.json` or `standard.bin`.
     */
    public fun revealFields(
        id: String,
        authenticatedCipher: Cipher? = null,
    ): VaultFieldReadResult =
        synchronized(lock) {
            checkNotClosedLocked()
            ensureMetaLoadedLocked()
            val desc = items[id] ?: return@synchronized VaultFieldReadResult.Missing
            if (desc.policy.requireBiometrics && secretStore.tierOf(id) == SecretKeyTier.Standard) {
                appendAuditLocked(
                    VaultAuditEntry(
                        timestampMillis = clock.nowMillis(),
                        itemId = id,
                        fields = desc.fieldNames.sorted(),
                        agentId = null,
                        runId = null,
                        callId = null,
                        target = "ui",
                        outcome = VaultAuditOutcome.BiometricFailed,
                    )
                )
                return@synchronized VaultFieldReadResult.AuthRequired
            }
            when (val res = secretStore.get(id, authenticatedCipher)) {
                SecretReadResult.Missing -> VaultFieldReadResult.Missing
                SecretReadResult.AuthRequired -> {
                    appendAuditLocked(
                        VaultAuditEntry(
                            timestampMillis = clock.nowMillis(),
                            itemId = id,
                            fields = desc.fieldNames.sorted(),
                            agentId = null,
                            runId = null,
                            callId = null,
                            target = "ui",
                            outcome = VaultAuditOutcome.BiometricFailed,
                        )
                    )
                    VaultFieldReadResult.AuthRequired
                }
                SecretReadResult.KeyInvalidated -> {
                    if (!desc.keyInvalidated) {
                        val updated = desc.copy(keyInvalidated = true, updatedAtMillis = clock.nowMillis())
                        items[id] = updated
                        try {
                            persistMetaLocked()
                        } catch (_: Exception) {
                            // Keep in-memory keyInvalidated flag even if disk persist fails transiently.
                        }
                    }
                    VaultFieldReadResult.KeyInvalidated
                }
                is SecretReadResult.Value -> {
                    val decoded =
                        try {
                            decodeFieldsJson(String(res.plaintext, StandardCharsets.UTF_8))
                        } finally {
                            res.plaintext.fill(0)
                        }
                    if (decoded == null) {
                        VaultFieldReadResult.KeyInvalidated
                    } else {
                        appendAuditLocked(
                            VaultAuditEntry(
                                timestampMillis = clock.nowMillis(),
                                itemId = id,
                                fields = decoded.keys.sorted(),
                                agentId = null,
                                runId = null,
                                callId = null,
                                target = "ui",
                                outcome = VaultAuditOutcome.RevealedInUi,
                            )
                        )
                        VaultFieldReadResult.Value(decoded)
                    }
                }
            }
        }

    /** Appends an explicit [VaultAuditEntry] to `audit.wal` (never pass secret values). */
    public fun recordAudit(entry: VaultAuditEntry) {
        synchronized(lock) {
            checkNotClosedLocked()
            appendAuditLocked(entry)
        }
    }

    override fun keepOpen(): AutoCloseable {
        synchronized(holdsLock) {
            check(!closeRequested) { "AndroidVaultStore is closed" }
            holds++
        }
        val released = AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) {
                val last = synchronized(holdsLock) { --holds == 0 && closeRequested }
                if (last) closeNow()
            }
        }
    }

    /**
     * Closes the store, or, while [keepOpen] handles are out, returns at once and lets the last of
     * them close it on its own thread. No new handle is given out after this. Idempotent.
     */
    override fun close() {
        val now =
            synchronized(holdsLock) {
                closeRequested = true
                holds == 0
            }
        if (now) closeNow()
    }

    private fun closeNow() {
        synchronized(lock) {
            if (closed) return
            closed = true
            try {
                auditLog?.close()
            } catch (_: Exception) {
                // Best-effort close on shutdown.
            }
            auditLog = null
        }
    }

    override fun toString(): String = "AndroidVaultStore"

    private fun checkNotClosedLocked() {
        check(!closed) { "AndroidVaultStore is closed" }
    }

    private fun ensureAuditLogLocked(): FileAppendOnlyLog {
        auditLog?.let { return it }
        if (!dir.isDirectory) dir.mkdirs()
        return FileAppendOnlyLog(auditFile, syncOnWrite = fsync).also { auditLog = it }
    }

    private fun appendAuditLocked(entry: VaultAuditEntry) {
        val json = encodeAuditEntry(entry).toByteArray(StandardCharsets.UTF_8)
        ensureAuditLogLocked().append(json, entry.timestampMillis)
    }

    private fun ensureMetaLoadedLocked() {
        if (metaLoaded) return
        if (!metaFile.isFile) {
            metaLoaded = true
            return
        }
        // IOException propagates with metaLoaded == false so a transient read failure never wipes
        // existing descriptors on a subsequent write.
        val text = metaFile.readText(StandardCharsets.UTF_8)
        metaLoaded = true
        if (text.isBlank()) return
        val root = (JsonParser.parse(text) as? ParseResult.Success)?.value as? JsonValue.Obj
        val arr = root?.fields?.get("items") as? JsonValue.Arr
        if (arr == null) {
            try {
                metaFile.copyTo(File(metaFile.path + ".corrupt"), overwrite = true)
            } catch (_: Exception) {
                // Best-effort preservation of corrupt metadata for diagnosis.
            }
            return
        }
        for (elem in arr.elements) {
            val obj = elem as? JsonValue.Obj ?: continue
            val desc = decodeDescriptor(obj) ?: continue
            items[desc.id] = desc
        }
    }

    private fun persistMetaLocked() {
        val root =
            JsonValue.Obj(
                linkedMapOf(
                    "version" to JsonValue.Number(META_VERSION.toString()),
                    "items" to JsonValue.Arr(items.values.map { encodeDescriptor(it) }),
                )
            )
        writeAtomically(metaFile, root.toJsonString())
    }

    private fun writeAtomically(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Could not create vault directory")
        }
        val tmp = File(parent ?: File("."), "${target.name}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                if (fsync) fos.channel.force(true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private companion object {
        // Not `crow-vault`: crow-ui's saved-state spill owns that directory and deletes, at every
        // start, any file it didn't write.
        const val VAULT_DIR_NAME = "crow-secret-vault"
        const val META_FILE_NAME = "meta.json"
        const val AUDIT_FILE_NAME = "audit.wal"
        const val META_VERSION = 1

        fun sanitizeSingleLine(raw: String): String =
            raw.replace(Regex("[\\p{Cntrl}]+"), " ").trim()

        fun encodeFieldsJson(fields: Map<String, String>): String {
            val obj = LinkedHashMap<String, JsonValue>(fields.size)
            for ((k, v) in fields) obj[k] = JsonValue.Str(v)
            return JsonValue.Obj(obj).toJsonString()
        }

        fun decodeFieldsJson(raw: String): Map<String, String>? {
            val obj = (JsonParser.parse(raw) as? ParseResult.Success)?.value as? JsonValue.Obj
                ?: return null
            val out = LinkedHashMap<String, String>(obj.fields.size)
            for ((k, v) in obj.fields) {
                val str = (v as? JsonValue.Str)?.value ?: return null
                out[k] = str
            }
            return out
        }

        fun encodeDescriptor(d: VaultItemDescriptor): JsonValue.Obj =
            JsonValue.Obj(
                linkedMapOf(
                    "id" to JsonValue.Str(d.id),
                    "kind" to JsonValue.Str(d.kind.name),
                    "label" to JsonValue.Str(d.label),
                    "maskedHint" to JsonValue.Str(d.maskedHint),
                    "bindings" to
                        JsonValue.Obj(
                            linkedMapOf(
                                "allowedDomains" to
                                    JsonValue.Arr(d.bindings.allowedDomains.map { JsonValue.Str(it) }),
                                "allowedApps" to
                                    JsonValue.Arr(d.bindings.allowedApps.map { JsonValue.Str(it) }),
                                "allowUnbound" to JsonValue.Bool(d.bindings.allowUnbound),
                            )
                        ),
                    "policy" to
                        JsonValue.Obj(
                            linkedMapOf(
                                "allowedAgents" to
                                    JsonValue.Arr(d.policy.allowedAgents.map { JsonValue.Str(it) }),
                                "requireApproval" to JsonValue.Bool(d.policy.requireApproval),
                                "requireBiometrics" to JsonValue.Bool(d.policy.requireBiometrics),
                            )
                        ),
                    "fieldNames" to JsonValue.Arr(d.fieldNames.sorted().map { JsonValue.Str(it) }),
                    "keyInvalidated" to JsonValue.Bool(d.keyInvalidated),
                    "createdAtMillis" to JsonValue.Number(d.createdAtMillis.toString()),
                    "updatedAtMillis" to JsonValue.Number(d.updatedAtMillis.toString()),
                )
            )

        fun decodeDescriptor(obj: JsonValue.Obj): VaultItemDescriptor? {
            val id = (obj.fields["id"] as? JsonValue.Str)?.value ?: return null
            if (!VaultIds.isValidItemId(id)) return null
            val kindName = (obj.fields["kind"] as? JsonValue.Str)?.value ?: return null
            val kind = VaultItemKind.entries.firstOrNull { it.name == kindName } ?: return null
            val label = (obj.fields["label"] as? JsonValue.Str)?.value?.trim()?.ifEmpty { null }
                ?: return null
            val maskedHint = (obj.fields["maskedHint"] as? JsonValue.Str)?.value.orEmpty()

            val bindingsObj = obj.fields["bindings"] as? JsonValue.Obj
            val rawDomains = stringSet(bindingsObj?.fields?.get("allowedDomains"))
            val rawApps = stringSet(bindingsObj?.fields?.get("allowedApps"))
            val allowUnbound = (bindingsObj?.fields?.get("allowUnbound") as? JsonValue.Bool)?.value ?: false
            val safeBindings =
                try {
                    VaultBinding(
                        allowedDomains = rawDomains,
                        allowedApps = rawApps,
                        allowUnbound = allowUnbound,
                    ).enforcedFor(kind)
                } catch (_: IllegalArgumentException) {
                    // Fail closed if a tampered file contains an invalid domain/app: keep only valid ones.
                    VaultBinding(
                        allowedDomains =
                            rawDomains.mapNotNullTo(LinkedHashSet()) {
                                crow.agent.VaultDomains.normalizeDomain(it)
                            },
                        allowedApps =
                            rawApps.mapNotNullTo(LinkedHashSet()) {
                                crow.agent.VaultDomains.normalizePackageName(it)
                            },
                        allowUnbound = false,
                    ).enforcedFor(kind)
                }

            val policyObj = obj.fields["policy"] as? JsonValue.Obj
            val allowedAgents = stringSet(policyObj?.fields?.get("allowedAgents"))
            val requireApproval =
                (policyObj?.fields?.get("requireApproval") as? JsonValue.Bool)?.value
                    ?: kind.defaultRequireApproval
            val requireBiometrics =
                (policyObj?.fields?.get("requireBiometrics") as? JsonValue.Bool)?.value
                    ?: kind.defaultRequireBiometrics
            val safePolicy =
                VaultItemPolicy(
                    allowedAgents = allowedAgents,
                    requireApproval = requireApproval,
                    requireBiometrics = requireBiometrics,
                ).enforcedFor(kind)

            val fields =
                stringSet(obj.fields["fieldNames"]).filterTo(LinkedHashSet()) {
                    VaultIds.isValidFieldName(it)
                }
            val keyInvalidated = (obj.fields["keyInvalidated"] as? JsonValue.Bool)?.value ?: false
            val createdAt = (obj.fields["createdAtMillis"] as? JsonValue.Number)?.raw?.toLongOrNull() ?: 0L
            val updatedAt = (obj.fields["updatedAtMillis"] as? JsonValue.Number)?.raw?.toLongOrNull() ?: 0L

            return VaultItemDescriptor(
                id = id,
                kind = kind,
                label = label,
                maskedHint = maskedHint,
                bindings = safeBindings,
                policy = safePolicy,
                fieldNames = fields,
                keyInvalidated = keyInvalidated,
                createdAtMillis = createdAt,
                updatedAtMillis = updatedAt,
            )
        }

        fun encodeAuditEntry(e: VaultAuditEntry): String {
            val map = LinkedHashMap<String, JsonValue>()
            map["timestampMillis"] = JsonValue.Number(e.timestampMillis.toString())
            map["itemId"] = JsonValue.Str(e.itemId)
            map["fields"] = JsonValue.Arr(e.fields.map { JsonValue.Str(it) })
            e.agentId?.let { map["agentId"] = JsonValue.Str(it) }
            e.runId?.let { map["runId"] = JsonValue.Str(it) }
            e.callId?.let { map["callId"] = JsonValue.Str(it) }
            e.target?.let { map["target"] = JsonValue.Str(sanitizeSingleLine(it)) }
            map["outcome"] = JsonValue.Str(e.outcome.name)
            return JsonValue.Obj(map).toJsonString()
        }

        fun decodeAuditEntry(raw: String): VaultAuditEntry? {
            val obj = (JsonParser.parse(raw) as? ParseResult.Success)?.value as? JsonValue.Obj
                ?: return null
            val ts = (obj.fields["timestampMillis"] as? JsonValue.Number)?.raw?.toLongOrNull()
                ?: return null
            val itemId = (obj.fields["itemId"] as? JsonValue.Str)?.value ?: return null
            val outcomeName = (obj.fields["outcome"] as? JsonValue.Str)?.value ?: return null
            val outcome = VaultAuditOutcome.entries.firstOrNull { it.name == outcomeName }
                ?: return null
            val fields =
                (obj.fields["fields"] as? JsonValue.Arr)
                    ?.elements
                    ?.mapNotNull { (it as? JsonValue.Str)?.value }
                    ?: emptyList()
            return VaultAuditEntry(
                timestampMillis = ts,
                itemId = itemId,
                fields = fields,
                agentId = (obj.fields["agentId"] as? JsonValue.Str)?.value,
                runId = (obj.fields["runId"] as? JsonValue.Str)?.value,
                callId = (obj.fields["callId"] as? JsonValue.Str)?.value,
                target = (obj.fields["target"] as? JsonValue.Str)?.value,
                outcome = outcome,
            )
        }

        fun stringSet(value: JsonValue?): Set<String> {
            val arr = value as? JsonValue.Arr ?: return emptySet()
            return arr.elements.mapNotNullTo(LinkedHashSet()) { (it as? JsonValue.Str)?.value }
        }
    }
}
