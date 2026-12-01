package crow.raven.data

import crow.signals.Read
import crow.store.InMemorySecretStore
import crow.store.SecretStore

/**
 * Where the user's own (BYOK) OpenRouter API key lives. The app uses [SecretApiKeyStore] (encrypted
 * on the device through core `SecretStore`); tests and previews use [InMemoryApiKeyStore].
 */
public interface ApiKeyStore {
    /** Reactive view of whether a non-blank key is currently configured. */
    public val hasKey: Read<Boolean>

    /** Whether keys stored here survive the app being closed. */
    public val isPersistent: Boolean

    /** Returns the raw API key, or empty string if unset. Never log the return value. */
    public fun getKey(): String

    /**
     * Stores [key] (trimmed).
     *
     * @throws IllegalStateException if a persistent store couldn't save it; nothing changed.
     */
    public fun setKey(key: String)

    /**
     * Removes any stored key.
     *
     * @throws IllegalStateException if a persistent store couldn't remove it; nothing changed.
     */
    public fun clearKey()
}

/**
 * Session-only in-memory [ApiKeyStore] backed by [InMemorySecretStore]. Never writes the key to
 * disk or logs it.
 */
public class InMemoryApiKeyStore(initialKey: String = "") : ApiKeyStore {
    private val secrets =
        InMemorySecretStore().apply {
            val trimmed = initialKey.trim()
            if (trimmed.isNotEmpty()) put(KEY_NAME, trimmed)
        }

    override val hasKey: Read<Boolean> = secrets.has(KEY_NAME)
    override val isPersistent: Boolean
        get() = false

    override fun getKey(): String = secrets.get(KEY_NAME).orEmpty()

    override fun setKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) secrets.remove(KEY_NAME) else secrets.put(KEY_NAME, trimmed)
    }

    override fun clearKey() {
        secrets.remove(KEY_NAME)
    }

    private companion object {
        const val KEY_NAME = "key"
    }
}

/**
 * The app's [ApiKeyStore]: the key is kept by core [SecretStore] (AES-GCM under an Android Keystore
 * key, in a file that is never backed up), so it survives closing the app. Presence is observed
 * directly via [SecretStore.has], so it can never drift from [SecretStore.put] or
 * [SecretStore.remove].
 *
 * The store can lose a key it can never decrypt again (a restore to another phone, a credential
 * reset), in which case the user is simply asked for it again.
 */
public class SecretApiKeyStore(
    private val secrets: SecretStore,
    private val name: String,
) : ApiKeyStore {
    override val hasKey: Read<Boolean> = secrets.has(name)
    override val isPersistent: Boolean
        get() = true

    override fun getKey(): String = secrets.get(name)?.trim().orEmpty()

    override fun setKey(key: String) {
        val trimmed = key.trim()
        if (trimmed.isEmpty()) secrets.remove(name) else secrets.put(name, trimmed)
    }

    override fun clearKey() {
        secrets.remove(name)
    }
}

/** The bring-your-own keys: OpenRouter for chat, fal for images. */
public class ChatKeys(public val openRouter: ApiKeyStore, public val fal: ApiKeyStore)
