package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * App state lives on objects, classes and at top level (`object Tasks { var all by signal(..) }`),
 * so the frozen-read and mount-write checks must recognise it there as they do a local
 * `var x by signal(..)`: in the same file, another file, and another module's class files.
 *
 * Every line that must be reported carries a `// CRxxxx` marker, and every other line must not be.
 */
class MemberSignalDiagnosticsTest {

    private val prelude =
        """
        import crow.runtime.*
        import crow.signals.*

        class Style
        @Ui fun Leaf(text: String) {}
        @Ui fun Styled(@Once style: Style?) {}
        @Ui fun Button(onClick: () -> Unit, content: @Ui () -> Unit = {}) { content() }
        """
            .trimIndent()

    /** One declaration of every shape app state takes, all of them reactive. */
    private val state =
        """
        import crow.signals.*

        var topLevel by signal(listOf("a"))
        val topLevelDerived by { topLevel.size }

        object Tasks {
            var all: List<String> by signal(emptyList())
            var selected by signal(false)
            val count by derived { all.size }
            val open by { all.filter { it.isNotEmpty() } }
            var page by intSignal(0)
        }

        class Model {
            var items by signal(listOf(1))
            companion object { var shared by signal(0) }
        }

        open class Base { var inherited by signal(0) }
        class Child : Base()

        class Store<T>(initial: T) { var current: T by signal(initial) }

        class Holder {
            class Gauge : Read<Int> {
                override val value: Int get() = 0
                override fun peek(): Int = 0
            }
            val gauge by Gauge()
        }
        """
            .trimIndent()

    private val misuses =
        """
        import crow.runtime.*
        import crow.signals.*

        @Ui fun FrozenVals(@Once model: Model, @Once child: Child, @Once store: Store<String>, @Once holder: Holder) {
            val a = Tasks.all // CR1001
            val b = Tasks.count * 2 // CR1001
            val c = Tasks.open.size // CR1001
            val d = Tasks.page + 1 // CR1001
            val e = topLevel // CR1001
            val f = topLevelDerived // CR1001
            val g = model.items.size // CR1001
            val h = Model.shared // CR1001
            val i = child.inherited // CR1001
            val j = store.current // CR1001
            val k = holder.gauge // CR1001
            Leaf("${'$'}a${'$'}b${'$'}c${'$'}d${'$'}e${'$'}f${'$'}g${'$'}h${'$'}i${'$'}j${'$'}k")
        }

        @Ui fun FrozenOnce() {
            Styled(if (Tasks.selected) Style() else null) // CR1005
        }

        @Ui fun MountWrites(@Once model: Model, @Once child: Child, @Once store: Store<String>) {
            Tasks.selected = true // CR1002
            topLevel = emptyList() // CR1002
            model.items = emptyList() // CR1002
            child.inherited = 1 // CR1002
            store.current = "x" // CR1002
            Tasks.page = 2 // CR1002
        }
        """
            .trimIndent()

    /** Apart from [misuses]: the compiler drops warnings from a compilation that has errors. */
    private val warnings =
        """
        import crow.runtime.*
        import crow.signals.*

        @Ui fun FrozenLoops(@Once model: Model, @Once store: Store<List<String>>) {
            for (t in Tasks.all) Leaf(t) // CR3001
            for (t in topLevel) Leaf(t) // CR3001
            for (n in model.items) Leaf("${'$'}n") // CR3001
            for (t in store.current) Leaf(t) // CR3001
            for (i in 0 until Model.shared) Leaf("${'$'}i") // CR3001
            Tasks.open.forEach { Leaf(it) } // CR3001
            repeat(Tasks.count) { Leaf("x") } // CR3001
        }

        @Ui fun WriteWhileDeriving() {
            val size by {
                Tasks.page = 0 // CR3003
                Tasks.all.size
            }
            Leaf("${'$'}size")
        }
        """
            .trimIndent()

    /** `line: code` for every Crow diagnostic reported in [file]. */
    private fun reported(result: TestCompiler.Result, file: String): List<String> =
        Regex("""${Regex.escape(file)}:(\d+):\d+: \w+: \[(CR\d{4})]""")
            .findAll(result.messages)
            .map { "${it.groupValues[1]}: ${it.groupValues[2]}" }
            .sorted()
            .toList()

    private fun marked(code: String): List<String> =
        code
            .lines()
            .mapIndexedNotNull { i, line ->
                Regex("""// (CR\d{4})$""").find(line)?.let { "${i + 1}: ${it.groupValues[1]}" }
            }
            .sorted()

    private fun assertReportsExactlyTheMarkedLines(result: TestCompiler.Result, code: String) =
        assertEquals(marked(code), reported(result, "App.kt"), result.messages)

    @Test
    fun stateDeclaredInTheSameFileIsReactive() {
        for (uses in listOf(misuses, warnings)) {
            // The same imports, so the two sources make one file.
            val app = uses + "\n" + state.lines().drop(1).joinToString("\n")
            val result = TestCompiler.compile("same", mapOf("Prelude.kt" to prelude, "App.kt" to app))
            assertReportsExactlyTheMarkedLines(result, app)
        }
    }

