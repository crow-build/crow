package crow.live

import kotlin.test.Test
import kotlin.test.assertEquals

/** `crow dev`'s compile errors, from a real session's log: located, once each, one line each. */
class DiagnosticSummaryTest {
    private fun error(file: String?, line: Int, column: Int, message: String) =
        CompileDiagnostic("error", file, line, column, message)

    @Test
    fun eachDistinctErrorOnceWithItsLocationAndCandidateListsCounted() {
        val conflict = "Conflicting declarations:\nval Ink: Int"
        val ambiguity =
            "Overload resolution ambiguity between candidates:\nval Ink: Int\nval Ink: Int"
        val doubleSp =
            """
            None of the following candidates is applicable:

            val Int.sp: Sp:
              Candidate 'val Int.sp: Sp' is inapplicable because of a receiver type mismatch.

            val Float.sp: Sp:
              Candidate 'val Float.sp: Sp' is inapplicable because of a receiver type mismatch.
            """
                .trimIndent()
        val diagnostics =
            listOf(
                error("TaskRow.kt", 6, 20, conflict),
                error("Palette.kt", 6, 20, conflict),
                error("AddTaskBar.kt", 12, 9, ambiguity),
                error("AddTaskBar.kt", 12, 9, ambiguity), // reported twice by Kotlin
                error("EmptyState.kt", 30, 32, doubleSp),
                CompileDiagnostic("warning", "App.kt", 3, 1, "Parameter 'x' is never used"),
            )
        assertEquals(
            """
            didn't compile (4 errors)
              AddTaskBar.kt:12:9  Overload resolution ambiguity between candidates (2 candidates)
              EmptyState.kt:30:32  None of the following candidates is applicable (2 candidates, first: receiver type mismatch)
              Palette.kt:6:20  Conflicting declarations: val Ink: Int
              TaskRow.kt:6:20  Conflicting declarations: val Ink: Int
            """
                .trimIndent(),
            errorSummary(diagnostics),
        )
    }

    @Test
    fun aLongListEndsWithACountAndALocationlessErrorStillShows() {
        val many = (1..12).map { error("Big.kt", it, 1, "Unresolved reference 'Box'.") }
        val summary = errorSummary(many + error(null, 0, 0, "Could not load module"), maxErrors = 3)
        assertEquals(
            """
            didn't compile (13 errors)
              Big.kt:1:1  Unresolved reference 'Box'.
              Big.kt:2:1  Unresolved reference 'Box'.
              Big.kt:3:1  Unresolved reference 'Box'.
              ...and 10 more
            """
                .trimIndent(),
            summary,
        )
        assertEquals(
            "didn't compile (1 error)\n  Could not load module",
            errorSummary(listOf(error(null, 0, 0, "Could not load module"))),
        )
    }
}
