package crow.system

import crow.runtime.ProcessHost
import crow.signals.Equality
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal

/**
 * Deterministic [Biometrics] for tests (`SYSTEM.md` "Testing").
 *
 * Installed by [ProcessHost.biometrics] on any non-Android [ProcessHost], or constructed directly.
 * Defaults to [BiometricAvailability.StrongBiometric] and answers every prompt with
 * [BiometricResult.Authenticated]; script [nextResults] for cancels and errors. Like the real one, it
 * refuses with [BiometricResult.Unavailable] when nothing can confirm the person for the request,
 * and [openSecuritySettings] fails while the bound [ProcessHost.isForeground] is `false`.
 *
 * @param process Optional [ProcessHost] whose foreground state [openSecuritySettings] checks.
 */
public class FakeBiometrics(private val process: ProcessHost? = null) : Biometrics {
    private val lock = Any()
    private val scripted = ArrayDeque<BiometricResult>()
    private val asked = ArrayList<BiometricRequest>()
    private var settingsOpened = 0

    private val availabilitySignal =
        externalSignal(
            initial = BiometricAvailability.StrongBiometric,
            equality = Equality.Structural,
            lane = Lane.Immediate,
        )

    override val availability: Read<BiometricAvailability> = availabilitySignal

    /** Changes what the device can confirm with, as if the person changed their lock. */
    public fun setAvailability(availability: BiometricAvailability) {
        availabilitySignal.value = availability
    }

    /** Answers the next prompts in order; once empty, prompts answer [BiometricResult.Authenticated]. */
    public fun nextResults(vararg results: BiometricResult) {
        synchronized(lock) { scripted.addAll(results) }
    }

    /** Every request shown, in order (refused ones included). */
    public val requests: List<BiometricRequest>
        get() = synchronized(lock) { asked.toList() }

    /** How many times [openSecuritySettings] succeeded. */
    public val securitySettingsOpened: Int
        get() = synchronized(lock) { settingsOpened }

    override suspend fun authenticate(request: BiometricRequest): BiometricResult {
        val now = availabilitySignal.peek()
        synchronized(lock) { asked += request }
        // Same refusal rule as the platform: never a silent tap.
        if (
            authPlan(
                sdkInt = 35,
                availability = now,
                allowDeviceCredential = request.allowDeviceCredential,
                hasCrypto = request.cryptoCipher != null,
            ) == null
        ) {
            return BiometricResult.Unavailable(now, AndroidBiometrics.unavailableMessage(now))
        }
        return synchronized(lock) { scripted.removeFirstOrNull() } ?: BiometricResult.Authenticated
    }

    override fun openSecuritySettings(): Boolean {
        if (process != null && !process.isForeground.peek()) return false
        synchronized(lock) { settingsOpened++ }
        return true
    }
}
