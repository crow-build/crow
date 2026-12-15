package crow.live.android

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.view.View.MeasureSpec
import crow.runtime.HotComponent
import crow.runtime.HotRegistry
import crow.runtime.TextState
import crow.runtime.UiScope
import crow.signals.flush
import crow.ui.Box
import crow.ui.Column
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextField
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.CrowView
import crow.ui.semantics
import crow.ui.setContent
import crow.ui.size
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies the headless-device seams in `crow-live-android` (`AGENTIC-CLOUD.md §5.0–§5.1`):
 * - `CrowDevAgentStarter` is inert under Robolectric.
 * - `WindowCapture` masks `agentSecret()`, `agentHidden()` containers, and password fields before
 *   cropping or encoding to PNG/WebP.
 * - `CMD_RELOAD_CLASSES` loads JVM `.class` JARs through `HidingParentClassLoader` generations and
 *   invokes `HotRegistry.reload`.
 * - `CrowDevAgent` in headless mode strips trace durations (`tsUs`, `durationUs`), sets
 *   `"headless":true`, and serves custom `AgentTransport` / `CodeLoader` seams.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HeadlessAgentSeamsAndCaptureTest {

    @Test
    fun devAgentStarterIsInertUnderRobolectric() {
        CrowDevAgentStarter.agent = null
        assertTrue(CrowDevAgentStarter.isRobolectricRuntime())
        val starter = CrowDevAgentStarter()
        assertTrue(starter.onCreate())
        assertNull(CrowDevAgentStarter.agent)
    }

    @Test
    fun windowCaptureMasksSecretsHiddenContainersAndPasswordsAndEncodesWebp() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val host = CrowView(activity)
        val passState = TextState("hunter2")

        val owner =
            host.setContent {
                Column(Modifier.size(200.dp, 200.dp)) {
                    // Container with NO contentDescription/role of its own, marked agentHidden.
                    Box(Modifier.size(200.dp, 40.dp).semantics { agentHidden() }) {
                        Text("Internal debug banner")
                    }
                    // Secret subtree.
                    Box(Modifier.size(200.dp, 40.dp).semantics { agentSecret() }) {
                        Text("sk-secret-key")
                    }
                    // Password field.
                    TextField(
                        state = passState,
                        keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().height(40.dp),
                    )
                    // Public region at bottom.
                    Box(Modifier.size(200.dp, 40.dp)) { Text("Public") }
                }
            }
        try {
            flush()
            activity.setContentView(host)
            org.robolectric.shadows.ShadowLooper.shadowMainLooper().idle()
            host.measure(
                MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(200, MeasureSpec.EXACTLY),
            )
            host.layout(0, 0, 200, 200)
            val loc = IntArray(2)
            host.getLocationInWindow(loc)
            val ox = loc[0]
            val oy = loc[1]

            val rects = WindowCapture.collectSecretAndHiddenWindowRects(activity.window.decorView)
            assertTrue(
                rects.size >= 3,
                "Expected at least 3 sensitive rects (hidden container, secret subtree, password field), got ${rects.size}",
            )

            val bmp = Bitmap.createBitmap(ox + 200, oy + 200, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(0xFFFFFFFF.toInt())
            WindowCapture.maskRectsOnBitmap(bmp, rects)

            // Hidden container (y=0..40), secret subtree (y=40..80), password field (y=80..120)
            // must all be masked; public bottom box (y=120..160) stays untouched.
            assertFalse(bmp.getPixel(ox + 20, oy + 20) == 0xFFFFFFFF.toInt(), "hidden container must be masked; rects=$rects loc=(${ox},${oy})")
            assertFalse(bmp.getPixel(ox + 20, oy + 60) == 0xFFFFFFFF.toInt(), "secret subtree must be masked")
            assertFalse(bmp.getPixel(ox + 20, oy + 100) == 0xFFFFFFFF.toInt(), "password field must be masked")
            assertEquals(
                0xFFFFFFFF.toInt(),
                bmp.getPixel(ox + 20, oy + 140),
                "public region must stay unmasked",
            )

            // Verify crop + PNG and WebP encoding.
            val cropped = WindowCapture.cropBitmap(bmp, Rect(ox, oy, ox + 100, oy + 160))
            assertNotNull(cropped)
            assertEquals(100, cropped.width)
            assertEquals(160, cropped.height)

            val pngBytes = WindowCapture.encodeBitmap(cropped, format = "png")
            assertTrue(pngBytes.size > 16)
            assertEquals(0x89.toByte(), pngBytes[0])
            assertEquals('P'.code.toByte(), pngBytes[1])

            val webpBytes = WindowCapture.encodeBitmap(cropped, format = "webp", quality = 85)
            assertTrue(webpBytes.size > 16)
            assertEquals("RIFF", webpBytes.copyOfRange(0, 4).decodeToString())
            assertEquals("WEBP", webpBytes.copyOfRange(8, 12).decodeToString())
            val decoded = BitmapFactory.decodeByteArray(webpBytes, 0, webpBytes.size)
            assertNotNull(decoded)
            assertEquals(100, decoded.width)
            assertEquals(160, decoded.height)

            cropped.recycle()
            bmp.recycle()
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun headlessTraceDropsTimingsAndFlagsHeadless() {
        val raw =
            """{"events":[{"name":"frame","tsUs":123456,"durationUs":16420,"phase":"X"},{"durationUs":900,"name":"layout","tsUs":124000}],"count":2}"""
        val stripped = CrowDevAgent.stripHeadlessTraceDurations(raw)
        val json = JSONObject(stripped)
        assertTrue(json.getBoolean("headless"))
        assertEquals(2, json.getInt("count"))
        val events = json.getJSONArray("events")
        assertEquals(2, events.length())
        for (i in 0 until events.length()) {
            val ev = events.getJSONObject(i)
            assertFalse(ev.has("tsUs"), "tsUs must be stripped in headless mode: $ev")
            assertFalse(ev.has("durationUs"), "durationUs must be stripped in headless mode: $ev")
        }
    }

    @Test
    fun customTransportAndCodeLoaderDriveClassReloadAcrossGenerations() {
        val acceptedQueue = LinkedBlockingQueue<AgentConnectionHandle>()
        val closed = AtomicBoolean(false)
        val transport =
            object : AgentTransport {
                override fun accept(): AgentConnectionHandle {
                    val conn = acceptedQueue.take()
                    if (closed.get()) throw IllegalStateException("closed")
                    return conn
                }

                override fun close() {
                    closed.set(true)
                    acceptedQueue.offer(
                        object : AgentConnectionHandle {
                            override val input = PipedInputStream()
                            override val output = PipedOutputStream()
                            override fun setSoTimeout(timeoutMs: Int) {}
                            override fun isPeerDisconnected(): Boolean = true
                            override fun close() {}
                        }
                    )
                }
            }

        val customLoaderCalls = AtomicInteger(0)
        val seenParents = ArrayList<ClassLoader>()
        val customCodeLoader =
            object : CodeLoader {
                override fun load(
                    payload: ByteArray,
                    parentLoader: ClassLoader,
                    isClassJar: Boolean,
                ): LoadedCodeResult {
                    assertTrue(isClassJar)
                    customLoaderCalls.incrementAndGet()
                    seenParents += parentLoader
                    val entries = HashMap<String, ByteArray>()
                    java.util.zip.ZipInputStream(payload.inputStream()).use { zis ->
                        while (true) {
                            val e = zis.nextEntry ?: break
                            if (e.name.endsWith(".class")) {
                                entries[e.name.removeSuffix(".class").replace('/', '.')] =
                                    zis.readBytes()
                            }
                        }
                    }
                    val loader = ByteArrayClassLoader(entries, parentLoader)
                    return LoadedCodeResult(loader, entries.keys)
                }
            }

        val clientToServerOut = PipedOutputStream()
        val clientToServerIn = PipedInputStream(clientToServerOut, 64 * 1024)
        val serverToClientOut = PipedOutputStream()
        val serverToClientIn = PipedInputStream(serverToClientOut, 64 * 1024)

        val handle =
            object : AgentConnectionHandle {
                override val input = clientToServerIn
                override val output = serverToClientOut
                override fun setSoTimeout(timeoutMs: Int) {}
                override fun isPeerDisconnected(): Boolean = false
                override fun close() {
                    try { clientToServerIn.close() } catch (_: Throwable) {}
                    try { serverToClientOut.close() } catch (_: Throwable) {}
                }
            }

        val agent =
            CrowDevAgent(
                endpoint = DevAgentEndpoint.LoopbackTcp(0),
                parentClassLoader = SampleHotReloadTarget::class.java.classLoader!!,
                mainThreadRunner = { it() },
                transport = transport,
                codeLoader = customCodeLoader,
                headless = true,
            )
        agent.start()
        try {
            acceptedQueue.put(handle)

            val out = DataOutputStream(clientToServerOut)
            val inp = DataInputStream(serverToClientIn)

            val classPath = SampleHotReloadTarget::class.java.name.replace('.', '/') + ".class"
            val classBytes =
                SampleHotReloadTarget::class.java.classLoader!!
                    .getResourceAsStream(classPath)!!
                    .use { it.readBytes() }
            val jarBytes =
                ByteArrayOutputStream().use { baos ->
                    ZipOutputStream(baos).use { zos ->
                        zos.putNextEntry(ZipEntry(classPath))
                        zos.write(classBytes)
                        zos.closeEntry()
                    }
                    baos.toByteArray()
                }

            repeat(2) {
                out.writeInt(DevAgentProtocol.CMD_RELOAD_CLASSES)
                out.writeInt(jarBytes.size)
                out.write(jarBytes)
                out.flush()

                val evt = inp.readInt()
                val len = inp.readInt()
                val payload = ByteArray(len)
                inp.readFully(payload)
                assertEquals(DevAgentProtocol.EVT_RELOAD_CLASSES_RESULT, evt)
                val report = JSONObject(payload.decodeToString())
                assertTrue(report.getBoolean("ok"), "Reload failed: $report")
                val keys = report.getJSONArray("reloadedKeys")
                assertEquals(1, keys.length())
                assertEquals("crow.test.SampleHotReloadTarget", keys.getString(0))
            }

            out.writeInt(DevAgentProtocol.CMD_TRACE_CAPTURE)
            out.writeInt(10)
            out.flush()
            val traceEvt = inp.readInt()
            val traceLen = inp.readInt()
            val tracePayload = ByteArray(traceLen)
            inp.readFully(tracePayload)
            assertEquals(DevAgentProtocol.EVT_TRACE_DATA, traceEvt)
            val traceJson = JSONObject(tracePayload.decodeToString())
            assertTrue(traceJson.getBoolean("headless"))

            out.writeInt(DevAgentProtocol.CMD_QUIT)
            out.flush()

            assertEquals(2, customLoaderCalls.get())
            assertEquals(2, seenParents.size)
            assertTrue(seenParents.all { it is HidingParentClassLoader })
        } finally {
            HotRegistry.reset()
            agent.close()
        }
    }
}

/** Fixture class with a compiler-style `@HotComponent` static body for `CMD_RELOAD_CLASSES` tests. */
internal object SampleHotReloadTarget {
    @JvmStatic
    @HotComponent(key = "crow.test.SampleHotReloadTarget")
    fun renderHotBody(args: Array<Any?>, scope: UiScope) {
        // No-op body used to verify HotComponent discovery and HotRegistry.reload.
    }
}
