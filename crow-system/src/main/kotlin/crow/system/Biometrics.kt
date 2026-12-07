package crow.system

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.fingerprint.FingerprintManager
import android.os.Build
import android.provider.Settings
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.runWithOwner
import crow.ui.node.androidContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import kotlinx.coroutines.CompletableDeferred

/** How this device can confirm it's the person holding it ([Biometrics.availability]). */
public enum class BiometricAvailability {
    /**
     * A strong (Class 3) biometric is enrolled (API 30+), or a biometric is enrolled on API 28–29.
     */
    StrongBiometric,

    /** A PIN, pattern or password is set, with no strong biometric. */
    DeviceCredentialOnly,

    /** Neither a biometric nor a screen lock is set: nothing can confirm the person. */
    NoDeviceLock,

    /** The platform couldn't be asked (hardware or OS error). */
    Unavailable,
}

/** What the system prompt says ([Biometrics.authenticate]). */
public data class BiometricRequest(
    /** Prompt title, for example "Confirm payment". */
    val title: String,
    /** Optional second line, for example what is about to happen. */
    val subtitle: String? = null,
    /** Label of the button that cancels a biometric-only prompt. */
    val negativeButtonText: String = "Cancel",
    /**
     * `true` to accept the device PIN, pattern or password as well as a biometric. When `false`
     * (or when [cryptoCipher] is non-null), a device without a strong biometric gets
     * [BiometricResult.Unavailable].
     */
    val allowDeviceCredential: Boolean = true,
    /**
     * Optional initialized `AndroidKeyStore` [Cipher] bound to a per-use Strong biometric key
     * (`BiometricPrompt.CryptoObject`, `RAVEN-R7.md` §§5–6). When non-null, only a Strong
     * biometric prompt is permitted and the cipher is unlocked in place on
     * [BiometricResult.Authenticated].
     */
    val cryptoCipher: Cipher? = null,
)

/** Outcome of [Biometrics.authenticate]. */
public sealed interface BiometricResult {
    /** The person passed the prompt. */
    public data object Authenticated : BiometricResult

    /** The person dismissed the prompt or chose its cancel button. */
    public data object Cancelled : BiometricResult

    /**
     * Nothing on the device can confirm the person for this request (for example
     * [BiometricAvailability.NoDeviceLock]); never downgraded to a plain tap.
     */
    public data class Unavailable(
        val availability: BiometricAvailability,
        val message: String,
    ) : BiometricResult

    /** The prompt failed (lockout, hardware error, the app left the foreground). */
    public data class Error(val code: Int, val message: String) : BiometricResult
}

/**
 * Asks the person to confirm with their biometrics or screen lock, from process code
 * (`RAVEN-R7.md` §5): a raven's approval card, a vault reveal.
 *
 * Uses the platform `BiometricPrompt` (API 28+) or the screen-lock confirmation (API 26–29 without
 * a biometric), never AndroidX. A weak (Class 2) biometric never counts: such devices confirm with
 * the screen lock. A device with no screen lock is refused, never confirmed with a tap.
 */
public interface Biometrics {
    /** What this device can confirm with; refreshed when the app returns to the foreground. */
    public val availability: Read<BiometricAvailability>

    /**
     * Shows the system prompt over the app and suspends until the person answers. Call while the
     * app is in the foreground (from a tap); returns [BiometricResult.Error] otherwise. Cancelling
     * the calling coroutine dismisses the prompt.
     */
    public suspend fun authenticate(request: BiometricRequest): BiometricResult

    /**
     * Opens Android's security settings so the person can set a screen lock. Returns `false` when
     * they couldn't be opened (app not in the foreground, no handler). Never throws.
     */
    public fun openSecuritySettings(): Boolean
}

/**
 * [ProcessKey] attaching one [Biometrics] per [ProcessHost]. Tests can pre-install a
 * [FakeBiometrics] under it.
 */
public val BiometricsProcessKey: ProcessKey<Biometrics> = ProcessKey("crow.system.biometrics")

