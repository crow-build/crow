package crow.app.gradle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrowAppGeneratorTest {
    @Test
    fun parsesAnnotatedEntryAndGeneratesActivityAndManifest() {
        val sources =
            listOf(
                AppSource(
                    "com/example/App.kt",
                    """
                    package com.example

                    import crow.runtime.CrowApp
                    import crow.runtime.Ui

                    // @CrowApp in a comment must be ignored
                    @CrowApp(label = "My App", edgeToEdge = false, activityName = "MainActivity")
                    @Ui
                    public fun MyAppRoot() {}
                    """
                        .trimIndent(),
                )
            )
        val entry = findCrowAppEntry(sources)
        assertEquals("com.example", entry.packageName)
        assertEquals("MyAppRoot", entry.functionName)
        assertEquals("My App", entry.label)
        assertEquals(false, entry.edgeToEdge)
        assertEquals("MainActivity", entry.activityName)

        val kt = generateCrowActivityKotlin(entry, "com.example")
        assertTrue("public class MainActivity : CrowActivity()" in kt, kt)
        assertTrue("override val edgeToEdge: Boolean = false" in kt, kt)
        assertTrue("MyAppRoot()" in kt, kt)

        val xml = generateCrowAppManifest(entry, "com.example")
        assertTrue("""android:name="com.example.MainActivity"""" in xml, xml)
        assertTrue("""android:label="My App"""" in xml, xml)
        assertTrue("""android:enableOnBackInvokedCallback="true"""" in xml, xml)
        assertTrue("""android:allowBackup="false"""" in xml, xml)
        assertTrue("""android:supportsRtl="true"""" in xml, xml)
        assertTrue("""android:theme="@style/Crow.Theme"""" in xml, xml)
        assertTrue("""android:windowSoftInputMode="adjustResize"""" in xml, xml)
        assertTrue("""android.intent.action.MAIN""" in xml, xml)
        assertTrue("""android:name="com.example.CrowApplication"""" !in xml, xml)
    }

    @Test
    fun defaultsWhenBareAnnotationIsUsedAndQualifiesCrossPackageCall() {
        val entry =
            findCrowAppEntry(
                listOf(
                    AppSource(
                        "ui/Root.kt",
                        """
                        package com.example.ui
                        @CrowApp @Ui fun App() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        assertEquals("CrowMainActivity", entry.activityName)
        assertEquals(true, entry.edgeToEdge)
        assertEquals("", entry.label)

        val kt = generateCrowActivityKotlin(entry, "com.example")
        assertTrue("package com.example" in kt, kt)
        assertTrue("com.example.ui.App()" in kt, kt)

        val xml = generateCrowAppManifest(entry, "com.example")
        assertTrue("android:label=" !in xml, xml)
    }

    @Test
    fun tier2aInlineProcessResolvesZeroArgAndProcessHostConstructors() {
        // Zero-arg same-module store (like FolioStore)
        val zeroArgPlan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "crow/folio/FolioStore.kt",
                        """
                        package crow.folio
                        class FolioStore {
                            var count = 0
                        }
                        """
                            .trimIndent(),
                    ),
                    AppSource(
                        "crow/folio/FolioEntry.kt",
                        """
                        package crow.folio
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp(label = "Folio", process = FolioStore::class)
                        @Ui
                        fun FolioApp(store: FolioStore) {}
                        """
                            .trimIndent(),
                    ),
                )
            )
        val proc = assertNotNull(zeroArgPlan.process)
        assertEquals("CrowApplication", proc.className)
        assertEquals("crowApp", proc.accessor)
        assertEquals("FolioStore", proc.containerType)
        assertEquals("FolioStore()", proc.initExpression)

        val appKt = generateCrowApplicationKotlin(proc, "crow.folio")
        assertTrue("import crow.ui.node.CrowApplication as CrowBaseApplication" in appKt, appKt)
        assertTrue("public class CrowApplication : CrowBaseApplication()" in appKt, appKt)
        assertTrue("ensureProcessAttached()" in appKt, appKt)
        assertTrue("(FolioStore()).also { _instance = it }" in appKt, appKt)
        assertTrue("public val android.content.Context.crowApp: FolioStore" in appKt, appKt)

        val actKt = generateCrowActivityKotlin(zeroArgPlan.app!!, "crow.folio", proc)
        assertTrue("FolioApp((application as CrowApplication).instance)" in actKt, actKt)

        val xml = generateCrowAppManifest(zeroArgPlan, "crow.folio")
        assertTrue("""android:name="crow.folio.CrowApplication"""" in xml, xml)
        assertTrue("""android:label="Folio"""" in xml, xml)
        assertTrue("""android:theme="@style/Crow.Theme"""" in xml, xml)
        assertTrue("""android:name="crow.folio.CrowMainActivity"""" in xml, xml)

        // When src/main/AndroidManifest.xml declares theme & label, generated overlay omits them to
        // avoid merge conflicts.
        val existingAttrs =
            parseSourceManifestApplicationAttributes(
                """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:label="Custom" android:theme="@style/Custom" /></manifest>"""
            )
        val mergedOverlay =
            generateCrowAppManifest(zeroArgPlan, "crow.folio", existingAppAttrs = existingAttrs)
        assertTrue("""android:name="crow.folio.CrowApplication"""" in mergedOverlay, mergedOverlay)
        assertTrue("""android:theme=""" !in mergedOverlay, mergedOverlay)
        assertTrue(
            """<application android:name="crow.folio.CrowApplication" android:allowBackup="false" android:supportsRtl="true" android:enableOnBackInvokedCallback="true">""" in
                mergedOverlay,
            mergedOverlay,
        )

        // (ProcessHost) same-module container + Gradle DSL overrides
        val hostArgPlan =
            findCrowAppPlan(
                sources =
                    listOf(
                        AppSource(
                            "crow/folio/FolioProcess.kt",
                            """
                            package crow.folio
                            import crow.runtime.ProcessHost
                            class FolioProcess(val process: ProcessHost)
                            """
                                .trimIndent(),
                        ),
                        AppSource(
                            "crow/folio/FolioEntry.kt",
                            """
                            package crow.folio
                            import crow.runtime.CrowApp
                            import crow.runtime.Ui
                            @CrowApp(label = "Folio", process = FolioProcess::class)
                            @Ui fun FolioApp(app: FolioProcess) {}
                            """
                                .trimIndent(),
                        ),
                    ),
                applicationNameOverride = "FolioApplication",
                accessorOverride = "folio",
            )
        val proc2 = assertNotNull(hostArgPlan.process)
        assertEquals("FolioApplication", proc2.className)
        assertEquals("folio", proc2.accessor)
        assertEquals("FolioProcess(processHost)", proc2.initExpression)
        val appKt2 = generateCrowApplicationKotlin(proc2, "crow.folio")
        assertTrue("public class FolioApplication : CrowBaseApplication()" in appKt2, appKt2)
        assertTrue("public val android.content.Context.folio: FolioProcess" in appKt2, appKt2)
    }

    @Test
    fun tier2aExternalModuleProcessDefaultsToProcessHostArgAndDefaultParamsUseZeroArg() {
        val externalPlan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "app/App.kt",
                        """
                        package com.example
                        import com.external.ExternalContainer
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp(process = ExternalContainer::class)
                        @Ui fun App(c: ExternalContainer) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        assertEquals("ExternalContainer(processHost)", externalPlan.process!!.initExpression)
        val kt = generateCrowApplicationKotlin(externalPlan.process!!, "com.example")
        assertTrue("import com.external.ExternalContainer" in kt, kt)

        val defaultParamPlan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "app/Store.kt",
                        """
                        package com.example
                        class DefaultStore(val seed: List<Int> = emptyList())
                        """
                            .trimIndent(),
                    ),
                    AppSource(
                        "app/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui
                        @CrowApp(process = DefaultStore::class)
                        @Ui fun App(s: DefaultStore) {}
                        """
                            .trimIndent(),
                    ),
                )
            )
        assertEquals("DefaultStore()", defaultParamPlan.process!!.initExpression)
    }

    @Test
    fun tier2bStandaloneCrowApplicationSupportsUnitTypedAndNoCrowApp() {
        // Side-effect-only (Unit) with 0 @CrowApp (service-only / multi-Activity module)
        val unitOnly =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "app/Init.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost

                        @CrowApplication(className = "BgApplication")
                        fun initTelemetry(process: ProcessHost) {
                            if (!process.isMainProcess) return
                        }
                        """
                            .trimIndent(),
                    )
                )
            )
        assertNull(unitOnly.app)
        val proc = assertNotNull(unitOnly.process)
        assertNull(proc.containerType)
        assertEquals("BgApplication", proc.className)
        assertEquals("initTelemetry(processHost)", proc.initExpression)

        val appKt = generateCrowApplicationKotlin(proc, "com.example")
        assertTrue("initTelemetry(processHost)" in appKt, appKt)
        assertTrue("public val instance" !in appKt, appKt)
        assertTrue("Context." !in appKt, appKt)

        val xml = generateCrowAppManifest(unitOnly, "com.example")
        assertTrue("""android:name="com.example.BgApplication"""" in xml, xml)
        assertTrue("""android:enableOnBackInvokedCallback="true" />""" in xml, xml)
        assertTrue("<activity" !in xml, xml)

        // Typed @CrowApplication with empty accessor omits Context extension
        val typed =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "app/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost
                        import crow.runtime.Ui

                        class MyGraph

                        @CrowApplication(accessor = "")
                        fun createGraph(process: ProcessHost): MyGraph = MyGraph()

                        @CrowApp
                        @Ui fun App(graph: MyGraph) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val typedKt = generateCrowApplicationKotlin(typed.process!!, "com.example")
        assertTrue("public val instance: MyGraph" in typedKt, typedKt)
        assertTrue("(createGraph(processHost)).also { _instance = it }" in typedKt, typedKt)
        assertTrue("Context." !in typedKt, typedKt)
    }

    @Test
    fun rejectsAllInvalidCombinationsAndManifestAndroidNameConflict() {
        // Missing both
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(listOf(AppSource("Empty.kt", "package a\nfun foo() {}")))
        }
        // Duplicate @CrowApp
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(
                listOf(
                    AppSource("A.kt", "@CrowApp @Ui fun A() {}"),
                    AppSource("B.kt", "@CrowApp @Ui fun B() {}"),
                )
            )
        }
        // 1-arg @CrowApp without process container
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(listOf(AppSource("Bad.kt", "@CrowApp @Ui fun Bad(x: Int) {}")))
        }
        // Combining Tier 2A and Tier 2B
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "Both.kt",
                        """
                        package a
                        class Store
                        @CrowApplication fun init() {}
                        @CrowApp(process = Store::class) @Ui fun App(s: Store) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        }
        // @CrowApplication annotated @Ui
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(listOf(AppSource("BadUi.kt", "@Ui\n@CrowApplication\nfun init() {}")))
        }
        // @CrowApplication expression body without explicit return type
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(listOf(AppSource("NoRet.kt", "@CrowApplication fun create() = Any()")))
        }
        // @CrowApplication with >1 param
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(
                listOf(AppSource("TooMany.kt", "@CrowApplication fun init(a: Int, b: Int) {}"))
            )
        }
        // Same-module process class with >1 required constructor params
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "MultiArg.kt",
                        """
                        package a
                        class Complex(val a: Int, val b: String)
                        @CrowApp(process = Complex::class) @Ui fun App(c: Complex) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        }
        // Invalid accessor
        assertFailsWith<CrowAppException> {
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "BadAcc.kt",
                        """@CrowApplication(accessor = "123-bad") fun create(): String = "x"""",
                    )
                )
            )
        }
        // Manifest android:name conflict (ignores commented-out android:name)
        checkManifestApplicationNameConflict(
            """<manifest><!-- <application android:name=".Old" /> --><application android:label="Folio" /></manifest>""",
            "crow.folio.CrowApplication",
        )
        val err =
            assertFailsWith<CrowAppException> {
                checkManifestApplicationNameConflict(
                    """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application android:name=".LegacyApp" android:label="Folio" /></manifest>""",
                    "crow.folio.CrowApplication",
                )
            }
        assertTrue(".LegacyApp" in err.message!!, err.message)
    }

    @Test
    fun detectLauncherIconsAutoFindsMipmapAndDrawableIconsForZeroManifestApps() {
        val dir = java.nio.file.Files.createTempDirectory("crow-res-icons").toFile()
        try {
            assertEquals(null to null, detectLauncherIcons(dir))

            val mipmap = java.io.File(dir, "mipmap-anydpi-v26").apply { mkdirs() }
            java.io.File(mipmap, "ic_launcher.xml").writeText("<adaptive-icon/>")
            assertEquals("@mipmap/ic_launcher" to null, detectLauncherIcons(dir))

            java.io.File(mipmap, "ic_launcher_round.xml").writeText("<adaptive-icon/>")
            assertEquals(
                "@mipmap/ic_launcher" to "@mipmap/ic_launcher_round",
                detectLauncherIcons(dir),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun crowMediaManifestContributorEmitsBackgroundAudioServicePermissionsAndPip() {
        val plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/PlayerApp.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp(label = "Media")
                        @Ui fun PlayerApp() {}
                        """
                            .trimIndent(),
                    )
                )
            )

        // Default: no media entries emitted.
        val defaultXml = generateCrowAppManifest(plan, "com.example")
        assertTrue("FOREGROUND_SERVICE_MEDIA_PLAYBACK" !in defaultXml, defaultXml)
        assertTrue("CrowMediaSessionService" !in defaultXml, defaultXml)
        assertTrue("supportsPictureInPicture" !in defaultXml, defaultXml)

        // Both backgroundAudio and pictureInPicture enabled.
        val fullXml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        media =
                            CrowMediaManifestConfig(backgroundAudio = true, pictureInPicture = true)
                    ),
            )
        assertTrue(
            """<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />""" in
                fullXml,
            fullXml,
        )
        assertTrue(
            """<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />""" in
                fullXml,
            fullXml,
        )
        assertTrue("""android:name="crow.media.CrowMediaSessionService"""" in fullXml, fullXml)
        assertTrue("""android:foregroundServiceType="mediaPlayback"""" in fullXml, fullXml)
        assertTrue(
            """<action android:name="androidx.media3.session.MediaSessionService" />""" in fullXml,
            fullXml,
        )
        assertTrue("""android:supportsPictureInPicture="true"""" in fullXml, fullXml)

        // PiP only: emits supportsPictureInPicture without background service or permissions.
        val pipOnlyXml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        media =
                            CrowMediaManifestConfig(
                                backgroundAudio = false,
                                pictureInPicture = true,
                            )
                    ),
            )
        assertTrue("""android:supportsPictureInPicture="true"""" in pipOnlyXml, pipOnlyXml)
        assertTrue("CrowMediaSessionService" !in pipOnlyXml, pipOnlyXml)
        assertTrue("FOREGROUND_SERVICE_MEDIA_PLAYBACK" !in pipOnlyXml, pipOnlyXml)

        // Custom contributor hook composes cleanly.
        val customXml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        contributors =
                            listOf(
                                CrowManifestContributor { model ->
                                    model.copy(
                                        permissions =
                                            (model.permissions + "android.permission.WAKE_LOCK")
                                                .distinct()
                                    )
                                }
                            )
                    ),
            )
        assertTrue(
            """<uses-permission android:name="android.permission.WAKE_LOCK" />""" in customXml,
            customXml,
        )
    }
}
