package crow.system

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal

/**
 * Invisible activity that hosts one [Biometrics.authenticate] prompt, so process code can ask
 * without holding a screen (`RAVEN-R7.md` §5, review decision 7).
 *
 * crow-ui's `activityResult` is a `@Ui` hook registered by a composition; a `suspend` call from
 * process code has none, and its result replay after process death would be wrong here (a proof
 * must die with the process). This activity shows the platform `BiometricPrompt`, or on API 26–29
 * without a biometric the screen-lock confirmation, then finishes with the result.
 */
internal class CrowAuthActivity : Activity() {
    private var pending: PendingAuth? = null
    private var cancel: CancellationSignal? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val auth = PendingAuths[intent.getStringExtra(EXTRA_ID)]
        // Recreated after the process died or the caller gave up: nothing is waiting.
        if (auth == null || savedInstanceState != null || auth.result.isCompleted) {
            finishQuietly()
            return
        }
        pending = auth
        auth.dismiss = { runOnUiThread { complete(BiometricResult.Cancelled) } }
        if (auth.result.isCompleted) {
            complete(BiometricResult.Cancelled)
            return
        }
        when (val plan = auth.plan) {
            is AuthPlan.Prompt -> showPrompt(auth.request, plan)
            AuthPlan.ConfirmCredential -> confirmCredential(auth.request)
        }
    }

    @Suppress("DEPRECATION") // setDeviceCredentialAllowed is the API 29 way to accept the screen lock.
    private fun showPrompt(request: BiometricRequest, plan: AuthPlan.Prompt) {
        val builder = BiometricPrompt.Builder(this).setTitle(request.title)
        request.subtitle?.let(builder::setSubtitle)
        if (plan.authenticators != null && android.os.Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(plan.authenticators)
        }
        if (plan.deviceCredentialAllowed && android.os.Build.VERSION.SDK_INT == 29) {
            builder.setDeviceCredentialAllowed(true)
        }
        if (plan.needsNegativeButton) {
            builder.setNegativeButton(request.negativeButtonText, mainExecutor) { _, _ ->
                complete(BiometricResult.Cancelled)
            }
        }
        val signal = CancellationSignal().also { cancel = it }
        val callback =
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (request.cryptoCipher != null && result.cryptoObject?.cipher == null) {
                        complete(
                            BiometricResult.Error(
                                BiometricPrompt.BIOMETRIC_ERROR_UNABLE_TO_PROCESS,
                                "Biometric cipher wasn't unlocked",
                            )
                        )
                    } else {
                        complete(BiometricResult.Authenticated)
                    }
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    complete(
                        if (code in CANCEL_CODES) BiometricResult.Cancelled
                        else BiometricResult.Error(code, message.toString())
                    )
                }
            }
        try {
            val prompt = builder.build()
            val cipher = request.cryptoCipher
            if (cipher != null) {
                prompt.authenticate(
                    BiometricPrompt.CryptoObject(cipher),
                    signal,
                    mainExecutor,
                    callback,
                )
            } else {
                prompt.authenticate(signal, mainExecutor, callback)
            }
        } catch (err: Exception) {
            SystemLog.warn(TAG, "BiometricPrompt failed", err)
            complete(BiometricResult.Error(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE, "Couldn't show the prompt"))
        }
    }

    @Suppress("DEPRECATION") // The only screen-lock confirmation before API 30.
    private fun confirmCredential(request: BiometricRequest) {
        val intent =
            getSystemService(KeyguardManager::class.java)
                ?.createConfirmDeviceCredentialIntent(request.title, request.subtitle)
        if (intent == null) {
            // Null means no secure lock screen; never treat it as confirmed.
            complete(
                BiometricResult.Unavailable(
                    BiometricAvailability.NoDeviceLock,
                    AndroidBiometrics.unavailableMessage(BiometricAvailability.NoDeviceLock),
                )
            )
            return
        }
        try {
            @Suppress("DEPRECATION") // Platform Activity result; this activity exists only for it.
            startActivityForResult(intent, REQUEST_CONFIRM)
        } catch (err: Exception) {
            SystemLog.warn(TAG, "Device credential prompt failed", err)
            complete(
                BiometricResult.Error(
                    BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                    "Couldn't show the prompt",
                )
            )
        }
    }

    @Deprecated("Platform Activity result for the screen-lock confirmation")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CONFIRM) return
        complete(if (resultCode == RESULT_OK) BiometricResult.Authenticated else BiometricResult.Cancelled)
    }

    override fun onDestroy() {
        // Killed or closed before an answer: the caller must never wait forever.
        complete(BiometricResult.Cancelled, finish = false)
        super.onDestroy()
    }

    private fun complete(result: BiometricResult, finish: Boolean = true) {
        val auth = pending ?: return
        pending = null
        auth.dismiss = null
        if (result !is BiometricResult.Authenticated) cancel?.cancel()
        cancel = null
        auth.result.complete(result)
        if (finish) finishQuietly()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION") // No transition: the prompt is the only visible UI.
        overridePendingTransition(0, 0)
    }

    internal companion object {
        const val EXTRA_ID: String = "crow.system.auth.id"
        private const val TAG = "CrowAuthActivity"
        private const val REQUEST_CONFIRM = 0x4301

        /** A dismissed or system-cancelled prompt means the person didn't confirm. */
        val CANCEL_CODES: Set<Int> =
            setOf(
                BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
                BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
            )
    }
}
