package crow.app.gradle

import com.android.build.api.dsl.ApplicationExtension
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.GradleException
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder

class CrowReleaseSigningTest {

    @Test
    fun relativeStoreFileResolvesAgainstProjectDirFromEnvAndProperties() {
        val dir = Files.createTempDirectory("crow-signing-paths-").toFile()
        try {
            val fromEnv =
                assertIs<ReleaseSigningResolution.Configured>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup =
                            mapOf(
                                "CROW_RELEASE_STORE_FILE" to "keys/release.keystore",
                                "CROW_RELEASE_STORE_PASSWORD" to "env-store-pass",
                                "CROW_RELEASE_KEY_ALIAS" to " release-key ",
                                "CROW_RELEASE_KEY_PASSWORD" to "env-key-pass",
                            )::get,
                        propertiesText = null,
                    )
                )
            assertEquals(
                File(dir, "keys/release.keystore").absoluteFile.normalize(),
                fromEnv.storeFile,
            )
            assertEquals("env-store-pass", fromEnv.storePassword)
            assertEquals("release-key", fromEnv.keyAlias)
            assertEquals("env-key-pass", fromEnv.keyPassword)

            val fromProps =
                assertIs<ReleaseSigningResolution.Configured>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = { null },
                        propertiesText =
                            """
                            storeFile=upload.keystore
                            storePassword=props-store-pass
                            keyAlias=upload
                            keyPassword=props-key-pass
                            """
                                .trimIndent(),
                    )
                )
            assertEquals(File(dir, "upload.keystore").absoluteFile.normalize(), fromProps.storeFile)
            assertEquals("props-store-pass", fromProps.storePassword)
            assertEquals("upload", fromProps.keyAlias)
            assertEquals("props-key-pass", fromProps.keyPassword)

            val absolutePath = File(dir, "outside/abs.keystore").absoluteFile
            val fromAbsolute =
                assertIs<ReleaseSigningResolution.Configured>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = { null },
                        propertiesText =
                            """
                        storeFile=${absolutePath.path}
                        storePassword=p1
                        keyAlias=a1
                        keyPassword=p2
                    """
                                .trimIndent(),
                    )
                )
            assertEquals(absolutePath.normalize(), fromAbsolute.storeFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun environmentVariablesOverridePropertiesFilePerField() {
        val dir = Files.createTempDirectory("crow-signing-precedence-").toFile()
        try {
            val propsText =
                """
                storeFile=/from/props.keystore
                storePassword=props-store-pass
                keyAlias=props-alias
                keyPassword=props-key-pass
                """
                    .trimIndent()
            val env =
                mapOf(
                    "CROW_RELEASE_STORE_FILE" to "/from/env.keystore",
                    "CROW_RELEASE_KEY_PASSWORD" to "env-key-pass",
                )
            val resolved =
                assertIs<ReleaseSigningResolution.Configured>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = env::get,
                        propertiesText = propsText,
                    )
                )
            assertEquals(File("/from/env.keystore"), resolved.storeFile)
            assertEquals("props-store-pass", resolved.storePassword)
            assertEquals("props-alias", resolved.keyAlias)
            assertEquals("env-key-pass", resolved.keyPassword)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingCredentialsReportEnvAndPropertyKeysWithoutLeakingSecrets() {
        val dir = Files.createTempDirectory("crow-signing-missing-").toFile()
        try {
            val allMissing =
                assertIs<ReleaseSigningResolution.Missing>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = { null },
                        propertiesText = null,
                    )
                )
            assertEquals(ReleaseSigningField.entries, allMissing.missingFields)
            val fullMsg = allMissing.errorMessage
            assertTrue(":apps:showcase" in fullMsg, fullMsg)
            assertTrue("debug keystore" in fullMsg, fullMsg)
            for (field in ReleaseSigningField.entries) {
                assertTrue(field.envVar in fullMsg, "Expected ${field.envVar} in:\n$fullMsg")
                assertTrue(
                    field.propertyKey in fullMsg,
                    "Expected ${field.propertyKey} in:\n$fullMsg",
                )
            }
            assertTrue("keystore.properties" in fullMsg, fullMsg)
            assertTrue("storeFile=/path/to/release.keystore" in fullMsg, fullMsg)

            val partialProps =
                """
                storeFile=/tmp/test.keystore
                storePassword=DO_NOT_LEAK_ME
                keyAlias=release
                keyPassword=   
                """
                    .trimIndent()
            val partialMissing =
                assertIs<ReleaseSigningResolution.Missing>(
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = { null },
                        propertiesText = partialProps,
                    )
                )
            assertEquals(listOf(ReleaseSigningField.KeyPassword), partialMissing.missingFields)
            assertTrue(
                "CROW_RELEASE_KEY_PASSWORD" in partialMissing.errorMessage,
                partialMissing.errorMessage,
            )
            assertTrue("keyPassword" in partialMissing.errorMessage, partialMissing.errorMessage)
            assertFalse(
                "CROW_RELEASE_STORE_FILE" in partialMissing.errorMessage,
                partialMissing.errorMessage,
            )
            assertFalse(
                "storeFile=/path/to/release.keystore" in partialMissing.errorMessage,
                partialMissing.errorMessage,
            )
            assertFalse(
                "DO_NOT_LEAK_ME" in partialMissing.errorMessage,
                "Must never leak passwords",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun malformedPropertiesFileFailsClearly() {
        val dir = Files.createTempDirectory("crow-signing-malformed-").toFile()
        try {
            val err =
                assertFailsWith<GradleException> {
                    resolveReleaseSigning(
                        projectPath = ":apps:showcase",
                        projectDir = dir,
                        envLookup = { null },
                        propertiesText = "storeFile=\\uZZZZ\n",
                    )
                }
            assertTrue("keystore.properties" in err.message.orEmpty(), err.message)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestAppEnablesR8DefaultsAndWiresManifestProguardFiles() {
        val dir = Files.createTempDirectory("crow-plugin-release-r8-").toFile()
        try {
            File(dir, "proguard-rules.pro").writeText("# app keep rules\n")
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "r8-app",
                      "package": "com.example.r8app",
                      "android": {
                        "proguardFiles": ["proguard-rules.pro"]
                      }
                    }
                    """
                        .trimIndent()
                )
            val project = ProjectBuilder.builder().withProjectDir(dir).withName("r8-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val release =
                project.extensions
                    .getByType(ApplicationExtension::class.java)
                    .buildTypes
                    .getByName("release")
            assertTrue(
                release.isMinifyEnabled,
                "Manifest apps must enable R8 minification on release by default",
            )
            assertTrue(
                release.isShrinkResources,
                "Manifest apps must enable resource shrinking on release by default",
            )
            assertTrue(
                release.proguardFiles.any { it.name.startsWith("proguard-android-optimize.txt") },
                "Expected proguard-android-optimize.txt in release proguardFiles: ${release.proguardFiles}",
            )
            assertTrue(
                release.proguardFiles.any {
                    it.canonicalFile == File(dir, "proguard-rules.pro").canonicalFile
                },
                "Expected manifest android.proguardFiles in release proguardFiles: ${release.proguardFiles}",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestAppAllowsBuildScriptToOverrideR8Defaults() {
        val dir = Files.createTempDirectory("crow-plugin-release-override-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "override-app",
                      "package": "com.example.overrideapp"
                    }
                    """
                        .trimIndent()
                )
            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("override-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            project.extensions.getByType(ApplicationExtension::class.java).buildTypes.getByName(
                "release"
            ) {
                isMinifyEnabled = false
                isShrinkResources = false
            }
            (project as ProjectInternal).evaluate()

            val release =
                project.extensions
                    .getByType(ApplicationExtension::class.java)
                    .buildTypes
                    .getByName("release")
            assertFalse(release.isMinifyEnabled)
            assertFalse(release.isShrinkResources)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestAppNeverFallsBackToDebugSigningAndWiresGuardToReleasePackaging() {
        val dir = Files.createTempDirectory("crow-plugin-signing-absent-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "nosign-app",
                      "package": "com.example.nosign"
                    }
                    """
                        .trimIndent()
                )
            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("nosign-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val release =
                project.extensions
                    .getByType(ApplicationExtension::class.java)
                    .buildTypes
                    .getByName("release")
            assertNull(
                release.signingConfig,
                "Release build must never silently fall back to debug signing",
            )

            val verifyTask =
                project.tasks
                    .named(
                        VERIFY_RELEASE_SIGNING_TASK_NAME,
                        VerifyCrowReleaseSigningTask::class.java,
                    )
                    .get()
            val err = assertFailsWith<GradleException> { verifyTask.verify() }
            val msg = err.message.orEmpty()
            for (field in ReleaseSigningField.entries) {
                assertTrue(field.envVar in msg, msg)
                assertTrue(field.propertyKey in msg, msg)
            }
            assertTrue("keystore.properties" in msg, msg)

            for (taskName in releaseSigningGuardedTaskNames("Release")) {
                val task = project.tasks.findByName(taskName)
                assertNotNull(
                    task,
                    "Expected guarded AGP task '$taskName' to exist without a signingConfig",
                )
                assertTrue(
                    verifyTask in task.taskDependencies.getDependencies(task),
                    "Expected '$taskName' to depend on $VERIFY_RELEASE_SIGNING_TASK_NAME",
                )
            }

            val debugAssemble = project.tasks.findByName("assembleDebug")
            assertNotNull(debugAssemble)
            assertFalse(
                verifyTask in debugAssemble.taskDependencies.getDependencies(debugAssemble),
                "assembleDebug must not depend on release signing verification",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestAppConfiguresSigningFromKeystorePropertiesAndVerifiesKeystoreFileExistence() {
        val dir = Files.createTempDirectory("crow-plugin-signing-props-").toFile()
        try {
            val keystoreFile = File(dir, "upload.keystore")
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "signed-app",
                      "package": "com.example.signed"
                    }
                    """
                        .trimIndent()
                )
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=upload.keystore
                    storePassword=test-store-pass
                    keyAlias=upload
                    keyPassword=test-key-pass
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("signed-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val signing =
                project.extensions
                    .getByType(ApplicationExtension::class.java)
                    .buildTypes
                    .getByName("release")
                    .signingConfig
            assertNotNull(
                signing,
                "Expected release signingConfig to be wired from keystore.properties",
            )
            assertEquals(CROW_RELEASE_SIGNING_CONFIG_NAME, signing.name)
            assertEquals(keystoreFile.canonicalFile, signing.storeFile?.canonicalFile)
            assertEquals("test-store-pass", signing.storePassword)
            assertEquals("upload", signing.keyAlias)
            assertEquals("test-key-pass", signing.keyPassword)

            val verifyTask =
                project.tasks
                    .named(
                        VERIFY_RELEASE_SIGNING_TASK_NAME,
                        VerifyCrowReleaseSigningTask::class.java,
                    )
                    .get()
            val bundleTask = project.tasks.getByName("bundleRelease")
            assertTrue(
                verifyTask in bundleTask.taskDependencies.getDependencies(bundleTask),
                "bundleRelease must still run $VERIFY_RELEASE_SIGNING_TASK_NAME to verify keystore file existence",
            )

            val missingErr = assertFailsWith<GradleException> { verifyTask.verify() }
            assertTrue(keystoreFile.name in missingErr.message.orEmpty(), missingErr.message)

            keystoreFile.writeText("placeholder-keystore-bytes")
            verifyTask.verify()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestAppStaysOutWhenBuildScriptSetsReleaseSigningConfig() {
        val dir = Files.createTempDirectory("crow-plugin-signing-custom-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "custom-sign-app",
                      "package": "com.example.customsign"
                    }
                    """
                        .trimIndent()
                )
            // Even when keystore.properties exists, an explicit build-script signingConfig must
            // win.
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=ignored.keystore
                    storePassword=ignored-pass
                    keyAlias=ignored
                    keyPassword=ignored-pass
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("custom-sign-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            val android = project.extensions.getByType(ApplicationExtension::class.java)
            val customSigning =
                android.signingConfigs.create("customRelease") {
                    storeFile = File(dir, "custom.keystore")
                    storePassword = "custom-store-password"
                    keyAlias = "custom-alias"
                    keyPassword = "custom-key-password"
                }
            android.buildTypes.getByName("release").signingConfig = customSigning
            (project as ProjectInternal).evaluate()

            val activeSigning = android.buildTypes.getByName("release").signingConfig
            assertNotNull(activeSigning)
            assertEquals("customRelease", activeSigning.name)
            assertEquals("custom-alias", activeSigning.keyAlias)

            val verifyTask = project.tasks.findByName(VERIFY_RELEASE_SIGNING_TASK_NAME)
            for (taskName in listOf("bundleRelease", "assembleRelease")) {
                val task = project.tasks.getByName(taskName)
                assertFalse(
                    verifyTask != null && verifyTask in task.taskDependencies.getDependencies(task),
                    "Expected '$taskName' to have no Crow signing guard when build script owns release.signingConfig",
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun manifestLessAppReleaseSigningIsUntouched() {
        val dir = Files.createTempDirectory("crow-plugin-legacy-").toFile()
        try {
            File(dir, "keystore.properties")
                .writeText(
                    """
                    storeFile=ignored.keystore
                    storePassword=ignored-pass
                    keyAlias=ignored
                    keyPassword=ignored-pass
                    """
                        .trimIndent()
                )
            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("legacy-app").build()
            project.plugins.apply("com.android.application")
            project.plugins.apply(CrowAppPlugin::class.java)
            val android = project.extensions.getByType(ApplicationExtension::class.java)
            android.namespace = "com.example.legacy"
            android.compileSdk = 36
            (project as ProjectInternal).evaluate()

            val release = android.buildTypes.getByName("release")
            assertNull(
                release.signingConfig,
                "Legacy manifest-less apps must not have signing configured by Crow",
            )
            assertFalse(
                release.isMinifyEnabled,
                "Legacy manifest-less apps must not have R8 enabled by Crow",
            )
            assertNull(
                project.tasks.findByName(VERIFY_RELEASE_SIGNING_TASK_NAME),
                "Legacy manifest-less apps must not register $VERIFY_RELEASE_SIGNING_TASK_NAME",
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
