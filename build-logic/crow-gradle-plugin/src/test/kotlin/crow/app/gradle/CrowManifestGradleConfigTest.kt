package crow.app.gradle

import com.android.build.api.dsl.ApplicationExtension
import crow.codegen.app.CrowBackupResources
import crow.codegen.app.CrowShortcutsResources
import crow.codegen.app.CrowThemeConfig
import crow.codegen.app.CrowThemeResources
import crow.codegen.manifest.AndroidBackupConfig
import crow.codegen.manifest.AndroidShortcutConfig
import crow.codegen.manifest.ManifestLoader
import crow.routes.gradle.RoutesExtension
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.gradle.api.GradleException
import org.gradle.api.JavaVersion
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder

class CrowManifestGradleConfigTest {
    @Test
    fun mapsManifestFieldsDependenciesCompilerPluginAndRoutesInRepoAndOutsideRepo() {
        val dir = Files.createTempDirectory("crow-manifest-plan-").toFile()
        try {
            val manifestFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "demo-app",
                          "package": "com.example.demo",
                          "crow": {
                            "version": "0.2.0",
                            "jvmTarget": 17,
                            "routes": true
                          },
                          "android": {
                            "applicationId": "com.example.demo.app",
                            "minSdk": 28,
                            "targetSdk": 36,
                            "compileSdk": "37.2",
                            "versionCode": 7,
                            "versionName": "1.4.0",
                            "permissions": [
                              "android.permission.INTERNET",
                              "android.permission.CAMERA"
                            ]
                          },
                          "routes": {
                            "enabled": true,
                            "dir": "src/main/routes",
                            "package": "com.example.demo.routes"
                          },
                          "dependencies": {
                            "crow-ui": "bom",
                            "crow-symbols": "bom",
                            "org.jetbrains.kotlinx:kotlinx-coroutines-core": {
                              "version": "1.11.0",
                              "excludes": ["org.jetbrains:annotations"]
                            },
                            "shared": { "path": "../shared" }
                          },
                          "testDependencies": {
                            "crow-ui-test": "bom"
                          }
                        }
                        """
                            .trimIndent()
                    )
                }
            val loaded = ManifestLoader.loadFile(manifestFile)

            // 1. Inside Crow repository: "bom" resolves to sibling :crow-* projects and
            // :crow-compiler.
            val inRepoPlan =
                buildManifestGradlePlan(
                    loaded = loaded,
                    hasSiblingProject = {
                        it in setOf(":crow-ui", ":crow-symbols", ":crow-ui-test", ":crow-compiler")
                    },
                )
            assertEquals("crow.jsonc", inRepoPlan.manifestFileName)
            assertEquals("com.example.demo", inRepoPlan.namespace)
            assertEquals("com.example.demo.app", inRepoPlan.applicationId)
            assertEquals(37, inRepoPlan.compileSdk)
            assertEquals(2, inRepoPlan.compileSdkMinor)
            assertEquals(28, inRepoPlan.minSdk)
            assertEquals(36, inRepoPlan.targetSdk)
            assertEquals(7, inRepoPlan.versionCode)
            assertEquals("1.4.0", inRepoPlan.versionName)
            assertEquals(17, inRepoPlan.jvmTarget)
            assertEquals(
                listOf("android.permission.INTERNET", "android.permission.CAMERA"),
                inRepoPlan.permissions,
            )
            assertTrue(inRepoPlan.routesEnabled)
            assertTrue(inRepoPlan.routesExplicitInManifest)
            assertEquals("src/main/routes", inRepoPlan.routesDir)
            assertEquals("com.example.demo.routes", inRepoPlan.routesPackageName)
            assertTrue(inRepoPlan.subsetSymbolFonts)
            assertEquals(
                ResolvedCompilerPlugin.SiblingProject(":crow-compiler"),
                inRepoPlan.compilerPlugin,
            )
            assertEquals(
                listOf(
                    ResolvedGradleDependency.SiblingProject(":crow-ui", "build.crow:crow-ui"),
                    ResolvedGradleDependency.SiblingProject(
                        ":crow-symbols",
                        "build.crow:crow-symbols",
                    ),
                    ResolvedGradleDependency.External(
                        notation = "org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0",
                        coordinate = "org.jetbrains.kotlinx:kotlinx-coroutines-core",
                        excludes = listOf("org.jetbrains:annotations"),
                    ),
                    ResolvedGradleDependency.LocalProjectPath("../shared", "shared"),
                ),
                inRepoPlan.implementationDependencies,
            )
            assertEquals(
                listOf(
                    ResolvedGradleDependency.SiblingProject(
                        ":crow-ui-test",
                        "build.crow:crow-ui-test",
                    )
                ),
                inRepoPlan.testDependencies,
            )

            // 2. Outside Crow repository: "bom" resolves to BOM platform coordinates and external
            // crow-compiler.
            val externalPlan =
                buildManifestGradlePlan(
                    loaded = loaded,
                    hasSiblingProject = { false },
                )
            assertEquals(
                ResolvedCompilerPlugin.External("build.crow:crow-compiler:0.2.0"),
                externalPlan.compilerPlugin,
            )
            assertEquals(
                ResolvedGradleDependency.BomManaged(
                    coordinate = "build.crow:crow-ui",
                    bomCoordinate = "build.crow:crow-bom:0.2.0",
                ),
                externalPlan.implementationDependencies[0],
            )
            assertEquals(
                ResolvedGradleDependency.BomManaged(
                    coordinate = "build.crow:crow-ui-test",
                    bomCoordinate = "build.crow:crow-bom:0.2.0",
                ),
                externalPlan.testDependencies[0],
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun detectsConflictsForEveryManifestOwnedSettingAndNamesBothFiles() {
        val dir = Files.createTempDirectory("crow-manifest-conflicts-").toFile()
        try {
            val manifestFile =
                File(dir, "crow.jsonc").apply {
                    writeText(
                        """
                        {
                          "name": "demo-app",
                          "package": "com.example.demo",
                          "routes": { "enabled": true, "dir": "src/main/routes", "package": "com.example.demo.routes" },
                          "android": {
                            "minSdk": 26,
                            "targetSdk": 36,
                            "compileSdk": 36,
                            "versionCode": 1,
                            "versionName": "0.1.0",
                            "permissions": ["android.permission.INTERNET"]
                          },
                          "dependencies": { "crow-ui": "bom" },
                          "testDependencies": { "crow-ui-test": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                }
            val plan =
                buildManifestGradlePlan(
                    loaded = ManifestLoader.loadFile(manifestFile),
                    hasSiblingProject = { true },
                )

            // Clean build.gradle.kts produces zero conflicts.
            assertTrue(detectManifestGradleConflicts(plan, GradleBuildScriptSnapshot()).isEmpty())

            // Even identical values set in build.gradle.kts must fail and name both files.
            val conflictSnapshots =
                listOf(
                    "namespace" to GradleBuildScriptSnapshot(namespace = "com.example.demo"),
                    "applicationId" to
                        GradleBuildScriptSnapshot(applicationId = "com.example.demo"),
                    "compileSdk" to GradleBuildScriptSnapshot(compileSdkSet = true),
                    "minSdk" to GradleBuildScriptSnapshot(minSdkSet = true),
                    "targetSdk" to GradleBuildScriptSnapshot(targetSdkSet = true),
                    "versionCode" to GradleBuildScriptSnapshot(versionCode = 1),
                    "versionName" to GradleBuildScriptSnapshot(versionName = "0.1.0"),
                    "jvmTarget" to GradleBuildScriptSnapshot(compileOptionsChanged = true),
                    "permissions" to GradleBuildScriptSnapshot(crowAppPermissionsSet = true),
                    "crow-compiler" to
                        GradleBuildScriptSnapshot(compilerPluginConfiguredInBuildScript = true),
                    "routes" to GradleBuildScriptSnapshot(routesPluginAppliedInBuildScript = true),
                    "routes.dir" to GradleBuildScriptSnapshot(routesDirSet = true),
                    "routes.package" to GradleBuildScriptSnapshot(routesPackageSet = true),
                    "system.exactAlarms" to
                        GradleBuildScriptSnapshot(crowSystemExactAlarmsSet = true),
                    "system.notificationListener" to
                        GradleBuildScriptSnapshot(crowSystemNotificationListenerSet = true),
                    "system.assistant" to
                        GradleBuildScriptSnapshot(crowSystemAssistantSet = true),
                    "system.foreground.types" to
                        GradleBuildScriptSnapshot(crowSystemForegroundTypesSet = true),
                    "system.foreground.specialUseReason" to
                        GradleBuildScriptSnapshot(crowSystemSpecialUseReasonSet = true),
                    "backgroundDark" to GradleBuildScriptSnapshot(crowAppBackgroundDarkSet = true),
                    "splash.icon" to GradleBuildScriptSnapshot(crowAppSplashIconSet = true),
                    "splash.iconBackground" to
                        GradleBuildScriptSnapshot(crowAppSplashIconBackgroundSet = true),
                    "splash" to GradleBuildScriptSnapshot(crowAppSplashSet = true),
                    "build.crow:crow-ui" to
                        GradleBuildScriptSnapshot(
                            declaredMainDependencyCoordinates = setOf("build.crow:crow-ui")
                        ),
                    "build.crow:crow-ui-test" to
                        GradleBuildScriptSnapshot(
                            declaredTestDependencyCoordinates = setOf("build.crow:crow-ui-test")
                        ),
                )

            for ((label, snap) in conflictSnapshots) {
                val ex =
                    assertFailsWith<GradleException>("Expected conflict for '$label'") {
                        checkNoManifestGradleConflicts(plan, snap)
                    }
                val msg = ex.message.orEmpty()
                assertTrue("crow.jsonc" in msg, "Conflict message must name crow.jsonc: $msg")
                assertTrue(
                    "build.gradle.kts" in msg,
                    "Conflict message must name build.gradle.kts: $msg",
                )
                assertTrue(label in msg, "Conflict message must mention '$label': $msg")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowAppPluginConfiguresAgpFromCrowJsoncIncludingMinorCompileSdkAndDependencies() {
        val rootDir = Files.createTempDirectory("crow-plugin-agp-").toFile()
        try {
            val appDir = File(rootDir, "app").apply { mkdirs() }
            File(appDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "demo-app",
                      "package": "com.example.demo",
                      "crow": {
                        "version": "0.1.0",
                        "jvmTarget": 17,
                        "routes": true
                      },
                      "android": {
                        "applicationId": "com.example.demo.id",
                        "minSdk": 27,
                        "targetSdk": 36,
                        "compileSdk": "37.2",
                        "versionCode": 5,
                        "versionName": "2.3.0",
                        "permissions": [
                          "android.permission.INTERNET"
                        ]
                      },
                      "dependencies": {
                        "crow-ui": "bom",
                        "org.example:extra": "1.0.0"
                      },
                      "testDependencies": {
                        "crow-ui-test": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )

            val rootProject =
                ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
            ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
            ProjectBuilder.builder().withParent(rootProject).withName("crow-ui-test").build()
            ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
            val appProject =
                ProjectBuilder.builder()
                    .withParent(rootProject)
                    .withProjectDir(appDir)
                    .withName("app")
                    .build()

            appProject.plugins.apply(CrowAppPlugin::class.java)
            assertTrue(
                appProject.plugins.hasPlugin("com.android.application"),
                "build.crow.app should auto-apply com.android.application",
            )
            assertTrue(
                appProject.plugins.hasPlugin("build.crow.routes"),
                "build.crow.app should auto-apply build.crow.routes when enabled in crow.jsonc",
            )

            (appProject as ProjectInternal).evaluate()

            val android = appProject.extensions.getByType(ApplicationExtension::class.java)
            assertEquals("com.example.demo", android.namespace)
            assertEquals(37, android.compileSdk)
            assertEquals(2, android.compileSdkMinor)
            assertEquals("com.example.demo.id", android.defaultConfig.applicationId)
            assertEquals(27, android.defaultConfig.minSdk)
            assertEquals(36, android.defaultConfig.targetSdk)
            assertEquals(5, android.defaultConfig.versionCode)
            assertEquals("2.3.0", android.defaultConfig.versionName)
            assertEquals(JavaVersion.VERSION_17, android.compileOptions.sourceCompatibility)
            assertEquals(JavaVersion.VERSION_17, android.compileOptions.targetCompatibility)
            assertTrue(android.testOptions.unitTests.isIncludeAndroidResources)

            val crowAppExt = appProject.extensions.getByType(CrowAppExtension::class.java)
            assertEquals(listOf("android.permission.INTERNET"), crowAppExt.permissions.get())

            val implDeps = appProject.configurations.getByName("implementation").dependencies
            assertTrue(
                implDeps.any { it.name == "crow-ui" },
                "Expected sibling :crow-ui in implementation: $implDeps",
            )
            assertTrue(
                implDeps.any {
                    it.group == "org.example" && it.name == "extra" && it.version == "1.0.0"
                },
                "Expected org.example:extra:1.0.0 in implementation: $implDeps",
            )

            val testDeps = appProject.configurations.getByName("testImplementation").dependencies
            assertTrue(
                testDeps.any { it.name == "crow-ui-test" },
                "Expected sibling :crow-ui-test in testImplementation: $testDeps",
            )
            assertTrue(
                testDeps.any { it.name == "kotlin-test-junit" },
                "Expected kotlin-test-junit in testImplementation: $testDeps",
            )

            val compilerPluginDeps =
                appProject.configurations
                    .filter { it.name.startsWith("kotlinCompilerPluginClasspath") }
                    .flatMap { it.dependencies }
            assertTrue(
                compilerPluginDeps.any { it.name == "crow-compiler" },
                "Expected :crow-compiler on kotlinCompilerPluginClasspath*: $compilerPluginDeps",
            )
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun crowAppPluginFailsWhenSettingIsDeclaredInBothCrowJsoncAndBuildGradleKts() {
        val dir = Files.createTempDirectory("crow-plugin-conflict-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "conflict-app",
                      "package": "com.example.conflict",
                      "routes": false,
                      "android": {
                        "minSdk": 26,
                        "targetSdk": 36,
                        "compileSdk": 36,
                        "versionCode": 1,
                        "versionName": "1.0.0",
                        "permissions": ["android.permission.INTERNET"]
                      },
                      "dependencies": {
                        "org.example:extra": "1.0.0"
                      }
                    }
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("conflict-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)

            // Simulate build.gradle.kts duplicating namespace, compileSdk, minSdk, permissions,
            // routes, and a dependency.
            val android = project.extensions.getByType(ApplicationExtension::class.java)
            android.namespace = "com.example.conflict"
            android.compileSdk {
                version = release(36)
            }
            android.defaultConfig.minSdk = 26
            project.extensions
                .getByType(CrowAppExtension::class.java)
                .permissions
                .set(listOf("android.permission.INTERNET"))
            project.plugins.apply("build.crow.routes")
            project.dependencies.add("implementation", "org.example:extra:1.0.0")

            val ex =
                assertFailsWith<Throwable> {
                    (project as ProjectInternal).evaluate()
                }
            val fullMsg =
                generateSequence(ex) { it.cause }.mapNotNull { it.message }.joinToString("\n")
            assertTrue("crow.jsonc" in fullMsg, "Expected crow.jsonc in error: $fullMsg")
            assertTrue(
                project.buildFile.name in fullMsg,
                "Expected ${project.buildFile.name} in error: $fullMsg",
            )
            assertTrue("namespace" in fullMsg, "Expected namespace conflict in error: $fullMsg")
            assertTrue("compileSdk" in fullMsg, "Expected compileSdk conflict in error: $fullMsg")
            assertTrue("minSdk" in fullMsg, "Expected minSdk conflict in error: $fullMsg")
            assertTrue("permissions" in fullMsg, "Expected permissions conflict in error: $fullMsg")
            assertTrue("routes" in fullMsg, "Expected routes conflict in error: $fullMsg")
            assertTrue(
                "org.example:extra" in fullMsg,
                "Expected dependency conflict in error: $fullMsg",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowAppPluginUsesBomCoordinatesOutsideCrowRepo() {
        val dir = Files.createTempDirectory("crow-plugin-external-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "external-app",
                      "package": "com.external.app",
                      "crow": "0.3.0",
                      "dependencies": {
                        "crow-ui": "bom"
                      }
                    }
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("external-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val implDeps = project.configurations.getByName("implementation").dependencies
            assertTrue(
                implDeps.any {
                    it.group == "build.crow" && it.name == "crow-bom" && it.version == "0.3.0"
                },
                "Expected Crow BOM platform in external build: $implDeps",
            )
            assertTrue(
                implDeps.any {
                    it.group == "build.crow" && it.name == "crow-ui" && it.version == null
                },
                "Expected versionless BOM-managed crow-ui in external build: $implDeps",
            )
            val compilerDeps =
                project.configurations
                    .filter { it.name.startsWith("kotlinCompilerPluginClasspath") }
                    .flatMap { it.dependencies }
            assertTrue(
                compilerDeps.any {
                    it.group == "build.crow" && it.name == "crow-compiler" && it.version == "0.3.0"
                },
                "Expected external crow-compiler artifact: $compilerDeps",
            )
            assertFalse(project.plugins.hasPlugin("build.crow.routes"))
            val resolved =
                assertIs<ResolvedCompilerPlugin.External>(
                    buildManifestGradlePlan(ManifestLoader.load(dir)) { false }.compilerPlugin
                )
            assertEquals("build.crow:crow-compiler:0.3.0", resolved.notation)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowAppPluginFailsWhenBuildScriptOverridesCompileOptions() {
        val dir = Files.createTempDirectory("crow-plugin-compileopts-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "compileopts-app",
                      "package": "com.example.compileopts",
                      "crow": {
                        "version": "0.1.0",
                        "jvmTarget": 17
                      }
                    }
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("compileopts-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)

            // Simulate build.gradle.kts setting compileOptions to Java 11 while crow.jsonc says
            // jvmTarget 17.
            val android = project.extensions.getByType(ApplicationExtension::class.java)
            android.compileOptions.sourceCompatibility = JavaVersion.VERSION_11
            android.compileOptions.targetCompatibility = JavaVersion.VERSION_11

            val ex =
                assertFailsWith<Throwable> {
                    (project as ProjectInternal).evaluate()
                }
            val fullMsg =
                generateSequence(ex) { it.cause }.mapNotNull { it.message }.joinToString("\n")
            assertTrue("crow.jsonc" in fullMsg, "Expected crow.jsonc in error: $fullMsg")
            assertTrue(
                project.buildFile.name in fullMsg,
                "Expected ${project.buildFile.name} in error: $fullMsg",
            )
            assertTrue(
                "compileOptions" in fullMsg && "jvmTarget" in fullMsg,
                "Expected compileOptions/jvmTarget conflict in error: $fullMsg",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun withoutCrowJsoncTheAppTargetsJava17UnlessItChoseANewerOne() {
        fun app(name: String, configure: (ApplicationExtension) -> Unit): ApplicationExtension {
            val dir = Files.createTempDirectory("crow-plugin-java-").toFile()
            try {
                val project = ProjectBuilder.builder().withProjectDir(dir).withName(name).build()
                project.plugins.apply("com.android.application")
                project.plugins.apply(CrowAppPlugin::class.java)
                val android = project.extensions.getByType(ApplicationExtension::class.java)
                android.namespace = "com.example.java"
                android.compileSdk = 36
                configure(android)
                (project as ProjectInternal).evaluate()
                return android
            } finally {
                dir.deleteRecursively()
            }
        }
        assertEquals(JavaVersion.VERSION_17, app("default") {}.compileOptions.targetCompatibility)
        val newer =
            app("newer") {
                it.compileOptions.sourceCompatibility = JavaVersion.VERSION_21
                it.compileOptions.targetCompatibility = JavaVersion.VERSION_21
            }
        assertEquals(JavaVersion.VERSION_21, newer.compileOptions.targetCompatibility)
        val error =
            assertFailsWith<Throwable> {
                app("older") {
                    it.compileOptions.sourceCompatibility = JavaVersion.VERSION_11
                    it.compileOptions.targetCompatibility = JavaVersion.VERSION_11
                }
            }
        val message = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        assertTrue("Crow needs Java 17" in message, message)
        assertTrue("crow.jsonc" !in message, message)
    }

    @Test
    fun crowAppPluginFailsWhenBuildScriptOverridesRoutesDirOrPackage() {
        val dir = Files.createTempDirectory("crow-plugin-routes-conflict-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "routes-conflict-app",
                      "package": "com.example.routesconflict",
                      "routes": {
                        "enabled": true,
                        "dir": "src/main/routes",
                        "package": "com.example.routesconflict.routes"
                      }
                    }
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("routes-conflict-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)

            val routesExt = project.extensions.getByType(RoutesExtension::class.java)
            routesExt.routesDir.set(project.layout.projectDirectory.dir("src/other"))
            routesExt.packageName.set("com.example.other.routes")

            val ex =
                assertFailsWith<Throwable> {
                    (project as ProjectInternal).evaluate()
                }
            val fullMsg =
                generateSequence(ex) { it.cause }.mapNotNull { it.message }.joinToString("\n")
            assertTrue("crow.jsonc" in fullMsg, "Expected crow.jsonc in error: $fullMsg")
            assertTrue(
                project.buildFile.name in fullMsg,
                "Expected ${project.buildFile.name} in error: $fullMsg",
            )
            assertTrue("routes.dir" in fullMsg, "Expected routes.dir conflict in error: $fullMsg")
            assertTrue(
                "routes.package" in fullMsg,
                "Expected routes.package conflict in error: $fullMsg",
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowAppPluginConfiguresRoutesDirAndPackageAndLocksThem() {
        val dir = Files.createTempDirectory("crow-plugin-routes-ok-").toFile()
        try {
            File(dir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "routes-ok-app",
                      "package": "com.example.routesok",
                      "routes": {
                        "enabled": true,
                        "dir": "src/main/routes",
                        "package": "com.example.routesok.customroutes"
                      }
                    }
                    """
                        .trimIndent()
                )

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("routes-ok-app").build()
            project.plugins.apply(CrowAppPlugin::class.java)
            (project as ProjectInternal).evaluate()

            val routesExt = project.extensions.getByType(RoutesExtension::class.java)
            assertEquals(
                File(dir, "src/main/routes").canonicalFile,
                routesExt.routesDir.get().asFile.canonicalFile,
            )
            assertEquals("com.example.routesok.customroutes", routesExt.packageName.get())
            assertFailsWith<IllegalStateException> {
                routesExt.routesDir.set(project.layout.projectDirectory.dir("src/late"))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowAppTasksAllowHandwrittenActivityWithManifestAndRejectMissingEntryPointWithoutManifest() {
        val dir = Files.createTempDirectory("crow-plugin-handwritten-").toFile()
        try {
            val srcDir = File(dir, "src/main/kotlin/demo").apply { mkdirs() }
            File(srcDir, "MainActivity.kt").writeText("package demo\nclass MainActivity\n")
            val userManifest =
                File(dir, "src/main/AndroidManifest.xml").apply {
                    parentFile.mkdirs()
                    writeText(
                        """<manifest xmlns:android="http://schemas.android.com/apk/res/android" />"""
                    )
                }

            val project =
                ProjectBuilder.builder().withProjectDir(dir).withName("handwritten").build()
            project.plugins.apply(CrowAppPlugin::class.java)

            val ktTask =
                project.tasks
                    .register("testGenKt", GenerateCrowAppKotlin::class.java) {
                        sourceDir.set(File(dir, "src/main/kotlin"))
                        sourceManifest.set(userManifest)
                        outputDir.set(File(dir, "build/out-kt"))
                    }
                    .get()
            ktTask.generate()
            assertTrue(File(dir, "build/out-kt").listFiles().orEmpty().isEmpty())

            val manifestTask =
                project.tasks
                    .register("testGenManifest", GenerateCrowAppManifest::class.java) {
                        sourceDir.set(File(dir, "src/main/kotlin"))
                        theme.set("@android:style/Theme.DeviceDefault.NoActionBar")
                        supportsRtl.set(true)
                        allowBackup.set(false)
                        backupRules.set(false)
                        permissions.set(listOf("android.permission.INTERNET"))
                        mediaBackgroundAudio.set(false)
                        mediaPictureInPicture.set(false)
                        sourceManifest.set(userManifest)
                        outputFile.set(File(dir, "build/out-manifest.xml"))
                    }
                    .get()
            manifestTask.generate()
            val xml = File(dir, "build/out-manifest.xml").readText()
            assertTrue(
                """<uses-permission android:name="android.permission.INTERNET" />""" in xml,
                xml,
            )

            // Without sourceManifest, missing @CrowApp must fail clearly.
            val failingKtTask =
                project.tasks
                    .register("testGenKtFail", GenerateCrowAppKotlin::class.java) {
                        sourceDir.set(File(dir, "src/main/kotlin"))
                        outputDir.set(File(dir, "build/out-kt-fail"))
                    }
                    .get()
            val err = assertFailsWith<GradleException> { failingKtTask.generate() }
            assertTrue("No @CrowApp or @CrowApplication" in err.message.orEmpty(), err.message)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gradleBuildsNeverAddCrowLiveAndroidEvenWhenHotReloadIsAskedFor() {
        // Hot reload is crow dev's alone (BUILD-PATHS §5): a Gradle-built APK must never carry the
        // dev
        // agent, even with the retired crow.hotReload property set or crow.jsonc's
        // android.hotReload
        // (which only crow-build reads). Checked for manifest-driven and plain Gradle apps.
        for (withManifest in listOf(true, false)) {
            val rootDir = Files.createTempDirectory("crow-plugin-no-hotreload-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                // Where a user would have set it; the plugin used to read it as a Gradle property.
                File(rootDir, "gradle.properties").writeText("crow.hotReload=true\n")
                if (withManifest) {
                    File(appDir, "crow.jsonc")
                        .writeText(
                            """
                            {
                              "name": "plain-app",
                              "package": "com.example.plain",
                              "android": {
                                "hotReload": true
                              },
                              "dependencies": {
                                "crow-ui": "bom"
                              }
                            }
                            """
                                .trimIndent()
                        )
                }

                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                ProjectBuilder.builder()
                    .withParent(rootProject)
                    .withName("crow-live-android")
                    .build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()

                if (!withManifest) {
                    appProject.plugins.apply("com.android.application")
                    val android = appProject.extensions.getByType(ApplicationExtension::class.java)
                    android.namespace = "com.example.plain"
                    android.compileSdk = 36
                }
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val allDeps =
                    appProject.configurations.flatMap { cfg ->
                        cfg.dependencies.map { dep -> "${cfg.name}:${dep.group}:${dep.name}" }
                    }
                assertTrue(
                    allDeps.none { "crow-live-android" in it },
                    "Gradle crow.app (withManifest=$withManifest) must never add crow-live-android: $allDeps",
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }
    }

    @Test
    fun crowJsoncBackupRulesBecomeResourcesAndManifestAttributes() {
        for (withBackup in listOf(true, false)) {
            val rootDir = Files.createTempDirectory("crow-plugin-backup-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                val backup =
                    if (withBackup) {
                        ""","backup": {"exclude": ["database:cache.db"], "excludeFromCloud": ["file:media/"]}"""
                    } else {
                        ""
                    }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """{"name": "backup-app", "package": "com.example.backup", "android": {"allowBackup": true$backup}, "dependencies": {"crow-ui": "bom"}}"""
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val manifestTask =
                    appProject.tasks.getByName("generateCrowAppDebugManifest")
                        as GenerateCrowAppManifest
                assertEquals(withBackup, manifestTask.backupRules.get())
                val backupTask =
                    appProject.tasks.findByName("generateCrowAppDebugBackupResources")
                        as GenerateCrowBackupResources?
                if (!withBackup) {
                    assertEquals(null, backupTask, "no backup block, no rules")
                    continue
                }
                checkNotNull(backupTask) { "a backup block registers the rules task" }
                backupTask.generate()
                val out = backupTask.outputDir.get().asFile
                assertEquals(
                    CrowBackupResources.files(
                        AndroidBackupConfig(listOf("database:cache.db"), listOf("file:media/"))
                    ),
                    listOf("xml/crow_data_extraction_rules.xml", "xml/crow_backup_rules.xml")
                        .associateWith { File(out, it).readText() },
                    "the same files crow-build writes",
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }
    }

    @Test
    fun crowJsoncAndroidSystemGeneratesManifestAndRequiresCrowApplication() {
        // 1. With @CrowApplication: manifest generation succeeds and emits exact alarms + FGS +
        // property.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-system-ok-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys/App.kt")
                    .writeText(
                        """
                        package com.example.sys
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost
                        import crow.runtime.Ui

                        @CrowApplication
                        fun boot(process: ProcessHost) {}

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent()
                    )
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": {
                            "system": {
                              "exactAlarms": true,
                              "notificationListener": true,
                              "assistant": true,
                              "foreground": {
                                "types": ["dataSync", "specialUse"],
                                "specialUseReason": "Syncs local agent inbox"
                              }
                            }
                          },
                          "dependencies": { "crow-ui": "bom", "crow-system": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-system").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val manifestTask =
                    appProject.tasks.getByName("generateCrowAppDebugManifest")
                        as GenerateCrowAppManifest
                assertTrue(manifestTask.systemExactAlarms.get())
                assertTrue(manifestTask.systemNotificationListener.get())
                assertTrue(manifestTask.systemAssistant.get())
                assertEquals(
                    listOf("dataSync", "specialUse"),
                    manifestTask.systemForegroundTypes.get(),
                )
                assertEquals("Syncs local agent inbox", manifestTask.systemSpecialUseReason.get())

                manifestTask.generate()
                val xml = manifestTask.outputFile.get().asFile.readText()
                assertTrue("android.permission.SCHEDULE_EXACT_ALARM" in xml, xml)
                assertTrue("android.permission.FOREGROUND_SERVICE\"" in xml, xml)
                assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in xml, xml)
                assertTrue("android.permission.FOREGROUND_SERVICE_SPECIAL_USE" in xml, xml)
                assertTrue("""android:name="crow.system.CrowForegroundService"""" in xml, xml)
                assertTrue("""android:exported="false"""" in xml, xml)
                assertTrue("""android:foregroundServiceType="dataSync|specialUse"""" in xml, xml)
                assertTrue(
                    """android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"""" in xml,
                    xml,
                )
                assertTrue("""android:value="Syncs local agent inbox"""" in xml, xml)
                assertTrue(
                    """android:name="crow.system.CrowNotificationListenerService"""" in xml,
                    xml,
                )
                assertTrue("""android:exported="true"""" in xml, xml)
                assertTrue(
                    """android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"""" in
                        xml,
                    xml,
                )
                assertTrue(
                    """android:name="android.service.notification.NotificationListenerService"""" in
                        xml,
                    xml,
                )
                assertTrue(
                    """android:name="crow.system.CrowVoiceInteractionService"""" in xml,
                    xml,
                )
                assertTrue(
                    """android:name="crow.system.CrowVoiceInteractionSessionService"""" in xml,
                    xml,
                )
                assertTrue(
                    """android:name="crow.system.CrowRecognitionService"""" in xml,
                    xml,
                )
                assertTrue(
                    """android:resource="@xml/crow_voice_interaction"""" in xml,
                    xml,
                )
                val assistantResTask =
                    appProject.tasks.getByName("generateCrowAppDebugAssistantResources")
                        as GenerateCrowAssistantResources
                assertTrue(assistantResTask.assistantEnabled.get())
                assistantResTask.generate()
                val voiceXml =
                    File(
                            assistantResTask.outputDir.get().asFile,
                            "xml/crow_voice_interaction.xml",
                        )
                        .readText()
                assertTrue(
                    """android:sessionService="crow.system.CrowVoiceInteractionSessionService"""" in
                        voiceXml,
                    voiceXml,
                )
                assertTrue(
                    """android:recognitionService="crow.system.CrowRecognitionService"""" in
                        voiceXml,
                    voiceXml,
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 2. Tier 1 @CrowApp without @CrowApplication or manifest android:name fails at build time.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-system-fail-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys/App.kt")
                    .writeText(
                        """
                        package com.example.sys
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent()
                    )
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": {
                            "system": {
                              "exactAlarms": true
                            }
                          },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val manifestTask =
                    appProject.tasks.getByName("generateCrowAppDebugManifest")
                        as GenerateCrowAppManifest
                val err = assertFailsWith<GradleException> { manifestTask.generate() }
                val msg = err.message.orEmpty()
                assertTrue("CrowApplication" in msg && "@CrowApplication" in msg, msg)
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 3. With @CrowApplication but without crow-system on the runtime classpath: the manifest
        // would name classes the APK doesn't contain, so generation fails with the fix.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-system-nolib-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sys/App.kt")
                    .writeText(
                        """
                        package com.example.sys
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost
                        import crow.runtime.Ui

                        @CrowApplication
                        fun boot(process: ProcessHost) {}

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent()
                    )
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": { "system": { "assistant": true } },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-system").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val manifestTask =
                    appProject.tasks.getByName("generateCrowAppDebugManifest")
                        as GenerateCrowAppManifest
                val err = assertFailsWith<GradleException> { manifestTask.generate() }
                val msg = err.message.orEmpty()
                assertTrue("\"crow-system\": \"bom\"" in msg, msg)
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 3. Duplicate crowSystem setting in build.gradle.kts alongside crow.jsonc fails with
        // conflict.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-system-conflict-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": { "system": { "exactAlarms": true } },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                appProject.extensions
                    .getByType(CrowSystemManifestExtension::class.java)
                    .exactAlarms
                    .set(true)
                val err = assertFailsWith<Throwable> { (appProject as ProjectInternal).evaluate() }
                val chain =
                    generateSequence(err) { it.cause }.joinToString("\n") { it.message.orEmpty() }
                assertTrue(
                    "android.system.exactAlarms" in chain && "crowSystem.exactAlarms" in chain,
                    chain,
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 4. Duplicate crowSystem.notificationListener alongside crow.jsonc fails with conflict.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-listener-conflict-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": { "system": { "notificationListener": true } },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                appProject.extensions
                    .getByType(CrowSystemManifestExtension::class.java)
                    .notificationListener
                    .set(true)
                val err = assertFailsWith<Throwable> { (appProject as ProjectInternal).evaluate() }
                val chain =
                    generateSequence(err) { it.cause }.joinToString("\n") { it.message.orEmpty() }
                assertTrue(
                    "android.system.notificationListener" in chain &&
                        "crowSystem.notificationListener" in chain,
                    chain,
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 5. Duplicate crowSystem.assistant alongside crow.jsonc fails with conflict.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-assistant-conflict-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "sys-app",
                          "package": "com.example.sys",
                          "android": { "system": { "assistant": true } },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                appProject.extensions
                    .getByType(CrowSystemManifestExtension::class.java)
                    .assistant
                    .set(true)
                val err = assertFailsWith<Throwable> { (appProject as ProjectInternal).evaluate() }
                val chain =
                    generateSequence(err) { it.cause }.joinToString("\n") { it.message.orEmpty() }
                assertTrue(
                    "android.system.assistant" in chain && "crowSystem.assistant" in chain,
                    chain,
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }
    }

    @Test
    fun crowJsoncBackgroundDarkAndSplashWireThemeTaskDefaultIconAndDetectConflicts() {
        // 1. Explicit backgroundDark + splash.icon + splash.iconBackground generate byte-identical
        // resources.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-splash-full-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "splash-app",
                          "package": "com.example.splash",
                          "android": {
                            "background": "#FFFFFF",
                            "backgroundDark": "#09090B",
                            "splash": {
                              "icon": "@drawable/splash_mark",
                              "iconBackground": "#1F1F23"
                            }
                          },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val themeTask =
                    appProject.tasks.getByName("generateCrowAppDebugThemeResources")
                        as GenerateCrowThemeResources
                themeTask.generate()
                val out = themeTask.outputDir.get().asFile
                val expected =
                    CrowThemeResources.files(
                        CrowThemeConfig(
                            background = "#FFFFFF",
                            backgroundDark = "#09090B",
                            splash = true,
                            splashIcon = "@drawable/splash_mark",
                            splashIconBackground = "#1F1F23",
                        )
                    )
                val actual = expected.keys.associateWith { File(out, it).readText() }
                assertEquals(
                    expected,
                    actual,
                    "Gradle plugin must emit the exact same files as CrowThemeResources",
                )
                val extraFiles =
                    out.walkTopDown()
                        .filter { it.isFile }
                        .map { it.relativeTo(out).invariantSeparatorsPath }
                        .toSet()
                assertEquals(expected.keys, extraFiles)
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 2. android.splash without explicit icon defaults to android.icon, and then to detected
        // @mipmap/ic_launcher.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-splash-default-icon-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "splash-app",
                          "package": "com.example.splash",
                          "android": {
                            "background": "#09090B",
                            "icon": "@mipmap/custom_launcher",
                            "splash": {}
                          },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val themeTask =
                    appProject.tasks.getByName("generateCrowAppDebugThemeResources")
                        as GenerateCrowThemeResources
                themeTask.generate()
                val out = themeTask.outputDir.get().asFile
                val v31 = File(out, "values-v31/crow_theme.xml").readText()
                val layer = File(out, "drawable/crow_splash_window_background.xml").readText()
                // API 31+ points at the masked icon (a circle on every device), which wraps the
                // configured one.
                assertTrue(
                    """<item name="android:windowSplashScreenAnimatedIcon">@drawable/crow_splash_icon</item>""" in
                        v31,
                    v31,
                )
                val masked = File(out, "drawable/crow_splash_icon.xml").readText()
                assertTrue(
                    """<item android:drawable="@mipmap/custom_launcher" />""" in masked,
                    masked,
                )
                assertTrue("""android:drawable="@mipmap/custom_launcher"""" in layer, layer)
            } finally {
                rootDir.deleteRecursively()
            }
        }

        run {
            val rootDir = Files.createTempDirectory("crow-plugin-splash-detected-icon-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "src/main/res/mipmap-xxxhdpi/ic_launcher.png").apply {
                    parentFile.mkdirs()
                    writeBytes(byteArrayOf(0))
                }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "splash-app",
                          "package": "com.example.splash",
                          "android": {
                            "background": "#09090B",
                            "splash": {}
                          },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val themeTask =
                    appProject.tasks.getByName("generateCrowAppDebugThemeResources")
                        as GenerateCrowThemeResources
                themeTask.generate()
                val out = themeTask.outputDir.get().asFile
                val layer = File(out, "drawable/crow_splash_window_background.xml").readText()
                assertTrue("""android:drawable="@mipmap/ic_launcher"""" in layer, layer)
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 3. Duplicate backgroundDark / splash DSL in build.gradle.kts alongside crow.jsonc fails
        // naming both files.
        run {
            val rootDir = Files.createTempDirectory("crow-plugin-splash-conflict-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """
                        {
                          "name": "splash-app",
                          "package": "com.example.splash",
                          "android": {
                            "background": "#FFFFFF",
                            "backgroundDark": "#09090B",
                            "splash": { "icon": "@drawable/splash_mark" }
                          },
                          "dependencies": { "crow-ui": "bom" }
                        }
                        """
                            .trimIndent()
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                val crowApp = appProject.extensions.getByType(CrowAppExtension::class.java)
                crowApp.backgroundDark.set("#09090B")
                crowApp.splash {
                    icon.set("@drawable/splash_mark")
                    iconBackground.set("#1F1F23")
                }
                val err = assertFailsWith<Throwable> { (appProject as ProjectInternal).evaluate() }
                val chain =
                    generateSequence(err) { it.cause }.joinToString("\n") { it.message.orEmpty() }
                assertTrue("crow.jsonc" in chain && appProject.buildFile.name in chain, chain)
                assertTrue(
                    "android.backgroundDark" in chain && "crowApp.backgroundDark" in chain,
                    chain,
                )
                assertTrue("android.splash.icon" in chain && "crowApp.splash.icon" in chain, chain)
                assertTrue(
                    "android.splash.iconBackground" in chain &&
                        "crowApp.splash.iconBackground" in chain,
                    chain,
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }

        // 4. Plain Gradle DSL without crow.jsonc also rejects custom theme + splash.
        run {
            val dir = Files.createTempDirectory("crow-plugin-splash-custom-theme-").toFile()
            try {
                val project = ProjectBuilder.builder().withProjectDir(dir).withName("plain").build()
                project.plugins.apply("com.android.application")
                val android = project.extensions.getByType(ApplicationExtension::class.java)
                android.namespace = "com.example.plain"
                android.compileSdk = 36
                project.plugins.apply(CrowAppPlugin::class.java)
                val crowApp = project.extensions.getByType(CrowAppExtension::class.java)
                crowApp.theme.set("@style/MyCustomTheme")
                crowApp.splash { icon.set("@drawable/splash_mark") }
                (project as ProjectInternal).evaluate()

                val themeTask =
                    project.tasks.getByName("generateCrowAppDebugThemeResources")
                        as GenerateCrowThemeResources
                val err = assertFailsWith<GradleException> { themeTask.generate() }
                assertTrue(
                    "android.splash" in err.message.orEmpty() &&
                        "Crow.Theme" in err.message.orEmpty(),
                    err.message,
                )
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun crowAppPluginFailsEarlyWhenKotlinGradlePluginVersionDiffersFromPinnedCompilerVersion() {
        val pinned = crow.codegen.manifest.CrowToolchainConfig().kotlinVersion
        checkKotlinPluginVersionCompatibility(pinned, pinned)
        checkKotlinPluginVersionCompatibility(null, pinned)

        val directErr =
            assertFailsWith<GradleException> {
                checkKotlinPluginVersionCompatibility("2.3.20", pinned)
            }
        assertTrue(pinned in directErr.message.orEmpty(), directErr.message)
        assertTrue("2.3.20" in directErr.message.orEmpty(), directErr.message)

        val dir = Files.createTempDirectory("crow-plugin-kgp-mismatch-").toFile()
        try {
            val project = ProjectBuilder.builder().withProjectDir(dir).withName("mismatch").build()
            val applyErr =
                assertFailsWith<GradleException> {
                    CrowAppPlugin().applyWithKotlinVersionProvider(project) { "2.3.20" }
                }
            assertTrue(pinned in applyErr.message.orEmpty(), applyErr.message)
            assertTrue("2.3.20" in applyErr.message.orEmpty(), applyErr.message)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowJsoncShortcutsGenerateResourcesAndManifestMetaData() {
        for (withShortcuts in listOf(true, false)) {
            val rootDir = Files.createTempDirectory("crow-plugin-shortcuts-").toFile()
            try {
                val appDir = File(rootDir, "app").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sc").apply { mkdirs() }
                File(appDir, "src/main/kotlin/com/example/sc/App.kt")
                    .writeText(
                        """
                        package com.example.sc
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent()
                    )
                val shortcutsBlock =
                    if (withShortcuts) {
                        """
                        ,"shortcuts": [
                          {
                            "id": "new_chat",
                            "shortLabel": "New chat",
                            "longLabel": "Start a new chat",
                            "icon": "@drawable/ic_new_chat",
                            "route": "/chat/new"
                          }
                        ]
                        """
                            .trimIndent()
                    } else {
                        ""
                    }
                File(appDir, "crow.jsonc")
                    .writeText(
                        """{"name": "sc-app", "package": "com.example.sc", "android": {"applicationId": "com.example.sc.id"$shortcutsBlock}, "dependencies": {"crow-ui": "bom"}}"""
                    )
                val rootProject =
                    ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
                ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
                val appProject =
                    ProjectBuilder.builder()
                        .withParent(rootProject)
                        .withProjectDir(appDir)
                        .withName("app")
                        .build()
                appProject.plugins.apply(CrowAppPlugin::class.java)
                (appProject as ProjectInternal).evaluate()

                val manifestTask =
                    appProject.tasks.getByName("generateCrowAppDebugManifest")
                        as GenerateCrowAppManifest
                assertEquals(withShortcuts, manifestTask.hasShortcuts.get())
                manifestTask.runtimeLibraries.set(setOf("crow-ui"))
                manifestTask.generate()
                val manifestXml = manifestTask.outputFile.get().asFile.readText()
                assertEquals(
                    withShortcuts,
                    """android:name="android.app.shortcuts"""" in manifestXml &&
                        """android:resource="@xml/crow_shortcuts"""" in manifestXml,
                    manifestXml,
                )

                val shortcutsTask =
                    appProject.tasks.findByName("generateCrowAppDebugShortcutsResources")
                        as GenerateCrowShortcutsResources?
                if (!withShortcuts) {
                    assertEquals(null, shortcutsTask, "no shortcuts, no shortcuts resource task")
                    continue
                }
                checkNotNull(shortcutsTask) { "shortcuts must register shortcuts resource task" }
                shortcutsTask.generate()
                val out = shortcutsTask.outputDir.get().asFile
                val expected =
                    CrowShortcutsResources.files(
                        shortcuts =
                            listOf(
                                AndroidShortcutConfig(
                                    id = "new_chat",
                                    shortLabel = "New chat",
                                    longLabel = "Start a new chat",
                                    icon = "@drawable/ic_new_chat",
                                    route = "/chat/new",
                                )
                            ),
                        applicationId = "com.example.sc.id",
                        launcherActivityClass = "com.example.sc.CrowMainActivity",
                    )
                assertEquals(
                    expected,
                    expected.keys.associateWith { File(out, it).readText() },
                    "Gradle plugin must emit the exact same shortcut files as crow-build",
                )
            } finally {
                rootDir.deleteRecursively()
            }
        }
    }

    @Test
    fun crowJsoncShortcutsRequireCrowAppInGradleTasks() {
        val rootDir = Files.createTempDirectory("crow-plugin-shortcuts-no-app-").toFile()
        try {
            val appDir = File(rootDir, "app").apply { mkdirs() }
            File(appDir, "src/main/kotlin/com/example/sc").apply { mkdirs() }
            File(appDir, "src/main/kotlin/com/example/sc/Plain.kt")
                .writeText("package com.example.sc\nclass Plain\n")
            File(appDir, "src/main/AndroidManifest.xml")
                .writeText(
                    """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application /></manifest>"""
                )
            File(appDir, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "sc-no-app",
                      "package": "com.example.sc",
                      "android": {
                        "shortcuts": [
                          {"id": "home", "shortLabel": "Home", "route": "/"}
                        ]
                      },
                      "dependencies": {"crow-ui": "bom"}
                    }
                    """
                        .trimIndent()
                )
            val rootProject =
                ProjectBuilder.builder().withProjectDir(rootDir).withName("root").build()
            ProjectBuilder.builder().withParent(rootProject).withName("crow-ui").build()
            ProjectBuilder.builder().withParent(rootProject).withName("crow-compiler").build()
            val appProject =
                ProjectBuilder.builder()
                    .withParent(rootProject)
                    .withProjectDir(appDir)
                    .withName("app")
                    .build()
            appProject.plugins.apply(CrowAppPlugin::class.java)
            (appProject as ProjectInternal).evaluate()

            val manifestTask =
                appProject.tasks.getByName("generateCrowAppDebugManifest")
                    as GenerateCrowAppManifest
            manifestTask.runtimeLibraries.set(setOf("crow-ui"))
            val manifestErr = assertFailsWith<GradleException> { manifestTask.generate() }
            assertTrue(
                CrowShortcutsResources.NEEDS_CROW_APP in manifestErr.message.orEmpty(),
                manifestErr.message,
            )

            val shortcutsTask =
                appProject.tasks.getByName("generateCrowAppDebugShortcutsResources")
                    as GenerateCrowShortcutsResources
            val resErr = assertFailsWith<GradleException> { shortcutsTask.generate() }
            assertTrue(
                CrowShortcutsResources.NEEDS_CROW_APP in resErr.message.orEmpty(),
                resErr.message,
            )
        } finally {
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun crowShortcutsTaskRejectsEmptyPackageInsteadOfLeadingDotActivity() {
        val rootDir = Files.createTempDirectory("crow-plugin-shortcuts-empty-pkg-").toFile()
        try {
            val srcDir = File(rootDir, "src/main/kotlin").apply { mkdirs() }
            File(srcDir, "App.kt")
                .writeText(
                    """
                    import crow.runtime.CrowApp
                    import crow.runtime.Ui
                    @CrowApp @Ui fun Root() {}
                    """
                        .trimIndent()
                )
            val outDir = File(rootDir, "out")
            val project = ProjectBuilder.builder().withProjectDir(rootDir).build()
            val task =
                project.tasks
                    .register("genShortcutsEmptyPkg", GenerateCrowShortcutsResources::class.java)
                    .get()
            task.sourceDir.set(srcDir)
            task.packageName.set("")
            task.applicationId.set("com.example.sc")
            task.shortcutsJson.set(
                """{"shortcuts":[{"categories":[],"disabledMessage":null,"enabled":true,"icon":null,"id":"home","longLabel":null,"route":"/","shortLabel":"Home"}]}"""
            )
            task.outputDir.set(outDir)

            val err = assertFailsWith<GradleException> { task.generate() }
            assertTrue(
                "@CrowApp shortcuts codegen failed:" in err.message.orEmpty() &&
                    CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS in err.message.orEmpty(),
                err.message,
            )
            assertTrue(!outDir.exists() || outDir.listFiles().isNullOrEmpty())
        } finally {
            rootDir.deleteRecursively()
        }
    }
}
