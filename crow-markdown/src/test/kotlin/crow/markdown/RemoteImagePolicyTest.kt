package crow.markdown

import android.graphics.Bitmap
import crow.image.DataSource
import crow.image.DecodedFetchResult
import crow.image.Fetcher
import crow.image.ImageLoader
import crow.ui.CrowSemanticsSpi
import crow.ui.LocalImageLoader
import crow.ui.Modifier
import crow.ui.Role
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.node.ImageNode
import crow.ui.node.LNode
import crow.ui.padding
import crow.ui.semanticWindow
import crow.ui.test.HeadlessApp
import crow.ui.test.headless
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@OptIn(CrowSemanticsSpi::class)
@RunWith(RobolectricTestRunner::class)
class RemoteImagePolicyTest {

    private fun recordingLoader(recorded: CopyOnWriteArrayList<String>): ImageLoader =
        ImageLoader.Builder(RuntimeEnvironment.getApplication())
            .diskCache(null)
            .components {
                add(
                    Fetcher.Factory { data, _, _ ->
                        Fetcher {
                            recorded.add(data.toString())
                            DecodedFetchResult(
                                image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888),
                                dataSource = DataSource.Memory,
                            )
                        }
                    }
                )
            }
            .build()

    private fun awaitCondition(app: HeadlessApp, timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met within ${timeoutMs}ms" }
            app.frame()
            Thread.sleep(10)
        }
    }

    @Test
    fun onTapBlocksRemoteImageUntilTappedAndExposesButtonSemantics() {
        val requested = CopyOnWriteArrayList<String>()
        val loader = recordingLoader(requested)
        var semWindow: SemanticWindow? = null
        val url = "https://evil.test/?q=secret-token"

        try {
            headless(widthDp = 411, heightDp = 640) {
                semWindow = semanticWindow()
                LocalImageLoader(loader) {
                    Markdown(
                        content = "![Chart]($url)",
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        components = MarkdownComponents(remoteImages = RemoteImagePolicy.OnTap),
                    )
                }
            }.use { app ->
                app.settle()
                Thread.sleep(80)
                app.settle()

                // Remote image must not load before tap, and no ImageNode may be mounted.
                assertEquals(emptyList(), requested.toList(), "Remote image must not load before tap")
                assertNull(findLNode(app.root) { it is ImageNode }, "ImageNode must not mount before tap")
                assertNotNull(app.findOrNull("Image from evil.test · Tap to load"))
                assertNull(app.findOrNull("secret-token"), "Query string must not appear in placeholder")

                // TalkBack: placeholder is a clickable Button with a clear label naming the host.
                val semRoot = checkNotNull(semWindow?.root())
                val buttonSem =
                    findSemanticNode(semRoot) {
                        it.role == Role.Button &&
                            it.contentDescription?.contains("Image from evil.test · Tap to load") == true
                    }
                assertNotNull(buttonSem, "Placeholder must expose Role.Button with host label")
                assertTrue(buttonSem.isClickable, "Placeholder button must be clickable")
                assertTrue(
                    buttonSem.contentDescription?.contains("Chart") == true,
                    "Button label should include alt text when present: ${buttonSem.contentDescription}",
                )

                // Tapping the placeholder loads the remote image.
                app.tap("Image from evil.test · Tap to load")
                app.settle()
                awaitCondition(app) { url in requested }

                assertEquals(listOf(url), requested.toList())
                assertNull(app.findOrNull("Image from evil.test · Tap to load"))
                assertNotNull(findLNode(app.root) { it is ImageNode }, "ImageNode must mount after tap")
            }
        } finally {
            loader.close()
        }
    }

    @Test
    fun onTapLoadsLocalSchemesDirectlyAndGatesNonLocalSchemes() {
        val localRequested = CopyOnWriteArrayList<String>()
        val localLoader = recordingLoader(localRequested)
        val localUrls =
            listOf(
                "file:///tmp/generated-image.png",
                "content://crow.raven.files/media/42",
                "android.resource://crow.raven/drawable/sample",
            )
        val localMd = localUrls.joinToString("\n\n") { "![local]($it)" }

        try {
            headless(widthDp = 411, heightDp = 891) {
                LocalImageLoader(localLoader) {
                    Markdown(
                        content = localMd,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        components = MarkdownComponents(remoteImages = RemoteImagePolicy.OnTap),
                    )
                }
            }.use { app ->
                app.settle()
                awaitCondition(app) { localRequested.size >= localUrls.size }
                assertEquals(localUrls.toSet(), localRequested.toSet())
                assertNull(app.findOrNull("Tap to load"), "Local images must not show Tap to load")
            }
        } finally {
            localLoader.close()
        }

        // Non-local schemes (http, ftp, protocol-relative, UNC file://host, data:) must all be gated.
        val nonLocalRequested = CopyOnWriteArrayList<String>()
        val nonLocalLoader = recordingLoader(nonLocalRequested)
        val nonLocalMd =
            """
            ![](http://plain.test/a.png)

            ![](ftp://files.evil.test/b.png)

            ![](//proto.evil.test/c.png)

            ![](file://unc.evil.test/share/d.png)

            ![](data:image/png;base64,AAAA)
            """.trimIndent()

        try {
            headless(widthDp = 411, heightDp = 891) {
                LocalImageLoader(nonLocalLoader) {
                    Markdown(
                        content = nonLocalMd,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        components = MarkdownComponents(remoteImages = RemoteImagePolicy.OnTap),
                    )
                }
            }.use { app ->
                app.settle()
                Thread.sleep(80)
                app.settle()
                assertEquals(emptyList(), nonLocalRequested.toList(), "No non-local scheme may auto-load")
                assertNotNull(app.findOrNull("Image from plain.test · Tap to load"))
                assertNotNull(app.findOrNull("Image from files.evil.test · Tap to load"))
                assertNotNull(app.findOrNull("Image from proto.evil.test · Tap to load"))
                assertNotNull(app.findOrNull("Image from unc.evil.test · Tap to load"))
                assertNotNull(app.findOrNull("Remote image · Tap to load"))
            }
        } finally {
            nonLocalLoader.close()
        }
    }

    @Test
    fun defaultPolicyLoadsRemoteImagesImmediately() {
        val requested = CopyOnWriteArrayList<String>()
        val loader = recordingLoader(requested)
        val url = "https://cdn.example.com/photo.png"

        try {
            headless(widthDp = 411, heightDp = 640) {
                LocalImageLoader(loader) {
                    Markdown(
                        content = "![Photo]($url)",
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    )
                }
            }.use { app ->
                app.settle()
                awaitCondition(app) { url in requested }
                assertEquals(listOf(url), requested.toList())
                assertNull(app.findOrNull("Tap to load"))
            }
        } finally {
            loader.close()
        }
    }

    @Test
    fun onTapInStreamingMarkdownAndLinkedImageGatesLoadAndLinkUntilTapped() {
        val requested = CopyOnWriteArrayList<String>()
        val loader = recordingLoader(requested)
        val clickedLinks = ArrayList<String>()
        val state = StreamingMarkdownState()

        try {
            headless(widthDp = 411, heightDp = 891) {
                LocalImageLoader(loader) {
                    StreamingMarkdown(
                        state = state,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        components = MarkdownComponents(remoteImages = RemoteImagePolicy.OnTap),
                        callbacks = MarkdownCallbacks(onLinkClick = { clickedLinks += it }),
                    )
                }
            }.use { app ->
                state.append("Intro\n\n![leak](https://evil.test/?q=")
                app.frame()
                state.append("private)\n\n[![Badge](https://tracker.test/b.png)](https://crow.build)")
                app.frame()
                state.finish()
                app.settle()
                Thread.sleep(80)
                app.settle()

                assertEquals(emptyList(), requested.toList(), "Streaming must never auto-load remote images")
                assertEquals(emptyList(), clickedLinks)
                assertNotNull(app.findOrNull("Image from evil.test · Tap to load"))
                assertNotNull(app.findOrNull("Image from tracker.test · Tap to load"))

                // Tapping the linked image placeholder loads that image without firing onLinkClick
                // and without loading the other image.
                app.tap("Image from tracker.test · Tap to load")
                app.settle()
                awaitCondition(app) { "https://tracker.test/b.png" in requested }

                assertEquals(listOf("https://tracker.test/b.png"), requested.toList())
                assertEquals(emptyList(), clickedLinks, "Tap-to-load must not navigate the enclosing link")
                assertFalse("https://evil.test/?q=private" in requested)

                // Once loaded, tapping the image fires onLinkClick as normal.
                app.tap("Badge")
                app.settle()
                assertEquals(listOf("https://crow.build"), clickedLinks)
            }
        } finally {
            loader.close()
        }
    }

    private fun findSemanticNode(node: SemanticNode, predicate: (SemanticNode) -> Boolean): SemanticNode? {
        if (predicate(node)) return node
        for (child in node.children) {
            val found = findSemanticNode(child, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun findLNode(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val found = findLNode(node.child(i), predicate)
            if (found != null) return found
        }
        return null
    }
}
