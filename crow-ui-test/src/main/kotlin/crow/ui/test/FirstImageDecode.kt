package crow.ui.test

import android.graphics.ImageDecoder
import android.os.Build
import java.io.File
import java.io.IOException
import org.robolectric.annotation.GraphicsMode
import org.robolectric.config.ConfigurationRegistry

/**
 * Decodes one image file alone, before any screen loads pictures.
 *
 * The first time Robolectric's native decoder opens a file, it looks Java classes up under a
 * run-once lock. When two image workers get there together (a screen with two local pictures), the
 * JVM freezes or crashes in most runs (seen with JDK 17.0.6 on Apple silicon).
 */
internal object FirstImageDecode {
    private val decoded: Unit by lazy {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                ConfigurationRegistry.get(GraphicsMode.Mode::class.java) == GraphicsMode.Mode.NATIVE
        ) {
            // A file, because that is the path with the lock; what's in it doesn't matter.
            val file = File.createTempFile("crow-first-decode", null)
            try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
            } catch (_: IOException) {
                // An empty file is no picture.
            } finally {
                file.delete()
            }
        }
    }

    fun finish(): Unit = decoded
}
