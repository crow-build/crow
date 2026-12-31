package crow.system

import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class SharedFilesTest {
    private val app = RuntimeEnvironment.getApplication()
    private val file = File(app.filesDir, "secret-id.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }

    private fun share(name: String): Uri {
        assertTrue(runBlocking { app.shareFile(file, "image/png", name, title = "A raven") })
        val chooser = assertNotNull(shadowOf(app).nextStartedActivity)
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        @Suppress("DEPRECATION") val send = assertNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("image/png", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0, "the other app may read it")
        @Suppress("DEPRECATION") val uri = assertNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(uri, assertNotNull(send.clipData).getItemAt(0).uri)
        return uri
    }

    @Test
    fun theOtherAppReadsACopyUnderTheNameGiven() {
        val uri = share("Raven at dusk.png")
        assertContentEquals(file.readBytes(), assertNotNull(app.contentResolver.openInputStream(uri)).use { it.readBytes() })
        assertNotNull(app.contentResolver.query(uri, null, null, null, null)).use { row ->
            assertTrue(row.moveToFirst())
            assertEquals("Raven at dusk.png", row.getString(row.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
            assertEquals(3L, row.getLong(row.getColumnIndexOrThrow(OpenableColumns.SIZE)))
        }
    }

    @Test
    fun nothingElseOfTheAppsCanBeReadOrChanged() {
        val uri = share("a.png")
        assertFailsWith<FileNotFoundException> { app.contentResolver.openOutputStream(uri) }
        val base = "content://${uri.authority}"
        for (path in listOf("/..%2F..%2Ffiles/secret-id.png", "/x/..%2F..%2F..%2Ffiles%2Fsecret-id.png", "/a", "/a/b/c", "/a/b")) {
            assertNull(SharedFiles.fileOf(app, Uri.parse(base + path)), path)
        }
        val provider =
            assertNotNull(app.packageManager.resolveContentProvider(assertNotNull(uri.authority), 0))
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
    }

    @Test
    fun aNameCannotLeaveTheFolder() {
        assertEquals("-..-x.png", SharedFiles.safeName("../../x.png"))
        assertEquals("file", SharedFiles.safeName(" .. "))
    }

    @Test
    fun copiesOlderThanADayAreCleared() {
        val old = assertNotNull(SharedFiles.fileOf(app, share("old.png")))
        assertNotNull(old.parentFile).setLastModified(System.currentTimeMillis() - 25L * 60 * 60 * 1000)
        val recent = assertNotNull(SharedFiles.fileOf(app, share("recent.png")))
        share("new.png")
        assertFalse(old.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun aMissingFileIsNotShared() {
        assertFalse(runBlocking { app.shareFile(File(app.filesDir, "gone.png"), "image/png") })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    @Config(sdk = [28])
    fun savingToTheGalleryNeedsAndroid10() {
        assertFalse(canSaveImageToGallery)
        assertFalse(runBlocking { app.saveImageToGallery(file, "image/png", "a.png", "Raven") })
    }

    @Test
    fun aFailedSaveLeavesNoGalleryEntry() {
        assertTrue(canSaveImageToGallery)
        val gone = File(app.filesDir, "gone.png")
        assertFalse(runBlocking { app.saveImageToGallery(gone, "image/png", "a.png", "Raven") })
        assertEquals(shadowOf(app.contentResolver).insertStatements.size, shadowOf(app.contentResolver).deleteStatements.size)
    }

    @Test
    fun aSavedPictureIsShownOnlyOnceItIsWritten() {
        assertTrue(runBlocking { app.saveImageToGallery(file, "image/png", "a.png", "Raven/x") })
        val resolver = shadowOf(app.contentResolver)
        val values: ContentValues = resolver.insertStatements.single().contentValues
        assertEquals("a.png", values.getAsString(MediaStore.Images.Media.DISPLAY_NAME))
        assertEquals("Pictures/Raven-x", values.getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.Images.Media.IS_PENDING))
        val done = resolver.updateStatements.single().contentValues
        assertEquals(0, done.getAsInteger(MediaStore.Images.Media.IS_PENDING))
    }
}
