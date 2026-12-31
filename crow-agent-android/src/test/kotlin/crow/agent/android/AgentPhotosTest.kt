package crow.agent.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import crow.agent.AgentHome
import crow.agent.Provenance
import crow.agent.readImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AgentPhotosTest {
    private val folder = Files.createTempDirectory("photos").toFile()
    private val home = AgentHome(File(folder, "r1"))

    @AfterTest
    fun cleanUp() {
        folder.deleteRecursively()
    }

    /** Left half red, right half blue. */
    private fun twoColors(width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            val row = IntArray(width) { if (it < width / 2) Color.RED else Color.BLUE }
            for (y in 0 until height) setPixels(row, 0, width, 0, y, width, 1)
        }

    private fun bytes(bitmap: Bitmap, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG): ByteArray =
        ByteArrayOutputStream().also { bitmap.compress(format, 95, it) }.toByteArray()

    private fun add(bytes: ByteArray) = runBlocking { AgentPhotos.add(home) { ByteArrayInputStream(bytes) } }

    private fun saved(path: String): Bitmap = BitmapFactory.decodeFile(File(home.workspace, path).path)

    @Test
    fun aLargePhotoIsScaledDownAndKeepsItsShape() {
        val image = assertNotNull(add(bytes(twoColors(4000, 2000))))
        val out = saved(image.path)
        assertEquals(AgentPhotos.MAX_SIDE to AgentPhotos.MAX_SIDE / 2, out.width to out.height)
        assertEquals("image/jpeg", image.mimeType)
        assertNotNull(home.readImage(image))
    }

    @Test
    fun aSmallPhotoIsNotEnlarged() {
        val out = saved(assertNotNull(add(bytes(twoColors(300, 200)))).path)
        assertEquals(300 to 200, out.width to out.height)
    }

    @Test
    fun aSidewaysPhotoIsTurnedUprightAndLosesWhereItWasTaken() {
        val taken = File(folder, "taken.jpg").apply { writeBytes(bytes(twoColors(400, 200))) }
        ExifInterface(taken.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "35/1,41/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "51/1,25/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            saveAttributes()
        }
        assertTrue(ExifInterface(taken.path).getLatLong(FloatArray(2)), "the photo starts with a place")

        val image = assertNotNull(add(taken.readBytes()))
        val out = saved(image.path)
        // Turned a quarter clockwise, its left edge (red) is now the top.
        assertEquals(200 to 400, out.width to out.height)
        assertTrue(Color.red(out.getPixel(100, 40)) > 200, "red on top")
        assertTrue(Color.blue(out.getPixel(100, 360)) > 200, "blue below")
        assertFalse(ExifInterface(File(home.workspace, image.path).path).getLatLong(FloatArray(2)))
    }

    @Test
    fun seeThroughPartsTurnWhiteNotBlack() {
        val clear = Bitmap.createBitmap(50, 50, Bitmap.Config.ARGB_8888)
        val out = saved(assertNotNull(add(bytes(clear, Bitmap.CompressFormat.PNG))).path)
        assertTrue(Color.green(out.getPixel(25, 25)) > 250)
    }

    @Test
    fun aSavedPhotoCountsAsOutsideContent() {
        val image = assertNotNull(add(bytes(twoColors(40, 20))))
        assertEquals(Provenance.Untrusted, home.trust.read(File(home.workspace, image.path)).provenance)
    }

    @Test
    fun whatIsNotAPictureIsRefusedAndLeavesNothingBehind() {
        assertNull(add("not a picture".toByteArray()))
        assertNull(runBlocking { AgentPhotos.add(home) { null } })
        assertNull(runBlocking { AgentPhotos.add(home) { error("gone") } })
        assertTrue(File(home.workspace, AgentPhotos.FOLDER).listFiles().orEmpty().isEmpty())
    }
}
