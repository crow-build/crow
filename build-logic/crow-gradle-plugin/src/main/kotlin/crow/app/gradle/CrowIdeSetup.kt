package crow.app.gradle

import java.io.File

private const val FUNCTION_NAME_TOOL =
    """    <inspection_tool class="FunctionName" enabled="false" level="WEAK WARNING" enabled_by_default="false" />"""

private val DEFAULT_PROJECT_PROFILE =
    """<component name="InspectionProjectProfileManager">
  <profile version="1.0">
    <option name="myName" value="Project Default" />
    <!-- Managed by crow.app: Kotlin's built-in FunctionName inspection hardcodes @Composable; suppress it for PascalCase @Ui functions. -->
$FUNCTION_NAME_TOOL
  </profile>
</component>
"""

private val DEFAULT_PROFILES_SETTINGS =
    """<component name="InspectionProjectProfileManager">
  <settings>
    <option name="PROJECT_PROFILE" value="Project Default" />
    <option name="USE_PROJECT_PROFILE" value="true" />
    <version value="1.0" />
  </settings>
</component>
"""

private val DEFAULT_EDITORCONFIG =
    """root = true

[*]
charset = utf-8
end_of_line = lf
indent_style = space
indent_size = 2
tab_width = 2
trim_trailing_whitespace = true
insert_final_newline = true
ij_continuation_indent_size = 2

[*.{kt,kts}]
indent_size = 4
continuation_indent_size = 4
ij_continuation_indent_size = 4
max_line_length = 100
ij_kotlin_code_style_defaults = KOTLIN_OFFICIAL
ktlint_function_naming_ignore_when_annotated_with = Ui

[*.xml]
indent_size = 2
ij_continuation_indent_size = 2
"""

/**
 * Ensures IntelliJ / Android Studio recognizes Crow's PascalCase `@Ui` component naming and the
 * Kotlin layout `crow format` writes (ktfmt's Kotlin style: 4-space indent, 100 columns)
 * automatically — even after `.idea/` is deleted and re-synced.
 *
 * - No-op on headless CI builds where neither `.idea/` exists nor `idea.sync.active=true` is set.
 * - Non-destructive: merges `FunctionName` into an existing `Project_Default.xml` without touching
 *   other inspections, respects any explicit user `FunctionName` entry, and never overwrites an
 *   existing `.editorconfig`.
 */
public fun ensureCrowIdeConfig(rootDir: File, isIdeSync: Boolean) {
    val ideaDir = File(rootDir, ".idea")
    if (!isIdeSync && !ideaDir.isDirectory) return

    val profilesDir = File(ideaDir, "inspectionProfiles")
    profilesDir.mkdirs()

    val profileFile = File(profilesDir, "Project_Default.xml")
    if (!profileFile.isFile) {
        profileFile.writeText(DEFAULT_PROJECT_PROFILE)
    } else {
        val current = profileFile.readText()
        if (!Regex("""class\s*=\s*"FunctionName"""").containsMatchIn(current)) {
            val closeIdx = current.lastIndexOf("</profile>")
            if (closeIdx >= 0) {
                val updated =
                    current.substring(0, closeIdx) +
                        FUNCTION_NAME_TOOL +
                        "\n" +
                        current.substring(closeIdx)
                profileFile.writeText(updated)
            }
        }
    }

    val settingsFile = File(profilesDir, "profiles_settings.xml")
    if (!settingsFile.isFile) {
        settingsFile.writeText(DEFAULT_PROFILES_SETTINGS)
    }

    val editorConfig = File(rootDir, ".editorconfig")
    if (!editorConfig.isFile) {
        editorConfig.writeText(DEFAULT_EDITORCONFIG)
    }
}
