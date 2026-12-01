package crow.compiler

import crow.runtime.HotBody
import crow.runtime.HotComponent
import crow.runtime.HotRegistry
import crow.runtime.UiRegion
import crow.runtime.UiScope
import crow.signals.SignalInspection
import crow.signals.flush
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HotReloadLoweringTest {

    @AfterTest
    fun tearDown() {
        HotRegistry.reset()
    }

    private class RecordingScope(val nodes: ArrayList<String>) : UiScope {
        override fun openRegion(): UiRegion = RecordingRegion(nodes)
    }

    private class RecordingRegion(val nodes: ArrayList<String>) : UiRegion {
        val local = ArrayList<String>()
        override val scope: UiScope =
            object : UiScope {
                override fun openRegion(): UiRegion = RecordingRegion(nodes)
            }

        override fun clear() {
            local.clear()
        }
    }

    private fun discoverHotBodies(cls: Class<*>): Map<String, HotBody> {
        val out = LinkedHashMap<String, HotBody>()
        for (m in cls.declaredMethods) {
            if (!Modifier.isStatic(m.modifiers)) continue
            val ann = m.getAnnotation(HotComponent::class.java) ?: continue
            m.isAccessible = true
            out[ann.key] = HotBody { args, scope ->
                try {
                    m.invoke(null, args, scope)
                } catch (e: InvocationTargetException) {
                    throw e.targetException ?: e
                }
            }
        }
        return out
    }

    @Test
    fun releaseModeEmitsZeroHotRegistryReferences() {
        val res =
            TestCompiler.compile(
                    moduleName = "hot-release-zero-overhead",
                    hotReload = false,
                    sources =
                        mapOf(
                            "App.kt" to
                                """
                                package test.release
                                import crow.runtime.*
                                import crow.signals.*

                                val LocalAccent = contextOf(0xFF0000)

                                @Ui
                                fun Screen() {
                                    var count by signal(0)
                                    val editor = TextState("hi")
                                    val _c by { count + editor.text.length }
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()

        val classFile = File(res.outDir, "test/release/AppKt.class")
        assertTrue(classFile.isFile)
        val raw = classFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(
            raw.contains("HotRegistry"),
            "Release build must emit ZERO HotRegistry references",
        )
        assertFalse(raw.contains("hotBody"), "Release build must emit ZERO \$hotBody shells")
        assertFalse(
            raw.contains("HotComponent"),
            "Release build must emit ZERO @HotComponent annotations",
        )
    }

    @OptIn(SignalInspection::class)
    @Test
    fun endToEndHotReloadHandlesEditsLambdasTypeChangesDefaultsAndCrashRollback() {
        val gen1 =
            TestCompiler.compile(
                    moduleName = "hot-e2e",
                    hotReload = true,
                    sources =
                        mapOf(
                            "App.kt" to
                                """
                                package test.e2e
                                import crow.runtime.*
                                import crow.signals.*

                                val LocalTag = contextOf("default-tag")
                                val output = ArrayList<String>()
                                var bumpAction: (() -> Unit)? = null
                                var editTextAction: (() -> Unit)? = null

                                @Ui
                                fun Counter() {
                                    var count by signal(0)
                                    var subtitle by signal("v1")
                                    val editor = TextState("hello")
                                    bumpAction = { count += 1 }
                                    editTextAction = { editor.commitText("!", 1) }
                                    output += "gen1:${'$'}count:${'$'}subtitle:${'$'}{editor.text}:${'$'}{LocalTag.current}"
                                }

                                @Ui
                                fun Badge(text: String) {
                                    output += "badge-str:${'$'}text"
                                }

                                @Ui
                                fun Badge(count: Int) {
                                    output += "badge-int:${'$'}count"
                                }

                                fun mountAll(scope: UiScope): () -> Unit = root { dispose ->
                                    LocalTag("live-ctx") {
                                        invokeUi({
                                            Counter()
                                            Badge("ok")
                                            Badge(7)
                                        }, scope)
                                    }
                                    dispose
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()

        val cl1 = gen1.classLoader()
        val cls1 = cl1.loadClass("test.e2e.AppKt")
        val scope = RecordingScope(ArrayList())
        @Suppress("UNCHECKED_CAST")
        val dispose =
            cls1.getMethod("mountAll", UiScope::class.java).invoke(null, scope) as () -> Unit
        @Suppress("UNCHECKED_CAST")
        val output1 = cls1.getMethod("getOutput").invoke(null) as ArrayList<String>
        assertEquals(listOf("gen1:0:v1:hello:live-ctx", "badge-str:ok", "badge-int:7"), output1)

        // Mutate counter 3 times and edit TextState, leaving subtitle at its default "v1".
        @Suppress("UNCHECKED_CAST")
        val bump1 = cls1.getMethod("getBumpAction").invoke(null) as () -> Unit
        @Suppress("UNCHECKED_CAST")
        val edit1 = cls1.getMethod("getEditTextAction").invoke(null) as () -> Unit
        bump1()
        bump1()
        bump1()
        edit1()
        flush()

        // Gen 2: text edit + new lambda + added signal + updated default for subtitle ("v1"->"v2")
        // + changed overloaded Badge(String) body!
        val gen2 =
            TestCompiler.compile(
                    moduleName = "hot-e2e",
                    hotReload = true,
                    sources =
                        mapOf(
                            "App.kt" to
                                """
                                package test.e2e
                                import crow.runtime.*
                                import crow.signals.*

                                val LocalTag = contextOf("default-tag")
                                val output = ArrayList<String>()
                                var bumpAction: (() -> Unit)? = null

                                @Ui
                                fun Counter() {
                                    var count by signal(0)
                                    var subtitle by signal("v2")
                                    var extra by signal("added")
                                    val editor = TextState("fresh")
                                    bumpAction = { count += 10 }
                                    output += "gen2:${'$'}count:${'$'}subtitle:${'$'}extra:${'$'}{editor.text}:${'$'}{LocalTag.current}"
                                }

                                @Ui
                                fun Badge(text: String) {
                                    output += "badge-str-v2:${'$'}text"
                                }

                                @Ui
                                fun Badge(count: Int) {
                                    output += "badge-int-v2:${'$'}count"
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()

        val cls2 = gen2.classLoader().loadClass("test.e2e.AppKt")
        val bodies2 = discoverHotBodies(cls2)
        assertEquals(
            3,
            bodies2.size,
            "Must discover Counter and both overloaded Badge @HotComponent bodies",
        )
        val report2 = HotRegistry.reload(bodies2)
        assertTrue(report2.succeeded)
        assertEquals(3, report2.remountedSlots)

        @Suppress("UNCHECKED_CAST")
        val output2 = cls2.getMethod("getOutput").invoke(null) as ArrayList<String>
        assertEquals(
            listOf("gen2:3:v2:added:hello!:live-ctx", "badge-str-v2:ok", "badge-int-v2:7"),
            output2,
        )

        // Mutate using new gen2 lambda (+10 => 13).
        @Suppress("UNCHECKED_CAST")
        val bump2 = cls2.getMethod("getBumpAction").invoke(null) as () -> Unit
        bump2()
        flush()

        // Gen 3: runtime crash during mount -> transactional rollback to gen2 preserving count==13
        // & TextState!
        val gen3 =
            TestCompiler.compile(
                    moduleName = "hot-e2e",
                    hotReload = true,
                    sources =
                        mapOf(
                            "App.kt" to
                                """
                                package test.e2e
                                import crow.runtime.*
                                import crow.signals.*

                                val LocalTag = contextOf("default-tag")
                                val output = ArrayList<String>()

                                @Ui
                                fun Counter() {
                                    var count by signal(0)
                                    error("intentional hot-reload mount crash")
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()
        val cls3 = gen3.classLoader().loadClass("test.e2e.AppKt")
        val report3 = HotRegistry.reload(discoverHotBodies(cls3))
        assertFalse(report3.succeeded)
        assertNotNull(report3.error)
        assertEquals(
            "gen2:13:v2:added:hello!:live-ctx",
            output2.last(),
            "Rollback must remount gen2 with count==13 preserved",
        )

        // Gen 4: deleted signal (`extra` removed) + type change (`subtitle`: String -> Int) + fix
        // crash!
        val gen4 =
            TestCompiler.compile(
                    moduleName = "hot-e2e",
                    hotReload = true,
                    sources =
                        mapOf(
                            "App.kt" to
                                """
                                package test.e2e
                                import crow.runtime.*
                                import crow.signals.*

                                val LocalTag = contextOf("default-tag")
                                val output = ArrayList<String>()

                                @Ui
                                fun Counter() {
                                    var count by signal(0)
                                    var subtitle by signal(999)
                                    val editor = TextState("fresh")
                                    output += "gen4:${'$'}count:${'$'}subtitle:${'$'}{editor.text}"
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()
        val cls4 = gen4.classLoader().loadClass("test.e2e.AppKt")
        val report4 = HotRegistry.reload(discoverHotBodies(cls4))
        assertTrue(report4.succeeded)
        @Suppress("UNCHECKED_CAST")
        val output4 = cls4.getMethod("getOutput").invoke(null) as ArrayList<String>
        assertEquals(listOf("gen4:13:999:hello!"), output4)

        dispose()
        flush()
        assertEquals(0, HotRegistry.activeSlotCount, "Dispose must clean up all live hot slots")
    }

    @Test
    fun injectedUiScreensCompileAndHotReloadCleanlyWithHotReloadEnabled() {
        val gen1 =
            TestCompiler.compile(
                    moduleName = "hot-inject",
                    hotReload = true,
                    sources =
                        mapOf(
                            "Models.kt" to
                                """
                                package test.hotinject
                                import crow.inject.*

                                data class DetailRoute(val id: String)

                                @Inject @Scoped(App::class)
                                class Repo {
                                    val prefix: String = "item"
                                }

                                val log = ArrayList<String>()
                                var inc: (() -> Unit)? = null
                                """
                                    .trimIndent(),
                            "Screen.kt" to
                                """
                                package test.hotinject
                                import crow.inject.*
                                import crow.runtime.*
                                import crow.signals.*

                                @Inject @Ui
                                fun DetailScreen(route: DetailRoute, repo: Repo) {
                                    var clicks by signal(0)
                                    inc = { clicks += 1 }
                                    log += "v1:${'$'}{repo.prefix}:${'$'}{route.id}:${'$'}clicks"
                                }

                                @AppGraph
                                interface AppDi

                                fun runMount(scope: UiScope): () -> Unit {
                                    val g = createGraph<AppDi>()
                                    val disp = root { d ->
                                        LocalCrowGraph(g) {
                                            g.routes.mount(DetailRoute("42"), g, scope)
                                        }
                                        d
                                    }
                                    return {
                                        disp()
                                        g.close()
                                    }
                                }
                                """
                                    .trimIndent(),
                        ),
                )
                .assertOk()

        val cl1 = gen1.classLoader()
        val screenCls1 = cl1.loadClass("test.hotinject.ScreenKt")
        val modelsCls1 = cl1.loadClass("test.hotinject.ModelsKt")
        val scope = RecordingScope(ArrayList())
        @Suppress("UNCHECKED_CAST")
        val dispose =
            screenCls1.getMethod("runMount", UiScope::class.java).invoke(null, scope) as () -> Unit
        @Suppress("UNCHECKED_CAST")
        val log1 = modelsCls1.getMethod("getLog").invoke(null) as ArrayList<String>
        assertEquals(listOf("v1:item:42:0"), log1)

        @Suppress("UNCHECKED_CAST")
        val inc = modelsCls1.getMethod("getInc").invoke(null) as () -> Unit
        inc()
        inc()
        flush()

        // Reload DetailScreen while keeping the live DI graph, injected Repo, route, and clicks ==
        // 2!
        val gen2 =
            TestCompiler.compile(
                    moduleName = "hot-inject",
                    hotReload = true,
                    dependencies = listOf(gen1),
                    sources =
                        mapOf(
                            "Screen.kt" to
                                """
                                package test.hotinject
                                import crow.inject.*
                                import crow.runtime.*
                                import crow.signals.*

                                @Inject @Ui
                                fun DetailScreen(route: DetailRoute, repo: Repo) {
                                    var clicks by signal(0)
                                    log += "v2:${'$'}{repo.prefix}:${'$'}{route.id}:${'$'}clicks"
                                }
                                """
                                    .trimIndent()
                        ),
                )
                .assertOk()

        // Child-first load ScreenKt from gen2 while delegating DetailRoute, Repo, ModelsKt to cl1!
        val screenBytes2 = File(gen2.outDir, "test/hotinject/ScreenKt.class").readBytes()
        val childCl =
            object : ClassLoader(cl1) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    if (name == "test.hotinject.ScreenKt") {
                        val c = defineClass(name, screenBytes2, 0, screenBytes2.size)
                        if (resolve) resolveClass(c)
                        return c
                    }
                    return super.loadClass(name, resolve)
                }
            }
        val cls2 = childCl.loadClass("test.hotinject.ScreenKt")
        val report = HotRegistry.reload(discoverHotBodies(cls2))
        assertTrue(report.succeeded)
        assertEquals(1, report.remountedSlots)
        assertEquals(listOf("v1:item:42:0", "v2:item:42:2"), log1)

        dispose()
        assertEquals(0, HotRegistry.activeSlotCount)
    }
}
