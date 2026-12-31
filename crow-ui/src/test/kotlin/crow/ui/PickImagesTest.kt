package crow.ui

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class PickImagesTest {
    private fun uri(n: Int): Uri = Uri.parse("content://photos/$n")

    private fun picked(vararg uris: Uri): Intent =
        Intent().apply {
            clipData =
                ClipData.newRawUri("", uris.first()).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        }

    @Test
    @Config(sdk = [34])
    fun usesTheSystemPhotoPickerWhereThereIsOne() {
        val several = ActivityContracts.PickImages(4).createIntent(Unit)
        assertEquals(MediaStore.ACTION_PICK_IMAGES, several.action)
        assertEquals("image/*", several.type)
        assertEquals(4, several.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 0))

        // The picker rejects a limit of 1, and one above the system's own.
        val one = ActivityContracts.PickImages(1).createIntent(Unit)
        assertFalse(one.hasExtra(MediaStore.EXTRA_PICK_IMAGES_MAX))
        val tooMany = ActivityContracts.PickImages(Int.MAX_VALUE).createIntent(Unit)
        assertEquals(
            MediaStore.getPickImagesMaxLimit(),
            tooMany.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 0),
        )
    }

    @Test
    @Config(sdk = [30])
    fun fallsBackToTheDocumentPicker() {
        val intent = ActivityContracts.PickImages(3).createIntent(Unit)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertEquals("image/*", intent.type)
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }

    @Test
    fun readsOneSeveralOrNoPictures() {
        val pick = ActivityContracts.PickImages(2)
        assertEquals(listOf(uri(1)), pick.parseResult(Activity.RESULT_OK, Intent().setData(uri(1))))
        assertEquals(
            listOf(uri(1), uri(2)),
            pick.parseResult(Activity.RESULT_OK, picked(uri(1), uri(2), uri(3))),
        )
        assertEquals(emptyList(), pick.parseResult(Activity.RESULT_CANCELED, picked(uri(1))))
        assertEquals(emptyList(), pick.parseResult(Activity.RESULT_OK, null))
        assertFailsWith<IllegalArgumentException> { ActivityContracts.PickImages(0) }
    }
}
