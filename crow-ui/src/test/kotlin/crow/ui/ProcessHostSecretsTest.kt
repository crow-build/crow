package crow.ui

import crow.store.InMemorySecretStore
import crow.ui.node.CrowApplication
import crow.ui.test.TestProcessHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProcessHostSecretsTest {

    @Test
    @Config(application = CrowApplication::class)
    fun anAndroidProcessHostAttachesOneEncryptedStore() {
        val process = (RuntimeEnvironment.getApplication() as CrowApplication).processHost

        val first = process.secrets
        assertSame(first, process.secrets)
        assertSame(first, process.get(SecretStoreProcessKey))
        assertFalse(first is InMemorySecretStore)
    }

    @Test
    fun testProcessHostFallsBackToInMemorySecretStoreAndAllowsOverride() {
        TestProcessHost().use { host ->
            val store = host.secrets
            assertTrue(store is InMemorySecretStore)
            assertSame(store, host.secrets)
            store.put("token", "abc")
            assertEquals("abc", host.secrets.get("token"))
        }

        TestProcessHost().use { host ->
            val custom = InMemorySecretStore().apply { put("preseeded", "yes") }
            host.put(SecretStoreProcessKey, custom)
            assertSame(custom, host.secrets)
            assertEquals("yes", host.secrets.get("preseeded"))
        }
    }
}