/**
 * Process-scoped [Biometrics] attached lazily via [BiometricsProcessKey]: the platform prompt on an
 * Android `CrowApplication`, a [FakeBiometrics] on a non-Android host such as `TestProcessHost`.
 */
public val ProcessHost.biometrics: Biometrics
    get() =
        getOrPut(BiometricsProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) AndroidBiometrics(this, ctx) else FakeBiometrics(this)
        }

/** How [CrowAuthActivity] confirms the person for one request. */
internal sealed interface AuthPlan {
    /**
     * Platform `BiometricPrompt`. [authenticators] is set on API 30+; [deviceCredentialAllowed] is
     * the API 29 flag; a negative button is shown only when neither lets the screen lock answer.
     */
    data class Prompt(
        val authenticators: Int? = null,
        val deviceCredentialAllowed: Boolean = false,
    ) : AuthPlan {
        val needsNegativeButton: Boolean
            get() =
                !deviceCredentialAllowed &&
                    (authenticators == null ||
                        authenticators and BiometricManager.Authenticators.DEVICE_CREDENTIAL == 0)
    }

    /** `KeyguardManager.createConfirmDeviceCredentialIntent` (API 26–29 without a biometric). */
    data object ConfirmCredential : AuthPlan
}

/**
 * Picks the prompt for [availability] on [sdkInt] (`RAVEN-R7.md` §5 platform matrix), or `null`
 * when nothing may confirm the person for this request.
 */
internal fun authPlan(
    sdkInt: Int,
    availability: BiometricAvailability,
    allowDeviceCredential: Boolean,
    hasCrypto: Boolean = false,
): AuthPlan? {
    val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG
    val credential = BiometricManager.Authenticators.DEVICE_CREDENTIAL
    val allowCred = allowDeviceCredential && !hasCrypto
    return when (availability) {
        BiometricAvailability.NoDeviceLock,
        BiometricAvailability.Unavailable -> null
        BiometricAvailability.StrongBiometric ->
            when {
                sdkInt >= 30 ->
                    AuthPlan.Prompt(authenticators = if (allowCred) strong or credential else strong)
                sdkInt == 29 -> AuthPlan.Prompt(deviceCredentialAllowed = allowCred)
                sdkInt == 28 -> AuthPlan.Prompt()
                // No platform prompt before API 28: availability never reports a biometric there.
                allowCred -> AuthPlan.ConfirmCredential
                else -> null
            }
        BiometricAvailability.DeviceCredentialOnly ->
            when {
                !allowCred -> null
                sdkInt >= 30 -> AuthPlan.Prompt(authenticators = credential)
                else -> AuthPlan.ConfirmCredential
            }
    }
}

/** One authentication in flight, handed from [AndroidBiometrics] to [CrowAuthActivity] by id. */
internal class PendingAuth(val request: BiometricRequest, val plan: AuthPlan) {
    val result: CompletableDeferred<BiometricResult> = CompletableDeferred()

    /** Set by the activity: dismisses its prompt when the caller gives up. */
    @Volatile var dismiss: (() -> Unit)? = null
}

/** In-flight authentications; process-local, so a killed process can never resume one. */
internal object PendingAuths {
    private val byId = ConcurrentHashMap<String, PendingAuth>()

    fun put(pending: PendingAuth): String {
        val id = UUID.randomUUID().toString()
        byId[id] = pending
        return id
    }

    operator fun get(id: String?): PendingAuth? = id?.let(byId::get)

    fun remove(id: String): PendingAuth? = byId.remove(id)
}

/**
 * Android [Biometrics]: availability from `BiometricManager` (API 29+), `FingerprintManager` (API
 * 28) and `KeyguardManager`; prompts hosted by the internal [CrowAuthActivity].
 */
