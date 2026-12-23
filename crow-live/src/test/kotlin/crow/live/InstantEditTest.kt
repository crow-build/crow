package crow.live

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** [IncrementalHotReloader.reload] with edits that only change literals, against a fake app. */
class InstantEditTest {
    private val dir = Files.createTempDirectory("crow-instant-").toFile()
    private val compiler = WarmK2Compiler.fromCurrentProcess()
    private val app = FakeApp()
    private val client = AndroidHotReloadClient(compiler = compiler, port = app.port)
    private val reloader = IncrementalHotReloader(compiler = compiler, moduleName = "instant")

    /** Component keys in the classes last dexed: what the app reports as reloaded. */
    private var shipped: List<String> = emptyList()
    private var dexed = 0

    private val rules = file("Rules.kt", rulesSource(1))
    private val home = file("Home.kt", homeSource("Hello", 16))
    private val card = file("Card.kt", cardSource(8))
    private val sources = listOf(rules, home, card)

    /** Answers every frame, remembering the literals it was sent. */
    private inner class FakeApp : AutoCloseable {
        private val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val literals = CopyOnWriteArrayList<Map<String, String>>()
        @Volatile var refuseLiterals = false

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) runCatching { server.accept().use(::serve) }
            }
        }

        private fun serve(socket: Socket) {
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            while (true) {
                val word = input.readInt()
                val keys =
                    if (word == LiveProtocol.CMD_APPLY_LITERALS) {
                        val payload = ByteArray(input.readInt()).also(input::readFully)
                        val sent = read(payload)
                        if (refuseLiterals) {
                            reply(output, """{"ok":false,"error":"other code"}""")
                            continue
                        }
                        literals += sent
                        sent.keys.toList()
                    } else {
                        input.readFully(ByteArray(word))
                        shipped
                    }
                val list = keys.joinToString(",") { "\"$it\"" }
                reply(output, """{"ok":true,"reloadedKeys":[$list],"elapsedMs":2}""")
            }
        }

        private fun reply(output: DataOutputStream, json: String) {
            output.writeInt(json.length)
            output.write(json.encodeToByteArray())
            output.flush()
        }

        /** `key -> "ordinal:compiled>new ..."`; only the Int and String literals used here. */
        private fun read(payload: ByteArray): Map<String, String> {
            val input = DataInputStream(payload.inputStream())
            fun text() = ByteArray(input.readInt()).also(input::readFully).decodeToString()
            return (1..input.readInt()).associate {
                text() to
                    (1..input.readInt()).joinToString(" ") {
                        val ordinal = input.readInt()
                        val int = input.readByte().toInt().toChar() == 'i'
                        fun value(): Any = if (int) input.readInt() else text()
                        "$ordinal:${value()}>${value()}"
                    }
            }
        }

        override fun close() = server.close()
    }

    @AfterTest
    fun tearDown() {
        client.close()
        reloader.close()
        app.close()
        dir.deleteRecursively()
    }

    private fun file(name: String, text: String) = File(dir, name).apply { writeText(text) }

    private fun rulesSource(step: Int) =
        "package demo\n\nobject Rules {\n    fun next(n: Int): Int = n + $step\n}\n"

    private fun homeSource(title: String, size: Int, extra: String = "") =
        """
        package demo

        import crow.runtime.Ui

        @Ui
        fun Home() {
            val title = "$title"
            val size = $size
            $extra
        }
        """
            .trimIndent()

    private fun cardSource(gap: Int) =
        """
        package demo

        import crow.runtime.Ui

        @Ui
        fun Card() {
            val gap = Rules.next($gap)
        }
        """
            .trimIndent()

    private fun reload(vararg changed: File): HotReloadOutcome {
        dexed = 0
        return reloader.reload(
            changedFiles = changed.toList(),
            allSourceFiles = sources,
            dexCompiler = { classFiles, outDir, _ ->
                dexed++
                shipped = classFiles.flatMap { BytecodeDiffer.extractHotComponentKeys(it.readBytes()) }
                File(outDir, "classes.dex").apply { writeBytes(ByteArray(160)) }
            },
            pushClient = client,
        )
    }

    private fun warmUp() = assertTrue(reloader.warmUp(sources) is CompileResult.Success)

    @Test
    fun aLiteralEditIsSentAsAValueWithoutACompile() {
        warmUp()
        home.writeText(homeSource("Hello", 24))
        val first = reload(home)
        assertTrue(first.ok, first.message)
        assertEquals(1, first.literalEdits)
        assertEquals(0L, first.compileMs)
        assertEquals(0, dexed)
        assertEquals(listOf("demo.Home.Home()"), first.reloadedKeys)
        assertEquals(2L, first.applyMs)

        // The next one still counts from the compiled values, and holds every replacement.
        home.writeText(homeSource("Bye", 24))
        assertEquals(1, reload(home).literalEdits)
        // Back to the compiled text: nothing is replaced any more.
        home.writeText(homeSource("Hello", 16))
        assertEquals(2, reload(home).literalEdits)
        assertEquals(
            listOf(
                mapOf("demo.Home.Home()" to "1:16>24"),
                mapOf("demo.Home.Home()" to "0:Hello>Bye 1:16>24"),
                mapOf("demo.Home.Home()" to ""),
            ),
            app.literals.toList(),
        )
        assertEquals(0, dexed)
    }

    // The app may have been relaunched since, and lost the first one.
    @Test
    fun anEditSendsTheFilesOtherReplacedLiteralsAgain() {
        fun two(a: Int, b: Int) =
            "package demo\n\nimport crow.runtime.Ui\n\n@Ui\nfun First() { val a = $a }\n\n" +
                "@Ui\nfun Second() { val b = $b }\n"
        home.writeText(two(1, 2))
        warmUp()
        home.writeText(two(10, 2))
        reload(home)
        home.writeText(two(10, 20))
        assertEquals(1, reload(home).literalEdits)
        assertEquals(
            mapOf("demo.Home.First()" to "0:1>10", "demo.Home.Second()" to "0:2>20"),
            app.literals.last(),
        )
    }

    @Test
    fun aCommentEditNeedsNoCompileOrPush() {
        warmUp()
        home.writeText("// Moved down\n" + homeSource("Hello", 16))
        val res = reload(home)
        assertTrue(res.ok && res.skippedNoOp)
        assertEquals(0L, res.compileMs)
        assertEquals(0, app.literals.size)
        // The classes keep the offsets they were compiled with.
        home.writeText("// Moved down\n" + homeSource("Hello", 17))
        assertEquals(1, reload(home).literalEdits)
        assertEquals(mapOf("demo.Home.Home()" to "1:16>17"), app.literals.single())
    }

    @Test
    fun aCodeEditAfterALiteralEditIsCompiledWithTheNewestLiterals() {
        warmUp()
        home.writeText(homeSource("Hello", 24))
        reload(home)
        app.literals.clear()

        home.writeText(homeSource("Hello", 24, extra = "val more = size + 1"))
        val compiled = reload(home)
        assertTrue(compiled.ok, compiled.message)
        assertEquals(0, compiled.literalEdits)
        assertEquals(1, dexed)
        assertEquals(0, app.literals.size, "the new code dropped the old replacement itself")

        home.writeText(homeSource("Hello", 32, extra = "val more = size + 1"))
        assertEquals(1, reload(home).literalEdits)
        assertEquals(mapOf("demo.Home.Home()" to "1:24>32"), app.literals.single())
    }

    @Test
    fun aRevertedLiteralIsPutBackEvenIfTheClassesComeOutTheSame() {
        warmUp()
        home.writeText(homeSource("Hello", 24))
        reload(home)
        app.literals.clear()
        // Not a literal edit, but it compiles to what the app already has.
        home.writeText(homeSource("Hello", 16).replace("val size = 16", "val size: Int = 16"))
        val res = reload(home)
        assertTrue(res.ok, res.message)
        assertFalse(res.skippedNoOp)
        assertEquals(0, dexed)
        assertEquals(mapOf("demo.Home.Home()" to ""), app.literals.single())
    }

    @Test
    fun codeShippedAgainForAnotherFilesEditKeepsItsReplacedLiterals() {
        warmUp()
        card.writeText(cardSource(9))
        assertEquals(1, reload(card).literalEdits)
        app.literals.clear()

        rules.writeText(rulesSource(2))
        val res = reload(rules)
        assertTrue(res.ok, res.message)
        assertEquals(1, dexed)
        assertTrue("demo.Card.Card()" in shipped, "Card uses the edited Rules: $shipped")
        assertEquals(mapOf("demo.Card.Card()" to "0:8>9"), app.literals.single())
    }

    @Test
    fun anAppThatRefusesTheValuesGetsTheCompiledCode() {
        warmUp()
        app.refuseLiterals = true
        home.writeText(homeSource("Hello", 24))
        val res = reload(home)
        assertTrue(res.ok, res.message)
        assertEquals(0, res.literalEdits)
        assertEquals(1, dexed)
    }

    @Test
    fun aSessionSeededFromABuildTakesLiteralEditsUnlessTheSourceMovedOn() {
        warmUp()
        fun seeded(edit: () -> Unit): IncrementalHotReloader {
            val session = IncrementalHotReloader(compiler = compiler, moduleName = "instant")
            session.seedFromClassesDir(reloader.classesDirectory)
            edit()
            session.recordCompiledSources(sources)
            return session
        }
        fun reloadIn(session: IncrementalHotReloader) =
            session.reload(
                changedFiles = listOf(home),
                allSourceFiles = sources,
                dexCompiler = { _, outDir, _ ->
                    File(outDir, "classes.dex").apply { writeBytes(ByteArray(160)) }
                },
                pushClient = client,
            )
        seeded {}
            .use { session ->
                home.writeText(homeSource("Hello", 24))
                assertEquals(1, reloadIn(session).literalEdits)
            }
        seeded { home.writeText(homeSource("Hello", 24)) }
            .use { session ->
                val res = reloadIn(session)
                assertTrue(res.ok, res.message)
                assertEquals(0, res.literalEdits, "it was edited after the build")
                assertNotNull(res.changedClassCount.takeIf { it > 0 })
            }
    }
}
