package crow.live

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IncrementalHotReloaderTest {
    private fun newCompiler(): WarmK2Compiler = WarmK2Compiler.fromCurrentProcess()

    @Test
    fun singleFileEditCompilesAgainstCachedClassesAndSkipsCommentOnlyEdits() {
        val dir = Files.createTempDirectory("crow-tier2-inc-").toFile()
        try {
            val helperFile =
                File(dir, "Helper.kt").apply {
                    writeText(
                        """
                        package demo.inc

                        internal fun formatBanner(label: String): String = "[Banner] ${'$'}label"
                        """
                            .trimIndent()
                    )
                }
            val screenFile =
                File(dir, "Screen.kt").apply {
                    writeText(
                        """
                        package demo.inc

                        import crow.runtime.Ui

                        var lastBanner: String = ""

                        @Ui
                        fun HomeScreen() {
                            lastBanner = formatBanner("v1")
                        }
                        """
                            .trimIndent()
                    )
                }

            IncrementalHotReloader(compiler = newCompiler(), moduleName = "inc_demo").use { reloader
                ->
                val warm = reloader.warmUp(listOf(helperFile, screenFile))
                assertTrue(warm is CompileResult.Success, "Warm-up failed: $warm")
                assertTrue(reloader.isInitialized)
                assertTrue("demo.inc.HelperKt" in reloader.cachedClassHashes)
                assertTrue("demo.inc.ScreenKt" in reloader.cachedClassHashes)

                // 1. Comment & whitespace-only edit (even shifting line numbers) -> 0 changed
                // classes (clean no-op skip).
                screenFile.writeText(
                    """
                    // Added header comment shifting all line numbers down!
                    // Another comment line.

                    package demo.inc

                    import crow.runtime.Ui

                    var lastBanner: String = ""

                    @Ui
                    fun HomeScreen() {
                        lastBanner = formatBanner("v1")
                    }
                    """
                        .trimIndent()
                )
                val noOp =
                    reloader.compileIncremental(
                        changedFiles = listOf(screenFile),
                        allSourceFiles = listOf(helperFile, screenFile),
                        fallbackToFullOnError = false,
                    )
                assertTrue(noOp.ok, "Comment-only incremental compile failed: ${noOp.diagnostics}")
                assertTrue(noOp.incremental, "Expected single-file incremental compile")
                assertTrue(noOp.skippedNoOp, "Comment/whitespace edit must be a clean no-op skip")
                assertEquals(emptyList(), noOp.changedClasses)
                assertTrue(noOp.deltaClasses.isEmpty())

                // 2. Real @Ui body edit -> compiles ONLY Screen.kt against cached HelperKt
                // (including internal fn!).
                screenFile.writeText(
                    """
                    package demo.inc

                    import crow.runtime.Ui

                    var lastBanner: String = ""

                    @Ui
                    fun HomeScreen() {
                        lastBanner = formatBanner("v2-reloaded")
                    }
                    """
                        .trimIndent()
                )
                val inc =
                    reloader.compileIncremental(
                        changedFiles = listOf(screenFile),
                        allSourceFiles = listOf(helperFile, screenFile),
                        fallbackToFullOnError = false,
                    )
                assertTrue(inc.ok, "Single-file incremental compile failed: ${inc.diagnostics}")
                assertTrue(inc.incremental, "Must compile single file without full fallback")
                assertFalse(inc.skippedNoOp)
                assertTrue(
                    inc.changedClasses.any { it.startsWith("demo.inc.ScreenKt") },
                    "Expected ScreenKt in changedClasses, got ${inc.changedClasses}",
                )
                assertFalse(
                    inc.deltaClasses.keys.any { it.startsWith("demo.inc.HelperKt") },
                    "Unchanged HelperKt must NOT be in deltaClasses: ${inc.deltaClasses.keys}",
                )
                assertTrue(
                    inc.affectedHotKeys.any { "HomeScreen" in it },
                    "Expected @HotComponent key for HomeScreen, got ${inc.affectedHotKeys}",
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun deltaShipsUnchangedNestedClassesWithTheirChangedOuterClass() {
        // Regression: ART scopes a runtime package to one class loader, and Kotlin nested and
        // lambda classes are package-private. If only the changed outer class ships, it resolves
        // its
        // unchanged nested classes from the app loader and fails with IllegalAccessError.
        val dir = Files.createTempDirectory("crow-tier2-family-").toFile()
        fun screen(label: String) =
            """
            package demo.family

            import crow.runtime.Ui

            var lastBanner: String = ""

            @Ui
            fun HomeScreen() {
                val task = object : Runnable {
                    override fun run() {}
                }
                task.run()
                lastBanner = "$label"
            }
            """
                .trimIndent()
        try {
            val screenFile = File(dir, "Screen.kt").apply { writeText(screen("v1")) }
            IncrementalHotReloader(compiler = newCompiler(), moduleName = "family_demo").use {
                reloader ->
                val warm = reloader.warmUp(listOf(screenFile))
                assertTrue(warm is CompileResult.Success, "Warm-up failed: $warm")
                val nested =
                    reloader.cachedClassHashes.keys.filter {
                        it.startsWith("demo.family.ScreenKt$")
                    }
                assertTrue(
                    nested.isNotEmpty(),
                    "Expected nested classes: ${reloader.cachedClassHashes.keys}",
                )

                screenFile.writeText(screen("v2"))
                val inc =
                    reloader.compileIncremental(
                        changedFiles = listOf(screenFile),
                        allSourceFiles = listOf(screenFile),
                        fallbackToFullOnError = false,
                    )
                assertTrue(inc.ok, "Incremental compile failed: ${inc.diagnostics}")
                assertEquals(listOf("demo.family.ScreenKt"), inc.changedClasses)
                for (name in nested) {
                    assertTrue(
                        name in inc.deltaClasses,
                        "Unchanged $name must ship with ScreenKt: ${inc.deltaClasses.keys}",
                    )
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anEditToPlainCodeShipsTheUiThatUsesItOrAsksForARestart() {
        // A rule edited outside @Ui code: the running screens still link to the installed version,
        // so the delta must carry the UI that calls it (its bodies remount against the new class),
        // and plain code that calls it can't be swapped at all.
        val dir = Files.createTempDirectory("crow-tier2-plain-").toFile()
        fun rules(step: Int) =
            """
            package demo.plain

            object Counter {
                fun next(count: Int): Int = count + $step
            }

            fun twice(count: Int): Int = Counter.next(Counter.next(count))
            """
                .trimIndent()
        try {
            val rulesFile = File(dir, "Counter.kt").apply { writeText(rules(1)) }
            val screenFile =
                File(dir, "Home.kt").apply {
                    writeText(
                        """
                        package demo.plain

                        import crow.runtime.Ui

                        var shown: Int = 0

                        @Ui
                        fun Home() {
                            shown = twice(0)
                        }
                        """
                            .trimIndent()
                    )
                }
            val sources = listOf(rulesFile, screenFile)
            IncrementalHotReloader(compiler = newCompiler(), moduleName = "plain_demo").use {
                reloader ->
                assertTrue(reloader.warmUp(sources) is CompileResult.Success)

                rulesFile.writeText(rules(10))
                val inc = reloader.compileIncremental(listOf(rulesFile), sources, false)
                assertTrue(inc.ok, "Incremental compile failed: ${inc.diagnostics}")
                assertEquals(null, inc.restartReason)
                // The edited object, the same file's helper that calls it, and the screen using it.
                for (name in
                    listOf("demo.plain.Counter", "demo.plain.CounterKt", "demo.plain.HomeKt")) {
                    assertTrue(
                        name in inc.deltaClasses,
                        "$name must ship: ${inc.deltaClasses.keys}",
                    )
                }
                assertTrue(inc.affectedHotKeys.isNotEmpty(), "Home must remount")

                // An installed class outside the session (generated code, say) that calls the rule
                // keeps the old one: the app has to restart.
                val installed = Files.createTempDirectory("crow-tier2-installed-").toFile()
                try {
                    val caller =
                        File(dir, "Caller.kt").apply {
                            writeText(
                                "package demo.plain\n\nclass Caller { fun go() = Counter.next(1) }\n"
                            )
                        }
                    val callerClasses =
                        (newCompiler().compile("caller", listOf(caller, rulesFile))
                                as CompileResult.Success)
                            .classes
                    File(installed, "demo/plain/Caller.class").apply {
                        parentFile.mkdirs()
                        writeBytes(callerClasses.getValue("demo.plain.Caller"))
                    }
                    caller.delete()
                    reloader.indexInstalledReferences(installed)
                    rulesFile.writeText(rules(100))
                    val blocked = reloader.compileIncremental(listOf(rulesFile), sources, false)
                    assertTrue(blocked.ok, "Incremental compile failed: ${blocked.diagnostics}")
                    assertEquals(
                        "Caller uses the edited Counter, and the running app can't swap it",
                        blocked.restartReason,
                    )
                } finally {
                    installed.deleteRecursively()
                }

                // A UI-only edit ships just the UI, as before.
                screenFile.writeText(screenFile.readText().replace("twice(0)", "twice(1)"))
                val ui = reloader.compileIncremental(listOf(screenFile), sources, false)
                assertEquals(null, ui.restartReason)
                assertEquals(
                    setOf("demo.plain.HomeKt"),
                    ui.deltaClasses.keys.map { it.substringBefore('$') }.toSet(),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun anEditCallersHoldACopyOfAsksForARestart() {
        // Kotlin copies a `const val` and an `inline fun` body into each caller, and a reload
        // recompiles only the edited file: a caller elsewhere would keep the old copy.
        val dir = Files.createTempDirectory("crow-tier2-copies-").toFile()
        fun rules(limit: Int, step: Int, private: Int) =
            """
            package demo.copies

            const val LIMIT = $limit
            private const val HIDDEN = $private

            inline fun bump(count: Int, by: Int = $step): Int = count + by

            fun hidden(): Int = HIDDEN
            """
                .trimIndent()
        try {
            val rulesFile = File(dir, "Rules.kt").apply { writeText(rules(10, 1, 0)) }
            val screenFile =
                File(dir, "Home.kt").apply {
                    writeText(
                        """
                        package demo.copies

                        import crow.runtime.Ui

                        var shown: Int = 0

                        @Ui
                        fun Home() {
                            shown = minOf(bump(0), LIMIT) + hidden()
                        }
                        """
                            .trimIndent()
                    )
                }
            val sources = listOf(rulesFile, screenFile)
            IncrementalHotReloader(compiler = newCompiler(), moduleName = "copies_demo").use {
                reloader ->
                assertTrue(reloader.warmUp(sources) is CompileResult.Success)
                fun edit(limit: Int, step: Int, private: Int): String? {
                    rulesFile.writeText(rules(limit, step, private))
                    val inc = reloader.compileIncremental(listOf(rulesFile), sources, false)
                    assertTrue(inc.ok, "Incremental compile failed: ${inc.diagnostics}")
                    return inc.restartReason
                }
                // A private constant is read only by its own file, which was just recompiled.
                assertEquals(null, edit(limit = 10, step = 1, private = 5))
                assertEquals(
                    "the constant RulesKt.LIMIT changed, and code compiled against it keeps the " +
                        "old value",
                    edit(limit = 20, step = 1, private = 5),
                )
                assertEquals(
                    // Only the default changed: the edited method is `bump${'$'}default`.
                    "HomeKt has a copy of the edited inline function RulesKt.bump",
                    edit(limit = 20, step = 2, private = 5),
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aReloadTheDeviceDidntApplyLeavesTheCacheAsItWas() {
        // The cache must never run ahead of the app: if the device rolls a reload back (or the
        // edit needs a restart), the next save of the same file is a change again.
        val dir = Files.createTempDirectory("crow-tier2-undo-").toFile()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val reply = java.util.concurrent.atomic.AtomicReference("")
        val pushes = AtomicInteger(0)
        Thread(
                {
                    runCatching {
                        while (!server.isClosed) {
                            server.accept().use { s ->
                                val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
                                val out =
                                    DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                while (true) {
                                    val len = runCatching { inp.readInt() }.getOrNull() ?: break
                                    if (len == LiveProtocol.CMD_QUIT) break
                                    inp.readFully(ByteArray(len))
                                    pushes.incrementAndGet()
                                    val bytes = reply.get().encodeToByteArray()
                                    out.writeInt(bytes.size)
                                    out.write(bytes)
                                    out.flush()
                                }
                            }
                        }
                    }
                },
                "mock-undo-agent",
            )
            .apply {
                isDaemon = true
                start()
            }
        try {
            val model =
                File(dir, "Model.kt").apply {
                    writeText("package demo\ndata class Item(val name: String)\n")
                }
            fun card(version: Int) =
                "package demo\nimport crow.runtime.Ui\n\n" +
                    "@Ui\nfun Badge(item: Item): String = \"${'$'}{item.name}:v$version\"\n"
            val card = File(dir, "Card.kt").apply { writeText(card(1)) }
            val sources = listOf(model, card)
            val dex: (List<File>, File, Int) -> File = { _, outDir, _ ->
                File(outDir, "classes.dex").apply {
                    writeBytes(
                        ByteArray(160).also { "dex\n035\u0000".encodeToByteArray().copyInto(it) }
                    )
                }
            }
            val compiler = newCompiler()
            IncrementalHotReloader(compiler = compiler, moduleName = "undo_demo").use { reloader ->
                AndroidHotReloadClient(compiler = compiler, port = server.localPort).use { client ->
                    fun reload(vararg changed: File) =
                        reloader.reload(
                            changed.toList(),
                            sources,
                            dexCompiler = dex,
                            pushClient = client,
                        )
                    assertTrue(reloader.warmUp(sources) is CompileResult.Success)

                    reply.set(
                        """{"ok":false,"reloadedKeys":[],"elapsedMs":3,""" +
                            """"error":"ClassCastException: demo.Item","needsRestart":true}"""
                    )
                    card.writeText(card(2))
                    val rolledBack = reload(card)
                    assertFalse(rolledBack.ok)
                    assertEquals(
                        "the reloaded code met a live object of an edited class " +
                            "(ClassCastException: demo.Item)",
                        rolledBack.restartReason,
                    )
                    // Not applied, so not cached: the same save is a change again.
                    val again = reload(card)
                    assertFalse(again.skippedNoOp, "the unapplied edit must be pushed again")
                    assertEquals(2, pushes.get())

                    reply.set("""{"ok":true,"reloadedKeys":["demo.CardKt#Badge"],"elapsedMs":3}""")
                    assertTrue(reload(card).ok)
                    assertTrue(reload(card).skippedNoOp, "an applied edit is cached")

                    // A class whose objects carry state can't be swapped under the running app.
                    model.writeText(
                        "package demo\ndata class Item(val name: String, val n: Int = 0)\n"
                    )
                    val stateful = reload(model)
                    assertFalse(stateful.ok)
                    assertEquals(
                        "Item holds state, and the running app keeps objects of the old version",
                        stateful.restartReason,
                    )
                    assertEquals(3, pushes.get(), "a restart pushes nothing")
                }
            }
        } finally {
            server.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun aClassNamedOnlyInAGenericSignatureIsAReference() {
        // A field typed `List<Box<Item>>` erases to `List` in its descriptor: Box appears only in
        // the generic signature, followed by its own type arguments (`Ldemo/Box<`). Built with ASM,
        // so no Kotlin metadata names it a second way.
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(
            org.objectweb.asm.Opcodes.V1_8,
            org.objectweb.asm.Opcodes.ACC_PUBLIC,
            "demo/Holder",
            null,
            "java/lang/Object",
            null,
        )
        writer
            .visitField(
                org.objectweb.asm.Opcodes.ACC_PUBLIC,
                "boxes",
                "Ljava/util/List;",
                "Ljava/util/List<Ldemo/Box<Ldemo/Item;>;>;",
                null,
            )
            .visitEnd()
        writer.visitEnd()
        val refs = BytecodeDiffer.inspect(writer.toByteArray()).referencedClasses
        assertTrue("demo.Box" in refs && "demo.Item" in refs, refs.toString())
    }

    @Test
    fun keepAliveSocketReusesConnectionAndReconnectsCleanlyOnBrokenPipe() {
        val acceptCount = AtomicInteger(0)
        val receivedFrames = AtomicInteger(0)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val worker =
            Thread(
                    {
                        try {
                            while (!server.isClosed) {
                                val sock =
                                    try {
                                        server.accept()
                                    } catch (_: Throwable) {
                                        break
                                    }
                                val connIdx = acceptCount.incrementAndGet()
                                sock.use { s ->
                                    val inp =
                                        DataInputStream(BufferedInputStream(s.getInputStream()))
                                    val out =
                                        DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                    var handledOnThisConn = 0
                                    while (true) {
                                        val word =
                                            try {
                                                inp.readInt()
                                            } catch (_: Throwable) {
                                                break
                                            }
                                        if (word == LiveProtocol.CMD_QUIT) break
                                        val payload = ByteArray(word)
                                        inp.readFully(payload)
                                        val total = receivedFrames.incrementAndGet()
                                        handledOnThisConn++
                                        val reply =
                                            """{"ok":true,"reloadedKeys":["demo.ScreenKt#Home"],"elapsedMs":3,"seq":$total}"""
                                                .encodeToByteArray()
                                        out.writeInt(reply.size)
                                        out.write(reply)
                                        out.flush()
                                        // After 2 frames on connection #1, close socket to verify
                                        // clean auto-reconnect on frame #3.
                                        if (connIdx == 1 && handledOnThisConn == 2) {
                                            break
                                        }
                                    }
                                }
                            }
                        } catch (_: Throwable) {
                            // Server closed during teardown.
                        }
                    },
                    "mock-keepalive-agent",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        val fakeDex =
            ByteArray(128).apply {
                "dex\n035\u0000".encodeToByteArray().copyInto(this)
            }

        try {
            AndroidHotReloadClient(
                    compiler = newCompiler(),
                    port = server.localPort,
                    keepAlive = true,
                )
                .use { client ->
                    val r1 = client.pushDexBytes(fakeDex)
                    assertTrue(r1.ok, r1.replyJson)
                    assertFalse(r1.reusedConnection, "First push must open a fresh TCP socket")

                    val r2 = client.pushDexBytes(fakeDex)
                    assertTrue(r2.ok, r2.replyJson)
                    assertTrue(
                        r2.reusedConnection,
                        "Second consecutive push must reuse persistent keep-alive TCP socket",
                    )
                    assertEquals(
                        1,
                        acceptCount.get(),
                        "Server must have seen only 1 TCP connection across 2 reloads",
                    )

                    // Give server a brief moment to close connection #1, then push frame #3 ->
                    // auto-reconnect!
                    Thread.sleep(40)
                    val r3 = client.pushDexBytes(fakeDex)
                    assertTrue(r3.ok, r3.replyJson)
                    assertEquals(3, receivedFrames.get())
                    assertEquals(
                        2,
                        acceptCount.get(),
                        "Broken pipe must trigger clean single-retry reconnect",
                    )
                }
        } finally {
            server.close()
            worker.join(2_000)
        }
    }

    @Test
    fun endToEndReloadPipelineRecordsDetailedPhaseTimingsAndSkipsNoOp() {
        val dir = Files.createTempDirectory("crow-tier2-e2e-").toFile()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val receivedDexCount = AtomicInteger(0)
        val worker =
            Thread(
                    {
                        runCatching {
                            while (!server.isClosed) {
                                val sock = server.accept()
                                sock.use { s ->
                                    val inp =
                                        DataInputStream(BufferedInputStream(s.getInputStream()))
                                    val out =
                                        DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                                    while (true) {
                                        val word =
                                            runCatching { inp.readInt() }.getOrNull() ?: break
                                        if (word == LiveProtocol.CMD_QUIT) break
                                        val payload = ByteArray(word)
                                        inp.readFully(payload)
                                        receivedDexCount.incrementAndGet()
                                        val reply =
                                            """{"ok":true,"reloadedKeys":["demo.CardKt#Badge"],"elapsedMs":4}"""
                                                .encodeToByteArray()
                                        out.writeInt(reply.size)
                                        out.write(reply)
                                        out.flush()
                                    }
                                }
                            }
                        }
                    },
                    "mock-e2e-agent",
                )
                .apply {
                    isDaemon = true
                    start()
                }

        try {
            val f1 =
                File(dir, "Model.kt").apply {
                    writeText("package demo\ndata class Item(val name: String)\n")
                }
            val f2 =
                File(dir, "Card.kt").apply {
                    writeText(
                        """
                        package demo
                        import crow.runtime.Ui

                        @Ui
                        fun Badge(item: Item): String = "Badge:${'$'}{item.name}:v1"
                        """
                            .trimIndent()
                    )
                }

            val compiler = newCompiler()
            val dexCalls = AtomicInteger(0)
            val syntheticDexCompiler: (List<File>, File, Int) -> File = { classFiles, outDir, _ ->
                dexCalls.incrementAndGet()
                assertTrue(
                    classFiles.all { !it.name.startsWith("Item") && !it.name.startsWith("Model") }
                )
                File(outDir, "classes.dex").apply {
                    writeBytes(
                        ByteArray(160).also { "dex\n035\u0000".encodeToByteArray().copyInto(it) }
                    )
                }
            }

            IncrementalHotReloader(compiler = compiler, moduleName = "e2e_demo").use { reloader ->
                AndroidHotReloadClient(
                        compiler = compiler,
                        port = server.localPort,
                        keepAlive = true,
                    )
                    .use { client ->
                        assertTrue(reloader.warmUp(listOf(f1, f2)) is CompileResult.Success)

                        // Edit comment only -> zero dexCalls, zero pushes.
                        f2.writeText(
                            """
                            // Comment only!
                            package demo
                            import crow.runtime.Ui

                            @Ui
                            fun Badge(item: Item): String = "Badge:${'$'}{item.name}:v1"
                            """
                                .trimIndent()
                        )
                        val skipOutcome =
                            reloader.reload(
                                changedFiles = listOf(f2),
                                allSourceFiles = listOf(f1, f2),
                                dexCompiler = syntheticDexCompiler,
                                pushClient = client,
                            )
                        assertTrue(skipOutcome.ok)
                        assertTrue(skipOutcome.skippedNoOp)
                        assertEquals(0, skipOutcome.changedClassCount)
                        assertEquals(0, skipOutcome.dexBytes)
                        assertEquals(0, dexCalls.get())
                        assertEquals(0, receivedDexCount.get())

                        // Real @Ui edit -> 1 dexCall, 1 push, phase timings populated.
                        f2.writeText(
                            """
                            package demo
                            import crow.runtime.Ui

                            @Ui
                            fun Badge(item: Item): String = "Badge:${'$'}{item.name}:v2"
                            """
                                .trimIndent()
                        )
                        val reloadOutcome =
                            reloader.reload(
                                changedFiles = listOf(f2),
                                allSourceFiles = listOf(f1, f2),
                                dexCompiler = syntheticDexCompiler,
                                pushClient = client,
                            )
                        assertTrue(reloadOutcome.ok, reloadOutcome.message)
                        assertFalse(reloadOutcome.skippedNoOp)
                        assertTrue(reloadOutcome.incremental)
                        assertTrue(reloadOutcome.changedClassCount >= 1)
                        assertEquals(160, reloadOutcome.dexBytes)
                        assertEquals(4L, reloadOutcome.applyMs)
                        assertEquals(listOf("demo.CardKt#Badge"), reloadOutcome.reloadedKeys)
                        assertEquals(1, dexCalls.get())
                        assertEquals(1, receivedDexCount.get())
                    }
            }
        } finally {
            server.close()
            worker.join(2_000)
            dir.deleteRecursively()
        }
    }
}
