package crow.compiler

import crow.runtime.HotLiteral
import crow.runtime.HotLiterals
import crow.runtime.HotRegistry
import crow.runtime.UiRegion
import crow.runtime.UiScope
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes

class HotLiteralLoweringTest {
    private class Scope : UiScope {
        override fun openRegion(): UiRegion =
            object : UiRegion {
                override val scope: UiScope = Scope()

                override fun clear() {}
            }
    }

    @AfterTest
    fun tearDown() {
        HotRegistry.reset()
    }

    /** `method -> its @HotLiteralTable entries` in [className]. */
    private fun tables(res: TestCompiler.Result, className: String): Map<String, List<String>> {
        val out = LinkedHashMap<String, List<String>>()
        val bytes = File(res.outDir, "$className.class").readBytes()
        ClassReader(bytes)
            .accept(
                object : ClassVisitor(Opcodes.API_VERSION) {
                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String?,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor =
                        object : MethodVisitor(Opcodes.API_VERSION) {
                            override fun visitAnnotation(
                                desc: String,
                                visible: Boolean,
                            ): AnnotationVisitor? {
                                if (desc != "Lcrow/runtime/HotLiteralTable;") return null
                                assertFalse(visible, "the app has no use for the table")
                                val entries = ArrayList<String>()
                                out[name] = entries
                                return object : AnnotationVisitor(Opcodes.API_VERSION) {
                                    override fun visitArray(name: String?) = this

                                    override fun visit(attr: String?, value: Any?) {
                                        if (attr == null) entries += value as String
                                    }
                                }
                            }
                        }
                },
                0,
            )
        return out
    }

    /** The table as `source text at the offset => kind:value`, which is easier to read. */
    private fun described(source: String, entries: List<String>): List<String> =
        entries.map { entry ->
            val (_, offset, kind, value) = entry.split(':', limit = 4)
            val token = source.substring(offset.toInt()).takeWhile { it !in " ,)\n" }
            "$token => $kind:$value"
        }

    @Test
    fun replacedLiteralsReachEveryPlaceTheComponentReadsThem() {
        val source =
            """
            package test.literals
            import crow.runtime.*
            import crow.signals.*

            val log = ArrayList<String>()
            var click: (() -> Unit)? = null

            class Style(val size: Int, val alpha: Float)

            @Ui
            fun Label(text: String, style: Style, content: @Ui () -> Unit) {
                val shown by { "${'$'}text ${'$'}{style.size} ${'$'}{style.alpha}" }
                log += shown
                content()
            }

            @Ui
            fun Home() {
                var count by signal(0)
                click = { count += 1; log += "clicked ${'$'}count" }
                Label("Hello", Style(-16, 0.5f)) {
                    log += if (count > 9) "many" else "few"
                }
            }

            fun start(scope: UiScope) { root { invokeUi({ Home() }, scope) } }
            """
                .trimIndent()
        val res =
            TestCompiler.compile("literals", mapOf("App.kt" to source), hotReload = true).assertOk()
        val cls = res.classLoader().loadClass("test.literals.AppKt")
        cls.getMethod("start", UiScope::class.java).invoke(null, Scope())
        @Suppress("UNCHECKED_CAST")
        val log = cls.getMethod("getLog").invoke(null) as ArrayList<String>
        @Suppress("UNCHECKED_CAST")
        fun click() = (cls.getMethod("getClick").invoke(null) as () -> Unit)()
        assertEquals(listOf("Hello -16 0.5", "few"), log)

        val table = tables(res, "test/literals/AppKt").getValue("Home\$hotBody")
        assertEquals(
            listOf(
                "0 => i:0",
                "1; => i:1",
                "clicked => s:8:${"clicked ".hashCode()}",
                "\"Hello\" => s:5:${"Hello".hashCode()}",
                "-16 => i:-16",
                "0.5f => f:0.5",
                "9 => i:9",
                "\"many\" => s:4:${"many".hashCode()}",
                "\"few\" => s:3:${"few".hashCode()}",
            ),
            described(source, table),
        )

        click()
        log.clear()
        val report =
            HotRegistry.applyLiterals(
                mapOf(
                    "test.literals.App.Home()" to
                        listOf(
                            HotLiteral(1, 1, 10),
                            HotLiteral(2, "clicked ", "tapped "),
                            HotLiteral(3, "Hello", "Bye"),
                            HotLiteral(4, -16, 24),
                            HotLiteral(5, 0.5f, 1f),
                            HotLiteral(8, "few", "some"),
                        )
                )
            )
        assertTrue(report.succeeded, "${report.error}")
        assertEquals(listOf("Bye 24 1.0", "some"), log)
        click()
        assertEquals("tapped 11", log.last(), "the click added 10 to the count of 1 it kept")
    }

