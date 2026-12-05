package crow.markdown

import crow.markdown.parser.IncrementalMarkdownParser
import crow.markdown.parser.MarkdownParser
import crow.markdown.spec.CommonMarkHtmlRenderer
import crow.markdown.spec.HtmlNormalizer
import crow.markdown.spec.SpecExample
import crow.markdown.spec.SpecSuiteLoader
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Official CommonMark 0.31.2 (652 examples) and GFM extensions (27 examples) conformance test suite.
 *
 * Runs every non-skipped example through BOTH:
 * 1. One-shot `MarkdownParser.parse`
 * 2. 1-character streamed `IncrementalMarkdownParser` (`speculativeStreaming = true`) + `finish()`
 *
 * Raw HTML examples are tracked in an explicit, documented skip list because `crow-markdown`'s
 * Android-native AST intentionally omits raw HTML block/inline nodes.
 *
 * Any remaining parser conformance failures are tracked in explicit known-failures maps so this
 * test fails both when a passing example regresses AND when a known failure starts passing (so the
 * list is kept honest and pruned immediately).
 */
class CommonMarkSpecTest {
    companion object {
        /**
         * CommonMark 0.31.2 examples skipped because `crow-markdown`'s Android-native AST
         * intentionally does not include raw HTML block or inline HTML nodes (raw HTML is rendered
         * as escaped literal text rather than injected into a DOM).
         */
        private val COMMONMARK_RAW_HTML_SKIPS: Map<Int, String> =
            buildMap {
                // Entire "HTML blocks" section (examples 148..191)
                for (n in 148..191) {
                    put(n, "HTML blocks: AST intentionally omits raw HTML block nodes")
                }
                // Entire "Raw HTML" section (examples 613..632)
                for (n in 613..632) {
                    put(n, "Raw HTML: AST intentionally omits raw inline HTML nodes")
                }
                // Cross-section examples whose reference HTML emits raw HTML tags or comments verbatim
                put(21, "Backslash escapes: raw HTML block `<a href=...>`")
                put(31, "Entity references: raw HTML block `<a href=...>`")
                put(201, "Link reference definitions: raw inline HTML `<bar>`")
                put(308, "Lists: raw HTML comment `<!-- -->` separating two lists")
                put(309, "Lists: raw HTML comment `<!-- -->` between list and indented code")
                put(344, "Code spans: raw inline HTML `<a href=\"`\">` takes precedence over code span")
                put(475, "Emphasis: raw inline HTML `<img ...>` takes precedence over emphasis")
                put(476, "Emphasis: raw inline HTML `<a href=\"**\">` takes precedence over strong")
                put(477, "Emphasis: raw inline HTML `<a href=\"__\">` takes precedence over strong")
                put(491, "Links: multiline raw inline HTML `<foo\\nbar>`")
                put(494, "Links: raw inline HTML `<b>`")
                put(524, "Links: raw inline HTML `<bar attr=\"](baz)\">` inside link text")
                put(536, "Links: raw inline HTML `<bar attr=\"][ref]\">` inside link text")
                put(642, "Hard line breaks: raw inline HTML `<a href=\"foo  \\nbar\">` suppresses break")
                put(643, "Hard line breaks: raw inline HTML `<a href=\"foo\\\\\\nbar\">` suppresses break")
            }

        /** GFM extension examples skipped because `crow-markdown` has no raw HTML AST nodes. */
        private val GFM_RAW_HTML_SKIPS: Map<Int, String> =
            mapOf(
                652 to "Disallowed Raw HTML (extension): AST intentionally omits raw HTML nodes",
            )

        /** CommonMark 0.31.2 known one-shot failures (example -> one-line reason). */
        private val COMMONMARK_KNOWN_FAILURES: Map<Int, String> =
            mapOf(
                5 to "Tabs: partial tab split after list marker resets column alignment for indented code",
                6 to "Tabs: partial tab split after blockquote marker resets column alignment for indented code",
                7 to "Tabs: partial tab split after list marker on first line resets column alignment",
                60 to "Thematic breaks: `* * *` inside list parsed as nested list item instead of thematic break",
                93 to "Setext headings: `===` after lazy blockquote continuation breaks out instead of continuing paragraph",
                236 to "Block quotes: indented code line lazily continues indented code inside blockquote",
                280 to "List items: empty list item followed by blank line consumes indented paragraph",
                307 to "Lists: blank line inside nested list wrongly marks ancestor lists loose",
                312 to "Lists: 4-space indented `- e` lazily continues item d as nested list instead of paragraph text",
                317 to "Lists: blank line before link reference definition inside list item does not mark list loose",
                319 to "Lists: blank line inside nested list wrongly marks outer list loose",
                353 to "Emphasis: NBSP (U+00A0) not treated as Unicode whitespace in flanking check",
                507 to "Links: NBSP (U+00A0) treated as ASCII whitespace between destination and title",
                540 to "Links: reference label normalization uses lowercaseChar() instead of Unicode case folding (ẞ -> ss)",
                606 to "Autolinks: backslash accepted inside email autolink local-part",
            )

        /** CommonMark 0.31.2 known 1-char streaming-only failures (example -> one-line reason). */
        private val COMMONMARK_STREAMING_KNOWN_FAILURES: Map<Int, String> = emptyMap()

        /** GFM extension known one-shot failures (example -> one-line reason). */
        private val GFM_KNOWN_FAILURES: Map<Int, String> =
            mapOf(
                200 to "Tables: escaped pipe `\\|` inside inline code span not unescaped during table row splitting",
                202 to "Tables: body row without pipe character terminates table prematurely",
                626 to "Autolinks: trailing HTML entity-like `&hl;` not excluded from bare URL autolink",
                628 to "Autolinks: `ftp://` bare URL scheme not recognized by GFM extended autolink",
                1001 to "Footnotes: `![^1]` treated as failed image opener instead of `!` + footnote reference",
            )

        /** GFM extension known 1-char streaming-only failures (example -> one-line reason). */
        private val GFM_STREAMING_KNOWN_FAILURES: Map<Int, String> = emptyMap()

        private val GFM_SPEC_OPTIONS =
            MarkdownParserOptions(
                enableGfm = true,
                enableMath = false,
                enableMermaid = false,
                enableDetails = false,
                enableCitations = false,
            )

        private val GFM_FOOTNOTE_OPTIONS =
            MarkdownParserOptions(
                enableGfm = true,
                enableMath = false,
                enableMermaid = false,
                enableDetails = false,
                enableCitations = true,
            )
    }

