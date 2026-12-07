package crow.raven.safety

import crow.agent.VaultAuditEntry
import crow.agent.VaultAuditOutcome
import crow.agent.VaultItemDescriptor
import crow.agent.android.VaultFieldReadResult
import crow.store.SecretKeyTier
import crow.system.BiometricAvailability
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.Biometrics

/** What [unlockVaultItem] got: the stored fields (or why they can't be read), or a refusal. */
internal sealed interface VaultUnlock {
    /** The store answered; [result] may still be `KeyInvalidated`, `AuthRequired` or `Missing`. */
    data class Read(val result: VaultFieldReadResult) : VaultUnlock

    /** Nothing was read: [message] says why; [needsScreenLock] offers the security settings. */
    data class Refused(val message: String, val needsScreenLock: Boolean) : VaultUnlock
}

/** Prompt copy for one [unlockVaultItem] call. */
internal class VaultUnlockCopy(
    val title: String,
    val biometricSubtitle: String,
    val credentialSubtitle: String,
    val noScreenLock: String,
)

/**
 * Reads [item]'s fields for the person, asking for their biometrics or screen lock first when its
 * policy or key tier needs it (`RAVEN-R7.md` §6). A Biometric-tier item unlocks its own decrypt
 * cipher in the prompt; a DeviceCredential item opens its key's short window. A cancelled or failed
 * prompt is audited. The Vault list and the item editor both reveal through here, so a fix to the
 * flow can't miss one of them.
 */
internal suspend fun ReactiveVaultStore.unlockVaultItem(
    item: VaultItemDescriptor,
    biometrics: Biometrics?,
    copy: VaultUnlockCopy,
    clock: () -> Long,
    knownTier: SecretKeyTier? = null,
): VaultUnlock {
    val tier = knownTier ?: keyTierOfAsync(item.id)
    val needsAuth =
        item.policy.requireBiometrics ||
            tier == SecretKeyTier.Biometric ||
            tier == SecretKeyTier.DeviceCredential
    if (!needsAuth) return VaultUnlock.Read(revealFieldsAsync(item.id))

    val availability = biometrics?.availability?.peek() ?: BiometricAvailability.Unavailable
    if (
        biometrics == null ||
            availability == BiometricAvailability.NoDeviceLock ||
            availability == BiometricAvailability.Unavailable
    ) {
        val noLock = availability == BiometricAvailability.NoDeviceLock
        return VaultUnlock.Refused(
            if (noLock) copy.noScreenLock else "Biometric confirmation is unavailable on this device.",
            needsScreenLock = noLock,
        )
    }
    val cipher =
        if (tier == SecretKeyTier.Biometric) {
            // Null when the key was invalidated or the entry is gone: the read says which, with no
            // wasted prompt.
            prepareDecryptCipherAsync(item.id) ?: return VaultUnlock.Read(revealFieldsAsync(item.id))
        } else {
            null
        }
    val auth =
        biometrics.authenticate(
            BiometricRequest(
                title = copy.title,
                subtitle = if (cipher != null) copy.biometricSubtitle else copy.credentialSubtitle,
                allowDeviceCredential = cipher == null,
                cryptoCipher = cipher,
            )
        )
    return when (auth) {
        BiometricResult.Authenticated -> VaultUnlock.Read(revealFieldsAsync(item.id, cipher))
        BiometricResult.Cancelled -> {
            auditFailedUnlock(item, clock)
            VaultUnlock.Refused("Unlock cancelled.", needsScreenLock = false)
        }
        is BiometricResult.Unavailable ->
            VaultUnlock.Refused(
                auth.message,
                needsScreenLock = auth.availability == BiometricAvailability.NoDeviceLock,
            )
        is BiometricResult.Error -> {
            auditFailedUnlock(item, clock)
            VaultUnlock.Refused(auth.message, needsScreenLock = false)
        }
    }
}

private suspend fun ReactiveVaultStore.auditFailedUnlock(item: VaultItemDescriptor, clock: () -> Long) {
    recordAuditAsync(
        VaultAuditEntry(
            timestampMillis = clock(),
            itemId = item.id,
            fields = item.fieldNames.sorted(),
            agentId = null,
            runId = null,
            callId = null,
            target = "ui",
            outcome = VaultAuditOutcome.BiometricFailed,
        )
    )
}
