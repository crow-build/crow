package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tests for Crow K2 FIR correctness warnings (`CR3001`–`CR3005`). */
class CrowLintDiagnosticsTest {

    private val prelude =
        """
        import crow.runtime.*
        import crow.signals.*

        @Ui fun Leaf(text: String) {}
        @Ui fun Button(onClick: () -> Unit, content: @Ui () -> Unit = {}) { content() }
        """
            .trimIndent()

    private fun warningCodes(result: TestCompiler.Result): List<String> =
        Regex("""\[(CR3\d{3})]""").findAll(result.messages).map { it.groupValues[1] }.toList()

    @Test
    fun cr3001WarnsOnReactiveReadInForAndForEachAndAllowsValidLoops() {
        val result =
            TestCompiler.compile(
                "diag-cr3001",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        fun sideEffect(x: String) {}

                        @Ui fun BadLoops(items: Signal<List<String>>) {
                            var count by signal(3)
                            for (item in items.value) {
                                Leaf(item)
                            }
                            for (i in 0 until count) {
                                Leaf("${'$'}i")
                            }
                            items.value.forEach { item ->
                                Leaf(item)
                            }
                            items.value.forEachIndexed { idx, item ->
                                Leaf("${'$'}idx:${'$'}item")
                            }
                            listOf("a", "b").forEach { _ ->
                                sideEffect("${'$'}count")
                            }
                            repeat(count) { i ->
                                Leaf("${'$'}i")
                            }
                            items.value.map { item ->
                                Leaf(item)
                            }
                            items.value.onEach { item ->
                                Leaf(item)
                            }
                        }

                        @Ui fun GoodLoops(items: Signal<List<String>>) {
                            var count by signal(0)
                            val staticItems = listOf("a", "b")
                            // Static list with live @Ui args and reactive if: fine.
                            for (item in staticItems) {
                                Leaf("${'$'}item:${'$'}count")
                                if (count > 0) Leaf(item)
                            }
                            // Derived/live prop transformations: fine.
                            val labels by { items.value.map { it.uppercase() } }
                            Leaf(labels.joinToString())
                            Leaf(items.value.map { it.lowercase() }.joinToString())
                            // Explicit untrack snapshot: fine.
                            for (item in untrack { items.value }) {
                                Leaf(item)
                            }
                            // Inside event handler: fine.
                            Button(onClick = {
                                for (item in items.value) {
                                    sideEffect(item)
                                }
                                items.value.forEach { sideEffect(it) }
                            })
                        }

                        @Suppress("CR3001")
                        @Ui fun SuppressedLoop(items: Signal<List<String>>) {
                            for (item in items.value) {
                                Leaf(item)
                            }
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3001 must be a warning, not an error:\n${result.messages}")
        assertEquals(
            List(8) { "CR3001" },
            warningCodes(result),
            result.messages,
        )
    }

    @Test
    fun cr3002WarnsOnContextLookupsInEventHandlersAndAllowsUiBodyReads() {
        val result =
            TestCompiler.compile(
                "diag-cr3002",
                mapOf(
                    "Prelude.kt" to prelude,
                    "Stubs.kt" to
                        """
                        package crow.router
                        class Router { fun push(path: String) {} }
                        fun router(): Router = Router()
                        """
                            .trimIndent(),
                    "UiStubs.kt" to
                        """
                        package crow.ui
                        class Insets
                        fun windowInsets(): Insets = Insets()
                        fun hapticFeedback(): Any = Unit
                        fun focusController(): Any = Unit
                        fun layoutDirection(): Any = Unit
                        """
                            .trimIndent(),
                    "App.kt" to
                        """
                        import crow.router.router
                        import crow.runtime.*
                        import crow.signals.*
                        import crow.ui.*

                        val LocalTag: Context<String> = contextOf("default")

                        @Ui fun BadHandlers() {
                            Button(onClick = {
                                router().push("/home")
                                windowInsets()
                                processHost()
                                hapticFeedback()
                                focusController()
                                layoutDirection()
                                val tag = LocalTag.current
                                tag.length
                            })
                            val onTap = { router().push("/tap") }
                            Button(onClick = onTap)
                        }

                        @Ui fun GoodHandlers() {
                            val r = router()
                            val insets = windowInsets()
                            val host = processHost()
                            val tag = LocalTag.current
                            val computed by { LocalTag.current.uppercase() }
                            effect({ computed }) { _, _ -> LocalTag.current }
                            Button(onClick = {
                                r.push("/ok")
                                insets.hashCode()
                                host.hashCode()
                                tag.length
                            })
                        }

                        @Suppress("CR3002")
                        @Ui fun SuppressedHandler() {
                            Button(onClick = { router().push("/suppressed") })
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3002 must be a warning, not an error:\n${result.messages}")
        assertEquals(
            List(8) { "CR3002" },
            warningCodes(result),
            result.messages,
        )
    }

    @Test
    fun cr3002ExemptsCoreOwnerRestoringApisAndStillWarnsOnUnownedCallbacks() {
        val result =
            TestCompiler.compile(
                "diag-cr3002-exemptions",
                mapOf(
                    "Prelude.kt" to prelude,
                    "RouterStub.kt" to
                        """
                        package crow.router
                        class Router { fun push(path: String) {} }
                        fun router(): Router = Router()
                        """
                            .trimIndent(),
                    "UiStubs.kt" to
                        """
                        package crow.ui
                        import crow.runtime.Once
                        import crow.runtime.Ui

                        open class Modifier { companion object : Modifier() }
                        class DrawScope
                        class ContentDrawScope
                        class PlatformKeyEvent

                        fun Modifier.drawBehind(onDraw: DrawScope.() -> Unit): Modifier = this
                        fun Modifier.drawWithContent(onDraw: ContentDrawScope.() -> Unit): Modifier = this
                        @Ui fun Canvas(@Once modifier: Modifier, @Once onDraw: DrawScope.() -> Unit) {}
                        fun Modifier.clickable(onClick: () -> Unit): Modifier = this
                        fun Modifier.combinedClickable(
                            onLongClick: (() -> Unit)? = null,
                            onDoubleClick: (() -> Unit)? = null,
                            onClick: () -> Unit,
                        ): Modifier = this
                        fun Modifier.onKeyEvent(onKeyEvent: (PlatformKeyEvent) -> Boolean): Modifier = this
                        fun Modifier.onSizeChanged(onSizeChanged: (Int, Int) -> Unit): Modifier = this
                        fun Modifier.onPlaced(onPlaced: (Int, Int, Int, Int) -> Unit): Modifier = this
                        fun Modifier.onGloballyPositioned(
                            onGloballyPositioned: (Int, Int, Int, Int) -> Unit
                        ): Modifier = this
                        @Ui fun Box(@Once modifier: Modifier = Modifier) {}
                        """
                            .trimIndent(),
                    "App.kt" to
                        """
                        import crow.router.router
                        import crow.runtime.*
                        import crow.signals.*
                        import crow.ui.*

                        val LocalTag: Context<String> = contextOf("default")

                        fun launchFake(block: () -> Unit) { block() }
                        object FakeOther {
                            fun clickable(onClick: () -> Unit) { onClick() }
                        }

                        @Ui fun ExemptedCoreApis() {
                            Box(
                                Modifier
                                    .drawBehind { LocalTag.current }
                                    .drawWithContent { LocalTag.current }
                                    .clickable { router().push(LocalTag.current) }
                                    .combinedClickable(
                                        onLongClick = { LocalTag.current },
                                        onDoubleClick = { router().push("/dbl") },
                                        onClick = { LocalTag.current },
                                    )
                                    .onKeyEvent {
                                        LocalTag.current
                                        true
                                    }
                                    .onSizeChanged { _, _ -> LocalTag.current }
                                    .onPlaced { _, _, _, _ -> LocalTag.current }
                                    .onGloballyPositioned { _, _, _, _ -> LocalTag.current }
                            )
                            Canvas(Modifier) { LocalTag.current }
                            onBack { router().push("/back") }
                            onBack(
                                enabled = { true },
                                preview = {
                                    LocalTag.current
                                    null
                                },
                            ) {
                                LocalTag.current
                            }
                        }

                        @Ui fun StillWarnedUnownedCallbacks() {
                            // 1: arbitrary @Ui callback (Button.onClick) is not guaranteed owner-preserving.
                            Button(onClick = { router().push("/btn") })
                            // 2: unowned coroutine/callback nested inside an exempted core API still warns.
                            Box(Modifier.clickable { launchFake { LocalTag.current } })
                            // 3: onBack(enabled = ...) does not restore owner.
                            onBack(enabled = { LocalTag.current == "yes" }) {}
                            // 4: unrelated function sharing a name outside crow.ui still warns.
                            FakeOther.clickable { LocalTag.current }
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3002 must be a warning, not an error:\n${result.messages}")
        assertEquals(
            List(4) { "CR3002" },
            warningCodes(result),
            result.messages,
        )
    }

    @Test
    fun cr3003WarnsOnSignalWriteInsideDerivationAndAllowsPureDerivations() {
        val result =
            TestCompiler.compile(
                "diag-cr3003",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        class Holder {
                            var a by signal(0)
                            val b = signal(0)
                            val bad1 by {
                                a = 1
                                a
                            }
                            val bad2 = derived {
                                b.value = 2
                                b.value
                            }
                            val bad3 = derived {
                                b.update { it + 1 }
                                b.value
                            }
                            val bad4 by {
                                b.set(5)
                                b.value
                            }
                            val good1 by { a + b.value }
                            val goodCallback by {
                                // Returning a callback that writes when invoked later is not a write during derivation.
                                { a = 10 }
                            }
                            @Suppress("CR3003")
                            val suppressed by {
                                b.value = 99
                                b.value
                            }
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3003 must be a warning, not an error:\n${result.messages}")
        assertEquals(
            listOf("CR3003", "CR3003", "CR3003", "CR3003"),
            warningCodes(result),
            result.messages,
        )
    }

    @Test
    fun cr3004WarnsOnCreateGraphInsideUiAndAllowsApplicationFactory() {
        val result =
            TestCompiler.compile(
                "diag-cr3004",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        import crow.inject.AppGraph
                        import crow.inject.createGraph
                        import crow.runtime.*

                        @AppGraph interface MyGraph

                        fun createAppGraph(): MyGraph = createGraph<MyGraph>()

                        @Ui fun BadScreen() {
                            val g = createGraph<MyGraph>()
                            Leaf("${'$'}g")
                        }

                        @Preview
                        @Ui fun PreviewScreen() {
                            val g = createGraph<MyGraph>()
                            Leaf("${'$'}g")
                        }

                        @Suppress("CR3004")
                        @Ui fun SuppressedScreen() {
                            val g = createGraph<MyGraph>()
                            Leaf("${'$'}g")
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3004 must be a warning, not an error:\n${result.messages}")
        assertEquals(listOf("CR3004"), warningCodes(result), result.messages)
    }

    @Test
    fun cr3005WarnsOnUnownedPostDelayedOrListenerInUiAndAllowsOwnedCleanup() {
        val result =
            TestCompiler.compile(
                "diag-cr3005",
                mapOf(
                    "Prelude.kt" to prelude,
                    "SideEffects.kt" to
                        """
                        class FakeHandler {
                            fun postDelayed(delayMs: Long, block: () -> Unit): () -> Unit = {}
                            fun removeAll() {}
                        }
                        class EventBus {
                            fun addListener(l: () -> Unit) {}
                            fun removeListener(l: () -> Unit) {}
                            fun addOnScrollListener(l: () -> Unit) {}
                            fun subscribe(l: () -> Unit) {}
                        }
                        class UnrelatedResource {
                            fun close() {}
                        }
                        """
                            .trimIndent(),
                    "App.kt" to
                        """
                        import crow.runtime.*
                        import crow.signals.*

                        @Ui fun BadTimersAndListeners(
                            @Once handler: FakeHandler,
                            @Once bus: EventBus,
                        ) {
                            handler.postDelayed(500L) {}
                            bus.addListener {}
                            bus.addOnScrollListener {}
                            bus.subscribe {}
                            Leaf("bad")
                        }

                        @Ui fun BadUnrelatedCleanupAndScope(
                            @Once handler: FakeHandler,
                            @Once bus: EventBus,
                            @Once other: UnrelatedResource,
                        ) {
                            // Unrelated onCleanup and currentCoroutineScope must NOT silence CR3005.
                            val scope = currentCoroutineScope()
                            onCleanup { other.close() }
                            handler.postDelayed(100L) { scope.hashCode() }
                            bus.addListener {}
                            Leaf("still-bad")
                        }

                        @Ui fun GoodOwnedByHandle(@Once handler: FakeHandler) {
                            val cancel = handler.postDelayed(500L) {}
                            onCleanup { cancel() }
                            Leaf("good-handle")
                        }

                        @Ui fun GoodOwnedByReceiver(@Once handler: FakeHandler) {
                            handler.postDelayed(500L) {}
                            onCleanup { handler.removeAll() }
                            Leaf("good-receiver")
                        }

                        @Ui fun GoodOwnedByCallback(@Once bus: EventBus) {
                            val cb = {}
                            bus.addListener(cb)
                            onCleanup { bus.removeListener(cb) }
                            Leaf("good-callback")
                        }

                        fun plainFunction(handler: FakeHandler, bus: EventBus) {
                            handler.postDelayed(500L) {}
                            bus.addListener {}
                        }

                        @Suppress("CR3005")
                        @Ui fun SuppressedTimer(@Once handler: FakeHandler) {
                            handler.postDelayed(500L) {}
                            Leaf("suppressed")
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, "CR3005 must be a warning, not an error:\n${result.messages}")
        assertEquals(
            List(6) { "CR3005" },
            warningCodes(result),
            result.messages,
        )
    }

    @Test
    fun fileLevelSuppressSilencesCr300xAcrossFile() {
        val result =
            TestCompiler.compile(
                "diag-cr300x-file-suppress",
                mapOf(
                    "Prelude.kt" to prelude,
                    "App.kt" to
                        """
                        @file:Suppress("CR3001", "CR3004")

                        import crow.inject.AppGraph
                        import crow.inject.createGraph
                        import crow.runtime.*
                        import crow.signals.*

                        @AppGraph interface FileGraph

                        @Ui fun SuppressedFile(items: Signal<List<String>>) {
                            val g = createGraph<FileGraph>()
                            for (item in items.value) {
                                Leaf("${'$'}item:${'$'}g")
                            }
                        }
                        """
                            .trimIndent(),
                ),
            )
        assertTrue(result.ok, result.messages)
        assertEquals(emptyList(), warningCodes(result), result.messages)
    }
}
