package crow.codegen.lint

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrowLinterTest {

    @Test
    fun cl1001FlagsCrossFeatureInternalImportAndAllowsSameFeatureAndPublicSurface() {
        val sources =
            listOf(
                LintSource(
                    path = "src/main/kotlin/com/example/app/chat/internal/TurnRunner.kt",
                    text =
                        """
                        package com.example.app.chat.internal
                        class TurnRunner
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/chat/ChatScreen.kt",
                    text =
                        """
                        package com.example.app.chat
                        import com.example.app.chat.internal.TurnRunner
                        import com.example.app.threads.ThreadsScreen
                        import kotlinx.coroutines.internal.LockFreeLinkedListNode
                        class ChatScreen
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/threads/ThreadsScreen.kt",
                    text =
                        """
                        package com.example.app.threads
                        import com.example.app.chat.internal.TurnRunner
                        class ThreadsScreen
                        """
                            .trimIndent(),
                ),
            )

        val result = CrowLinter.lint(sources, LintOptions(rootPackage = "com.example.app"))
        assertEquals(3, result.filesScanned)
        assertEquals(1, result.findings.size, result.findings.toString())
        val f = result.findings.single()
        assertEquals(CrowLinter.RULE_FEATURE_BOUNDARY, f.rule)
        assertEquals(LintSeverity.ERROR, f.severity)
        assertEquals("src/main/kotlin/com/example/app/threads/ThreadsScreen.kt", f.file)
        assertEquals(2, f.line)
    }

    @Test
    fun cl1002FlagsLowLevelBackendImportsInUiFilesOnly() {
        val sources =
            listOf(
                LintSource(
                    path = "src/main/kotlin/com/example/app/home/HomeScreen.kt",
                    text =
                        """
                        package com.example.app.home
                        import crow.runtime.Ui
                        import java.net.HttpURLConnection
                        import okhttp3.OkHttpClient
                        import java.sql.DriverManager
                        import android.database.sqlite.SQLiteDatabase

                        @Ui fun HomeScreen() {}
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/data/NetworkRepo.kt",
                    text =
                        """
                        package com.example.app.data
                        import java.net.HttpURLConnection
                        import okhttp3.OkHttpClient
                        // Note: mentions "@Ui" in a comment and string, not a real annotation.
                        val doc = "@Ui"
                        class NetworkRepo
                        """
                            .trimIndent(),
                ),
            )

        val result = CrowLinter.lint(sources)
        assertEquals(4, result.findings.size, result.findings.toString())
        assertTrue(result.findings.all { it.rule == CrowLinter.RULE_UI_BACKEND_SEPARATION })
        assertTrue(result.findings.all { it.severity == LintSeverity.ERROR })
        assertTrue(result.findings.all { it.file.endsWith("HomeScreen.kt") })
    }

    @Test
    fun cl1003FlagsUiAndAndroidImportsInDataStateModelPackages() {
        val sources =
            listOf(
                LintSource(
                    path = "src/main/kotlin/com/example/app/data/Repo.kt",
                    text =
                        """
                        package com.example.app.data
                        import android.content.Context
                        import crow.ui.Modifier
                        class Repo
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/chat/state/ChatState.kt",
                    text =
                        """
                        package com.example.app.chat.state
                        import crow.lens.Button
                        import crow.material3.ColorScheme
                        class ChatState
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/model/User.kt",
                    text =
                        """
                        package com.example.app.model
                        import crow.signals.Signal
                        data class User(val name: String)
                        """
                            .trimIndent(),
                ),
                LintSource(
                    path = "src/main/kotlin/com/example/app/state/UiHelperInStatePkg.kt",
                    text =
                        """
                        package com.example.app.state
                        import crow.runtime.Ui
                        import crow.ui.Text
                        // Has @Ui, so not treated as pure state/data file by CL1003.
                        @Ui fun DebugView() {}
                        """
                            .trimIndent(),
                ),
            )

        val result = CrowLinter.lint(sources)
        assertEquals(4, result.findings.size, result.findings.toString())
        assertTrue(result.findings.all { it.rule == CrowLinter.RULE_STATE_DATA_PURITY })
        assertTrue(result.findings.all { it.severity == LintSeverity.ERROR })
    }

    @Test
    fun cl1004WarnsOnLargeFilesAsWarningOnly() {
        val bigText = buildString {
            appendLine("package com.example.app.home")
            repeat(605) { appendLine("val v$it = $it") }
        }
        val smallText = "package com.example.app.home\nval ok = 1\n"
        val result =
            CrowLinter.lint(
                listOf(
                    LintSource("Big.kt", bigText),
                    LintSource("Small.kt", smallText),
                ),
                LintOptions(maxLines = 600),
            )
        assertFalse(result.hasErrors)
        assertEquals(0, result.errorCount)
        assertEquals(1, result.warningCount)
        val f = result.findings.single()
        assertEquals(CrowLinter.RULE_FILE_SIZE, f.rule)
        assertEquals(LintSeverity.WARNING, f.severity)
        assertEquals("Big.kt", f.file)
    }

    @Test
    fun disableCommentsSuppressLineAndFileFindings() {
        val bigSuppressed = buildString {
            appendLine("// crow-lint:disable CL1004")
            appendLine("package com.example.app.home")
            repeat(700) { appendLine("val v$it = $it") }
        }
        val suppressedImports =
            LintSource(
                path = "src/main/kotlin/com/example/app/data/Suppressed.kt",
                text =
                    """
                    package com.example.app.data
                    // crow-lint:disable CL1003
                    import android.content.Context
                    import crow.ui.Modifier // crow-lint:disable CL1003
                    import com.example.app.chat.internal.Secret // crow-lint:disable CL1001
                    class Suppressed
                    """
                        .trimIndent(),
            )
        val result =
            CrowLinter.lint(
                listOf(LintSource("BigSuppressed.kt", bigSuppressed), suppressedImports),
                LintOptions(maxLines = 600, rootPackage = "com.example.app"),
            )
        assertEquals(emptyList(), result.findings)
    }
}
