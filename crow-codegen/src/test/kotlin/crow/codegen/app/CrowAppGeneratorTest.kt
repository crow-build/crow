package crow.codegen.app

import java.io.File
import java.nio.file.Files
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
    fun generatesTier2aAndTier2bApplicationAndMediaManifestContributions() {
        val plan =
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
        val proc = assertNotNull(plan.process)
        assertEquals("FolioApplication", proc.className)
        assertEquals("folio", proc.accessor)
        assertEquals("FolioProcess(processHost)", proc.initExpression)

        val appKt = generateCrowApplicationKotlin(proc, "crow.folio")
        assertTrue("public class FolioApplication : CrowBaseApplication()" in appKt, appKt)
        assertTrue("public val android.content.Context.folio: FolioProcess" in appKt, appKt)

        val actKt = generateCrowActivityKotlin(assertNotNull(plan.app), "crow.folio", proc)
        assertTrue("FolioApp((application as FolioApplication).instance)" in actKt, actKt)

        val xml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "crow.folio",
                options =
                    CrowManifestOptions(
                        media =
                            CrowMediaManifestConfig(backgroundAudio = true, pictureInPicture = true)
                    ),
            )
        assertTrue("""android:name="crow.folio.FolioApplication"""" in xml, xml)
        assertTrue("""android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK""" in xml, xml)
        assertTrue("""android:name="crow.media.CrowMediaSessionService"""" in xml, xml)
        assertTrue("""android:supportsPictureInPicture="true"""" in xml, xml)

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
                        fun initTelemetry(process: ProcessHost) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        assertNull(unitOnly.app)
        assertEquals("BgApplication", assertNotNull(unitOnly.process).className)
    }

    @Test
    fun detectsLauncherIconsAndRejectsManifestConflicts() {
        val dir = Files.createTempDirectory("crow-codegen-res-icons").toFile()
        try {
            assertEquals(null to null, detectLauncherIcons(dir))
            val mipmap = File(dir, "mipmap-anydpi-v26").apply { mkdirs() }
            File(mipmap, "ic_launcher.xml").writeText("<adaptive-icon/>")
            File(mipmap, "ic_launcher_round.xml").writeText("<adaptive-icon/>")
            assertEquals(
                "@mipmap/ic_launcher" to "@mipmap/ic_launcher_round",
                detectLauncherIcons(dir),
            )
        } finally {
            dir.deleteRecursively()
        }

        val attrs =
            parseSourceManifestApplicationAttributes(
                """<manifest><application android:label="Custom" android:theme="@style/Custom" /></manifest>"""
            )
        assertEquals(setOf("android:label", "android:theme"), attrs)

        val err =
            assertFailsWith<CrowAppException> {
                checkManifestApplicationNameConflict(
                    """<manifest><application android:name=".LegacyApp" /></manifest>""",
                    "com.example.CrowApplication",
                )
            }
        assertTrue(".LegacyApp" in err.message.orEmpty())
    }

    @Test
    fun findCrowAppPlanOrNullReturnsNullWithoutEntryPointAndStillThrowsOnInvalidAnnotations() {
        val plainSources =
            listOf(
                AppSource(
                    "com/example/MainActivity.kt",
                    """
                    package com.example
                    class MainActivity
                    """
                        .trimIndent(),
                )
            )
        assertNull(findCrowAppPlanOrNull(plainSources))
        assertFailsWith<CrowAppException> { findCrowAppPlan(plainSources) }

        val invalidSources =
            listOf(
                AppSource(
                    "com/example/Bad.kt",
                    """
                    package com.example
                    import crow.runtime.CrowApp
                    @CrowApp
                    class NotAFunction
                    """
                        .trimIndent(),
                )
            )
        assertFailsWith<CrowAppException> { findCrowAppPlanOrNull(invalidSources) }
    }

    @Test
    fun systemManifestContributorEmitsExactAlarmsForegroundServicePermissionsAndSpecialUseProperty() {
        val processPlan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost
                        import crow.runtime.Ui

                        @CrowApplication
                        fun initProcess(process: ProcessHost) {}

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )

        // Exact alarms + notificationListener + dataSync + specialUse + mediaProcessing.
        val fullXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        system =
                            CrowSystemManifestConfig(
                                exactAlarms = true,
                                foregroundTypes =
                                    listOf("dataSync", "specialUse", "mediaProcessing"),
                                specialUseReason = "Agent & inbox <sync>",
                                notificationListener = true,
                            )
                    ),
            )
        assertTrue("""android.permission.SCHEDULE_EXACT_ALARM""" in fullXml, fullXml)
        assertTrue("""android.permission.FOREGROUND_SERVICE"""" in fullXml, fullXml)
        assertTrue("""android.permission.FOREGROUND_SERVICE_DATA_SYNC""" in fullXml, fullXml)
        assertTrue("""android.permission.FOREGROUND_SERVICE_SPECIAL_USE""" in fullXml, fullXml)
        assertTrue("""android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING""" in fullXml, fullXml)
        assertTrue("""android:name="crow.system.CrowForegroundService"""" in fullXml, fullXml)
        assertTrue("""android:exported="false"""" in fullXml, fullXml)
        assertTrue(
            """android:foregroundServiceType="dataSync|specialUse|mediaProcessing"""" in fullXml,
            fullXml,
        )
        assertTrue(
            """android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"""" in fullXml,
            fullXml,
        )
        assertTrue("""android:value="Agent &amp; inbox &lt;sync&gt;"""" in fullXml, fullXml)
        assertTrue(
            """android:name="crow.system.CrowNotificationListenerService"""" in fullXml,
            fullXml,
        )
        assertTrue(
            """android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"""" in
                fullXml,
            fullXml,
        )
        assertTrue(
            """android:name="android.service.notification.NotificationListenerService"""" in fullXml,
            fullXml,
        )

        // Notification listener only: emits CrowNotificationListenerService (exported=true,
        // BIND_NOTIFICATION_LISTENER_SERVICE, NotificationListenerService intent filter) and zero
        // foreground-service or exact-alarm entries.
        val listenerOnlyXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        system = CrowSystemManifestConfig(notificationListener = true)
                    ),
            )
        assertTrue(
            """android:name="crow.system.CrowNotificationListenerService"""" in listenerOnlyXml,
            listenerOnlyXml,
        )
        assertTrue(
            """
                    <service
                        android:name="crow.system.CrowNotificationListenerService"
                        android:exported="true"
                        android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
                        <intent-filter>
                            <action android:name="android.service.notification.NotificationListenerService" />
                        </intent-filter>
                    </service>
            """
                .trimIndent()
                .lines()
                .joinToString("\n") { "        $it" } in listenerOnlyXml,
            listenerOnlyXml,
        )
        assertTrue("""CrowForegroundService""" !in listenerOnlyXml, listenerOnlyXml)
        assertTrue("""SCHEDULE_EXACT_ALARM""" !in listenerOnlyXml, listenerOnlyXml)

        // Notification listener off (default): zero listener or assistant entries (SYSTEM.md Principle 3).
        val defaultXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options = CrowManifestOptions(),
            )
        assertTrue("""CrowNotificationListenerService""" !in defaultXml, defaultXml)
        assertTrue("""BIND_NOTIFICATION_LISTENER_SERVICE""" !in defaultXml, defaultXml)
        assertTrue("""NotificationListenerService""" !in defaultXml, defaultXml)
        assertTrue("""CrowVoiceInteractionService""" !in defaultXml, defaultXml)
        assertTrue("""CrowVoiceInteractionSessionService""" !in defaultXml, defaultXml)
        assertTrue("""CrowRecognitionService""" !in defaultXml, defaultXml)
        assertTrue("""BIND_VOICE_INTERACTION""" !in defaultXml, defaultXml)
        assertTrue("""crow_voice_interaction""" !in defaultXml, defaultXml)
        assertTrue("""android.intent.action.ASSIST""" !in defaultXml, defaultXml)

        // Assistant only: emits VoiceInteractionService + VoiceInteractionSessionService +
        // RecognitionService + ACTION_ASSIST on launcher Activity, and zero notification listener,
        // foreground-service, or exact-alarm entries.
        val assistantOnlyXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        system = CrowSystemManifestConfig(assistant = true)
                    ),
            )
        assertTrue(
            """android:name="crow.system.CrowVoiceInteractionService"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:permission="android.permission.BIND_VOICE_INTERACTION"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:name="android.voice_interaction"""" in assistantOnlyXml &&
                """android:resource="@xml/crow_voice_interaction"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:name="android.service.voice.VoiceInteractionService"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:name="crow.system.CrowVoiceInteractionSessionService"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:name="crow.system.CrowRecognitionService"""" in assistantOnlyXml &&
                """android:name="android.speech.RecognitionService"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue(
            """android:name="android.intent.action.ASSIST"""" in assistantOnlyXml &&
                """android:name="android.intent.category.DEFAULT"""" in assistantOnlyXml,
            assistantOnlyXml,
        )
        assertTrue("""CrowNotificationListenerService""" !in assistantOnlyXml, assistantOnlyXml)
        assertTrue("""CrowForegroundService""" !in assistantOnlyXml, assistantOnlyXml)
        assertTrue("""SCHEDULE_EXACT_ALARM""" !in assistantOnlyXml, assistantOnlyXml)

        // Source-manifest overlay path also emits assistant services identically.
        val assistantOverlayXml =
            renderCrowManifest(
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(assistant = true),
                    existingAppAttrs = emptySet(),
                )
            )
        assertTrue(
            """android:name="crow.system.CrowVoiceInteractionService"""" in assistantOverlayXml,
            assistantOverlayXml,
        )
        assertTrue(
            """android:name="crow.system.CrowVoiceInteractionSessionService"""" in assistantOverlayXml,
            assistantOverlayXml,
        )
        assertTrue(
            """android:name="crow.system.CrowRecognitionService"""" in assistantOverlayXml,
            assistantOverlayXml,
        )
        assertTrue(
            """android:resource="@xml/crow_voice_interaction"""" in assistantOverlayXml,
            assistantOverlayXml,
        )

        // Source-manifest overlay path also emits CrowNotificationListenerService identically.
        val overlayXml =
            renderCrowManifest(
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(notificationListener = true),
                    existingAppAttrs = emptySet(),
                )
            )
        assertTrue(
            """android:name="crow.system.CrowNotificationListenerService"""" in overlayXml,
            overlayXml,
        )
        assertTrue(
            """android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"""" in
                overlayXml,
            overlayXml,
        )
        assertTrue(
            """android:name="android.service.notification.NotificationListenerService"""" in
                overlayXml,
            overlayXml,
        )

        // Without specialUse: no PROPERTY_SPECIAL_USE_FGS_SUBTYPE and no SCHEDULE_EXACT_ALARM.
        val syncOnlyXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        system =
                            CrowSystemManifestConfig(
                                exactAlarms = false,
                                foregroundTypes = listOf("dataSync"),
                            )
                    ),
            )
        assertTrue("""android.permission.SCHEDULE_EXACT_ALARM""" !in syncOnlyXml, syncOnlyXml)
        assertTrue(
            """android.permission.FOREGROUND_SERVICE_DATA_SYNC""" in syncOnlyXml,
            syncOnlyXml,
        )
        assertTrue(
            """android:name="crow.system.CrowForegroundService"""" in syncOnlyXml,
            syncOnlyXml,
        )
        assertTrue("""android:exported="false"""" in syncOnlyXml, syncOnlyXml)
        assertTrue("""android:foregroundServiceType="dataSync"""" in syncOnlyXml, syncOnlyXml)
        assertTrue("""PROPERTY_SPECIAL_USE_FGS_SUBTYPE""" !in syncOnlyXml, syncOnlyXml)

        // Exact alarms only: no foreground service or FOREGROUND_SERVICE permission.
        val alarmOnlyXml =
            generateCrowAppManifest(
                plan = processPlan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(system = CrowSystemManifestConfig(exactAlarms = true)),
            )
        assertTrue("""android.permission.SCHEDULE_EXACT_ALARM""" in alarmOnlyXml, alarmOnlyXml)
        assertTrue("""CrowForegroundService""" !in alarmOnlyXml, alarmOnlyXml)
        assertTrue("""FOREGROUND_SERVICE""" !in alarmOnlyXml, alarmOnlyXml)

        // Contributor validation rejects invalid type and missing/forbidden specialUseReason.
        assertFailsWith<CrowAppException> {
            CrowSystemManifestContributor.validate(
                CrowSystemManifestConfig(foregroundTypes = listOf("shortService"))
            )
        }
        assertFailsWith<CrowAppException> {
            CrowSystemManifestContributor.validate(
                CrowSystemManifestConfig(foregroundTypes = listOf("specialUse"))
            )
        }
        assertFailsWith<CrowAppException> {
            CrowSystemManifestContributor.validate(
                CrowSystemManifestConfig(
                    foregroundTypes = listOf("dataSync"),
                    specialUseReason = "Unneeded",
                )
            )
        }
    }

    @Test
    fun systemRequiresGeneratedOrManifestConfiguredCrowApplication() {
        val tier1Plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui
                        @CrowApp @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val tier2Plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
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
        val enabled = CrowSystemManifestConfig(exactAlarms = true)
        val fgEnabled = CrowSystemManifestConfig(foregroundTypes = listOf("dataSync"))
        val listenerEnabled = CrowSystemManifestConfig(notificationListener = true)
        val assistantEnabled = CrowSystemManifestConfig(assistant = true)
        val disabled = CrowSystemManifestConfig()

        // Tier 1 without manifest android:name fails with instructions.
        for (cfg in listOf(enabled, fgEnabled, listenerEnabled, assistantEnabled)) {
            val ex =
                assertFailsWith<CrowAppException> {
                    checkSystemRequiresCrowApplication(cfg, tier1Plan, null)
                }
            val msg = ex.message.orEmpty()
            assertTrue("@CrowApplication" in msg && "CrowApplication" in msg, msg)
        }
        // User manifest without android:name on <application> still fails.
        assertFailsWith<CrowAppException> {
            checkSystemRequiresCrowApplication(
                enabled,
                tier1Plan,
                """<manifest><application android:label="Demo" /></manifest>""",
            )
        }

        // Disabled system config is allowed on Tier 1.
        checkSystemRequiresCrowApplication(disabled, tier1Plan, null)

        // Generated CrowApplication (Tier 2) passes.
        checkSystemRequiresCrowApplication(enabled, tier2Plan, null)
        checkSystemRequiresCrowApplication(fgEnabled, tier2Plan, null)
        checkSystemRequiresCrowApplication(listenerEnabled, tier2Plan, null)
        checkSystemRequiresCrowApplication(assistantEnabled, tier2Plan, null)

        // Manually declared <application android:name="..."> (Tier 3) passes.
        checkSystemRequiresCrowApplication(
            enabled,
            null,
            """<manifest><application android:name=".MyCrowApplication" /></manifest>""",
        )
    }

    @Test
    fun deepLinksBecomeViewIntentFiltersOnTheLaunchActivity() {
        val plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val xml =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options =
                    CrowManifestOptions(
                        deepLinks = listOf("raven://agent", "https://example.com/app")
                    ),
            )
        val custom =
            """
            |            <intent-filter>
            |                <action android:name="android.intent.action.VIEW" />
            |                <category android:name="android.intent.category.DEFAULT" />
            |                <category android:name="android.intent.category.BROWSABLE" />
            |                <data android:scheme="raven" android:host="agent" />
            |            </intent-filter>
            """
                .trimMargin()
        val web =
            """
            |            <intent-filter android:autoVerify="true">
            |                <action android:name="android.intent.action.VIEW" />
            |                <category android:name="android.intent.category.DEFAULT" />
            |                <category android:name="android.intent.category.BROWSABLE" />
            |                <data android:scheme="https" android:host="example.com" android:pathPrefix="/app" />
            |            </intent-filter>
            """
                .trimMargin()
        assertTrue(custom in xml, xml)
        assertTrue(web in xml, xml)
        // Both sit inside the launch activity, after its MAIN/LAUNCHER filter.
        val activity = xml.substringAfter("<activity").substringBefore("</activity>")
        assertTrue("android.intent.category.LAUNCHER" in activity, xml)
        assertTrue(custom in activity && web in activity, xml)

        // A malformed entry fails the build instead of being dropped.
        val bad =
            assertFailsWith<CrowAppException> {
                generateCrowAppManifest(
                    plan = plan,
                    targetPackage = "com.example",
                    options = CrowManifestOptions(deepLinks = listOf("raven://agent?x=1")),
                )
            }
        assertTrue("raven://agent?x=1" in bad.errors.single(), bad.errors.toString())

        // Without @CrowApp there is no generated activity to give the links to.
        val processOnly =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/Process.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApplication
                        import crow.runtime.ProcessHost

                        @CrowApplication
                        fun initProcess(process: ProcessHost) {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val noApp =
            assertFailsWith<CrowAppException> {
                generateCrowAppManifest(
                    plan = processOnly,
                    targetPackage = "com.example",
                    options = CrowManifestOptions(deepLinks = listOf("raven://agent")),
                )
            }
        assertEquals(listOf(CrowDeepLinks.NEEDS_CROW_APP), noApp.errors)
        val noAppOverlay =
            assertFailsWith<CrowAppException> {
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(),
                    existingAppAttrs = emptySet(),
                    deepLinks = listOf("raven://agent"),
                )
            }
        assertEquals(listOf(CrowDeepLinks.NEEDS_CROW_APP), noAppOverlay.errors)
    }

    @Test
    fun queryLauncherAppsAddsOneLauncherQueryAndNothingWhenOff() {
        val plan =
            findCrowAppPlan(
                listOf(
                    AppSource(
                        "com/example/App.kt",
                        """
                        package com.example
                        import crow.runtime.CrowApp
                        import crow.runtime.Ui

                        @CrowApp
                        @Ui fun Root() {}
                        """
                            .trimIndent(),
                    )
                )
            )
        val query =
            """
            |    <queries>
            |        <intent><action android:name="android.intent.action.MAIN" /><category android:name="android.intent.category.LAUNCHER" /></intent>
            |    </queries>
            """
                .trimMargin()
        val on =
            generateCrowAppManifest(
                plan = plan,
                targetPackage = "com.example",
                options = CrowManifestOptions(queryLauncherApps = true),
            )
        assertTrue(query in on, on)
        assertTrue("QUERY_ALL_PACKAGES" !in on, on)
        val off = generateCrowAppManifest(plan = plan, targetPackage = "com.example")
        assertTrue("<queries>" !in off, off)

        // A hand-written manifest gets it through the overlay too; it needs no @CrowApp.
        val overlay =
            renderCrowManifest(
                buildSourceManifestOverlayModel(
                    theme = CrowThemeResources.THEME,
                    permissions = emptyList(),
                    backgroundAudio = false,
                    system = CrowSystemManifestConfig(),
                    existingAppAttrs = emptySet(),
                    queryLauncherApps = true,
                )
            )
        assertTrue(query in overlay, overlay)
    }

    @Test
    fun deepLinkParserTakesSchemeHostAndPathAndRefusesWhatAFilterCannotMatch() {
        assertEquals(DeepLink("raven", "agent", null), CrowDeepLinks.parse("raven://agent"))
        assertEquals(DeepLink("raven", "agent", null), CrowDeepLinks.parse("raven://agent/"))
        assertEquals(
            DeepLink("https", "shop.example.com", "/orders/new"),
            CrowDeepLinks.parse("https://shop.example.com/orders/new"),
        )
        assertTrue(DeepLink("http", "a.b", null).autoVerify)
        assertTrue(!DeepLink("raven", "agent", null).autoVerify)
        for (bad in
            listOf(
                "raven://", // no host: would claim every raven:// link
                "raven:agent",
                "Raven://agent", // Android matches schemes case-sensitively
                "raven://Agent",
                "raven://agent?tab=1",
                "raven://agent#top",
                "raven://agent/a b",
                "1raven://agent",
                "",
            )) {
            assertNull(CrowDeepLinks.parse(bad), bad)
        }
    }

    @Test
    fun capabilityFlagsNeedTheLibraryThatHoldsTheirServices() {
        val none = CrowSystemManifestConfig()
        val media = CrowMediaManifestConfig(backgroundAudio = true)
        // Every android.system flag declares a crow-system class.
        for (system in
            listOf(
                CrowSystemManifestConfig(exactAlarms = true),
                CrowSystemManifestConfig(foregroundTypes = listOf("dataSync")),
                CrowSystemManifestConfig(notificationListener = true),
                CrowSystemManifestConfig(assistant = true),
            )) {
            val ex =
                assertFailsWith<CrowAppException> {
                    checkCapabilityLibraries(system, CrowMediaManifestConfig(), setOf("crow-ui"))
                }
            assertTrue("\"crow-system\": \"bom\"" in ex.message.orEmpty(), ex.message)
            // Present directly, transitively or with a group prefix: passes.
            checkCapabilityLibraries(system, CrowMediaManifestConfig(), setOf("crow-system"))
            checkCapabilityLibraries(system, CrowMediaManifestConfig(), setOf("build.crow:crow-system"))
        }
        // Background audio declares crow-media's service; picture-in-picture declares no class.
        val ex = assertFailsWith<CrowAppException> { checkCapabilityLibraries(none, media, emptySet()) }
        assertTrue("\"crow-media\": \"bom\"" in ex.message.orEmpty(), ex.message)
        checkCapabilityLibraries(none, media, setOf("crow-media"))
        checkCapabilityLibraries(none, CrowMediaManifestConfig(pictureInPicture = true), emptySet())
        // Both missing: both reported.
        val both =
            assertFailsWith<CrowAppException> {
                checkCapabilityLibraries(CrowSystemManifestConfig(exactAlarms = true), media, emptySet())
            }
        assertEquals(2, both.errors.size)
        // Nothing enabled: nothing needed.
        checkCapabilityLibraries(none, CrowMediaManifestConfig(), emptySet())
    }
}
