package crow.markdown

import crow.markdown.parser.IncrementalMarkdownParser
import crow.markdown.parser.MarkdownParser
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Property-based proofs required by RAVEN.md §6.1:
 * 1. Arbitrary streaming chunking invariance (1-char, 2-char, line splits, random chunk sizes,
 *    UTF-16 surrogate boundaries, and CRLF splits) produces the exact same final AST/document as
 *    one-shot parsing.
 * 2. Committed blocks keep stable IDs and immutable AST instances (`===`) as the tail grows.
 */
class StreamingChunkingPropertyTest {
    private val corpus: List<Pair<String, String>> =
        listOf(
            "headings-and-paragraphs" to
                """
                # Main Title

                First paragraph with **bold**, *italic*, ~~strike~~, and `inline code`.
                Second line of same paragraph  
                with hard break and [a link](https://crow.build "Crow").

                Setext Heading
                --------------

                ---

                Trailing paragraph.
                """.trimIndent(),
            "fenced-and-indented-code" to
                """
                Intro text.

                ```kotlin
                fun greet(name: String): String {
                    // comment
                    return "Hello, ${'$'}name!"
                }
                ```

                    indented line 1

                    indented line 2

                After code.
                """.trimIndent(),
            "nested-lists-and-tasks" to
                """
                Paragraph before list
                - [x] First task
                  - Nested bullet A
                  - Nested bullet B

                - [ ] Second loose task

                1. Ordered one
                2. Ordered two

                Done.
                """.trimIndent(),
            "gfm-table-and-quotes" to
                """
                > Outer quote
                > > Inner nested quote
                >
                > Second quote paragraph

                | Feature | Status | Notes |
                | :--- | :---: | ---: |
                | Streaming | **Done** | 100+ tok/s |
                | RTL \| Bidi | *Ready* | فارسی & العربية |

                Summary line.
                """.trimIndent(),
            "math-mermaid-details-citations" to
                """
                <details>
                <summary>Derivation</summary>

                Given $\alpha + \beta = \gamma$, we integrate:

                $$
                \int_0^\infty e^{-x^2} dx = \frac{\sqrt{\pi}}{2}
                $$

                </details>

                ```mermaid
                flowchart TD
                  Start[Input] --> Parse(Incremental Parser)
                  Parse --> Render{Crow UI}
                ```

                Cited claim [1] and footnote[^n1].

                [^n1]: Supporting footnote detail.
                """.trimIndent(),
            "rtl-persian-arabic-hebrew-with-emoji-and-crlf" to
                "### راهنمای فارسی 🚀\r\n\r\n" +
                "این یک پاراگراف **فارسی** با کد `val x = a + b` و ایموجی 👨‍👩‍👧‍👦 است.\r\n\r\n" +
                "```kotlin\r\nval greeting = \"سلام 🌍\"\r\n```\r\n\r\n" +
                "> שלום עולם و مرحبا بالعالم\r\n\r\n" +
                "- مورد اول\r\n- مورد دوم\r\n",
            "forward-link-references" to
                """
                Early paragraph pointing to [Crow][ref1] and [Docs][ref2].

                Middle paragraph with no links.

                [ref1]: https://crow.build "Crow"
                [ref2]: https://crow.build/docs
                """.trimIndent(),
        )

    @Test
    fun arbitraryChunkingProducesExactSameDocumentAsOneShot() {
        val rng = Random(20261204)

        for ((name, docText) in corpus) {
            val expected = MarkdownParser.parse(docText)

            // 1. Single-UTF-16-code-unit chunks (splits every surrogate pair and every \r\n!)
            assertStreamedMatches(name, "1-char", docText, chunkFixed(docText, 1), expected)

            // 2. 2-char chunks
            assertStreamedMatches(name, "2-char", docText, chunkFixed(docText, 2), expected)

            // 3. Line-by-line chunks
            val lineChunks = buildList {
                var i = 0
                while (i < docText.length) {
                    val nl = docText.indexOf('\n', i)
                    val end = if (nl < 0) docText.length else nl + 1
                    add(docText.substring(i, end))
                    i = end
                }
            }
            assertStreamedMatches(name, "line-splits", docText, lineChunks, expected)

            // 4. 30 random chunk schedules per document (random sizes 1..7 and 1..23)
            repeat(30) { trial ->
                val maxChunk = if (trial < 20) 7 else 23
                val chunks = chunkRandom(docText, rng, maxChunk)
                assertStreamedMatches(name, "random-$trial", docText, chunks, expected)
            }
        }
    }

