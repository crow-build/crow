package crow.system

import android.content.ClipData
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.content.pm.ShortcutManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import crow.runtime.EXTRA_SHARE_TOKEN
import crow.runtime.deliverShareToken
import crow.runtime.onShortcutUsed
import crow.ui.node.CrowApplication
import java.io.File
import java.util.ArrayList as JavaArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AndroidSharesAndActivityTest.TestApp::class)
class AndroidSharesAndActivityTest {

    class TestApp : CrowApplication()

    /** Test content provider simulating an external app sharing files via `content://`. */
    class ExternalTestProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String? = types[uri.lastPathSegment]

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val file = files[uri.lastPathSegment] ?: return null
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val name = displayNames[uri.lastPathSegment] ?: return null
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply {
                addRow(arrayOf(name))
            }
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        companion object {
            const val AUTHORITY = "com.external.sender.provider"
            val files = LinkedHashMap<String, File>()
            val types = LinkedHashMap<String, String>()
            val displayNames = LinkedHashMap<String, String>()

            fun clear() {
                files.clear()
                types.clear()
                displayNames.clear()
            }
        }
    }

    /** Test content provider owned by the test app's own package (must be blocked). */
    class OwnAppTestProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun getType(uri: Uri): String = "image/png"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val file = ExternalTestProvider.files[uri.lastPathSegment] ?: return null
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private lateinit var app: TestApp
    private lateinit var tempSourceDir: File

    @BeforeTest
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as TestApp
        tempSourceDir = File(app.cacheDir, "test-share-sources").apply {
            deleteRecursively()
            mkdirs()
        }
        ExternalTestProvider.clear()
        CrowShareActivity.ioDispatcherOverride = Dispatchers.Unconfined
        // Pretend opened descriptors belong to a foreign sender UID unless a test overrides this.
        CrowShareActivity.uidOfDescriptor = { Process.myUid() + 999 }

        val pm = Shadows.shadowOf(app.packageManager)
        val extInfo =
            ProviderInfo().apply {
                authority = ExternalTestProvider.AUTHORITY
                packageName = "com.external.sender"
                name = ExternalTestProvider::class.java.name
            }
        Robolectric.buildContentProvider(ExternalTestProvider::class.java).create(extInfo)
        pm.addOrUpdateProvider(extInfo)

        val ownInfo =
            ProviderInfo().apply {
                authority = "${app.packageName}.fileprovider"
                packageName = app.packageName
                name = OwnAppTestProvider::class.java.name
            }
        Robolectric.buildContentProvider(OwnAppTestProvider::class.java).create(ownInfo)
        pm.addOrUpdateProvider(ownInfo)

        // Register a launchable main activity so getLaunchIntentForPackage(packageName) succeeds.
        val mainComponent = ComponentName(app.packageName, "${app.packageName}.CrowMainActivity")
        pm.addActivityIfNotPresent(mainComponent)
        pm.addIntentFilterForActivity(
            mainComponent,
            IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) },
        )
    }

    @AfterTest
    fun tearDown() {
        CrowShareActivity.ioDispatcherOverride = Dispatchers.IO
        CrowShareActivity.uidOfDescriptor = { fd ->
            runCatching { android.system.Os.fstat(fd).st_uid }.getOrNull()
        }
        ExternalTestProvider.clear()
        tempSourceDir.deleteRecursively()
        File(app.cacheDir, AndroidShares.SHARES_CACHE_DIR_NAME).deleteRecursively()
    }

    private fun registerExternalFile(
        key: String,
        bytes: ByteArray,
        mime: String,
        displayName: String? = null,
    ): Uri {
        val file = File(tempSourceDir, key).apply { writeBytes(bytes) }
        ExternalTestProvider.files[key] = file
        ExternalTestProvider.types[key] = mime
        if (displayName != null) ExternalTestProvider.displayNames[key] = displayName
        return Uri.parse("content://${ExternalTestProvider.AUTHORITY}/$key")
    }

    @Test
    fun trampolineCopiesContentStreamSniffsMimeSanitizesNameAndForwardsOnlyToken() {
        val pngBytes =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        val uri =
            registerExternalFile(
                key = "photo1",
                bytes = pngBytes,
                mime = "image/jpeg", // intentionally mismatched vs PNG magic bytes
                displayName = "../../secret/my\nphoto.png",
            )

        val shareIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, "https://crow.build/share")
                putExtra(Intent.EXTRA_SUBJECT, "Check this")
                putExtra("android.intent.extra.shortcut.ID", "raven:primary")
            }

        val usedShortcuts = ArrayList<String>()
        val unsubShortcut = app.processHost.onShortcutUsed { usedShortcuts += it }
        try {
            val ctrl =
                Robolectric.buildActivity(CrowShareActivity::class.java, shareIntent).create()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ctrl.get().isFinishing, "CrowShareActivity must finish after copy")

            val forwarded = Shadows.shadowOf(app).nextStartedActivity
            assertNotNull(forwarded, "Expected CrowShareActivity to launch main activity")
            val token = forwarded.getStringExtra(EXTRA_SHARE_TOKEN)
            assertNotNull(token)
            assertNull(forwarded.clipData, "Trampoline must forward only token, not ClipData")
            assertEquals(
                0,
                forwarded.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION,
                "Trampoline must not rely on forwarding temporary URI grants",
            )

            // Deliver token before UI handler attaches -> held once until onShare attaches.
            assertTrue(app.processHost.deliverShareToken(token))
            // Second delivery of same token is one-shot -> ignored by AndroidShares.
            assertFalse((app.processHost.shares as AndroidShares).onTokenDelivered(token))
            assertEquals(listOf("raven:primary"), usedShortcuts)

            val received = ArrayList<IncomingShare>()
            val unsub = app.processHost.shares.onShare { received += it }
            assertEquals(1, received.size)
            // Re-delivering the consumed token through ProcessHost never replays to onShare.
            app.processHost.deliverShareToken(token)
            assertEquals(1, received.size)
            val share = received[0]
            assertEquals("https://crow.build/share", share.url)
            assertEquals("Check this", share.subject)
            assertEquals("raven:primary", share.shortcutId)
            assertEquals(0, share.droppedStreamCount)
            assertFalse(share.truncated)
            assertEquals(1, share.streams.size)

            val stream = share.streams[0]
            assertTrue(stream.file.exists())
            assertTrue(
                stream.file.absolutePath.contains(
                    "${File.separator}${AndroidShares.SHARES_CACHE_DIR_NAME}${File.separator}${share.id}${File.separator}"
                ),
                stream.file.absolutePath,
            )
            assertTrue(stream.file.name.endsWith(".png"), stream.file.name)
            assertContentEquals(pngBytes, stream.file.readBytes())
            assertEquals("image/png", stream.sniffedMimeType)
            assertEquals("image/jpeg", stream.declaredMimeType)
            assertEquals("____secret_myphoto.png", stream.displayName)
            assertEquals(pngBytes.size.toLong(), stream.sizeBytes)

            // Releasing deletes the cached share directory immediately.
            val shareDir = stream.file.parentFile!!
            assertTrue(shareDir.exists())
            share.release()
            assertFalse(stream.file.exists())
            assertFalse(shareDir.exists())

            unsub()
            ctrl.destroy()
        } finally {
            unsubShortcut()
        }
    }

    @Test
    fun recreatedTrampolineStillDeliversTheShareButAHistoryLaunchDoesNot() {
        val uri = registerExternalFile("photo2", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1), "image/jpeg")
        val shareIntent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
            }
        // Recreated after a rotation or a process death mid-copy: saved state is non-null.
        val ctrl =
            Robolectric.buildActivity(CrowShareActivity::class.java, shareIntent)
                .create(android.os.Bundle())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val forwarded = Shadows.shadowOf(app).nextStartedActivity
        assertNotNull(forwarded, "a recreated trampoline must still hand the share over")
        val received = ArrayList<IncomingShare>()
        val unsub = app.processHost.shares.onShare { received += it }
        assertTrue(app.processHost.deliverShareToken(forwarded.getStringExtra(EXTRA_SHARE_TOKEN)!!))
        assertEquals(1, received.single().streams.size)
        received.single().release()
        unsub()
        ctrl.destroy()

        val fromHistory =
            Intent(shareIntent).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val historyCtrl =
            Robolectric.buildActivity(CrowShareActivity::class.java, fromHistory).create()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(historyCtrl.get().isFinishing)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
        historyCtrl.destroy()
    }

    @Test
    fun aTextSharesPreviewThumbnailIsNotASharedStream() {
        val thumb = registerExternalFile("favicon", byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), "image/png")
        // Chrome: text/plain ACTION_SEND with EXTRA_TEXT and a ClipData preview thumbnail.
        val textShare =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, "https://example.com/")
                clipData = ClipData.newRawUri("preview", thumb)
            }
        assertEquals(emptyList(), CrowShareActivity.collectCandidateUris(textShare, isMultiple = false))

        // A multi-share whose sender put the streams only in ClipData still gets them.
        val clipOnlyMultiple =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                clipData = ClipData.newRawUri("a", thumb)
            }
        assertEquals(listOf(thumb), CrowShareActivity.collectCandidateUris(clipOnlyMultiple, isMultiple = true))
    }

    @Test
    fun ownProviderAddressedThroughAnotherUserIsStillOwn() {
        val own = "${app.packageName}.fileprovider"
        assertTrue(CrowShareActivity.isOwnAppAuthority(app, Uri.parse("content://$own/x")))
        assertTrue(CrowShareActivity.isOwnAppAuthority(app, Uri.parse("content://10@$own/x")))
        assertFalse(
            CrowShareActivity.isOwnAppAuthority(
                app,
                Uri.parse("content://10@${ExternalTestProvider.AUTHORITY}/x"),
            )
        )
    }

    @Test
    fun filtersNonContentOwnAuthorityOwnUidOverSizeAndOverCountStreams() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val validUris =
            (1..10).map { i ->
                registerExternalFile("img_$i", pngHeader + byteArrayOf(i.toByte()), "image/png")
            }
        val ownAuthorityUri = Uri.parse("content://${app.packageName}.fileprovider/img_1")
        val fileSchemeUri = Uri.parse("file:///etc/hosts")
        val httpSchemeUri = Uri.parse("https://example.com/a.png")

        val allUris = JavaArrayList<Uri>()
        allUris.add(fileSchemeUri)
        allUris.add(httpSchemeUri)
        allUris.add(ownAuthorityUri)
        allUris.addAll(validUris) // 10 valid -> first 8 kept, last 2 dropped by MAX_STREAMS

        val intent =
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, allUris)
                // Duplicate one already-listed URI via ClipData -> deduplicated, not double-counted.
                clipData = ClipData.newRawUri("dup", validUris[0])
            }

        val ctrl = Robolectric.buildActivity(CrowShareActivity::class.java, intent).create()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val forwarded = Shadows.shadowOf(app).nextStartedActivity
        val token = forwarded.getStringExtra(EXTRA_SHARE_TOKEN)!!
        assertTrue(app.processHost.deliverShareToken(token))

        val received = ArrayList<IncomingShare>()
        val unsub = app.processHost.shares.onShare { received += it }
        assertEquals(1, received.size)
        val share = received[0]
        assertTrue(share.isMultiple)
        assertEquals(IncomingShare.MAX_STREAMS, share.streams.size)
        // 3 rejected (file://, https://, own authority) + 2 over MAX_STREAMS = 5 dropped
        assertEquals(5, share.droppedStreamCount)
        share.release()
        unsub()
        ctrl.destroy()

        // Direct own-authority check: must reject our own FileProvider URI even when under MAX_STREAMS.
        val ownAuthDir = File(app.cacheDir, "own-auth-check")
        val ownAuthBatch =
            CrowShareActivity.copyAcceptedStreams(
                context = app,
                uris = listOf(ownAuthorityUri),
                shareDir = ownAuthDir,
                fallbackMimeType = "image/png",
            )
        assertTrue(ownAuthBatch.streams.isEmpty(), "Own-app authority URI must be rejected")
        assertEquals(1, ownAuthBatch.droppedCount)
        assertFalse(ownAuthDir.exists())

        // Own-UID file descriptor check rejects proxied descriptors belonging to Process.myUid().
        CrowShareActivity.uidOfDescriptor = { Process.myUid() }
        val ownUidDir = File(app.cacheDir, "own-uid-check")
        val ownUidBatch =
            CrowShareActivity.copyAcceptedStreams(
                context = app,
                uris = listOf(validUris[0]),
                shareDir = ownUidDir,
                fallbackMimeType = "image/png",
            )
        assertTrue(ownUidBatch.streams.isEmpty())
        assertEquals(1, ownUidBatch.droppedCount)
        assertFalse(ownUidDir.exists())

        // Per-stream size cap aborts copy, deletes partial file, and increments droppedCount.
        CrowShareActivity.uidOfDescriptor = { Process.myUid() + 999 }
        val oversizedUri = registerExternalFile("big", ByteArray(2048) { 7 }, "application/octet-stream")
        val capDir = File(app.cacheDir, "cap-check")
        val capBatch =
            CrowShareActivity.copyAcceptedStreams(
                context = app,
                uris = listOf(oversizedUri),
                shareDir = capDir,
                fallbackMimeType = "application/octet-stream",
                maxStreamBytes = 512L,
            )
        assertTrue(capBatch.streams.isEmpty())
        assertEquals(1, capBatch.droppedCount)
        assertFalse(capDir.exists())
    }

    @Test
    fun truncatesOversizedTextAndSubjectAndIgnoresSpoofedTokens() {
        val hugeText = "a".repeat(IncomingShare.MAX_TEXT_LENGTH + 100)
        val hugeSubject = "b".repeat(IncomingShare.MAX_SUBJECT_LENGTH + 50)
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, hugeText)
                putExtra(Intent.EXTRA_SUBJECT, hugeSubject)
            }
        val ctrl = Robolectric.buildActivity(CrowShareActivity::class.java, intent).create()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Spoofed/unknown token is silently ignored.
        val received = ArrayList<IncomingShare>()
        val unsub = app.processHost.shares.onShare { received += it }
        assertTrue(app.processHost.deliverShareToken("00000000-0000-0000-0000-000000000000"))
        assertTrue(received.isEmpty())

        val forwarded = Shadows.shadowOf(app).nextStartedActivity
        assertNotNull(forwarded)
        val token = forwarded.getStringExtra(EXTRA_SHARE_TOKEN)!!
        assertTrue(app.processHost.deliverShareToken(token))
        assertEquals(1, received.size)
        val share = received[0]
        assertTrue(share.truncated)
        assertEquals(IncomingShare.MAX_TEXT_LENGTH, share.text?.length)
        assertEquals(IncomingShare.MAX_SUBJECT_LENGTH, share.subject?.length)
        assertNull(share.url)

        unsub()
        ctrl.destroy()
    }

    @Test
    fun purgesShareDirectoriesOlderThan24HoursAndEvictsOverflowStagedTokens() {
        var now = 1_000_000_000L
        val shares = AndroidShares(app.processHost, app, clock = { now }, autoPurgeOnInit = false)

        val oldDir = File(shares.sharesRootDir, "old-share").apply { mkdirs() }
        val oldFile = File(oldDir, "a.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        oldDir.setLastModified(now - IncomingShare.RETENTION_MILLIS - 1_000L)

        val freshDir = File(shares.sharesRootDir, "fresh-share").apply { mkdirs() }
        val freshFile = File(freshDir, "b.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        freshDir.setLastModified(now - 60_000L)

        val purged = shares.purgeExpiredShares(nowMillis = now)
        assertEquals(1, purged)
        assertFalse(oldFile.exists())
        assertFalse(oldDir.exists())
        assertTrue(freshFile.exists())

        // Staging > MAX_STAGED_ENTRIES evicts oldest entry and deletes its directory.
        val firstShareDir = File(shares.sharesRootDir, "staged-0").apply { mkdirs() }
        File(firstShareDir, "x.bin").writeBytes(byteArrayOf(9))
        val firstToken =
            shares.stage(IncomingShare(id = "staged-0", mimeType = "text/plain", text = "0"))
        for (i in 1..AndroidShares.MAX_STAGED_ENTRIES) {
            shares.stage(IncomingShare(id = "staged-$i", mimeType = "text/plain", text = "$i"))
        }
        assertFalse(firstShareDir.exists(), "Evicted staged share dir should be cleaned up")
        assertFalse(shares.onTokenDelivered(firstToken), "Evicted token must no longer deliver")

        // Fallback ShortcutManager.reportShortcutUsed when no onShortcutUsed listener exists.
        val directToken =
            shares.stage(
                IncomingShare(
                    id = "direct-fallback",
                    mimeType = "text/plain",
                    text = "hi",
                    shortcutId = "conv:1",
                )
            )
        assertTrue(shares.onTokenDelivered(directToken))
        val sm = app.getSystemService(ShortcutManager::class.java)
        assertNotNull(sm)

        shares.close()
    }
}
