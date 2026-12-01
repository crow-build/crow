package crow.build.android

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Debug builds sign with Android's standard debug key (AGP's alias and passwords), so a `crow run`
 * build and a Studio-installed debug build of the same app can replace each other on a device.
 */
class DebugKeystoreTest {
    @Test
    fun aMissingDebugKeystoreIsCreatedTheWayAgpDoes() {
        val tmp = Files.createTempDirectory("crow-debug-keystore").toFile()
        try {
            val ks = File(tmp, "debug.keystore")
            val creds = ApkSigner.ensureDebugKeystore(ks)
            assertEquals("androiddebugkey", creds.keyAlias)
            assertEquals("android", creds.storePassword)
            assertEquals("android", creds.keyPassword)
            val list =
                ProcessBuilder(
                        "keytool",
                        "-list",
                        "-v",
                        "-keystore",
                        ks.absolutePath,
                        "-storepass",
                        "android",
                    )
                    .redirectErrorStream(true)
                    .start()
                    .inputStream
                    .bufferedReader()
                    .readText()
            assertTrue("Alias name: androiddebugkey" in list, list)
            assertTrue("CN=Android Debug, O=Android, C=US" in list, list)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun theDefaultIsAndroidsDebugKeystore() {
        val expected =
            System.getenv("ANDROID_USER_HOME")
                ?.takeIf { it.isNotBlank() }
                ?.let { File(it, "debug.keystore") }
                ?: File(System.getProperty("user.home"), ".android/debug.keystore")
        assertEquals(expected, ApkSigner.defaultDebugKeystore())
        assertEquals(expected, AndroidBuildOptions().keystoreFile)
    }
}
