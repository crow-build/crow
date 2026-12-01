package crow.store

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.core.app.ApplicationProvider
import crow.signals.effect
import crow.signals.flush
import crow.signals.root
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidSecretStoreTest {

    private lateinit var testDir: File
    private lateinit var secretsFile: File

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun generateSoftwareKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class SoftwareKeyProvider(initialKey: SecretKey) : SecretKeyProvider {
        var currentKey: SecretKey = initialKey
        var failNextGetWith: Throwable? = null
        var resetCount: Int = 0

        override fun getOrCreateKey(): SecretKey {
            failNextGetWith?.let {
                failNextGetWith = null
                throw it
            }
            return currentKey
        }

        override fun resetKey(): SecretKey {
            resetCount++
            currentKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return currentKey
        }
    }

    @BeforeTest
    fun setUp() {
        testDir =
            File(context().noBackupFilesDir, "crow-secrets-test-${System.nanoTime()}").apply {
                mkdirs()
            }
        secretsFile = File(testDir, "secrets.bin")
    }

    @AfterTest
    fun tearDown() {
        testDir.deleteRecursively()
    }

    @Test
    fun roundTripPersistsAcrossFreshInstancesWithFreshRandomIvAndNoPlaintextOnDisk() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val openRouterSecret = "sk-or-v1-super-secret-token-42"
        val falSecret = "fal-key-with-unicode-🔑\nline2"

        val store1 = AndroidSecretStore(secretsFile, provider)
        assertNull(store1.get("openrouter"))
        store1.put("openrouter", openRouterSecret)
        store1.put("fal", falSecret)
        store1.put("empty", "")

        assertEquals(openRouterSecret, store1.get("openrouter"))
        assertEquals(falSecret, store1.get("fal"))
        assertEquals("", store1.get("empty"))
        assertTrue(secretsFile.isFile)
        assertFalse(File(testDir, "${secretsFile.name}.tmp").exists())

        // Plaintext secret bytes must never appear on disk.
        val bytesOnDisk = secretsFile.readBytes()
        assertFalse(bytesOnDisk.decodeToString().contains(openRouterSecret))
        assertFalse(bytesOnDisk.decodeToString().contains(falSecret))

        val firstSnapshot = parseWireEntries(bytesOnDisk)
        val firstIv = firstSnapshot.first { it.name == "openrouter" }.iv.copyOf()
        assertEquals(12, firstIv.size)

        // Writing again produces a fresh random 12-byte IV.
        store1.put("openrouter", openRouterSecret)
        val secondSnapshot = parseWireEntries(secretsFile.readBytes())
        val secondIv = secondSnapshot.first { it.name == "openrouter" }.iv
        assertEquals(12, secondIv.size)
        assertFalse(
            firstIv.contentEquals(secondIv),
            "Each write must use a fresh random 12-byte IV",
        )

        // Fresh instance simulates a cold process restart reading from disk.
        val store2 = AndroidSecretStore(secretsFile, provider)
        assertEquals(openRouterSecret, store2.get("openrouter"))
        assertEquals(falSecret, store2.get("fal"))
        assertEquals("", store2.get("empty"))

        // Replace and remove persist across another restart.
        store2.put("openrouter", "sk-or-v1-rotated")
        store2.remove("fal")
        val store3 = AndroidSecretStore(secretsFile, provider)
        assertEquals("sk-or-v1-rotated", store3.get("openrouter"))
        assertNull(store3.get("fal"))
        assertEquals("", store3.get("empty"))
    }

    @Test
    fun aadBindingRejectsSwappedCiphertextsBetweenNamesAndPreservesUntamperedEntries() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store1 = AndroidSecretStore(secretsFile, provider)
        store1.put("openrouter", "secret-A")
        store1.put("fal", "secret-B")
        store1.put("untouched", "secret-C")

        val entries = parseWireEntries(secretsFile.readBytes())
        assertEquals(3, entries.size)
        val a = entries.first { it.name == "openrouter" }
        val b = entries.first { it.name == "fal" }
        val c = entries.first { it.name == "untouched" }

        // Swap (iv, ciphertext) of openrouter and fal while keeping their names intact.
        val swapped =
            listOf(
                WireEntry(name = a.name, iv = b.iv, ciphertext = b.ciphertext),
                WireEntry(name = b.name, iv = a.iv, ciphertext = a.ciphertext),
                c,
            )
        secretsFile.writeBytes(encodeWireEntries(version = 1, entries = swapped))

        // Fresh instance: both swapped entries fail GCM AAD verification and read as absent;
        // untouched entry survives; file is rewritten without the unreadable entries.
        val store2 = AndroidSecretStore(secretsFile, provider)
        assertNull(store2.get("openrouter"))
        assertNull(store2.get("fal"))
        assertEquals("secret-C", store2.get("untouched"))

        val rewritten = parseWireEntries(secretsFile.readBytes())
        assertEquals(listOf("untouched"), rewritten.map { it.name })
    }

    @Test
    fun corruptedAndUnknownVersionFilesRecoverToEmptyStoreWithoutCrashing() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())

        // 1. Random garbage bytes
        secretsFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x7f, -0x01))
        val s1 = AndroidSecretStore(secretsFile, provider)
        assertNull(s1.get("any"))
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        // 2. Unknown format version (v99) containing an otherwise valid encrypted entry
        s1.put("future", "v99-value")
        val futureEntries = parseWireEntries(secretsFile.readBytes())
        secretsFile.writeBytes(encodeWireEntries(version = 99, entries = futureEntries))
        val s2 = AndroidSecretStore(secretsFile, provider)
        assertNull(s2.get("future"))
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        // 3. Truncated valid file
        s2.put("k", "v")
        val validBytes = secretsFile.readBytes()
        secretsFile.writeBytes(validBytes.copyOf(validBytes.size - 5))
        val s3 = AndroidSecretStore(secretsFile, provider)
        assertNull(s3.get("k"))
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        // 4. Trailing garbage appended to a valid file
        s3.put("k", "v2")
        secretsFile.writeBytes(secretsFile.readBytes() + byteArrayOf(0x42))
        val s4 = AndroidSecretStore(secretsFile, provider)
        assertNull(s4.get("k"))
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        // Store stays fully usable after recovery.
        s4.put("recovered", "fresh-secret")
        assertEquals("fresh-secret", AndroidSecretStore(secretsFile, provider).get("recovered"))
    }

    @Test
    fun rotatedOrReplacedKeyTreatsOldEntriesAsAbsentAndRewritesFile() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store1 = AndroidSecretStore(secretsFile, provider)
        store1.put("openrouter", "old-secret-1")
        store1.put("fal", "old-secret-2")
        assertEquals(2, parseWireEntries(secretsFile.readBytes()).size)

        // Simulate restore onto a new device with a brand-new Keystore key (causes
        // AEADBadTagException).
        provider.currentKey = generateSoftwareKey()

        val store2 = AndroidSecretStore(secretsFile, provider)
        assertNull(store2.get("openrouter"))
        assertNull(store2.get("fal"))
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        // New writes persist cleanly under the new key.
        store2.put("openrouter", "new-secret")
        assertEquals("new-secret", AndroidSecretStore(secretsFile, provider).get("openrouter"))
    }

    @Test
    fun permanentlyInvalidatedAndUnrecoverableKeyResetsKeyRewritesFileAndRecovers() {
        // Case A: UnrecoverableKeyException on load
        val providerA = SoftwareKeyProvider(generateSoftwareKey())
        AndroidSecretStore(secretsFile, providerA).put("openrouter", "before-unrecoverable")
        providerA.failNextGetWith = UnrecoverableKeyException("simulated keystore reset")

        val afterUnrecoverable = AndroidSecretStore(secretsFile, providerA)
        assertNull(afterUnrecoverable.get("openrouter"))
        assertEquals(1, providerA.resetCount)
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        afterUnrecoverable.put("openrouter", "after-unrecoverable")
        assertEquals(
            "after-unrecoverable",
            AndroidSecretStore(secretsFile, providerA).get("openrouter"),
        )

        // Case B: KeyPermanentlyInvalidatedException on load
        val providerB = SoftwareKeyProvider(generateSoftwareKey())
        AndroidSecretStore(secretsFile, providerB).put("openrouter", "before-invalidation")
        providerB.failNextGetWith = KeyPermanentlyInvalidatedException("simulated lockscreen wipe")

        val afterInvalidated = AndroidSecretStore(secretsFile, providerB)
        assertNull(afterInvalidated.get("openrouter"))
        assertEquals(1, providerB.resetCount)
        assertEquals(0, parseWireEntries(secretsFile.readBytes()).size)

        afterInvalidated.put("openrouter", "after-invalidation")
        assertEquals(
            "after-invalidation",
            AndroidSecretStore(secretsFile, providerB).get("openrouter"),
        )

        // Case C: KeyPermanentlyInvalidatedException mid-session on put() recovers via resetKey()
        providerB.failNextGetWith = KeyPermanentlyInvalidatedException("mid-session invalidation")
        afterInvalidated.put("fal", "mid-session-secret")
        assertEquals(2, providerB.resetCount)
        val reloaded = AndroidSecretStore(secretsFile, providerB)
        assertEquals("after-invalidation", reloaded.get("openrouter"))
        assertEquals("mid-session-secret", reloaded.get("fal"))
    }

    @Test
    fun aTransientKeystoreFailureKeepsEverySecretAndRefusesToOverwrite() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        AndroidSecretStore(secretsFile, provider).apply {
            put("openrouter", "keep-me")
            put("fal", "keep-me-too")
        }
        val before = secretsFile.readBytes()

        // A busy Keystore daemon is not a dead key: nothing may be deleted or reset.
        provider.failNextGetWith = KeyStoreException("Keystore busy")
        val store = AndroidSecretStore(secretsFile, provider)
        assertNull(store.get("openrouter"))
        assertEquals(0, provider.resetCount)
        assertTrue(before.contentEquals(secretsFile.readBytes()), "the file must be untouched")

        // The next access retries and finds everything.
        assertEquals("keep-me", store.get("openrouter"))
        assertEquals("keep-me-too", store.get("fal"))
    }

    @Test
    fun writesWaitUntilTheFileCouldBeRead() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        AndroidSecretStore(secretsFile, provider).put("openrouter", "on-disk")

        provider.failNextGetWith = KeyStoreException("Keystore busy")
        val store = AndroidSecretStore(secretsFile, provider)
        provider.failNextGetWith = KeyStoreException("still busy")
        // Writing now would replace "openrouter" on disk with only the new entry.
        assertFailsWith<IllegalStateException> { store.put("fal", "new") }
        assertEquals("on-disk", AndroidSecretStore(secretsFile, provider).get("openrouter"))
    }

    @Test
    fun anUnreadableFileIsRetriedNotWiped() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        AndroidSecretStore(secretsFile, provider).put("openrouter", "keep-me")

        check(secretsFile.setReadable(false)) { "this test needs a filesystem with permissions" }
        val store = AndroidSecretStore(secretsFile, provider)
        assertNull(store.get("openrouter"))
        assertFailsWith<IllegalStateException> { store.put("fal", "new") }

        check(secretsFile.setReadable(true))
        assertEquals("keep-me", store.get("openrouter"))
    }

    @Test
    fun aFailedWriteThrowsAndLeavesTheStoreUnchanged() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store = AndroidSecretStore(secretsFile, provider)
        store.put("openrouter", "old")

        provider.failNextGetWith = KeyStoreException("Keystore busy")
        val error =
            assertFailsWith<IllegalStateException> { store.put("openrouter", "new-secret-value") }
        assertFalse(error.toString().contains("new-secret-value"))
        assertEquals("old", store.get("openrouter"), "the in-memory value rolls back")
        assertEquals("old", AndroidSecretStore(secretsFile, provider).get("openrouter"))
    }

    @Test
    fun openSecretStoreKeepsItsFileInsideNoBackupFilesDir() {
        val store = openSecretStore(context())
        assertTrue(store is AndroidSecretStore)
        val noBackupCanonical = context().noBackupFilesDir.canonicalPath
        assertTrue(store.file.canonicalPath.startsWith(noBackupCanonical + File.separator))
    }

    @Test
    fun noSecretValueAppearsInAnyExceptionMessageOrToString() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store = AndroidSecretStore(secretsFile, provider)
        val secret = "sk-top-secret-never-leak-777"

        for (blank in listOf("", " ", "\n\t")) {
            val putErr =
                assertFailsWith<IllegalArgumentException> {
                    store.put(blank, secret)
                }
            assertFalse(putErr.message.orEmpty().contains(secret))
            assertFailsWith<IllegalArgumentException> { store.get(blank) }
            assertFailsWith<IllegalArgumentException> { store.has(blank) }
            assertFailsWith<IllegalArgumentException> { store.remove(blank) }
        }

        store.put("api_key", secret)
        assertFalse(store.toString().contains(secret))
        assertFalse(store.has("api_key").toString().contains(secret))

        // Even if decryptEntry throws AEADBadTagException on a tampered ciphertext, the error
        // message
        // must never contain the secret value.
        val entry = parseWireEntries(secretsFile.readBytes()).single()
        val tampered = entry.ciphertext.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val decryptErr =
            assertFailsWith<Exception> {
                store.decryptEntry(provider.currentKey, entry.name, entry.iv, tampered)
            }
        assertFalse(decryptErr.message.orEmpty().contains(secret))
        assertNotNull(decryptErr)
    }

    @Test
    fun concurrentReadsAndWritesRemainThreadSafe() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store = AndroidSecretStore(secretsFile, provider)
        val threads = 4
        val iterations = 25
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)

        try {
            repeat(threads) { id ->
                pool.execute {
                    try {
                        start.await()
                        val key = "k-$id"
                        repeat(iterations) { step ->
                            val value = "v-$id-$step"
                            store.put(key, value)
                            assertEquals(value, store.get(key))
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            done.await()
        } finally {
            pool.shutdownNow()
        }

        failure.get()?.let { throw it }

        val reloaded = AndroidSecretStore(secretsFile, provider)
        repeat(threads) { id ->
            assertEquals("v-$id-${iterations - 1}", reloaded.get("k-$id"))
        }
        assertNotEquals(0, secretsFile.length())
    }

    @Test
    fun hasHydratesFromDiskTracksPutRemoveIgnoresFailedWritesAndRecoversAfterTransientFailure() {
        val provider = SoftwareKeyProvider(generateSoftwareKey())
        val store1 = AndroidSecretStore(secretsFile, provider)
        val hasOpenRouter1 = store1.has("openrouter")
        val events1 = mutableListOf<Boolean>()
        val dispose1 = root { d ->
            effect({ hasOpenRouter1.value }) { v, _ -> events1 += v }
            d
        }
        flush()
        assertEquals(listOf(false), events1)

        // Failed put leaves presence false.
        provider.failNextGetWith = KeyStoreException("Keystore busy")
        assertFailsWith<IllegalStateException> { store1.put("openrouter", "sk-secret") }
        flush()
        assertEquals(listOf(false), events1)

        // Successful put flips presence to true; rotating value does not re-fire.
        store1.put("openrouter", "sk-secret")
        flush()
        assertEquals(listOf(false, true), events1)
        store1.put("openrouter", "sk-rotated")
        flush()
        assertEquals(listOf(false, true), events1)
        dispose1()

        // Fresh instance: calling has() before get() hydrates true from disk.
        val store2 = AndroidSecretStore(secretsFile, provider)
        assertTrue(store2.has("openrouter").peek())
        assertFalse(store2.has("missing").peek())

        // Transient failure during initial has(): starts false, flips true once keystore recovers.
        provider.failNextGetWith = KeyStoreException("Keystore busy")
        val store3 = AndroidSecretStore(secretsFile, provider)
        val hasRecovered = store3.has("openrouter")
        val recoveredEvents = mutableListOf<Boolean>()
        val dispose3 = root { d ->
            effect({ hasRecovered.value }) { v, _ -> recoveredEvents += v }
            d
        }
        flush()
        assertEquals(listOf(false), recoveredEvents)

        // Next access succeeds and hydrates cache -> presence signal updates live to true.
        assertEquals("sk-rotated", store3.get("openrouter"))
        flush()
        assertEquals(listOf(false, true), recoveredEvents)

        // Removal flips presence back to false.
        store3.remove("openrouter")
        flush()
        assertEquals(listOf(false, true, false), recoveredEvents)
        dispose3()
    }

    // Independent wire-format helpers to assert the exact documented on-disk format.
    private class WireEntry(
        val name: String,
        val iv: ByteArray,
        val ciphertext: ByteArray,
    )

    private fun parseWireEntries(bytes: ByteArray): List<WireEntry> {
        val bais = ByteArrayInputStream(bytes)
        val d = DataInputStream(bais)
        assertEquals(0x43525753, d.readInt(), "Magic header should be CRWS")
        assertEquals(1, d.readShort().toInt(), "Format version should be 1")
        val count = d.readInt()
        val out = ArrayList<WireEntry>(count)
        repeat(count) {
            val nameLen = d.readInt()
            val nameBytes = ByteArray(nameLen)
            d.readFully(nameBytes)
            val ivLen = d.readUnsignedByte()
            val iv = ByteArray(ivLen)
            d.readFully(iv)
            val ctLen = d.readInt()
            val ct = ByteArray(ctLen)
            d.readFully(ct)
            out += WireEntry(nameBytes.decodeToString(), iv, ct)
        }
        assertEquals(0, bais.available(), "No trailing bytes allowed")
        return out
    }

    private fun encodeWireEntries(version: Short, entries: List<WireEntry>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(0x43525753)
            d.writeShort(version.toInt())
            d.writeInt(entries.size)
            for (e in entries) {
                val nameBytes = e.name.encodeToByteArray()
                d.writeInt(nameBytes.size)
                d.write(nameBytes)
                d.writeByte(e.iv.size)
                d.write(e.iv)
                d.writeInt(e.ciphertext.size)
                d.write(e.ciphertext)
            }
        }
        return out.toByteArray()
    }
}
