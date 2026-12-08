package crow.build.android

import crow.build.resolve.ResolvedArtifact
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the first crow-build vs AGP comparison of `apps/showcase` found (BUILD-PATHS.md step 2):
 * crow-build couldn't link showcase's resources at all, and its merged manifest dropped library
 * permissions and wasn't debuggable.
 */
class BuildParityFixesTest {

    private fun artifact(ga: String, vararg deps: String): ResolvedArtifact {
        val (group, name) = ga.split(':')
        return ResolvedArtifact(
            group = group,
            artifact = name,
            version = "1.0",
            packaging = "aar",
            url = "",
            sha256 = "",
            localFile = File("$name.aar"),
            metadataKind = "module",
            dependencies = deps.map { "$it:1.0" },
        )
    }

    @Test
    fun librariesComeAfterTheLibrariesTheyDependOn() {
        // media3-session depends on androidx.media (through a jar, here) and must override it.
        val session = artifact("androidx.media3:media3-session", "androidx.collection:collection")
        val collection = artifact("androidx.collection:collection", "androidx.media:media")
        val media = artifact("androidx.media:media")
        val unrelated = artifact("a.b:aaa")
        val order =
            resourcePriorityOrder(listOf(session, unrelated, media, collection)).map { it.ga }
        assertTrue(
            order.indexOf("androidx.media:media") < order.indexOf("androidx.media3:media3-session"),
            "$order",
        )
        assertTrue(
            order.indexOf("androidx.collection:collection") <
                order.indexOf("androidx.media3:media3-session"),
            "$order",
        )
        assertEquals(4, order.size)

        // A cycle doesn't loop or drop anything.
        val x = artifact("c:x", "c:y")
        val y = artifact("c:y", "c:x")
        assertEquals(setOf("c:x", "c:y"), resourcePriorityOrder(listOf(x, y)).map { it.ga }.toSet())
    }

