package crow.markdown

import android.os.Looper
import crow.markdown.parser.MarkdownParser
import crow.runtime.LayoutDirection
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.Column
import crow.ui.CompositingStrategy
import crow.ui.CrowSemanticsSpi
import crow.ui.HorizontalPager
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PagerState
import crow.ui.SelectableText
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.Text
import crow.ui.TextSelectionState
import crow.ui.TextStyle
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.readClipboard
import crow.ui.semanticWindow
import crow.ui.test.headless
import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(SignalInspection::class, CrowSemanticsSpi::class)
@RunWith(RobolectricTestRunner::class)
class MarkdownUiTest {
    @Test
    fun rendersCoreBlocksHeadingsListsQuotesAndTalkBackSemantics() {
        val md =
            """
            # Welcome to Raven

            Hello **bold** and *italic* and `inline()` text.

            > Quoted insight here.

            - [x] Done task
            - [ ] Pending task

            1. Step one
            2. Step two

            ---

            See citation [1].
            """.trimIndent()

        var semWindow: SemanticWindow? = null
        headless(widthDp = 411, heightDp = 891) {
            semWindow = semanticWindow()
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(16.dp))
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Welcome to Raven"))
            assertNotNull(app.findOrNull("Quoted insight here."))
            assertNotNull(app.findOrNull("Done task"))
            assertNotNull(app.findOrNull("Pending task"))
            assertNotNull(app.findOrNull("Step one"))
            assertNotNull(app.findOrNull("Step two"))

            // Verify TalkBack semantics: heading flagged as heading, list & quote descriptions present
            val semRoot = semWindow?.root()
            assertNotNull(semRoot)
            val headingSem = findSemanticNode(semRoot) { it.text == "Welcome to Raven" }
            assertNotNull(headingSem)
            assertTrue(headingSem.isHeading, "Expected Markdown heading to expose TalkBack isHeading=true")
            assertNotNull(app.findOrNull("Block quote"))
            assertNotNull(app.findOrNull("List, 2 items"))
            assertNotNull(app.findOrNull("Ordered list, 2 items"))
        }
    }

    @Test
    fun streamingUpdatesKeepCommittedBlockNodesUntouched() {
        val state = StreamingMarkdownState()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            state.append("# Committed Heading\n\nFirst committed paragraph.\n\n")
            app.settle()

            val headingNodeBefore =
                findLNode(app.root) { it is TextNode && it.text.toString() == "Committed Heading" }
            val paraNodeBefore =
                findLNode(app.root) { it is TextNode && it.text.toString() == "First committed paragraph." }
            assertNotNull(headingNodeBefore)
            assertNotNull(paraNodeBefore)

            // Stream 15 chunks into the active tail block
            val tailChunks = listOf("Tail ", "paragraph ", "growing ", "**smoothly** ", "without ", "recreating ", "older ", "nodes.")
            for (chunk in tailChunks) {
                state.append(chunk)
                app.frame()
            }
            state.finish()
            app.settle()

            val headingNodeAfter =
                findLNode(app.root) { it is TextNode && it.text.toString() == "Committed Heading" }
            val paraNodeAfter =
                findLNode(app.root) { it is TextNode && it.text.toString() == "First committed paragraph." }

            assertSame(headingNodeBefore, headingNodeAfter, "Committed heading TextNode must never be recreated")
            assertSame(paraNodeBefore, paraNodeAfter, "Committed paragraph TextNode must never be recreated")
            assertNotNull(app.findOrNull("Tail paragraph growing smoothly without recreating older nodes."))
        }
    }

    @Test
    fun committedBlocksAreCachedOffscreenOnlyWhileTheReplyStreams() {
        val state = StreamingMarkdownState()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            val tall = "Long paragraph with wrapping text. ".repeat(100).trim()
            state.append("# Heading\n\nFirst paragraph.\n\n$tall\n\nTail")
            app.settle()

            fun strategyOf(text: String): CompositingStrategy {
                // The block's text, or any node above it, drawn through an offscreen layer.
                var n: LNode? = checkNotNull(findLNode(app.root) { it is TextNode && it.text.toString() == text })
                while (n != null) {
                    if (n.compositingStrategy == CompositingStrategy.Offscreen) return CompositingStrategy.Offscreen
                    n = n.parent
                }
                return CompositingStrategy.Auto
            }

            assertEquals(CompositingStrategy.Offscreen, strategyOf("Heading"), "a finished block is cached while streaming")
            assertEquals(CompositingStrategy.Offscreen, strategyOf("First paragraph."))
            assertEquals(CompositingStrategy.Auto, strategyOf(tall), "avoid filling a tall buffer in one frame")
            assertEquals(CompositingStrategy.Auto, strategyOf("Tail"), "the growing tail is never cached")

            state.finish()
            app.settle()
            assertEquals(CompositingStrategy.Auto, strategyOf("Heading"), "buffers are released when the reply ends")
            assertEquals(CompositingStrategy.Auto, strategyOf("First paragraph."))
        }
    }

    @Test
    fun aCodeBlockSlotSeesOneStableBlockIdAndStaysOutOfTheCache() {
        val state = StreamingMarkdownState()
        val ids = ArrayList<Pair<String, Long?>>()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(
                state = state,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                codeBlockContent = { block ->
                    val id = LocalMarkdownBlockId.current
                    ids += crow.signals.untrack { block.language.orEmpty() } to id
                    if (crow.signals.untrack { block.language } == "card") Text("Card: " + block.code.trim())
                    else DefaultMarkdownCodeBlock(block)
                },
            )
        }.use { app ->
            state.append("Intro.\n\n```card\nhello\n")
            app.settle()
            assertNotNull(app.findOrNull("Card: hello"))
            state.append("```\n\n```kotlin\nval x = 1\n```\n\nTail")
            app.settle()
            assertNotNull(app.findOrNull("val x = 1"), "other fences draw as Markdown code blocks")
            val cardIds = ids.filter { it.first == "card" }.map { it.second }
            assertEquals(2, cardIds.size, "the card mounts in the tail, then once more when committed")
            assertNotNull(cardIds.first())
            assertEquals(1, cardIds.toSet().size, "the same block id both times")
            val kotlinId = ids.first { it.first == "kotlin" }.second
            assertTrue(kotlinId != cardIds.first(), "each top-level block has its own id")

            fun strategyOf(text: String): CompositingStrategy {
                var n: LNode? = checkNotNull(findLNode(app.root) { it is TextNode && it.text.toString() == text })
                while (n != null) {
                    if (n.compositingStrategy == CompositingStrategy.Offscreen) return CompositingStrategy.Offscreen
                    n = n.parent
                }
                return CompositingStrategy.Auto
            }
            assertEquals(CompositingStrategy.Offscreen, strategyOf("Intro."))
            assertEquals(CompositingStrategy.Auto, strategyOf("Card: hello"), "a slot's block is never cached")
        }
    }

    @Test
    fun streamingALongCodeBlockOnlyTouchesItsLastPart() {
        val state = StreamingMarkdownState()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            state.append("```kotlin\n")
            for (i in 1..60) state.append("val line$i = $i\n")
            app.settle()

            fun codeNodes() =
                collectLNodes(app.root) { it is TextNode && it.text.toString().startsWith("val line") }
                    .map { it as TextNode }
            val before = codeNodes()
            // 60 lines in parts of 24: three Text nodes, together exactly the code.
            assertEquals(3, before.size)
            assertEquals((1..60).joinToString("\n") { "val line$it = $it" }, before.joinToString("\n") { it.text.toString() })
            val firstText = before[0].text
            val secondText = before[1].text

            for (i in 61..70) {
                state.append("val line$i = $i\n")
                app.frame()
            }
            app.settle()
            val after = codeNodes()
            assertEquals(3, after.size)
            assertSame(before[0], after[0], "finished parts keep their node")
            assertSame(firstText, after[0].text, "a finished part's text is never replaced while code streams")
            assertSame(secondText, after[1].text, "a finished part's text is never replaced while code streams")
            assertTrue(after[2].text.toString().endsWith("val line70 = 70"))
        }
    }

    @Test
    fun highlightedCodeIsMonospaceByStyleWithNoTypefaceSpanPerToken() {
        // A typeface span per token re-set the paint's typeface for every run on every measure and
        // draw: the main-thread cost behind streaming jank (docs/benchmarks/STREAM.md).
        assertTrue(MarkdownStyle().codeStyle.monospace)
        val code = "val a = 1 // note\nfun f(x: Int) = \"s\" + x"
        val proportional = MarkdownStyle().let { it.copy(codeStyle = it.codeStyle.copy(monospace = false)) }
        val cases = listOf(MarkdownStyle(), proportional).flatMap { listOf(it to true, it to false) }
        for ((style, selectable) in cases) {
            headless(widthDp = 411, heightDp = 891) {
                Markdown(
                    "```kotlin\n$code\n```\n\n```\niiiiiiii\n```\n\n```\nMMMMMMMM\n```",
                    style = style,
                    selectable = selectable,
                )
            }.use { app ->
                val node = findLNode(app.root) { it is TextNode && it.text.toString() == code } as TextNode
                val spanned = node.text as android.text.Spanned
                assertTrue(spanned.getSpans(0, spanned.length, android.text.style.ForegroundColorSpan::class.java).isNotEmpty())
                val typefaceSpans = spanned.getSpans(0, spanned.length, android.text.style.MetricAffectingSpan::class.java)
                assertEquals(1, typefaceSpans.size, "only the italic comment carries a typeface span")
                assertEquals(code.indexOf("// note"), spanned.getSpanStart(typefaceSpans[0]))

                // Code is monospace even when a design system's code style forgets to ask.
                val narrow = findLNode(app.root) { it is TextNode && it.text.toString() == "iiiiiiii" } as TextNode
                val wide = findLNode(app.root) { it is TextNode && it.text.toString() == "MMMMMMMM" } as TextNode
                assertEquals(wide.measuredWidth, narrow.measuredWidth)
            }
        }
    }

    @Test
    fun reactiveSignalOverloadStreamsAndCleansUpZeroSubscribers() {
        val textSig = signal("Hello")
        val streamingSig = signal(true)
        var mounted by signal(true)

        headless(widthDp = 411, heightDp = 891) {
            if (mounted) {
                StreamingMarkdown(
                    content = textSig,
                    isStreaming = streamingSig,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Hello"))

            textSig.value = "Hello **Crow**!"
            streamingSig.value = false
            app.settle()
            assertNotNull(app.findOrNull("Hello Crow!"))

            // Unmount and prove zero reactive leaks
            mounted = false
            app.settle()
            assertEquals(0, subscriberCount(textSig), "textSig leaked subscribers after unmount")
            assertEquals(0, subscriberCount(streamingSig), "streamingSig leaked subscribers after unmount")
        }
    }

    @Test
    fun codeBlockCopyWrapLineNumbersAndNestedScrollInPager() {
        var copiedCode: String? = null
        var copiedLang: String? = null
        val longLine = "val veryLongIdentifierName = " + (1..25).joinToString(" + ") { "term$it" }
        val md = "```kotlin\n$longLine\nval second = 2\n```"
        val pagerState = PagerState(initialPage = 0, pageCount = 2)

        headless(widthDp = 360, heightDp = 640) {
            HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
                if (page == 0) {
                    Markdown(
                        content = md,
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        components = MarkdownComponents(showLineNumbers = true, copiedFeedbackDurationMs = 0L),
                        callbacks =
                            MarkdownCallbacks(
                                onCodeCopy = { code, lang ->
                                    copiedCode = code
                                    copiedLang = lang
                                }
                            ),
                    )
                } else {
                    Box(Modifier.fillMaxSize()) { Text("Page Two") }
                }
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Kotlin"))
            assertNotNull(app.findOrNull("1\n2")) // Line numbers gutter
            assertNotNull(app.findOrNull("Code block, Kotlin"))

            // Copy button updates label and copies to clipboard
            app.tap("Copy")
            app.settle()
            assertEquals("$longLine\nval second = 2", copiedCode)
            assertEquals("kotlin", copiedLang)
            assertEquals("$longLine\nval second = 2", app.host.context.readClipboard())
            assertNotNull(app.findOrNull("Copied"))

            // Dragging inside the horizontally scrollable code block scrolls code first, staying on page 0
            val codeBounds = app.find(longLine)
            app.drag(
                fromXDp = 300f,
                fromYDp = codeBounds.centerY,
                toXDp = 140f,
                toYDp = codeBounds.centerY,
            )
            app.settle()
            assertEquals(0, pagerState.currentPage, "Wide code block should consume horizontal scroll before pager")
            val scrolledNode = findLNode(app.root) { it.scrollX > 0 }
            assertNotNull(scrolledNode, "Expected code block horizontal scroll container to advance scrollX > 0")

            // Wrap toggle flips from Wrap -> Scroll and renders aligned per-line row numbers
            app.tap("Wrap")
            app.settle()
            assertNotNull(app.findOrNull("Scroll"))
            assertNotNull(app.findOrNull("1"))
            assertNotNull(app.findOrNull("2"))
        }
    }

    @Test
    fun collapsibleDetailsTogglesExpandedStateAndSemantics() {
        val md =
            """
            <details>
            <summary>Inspect Details</summary>

            Hidden inner body content.

            </details>
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891) {
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Inspect Details"))
            assertNull(app.findOrNull("Hidden inner body content."))

            app.tap("Inspect Details")
            app.settle()
            assertNotNull(app.findOrNull("Hidden inner body content."))

            app.tap("Inspect Details")
            app.settle()
            assertNull(app.findOrNull("Hidden inner body content."))
        }
    }

    @Test
    fun tableHorizontalScrollPinnedHeaderAndExpandCallback() {
        var expandedTable: MarkdownBlock.Table? = null
        val rows = (1..10).joinToString("\n") { i -> "| Row $i | Value $i | Long Column Detail $i |" }
        val md = "| Col One | Col Two | Col Three |\n| :--- | :---: | ---: |\n$rows"

        headless(widthDp = 320, heightDp = 640) {
            Markdown(
                content = md,
                modifier = Modifier.fillMaxWidth().padding(8.dp),
                callbacks = MarkdownCallbacks(onTableExpand = { expandedTable = it }),
            )
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Table, 3 columns, 10 rows"))
            assertNotNull(app.findOrNull("Col One"))
            assertNotNull(app.findOrNull("Row 1"))

            app.tap("Expand")
            app.settle()
            val captured = expandedTable
            assertNotNull(captured)
            assertEquals(10, captured.rows.size)
        }
    }

    @Test
    fun rtlPersianArabicProseAndLtrCodeBlock() {
        val md =
            """
            سلام دنیا با کد `val x = 1 + 2` در متن فارسی.

            - مورد فارسی

            ```kotlin
            val answer = 42
            ```
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891, layoutDirection = LayoutDirection.Ltr) {
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            // Inline code inside RTL prose must be wrapped with LRI/PDI bidi isolation
            val persianNode =
                findLNode(app.root) { it is TextNode && it.text.toString().contains("سلام دنیا") } as? TextNode
            assertNotNull(persianNode)
            assertTrue(
                persianNode.text.toString().contains("\u2066val x = 1 + 2\u2069"),
                "Expected inline code in Persian prose to carry LRI/PDI isolation, got: ${persianNode.text}",
            )

            // Persian list item bullet must be placed to the RIGHT of the Persian text
            val bullet = app.find("•")
            val persianItem = app.find("مورد فارسی")
            assertTrue(
                bullet.left > persianItem.left,
                "Expected RTL bullet (${bullet.left}) to be placed right of Persian text (${persianItem.left})",
            )
        }

        // Inside an RTL host, code blocks and Mermaid cards must still stay LTR
        val rtlHostMd =
            """
            ```kotlin
            val answer = 42
            ```

            ```mermaid
            flowchart LR
              A[Start] --> B[End]
            ```
            """.trimIndent()
        headless(widthDp = 411, heightDp = 891, layoutDirection = LayoutDirection.Rtl) {
            Markdown(content = rtlHostMd, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            val kotlinLabel = app.find("Kotlin")
            val copyButtons = app.findAll { it is TextNode && it.text.toString() == "Copy" }
            assertTrue(copyButtons.isNotEmpty())
            assertTrue(
                kotlinLabel.left < copyButtons[0].left,
                "Code header must stay LTR in RTL host: Kotlin(${kotlinLabel.left}) < Copy(${copyButtons[0].left})",
            )
            val mermaidLabel = app.find("Mermaid")
            val sourceBtn = app.find("Source")
            assertTrue(
                mermaidLabel.left < sourceBtn.left,
                "Mermaid header must stay LTR in RTL host: Mermaid(${mermaidLabel.left}) < Source(${sourceBtn.left})",
            )
        }
    }

    @Test
    fun mermaidCanvasRenderingToggleAndStreamingFallback() {
        val state = StreamingMarkdownState()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            // Mid-stream unclosed Mermaid block falls back cleanly to source view
            state.append("```mermaid\nflowchart TD\n  A[Start] --> B[End]")
            app.settle()
            assertNotNull(app.findOrNull("Mermaid"))
            assertNotNull(app.findOrNull("A[Start] --> B[End]"))
            assertNull(app.findOrNull("Source"))

            // Closing the fence switches to native Canvas diagram with Source toggle
            state.append("\n```\n")
            state.finish()
            app.settle()
            assertNotNull(app.findOrNull("Flowchart diagram"))
            assertNotNull(app.findOrNull("Source"))

            // Toggle to Source view and back to Diagram
            app.tap("Source")
            app.settle()
            assertNotNull(app.findOrNull("Diagram"))
            assertNotNull(app.findOrNull("A[Start] --> B[End]"))
        }
    }

    @Test
    fun mathBlockAndCustomSlotsRenderCleanly() {
        val md =
            """
            $$
            \frac{-b \pm \sqrt{b^2 - 4ac}}{2a}
            $$

            ![Diagram](https://example.com/pic.png)

            ```python
            print("custom")
            ```
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891) {
            Markdown(
                content = md,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                imageContent = { img -> Text("CustomImage:${img.alt}") },
                codeBlockContent = { cb -> Text("CustomCode:${cb.language}:${cb.code}") },
            )
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Math:"))
            assertNotNull(app.findOrNull("CustomImage:Diagram"))
            assertNotNull(app.findOrNull("CustomCode:python:print(\"custom\")"))
        }
    }

    @Test
    fun virtualizedModeAndLazyListScopeMarkdownItems() {
        val longDoc = (1..30).joinToString("\n\n") { i -> "## Section $i\n\nBody paragraph number $i." }
        val state = StreamingMarkdownState(initial = longDoc, finished = true)

        headless(widthDp = 411, heightDp = 400) {
            LazyColumn(Modifier.fillMaxSize()) {
                item(key = "header") { Text("Chat Header") }
                markdownItems(state = state, keyPrefix = "msg-1")
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Chat Header"))
            assertNotNull(app.findOrNull("Section 1"))
            // Virtualization proves later blocks aren't all mounted offscreen at once
            assertNull(app.findOrNull("Section 30", onScreenOnly = true))
        }
    }

    @Test
    fun allMermaidDiagramTypesAndDarkStyleRenderWithoutError() {
        val md =
            """
            ```mermaid
            sequenceDiagram
              participant A as Alice
              participant B as Bob
              A->>B: Ping
              B-->>A: Pong
            ```

            ```mermaid
            stateDiagram-v2
              [*] --> Idle
              Idle --> Active : go
            ```

            ```mermaid
            pie title Usage
              "Android" : 70
              "Other" : 30
            ```
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891, darkTheme = true) {
            Markdown(
                content = md,
                style = MarkdownStyle.Dark,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            )
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Sequence diagram"))
            assertNotNull(app.findOrNull("State diagram"))
            assertNotNull(app.findOrNull("Pie chart"))
        }
    }

    @Test
    fun lambdaOverloadStandaloneVirtualizedAndLinkCitationCallbacks() {
        var clickedLink: String? = null
        var clickedCitation: MarkdownInline.Citation? = null
        var content by signal("Visit [Crow](https://crow.build) and cite [1].")

        headless(widthDp = 411, heightDp = 400) {
            StreamingMarkdown(
                content = { content },
                isStreaming = { false },
                virtualized = true,
                modifier = Modifier.fillMaxSize(),
                callbacks =
                    MarkdownCallbacks(
                        onLinkClick = { clickedLink = it },
                        onCitationClick = { clickedCitation = it },
                    ),
            )
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Visit Crow and cite [1]."))

            // Verify annotations exist and tapping invokes callbacks
            val textNode =
                findLNode(app.root) { it is TextNode && it.text.toString().contains("Visit Crow") } as? TextNode
            assertNotNull(textNode)
            val built =
                buildInlineAnnotatedText(
                    (crow.markdown.parser.MarkdownParser.parse(content).blocks[0] as MarkdownBlock.Paragraph).inlines
                )
            assertEquals("https://crow.build", built.linkAt(built.text.indexOf("Crow")))
            val citeAnnotations = built.annotationsAt(built.text.indexOf("[1]"), MARKDOWN_CITATION_TAG)
            assertEquals(1, citeAnnotations.size)
            assertEquals("1", citeAnnotations[0].value)

            // Verify reactive update through lambda overload and NON-VACUOUS link + citation tap callbacks
            content = "[Docs](https://crow.build/docs)"
            app.settle()
            val docsBounds = app.find("Docs")
            // Tap directly on the "Docs" glyphs near the start of the fillMaxWidth() TextNode
            app.tap(docsBounds.left + 4f, docsBounds.centerY)
            app.settle()
            assertEquals("https://crow.build/docs", clickedLink)
            assertNull(clickedCitation)

            content = "[1]"
            app.settle()
            val citeBounds = app.find("[1]")
            app.tap(citeBounds.left + 4f, citeBounds.centerY)
            app.settle()
            assertEquals("1", clickedCitation?.key)
        }
    }

    @Test
    fun liveMarkdownContentUpdatesKeepSingleParagraph() {
        var md by signal("Hello")
        headless(widthDp = 411, heightDp = 640) {
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Hello"))

            md = "Hello **wor"
            app.settle()
            md = "Hello **world**"
            app.settle()

            val textNodes = collectLNodes(app.root) { it is TextNode }
            assertEquals(1, textNodes.size, "Expected single paragraph TextNode, got ${textNodes.size}")
            assertEquals("Hello world", (textNodes[0] as TextNode).text.toString())
        }
    }

    @Test
    fun tableDividersAndMathFractionBarHavePositiveMeasuredWidth() {
        val md =
            """
            | Feature | Status | Details |
            | :--- | :---: | ---: |
            | Tables | Ready | Full width dividers |
            | Math | Ready | Exact fraction bar |

            $$
            \frac{a + b + c}{d} + \sqrt{x^2 + 1} + \overline{AB}
            $$
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891) {
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            // Table has 2 horizontal dividers (header + between 2 rows) + math has 1 fraction bar = 3 thin bars.
            // Every thin horizontal bar must have positive measuredWidth (never 0 px inside HorizontalScroll).
            val thinBars =
                collectLNodes(app.root) { node ->
                    node.childCount == 0 &&
                        node !is TextNode &&
                        node.measuredHeight in 1..4
                }
            assertEquals(3, thinBars.size, "Expected 2 table dividers + 1 math fraction bar")
            assertTrue(
                thinBars.all { it.measuredWidth > 0 },
                "Every table divider and math fraction bar must have measuredWidth > 0, got ${thinBars.map { it.measuredWidth }}",
            )
            assertTrue(
                thinBars.count { it.measuredWidth >= 200 } == 2,
                "Expected both table horizontal dividers to span >= 200px, got ${thinBars.map { it.measuredWidth }}",
            )
        }
    }

    @Test
    fun aNarrowTableFillsItsCardAndAWideOneStillScrolls() {
        val narrow =
            """
            | A | B |
            | --- | ---: |
            | 1 | 2 |
            """.trimIndent()
        val wideRow = (1..8).joinToString(" | ") { "column number $it" }
        val wide =
            "| $wideRow |\n|" + " --- |".repeat(8) + "\n| $wideRow |"

        fun dividerWidths(md: String): Pair<Int, List<Int>> {
            headless(widthDp = 400, heightDp = 800, density = 2f) {
                Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(10.dp))
            }.use { app ->
                app.settle()
                val bars =
                    collectLNodes(app.root) {
                        it.childCount == 0 && it !is TextNode && it.measuredHeight in 1..4
                    }
                // Card = root width minus 10dp padding on each side, at density 2.
                return (app.root.measuredWidth - 40) to bars.map { it.measuredWidth }
            }
        }

        val (card, narrowBars) = dividerWidths(narrow)
        assertEquals(1, narrowBars.size)
        assertTrue(
            narrowBars.single() in (card - 4)..card,
            "A two-column table must stretch to its ${card}px card, divider was ${narrowBars.single()}px",
        )

        val (_, wideBars) = dividerWidths(wide)
        assertTrue(
            wideBars.single() > card,
            "A table wider than its card keeps its natural width and scrolls, got ${wideBars.single()}px",
        )
    }

    @Test
    fun fittingColumnWidthsScalesUpProportionallyButNeverShrinks() {
        assertEquals(listOf(100f, 300f), fitTableColumnWidths(listOf(50f, 150f), 400f))
        assertEquals(listOf(300f, 200f), fitTableColumnWidths(listOf(300f, 200f), 400f))
        assertEquals(emptyList(), fitTableColumnWidths(emptyList(), 400f))
        // Before the card is measured, the natural widths stand.
        assertEquals(listOf(80f), fitTableColumnWidths(listOf(80f), 0f))
    }

    @Test
    fun aNarrowMermaidDiagramIsCenteredAndAWideOneStillScrolls() {
        fun canvasIn(md: String, rtl: Boolean): Triple<Int, Int, Int> {
            headless(
                widthDp = 400,
                heightDp = 900,
                density = 2f,
                layoutDirection = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(10.dp))
            }.use { app ->
                app.settle()
                // The diagram canvas is the largest leaf that is not text.
                val canvas =
                    collectLNodes(app.root) { it.childCount == 0 && it !is TextNode }
                        .maxBy { it.measuredWidth.toLong() * it.measuredHeight }
                val pos = IntArray(2)
                canvas.positionInRoot(pos)
                val cardLeft = 20
                val cardRight = app.root.measuredWidth - 20
                return Triple(pos[0] - cardLeft, cardRight - (pos[0] + canvas.measuredWidth), canvas.measuredWidth)
            }
        }

        val pie = "```mermaid\npie title Pets\n  \"Dogs\" : 3\n  \"Cats\" : 2\n```"
        for (rtl in listOf(false, true)) {
            val (startGap, endGap, _) = canvasIn(pie, rtl)
            assertTrue(startGap > 40, "The pie must not hug the card's start edge (rtl=$rtl), gap was $startGap")
            assertTrue(
                kotlin.math.abs(startGap - endGap) <= 2,
                "A narrow diagram is centered (rtl=$rtl): start gap $startGap, end gap $endGap",
            )
        }

        val chain = (1..12).joinToString(" --> ") { "N$it[Step number $it]" }
        val (_, _, wideWidth) = canvasIn("```mermaid\nflowchart LR\n  $chain\n```", rtl = false)
        assertTrue(wideWidth > 760, "A diagram wider than its card keeps its width and scrolls, got $wideWidth")
    }

    @Test
    fun codeBlockAndMermaidCopyFeedbackResetsAndCancelsOnUnmount() {
        var mounted by signal(true)
        val md =
            """
            ```kotlin
            val ok = true
            ```

            ```mermaid
            flowchart LR
              A[One] --> B[Two]
            ```
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891) {
            if (mounted) {
                Markdown(
                    content = md,
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    components = MarkdownComponents(copiedFeedbackDurationMs = 1_500L),
                )
            }
        }.use { app ->
            app.settle()
            val copyButtons = app.findAll { it is TextNode && it.text.toString() == "Copy" }
            assertEquals(2, copyButtons.size)

            // Tap CodeBlock Copy -> shows Copied -> resets after 1500ms
            app.tap(copyButtons[0].centerX, copyButtons[0].centerY)
            app.settle()
            assertNotNull(app.findOrNull("Copied"))
            assertEquals("val ok = true", app.host.context.readClipboard())

            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600L))
            app.settle()
            assertNull(app.findOrNull("Copied"))
            assertEquals(2, app.findAll { it is TextNode && it.text.toString() == "Copy" }.size)

            // Tap Mermaid Copy -> shows Copied, then unmount BEFORE timer fires (must cancel cleanly without crash)
            val updatedCopies = app.findAll { it is TextNode && it.text.toString() == "Copy" }
            app.tap(updatedCopies[1].centerX, updatedCopies[1].centerY)
            app.settle()
            assertNotNull(app.findOrNull("Copied"))
            assertTrue(app.host.context.readClipboard()?.contains("flowchart LR") == true)

            mounted = false
            app.settle()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_000L))
            app.settle()
        }
    }

    @Test
    fun linkedImageInvokesOnLinkClickAndInlineImageFallsBackToAlt() {
        var clickedLink: String? = null
        val md =
            """
            # Heading with ![icon](https://example.com/i.png)

            [![Crow Badge](https://example.com/badge.png)](https://crow.build)
            """.trimIndent()

        headless(widthDp = 411, heightDp = 640) {
            Markdown(
                content = md,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                callbacks = MarkdownCallbacks(onLinkClick = { clickedLink = it }),
            )
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Heading with [icon]"))
            assertNotNull(app.findOrNull("Crow Badge"))

            app.tap("Crow Badge")
            app.settle()
            assertEquals("https://crow.build", clickedLink)
        }
    }

    @Test
    fun streamingTightToLooseListAndDetailsOpenDefaultSync() {
        val state = StreamingMarkdownState()
        headless(widthDp = 411, heightDp = 891) {
            StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            // Start with tight list and measure vertical separation between Alpha and Beta
            state.append("- Alpha\n- Beta")
            app.settle()
            val tightAlpha = app.find("Alpha")
            val tightBeta = app.find("Beta")
            val tightDeltaY = tightBeta.top - tightAlpha.top
            assertTrue(tightDeltaY > 0, "Expected Beta below Alpha while tight")

            // Turn into loose list mid-stream and verify gap actually grew
            state.append("\n\n- Gamma\n\n")
            app.settle()
            val looseAlpha = app.find("Alpha")
            val looseBeta = app.find("Beta")
            val looseDeltaY = looseBeta.top - looseAlpha.top
            assertNotNull(app.findOrNull("Gamma"))
            assertTrue(
                looseDeltaY > tightDeltaY,
                "Expected loose list spacing ($looseDeltaY) > tight list spacing ($tightDeltaY)",
            )

            // Stream a <details> block by prefix append (no reset) and verify collapse + double-toggle persist across finish()
            state.append("<details open>\n<summary>Stream Details</summary>\n\nStream Body")
            app.settle()
            assertNotNull(app.findOrNull("Stream Body"))
            app.tap("Stream Details")
            app.settle()
            assertNull(app.findOrNull("Stream Body"))
            // Double-toggle back open before finish(): must stay open after tail -> committed transition!
            app.tap("Stream Details")
            app.settle()
            assertNotNull(app.findOrNull("Stream Body"))
            state.append("\nMore stream body\n</details>")
            state.finish()
            app.settle()
            assertNotNull(app.findOrNull("Stream Body"), "Double-toggled open state must persist across tail -> committed finish()")
        }

        // Direct single-mount test of DetailsBlockView's live openByDefault sync:
        // false -> true -> false -> true (model wins while user hasn't interacted),
        // then user tap -> false -> true (user wins after interaction).
        val detailsBlock =
            signal(
                MarkdownBlock.DetailsBlock(
                    summary = listOf(MarkdownInline.Text("Auto Open")),
                    children = listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text("Expanded Body")))),
                    openByDefault = false,
                )
            )
        headless(widthDp = 411, heightDp = 400) {
            MarkdownBlockView(block = detailsBlock.value)
        }.use { app ->
            assertNull(app.findOrNull("Expanded Body"), "Initially closed")

            // Model false -> true
            detailsBlock.value = detailsBlock.peek().copy(openByDefault = true)
            app.settle()
            assertNotNull(app.findOrNull("Expanded Body"), "Model false -> true must auto-expand")

            // Model true -> false (proves first model sync did not set userInteracted)
            detailsBlock.value = detailsBlock.peek().copy(openByDefault = false)
            app.settle()
            assertNull(app.findOrNull("Expanded Body"), "Model true -> false must auto-collapse")

            // Model false -> true again
            detailsBlock.value = detailsBlock.peek().copy(openByDefault = true)
            app.settle()
            assertNotNull(app.findOrNull("Expanded Body"), "Second model false -> true must auto-expand")

            // User taps to collapse -> subsequent model updates must not override user choice
            app.tap("Auto Open")
            app.settle()
            assertNull(app.findOrNull("Expanded Body"), "User tap must collapse")

            detailsBlock.value = detailsBlock.peek().copy(openByDefault = false)
            app.settle()
            detailsBlock.value = detailsBlock.peek().copy(openByDefault = true)
            app.settle()
            assertNull(app.findOrNull("Expanded Body"), "User collapse must override subsequent model openByDefault")
        }
    }

    @Test
    fun lazyMarkdownItemsInheritsLocalMarkdownStyle() {
        val customColor = 0xFFAA2244.toInt()
        val customStyle =
            MarkdownStyle.Default.copy(
                textColor = customColor,
                bodyStyle = TextStyle(fontSizeSp = 22f, lineHeightSp = 30f),
            )
        val state = StreamingMarkdownState(initial = "Styled lazy paragraph", finished = true)

        headless(widthDp = 411, heightDp = 400) {
            LocalMarkdownStyle(customStyle) {
                LazyColumn(Modifier.fillMaxSize()) {
                    markdownItems(state = state, keyPrefix = "styled")
                }
            }
        }.use { app ->
            app.settle()
            val textNode =
                findLNode(app.root) { it is TextNode && it.text.toString() == "Styled lazy paragraph" } as? TextNode
            assertNotNull(textNode)
            assertEquals(customColor, textNode.color)
        }
    }

    @Test
    fun markdownSelectionScopeCoordinatesMultiAndSingleBlockSelectionAndCopy() {
        val md = "First block text.\n\nSecond block text."
        val multiScope = MarkdownSelectionScope(multiBlock = true)

        headless(widthDp = 411, heightDp = 640) {
            Markdown(
                content = md,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                selectionScope = multiScope,
            )
        }.use { app ->
            app.settle()
            assertFalse(multiScope.hasSelection.peek())

            multiScope.selectAll()
            app.settle()
            assertTrue(multiScope.hasSelection.peek())
            assertEquals("First block text.\n\nSecond block text.", multiScope.selectedText.peek())

            assertTrue(multiScope.copySelection(app.host.context))
            assertEquals("First block text.\n\nSecond block text.", app.host.context.readClipboard())

            val parsed = MarkdownParser.parse(md)
            multiScope.copyDocumentAsMarkdown(app.host.context, parsed)
            assertEquals(md, app.host.context.readClipboard())

            multiScope.copyDocumentAsPlainText(app.host.context, parsed)
            assertEquals("First block text.\n\nSecond block text.", app.host.context.readClipboard())

            multiScope.clearAll()
            app.settle()
            assertFalse(multiScope.hasSelection.peek())
            assertEquals("", multiScope.selectedText.peek())
        }

        // Single-block mode clears sibling selections when another block gains selection
        val singleScope = MarkdownSelectionScope(multiBlock = false)
        val s1 = TextSelectionState()
        val s2 = TextSelectionState()
        headless(widthDp = 411, heightDp = 300) {
            Column {
                SelectableText("Block One", state = s1)
                SelectableText("Block Two", state = s2)
            }
        }.use { app ->
            app.settle()
            val u1 = singleScope.register("b1", s1)
            val u2 = singleScope.register("b2", s2)
            s1.select(0, 5)
            singleScope.notifySelectionChanged("b1")
            assertEquals("Block", singleScope.selectedText.peek())

            s2.select(0, 9)
            singleScope.notifySelectionChanged("b2")
            assertFalse(s1.hasSelection, "Single-block mode must clear sibling selection")
            assertEquals("Block Two", singleScope.selectedText.peek())
            u1()
            u2()
        }
    }

    @Test
    fun streamingMarkdownStateZeroSubscriberLeakOnDispose() {
        val state = StreamingMarkdownState(initial = "# Hello\n\nBody", finished = true)
        var show by signal(true)
        headless(widthDp = 411, heightDp = 891) {
            if (show) {
                StreamingMarkdown(state = state, modifier = Modifier.fillMaxWidth())
            }
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("Hello"))
            show = false
            app.settle()
            assertEquals(0, subscriberCount(state.committedBlocks))
            assertEquals(0, subscriberCount(state.tailBlocks))
            assertEquals(0, subscriberCount(state.blocks))
        }
    }

    private fun findSemanticNode(node: SemanticNode, predicate: (SemanticNode) -> Boolean): SemanticNode? {
        if (predicate(node)) return node
        for (child in node.children) {
            val found = findSemanticNode(child, predicate)
            if (found != null) return found
        }
        return null
    }

    private fun findLNode(node: LNode, predicate: (LNode) -> Boolean): LNode? {
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val found = findLNode(node.child(i), predicate)
            if (found != null) return found
        }
        return null
    }

    private fun collectLNodes(node: LNode, predicate: (LNode) -> Boolean): List<LNode> {
        val out = ArrayList<LNode>()
        fun walk(cur: LNode) {
            if (predicate(cur)) out.add(cur)
            for (i in 0 until cur.childCount) walk(cur.child(i))
        }
        walk(node)
        return out
    }
}