    @Test
    fun onlyLiteralsThatCanSafelyChangeAreReplaceable() {
        val source =
            """
            package test.safe
            import crow.runtime.*

            const val LIMIT = 3

            @Ui
            fun Loop(size: Int = 90) {
                var i = 11
                while (true) {
                    i++
                    if (i > LIMIT) break
                }
                val b: Byte = 12
                val u = 13u
                val none: String? = null
                val exact = when { i == 14 -> 15; else -> 16 }
                fun local(by: Int = 17) = i + by
                val both = i > 18 && b > 1 || exact == 19
                val given = i > 20 && true
                local()
            }

            @Ui
            inline fun Inlined() { val a = 91 }

            fun plain() = 92
            """
                .trimIndent()
        val res =
            TestCompiler.compile("safe", mapOf("App.kt" to source), hotReload = true).assertOk()
        val tables = tables(res, "test/safe/AppKt")
        assertEquals(setOf("Loop\$hotBody"), tables.keys)
        val replaceable = described(source, tables.getValue("Loop\$hotBody"))
        // The compiler already put LIMIT's value in; no literal is written there, so no edit of one
        // can ever match it.
        assertEquals(
            listOf(
                "11 => i:11",
                "LIMIT => i:3",
                "14 => i:14",
                "15; => i:15",
                "16 => i:16",
                "17 => i:17",
                "18 => i:18",
                "1 => i:1",
                "19 => i:19",
                "20 => i:20",
                "true => b:true",
            ),
            replaceable,
        )
    }

    // The compiler validates shader source and uniform names; replacing them would skip that.
    @Test
    fun shaderTextGoesThroughTheCompiler() {
        val shader = "\"half4 main(float2 p) { return half4(1.0); }\""
        val source =
            """
            package test.shader
            import crow.runtime.*
            import crow.ui.ShaderBrush

            @Ui
            fun Glow() {
                val source = $shader
                val brush = ShaderBrush(source + "") { set("speed", 2f) }
                val other = "text"
            }
            """
                .trimIndent()
        val ui =
            """
            package crow.ui
            class Uniforms { fun set(name: String, value: Float) {} }
            class ShaderBrush(val text: String, uniforms: Uniforms.() -> Unit)
            """
                .trimIndent()
        val res =
            TestCompiler.compile(
                    "shader",
                    mapOf("App.kt" to source, "Ui.kt" to ui),
                    hotReload = true,
                )
                .assertOk()
        assertEquals(
            listOf("2f => f:2.0", "\"text\" => s:4:${"text".hashCode()}"),
            described(source, tables(res, "test/shader/AppKt").getValue("Glow\$hotBody")),
        )
    }

    @Test
    fun releaseCodeKeepsItsConstants() {
        val source =
            """
            package test.release
            import crow.runtime.*
            @Ui
            fun Home() { val a = listOf("text", 4) }
            """
                .trimIndent()
        val res = TestCompiler.compile("release", mapOf("App.kt" to source)).assertOk()
        val raw = File(res.outDir, "test/release/AppKt.class").readText(Charsets.ISO_8859_1)
        assertFalse(HotLiterals::class.java.simpleName in raw)
        assertFalse("HotLiteralTable" in raw)
    }
}
