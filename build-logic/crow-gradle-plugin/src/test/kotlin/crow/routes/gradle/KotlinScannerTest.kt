package crow.routes.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinScannerTest {
    @Test
    fun readsPackageImportsAndAPageWithItsParameters() {
        val f =
            scanKotlin(
                """
                @file:Suppress("unused")
                package app.users

                import crow.router.Page
                import crow.runtime.Ui
                import app.model.ProfileTab as Tab
                import app.util.*

                @Page
                @Ui
                fun UserScreen(
                    id: Long,
                    tab: Tab = Tab.Posts, // the selected tab
                    filter: String? = null,
                    tags: List<String> = emptyList(),
                ) {
                    Text("user ${'$'}id")
                }
                """
                    .trimIndent()
            )
        assertEquals("app.users", f.packageName)
        assertEquals("app.model.ProfileTab", f.imports["Tab"])
        assertEquals("crow.router.Page", f.imports["Page"])
        assertEquals(listOf("app.util"), f.starImports)
        val fn = f.functions.single()
        assertEquals("UserScreen", fn.name)
        assertEquals(listOf("Page", "Ui"), fn.annotations.map { it.name })
        assertEquals(listOf("id", "tab", "filter", "tags"), fn.params.map { it.name })
        assertEquals(
            listOf("Long", "Tab", "String?", "List<String>"),
            fn.params.map { it.typeText },
        )
        assertEquals("Tab.Posts", fn.params[1].default?.joinToString(""))
        assertNull(fn.params[0].default)
        assertEquals(13, fn.params[1].line, "tab is on line 13")
    }

    @Test
    fun commentsStringsAndTemplatesDontConfuseIt() {
        val f =
            scanKotlin(
                """
                package app

                /* a comment with fun Fake(x: Int) and /* a nested one */ still a comment */
                val greeting = "fun NotAFunction(${'$'}{ listOf(1, 2).map { "x" } })"
                val raw = ${"\"\"\""}
                    @Page fun AlsoNot(y: Int) { ${'$'}{"}"} }
                ${"\"\"\""}
                // @Page fun Commented()
                @Page(path = "/u/{id}") @Ui fun Real(id: Long, onBack: () -> Unit = {}, label: String = "a, b") {}
                private val config = routeConfig<Routes.Real> { deepLink = true }
                """
                    .trimIndent()
            )
        assertEquals(listOf("Real"), f.functions.map { it.name })
        val page = f.functions.single().annotations.first()
        assertEquals("path = \"/u/{id}\"", page.args.single().joinToString(" "))
        assertEquals(listOf("id", "onBack", "label"), f.functions.single().params.map { it.name })
        assertEquals("()->Unit", f.functions.single().params[1].typeText)
        assertEquals(listOf("greeting", "raw", "config"), f.vals.map { it.name })
        assertTrue(f.vals.last().isPrivate)
        assertEquals("routeConfig", f.vals.last().initializer.first().text)
    }

    @Test
    fun multilineSignaturesWithAnnotationsOnParameters() {
        val f =
            scanKotlin(
                """
                package app
                @TabsLayout("feed", "search")
                @Ui
                internal fun MainTabs(
                    @Once
                    tabs: TabsScope,
                ): Unit = Column { SelectedTab(tabs) }

                enum class Sort { New, Top }
                class Holder { fun inner(x: Int) {} }
                fun String.ext(y: Int) {}
                """
                    .trimIndent()
            )
        assertEquals(listOf("MainTabs"), f.functions.map { it.name })
        val tabs = f.functions.single()
        assertEquals(
            listOf("\"feed\"", "\"search\""),
            tabs.annotations.first().args.map { it.single().text },
        )
        assertEquals(listOf("Once"), tabs.params.single().annotations.map { it.name })
    }

    @Test
    fun unterminatedInputIsReportedAtItsLine() {
        val e = assertFailsWith<ScanException> { scanKotlin("package a\n\nval s = \"open") }
        assertEquals(3, e.line)
        assertFailsWith<ScanException> { scanKotlin("package a\n/* never closed") }
    }
}