    @Test
    fun committedBlocksKeepStableIdsAndImmutableInstancesDuringStreaming() {
        val stream =
            """
            # Streaming Architecture

            First paragraph is completely finished before the next block arrives.

            ```kotlin
            val rate = 120
            println(rate)
            ```

            | Col A | Col B |
            | --- | --- |
            | 1 | 2 |

            Final active tail paragraph that keeps growing token by token...
            """.trimIndent()

        val state = StreamingMarkdownState()
        val seenCommitted = LinkedHashMap<Long, MarkdownBlock>()

        // Stream 3 characters at a time
        var i = 0
        while (i < stream.length) {
            val end = (i + 3).coerceAtMost(stream.length)
            state.append(stream.substring(i, end))
            val committed = state.committedBlocks.peek()
            for (entry in committed) {
                val previous = seenCommitted[entry.id]
                if (previous != null) {
                    // Exact referential identity (===): committed AST was never re-parsed or recreated!
                    assertSame(
                        previous,
                        entry.block,
                        "Committed block ${entry.id} was recreated during streaming at offset $end",
                    )
                } else {
                    seenCommitted[entry.id] = entry.block
                }
            }
            i = end
        }
        // Before finish, earlier blocks (heading, first paragraph, code block, table) were already committed!
        assertTrue(
            seenCommitted.size >= 4,
            "Expected >= 4 committed blocks mid-stream, got ${seenCommitted.size}",
        )

        state.finish()
        assertEquals(emptyList(), state.tailBlocks.peek())
        assertEquals(MarkdownParser.parse(stream), state.document.peek())
    }

    @Test
    fun speculativeStreamingClosesHalfWrittenSyntaxCleanlyWithoutFlicker() {
        val state = StreamingMarkdownState(speculativeStreaming = true)

        state.append("Hello **wor")
        val p1 = state.blocks.peek().single().block as MarkdownBlock.Paragraph
        assertTrue(
            p1.inlines.any { it is MarkdownInline.Strong && it.children.toPlainText() == "wor" },
            "Expected unclosed ** to render speculatively as Strong, got ${p1.inlines}",
        )

        state.append("ld** and `co")
        val p2 = state.blocks.peek().single().block as MarkdownBlock.Paragraph
        assertTrue(
            p2.inlines.any { it is MarkdownInline.CodeSpan && it.code == "co" },
            "Expected unclosed backtick to render speculatively as CodeSpan, got ${p2.inlines}",
        )

        state.append("de` and [Crow](https://crow")
        val p3 = state.blocks.peek().single().block as MarkdownBlock.Paragraph
        assertTrue(
            p3.inlines.any { it is MarkdownInline.Link && it.children.toPlainText() == "Crow" },
            "Expected partial link to render speculatively as Link, got ${p3.inlines}",
        )

        state.append(".build)")
        state.finish()
        assertEquals(
            MarkdownParser.parse("Hello **world** and `code` and [Crow](https://crow.build)"),
            state.document.peek(),
        )
    }

    private fun assertStreamedMatches(
        docName: String,
        strategy: String,
        fullText: String,
        chunks: List<String>,
        expected: MarkdownDocument,
    ) {
        val parser = IncrementalMarkdownParser(speculativeStreaming = true)
        for (chunk in chunks) {
            parser.append(chunk)
        }
        parser.finish()
        val actual = parser.toDocument()
        assertEquals(
            expected,
            actual,
            "Chunking invariance failed for '$docName' under strategy '$strategy' (chunks=${chunks.size})",
        )
        assertEquals(fullText, parser.rawText)
    }

    private fun chunkFixed(text: String, size: Int): List<String> {
        val out = ArrayList<String>((text.length + size - 1) / size)
        var i = 0
        while (i < text.length) {
            val end = (i + size).coerceAtMost(text.length)
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }

    private fun chunkRandom(text: String, rng: Random, maxSize: Int): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val step = rng.nextInt(1, maxSize + 1)
            val end = (i + step).coerceAtMost(text.length)
            out.add(text.substring(i, end))
            i = end
        }
        return out
    }
}
