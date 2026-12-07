package crow.system

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.fingerprint.FingerprintManager
import android.provider.Settings
import crow.runtime.TestProcessHost
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowFingerprintManager

/**
 * [AndroidBiometrics] across the `RAVEN-R7.md` §5 platform matrix: what each API level reports and
 * which prompt it shows, the screen-lock confirmation hosted by [CrowAuthActivity], and the
 * no-screen-lock refusal.
 */
@RunWith(RobolectricTestRunner::class)
class BiometricsAndroidTest {

    /** A prompt nobody answers must fail the test, not hang the build. */
    private fun bounded(body: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(10_000) { body() } }

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    private fun secure(on: Boolean) {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(on)
    }

    private fun biometricManager(canAuthenticate: Boolean, type: Int) {
        val shadow: ShadowBiometricManager = Shadow.extract(context.getSystemService(BiometricManager::class.java))
        shadow.setCanAuthenticate(canAuthenticate)
        shadow.setAuthenticatorType(type)
    }

    private fun availability(): BiometricAvailability =
        AndroidBiometrics.queryAvailability(context, android.os.Build.VERSION.SDK_INT)

    @Test
    @Config(sdk = [35])
    fun api35StrongBiometricCountsAndWeakOnlyFallsBackToTheScreenLock() {
        secure(true)
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_STRONG)
        assertEquals(BiometricAvailability.StrongBiometric, availability())
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_WEAK)
        assertEquals(BiometricAvailability.DeviceCredentialOnly, availability())
        assertEquals(
            AuthPlan.Prompt(authenticators = BiometricManager.Authenticators.DEVICE_CREDENTIAL),
            authPlan(35, availability(), allowDeviceCredential = true),
        )
        biometricManager(canAuthenticate = false, type = BiometricManager.Authenticators.BIOMETRIC_WEAK)
        secure(false)
        assertEquals(BiometricAvailability.NoDeviceLock, availability())
    }

    @Test
    @Config(sdk = [30])
    fun api30UsesAuthenticatorsAndNeverAWeakBiometric() {
        secure(true)
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_STRONG)
        assertEquals(BiometricAvailability.StrongBiometric, availability())
        val plan = assertIs<AuthPlan.Prompt>(authPlan(30, availability(), allowDeviceCredential = true))
        assertEquals(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            plan.authenticators,
        )
        assertFalse(plan.needsNegativeButton, "the screen lock answers; Android forbids a negative button")
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_WEAK)
        assertEquals(BiometricAvailability.DeviceCredentialOnly, availability())
    }

    @Test
    @Config(sdk = [29])
    fun api29PromptsWithTheDeviceCredentialFlagOrConfirmsTheLock() {
        secure(true)
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_WEAK)
        assertEquals(BiometricAvailability.StrongBiometric, availability())
        assertEquals(
            AuthPlan.Prompt(deviceCredentialAllowed = true),
            authPlan(29, availability(), allowDeviceCredential = true),
        )
        biometricManager(canAuthenticate = false, type = 0)
        assertEquals(BiometricAvailability.DeviceCredentialOnly, availability())
        assertEquals(AuthPlan.ConfirmCredential, authPlan(29, availability(), allowDeviceCredential = true))
    }

    @Test
    @Config(sdk = [28])
    fun api28AsksFingerprintManagerAndPromptsBiometricOnly() {
        secure(true)
        val fm: ShadowFingerprintManager = Shadow.extract(context.getSystemService(FingerprintManager::class.java))
        fm.setIsHardwareDetected(true)
        fm.setDefaultFingerprints(1)
        assertEquals(BiometricAvailability.StrongBiometric, availability())
        val plan = assertIs<AuthPlan.Prompt>(authPlan(28, availability(), allowDeviceCredential = true))
        assertTrue(plan.needsNegativeButton, "API 28 can't accept the screen lock in the prompt")
        fm.setDefaultFingerprints(0)
        assertEquals(BiometricAvailability.DeviceCredentialOnly, availability())
        assertEquals(AuthPlan.ConfirmCredential, authPlan(28, availability(), allowDeviceCredential = true))
    }

    @Test
    @Config(sdk = [27])
    fun api27ConfirmsTheScreenLockThroughTheAuthActivity() = bounded {
        secure(true)
        assertEquals(BiometricAvailability.DeviceCredentialOnly, availability())
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context, sdkInt = 27)

        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            biometrics.authenticate(BiometricRequest(title = "Confirm payment"))
        }
        val launched = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        assertEquals(CrowAuthActivity::class.java.name, launched.component?.className)

        val activity = Robolectric.buildActivity(CrowAuthActivity::class.java, launched).setup().get()
        val confirm = shadowOf(activity).nextStartedActivityForResult
        assertNotNull(confirm, "the screen-lock confirmation is shown")
        assertEquals(KeyguardManager::class.java.getField("ACTION_CONFIRM_DEVICE_CREDENTIAL").get(null), confirm.intent.action)
        shadowOf(activity).receiveResult(confirm.intent, Activity.RESULT_OK, null)
        assertEquals(BiometricResult.Authenticated, answer.await())
        assertTrue(activity.isFinishing)
    }

    @Test
    @Config(sdk = [27])
    fun aDismissedScreenLockConfirmationIsACancel() = bounded {
        secure(true)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context, sdkInt = 27)
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            biometrics.authenticate(BiometricRequest(title = "Confirm"))
        }
        val launched = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        val activity = Robolectric.buildActivity(CrowAuthActivity::class.java, launched).setup().get()
        val confirm = assertNotNull(shadowOf(activity).nextStartedActivityForResult)
        shadowOf(activity).receiveResult(confirm.intent, Activity.RESULT_CANCELED, null)
        assertEquals(BiometricResult.Cancelled, answer.await())
    }

    @Test
    @Config(sdk = [26, 28, 29, 30, 35])
    fun noScreenLockIsRefusedWithoutShowingAnything() = bounded {
        secure(false)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context)
        assertEquals(BiometricAvailability.NoDeviceLock, biometrics.availability.peek())
        val result = biometrics.authenticate(BiometricRequest(title = "Confirm payment"))
        val refused = assertIs<BiometricResult.Unavailable>(result)
        assertEquals(BiometricAvailability.NoDeviceLock, refused.availability)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }

    @Test
    @Config(sdk = [35])
    fun theScreenLockIsRefusedWhenTheRequestWantsABiometric() = bounded {
        secure(true)
        biometricManager(canAuthenticate = false, type = 0)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context)
        val result = biometrics.authenticate(BiometricRequest(title = "Reveal", allowDeviceCredential = false))
        assertIs<BiometricResult.Unavailable>(result)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }

    @Test
    @Config(sdk = [35])
    fun aBackgroundAppCannotPrompt() = bounded {
        secure(true)
        val process = TestProcessHost().apply { setForeground(false) }
        val result = AndroidBiometrics(process, context).authenticate(BiometricRequest(title = "Confirm"))
        assertEquals(AndroidBiometrics.ERROR_NOT_FOREGROUND, assertIs<BiometricResult.Error>(result).code)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }

    @Test
    @Config(sdk = [35])
    fun cancellingTheCallerDismissesThePromptAndALateActivityShowsNothing() = bounded {
        secure(true)
        biometricManager(canAuthenticate = true, type = BiometricManager.Authenticators.BIOMETRIC_STRONG)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context)
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            biometrics.authenticate(BiometricRequest(title = "Confirm"))
        }
        val launched = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        answer.cancel()
        yield()
        // The request is gone: an activity started late finishes at once instead of prompting.
        val activity = Robolectric.buildActivity(CrowAuthActivity::class.java, launched).setup().get()
        assertTrue(activity.isFinishing)
    }

    @Test
    @Config(sdk = [27])
    fun cancellingTheCallerClosesAPromptThatIsShowing() = bounded {
        secure(true)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context, sdkInt = 27)
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            biometrics.authenticate(BiometricRequest(title = "Confirm"))
        }
        val launched = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        val activity = Robolectric.buildActivity(CrowAuthActivity::class.java, launched).setup().get()
        assertNotNull(shadowOf(activity).nextStartedActivityForResult)
        assertFalse(activity.isFinishing)
        answer.cancel()
        yield()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
    }

    @Test
    @Config(sdk = [35])
    fun securitySettingsOpenOnlyFromTheForeground() {
        val process = TestProcessHost().apply { setForeground(false) }
        val biometrics = AndroidBiometrics(process, context)
        assertFalse(biometrics.openSecuritySettings())
        process.setForeground(true)
        assertTrue(biometrics.openSecuritySettings())
        assertEquals(
            Settings.ACTION_SECURITY_SETTINGS,
            shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity.action,
        )
    }

    @Test
    @Config(sdk = [35])
    fun availabilityRefreshesWhenTheAppReturnsToTheForeground() {
        secure(false)
        val process = TestProcessHost().apply { setForeground(true) }
        val biometrics = AndroidBiometrics(process, context)
        assertEquals(BiometricAvailability.NoDeviceLock, biometrics.availability.peek())
        process.setForeground(false)
        crow.signals.flush()
        biometricManager(canAuthenticate = false, type = 0)
        secure(true) // the person sets a PIN in Settings
        assertEquals(BiometricAvailability.NoDeviceLock, biometrics.availability.peek(), "not polled")
        process.setForeground(true)
        crow.signals.flush()
        assertEquals(BiometricAvailability.DeviceCredentialOnly, biometrics.availability.peek())
    }

    @Test
    @Config(sdk = [35])
    fun theFakeRefusesLikeThePlatformAndFollowsItsScript() = bounded {
        val fake = FakeBiometrics()
        fake.nextResults(BiometricResult.Cancelled)
        assertEquals(BiometricResult.Cancelled, fake.authenticate(BiometricRequest(title = "a")))
        assertEquals(BiometricResult.Authenticated, fake.authenticate(BiometricRequest(title = "b")))
        fake.setAvailability(BiometricAvailability.NoDeviceLock)
        assertIs<BiometricResult.Unavailable>(fake.authenticate(BiometricRequest(title = "c")))
        fake.setAvailability(BiometricAvailability.DeviceCredentialOnly)
        assertIs<BiometricResult.Unavailable>(
            fake.authenticate(BiometricRequest(title = "d", allowDeviceCredential = false))
        )
        assertEquals(listOf("a", "b", "c", "d"), fake.requests.map { it.title })
        val host = TestProcessHost().apply { setForeground(false) }
        assertFalse(FakeBiometrics(host).openSecuritySettings())
    }

    @Test
    @Config(sdk = [35])
    fun cryptoCipherForcesStrongBiometricOnlyAcrossPlanAndFake() = bounded {
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG
        assertEquals(
            AuthPlan.Prompt(authenticators = strong),
            authPlan(sdkInt = 35, availability = BiometricAvailability.StrongBiometric, allowDeviceCredential = true, hasCrypto = true),
        )
        assertEquals(
            AuthPlan.Prompt(deviceCredentialAllowed = false),
            authPlan(sdkInt = 29, availability = BiometricAvailability.StrongBiometric, allowDeviceCredential = true, hasCrypto = true),
        )
        assertEquals(
            AuthPlan.Prompt(),
            authPlan(sdkInt = 28, availability = BiometricAvailability.StrongBiometric, allowDeviceCredential = true, hasCrypto = true),
        )
        assertEquals(
            null,
            authPlan(sdkInt = 35, availability = BiometricAvailability.DeviceCredentialOnly, allowDeviceCredential = true, hasCrypto = true),
        )
        assertEquals(
            null,
            authPlan(sdkInt = 27, availability = BiometricAvailability.StrongBiometric, allowDeviceCredential = true, hasCrypto = true),
        )

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        val fake = FakeBiometrics()
        fake.setAvailability(BiometricAvailability.DeviceCredentialOnly)
        assertIs<BiometricResult.Unavailable>(
            fake.authenticate(BiometricRequest(title = "Unlock", allowDeviceCredential = true, cryptoCipher = cipher))
        )
        fake.setAvailability(BiometricAvailability.StrongBiometric)
        assertEquals(
            BiometricResult.Authenticated,
            fake.authenticate(BiometricRequest(title = "Unlock", allowDeviceCredential = true, cryptoCipher = cipher)),
        )
    }

}
