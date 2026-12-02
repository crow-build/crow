package crow.build.manifest

import crow.codegen.CrowVersion
import crow.codegen.manifest.CrowToolchainConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.kotlin.config.KotlinCompilerVersion

/**
 * Crow's K2 compiler plugin works with one exact Kotlin compiler. The pin is generated from
 * `gradle/libs.versions.toml` into [CrowVersion.KOTLIN]; the Gradle plugin's version guard, the
 * manifest default and `crow new`'s `kotlin-test` all read it, so they must name the compiler that
 * `crow-build` actually runs.
 */
class KotlinPinTest {
    @Test
    fun thePinIsTheKotlinCompilerCrowBuildRuns() {
        assertEquals(KotlinCompilerVersion.VERSION, CrowVersion.KOTLIN)
    }

    @Test
    fun aManifestWithoutAKotlinKeyGetsThePin() {
        assertEquals(CrowVersion.KOTLIN, CrowToolchainConfig().kotlinVersion)
    }
}