internal class AndroidBiometrics(
    private val process: ProcessHost,
    private val context: Context,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
) : Biometrics {
    private val availabilitySignal =
        externalSignal(
            initial = queryAvailability(context, sdkInt),
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val availability: Read<BiometricAvailability> = availabilitySignal

    init {
        if (!process.owner.isDisposed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                effect({ process.isForeground.value }) { fg, _ ->
                    val was = lastForeground
                    lastForeground = fg
                    // The person may have set or removed a screen lock in Settings meanwhile.
                    if (fg && !was) refresh()
                }
            }
        }
    }

    private fun refresh(): BiometricAvailability {
        val now = queryAvailability(context, sdkInt)
        if (availabilitySignal.peek() != now) availabilitySignal.value = now
        return now
    }

    override suspend fun authenticate(request: BiometricRequest): BiometricResult {
        // Asked fresh and synced to availability so the UI reflects lock changes made in foreground.
        val now = refresh()
        val plan =
            authPlan(
                sdkInt = sdkInt,
                availability = now,
                allowDeviceCredential = request.allowDeviceCredential,
                hasCrypto = request.cryptoCipher != null,
            )
                ?: return BiometricResult.Unavailable(now, unavailableMessage(now))
        if (!process.isForeground.peek()) {
            return BiometricResult.Error(ERROR_NOT_FOREGROUND, "Open the app to confirm")
        }
        val pending = PendingAuth(request, plan)
        val id = PendingAuths.put(pending)
        try {
            val intent =
                Intent(context, CrowAuthActivity::class.java)
                    .putExtra(CrowAuthActivity.EXTRA_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (err: Exception) {
                SystemLog.warn(TAG, "Couldn't show the confirmation prompt", err)
                return BiometricResult.Error(ERROR_NOT_FOREGROUND, "Couldn't show the prompt")
            }
            return pending.result.await()
        } finally {
            PendingAuths.remove(id)
            if (pending.result.complete(BiometricResult.Cancelled)) {
                pending.dismiss?.invoke()
            }
        }
    }

    override fun openSecuritySettings(): Boolean {
        if (!process.isForeground.peek()) return false
        return try {
            context.startActivity(
                Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Couldn't open security settings", err)
            false
        }
    }

    internal companion object {
        private const val TAG = "CrowSystemBiometrics"

        /** [BiometricResult.Error.code] when the prompt can't be shown from the background. */
        const val ERROR_NOT_FOREGROUND: Int = -1

        fun unavailableMessage(availability: BiometricAvailability): String =
            when (availability) {
                BiometricAvailability.NoDeviceLock -> "Set a screen lock in Android Settings"
                BiometricAvailability.DeviceCredentialOnly -> "This needs a fingerprint or face"
                else -> "This device can't confirm it's you"
            }

        @Suppress("DEPRECATION") // FingerprintManager is the only enrollment check on API 28.
        fun queryAvailability(context: Context, sdkInt: Int): BiometricAvailability =
            runCatching {
                    val secure =
                        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
                    val strong =
                        when {
                            sdkInt >= 30 ->
                                context
                                    .getSystemService(BiometricManager::class.java)
                                    ?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                                    BiometricManager.BIOMETRIC_SUCCESS
                            sdkInt == 29 ->
                                context.getSystemService(BiometricManager::class.java)?.canAuthenticate() ==
                                    BiometricManager.BIOMETRIC_SUCCESS
                            sdkInt == 28 -> {
                                val fm = context.getSystemService(FingerprintManager::class.java)
                                fm != null && fm.isHardwareDetected && fm.hasEnrolledFingerprints()
                            }
                            else -> false
                        }
                    // Android requires a screen lock before a biometric can be enrolled; trusting
                    // only the lock keeps a confused biometric service from ever opening a lockless
                    // device.
                    when {
                        !secure -> BiometricAvailability.NoDeviceLock
                        strong -> BiometricAvailability.StrongBiometric
                        else -> BiometricAvailability.DeviceCredentialOnly
                    }
                }
                .getOrDefault(BiometricAvailability.Unavailable)
    }
}
