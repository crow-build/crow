package crow.raven

import crow.lens.LensTheme
import crow.raven.conversation.SentPhotos
import crow.ui.node.LNode
import crow.ui.test.headless
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SentPhotosTest {
    @Test
    fun severalPhotosAreToldApartByTheirPlace() {
        val folder = Files.createTempDirectory("sent-photos").toFile()
        val files = listOf("a.jpg", "b.jpg", "gone.jpg").map { File(folder, it) }
        files.take(2).forEach { it.writeBytes(byteArrayOf(1)) }
        fun descriptions(sent: List<File>): List<String> {
            val found = ArrayList<String>()
            headless(widthDp = 360, heightDp = 640, density = 1f) {
                    LensTheme(dark = false) { SentPhotos(sent, onOpen = {}) }
                }
                .use { app ->
                    app.settle()
                    fun walk(n: LNode) {
                        n.contentDescription?.let { found += it }
                        for (i in 0 until n.childCount) walk(n.child(i))
                    }
                    walk(app.root)
                }
            return found
        }
        try {
            assertEquals(
                listOf("Photo 1 of 3 you sent", "Photo 2 of 3 you sent", "Photo 3 of 3 deleted"),
                descriptions(files),
            )
            assertEquals(listOf("Photo you sent"), descriptions(files.take(1)))
        } finally {
            folder.deleteRecursively()
        }
    }
}
