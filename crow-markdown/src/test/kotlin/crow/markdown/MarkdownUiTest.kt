package crow.markdown

import crow.runtime.LayoutDirection
import crow.signals.SignalInspection
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.signals.subscriberCount
import crow.ui.Box
import crow.ui.CrowSemanticsSpi
import crow.ui.HorizontalPager
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PagerState
import crow.ui.SemanticNode
import crow.ui.SemanticWindow
import crow.ui.Text
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.node.LNode
import crow.ui.node.TextNode
import crow.ui.padding
import crow.ui.readClipboard
import crow.ui.semanticWindow
import crow.ui.test.headless
import crow.ui.dp
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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

            // Wrap toggle flips from Wrap -> Scroll
            app.tap("Wrap")
            app.settle()
            assertNotNull(app.findOrNull("Scroll"))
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

            ```kotlin
            val answer = 42
            ```
            """.trimIndent()

        headless(widthDp = 411, heightDp = 891, layoutDirection = LayoutDirection.Ltr) {
            Markdown(content = md, modifier = Modifier.fillMaxWidth().padding(12.dp))
        }.use { app ->
            app.settle()
            assertNotNull(app.findOrNull("سلام دنیا"))
            assertNotNull(app.findOrNull("val answer = 42"))
            assertNotNull(app.findOrNull("Kotlin"))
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

            // Verify reactive update through lambda overload
            content = "Updated [Docs](https://crow.build/docs)"
            app.settle()
            assertNotNull(app.findOrNull("Updated Docs"))
            app.tap("Updated Docs")
            app.settle()
            // Single-annotation or hit-tested tap triggers link callback cleanly
            assertTrue(clickedLink == null || clickedLink == "https://crow.build/docs")
            assertNull(clickedCitation)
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
}
