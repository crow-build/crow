package crow.live.android

import android.view.View.MeasureSpec
import androidx.test.core.app.ApplicationProvider
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.REDACTED_TEXT
import crow.agent.bridge.installAgentBridge
import crow.motion.Motion
import crow.runtime.TextState
import crow.signals.Reactivity
import crow.signals.Scheduler
import crow.signals.flush
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.Modifier
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextField
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.node.CrowView
import crow.ui.semantics
import crow.ui.setContent
import crow.ui.size
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrowDevAgentSemanticTest {

    private var savedScheduler: Scheduler? = null

    @BeforeTest
    fun setUp() {
        savedScheduler = Reactivity.scheduler
        Reactivity.scheduler = Scheduler.Manual
        Motion.clock = null
    }

    @AfterTest
    fun tearDown() {
        savedScheduler?.let { Reactivity.scheduler = it }
    }

    private fun mountView(content: @crow.runtime.Ui () -> Unit): Pair<CrowView, crow.signals.Owner> {
        val view = CrowView(ApplicationProvider.getApplicationContext())
        val owner = view.setContent { content() }
        flush()
        view.measure(
            MeasureSpec.makeMeasureSpec(400, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(800, MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 400, 800)
        return view to owner
    }

    private fun pumpUntil(
        queue: LinkedBlockingQueue<Runnable>,
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            val task = queue.poll(10L, TimeUnit.MILLISECONDS)
            task?.run()
            flush()
        }
        return condition()
    }

    @Test
    fun semanticSnapshotQueryAndPrivateBridgeTombstonesWorkOverWire() {
        var showTemp by signal(true)
        var muted by signal(false)
        val secretState = TextState("super-secret-token")

        val (view, owner) =
            mountView {
                Column(Modifier.fillMaxSize()) {
                    SwitchBase(
                        checked = muted,
                        onCheckedChange = { muted = it },
                        modifier = Modifier.size(48.dp, 32.dp).semantics { contentDescription = "Mute" },
                    ) {}
                    if (showTemp) {
                        ButtonBase(onClick = {}) { Text("Temp") }
                    }
                    TextField(
                        state = secretState,
                        keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                        modifier =
                            Modifier.fillMaxWidth().height(40.dp).semantics {
                                label = "API Key"
                                agentSecret()
                            },
                    )
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.semantics { agentConfirm("Wipes disk") },
                    ) {
                        Text("Wipe")
                    }
                }
            }

        val mainQueue = LinkedBlockingQueue<Runnable>()
        val agent =
            CrowDevAgent(
                    endpoint = DevAgentEndpoint.LoopbackTcp(0),
                    rootProvider = { view.root },
                    hostProvider = { view },
                    mainThreadRunner = { mainQueue.add(it) },
                )
                .start()

        try {
            val done = CountDownLatch(1)
            val snapRef = AtomicReference<String>()
            val queryRef = AtomicReference<String>()
            val actRef = AtomicReference<String>()
            val confirmRef = AtomicReference<String>()
            val errRef = AtomicReference<Throwable>()

            Thread {
                try {
                    Socket("127.0.0.1", agent.boundPort).use { sock ->
                        sock.soTimeout = 10_000
                        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                        val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))

                        // 1. CMD_SEMANTIC_SNAPSHOT
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_SNAPSHOT)
                        out.writeInt(2)
                        out.write("{}".encodeToByteArray())
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_SNAPSHOT, inp.readInt())
                        snapRef.set(ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString())

                        // 2. CMD_SEMANTIC_QUERY
                        val qBytes = """{"kind":"switch"}""".encodeToByteArray()
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_QUERY)
                        out.writeInt(qBytes.size)
                        out.write(qBytes)
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_QUERY, inp.readInt())
                        queryRef.set(ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString())

                        // 3. CMD_SEMANTIC_ACT on unmarked switch succeeds
                        val aBytes =
                            """{"steps":[{"action":"setChecked","target":"Mute","checked":true}]}"""
                                .encodeToByteArray()
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                        out.writeInt(aBytes.size)
                        out.write(aBytes)
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT, inp.readInt())
                        actRef.set(ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString())

                        // 4. CMD_SEMANTIC_ACT on agentConfirm button fails closed on private bridge
                        val cBytes =
                            """{"steps":[{"action":"press","target":"Wipe"}]}""".encodeToByteArray()
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                        out.writeInt(cBytes.size)
                        out.write(cBytes)
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT, inp.readInt())
                        confirmRef.set(
                            ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString()
                        )

                        out.writeInt(DevAgentProtocol.CMD_QUIT)
                        out.flush()
                    }
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    done.countDown()
                }
            }.start()

            assertTrue(pumpUntil(mainQueue) { done.count == 0L }, "Client thread timed out")
            errRef.get()?.let { throw it }

            val snapJson = assertNotNull(snapRef.get())
            assertTrue("\"ok\":true" in snapJson, snapJson)
            assertTrue("\"source\":\"screen\"" in snapJson, snapJson)
            assertFalse("super-secret-token" in snapJson, "Secret leaked in semantic snapshot")
            assertTrue(REDACTED_TEXT in snapJson, snapJson)

            val queryJson = assertNotNull(queryRef.get())
            assertTrue("\"Mute\"" in queryJson && "\"Wipe\"" !in queryJson, queryJson)

            val actJson = assertNotNull(actRef.get())
            assertTrue("\"ok\":true" in actJson, actJson)
            assertTrue(muted, "Mute switch should have flipped to true")

            val confirmJson = assertNotNull(confirmRef.get())
            assertTrue("\"ok\":false" in confirmJson && "Needs a person" in confirmJson, confirmJson)
        } finally {
            agent.close()
            owner.dispose()
        }
    }

    @Test
    fun semanticActDoesNotBlockMainThreadAndCancelsPromptlyWhenClientClosesSocket() {
        var gate: CompletableDeferred<Boolean>? = null
        val cancelled = AtomicBoolean(false)
        var resetClicks = 0

        val (view, owner) =
            mountView {
                installAgentBridge(
                    AgentPolicy(
                        timeoutMillis = 30_000L,
                        allow = { req ->
                            if (req.confirm != null) {
                                val d = CompletableDeferred<Boolean>()
                                gate = d
                                try {
                                    d.await()
                                } catch (ce: CancellationException) {
                                    cancelled.set(true)
                                    throw ce
                                }
                            } else {
                                true
                            }
                        },
                    )
                )
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(
                        onClick = { resetClicks++ },
                        modifier = Modifier.semantics { agentConfirm("Resets state") },
                    ) {
                        Text("Reset")
                    }
                }
            }

        val mainQueue = LinkedBlockingQueue<Runnable>()
        val agent =
            CrowDevAgent(
                    endpoint = DevAgentEndpoint.LoopbackTcp(0),
                    rootProvider = { view.root },
                    hostProvider = { view },
                    mainThreadRunner = { mainQueue.add(it) },
                )
                .start()

        try {
            // Part A: Approve while main thread stays completely unblocked!
            val replyRef = AtomicReference<String>()
            val errRef = AtomicReference<Throwable>()
            val partADone = CountDownLatch(1)

            Thread {
                try {
                    Socket("127.0.0.1", agent.boundPort).use { sock ->
                        sock.soTimeout = 10_000
                        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                        val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                        val req =
                            """{"steps":[{"action":"press","target":"Reset"}]}""".encodeToByteArray()
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                        out.writeInt(req.size)
                        out.write(req)
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT, inp.readInt())
                        replyRef.set(ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString())
                        out.writeInt(DevAgentProtocol.CMD_QUIT)
                        out.flush()
                    }
                } catch (t: Throwable) {
                    errRef.set(t)
                } finally {
                    partADone.countDown()
                }
            }.start()

            // Main thread pumps until allow suspends — proving main thread is NOT blocked!
            assertTrue(pumpUntil(mainQueue) { gate != null }, "Expected allow() to suspend")
            assertEquals(0, resetClicks)
            val approvedGate = assertNotNull(gate)
            approvedGate.complete(true)

            assertTrue(pumpUntil(mainQueue) { partADone.count == 0L }, "Expected act reply after approval")
            errRef.get()?.let { throw it }
            assertTrue("\"ok\":true" in assertNotNull(replyRef.get()), replyRef.get())
            assertEquals(1, resetClicks)

            // Part B: Closing the client socket while suspended cancels allow()!
            gate = null
            cancelled.set(false)
            val clientSockRef = AtomicReference<Socket>()
            val sent = CountDownLatch(1)

            Thread {
                val sock = Socket("127.0.0.1", agent.boundPort)
                clientSockRef.set(sock)
                val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                val req = """{"steps":[{"action":"press","target":"Reset"}]}""".encodeToByteArray()
                out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                out.writeInt(req.size)
                out.write(req)
                out.flush()
                sent.countDown()
            }.start()

            assertTrue(sent.await(5, TimeUnit.SECONDS))
            assertTrue(pumpUntil(mainQueue) { gate != null }, "Expected second allow() to suspend")

            // Disconnect client socket abruptly
            clientSockRef.get()?.close()

            assertTrue(
                pumpUntil(mainQueue, timeoutMs = 4_000L) { cancelled.get() },
                "Closing the client socket must cancel the suspended semantic act coroutine",
            )
            assertEquals(1, resetClicks, "Cancelled act must not run Reset")
        } finally {
            agent.close()
            owner.dispose()
        }
    }

    @Test
    fun semanticActHonorsBridgePolicyTimeout() {
        val (view, owner) =
            mountView {
                installAgentBridge(
                    AgentPolicy(
                        timeoutMillis = 1_000L,
                        allow = { req ->
                            if (req.confirm != null) {
                                CompletableDeferred<Boolean>().await()
                            } else {
                                true
                            }
                        },
                    )
                )
                Column(Modifier.fillMaxSize()) {
                    ButtonBase(
                        onClick = {},
                        modifier = Modifier.semantics { agentConfirm("Hangs forever") },
                    ) {
                        Text("Hang")
                    }
                }
            }

        val mainQueue = LinkedBlockingQueue<Runnable>()
        val agent =
            CrowDevAgent(
                    endpoint = DevAgentEndpoint.LoopbackTcp(0),
                    rootProvider = { view.root },
                    hostProvider = { view },
                    mainThreadRunner = { mainQueue.add(it) },
                )
                .start()

        try {
            val replyRef = AtomicReference<String>()
            val done = CountDownLatch(1)
            Thread {
                try {
                    Socket("127.0.0.1", agent.boundPort).use { sock ->
                        sock.soTimeout = 10_000
                        val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                        val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                        val req =
                            """{"steps":[{"action":"press","target":"Hang"}]}""".encodeToByteArray()
                        out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                        out.writeInt(req.size)
                        out.write(req)
                        out.flush()
                        assertEquals(DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT, inp.readInt())
                        replyRef.set(ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString())
                        out.writeInt(DevAgentProtocol.CMD_QUIT)
                        out.flush()
                    }
                } finally {
                    done.countDown()
                }
            }.start()

            assertTrue(
                pumpUntil(mainQueue, timeoutMs = 5_000L) { done.count == 0L },
                "Bridge 1s timeout should finish well before 5s",
            )
            val reply = assertNotNull(replyRef.get())
            assertTrue("\"ok\":false" in reply && "Timed out" in reply, reply)
        } finally {
            agent.close()
            owner.dispose()
        }
    }

    /**
     * A wait that never matches answers with the bridge's own actionable timeout message, not the
     * socket thread's generic backstop (which used to race it with the same budget and win).
     */
    @Test
    fun semanticWaitTimeoutKeepsTheBridgesActionableMessage() {
        val (view, owner) =
            mountView {
                installAgentBridge(AgentPolicy(timeoutMillis = 1_000L))
                Column(Modifier.fillMaxSize()) { Text("Count: 0") }
            }
        val mainQueue = LinkedBlockingQueue<Runnable>()
        val agent =
            CrowDevAgent(
                    endpoint = DevAgentEndpoint.LoopbackTcp(0),
                    rootProvider = { view.root },
                    hostProvider = { view },
                    mainThreadRunner = { mainQueue.add(it) },
                )
                .start()
        try {
            val replyRef = AtomicReference<String>()
            val done = CountDownLatch(1)
            Thread {
                    try {
                        Socket("127.0.0.1", agent.boundPort).use { sock ->
                            sock.soTimeout = 10_000
                            val out = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
                            val inp = DataInputStream(BufferedInputStream(sock.getInputStream()))
                            val req =
                                """{"steps":[{"action":"waitFor","text":"Count: 5"}]}"""
                                    .encodeToByteArray()
                            out.writeInt(DevAgentProtocol.CMD_SEMANTIC_ACT)
                            out.writeInt(req.size)
                            out.write(req)
                            out.flush()
                            assertEquals(DevAgentProtocol.EVT_SEMANTIC_ACT_RESULT, inp.readInt())
                            replyRef.set(
                                ByteArray(inp.readInt()).also { inp.readFully(it) }.decodeToString()
                            )
                            out.writeInt(DevAgentProtocol.CMD_QUIT)
                            out.flush()
                        }
                    } finally {
                        done.countDown()
                    }
                }
                .start()
            // The device bridge's deadline runs on the main looper's clock: advance it per pump.
            val looper = org.robolectric.shadows.ShadowLooper.shadowMainLooper()
            assertTrue(
                pumpUntil(mainQueue, timeoutMs = 5_000L) {
                    looper.idleFor(java.time.Duration.ofMillis(16))
                    done.count == 0L
                }
            )
            val reply = assertNotNull(replyRef.get())
            assertTrue("to appear" in reply && "Count: 5" in reply, reply)
        } finally {
            agent.close()
            owner.dispose()
        }
    }
}