    private data class SectionStats(
        var total: Int = 0,
        var skipped: Int = 0,
        var oneShotPassed: Int = 0,
        var streamedPassed: Int = 0,
    )

    private data class FailureDetail(
        val example: SpecExample,
        val expectedNorm: String,
        val actualNorm: String,
        val rawActual: String,
        val mode: String,
    )

    @Test
    fun htmlNormalizerMatchesCommonMarkHarnessSemantics() {
        assertEquals("<p>a b</p>", HtmlNormalizer.normalize("<p>a  \t\nb</p>"))
        assertEquals("<p>a b</p>", HtmlNormalizer.normalize("\n\t<p>\n\t\ta  b\t\t</p>\n\t"))
        assertEquals("<i>a b</i> ", HtmlNormalizer.normalize("<i>a  b</i> "))
        assertEquals("<br>", HtmlNormalizer.normalize("<br />"))
        assertEquals(
            "<a href=\"foo\" title=\"bar\">x</a>",
            HtmlNormalizer.normalize("<a title=\"bar\" HREF=\"foo\">x</a>"),
        )
        assertEquals(
            "<pre><code>  a\n  b\n</code></pre>",
            HtmlNormalizer.normalize("<pre><code>  a\n  b\n</code></pre>\n"),
        )
    }

    @Test
    fun commonMarkSpec0312Conformance() {
        val examples = SpecSuiteLoader.loadCommonMark()
        runSuite(
            suiteName = "CommonMark 0.31.2",
            examples = examples,
            optionsFor = { MarkdownParserOptions.CommonMark },
            rawHtmlSkips = COMMONMARK_RAW_HTML_SKIPS,
            knownOneShotFailures = COMMONMARK_KNOWN_FAILURES,
            knownStreamingFailures = COMMONMARK_STREAMING_KNOWN_FAILURES,
        )
    }