    @Test
    fun stateDeclaredInAnotherFileIsReactive() {
        for (uses in listOf(misuses, warnings)) {
            // Both file orders: a file's checks must not depend on whether its state came first.
            for (stateFile in listOf("AState.kt", "ZState.kt")) {
                val sources = mapOf(stateFile to state, "App.kt" to uses, "Prelude.kt" to prelude)
                val result = TestCompiler.compile("cross-file", sources.toSortedMap())
                assertReportsExactlyTheMarkedLines(result, uses)
            }
        }
    }

    @Test
    fun stateReadBackFromClassFilesIsReactive() {
        // Another module, and also this module's unchanged files in an incremental build: the
        // delegate expression is gone and only its field in the class file says what it is.
        val library =
            TestCompiler.compile("lib", mapOf("Prelude.kt" to prelude, "State.kt" to state))
                .assertOk()
        for (uses in listOf(misuses, warnings)) {
            val result = TestCompiler.compile("app", mapOf("App.kt" to uses), listOf(library))
            assertReportsExactlyTheMarkedLines(result, uses)
        }
    }

    private val otherDelegates =
        """
        import crow.signals.*
        import kotlin.properties.Delegates
        import kotlin.properties.ReadOnlyProperty

        class Settings {
            val name by lazy { "n" }
            val names by lazy { listOf("a") }
            var observed by Delegates.observable(0) { _, _, _ -> }
            val custom by ReadOnlyProperty<Any?, Int> { _, _ -> 1 }
            var plain = listOf(1)
            val signal = signal(0)
        }
        object Tasks {
            var all: List<String> by signal(emptyList())
            var count by signal(0)
        }
        """
            .trimIndent()

    private val deliberate =
        """
        import crow.runtime.*
        import crow.signals.*

        fun save(x: Any?) {}

        @Ui fun OtherDelegates(@Once settings: Settings) {
            val a = settings.name
            val b = settings.custom
            val c = settings.signal
            for (n in settings.names) Leaf(n)
            for (n in settings.plain) Leaf("${'$'}n")
            settings.observed = 1
            settings.plain = emptyList()
            Leaf("${'$'}a${'$'}b${'$'}{c.value}")
        }

        @Ui fun CorrectUses() {
            val once = untrack { Tasks.all }
            for (t in untrack { Tasks.all }) Leaf(t)
            val live by { Tasks.all.size }
            val alsoLive by derived { Tasks.all.map { it.length } }
            val lazily by lazy { Tasks.all.size }
            For(Tasks.all) { Leaf(it) }
            Leaf("${'$'}{Tasks.count}")
            if (Tasks.count > 0) Leaf("some")
            effect({ Tasks.count }) { n, _ -> save(n) }
            val handler = {
                val now = Tasks.all
                for (t in now) save(t)
                for (t in Tasks.all) save(t)
                Tasks.count = now.size
            }
            Button(onClick = handler)
            Button(onClick = {
                val now = Tasks.count
                Tasks.count = now + 1
            })
            Leaf("${'$'}once${'$'}live${'$'}alsoLive${'$'}lazily")
        }

        fun plainFunction() {
            val now = Tasks.all
            for (t in Tasks.all) save(t)
            Tasks.count = now.size
        }
        """
            .trimIndent()

    @Test
    fun otherDelegatesAndDeliberateReadsAreNotReported() {
        val result =
            TestCompiler.compile(
                "negative",
                mapOf("Prelude.kt" to prelude, "State.kt" to otherDelegates, "App.kt" to deliberate),
            )
        assertEquals(emptyList(), reported(result.assertOk(), "App.kt"), result.messages)
    }

    @Test
    fun otherDelegatesAndDeliberateReadsFromClassFilesAreNotReported() {
        val library =
            TestCompiler.compile(
                    "neg-lib",
                    mapOf("Prelude.kt" to prelude, "State.kt" to otherDelegates),
                )
                .assertOk()
        val result = TestCompiler.compile("neg-app", mapOf("App.kt" to deliberate), listOf(library))
        assertEquals(emptyList(), reported(result.assertOk(), "App.kt"), result.messages)
    }

    @Test
    fun aDelegateThatIsItselfAPropertyIsOnlyKnownFromSource() {
        val counter =
            """
            import crow.signals.*

            object Counter {
                private val source = signal(0)
                val count by source
            }
            """
                .trimIndent()
        val app =
            """
            import crow.runtime.*

            @Ui fun Screen() {
                val now = Counter.count // CR1001
                Leaf("${'$'}now")
            }
            """
                .trimIndent()
        val fromSource =
            TestCompiler.compile(
                "alias",
                mapOf("Prelude.kt" to prelude, "Counter.kt" to counter, "App.kt" to app),
            )
        assertReportsExactlyTheMarkedLines(fromSource, app)

        // Kotlin compiles this property without a delegate field, so its class file doesn't tell a
        // signal from any other delegate. Staying quiet is the limit; guessing would be an error on
        // correct code.
        val library =
            TestCompiler.compile(
                    "alias-lib",
                    mapOf("Prelude.kt" to prelude, "Counter.kt" to counter),
                )
                .assertOk()
        val fromClass = TestCompiler.compile("alias-app", mapOf("App.kt" to app), listOf(library))
        assertEquals(emptyList(), reported(fromClass.assertOk(), "App.kt"), fromClass.messages)
    }
}
