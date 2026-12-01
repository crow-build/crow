package crow.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Live text styles (agent task `live-text-style`): `Text`'s `style` and `color` are props, so a
 * theme switch reaches the text node through bindings, never a remount, and a color change reaches
 * only the draw phase.
 *
 * A miniature of Crow UI's `Text` (which needs Android to run): the same parameter shape and body,
 * and a node that logs which phase each change costs, as `TextNode` does (`setColor` and a
 * color-only `setStyle` invalidate drawing; a new size invalidates layout).
 */
class LiveTextStyleTest {

    private val lib =
        """
        package lib
        import crow.runtime.*
        import crow.signals.*

        class Rec(val log: MutableList<String> = mutableListOf()) : UiScope

        const val Unspecified: Int = 1

        data class Style(val size: Float = 14f, val color: Int = 0)

        class Node(val log: MutableList<String>, val name: String, style: Style) : Bindable<String>, IntBindable {
            var style: Style = style
                private set
            var override = Unspecified
            val color: Int get() = if (override != Unspecified) override else style.color
            override fun apply(slot: Int, value: String) { log += name + ":layout text=" + value }
            override fun applyInt(slot: Int, value: Int) { if (slot == SLOT_COLOR) setColor(value) }
            fun setStyle(value: Style) {
                if (value == style) return
                val before = color
                val sameLayout = value.size == style.size
                style = value
                if (!sameLayout) log += name + ":layout size=" + value.size
                else if (color != before) log += name + ":draw color=" + color
            }
            fun setColor(value: Int) {
                if (value == override) return
                val before = color
                override = value
                if (color != before) log += name + ":draw color=" + color
            }
            companion object { const val SLOT_COLOR = 1 }
        }

        @Ui
        fun Text(@Once name: String, text: String, style: Style = Style(), color: Int = Unspecified) {
            val log = (currentUiScope() as Rec).log
            val liveStyle = liveProp(style)
            val liveColor = liveIntProp(color)
            val node = Node(log, name, untrackOr(Style()) { style })
            node.override = untrackOr(Unspecified) { color }
            log += name + ":mount color=" + node.color
            if (liveStyle != null) renderEffect({ liveStyle.get() }) { s, _ -> node.setStyle(s) }
            if (liveColor != null) bindInt(liveColor, node, Node.SLOT_COLOR)
        }
        """
            .trimIndent()

    @Test
    fun themeSwitchesRecolorOnlyTheTextsThatReadThemAndOnlyInTheDrawPhase() {
        val libResult =
            TestCompiler.compile("live-text-style-lib", mapOf("Lib.kt" to lib)).assertOk()
        val app =
            TestCompiler.compile(
                    "live-text-style-app",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            /** A theme whose tokens are signals, provided through a context. */
                            class Colors(val onSurface: Signal<Int>, val accent: Signal<Int>)
                            val LocalColors = contextOf(Colors(signal(0), signal(0)))

                            @Ui fun Screen(big: Signal<Boolean>) {
                                val colors = LocalColors.current
                                Text("fixed", "a", Style(color = 5))                               // static: no binding
                                Text("override", "b", Style(color = 5), color = colors.onSurface.value)
                                Text("styled", "c", Style(color = colors.accent.value))           // color through the style
                                Text("sized", "d", Style(size = if (big.value) 20f else 14f, color = 5))
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val colors = Colors(signal(0xFFFFFF), signal(0x0000FF))
                                val big = signal(false)
                                root { LocalColors(colors) { invokeUi({ Screen(big) }, rec) } }
                                flush()
                                rec.log += "-- dark"
                                colors.onSurface.value = 0x111111
                                colors.accent.value = 0x00FF00
                                flush()
                                rec.log += "-- big"
                                big.value = true
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(libResult),
                )
                .assertOk()
        assertEquals(
            listOf(
                // Mount: every node starts with its color; the bindings' first runs change nothing.
                "fixed:mount color=5",
                "override:mount color=16777215",
                "styled:mount color=255",
                "sized:mount color=5",
                // A theme switch: only the two texts reading the theme, in the draw phase only.
                "-- dark",
                "override:draw color=1118481",
                "styled:draw color=65280",
                // A size change: a layout change of that text only.
                "-- big",
                "sized:layout size=20.0",
            ),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun colorOverrideSupersedesStyleColorAndRevertsToItWhenUnspecified() {
        val libResult =
            TestCompiler.compile("live-text-style-lib2", mapOf("Lib.kt" to lib)).assertOk()
        val app =
            TestCompiler.compile(
                    "live-text-style-app2",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            @Ui fun Screen(styleColor: Signal<Int>, overrideColor: Signal<Int>) {
                                Text("t", "hi", Style(color = styleColor.value), color = overrideColor.value)
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val styleColor = signal(10)
                                val overrideColor = signal(20)
                                root { invokeUi({ Screen(styleColor, overrideColor) }, rec) }
                                flush()
                                rec.log += "-- style changes while overridden"
                                styleColor.value = 30
                                flush()
                                rec.log += "-- override cleared"
                                overrideColor.value = Unspecified
                                flush()
                                rec.log += "-- style changes again"
                                styleColor.value = 40
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(libResult),
                )
                .assertOk()
        assertEquals(
            listOf(
                "t:mount color=20",
                "-- style changes while overridden",
                "-- override cleared",
                "t:draw color=30",
                "-- style changes again",
                "t:draw color=40",
            ),
            app.call("AppKt", "run"),
        )
    }

    @Test
    fun namedArgumentsOutOfOrderStayLive() {
        // Kotlin evaluates out-of-order named arguments into temporaries first; the plugin must
        // still
        // see the reactive read (found by live-text-style: the color silently stopped updating).
        val libResult =
            TestCompiler.compile("live-text-style-lib3", mapOf("Lib.kt" to lib)).assertOk()
        val app =
            TestCompiler.compile(
                    "live-text-style-app3",
                    mapOf(
                        "App.kt" to
                            """
                            import crow.runtime.*
                            import crow.signals.*
                            import lib.*

                            @Ui fun Screen(theme: Signal<Int>) {
                                Text(color = theme.value, text = "late", name = "reordered")
                            }

                            fun run(): List<String> {
                                val rec = Rec()
                                val theme = signal(7)
                                root { invokeUi({ Screen(theme) }, rec) }
                                flush()
                                theme.value = 9
                                flush()
                                return rec.log
                            }
                            """
                                .trimIndent()
                    ),
                    dependencies = listOf(libResult),
                )
                .assertOk()
        assertEquals(
            listOf("reordered:mount color=7", "reordered:draw color=9"),
            app.call("AppKt", "run"),
        )
    }
}
