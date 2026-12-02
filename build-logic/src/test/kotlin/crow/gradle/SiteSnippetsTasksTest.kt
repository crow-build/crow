package crow.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.api.GradleException

class SiteSnippetsTasksTest {
    @Test
    fun extractsMarkdownFencesAndModes() {
        val mdx =
            """
            # Demo

            ```kotlin title="Counter.kt"
            import crow.signals.signal // hide
            var count by signal(0)
            ```

            ```kotlin expect-error=CR1001
            val bad = count * 2
            ```

            ```kotlin no-compile
            @Composable fun Old() {}
            ```

            ```bash
            echo "ignored"
            ```
            """.trimIndent()

        val snippets = SiteSnippetExtractor.extractMarkdown(mdx, "docs/demo.mdx")
        assertEquals(3, snippets.size)
        assertEquals(SnippetMode.Compile, snippets[0].mode)
        assertEquals(SnippetMode.ExpectError("CR1001"), snippets[1].mode)
        assertEquals(SnippetMode.NoCompile, snippets[2].mode)
    }

    @Test
    fun stripsHiddenLinesForDisplayWhilePreservingForCompilation() {
        val code =
            """
            import crow.signals.signal // hide
            import crow.ui.Ui // hide

            @Ui
            fun Counter() {
                var count by signal(0)
            }
            """.trimIndent()

        val stripped = SiteSnippetExtractor.stripHiddenLines(code)
        assertFalse(stripped.contains("// hide"))
        assertFalse(stripped.contains("import "))
        assertTrue(stripped.startsWith("@Ui"))

        val compilable =
            SiteSnippetExtractor.toCompilableSource(
                ExtractedSnippet("docs/demo.mdx", 10, "", SnippetMode.Compile, code),
                index = 1,
            )
        assertTrue(compilable.contains("package crow.site.snippet_0001"))
        assertTrue(compilable.contains("import crow.signals.signal // hide"))
    }

    @Test
    fun extractsTaggedKotlinTemplatesFromLandingPageTsx() {
        val tsx =
            """
            const COUNTER = /* kotlin */ `
            import crow.signals.signal // hide
            var count by signal(0)
            `;
            const COMPOSE = /* kotlin no-compile */ `
            @Composable fun Old() {}
            `;
            """.trimIndent()

        val snippets = SiteSnippetExtractor.extractTypeScript(tsx, "site/src/pages/index.tsx")
        assertEquals(2, snippets.size)
        assertEquals(SnippetMode.Compile, snippets[0].mode)
        assertEquals(SnippetMode.NoCompile, snippets[1].mode)
    }

    @Test
    fun aLongTemplateWithEscapesIsExtractedWithoutRecursingPerCharacter() {
        // The regex this replaced recursed once per character of the template and overflowed the
        // stack in CI on a 2 KB snippet; 200 KB is far past any thread's stack.
        val body = "val x = 1\n".repeat(20_000)
        val tsx = "const a = /* kotlin */ `${body}val s = \"\\${'$'}{x} \\`q\\`\"`;\n"
        val snippet = SiteSnippetExtractor.extractTypeScript(tsx, "site/src/pages/big.tsx").single()
        assertEquals(body + "val s = \"${'$'}{x} `q`\"", snippet.rawCode)
        assertFailsWith<GradleException> {
            SiteSnippetExtractor.extractTypeScript("/* kotlin */ `never closed", "x.tsx")
        }
    }

    @Test
    fun rejectsMalformedExpectErrorAndConflictingModes() {
        assertFailsWith<GradleException> {
            SiteSnippetExtractor.parseMode("expect-error=BAD", "docs/x.mdx", 4)
        }
        assertFailsWith<GradleException> {
            SiteSnippetExtractor.parseMode("no-compile expect-error=CR1001", "docs/x.mdx", 4)
        }
    }
}
