package crow.markdown

import crow.markdown.parser.MarkdownParser
import crow.runtime.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommonMarkConformanceTest {
    @Test
    fun thematicBreaksAndSetextDisambiguation() {
        val doc = MarkdownParser.parse("***\n\n---\n\n___\n\n - - - \n")
        assertEquals(4, doc.blocks.size)
        for (block in doc.blocks) {
            assertEquals(MarkdownBlock.ThematicBreak, block)
        }

        // Underline directly after paragraph text is a Setext H2, NOT a thematic break.
        val setext = MarkdownParser.parse("Heading\n---")
        assertEquals(1, setext.blocks.size)
        val h2 = assertIs<MarkdownBlock.Heading>(setext.blocks[0])
        assertEquals(2, h2.level)
        assertEquals("Heading", h2.inlines.toPlainText())

        val setext1 = MarkdownParser.parse("Title\n===")
        val h1 = assertIs<MarkdownBlock.Heading>(setext1.blocks[0])
        assertEquals(1, h1.level)
        assertEquals("Title", h1.inlines.toPlainText())
    }

    @Test
    fun atxHeadingsLevelsAndClosingHashes() {
        val md =
            """
            # One
            ## Two ##
            ### Three ###   
            #### Four #notclosing
            ##### Five
            ###### Six
            ####### SevenIsParagraph
            \# Escaped
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        assertEquals(7, doc.blocks.size)
        for (lvl in 1..6) {
            val h = assertIs<MarkdownBlock.Heading>(doc.blocks[lvl - 1])
            assertEquals(lvl, h.level)
        }
        assertEquals("Two", (doc.blocks[1] as MarkdownBlock.Heading).inlines.toPlainText())
        assertEquals("Three", (doc.blocks[2] as MarkdownBlock.Heading).inlines.toPlainText())
        assertEquals("Four #notclosing", (doc.blocks[3] as MarkdownBlock.Heading).inlines.toPlainText())
        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[6])
        assertEquals("####### SevenIsParagraph # Escaped", para.inlines.toPlainText())
    }

    @Test
    fun indentedAndFencedCodeBlocks() {
        val indented = MarkdownParser.parse("    val a = 1\n\n    val b = 2\n\nParagraph")
        assertEquals(2, indented.blocks.size)
        val c1 = assertIs<MarkdownBlock.CodeBlock>(indented.blocks[0])
        assertFalse(c1.isFenced)
        assertEquals("val a = 1\n\nval b = 2", c1.code)

        val fenced =
            MarkdownParser.parse(
                """
                  ```kotlin extra
                  fun main() {
                      println("hi")
                  }
                  ```
                """.trimIndent()
            )
        assertEquals(1, fenced.blocks.size)
        val c2 = assertIs<MarkdownBlock.CodeBlock>(fenced.blocks[0])
        assertTrue(c2.isFenced)
        assertTrue(c2.isClosed)
        assertEquals("kotlin", c2.language)
        assertEquals("kotlin extra", c2.info)
        assertEquals("fun main() {\n    println(\"hi\")\n}", c2.code)

        // Tilde fence allowing backticks inside
        val tilde = MarkdownParser.parse("~~~\n```not a fence```\n~~~")
        val c3 = assertIs<MarkdownBlock.CodeBlock>(tilde.blocks[0])
        assertEquals("```not a fence```", c3.code)
    }

    @Test
    fun linkReferenceDefinitionsAndForwardReferences() {
        val md =
            """
            See [Crow][crow-ref], [collapsed][], and [Shortcut].

            [CROW-REF]: https://crow.build "Crow UI"
            [crow-ref]: https://ignored.example.com
            [collapsed]: <https://example.com/a b>
            [shortcut]: https://shortcut.dev
            'Single Title'
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        assertEquals(1, doc.blocks.size)
        assertEquals(3, doc.linkReferences.size)
        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[0])
        val links = para.inlines.filterIsInstance<MarkdownInline.Link>()
        assertEquals(3, links.size)
        assertEquals("https://crow.build", links[0].destination)
        assertEquals("Crow UI", links[0].title)
        assertEquals("https://example.com/a b", links[1].destination)
        assertEquals("https://shortcut.dev", links[2].destination)
        assertEquals("Single Title", links[2].title)
    }

    @Test
    fun blockQuotesNestedAndLazyContinuation() {
        val md =
            """
            > Line one
            lazy two
            >
            > > Nested quote
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        assertEquals(1, doc.blocks.size)
        val outer = assertIs<MarkdownBlock.BlockQuote>(doc.blocks[0])
        assertEquals(2, outer.children.size)
        val p = assertIs<MarkdownBlock.Paragraph>(outer.children[0])
        assertEquals("Line one lazy two", p.inlines.toPlainText())
        val inner = assertIs<MarkdownBlock.BlockQuote>(outer.children[1])
        val ip = assertIs<MarkdownBlock.Paragraph>(inner.children[0])
        assertEquals("Nested quote", ip.inlines.toPlainText())
    }

    @Test
    fun bulletOrderedTightLooseAndNestedLists() {
        val tight = MarkdownParser.parse("- one\n- two\n  - nested\n- three")
        val bl = assertIs<MarkdownBlock.BulletList>(tight.blocks[0])
        assertTrue(bl.tight)
        assertEquals(3, bl.items.size)
        assertEquals(2, bl.items[1].children.size)
        assertIs<MarkdownBlock.BulletList>(bl.items[1].children[1])

        val loose = MarkdownParser.parse("3) first\n\n4) second")
        val ol = assertIs<MarkdownBlock.OrderedList>(loose.blocks[0])
        assertFalse(ol.tight)
        assertEquals(3, ol.startNumber)
        assertEquals(')', ol.delimiter)
        assertEquals(2, ol.items.size)

        // Different markers split into separate lists per CommonMark §5.3
        val split = MarkdownParser.parse("- dash\n* star")
        assertEquals(2, split.blocks.size)
    }

    @Test
    fun emphasisStrongRuleOfThreeAndIntrawordUnderscore() {
        val doc = MarkdownParser.parse("*em* **strong** ***both*** foo_bar_baz _italic_ __bold__")
        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[0])
        assertTrue(para.inlines.any { it is MarkdownInline.Emphasis })
        assertTrue(para.inlines.any { it is MarkdownInline.Strong })
        // Intraword underscores stay literal text per CommonMark §6.2
        assertTrue(para.inlines.toPlainText().contains("foo_bar_baz"))
        val strongs = para.inlines.filterIsInstance<MarkdownInline.Strong>()
        assertTrue(strongs.any { it.children.toPlainText() == "strong" })
        assertTrue(strongs.any { it.children.toPlainText() == "bold" })
    }

    @Test
    fun codeSpansLinksImagesAutolinksEscapesEntitiesAndBreaks() {
        val md =
            """
            Use `` `code` `` and ` a ` and `   `.
            [link](https://example.com/a(b) "t") ![alt *em*](https://img.dev/x.png "cap")
            <https://auto.dev> <hi@example.com>
            \*literal\* &amp; &#65; &#x42; &#0;
            line1  
            line2\
            line3
            """.trimIndent()
        val doc = MarkdownParser.parse(md, MarkdownParserOptions.CommonMark)
        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[0])

        val codes = para.inlines.filterIsInstance<MarkdownInline.CodeSpan>()
        assertEquals(listOf("`code`", "a", "   "), codes.map { it.code })

        val links = para.inlines.filterIsInstance<MarkdownInline.Link>()
        assertEquals("https://example.com/a(b)", links[0].destination)
        assertEquals("t", links[0].title)
        assertEquals("https://auto.dev", links[1].destination)
        assertEquals("mailto:hi@example.com", links[2].destination)

        val img = para.inlines.filterIsInstance<MarkdownInline.Image>().single()
        assertEquals("https://img.dev/x.png", img.url)
        assertEquals("alt em", img.alt)
        assertEquals("cap", img.title)

        val plain = para.inlines.toPlainText()
        assertTrue(plain.contains("*literal* & A B \uFFFD"))
        assertEquals(2, para.inlines.count { it == MarkdownInline.HardBreak })
    }

    @Test
    fun gfmTablesTaskListsStrikethroughAutolinksAndFootnotes() {
        val md =
            """
            | Name | Score | Rank |
            | :--- | :---: | ---: |
            | Alice \| A | **99** | 1 |
            | ~~Bob~~ | 85 | 2 |

            - [x] Ship parser
            - [ ] Write benchmarks

            Visit https://crow.build/docs. See note[^1].

            [^1]: Footnote body text.
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        val table = assertIs<MarkdownBlock.Table>(doc.blocks[0])
        assertEquals(listOf(TableAlignment.Left, TableAlignment.Center, TableAlignment.Right), table.alignments)
        assertEquals(3, table.headers.size)
        assertEquals(2, table.rows.size)
        assertEquals("Alice | A", table.rows[0][0].inlines.toPlainText())
        assertIs<MarkdownInline.Strikethrough>(table.rows[1][0].inlines[0])

        val tasks = assertIs<MarkdownBlock.BulletList>(doc.blocks[1])
        assertEquals(true, tasks.items[0].checked)
        assertEquals(false, tasks.items[1].checked)

        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[2])
        val bareLink = para.inlines.filterIsInstance<MarkdownInline.Link>().single()
        assertEquals("https://crow.build/docs", bareLink.destination)
        val cite = para.inlines.filterIsInstance<MarkdownInline.Citation>().single()
        assertEquals("1", cite.key)
        assertTrue(cite.isFootnote)

        val fn = assertIs<MarkdownBlock.FootnoteDefinitionBlock>(doc.blocks[3])
        assertEquals("1", fn.label)
        assertEquals(1, fn.index)
        assertEquals("Footnote body text.", fn.children[0].let { (it as MarkdownBlock.Paragraph).inlines.toPlainText() })
        assertTrue("1" in doc.footnotes)
    }

    @Test
    fun detailsMathMermaidAndCitations() {
        val md =
            """
            <details open>
            <summary>Reasoning steps</summary>

            First we compute ${'$'}E = mc^2${'$'} and pay ${'$'}5 and ${'$'}10.

            </details>

            $$
            \sum_{i=1}^{n} \frac{x_i}{\sqrt{2\pi}} = \begin{pmatrix} 1 & 0 \\ 0 & 1 \end{pmatrix}
            $$

            ```mermaid
            flowchart LR
              A[User] --> B{Agent}
              B -->|ok| C((Done))
            ```

            See source [1] and [^ref].
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        assertEquals(4, doc.blocks.size)

        val details = assertIs<MarkdownBlock.DetailsBlock>(doc.blocks[0])
        assertTrue(details.openByDefault)
        assertTrue(details.isClosed)
        assertEquals("Reasoning steps", details.summary.toPlainText())
        val innerPara = assertIs<MarkdownBlock.Paragraph>(details.children[0])
        val inlineMaths = innerPara.inlines.filterIsInstance<MarkdownInline.InlineMath>()
        assertEquals(1, inlineMaths.size)
        assertEquals("E = mc^2", inlineMaths[0].latex)
        assertTrue(innerPara.inlines.toPlainText().contains("$5 and $10"))

        val mathBlock = assertIs<MarkdownBlock.MathBlock>(doc.blocks[1])
        assertTrue(mathBlock.isClosed)
        assertTrue(mathBlock.ast.nodes.any { it is MathNode.BigOperator && it.symbol == "∑" })
        assertTrue(mathBlock.ast.nodes.any { it is MathNode.Fraction })
        assertTrue(mathBlock.ast.nodes.any { it is MathNode.Matrix })

        val mermaid = assertIs<MarkdownBlock.MermaidBlock>(doc.blocks[2])
        assertTrue(mermaid.isClosed)
        val flow = assertIs<MermaidDiagram.Flowchart>(mermaid.diagram)
        assertEquals(FlowDirection.LR, flow.direction)
        assertEquals(3, flow.nodes.size)
        assertEquals(2, flow.edges.size)
        assertEquals("ok", flow.edges[1].label)

        val citePara = assertIs<MarkdownBlock.Paragraph>(doc.blocks[3])
        val cites = citePara.inlines.filterIsInstance<MarkdownInline.Citation>()
        assertEquals(2, cites.size)
        assertEquals("1", cites[0].key)
        assertFalse(cites[0].isFootnote)
        assertEquals("ref", cites[1].key)
        assertTrue(cites[1].isFootnote)
    }

    @Test
    fun mermaidParserSupportsSequenceStatePieAndFallback() {
        val seq =
            MermaidParser.parse(
                """
                sequenceDiagram
                  participant U as User
                  participant R as Raven
                  U->>R: Ask question
                  R-->>U: Stream answer
                """.trimIndent()
            )
        val s = assertIs<MermaidDiagram.SequenceDiagram>(seq)
        assertEquals(2, s.participants.size)
        assertEquals("Raven", s.participants[1].label)
        assertEquals(2, s.messages.size)
        assertEquals(SequenceArrow.DottedArrow, s.messages[1].arrow)

        val state =
            MermaidParser.parse(
                """
                stateDiagram-v2
                  [*] --> Idle
                  Idle --> Running : start
                  Running --> [*]
                """.trimIndent()
            )
        val st = assertIs<MermaidDiagram.StateDiagram>(state)
        assertEquals(3, st.states.size)
        assertEquals(3, st.transitions.size)

        val pie =
            MermaidParser.parse(
                """
                pie title Latency Breakdown
                  "Parser" : 25
                  "Layout" : 45
                  "Draw" : 30
                """.trimIndent()
            )
        val p = assertIs<MermaidDiagram.PieChart>(pie)
        assertEquals("Latency Breakdown", p.title)
        assertEquals(3, p.slices.size)

        // Unknown / partial diagram returns null so renderer gracefully shows source
        assertNull(MermaidParser.parse("gantt\n  title unsupported"))
        assertNull(MermaidParser.parse("flowchart TD"))
    }

    @Test
    fun syntaxHighlighterCoversLanguagesAndIncrementalStreamingMatchesOneShot() {
        val samples =
            mapOf(
                CodeLanguage.Kotlin to "/* block\ncomment */\nfun greet(name: String) = \"Hi \$name\" // inline",
                CodeLanguage.Java to "@Override public class App { int x = 42; }",
                CodeLanguage.Python to "def fib(n):\n    \"\"\"doc\n    string\"\"\"\n    return n # end",
                CodeLanguage.TypeScript to "export const add = (a: number): number => a + 1;",
                CodeLanguage.JavaScript to "function run() { return `ok`; }",
                CodeLanguage.Rust to "pub fn main() { let mut x: i32 = 10; }",
                CodeLanguage.Json to "{\"enabled\": true, \"count\": 42}",
                CodeLanguage.Bash to "#!/bin/bash\nexport NAME=\"crow\"\necho \$NAME",
                CodeLanguage.Sql to "SELECT count(*) FROM messages WHERE id > 10; -- query",
                CodeLanguage.Xml to "<!-- note -->\n<div class=\"card\">Hello</div>",
                CodeLanguage.Diff to "@@ -1,2 +1,2 @@\n-old line\n+new line",
            )
        for ((lang, code) in samples) {
            val inc = IncrementalCodeHighlighter(lang)
            // Stream progressively line by line and char by char
            for (end in 1..code.length) {
                inc.highlight(code.substring(0, end), SyntaxColors.Light)
            }
            val streamed = inc.highlight(code, SyntaxColors.Light)
            val oneShot = IncrementalCodeHighlighter.highlight(code, lang, SyntaxColors.Light)
            assertEquals(oneShot, streamed, "Incremental highlight mismatch for $lang")
            assertTrue(streamed.spanStyles.isNotEmpty(), "Expected syntax spans for $lang")
        }
    }

    @Test
    fun bidiDetectionAndPlainTextMarkdownHelpers() {
        assertEquals(LayoutDirection.Rtl, detectTextDirection("سلام دنیا Hello"))
        assertEquals(LayoutDirection.Rtl, detectTextDirection("مرحبا بالعالم"))
        assertEquals(LayoutDirection.Rtl, detectTextDirection("שלום עולם"))
        assertEquals(LayoutDirection.Ltr, detectTextDirection("Hello سلام"))
        assertNull(detectTextDirection("12345 !@#"))
        assertEquals("\u2066val x = 1\u2069", isolateLtr("val x = 1"))

        val doc = MarkdownParser.parse("# Title\n\nHello **world** and `code`.")
        assertEquals("Title\n\nHello world and code.", doc.toPlainText())
        assertEquals("# Title\n\nHello **world** and `code`.", doc.toMarkdown())
        assertNotNull(doc.blocks.firstOrNull())
    }

    @Test
    fun singleLineMathWithTrailingProseDoesNotSwallowFollowingBlocks() {
        val md =
            """
            $$ x^2 + y^2 = z^2 $$ trailing explanation

            Second paragraph stays intact.
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        assertEquals(3, doc.blocks.size)
        val math = assertIs<MarkdownBlock.MathBlock>(doc.blocks[0])
        assertTrue(math.isClosed)
        assertEquals("x^2 + y^2 = z^2", math.latex)
        val trailing = assertIs<MarkdownBlock.Paragraph>(doc.blocks[1])
        assertEquals("trailing explanation", trailing.inlines.toPlainText())
        val second = assertIs<MarkdownBlock.Paragraph>(doc.blocks[2])
        assertEquals("Second paragraph stays intact.", second.inlines.toPlainText())

        // Unclosed single-line `$$ expr` without closing `$$` is NOT a multi-line math opener
        val notMath = MarkdownParser.parse("$$ not closed math\n\nNext paragraph")
        assertEquals(2, notMath.blocks.size)
        assertIs<MarkdownBlock.Paragraph>(notMath.blocks[0])
        assertIs<MarkdownBlock.Paragraph>(notMath.blocks[1])
    }

    @Test
    fun nestedSingleLineDetailsAndFencedCodeInsideDetails() {
        val singleLineNested =
            MarkdownParser.parse("<details><details><summary>Inner</summary>body</details></details> after")
        assertEquals(2, singleLineNested.blocks.size)
        val outer = assertIs<MarkdownBlock.DetailsBlock>(singleLineNested.blocks[0])
        assertTrue(outer.isClosed)
        val trailing = assertIs<MarkdownBlock.Paragraph>(singleLineNested.blocks[1])
        assertEquals("after", trailing.inlines.toPlainText())

        val fencedInside =
            MarkdownParser.parse(
                """
                <details>
                <summary>Code Example</summary>

                ```html
                </details>
                ```

                Still inside details!
                </details>

                Outside paragraph.
                """.trimIndent()
            )
        assertEquals(2, fencedInside.blocks.size)
        val details = assertIs<MarkdownBlock.DetailsBlock>(fencedInside.blocks[0])
        assertTrue(details.isClosed)
        assertEquals(2, details.children.size)
        val cb = assertIs<MarkdownBlock.CodeBlock>(details.children[0])
        assertEquals("</details>", cb.code)
        val innerPara = assertIs<MarkdownBlock.Paragraph>(details.children[1])
        assertEquals("Still inside details!", innerPara.inlines.toPlainText())
        val outside = assertIs<MarkdownBlock.Paragraph>(fencedInside.blocks[1])
        assertEquals("Outside paragraph.", outside.inlines.toPlainText())
    }

    @Test
    fun citationVsLinkDisambiguationAndGfmOptions() {
        val md =
            """
            Inline [^link](https://crow.build) and ref [^r][def] and real [^note].

            [def]: https://crow.build/ref
            """.trimIndent()
        val doc = MarkdownParser.parse(md)
        val para = assertIs<MarkdownBlock.Paragraph>(doc.blocks[0])
        val links = para.inlines.filterIsInstance<MarkdownInline.Link>()
        assertEquals(2, links.size)
        assertEquals("https://crow.build", links[0].destination)
        assertEquals("^link", links[0].children.toPlainText())
        assertEquals("https://crow.build/ref", links[1].destination)
        val cites = para.inlines.filterIsInstance<MarkdownInline.Citation>()
        assertEquals(1, cites.size)
        assertEquals("note", cites[0].key)

        // When enableGfm = false (CommonMark preset), [^note] must stay literal text
        val cmDoc = MarkdownParser.parse("Literal [^note] here.", MarkdownParserOptions.CommonMark)
        val cmPara = assertIs<MarkdownBlock.Paragraph>(cmDoc.blocks[0])
        assertTrue(cmPara.inlines.filterIsInstance<MarkdownInline.Citation>().isEmpty())
        assertEquals("Literal [^note] here.", cmPara.inlines.toPlainText())
    }

    @Test
    fun surrogateEmojiFlankingAndBareEmailAndNoNestedLinks() {
        val emojiDoc = MarkdownParser.parse("🔥*bold*🔥 and 🔥**strong**🔥")
        val ep = assertIs<MarkdownBlock.Paragraph>(emojiDoc.blocks[0])
        assertTrue(ep.inlines.any { it is MarkdownInline.Emphasis && it.children.toPlainText() == "bold" })
        assertTrue(ep.inlines.any { it is MarkdownInline.Strong && it.children.toPlainText() == "strong" })

        // Bare URL inside explicit link text must NOT produce a nested Link
        val nested = MarkdownParser.parse("[visit https://inner.dev today](https://outer.dev)")
        val np = assertIs<MarkdownBlock.Paragraph>(nested.blocks[0])
        val outerLink = np.inlines.filterIsInstance<MarkdownInline.Link>().single()
        assertEquals("https://outer.dev", outerLink.destination)
        assertTrue(outerLink.children.none { it is MarkdownInline.Link })
        assertEquals("visit https://inner.dev today", outerLink.children.toPlainText())

        // GFM bare email autolink
        val emailDoc = MarkdownParser.parse("Email dev@example.com for help.")
        val emp = assertIs<MarkdownBlock.Paragraph>(emailDoc.blocks[0])
        val mail = emp.inlines.filterIsInstance<MarkdownInline.Link>().single()
        assertEquals("mailto:dev@example.com", mail.destination)
        assertEquals("dev@example.com", mail.children.toPlainText())
    }

    @Test
    fun blockQuoteTabExpansionNonLazySetextAndTablePipeEscapes() {
        // CommonMark tab stop after `>`: column 1 (`>`) + tab -> column 4; remaining 3 spaces + 2 spaces = 5 cols -> indented code!
        val quotedTab = MarkdownParser.parse(">\t\tcode")
        val bq = assertIs<MarkdownBlock.BlockQuote>(quotedTab.blocks[0])
        assertIs<MarkdownBlock.CodeBlock>(bq.children[0])

        // Per CommonMark §4.3 (Example 93), `===` cannot form a Setext heading across a lazy
        // blockquote continuation, so it stays literal paragraph text inside the blockquote.
        val lazySetext = MarkdownParser.parse("> quote line\n===")
        assertEquals(1, lazySetext.blocks.size)
        val lazyQuote = assertIs<MarkdownBlock.BlockQuote>(lazySetext.blocks[0])
        val lazyPara = assertIs<MarkdownBlock.Paragraph>(lazyQuote.children.single())
        assertEquals("quote line ===", lazyPara.inlines.toPlainText())

        // Table `\\|` is an escaped backslash followed by a real cell boundary, and multi-backtick spans protect pipes
        val tbl =
            MarkdownParser.parse(
                """
                | A | B | C |
                | - | - | - |
                | slash \\| ``x|y`` | ok |
                """.trimIndent()
            )
        val table = assertIs<MarkdownBlock.Table>(tbl.blocks[0])
        assertEquals(3, table.rows[0].size)
        assertEquals("slash \\", table.rows[0][0].inlines.toPlainText())
        assertEquals("x|y", table.rows[0][1].inlines.toPlainText())
        assertEquals("ok", table.rows[0][2].inlines.toPlainText())
    }

    @Test
    fun strayRightBraceInMathAndDynamicMarkdownRoundTripAndSequenceCross() {
        val math = MathParser.parse("a } + b")
        assertTrue(math.nodes.any { it is MathNode.Symbol && it.text == "}" })
        assertTrue(math.nodes.any { it is MathNode.Symbol && it.text == "b" })

        val roundTripSrc = "Inline ``a ` b``\n\n````kotlin\n```\nfence inside\n```\n````"
        val doc = MarkdownParser.parse(roundTripSrc)
        val reserialized = doc.toMarkdown()
        val reparsed = MarkdownParser.parse(reserialized)
        assertEquals(doc, reparsed, "toMarkdown() must round-trip code spans/blocks containing backticks")

        val seq =
            MermaidParser.parse(
                """
                sequenceDiagram
                  A-xB: Fail sync
                  B--xA: Fail async
                """.trimIndent()
            )
        val s = assertIs<MermaidDiagram.SequenceDiagram>(seq)
        assertEquals(SequenceArrow.SolidCross, s.messages[0].arrow)
        assertEquals(SequenceArrow.DottedCross, s.messages[1].arrow)
    }
}