    @Test
    fun gfmExtensionsConformance() {
        val examples = SpecSuiteLoader.loadGfmExtensions()
        runSuite(
            suiteName = "GFM Extensions (cmark-gfm 0.29.0.gfm.14)",
            examples = examples,
            optionsFor = { ex ->
                if ("footnotes" in ex.extensions) GFM_FOOTNOTE_OPTIONS else GFM_SPEC_OPTIONS
            },
            rawHtmlSkips = GFM_RAW_HTML_SKIPS,
            knownOneShotFailures = GFM_KNOWN_FAILURES,
            knownStreamingFailures = GFM_STREAMING_KNOWN_FAILURES,
        )
    }

    private fun runSuite(
        suiteName: String,
        examples: List<SpecExample>,
        optionsFor: (SpecExample) -> MarkdownParserOptions,
        rawHtmlSkips: Map<Int, String>,
        knownOneShotFailures: Map<Int, String>,
        knownStreamingFailures: Map<Int, String>,
    ) {
        val sectionStats = LinkedHashMap<String, SectionStats>()
        val unexpectedOneShotFailures = ArrayList<FailureDetail>()
        val unexpectedOneShotPasses = ArrayList<SpecExample>()
        val unexpectedStreamFailures = ArrayList<FailureDetail>()
        val unexpectedStreamPasses = ArrayList<SpecExample>()
        val allOneShotFailures = ArrayList<FailureDetail>()
        val allStreamOnlyFailures = ArrayList<FailureDetail>()

        for (ex in examples) {
            val stats = sectionStats.getOrPut(ex.section) { SectionStats() }
            stats.total++

            if (ex.example in rawHtmlSkips) {
                stats.skipped++
                continue
            }

            val options = optionsFor(ex)
            val expectedNorm = HtmlNormalizer.normalize(ex.html)

            // 1. One-shot parse
            val oneShotDoc = MarkdownParser.parse(ex.markdown, options)
            val oneShotHtml = CommonMarkHtmlRenderer.render(oneShotDoc)
            val oneShotNorm = HtmlNormalizer.normalize(oneShotHtml)
            val oneShotOk = oneShotNorm == expectedNorm
            if (oneShotOk) {
                stats.oneShotPassed++
                if (ex.example in knownOneShotFailures) {
                    unexpectedOneShotPasses.add(ex)
                }
            } else {
                val detail = FailureDetail(ex, expectedNorm, oneShotNorm, oneShotHtml, "one-shot")
                allOneShotFailures.add(detail)
                if (ex.example !in knownOneShotFailures) {
                    unexpectedOneShotFailures.add(detail)
                }
            }

            // 2. 1-char streamed parse + finish()
            val streamedDoc = parseStreamedOneChar(ex.markdown, options)
            val streamedHtml = CommonMarkHtmlRenderer.render(streamedDoc)
            val streamedNorm = HtmlNormalizer.normalize(streamedHtml)
            val streamedOk = streamedNorm == expectedNorm && streamedDoc == oneShotDoc
            if (streamedOk) {
                stats.streamedPassed++
                if (ex.example in knownStreamingFailures) {
                    unexpectedStreamPasses.add(ex)
                }
            } else if (oneShotOk) {
                // Only count as a streaming-specific failure when one-shot passed (or AST diverged)
                val detail = FailureDetail(ex, expectedNorm, streamedNorm, streamedHtml, "streamed-1char")
                allStreamOnlyFailures.add(detail)
                if (ex.example !in knownStreamingFailures) {
                    unexpectedStreamFailures.add(detail)
                }
            } else if (streamedDoc != oneShotDoc) {
                // Even if one-shot failed, streaming must still match one-shot AST
                val detail = FailureDetail(ex, oneShotNorm, streamedNorm, streamedHtml, "stream-ast-drift")
                allStreamOnlyFailures.add(detail)
                if (ex.example !in knownStreamingFailures) {
                    unexpectedStreamFailures.add(detail)
                }
            }
        }

        // Print per-section report table
        val report = buildString {
            appendLine("=== $suiteName ===")
            appendLine(String.format("%-42s %5s %5s %9s %9s", "Section", "Total", "Skip", "OneShot", "Streamed"))
            appendLine("-".repeat(76))
            var sumTotal = 0
            var sumSkip = 0
            var sumOneShot = 0
            var sumStreamed = 0
            for ((section, st) in sectionStats) {
                val active = st.total - st.skipped
                appendLine(
                    String.format(
                        "%-42s %5d %5d %4d/%-4d %4d/%-4d",
                        section.take(42),
                        st.total,
                        st.skipped,
                        st.oneShotPassed,
                        active,
                        st.streamedPassed,
                        active,
                    )
                )
                sumTotal += st.total
                sumSkip += st.skipped
                sumOneShot += st.oneShotPassed
                sumStreamed += st.streamedPassed
            }
            val sumActive = sumTotal - sumSkip
            appendLine("-".repeat(76))
            appendLine(
                String.format(
                    "%-42s %5d %5d %4d/%-4d %4d/%-4d",
                    "TOTAL",
                    sumTotal,
                    sumSkip,
                    sumOneShot,
                    sumActive,
                    sumStreamed,
                    sumActive,
                )
            )
            appendLine("One-shot pass rate (non-skipped): $sumOneShot / $sumActive (${"%.1f".format(100.0 * sumOneShot / sumActive.coerceAtLeast(1))}%)")
            appendLine("Streamed pass rate (non-skipped): $sumStreamed / $sumActive (${"%.1f".format(100.0 * sumStreamed / sumActive.coerceAtLeast(1))}%)")
            appendLine("Raw HTML skipped: $sumSkip")
        }
        println(report)

        val problems = buildString {
            if (unexpectedOneShotFailures.isNotEmpty()) {
                appendLine("Unexpected one-shot failures (${unexpectedOneShotFailures.size}):")
                for (f in unexpectedOneShotFailures.take(40)) {
                    appendLine("  #${f.example.example} [${f.example.section}] md=${f.example.markdown.escapeDebug()}")
                    appendLine("    expected: ${f.expectedNorm.escapeDebug()}")
                    appendLine("    actual:   ${f.actualNorm.escapeDebug()}")
                }
                if (unexpectedOneShotFailures.size > 40) {
                    appendLine("  ... and ${unexpectedOneShotFailures.size - 40} more")
                }
            }
            if (unexpectedOneShotPasses.isNotEmpty()) {
                appendLine("Known one-shot failures now PASSING (${unexpectedOneShotPasses.size}) — remove from known-failures list:")
                for (ex in unexpectedOneShotPasses) {
                    appendLine("  #${ex.example} [${ex.section}]")
                }
            }
            if (unexpectedStreamFailures.isNotEmpty()) {
                appendLine("Unexpected 1-char streaming failures (${unexpectedStreamFailures.size}):")
                for (f in unexpectedStreamFailures.take(30)) {
                    appendLine("  #${f.example.example} [${f.example.section}] (${f.mode}) md=${f.example.markdown.escapeDebug()}")
                    appendLine("    expected: ${f.expectedNorm.escapeDebug()}")
                    appendLine("    actual:   ${f.actualNorm.escapeDebug()}")
                }
                if (unexpectedStreamFailures.size > 30) {
                    appendLine("  ... and ${unexpectedStreamFailures.size - 30} more")
                }
            }
            if (unexpectedStreamPasses.isNotEmpty()) {
                appendLine("Known streaming failures now PASSING (${unexpectedStreamPasses.size}) — remove from known-failures list:")
                for (ex in unexpectedStreamPasses) {
                    appendLine("  #${ex.example} [${ex.section}]")
                }
            }
        }

        if (problems.isNotEmpty()) {
            throw AssertionError("$suiteName conformance mismatch:\n$report\n$problems")
        }
    }

    private fun parseStreamedOneChar(
        markdown: String,
        options: MarkdownParserOptions,
    ): MarkdownDocument {
        val parser = IncrementalMarkdownParser(options = options, speculativeStreaming = true)
        var i = 0
        while (i < markdown.length) {
            parser.append(markdown.substring(i, i + 1))
            i++
        }
        parser.finish()
        return parser.toDocument()
    }

    private fun String.escapeDebug(): String =
        replace("\\", "\\\\")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
}
