package crow.app.gradle

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrowIdeSetupTest {
    @Test
    fun doesNothingOnHeadlessCiWithoutIdeaDirectory() {
        val root = Files.createTempDirectory("crow-ide-ci").toFile()
        try {
            ensureCrowIdeConfig(root, isIdeSync = false)
            assertFalse(File(root, ".idea").exists())
            assertFalse(File(root, ".editorconfig").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun regeneratesInspectionProfileAndEditorConfigAfterDeletingIdeaFolder() {
        val root = Files.createTempDirectory("crow-ide-sync").toFile()
        try {
            ensureCrowIdeConfig(root, isIdeSync = true)
            val profile = File(root, ".idea/inspectionProfiles/Project_Default.xml")
            val settings = File(root, ".idea/inspectionProfiles/profiles_settings.xml")
            val editorConfig = File(root, ".editorconfig")
            assertTrue(profile.isFile)
            assertTrue(settings.isFile)
            assertTrue(editorConfig.isFile)
            assertTrue("""class="FunctionName" enabled="false"""" in profile.readText())
            assertTrue("""name="USE_PROJECT_PROFILE" value="true"""" in settings.readText())
            // Kotlin must match `crow format` (ktfmt --kotlinlang-style), or the IDE's reformat
            // fails `crow format --check`.
            val kotlin =
                editorConfig.readText().substringAfter("[*.{kt,kts}]").substringBefore("\n[")
            val expected = listOf("indent_size = 4", "ij_continuation_indent_size = 4")
            for (line in expected + "max_line_length = 100") {
                assertTrue(line in kotlin.lines(), "missing '$line' in:\n$kotlin")
            }
            assertTrue(
                "ktlint_function_naming_ignore_when_annotated_with = Ui" in editorConfig.readText()
            )

            // Simulate user deleting .idea/ and re-syncing: inspection profiles regenerate cleanly.
            File(root, ".idea").deleteRecursively()
            ensureCrowIdeConfig(root, isIdeSync = true)
            assertTrue(profile.isFile)
            assertTrue(settings.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun mergesNonDestructivelyIntoExistingProfileAndPreservesUserOverrides() {
        val root = Files.createTempDirectory("crow-ide-merge").toFile()
        try {
            val profilesDir = File(root, ".idea/inspectionProfiles").apply { mkdirs() }
            val profile = File(profilesDir, "Project_Default.xml")
            profile.writeText(
                """<component name="InspectionProjectProfileManager">
  <profile version="1.0">
    <option name="myName" value="Project Default" />
    <inspection_tool class="UnusedSymbol" enabled="false" level="WARNING" enabled_by_default="false" />
  </profile>
</component>
"""
            )
            val customEditorConfig = File(root, ".editorconfig")
            customEditorConfig.writeText("root = true\n[*]\nindent_size = 4\n")

            ensureCrowIdeConfig(root, isIdeSync = false)
            val merged = profile.readText()
            assertTrue("""class="UnusedSymbol"""" in merged, merged)
            assertTrue("""class="FunctionName" enabled="false"""" in merged, merged)
            // Existing .editorconfig is never overwritten.
            assertEquals("root = true\n[*]\nindent_size = 4\n", customEditorConfig.readText())

            // If user explicitly re-enables FunctionName, crow.app respects their choice.
            val userChoice =
                merged.replace(
                    """enabled="false" level="WEAK WARNING"""",
                    """enabled="true" level="WEAK WARNING"""",
                )
            profile.writeText(userChoice)
            ensureCrowIdeConfig(root, isIdeSync = true)
            assertEquals(userChoice, profile.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
