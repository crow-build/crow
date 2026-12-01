package crow.ui

import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.store.InMemorySecretStore
import crow.store.SecretStore
import crow.store.openSecretStore
import crow.ui.node.androidContext

/**
 * [ProcessKey] attaching a single app-wide [SecretStore] per [ProcessHost].
 *
 * Tests using `TestProcessHost` can pre-install a custom or pre-populated [SecretStore] under this
 * key via `TestProcessHost.put(SecretStoreProcessKey, ...)` before production code reads
 * [ProcessHost.secrets].
 */
public val SecretStoreProcessKey: ProcessKey<SecretStore> = ProcessKey("crow.ui.secrets")

/**
 * App-wide encrypted [SecretStore] scoped to this [ProcessHost], created lazily via
 * [SecretStoreProcessKey].
 *
 * On an Android `CrowApplication`-backed [ProcessHost] this is [openSecretStore]: encrypted with an
 * `AndroidKeyStore` key and kept out of backups. Read its failure semantics: secrets can disappear,
 * so callers must handle `null`. On a non-Android [ProcessHost] (such as `TestProcessHost`) it
 * falls back to an [InMemorySecretStore] unless a test has already installed a store under
 * [SecretStoreProcessKey].
 */
public val ProcessHost.secrets: SecretStore
    get() =
        getOrPut(SecretStoreProcessKey) {
            val ctx = runCatching { androidContext }.getOrNull()
            if (ctx != null) openSecretStore(ctx) else InMemorySecretStore()
        }
