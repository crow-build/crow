package crow.codegen.routes

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinScannerTest {
    @Test
    fun readsPackageImportsAndPageFunctionDirectly() {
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
                    tab: Tab = Tab.Posts,
                    filter: String? = null,
                ) {
                    Text("user ${'$'}id")
                }
                """
                    .trimIndent()
            )
        assertEquals("app.users", f.packageName)
        assertEquals("app.model.ProfileTab", f.imports["Tab"])
        assertEquals(listOf("app.util"), f.starImports)
        val fn = f.functions.single()
        assertEquals("UserScreen", fn.name)
        assertEquals(listOf("Page", "Ui"), fn.annotations.map { it.name })
        assertEquals(listOf("Long", "Tab", "String?"), fn.params.map { it.typeText })
        assertNull(fn.params[0].default)
        assertEquals("Tab.Posts", fn.params[1].default?.joinToString(""))
    }

    @Test
    fun skipsCommentsRawStringsAndReportsUnterminatedInput() {
        val f =
            scanKotlin(
                """
                package app
                /* outer /* nested fun Fake() */ still comment */
                val raw = ${"\"\"\""}@Page fun Fake() { ${'$'}{"}"} }${"\"\"\""}
                @Page(path = "/u/{id}") @Ui fun Real(id: Long) {}
                private val cfg = routeConfig<Routes.Real> { deepLink = true }
                """
                    .trimIndent()
            )
        assertEquals(listOf("Real"), f.functions.map { it.name })
        assertTrue(f.vals.last().isPrivate)
        assertEquals("routeConfig", f.vals.last().initializer.first().text)

        val err = assertFailsWith<ScanException> { scanKotlin("package a\n\nval s = \"open") }
        assertEquals(3, err.line)
    }
}