    @Test
    fun aLibraryOverridesItsDependencysResourceInsteadOfFailingTheLink() {
        val sdk =
            runCatching { AndroidSdkLocator.locate() }.getOrNull()
                ?: return // needs the Android SDK
        val tmp = Files.createTempDirectory("crow-res-overlay").toFile()
        try {
            fun lib(name: String, color: String): File {
                val res = File(tmp, "$name/res/values").apply { mkdirs() }
                File(res, "colors.xml")
                    .writeText(
                        """<resources><color name="shared">$color</color><color name="only_$name">$color</color></resources>"""
                    )
                return File(tmp, "$name/res")
            }
            val aapt2 = Aapt2Driver(sdk.aapt2, File(tmp, "cache"))
            val dependency =
                aapt2.compileResDir(lib("dependency", "#FFFF0000"), File(tmp, "dependency.zip"))!!
            val dependent =
                aapt2.compileResDir(lib("dependent", "#FF00FF00"), File(tmp, "dependent.zip"))!!
            val manifest =
                File(tmp, "AndroidManifest.xml").apply {
                    writeText(
                        """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.overlay"><application/></manifest>"""
                    )
                }
            val linked =
                aapt2.link(
                    androidJar = sdk.androidJar(36),
                    mergedManifest = manifest,
                    compiledResourceArchives =
                        listOf(dependency, dependent), // lowest priority first
                    outputApk = File(tmp, "base.apk"),
                    rTxtOut = File(tmp, "R.txt"),
                    minSdk = 26,
                    targetSdk = 36,
                    versionCode = 1,
                    versionName = "1",
                )
            val dump =
                ProcessBuilder(
                        sdk.aapt2.absolutePath,
                        "dump",
                        "resources",
                        linked.baseApk.absolutePath,
                    )
                    .redirectErrorStream(true)
                    .start()
                    .inputStream
                    .bufferedReader()
                    .readText()
            val shared = dump.lines().dropWhile { "color/shared" !in it }.drop(1).first()
            assertTrue("#ff00ff00" in shared, "the dependent library wins: $shared")
            assertTrue("color/only_dependency" in dump && "color/only_dependent" in dump, dump)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun libraryPermissionsDebuggableAndExtractNativeLibsAreMerged() {
        val core =
            LibraryManifestInput(
                sourceLabel = "AAR androidx.core:core AndroidManifest.xml",
                xml =
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="androidx.core">
                        <permission
                            android:name="${'$'}{applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
                            android:protectionLevel="signature" />
                        <uses-permission android:name="${'$'}{applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" />
                        <uses-permission-sdk-23 android:name="android.permission.ACCESS_COARSE_LOCATION" />
                    </manifest>
                    """
                        .trimIndent(),
            )
        fun merge(debuggable: Boolean, userXml: String? = null) =
            ManifestMerger.merge(
                applicationId = "com.example.app",
                minSdk = 26,
                targetSdk = 36,
                versionCode = 1,
                versionName = "1",
                userManifestXml = userXml,
                libraryManifests = listOf(core, core.copy(sourceLabel = "a second copy")),
                debuggable = debuggable,
            )

        val debug = merge(debuggable = true)
        assertEquals(
            1,
            Regex(
                    """<permission [^>]*com\.example\.app\.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"""
                )
                .findAll(debug)
                .count(),
            debug,
        )
        assertTrue("""android:protectionLevel="signature"""" in debug, debug)
        assertTrue("<uses-permission-sdk-23" in debug, debug)
        assertTrue("""android:debuggable="true"""" in debug, debug)
        assertTrue("""android:extractNativeLibs="false"""" in debug, debug)

        val release = merge(debuggable = false)
        assertFalse("android:debuggable" in release, release)

        // A manifest that asks for extracted native libraries keeps them.
        val userWantsExtraction =
            merge(
                debuggable = false,
                userXml =
                    """
                    <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                        <application android:extractNativeLibs="true" />
                    </manifest>
                    """
                        .trimIndent(),
            )
        assertTrue(
            """android:extractNativeLibs="true"""" in userWantsExtraction,
            userWantsExtraction,
        )
    }

    @Test
    fun manifestMergerPreservesCrowSystemForegroundServiceAndSpecialUseProperty() {
        val plan =
            crow.codegen.app.findCrowAppPlan(
                listOf(
                    crow.codegen.app.AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.Ui
                        @CrowApplication fun boot() {}
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val generated =
            crow.codegen.app.generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    crow.codegen.app.CrowManifestOptions(
                        system =
                            crow.codegen.app.CrowSystemManifestConfig(
                                exactAlarms = true,
                                foregroundTypes = listOf("dataSync", "specialUse"),
                                specialUseReason = "Agent sync",
                            )
                    ),
            )
        val merged =
            ManifestMerger.merge(
                applicationId = "com.example.app",
                minSdk = 26,
                targetSdk = 36,
                versionCode = 1,
                versionName = "1.0",
                generatedManifestXml = generated,
                debuggable = true,
            )
        assertTrue("android.permission.SCHEDULE_EXACT_ALARM" in merged, merged)
        assertTrue("android.permission.FOREGROUND_SERVICE\"" in merged, merged)
        assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in merged, merged)
        assertTrue("android.permission.FOREGROUND_SERVICE_SPECIAL_USE" in merged, merged)
        assertTrue("""android:name="crow.system.CrowForegroundService"""" in merged, merged)
        assertTrue("""android:exported="false"""" in merged, merged)
        assertTrue("""android:foregroundServiceType="dataSync|specialUse"""" in merged, merged)
        assertTrue(
            """android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"""" in merged,
            merged,
        )
        assertTrue("""android:value="Agent sync"""" in merged, merged)
    }

    @Test
    fun androidBuildPipelineRejectsAndroidSystemWithoutCrowApplication() {
        val sdk =
            runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return // needs Android SDK
        val tmp = Files.createTempDirectory("crow-build-system-no-app-").toFile()
        try {
            File(tmp, "src/main/kotlin/com/example").apply { mkdirs() }
            File(tmp, "src/main/kotlin/com/example/App.kt")
                .writeText(
                    """
                    package com.example
                    import crow.runtime.CrowApp
                    import crow.runtime.Ui
                    @CrowApp @Ui fun Root() {}
                    """
                        .trimIndent()
                )
            File(tmp, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "no-app-sys",
                      "package": "com.example",
                      "android": {
                        "system": {
                          "exactAlarms": true
                        }
                      }
                    }
                    """
                        .trimIndent()
                )
            val res =
                AndroidBuildPipeline()
                    .build(
                        projectDir = tmp,
                        options =
                            AndroidBuildOptions(
                                androidSdkDir = sdk.sdkDir,
                                writeLockfile = false,
                            ),
                    )
            assertFalse(
                res.ok,
                "Build must fail when android.system is enabled without CrowApplication",
            )
            val msg = res.errorMessage.orEmpty()
            assertTrue("CrowApplication" in msg && "@CrowApplication" in msg, msg)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun androidBuildPipelineRejectsAndroidSystemWithoutCrowSystem() {
        val sdk =
            runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return // needs Android SDK
        val tmp = Files.createTempDirectory("crow-build-system-no-lib-").toFile()
        try {
            File(tmp, "src/main/kotlin/com/example").apply { mkdirs() }
            File(tmp, "src/main/kotlin/com/example/App.kt")
                .writeText(
                    """
                    package com.example
                    import crow.runtime.CrowApp
                    import crow.runtime.CrowApplication
                    import crow.runtime.Ui
                    @CrowApplication fun boot() {}
                    @CrowApp @Ui fun Root() {}
                    """
                        .trimIndent()
                )
            File(tmp, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "no-lib-sys",
                      "package": "com.example",
                      "android": { "system": { "notificationListener": true } }
                    }
                    """
                        .trimIndent()
                )
            val res =
                AndroidBuildPipeline()
                    .build(
                        projectDir = tmp,
                        options =
                            AndroidBuildOptions(
                                androidSdkDir = sdk.sdkDir,
                                writeLockfile = false,
                                // No dev agent: nothing to resolve, so the check runs offline.
                                hotReload = false,
                            ),
                    )
            // Android would accept the manifest and crash with ClassNotFoundException when it
            // binds CrowNotificationListenerService, so the build must stop here.
            assertFalse(res.ok, "Build must fail when android.system is enabled without crow-system")
            val msg = res.errorMessage.orEmpty()
            assertTrue("\"crow-system\": \"bom\"" in msg, msg)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun crowThemeResourcesWithSplashAndCrowUiAttrsCompileAndLinkCleanlyWithAapt2() {
        val sdk = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val tmp = Files.createTempDirectory("crow-splash-aapt2-").toFile()
        try {
            val aapt2 = Aapt2Driver(sdk.aapt2, File(tmp, "cache"))
            val crowUiAttrs =
                File("../crow-ui/src/main/res/values/attrs.xml").takeIf { it.isFile }
                    ?: File("crow-ui/src/main/res/values/attrs.xml")
            assertTrue(
                crowUiAttrs.isFile,
                "Missing crow-ui attrs.xml at ${crowUiAttrs.canonicalPath}",
            )
            val uiResDir = File(tmp, "crow-ui-res/values").apply { mkdirs() }
            crowUiAttrs.copyTo(File(uiResDir, "attrs.xml"))
            val uiCompiled =
                aapt2.compileResDir(File(tmp, "crow-ui-res"), File(tmp, "crow-ui.zip"))!!

            val themeDir = File(tmp, "theme-res")
            val files =
                crow.codegen.app.CrowThemeResources.files(
                    crow.codegen.app.CrowThemeConfig(
                        background = "#FFFFFF",
                        backgroundDark = "#09090B",
                        splash = true,
                        splashIcon = "@drawable/splash_mark",
                        splashIconBackground = "#1F1F23",
                    )
                )
            for ((path, content) in files) {
                File(themeDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            val themeCompiled = aapt2.compileResDir(themeDir, File(tmp, "theme.zip"))!!

            val appResDir = File(tmp, "app-res/drawable").apply { mkdirs() }
            File(appResDir, "splash_mark.xml")
                .writeText(
                    """
                    <vector xmlns:android="http://schemas.android.com/apk/res/android"
                        android:width="48dp" android:height="48dp"
                        android:viewportWidth="24" android:viewportHeight="24">
                        <path android:fillColor="#FFFFFFFF" android:pathData="M12,2L22,22L2,22Z"/>
                    </vector>
                    """
                        .trimIndent()
                )
            val appCompiled = aapt2.compileResDir(File(tmp, "app-res"), File(tmp, "app.zip"))!!

            val manifest =
                File(tmp, "AndroidManifest.xml").apply {
                    writeText(
                        """
                        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.splash">
                            <application android:theme="@style/Crow.Theme" />
                        </manifest>
                        """
                            .trimIndent()
                    )
                }
            val linked =
                aapt2.link(
                    androidJar = sdk.androidJar(36),
                    mergedManifest = manifest,
                    compiledResourceArchives = listOf(uiCompiled, themeCompiled, appCompiled),
                    outputApk = File(tmp, "base.apk"),
                    rTxtOut = File(tmp, "R.txt"),
                    minSdk = 26,
                    targetSdk = 36,
                    versionCode = 1,
                    versionName = "1.0",
                    extraPackages = listOf("crow.ui"),
                )
            val dump =
                ProcessBuilder(
                        sdk.aapt2.absolutePath,
                        "dump",
                        "resources",
                        linked.baseApk.absolutePath,
                    )
                    .redirectErrorStream(true)
                    .start()
                    .inputStream
                    .readBytes()
                    .decodeToString()
            assertTrue("attr/crowSplashBackground" in dump, dump)
            assertTrue("attr/crowSplashIcon" in dump, dump)
            assertTrue("attr/crowSplashIconBackground" in dump, dump)
            assertTrue("color/crow_window_background" in dump, dump)
            assertTrue("color/crow_splash_icon_background" in dump, dump)
            assertTrue("bool/crow_light_system_bars" in dump, dump)
            assertTrue("drawable/crow_splash_window_background" in dump, dump)
            assertTrue("style/Crow.Theme" in dump, dump)
            assertTrue(
                "(night)" in dump,
                "Expected values-night config in compiled resources:\n$dump",
            )
            assertTrue(
                "(v31)" in dump && "(v33)" in dump,
                "Expected v31 and v33 configs in compiled resources:\n$dump",
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun crowShortcutsResourcesCompileAndLinkCleanlyWithAapt2() {
        val sdk = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val tmp = Files.createTempDirectory("crow-shortcuts-aapt2-").toFile()
        try {
            val aapt2 = Aapt2Driver(sdk.aapt2, File(tmp, "cache"))
            val appResDir = File(tmp, "app-res/drawable").apply { mkdirs() }
            File(appResDir, "ic_new_chat.xml")
                .writeText(
                    """
                    <vector xmlns:android="http://schemas.android.com/apk/res/android"
                        android:width="24dp" android:height="24dp"
                        android:viewportWidth="24" android:viewportHeight="24">
                        <path android:fillColor="#FFFFFFFF" android:pathData="M12,2L22,22L2,22Z"/>
                    </vector>
                    """
                        .trimIndent()
                )
            val appValuesDir = File(tmp, "app-res/values").apply { mkdirs() }
            File(appValuesDir, "strings.xml")
                .writeText(
                    """<resources><string name="shortcut_search">Search</string></resources>"""
                )
            val appCompiled = aapt2.compileResDir(File(tmp, "app-res"), File(tmp, "app.zip"))!!

            val shortcutsDir = File(tmp, "shortcuts-res")
            val files =
                crow.codegen.app.CrowShortcutsResources.files(
                    shortcuts =
                        listOf(
                            crow.codegen.manifest.AndroidShortcutConfig(
                                id = "new_chat",
                                shortLabel = "New's \"A\" & 50%s",
                                longLabel = "Start a new chat",
                                disabledMessage = "Unavailable",
                                icon = "@drawable/ic_new_chat",
                                route = "/chat/new?draft=1&mode=fast",
                            ),
                            crow.codegen.manifest.AndroidShortcutConfig(
                                id = "search",
                                shortLabel = "@string/shortcut_search",
                                route = "raven://agent/primary",
                            ),
                        ),
                    applicationId = "com.example.sc",
                    launcherActivityClass = "com.example.sc.CrowMainActivity",
                )
            for ((path, content) in files) {
                File(shortcutsDir, path).apply { parentFile.mkdirs() }.writeText(content)
            }
            val shortcutsCompiled =
                aapt2.compileResDir(shortcutsDir, File(tmp, "shortcuts.zip"))!!

            val manifest =
                File(tmp, "AndroidManifest.xml").apply {
                    writeText(
                        """
                        <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.sc">
                            <application>
                                <activity android:name="com.example.sc.CrowMainActivity" android:exported="true">
                                    <meta-data
                                        android:name="android.app.shortcuts"
                                        android:resource="@xml/crow_shortcuts" />
                                </activity>
                            </application>
                        </manifest>
                        """
                            .trimIndent()
                    )
                }
            val linked =
                aapt2.link(
                    androidJar = sdk.androidJar(36),
                    mergedManifest = manifest,
                    compiledResourceArchives = listOf(shortcutsCompiled, appCompiled),
                    outputApk = File(tmp, "base.apk"),
                    rTxtOut = File(tmp, "R.txt"),
                    minSdk = 26,
                    targetSdk = 36,
                    versionCode = 1,
                    versionName = "1.0",
                )
            val dump =
                ProcessBuilder(
                        sdk.aapt2.absolutePath,
                        "dump",
                        "resources",
                        linked.baseApk.absolutePath,
                    )
                    .redirectErrorStream(true)
                    .start()
                    .inputStream
                    .readBytes()
                    .decodeToString()
            assertTrue("xml/crow_shortcuts" in dump, dump)
            assertTrue("string/crow_shortcut_new_chat_short_label" in dump, dump)
            assertTrue("string/crow_shortcut_new_chat_long_label" in dump, dump)
            assertTrue("string/crow_shortcut_new_chat_disabled_message" in dump, dump)

            val xmlTree =
                ProcessBuilder(
                        sdk.aapt2.absolutePath,
                        "dump",
                        "xmltree",
                        "--file",
                        "res/xml/crow_shortcuts.xml",
                        linked.baseApk.absolutePath,
                    )
                    .redirectErrorStream(true)
                    .start()
                    .inputStream
                    .readBytes()
                    .decodeToString()
            assertTrue("E: shortcuts" in xmlTree, xmlTree)
            assertTrue("crow-shortcut://chat/new?draft=1&mode=fast" in xmlTree, xmlTree)
            assertTrue("crow.system.SHORTCUT_ID" in xmlTree, xmlTree)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun androidBuildPipelineRejectsAndroidShortcutsWithoutCrowApp() {
        val sdk = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val tmp = Files.createTempDirectory("crow-build-shortcuts-no-app-").toFile()
        try {
            File(tmp, "src/main/kotlin/com/example").apply { mkdirs() }
            File(tmp, "src/main/kotlin/com/example/Plain.kt")
                .writeText("package com.example\nclass Plain\n")
            File(tmp, "src/main/AndroidManifest.xml")
                .writeText(
                    """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application /></manifest>"""
                )
            File(tmp, "crow.jsonc")
                .writeText(
                    """
                    {
                      "name": "no-app-sc",
                      "package": "com.example",
                      "android": {
                        "shortcuts": [
                          {"id": "home", "shortLabel": "Home", "route": "/"}
                        ]
                      }
                    }
                    """
                        .trimIndent()
                )
            val res =
                AndroidBuildPipeline()
                    .build(
                        projectDir = tmp,
                        options =
                            AndroidBuildOptions(
                                androidSdkDir = sdk.sdkDir,
                                writeLockfile = false,
                                hotReload = false,
                            ),
                    )
            assertFalse(res.ok, "Build must fail when android.shortcuts is set without @CrowApp")
            assertTrue(
                crow.codegen.app.CrowShortcutsResources.NEEDS_CROW_APP in res.errorMessage.orEmpty(),
                res.errorMessage,
            )
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun testResourcesBuilderRejectsShortcutsWithEmptyPackageInsteadOfLeadingDotActivity() {
        val sdk = runCatching { AndroidSdkLocator.locate() }.getOrNull() ?: return
        val tmp = Files.createTempDirectory("crow-build-shortcuts-empty-pkg-").toFile()
        try {
            val appKt =
                File(tmp, "src/main/kotlin/App.kt").apply {
                    parentFile.mkdirs()
                    writeText(
                        """
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent()
                    )
                }
            val manifest =
                crow.codegen.manifest.CrowManifest(
                    app =
                        crow.codegen.manifest.AppMetadata(
                            name = "empty-pkg-sc",
                            version = "1.0.0",
                            packageName = "",
                        ),
                    android =
                        crow.codegen.manifest.AndroidConfig(
                            applicationId = "com.example.sc",
                            shortcuts =
                                listOf(
                                    crow.codegen.manifest.AndroidShortcutConfig(
                                        id = "home",
                                        shortLabel = "Home",
                                        route = "/",
                                    )
                                ),
                        ),
                )
            val err =
                kotlin.test.assertFailsWith<crow.codegen.app.CrowAppException> {
                    crow.build.headless.TestResourcesBuilder.build(
                        projectDir = tmp,
                        manifest = manifest,
                        resolved =
                            crow.build.resolve.ResolvedGraph(
                                lock =
                                    crow.build.resolve.CrowLock(
                                        manifestHash = "test",
                                        repositories = emptyList(),
                                        artifacts = emptyMap(),
                                    ),
                                artifacts = emptyList(),
                                localProjects = emptyList(),
                            ),
                        mainSources = listOf(appKt),
                        androidSdkDir = sdk.sdkDir,
                        cacheDir = File(tmp, "cache"),
                    )
                }
            assertTrue(
                crow.codegen.app.CrowShortcutsResources.NEEDS_QUALIFIED_LAUNCHER_CLASS in
                    err.errors,
                err.errors.toString(),
            )
        } finally {
            tmp.deleteRecursively()
        }
    }
}
