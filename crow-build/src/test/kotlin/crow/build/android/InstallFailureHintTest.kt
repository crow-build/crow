package crow.build.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `crow run` says what to do about the install failures a first app runs into. */
class InstallFailureHintTest {
    @Test
    fun anAppSignedWithAnotherKeyIsExplainedWithTheWaysOut() {
        val output =
            "Performing Streamed Install\nadb: failed to install app.apk: Failure " +
                "[INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.example.app " +
                "signatures do not match newer version; ignoring!]"
        val hint = installFailureHint(output, "com.example.app")
        assertEquals(
            "com.example.app is already installed with a different signing key (another " +
                "machine's debug key, or a release build). Uninstall it with 'adb uninstall " +
                "com.example.app' (this deletes its data), or give this app another " +
                "android.applicationId in crow.jsonc.",
            hint,
        )
    }

    @Test
    fun aDowngradeAndAnOldDeviceGetTheirOwnHintsAndOthersNone() {
        val downgrade =
            checkNotNull(installFailureHint("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]", "a.b"))
        assertTrue(downgrade.contains("android.versionCode"), downgrade)
        val old = checkNotNull(installFailureHint("Failure [INSTALL_FAILED_OLDER_SDK: ...]", "a.b"))
        assertTrue(old.contains("android.minSdk"), old)
        assertNull(installFailureHint("Failure [INSTALL_FAILED_SOMETHING_NEW]", "a.b"))
        assertNull(installFailureHint("Success", "a.b"))
    }
}
