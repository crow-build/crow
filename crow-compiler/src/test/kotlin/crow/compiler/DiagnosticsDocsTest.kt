package crow.compiler

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies that every `CRxxxx` diagnostic defined in `CrowFirCheckers.kt` and
 * `CrowInjectErrors.kt` has a dedicated section in `site/content/docs/reference/diagnostics.mdx`.
 */
class DiagnosticsDocsTest {

    private val codeDefRegex = Regex("""\bval\s+(CR\d{4})_[A-Z0-9_]+\b""")
    private val headingRegex = Regex("""(?m)^#{2,3}\s+(CR\d{4})\b""")

    @Test
    fun everyDefinedCompilerDiagnosticCodeIsDocumentedInReferencePage() {
        val firCheckers = File("src/main/kotlin/crow/compiler/fir/CrowFirCheckers.kt")
        val injectErrors = File("src/main/kotlin/crow/compiler/inject/CrowInjectErrors.kt")
        val docsFile = File("../site/content/docs/reference/diagnostics.mdx")

        assertTrue(firCheckers.isFile, "Missing ${firCheckers.canonicalPath}")
        assertTrue(injectErrors.isFile, "Missing ${injectErrors.canonicalPath}")
        assertTrue(docsFile.isFile, "Missing ${docsFile.canonicalPath}")

        val definedCodes =
            (codeDefRegex.findAll(firCheckers.readText()) +
                    codeDefRegex.findAll(injectErrors.readText()))
                .map { it.groupValues[1] }
                .toSortedSet()
        assertTrue(definedCodes.isNotEmpty(), "Expected to find CRxxxx definitions in compiler sources")

        val documentedCodes =
            headingRegex.findAll(docsFile.readText()).map { it.groupValues[1] }.toSortedSet()

        val missing = definedCodes - documentedCodes
        assertEquals(
            emptySet(),
            missing,
            "site/content/docs/reference/diagnostics.mdx is missing diagnostic sections for: $missing",
        )

        val stale = documentedCodes - definedCodes
        assertEquals(
            emptySet(),
            stale,
            "site/content/docs/reference/diagnostics.mdx documents unknown diagnostic codes: $stale",
        )
    }
}
