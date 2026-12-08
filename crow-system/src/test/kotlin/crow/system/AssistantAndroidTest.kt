package crow.system

import android.app.assist.AssistContent
import android.app.assist.AssistStructure
import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionSession
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.View
import crow.signals.SignalInspection
import crow.signals.effect
import crow.signals.flush
import crow.signals.runWithOwner
import crow.signals.subscriberCount
import crow.ui.node.CrowApplication
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = CrowApplication::class)
class AssistantAndroidTest {

    @Test
    fun sdk35RoleDetectionUsesRoleManagerAndRefreshesOnForeground() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val roleManager = app.getSystemService(RoleManager::class.java)
        assertNotNull(roleManager)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val special = process.permissions.special(SpecialAccess.AssistantRole)
            val isDefault = process.assistant.isDefaultAssistant
            assertSame(special, isDefault)
            assertFalse(special.peek())

            val log = ArrayList<Boolean>()
            runWithOwner(process.owner) {
                effect({ special.value }) { v, _ -> log += v }
            }
            flush()
            assertEquals(listOf(false), log)

            // Grant ROLE_ASSISTANT while backgrounded -> updates on foreground return.
            ctrl.pause().stop()
            assertFalse(process.isForeground.peek())
            shadowOf(roleManager).addHeldRole(RoleManager.ROLE_ASSISTANT)
            ctrl.restart().resume()
            assertTrue(process.isForeground.peek())
            assertTrue(special.peek())
            assertTrue(isDefault.peek())
            assertEquals(listOf(false, true), log)

            // Revoke ROLE_ASSISTANT while backgrounded -> updates on foreground return.
            ctrl.pause().stop()
            shadowOf(roleManager).removeHeldRole(RoleManager.ROLE_ASSISTANT)
            ctrl.restart().resume()
            assertFalse(special.peek())
            assertFalse(isDefault.peek())
            assertEquals(listOf(false, true, false), log)

            // openSettings opens Settings.ACTION_VOICE_INPUT_SETTINGS.
            assertTrue(process.permissions.openSettings(SpecialAccess.AssistantRole))
            val started = shadowOf(ctrl.get()).nextStartedActivity
            assertNotNull(started)
            assertEquals(Settings.ACTION_VOICE_INPUT_SETTINGS, started.action)
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [29])
    fun sdk29UsesRoleManager() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val roleManager = app.getSystemService(RoleManager::class.java)
        assertNotNull(roleManager)
        assertFalse(AssistantAllowedSource.queryAndroidAllowed(app, sdkInt = 29))

        shadowOf(roleManager).addHeldRole(RoleManager.ROLE_ASSISTANT)
        assertTrue(AssistantAllowedSource.queryAndroidAllowed(app, sdkInt = 29))
    }

    @Test
    @Config(sdk = [28])
    fun sdk28RoleDetectionReadsSecureSettingsAssistantAndVoiceInteractionService() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val expected = AssistantAllowedSource.serviceComponent(app.packageName)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val special = process.permissions.special(SpecialAccess.AssistantRole)
            val isDefault = process.assistant.isDefaultAssistant
            assertSame(special, isDefault)
            assertFalse(special.peek())

            // Another app's assistant component must NOT match.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_ASSISTANT,
                "com.other.app/com.other.app.OtherAssistant",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())

            // Another service class in our own package must NOT match either.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_ASSISTANT,
                "${app.packageName}/${app.packageName}.OtherService",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())

            // Exact CrowVoiceInteractionService in Settings.Secure "assistant" matches.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_ASSISTANT,
                expected.flattenToString(),
            )
            ctrl.restart().resume()
            assertTrue(special.peek())
            assertTrue(isDefault.peek())

            // Clearing "assistant" and setting "voice_interaction_service" also matches.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_ASSISTANT,
                "",
            )
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_VOICE_INTERACTION_SERVICE,
                expected.flattenToShortString(),
            )
            ctrl.restart().resume()
            assertTrue(special.peek())

            // Clearing both transitions back to false.
            ctrl.pause().stop()
            Settings.Secure.putString(
                app.contentResolver,
                AssistantAllowedSource.SECURE_VOICE_INTERACTION_SERVICE,
                "",
            )
            ctrl.restart().resume()
            assertFalse(special.peek())
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun openSettingsFallsBackToDefaultAppsAndReturnsFalseWhenBackgrounded() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost

        // Backgrounded -> returns false without launching.
        assertFalse(process.isForeground.peek())
        assertFalse(process.permissions.openSettings(SpecialAccess.AssistantRole))

        // Foreground fallback when ACTION_VOICE_INPUT_SETTINGS throws ActivityNotFoundException.
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val attemptedActions = ArrayList<String>()
            ctrl.get().startActivityHook = java.util.function.Consumer { intent ->
                val action = intent.action ?: ""
                attemptedActions += action
                if (action == Settings.ACTION_VOICE_INPUT_SETTINGS) {
                    throw ActivityNotFoundException("Simulated missing VOICE_INPUT_SETTINGS")
                }
            }
            assertTrue(process.permissions.openSettings(SpecialAccess.AssistantRole))
            assertEquals(
                listOf(
                    Settings.ACTION_VOICE_INPUT_SETTINGS,
                    Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                ),
                attemptedActions,
            )
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @Test
    fun voiceInteractionServiceReadyAndShutdownUpdateDefaultAssistantSignal() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val isDefault = process.assistant.isDefaultAssistant
        assertFalse(isDefault.peek())

        val svc = Robolectric.buildService(CrowVoiceInteractionService::class.java).create().get()
        svc.onReady()
        assertTrue(isDefault.peek())

        // Android is told never to collect a screenshot, and no assist data while screen text is
        // off; turning screen text on lifts only the assist-data limit.
        val noAssistNoScreenshot =
            VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
        assertEquals(noAssistNoScreenshot, svc.appliedDisabledShowContext)
        process.assistant.screenTextEnabled = true
        assertEquals(VoiceInteractionSession.SHOW_WITH_SCREENSHOT, svc.appliedDisabledShowContext)
        process.assistant.screenTextEnabled = false
        assertEquals(noAssistNoScreenshot, svc.appliedDisabledShowContext)

        svc.onShutdown()
        assertFalse(isDefault.peek())
        // A shut-down service is no longer told anything.
        process.assistant.screenTextEnabled = true
        assertEquals(noAssistNoScreenshot, svc.appliedDisabledShowContext)
        process.assistant.screenTextEnabled = false
    }

    @Test
    @Suppress("DEPRECATION")
    fun sessionOpensTheAppWithoutScreenTextWhenAssistDataNeverArrives() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val assistant = app.processHost.assistant
        assistant.screenTextEnabled = true
        assistant.deepLinkScheme = "raven"
        val invocations = ArrayList<AssistInvocation>()
        assistant.onAssist { invocations += it }
        val launched = ArrayList<Intent>()
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-timeout" }
                activityLauncher = { launched += it }
                onSessionFinished = {}
            }

        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.ASSIST_TIMEOUT_MILLIS - 1))
        assertTrue(invocations.isEmpty())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
        assertNull(invocations.single().snapshot)
        assertEquals(Uri.parse("raven://assistant?token=tok-timeout"), launched.single().data)

        // Late assist data is ignored: one invocation, one launch.
        session.onHandleAssist(Bundle(), null, AssistContent())
        assertEquals(1, invocations.size)
        assertEquals(1, launched.size)
        session.onDestroy()
        assistant.screenTextEnabled = false
    }

    @Test
    fun sessionServiceCreatesCrowVoiceInteractionSessionAndRecognitionStubReportsErrorClient() {
        val sessionSvc =
            Robolectric.buildService(CrowVoiceInteractionSessionService::class.java).create().get()
        val session = sessionSvc.onNewSession(null)
        assertIs<CrowVoiceInteractionSession>(session)

        // Verify RecognitionService stub reports ERROR_CLIENT.
        val recogSvc = Robolectric.buildService(CrowRecognitionService::class.java).create().get()
        val reportedErrors = ArrayList<Int>()
        val callback = newCallbackProxy(recogSvc, reportedErrors)
        recogSvc.dispatchStartListeningForTest(Intent(), callback)
        recogSvc.dispatchStopListeningForTest(callback)
        assertEquals(
            listOf(SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_CLIENT),
            reportedErrors,
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun sessionWithScreenTextOffNeverReadsAssistStructureAndOpensDeepLink() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assertFalse(assistant.screenTextEnabled)
        assistant.deepLinkScheme = "raven"

        val invocations = ArrayList<AssistInvocation>()
        assistant.onAssist { invocations += it }

        val launchedIntents = ArrayList<Intent>()
        var finishedCount = 0
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-off-1" }
                activityLauncher = { launchedIntents += it }
                onSessionFinished = { finishedCount++ }
            }

        // Spy structure proves AssistStructure is NEVER accessed when screenTextEnabled=false.
        var structureReadCount = 0
        val spyStructure =
            object : AssistStructure() {
                override fun getWindowNodeCount(): Int {
                    structureReadCount++
                    return 0
                }
            }

        // Case 1: onShow with SHOW_WITH_ASSIST while screenTextEnabled=false does NOT launch
        // synchronously inside onShow (avoiding the doShow()/BAL race), and an onHandleAssist
        // arriving BEFORE window-ready STILL never touches structure (Decision 10C).
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        assertTrue(launchedIntents.isEmpty())
        assertEquals(0, finishedCount)
        session.onHandleAssist(Bundle(), spyStructure, AssistContent())
        assertEquals(0, structureReadCount)

        idleWindowReady()

        assertEquals(0, structureReadCount)
        assertEquals(1, invocations.size)
        assertEquals("tok-off-1", invocations.single().token)
        assertNull(invocations.single().snapshot)
        assertEquals(1, launchedIntents.size)
        assertEquals(Intent.ACTION_VIEW, launchedIntents.single().action)
        assertEquals(Uri.parse("raven://assistant?token=tok-off-1"), launchedIntents.single().data)
        assertEquals(app.packageName, launchedIntents.single().`package`)
        // Session stays alive while waiting for foreground confirmation.
        assertEquals(0, finishedCount)

        // Case 2: direct onHandleAssist without prior onShow while screenTextEnabled=false STILL
        // never touches structure and opens once the window-ready timeout elapses.
        val directSession =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-off-2" }
                activityLauncher = { launchedIntents += it }
                onSessionFinished = { finishedCount++ }
            }
        directSession.onHandleAssist(Bundle(), spyStructure, AssistContent())
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.WINDOW_READY_TIMEOUT_MILLIS))
        assertEquals(0, structureReadCount)
        assertEquals(2, invocations.size)
        assertEquals("tok-off-2", invocations[1].token)
        assertNull(invocations[1].snapshot)

        // Screenshot callback is unconditionally ignored.
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        session.onHandleScreenshot(bmp)
        assertEquals(2, invocations.size)

        session.onDestroy()
        directSession.onDestroy()
    }

    @Test
    @Suppress("DEPRECATION")
    fun sessionWithScreenTextOnHandlesNullFlagSecureStructureCleanly() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.screenTextEnabled = true
        assistant.deepLinkScheme = "raven"

        val invocations = ArrayList<AssistInvocation>()
        assistant.onAssist { invocations += it }

        val launched = ArrayList<Intent>()
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-secure" }
                activityLauncher = { launched += it }
                onSessionFinished = {}
            }

        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        // Waiting for onHandleAssist — not delivered yet even after window is ready.
        assertTrue(invocations.isEmpty())

        // Android delivers null AssistStructure for FLAG_SECURE windows.
        val content = AssistContent().apply { webUri = Uri.parse("https://bank.example/vault?secret=1") }
        session.onHandleAssist(Bundle(), null, content)

        assertEquals(1, invocations.size)
        assertEquals("tok-secure", invocations.single().token)
        assertNull(invocations.single().snapshot)
        assertEquals(Uri.parse("raven://assistant?token=tok-secure"), launched.single().data)

        session.onDestroy()
        assistant.screenTextEnabled = false
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionDefersLaunchUntilWindowShownAndFinishesOnForeground() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        val launched = ArrayList<Intent>()
        var finishedCount = 0
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-happy" }
                activityLauncher = { launched += it }
                onSessionFinished = { finishedCount++ }
            }
        session.onCreateContentView()

        // 1. onShow does NOT launch or finish synchronously (prevents AOSP doShow/BAL race).
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        assertTrue(launched.isEmpty())
        assertEquals(0, finishedCount)
        assertEquals(View.GONE, session.fallbackCardView?.visibility)

        // 2. After window-ready window, launch fires once; session stays open awaiting
        // foreground confirmation and fallback card stays hidden.
        idleWindowReady()
        assertEquals(1, launched.size)
        assertEquals(Uri.parse("raven://assistant?token=tok-happy"), launched.single().data)
        assertEquals(0, finishedCount)
        assertEquals(View.GONE, session.fallbackCardView?.visibility)
        assertEquals(baselineSubscribers + 1, subscriberCount(process.isForeground))

        // 3. App foregrounding immediately finishes session and cleans up isForeground observer.
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            assertTrue(process.isForeground.peek())
            assertEquals(1, finishedCount)
            assertEquals(View.GONE, session.fallbackCardView?.visibility)
            assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        } finally {
            ctrl.pause().stop().destroy()
            session.onDestroy()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionAlreadyInForegroundLaunchesAndFinishesWithoutFallbackCard() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            assertTrue(process.isForeground.peek())
            val launched = ArrayList<Intent>()
            var finishedCount = 0
            val session =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-fg" }
                    activityLauncher = { launched += it }
                    onSessionFinished = { finishedCount++ }
                }
            session.onCreateContentView()

            session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            assertTrue(launched.isEmpty())
            assertEquals(0, finishedCount)

            idleWindowReady()

            assertEquals(1, launched.size)
            assertEquals(Uri.parse("raven://assistant?token=tok-fg"), launched.single().data)
            assertEquals(1, finishedCount)
            assertEquals(View.GONE, session.fallbackCardView?.visibility)
            assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
            session.onDestroy()
        } finally {
            ctrl.pause().stop().destroy()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionShowsFallbackPromptWhenBlockedAndOpensAppOnTap() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        val launched = ArrayList<Intent>()
        var finishedCount = 0
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-blocked" }
                activityLauncher = { launched += it }
                onSessionFinished = { finishedCount++ }
            }
        session.onCreateContentView()

        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        assertEquals(1, launched.size)
        assertEquals(View.GONE, session.fallbackCardView?.visibility)

        // Stay backgrounded past LAUNCH_VERIFY_TIMEOUT_MILLIS -> FallbackPrompt appears.
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))
        assertEquals(CrowVoiceInteractionSession.SessionState.FallbackPrompt, session.currentState)
        assertEquals(View.VISIBLE, session.fallbackCardView?.visibility)
        assertTrue(session.fallbackPrimaryButton?.text?.toString()?.startsWith("Open ") == true)
        assertEquals("Allow instant open", session.fallbackSecondaryButton?.text?.toString())
        assertEquals(View.VISIBLE, session.fallbackSecondaryButton?.visibility)
        assertEquals(0, finishedCount)

        // Tapping "Open <App>" retries launch; foregrounding finishes session with zero leaks.
        session.fallbackPrimaryButton?.performClick()
        assertEquals(2, launched.size)
        assertEquals(Uri.parse("raven://assistant?token=tok-blocked"), launched[1].data)

        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            assertEquals(1, finishedCount)
            assertEquals(View.GONE, session.fallbackCardView?.visibility)
            assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        } finally {
            ctrl.pause().stop().destroy()
            session.onDestroy()
        }
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionTransitionsToManualGuidanceWhenFallbackOpenIsAlsoBlocked() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        for (miui in listOf(true, false)) {
            var finishedCount = 0
            val session =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-b2-$miui" }
                    activityLauncher = {}
                    onSessionFinished = { finishedCount++ }
                    isMiuiDevice = { miui }
                }
            session.onCreateContentView()

            session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            idleWindowReady()
            shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))
            assertEquals(CrowVoiceInteractionSession.SessionState.FallbackPrompt, session.currentState)

            // Tap "Open" while OS still blocks background activity launch.
            session.fallbackPrimaryButton?.performClick()
            assertEquals(
                CrowVoiceInteractionSession.SessionState.VerifyingFallbackOpenApp,
                session.currentState,
            )
            // Must NOT prematurely flip to manual guidance before LAUNCH_VERIFY_TIMEOUT_MILLIS
            // (matches real cold Activity start timing).
            shadowOf(android.os.Looper.getMainLooper())
                .idleFor(
                    java.time.Duration.ofMillis(
                        CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS - 1
                    )
                )
            assertEquals(
                CrowVoiceInteractionSession.SessionState.VerifyingFallbackOpenApp,
                session.currentState,
            )
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))

            assertEquals(
                CrowVoiceInteractionSession.SessionState.FallbackManualGuidance,
                session.currentState,
            )
            assertEquals(View.VISIBLE, session.fallbackCardView?.visibility)
            val body = session.fallbackBodyView?.text?.toString().orEmpty()
            if (miui) {
                assertTrue("Display pop-up windows while running in the background" in body, body)
                assertTrue("MIUI" in body, body)
            } else {
                assertFalse("MIUI" in body, body)
                assertTrue("App info" in body, body)
            }
            assertEquals("Got it", session.fallbackPrimaryButton?.text?.toString())
            assertEquals(View.GONE, session.fallbackSecondaryButton?.visibility)

            session.fallbackPrimaryButton?.performClick()
            assertEquals(1, finishedCount)
            assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
            session.onDestroy()
        }
    }

    @Test
    fun sessionAllowInstantOpenTriesMiuiThenAppDetailsAndFinishesOrShowsGuidance() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        app.processHost.assistant.deepLinkScheme = "raven"

        // Case 1: MIUI perm editor fails -> falls back to ACTION_APPLICATION_DETAILS_SETTINGS,
        // and finishes immediately once Settings dispatches so TYPE_VOICE_INTERACTION reveals it.
        val attempted = ArrayList<Intent>()
        var finishedCount = 0
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-settings-1" }
                activityLauncher = {}
                isMiuiDevice = { true }
                settingsLauncher = { intent ->
                    attempted += intent
                    intent.action == Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                }
                onSessionFinished = { finishedCount++ }
            }
        session.onCreateContentView()
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))

        session.fallbackSecondaryButton?.performClick()
        assertEquals(
            listOf(
                CrowVoiceInteractionSession.MIUI_PERM_EDITOR_ACTION,
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            ),
            attempted.map { it.action },
        )
        assertEquals(
            app.packageName,
            attempted.first().getStringExtra(CrowVoiceInteractionSession.MIUI_EXTRA_PKGNAME),
        )
        assertEquals(1, finishedCount)
        session.onDestroy()

        // Case 2: All settings intents fail to dispatch -> switches immediately to
        // FallbackManualGuidance with MIUI copy.
        var finishedCount2 = 0
        val blockedSession =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-settings-2" }
                activityLauncher = {}
                isMiuiDevice = { true }
                settingsLauncher = { false }
                onSessionFinished = { finishedCount2++ }
            }
        blockedSession.onCreateContentView()
        blockedSession.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))

        blockedSession.fallbackSecondaryButton?.performClick()
        assertEquals(
            CrowVoiceInteractionSession.SessionState.FallbackManualGuidance,
            blockedSession.currentState,
        )
        assertEquals(0, finishedCount2)
        blockedSession.onDestroy()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionFallbackDismissesOnBackdropTapBackPressAndAutoDismissTimeout() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        process.assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        fun openToFallback(onFinish: () -> Unit): CrowVoiceInteractionSession =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-dismiss" }
                activityLauncher = {}
                onSessionFinished = onFinish
                onCreateContentView()
                onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
                idleWindowReady()
                shadowOf(android.os.Looper.getMainLooper())
                    .idleFor(
                        java.time.Duration.ofMillis(
                            CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS
                        )
                    )
                assertEquals(CrowVoiceInteractionSession.SessionState.FallbackPrompt, currentState)
            }

        // 1. Backdrop tap
        var finish1 = 0
        val s1 = openToFallback { finish1++ }
        s1.fallbackBackdropView?.performClick()
        assertEquals(1, finish1)
        assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        s1.onDestroy()

        // 2. Back press
        var finish2 = 0
        val s2 = openToFallback { finish2++ }
        s2.onBackPressed()
        assertEquals(1, finish2)
        assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        s2.onDestroy()

        // 3. Auto-dismiss after 30 s
        var finish3 = 0
        val s3 = openToFallback { finish3++ }
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(
                java.time.Duration.ofMillis(
                    CrowVoiceInteractionSession.FALLBACK_AUTO_DISMISS_MILLIS - 1
                )
            )
        assertEquals(0, finish3)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1))
        assertEquals(1, finish3)
        assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        s3.onDestroy()
    }

    @Test
    fun sessionReInvocationWhileFallbackVisibleResetsStateAndIgnoresStaleTimers() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        app.processHost.assistant.deepLinkScheme = "raven"

        var nextTok = 0
        val launched = ArrayList<Intent>()
        var finishedCount = 0
        val session =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-re-${++nextTok}" }
                activityLauncher = { launched += it }
                onSessionFinished = { finishedCount++ }
            }
        session.onCreateContentView()

        // First invocation reaches FallbackPrompt (with 30 s auto-dismiss timer armed).
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))
        assertEquals(CrowVoiceInteractionSession.SessionState.FallbackPrompt, session.currentState)
        assertEquals(View.VISIBLE, session.fallbackCardView?.visibility)

        // Second invocation resets card visibility and invalidates old timers.
        session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        assertEquals(View.GONE, session.fallbackCardView?.visibility)
        assertEquals(0, finishedCount)

        idleWindowReady()
        assertEquals(2, launched.size)
        assertEquals(Uri.parse("raven://assistant?token=tok-re-2"), launched[1].data)
        assertEquals(0, finishedCount)

        session.onDestroy()
    }

    @OptIn(SignalInspection::class)
    @Test
    fun sessionZeroReactiveLeaksOnHideDestroyAndProcessOwnerDispose() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        process.assistant.deepLinkScheme = "raven"
        val baselineSubscribers = subscriberCount(process.isForeground)

        // 1. onHide during Launching drops isForeground subscriber back to baseline.
        val s1 =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-leak-1" }
                activityLauncher = {}
                onSessionFinished = {}
            }
        s1.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        assertEquals(baselineSubscribers + 1, subscriberCount(process.isForeground))
        s1.onHide()
        assertEquals(baselineSubscribers, subscriberCount(process.isForeground))
        s1.onDestroy()

        // 2. onDestroy during FallbackPrompt drops isForeground subscriber back to baseline.
        val s2 =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-leak-2" }
                activityLauncher = {}
                onSessionFinished = {}
            }
        s2.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))
        assertEquals(baselineSubscribers + 1, subscriberCount(process.isForeground))
        s2.onDestroy()
        assertEquals(baselineSubscribers, subscriberCount(process.isForeground))

        // 3. process.owner.dispose() while active drops ALL isForeground subscribers to 0.
        val s3 =
            CrowVoiceInteractionSession(app).apply {
                tokenGenerator = { "tok-leak-3" }
                activityLauncher = {}
                onSessionFinished = {}
            }
        s3.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
        idleWindowReady()
        assertEquals(baselineSubscribers + 1, subscriberCount(process.isForeground))
        process.owner.dispose()
        assertEquals(0, subscriberCount(process.isForeground))
        s3.onDestroy()
    }

    @Test
    @Suppress("DEPRECATION")
    fun lateOnHandleAssistAfterDismissalOrCompletionNeverResurrectsSession() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val assistant = process.assistant
        assistant.screenTextEnabled = true
        assistant.deepLinkScheme = "raven"

        val invocations = ArrayList<AssistInvocation>()
        val unsub = assistant.onAssist { invocations += it }
        var structureReadCount = 0
        val spyStructure =
            object : AssistStructure() {
                override fun getWindowNodeCount(): Int {
                    structureReadCount++
                    return 0
                }
            }

        try {
            // 1. Dismissed via Back while CollectingAssist (simulating sync hide() -> onHide()
            // before async onDestroy()).
            val launched1 = ArrayList<Intent>()
            val s1 =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-late-1" }
                    activityLauncher = { launched1 += it }
                    onSessionFinished = {}
                }
            s1.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            s1.onBackPressed()
            s1.onHide()
            s1.onHandleAssist(Bundle(), spyStructure, AssistContent())
            idleWindowReady()
            assertEquals(0, structureReadCount)
            assertTrue(invocations.isEmpty())
            assertTrue(launched1.isEmpty())
            s1.onDestroy()

            // 2. Hidden by system while CollectingAssist.
            val launched2 = ArrayList<Intent>()
            val s2 =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-late-2" }
                    activityLauncher = { launched2 += it }
                    onSessionFinished = {}
                }
            s2.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            s2.onHide()
            s2.onHandleAssist(Bundle(), spyStructure, AssistContent())
            idleWindowReady()
            assertEquals(0, structureReadCount)
            assertTrue(invocations.isEmpty())
            assertTrue(launched2.isEmpty())
            s2.onDestroy()

            // 3. Normal completion (assist timeout -> foreground -> hideAndFinish -> onHide),
            // followed by late onHandleAssist before onDestroy: must NOT emit a second invocation
            // or launch a second time.
            val launched3 = ArrayList<Intent>()
            val s3 =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-late-3" }
                    activityLauncher = { launched3 += it }
                    onSessionFinished = {}
                }
            s3.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.ASSIST_TIMEOUT_MILLIS))
            assertEquals(1, invocations.size)
            assertEquals(1, launched3.size)
            val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
            try {
                // Foregrounded -> hideAndFinish() ran; simulate synchronous onHide().
                s3.onHide()
                assertEquals(CrowVoiceInteractionSession.SessionState.Finishing, s3.currentState)
                s3.onHandleAssist(Bundle(), spyStructure, AssistContent())
                idleWindowReady()
                assertEquals(0, structureReadCount)
                assertEquals(1, invocations.size)
                assertEquals(1, launched3.size)
            } finally {
                ctrl.pause().stop().destroy()
            }
            s3.onDestroy()

            // 4. After onDestroy(), both onHandleAssist and onShow are ignored.
            s3.onHandleAssist(Bundle(), spyStructure, AssistContent())
            s3.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            idleWindowReady()
            assertEquals(0, structureReadCount)
            assertEquals(1, invocations.size)
            assertEquals(1, launched3.size)
        } finally {
            unsub()
            assistant.screenTextEnabled = false
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun midSessionScreenTextToggleRespectsDecision10C() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val assistant = app.processHost.assistant
        assistant.deepLinkScheme = "raven"

        var structureReadCount = 0
        val spyStructure =
            object : AssistStructure() {
                override fun getWindowNodeCount(): Int {
                    structureReadCount++
                    return 0
                }
            }

        try {
            // Case A: Started with screenTextEnabled = false, toggled to true BEFORE onHandleAssist
            // and BEFORE window-ready -> assistResolved was already locked false, never read.
            assistant.screenTextEnabled = false
            val launchedA = ArrayList<Intent>()
            val sA =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-toggle-a" }
                    activityLauncher = { launchedA += it }
                    onSessionFinished = {}
                }
            sA.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            assistant.screenTextEnabled = true
            sA.onHandleAssist(Bundle(), spyStructure, AssistContent())
            idleWindowReady()
            assertEquals(0, structureReadCount)
            assertEquals(1, launchedA.size)
            sA.onDestroy()

            // Case B: Started with screenTextEnabled = true (CollectingAssist), toggled to false
            // BEFORE onHandleAssist arrives -> never reads structure and still opens app.
            assistant.screenTextEnabled = true
            val launchedB = ArrayList<Intent>()
            val sB =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-toggle-b" }
                    activityLauncher = { launchedB += it }
                    onSessionFinished = {}
                }
            sB.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            assistant.screenTextEnabled = false
            sB.onHandleAssist(Bundle(), spyStructure, AssistContent())
            idleWindowReady()
            assertEquals(0, structureReadCount)
            assertEquals(1, launchedB.size)
            sB.onDestroy()
        } finally {
            assistant.screenTextEnabled = false
        }
    }

    @Test
    fun sessionWithAttachedFocusedDecorCompletesViaFocusAndDrawBeforeTimeoutAndSetsAccessibility() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        app.processHost.assistant.deepLinkScheme = "raven"
        val ctrl = Robolectric.buildActivity(TestCrowActivity::class.java).setup()
        try {
            val decor = ctrl.get().window.decorView
            // Robolectric's resumed Activity decorView is attached and focused; stop the activity
            // afterward only for the backgrounded fallback check.
            val launched = ArrayList<Intent>()
            val session =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-focused-decor" }
                    decorViewProvider = { decor }
                    activityLauncher = { launched += it }
                    onSessionFinished = {}
                }
            session.onCreateContentView()

            // While hidden, backdrop and card container are not announced as clickable targets.
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                session.fallbackBackdropView?.importantForAccessibility,
            )
            assertNull(session.fallbackBackdropView?.contentDescription)
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                session.fallbackCardView?.importantForAccessibility,
            )

            session.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            assertTrue(launched.isEmpty())
            // Run observeWindowReadyAfterShow -> attaches OnWindowFocusChangeListener on decor.
            shadowOf(android.os.Looper.getMainLooper()).idle()
            // Deliver real ViewTreeObserver window focus callback (matching ViewRootImpl) before
            // WINDOW_READY_TIMEOUT_MILLIS (300 ms): must complete via
            // OnWindowFocusChangeListener -> postOnAnimation -> post!
            org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(
                decor.viewTreeObserver,
                "dispatchOnWindowFocusChange",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(
                    Boolean::class.javaPrimitiveType,
                    true,
                ),
            )
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(1, launched.size)
            assertEquals(
                Uri.parse("raven://assistant?token=tok-focused-decor"),
                launched.single().data,
            )
            session.onDestroy()

            // Verify backdrop becomes accessible only once the fallback scrim is shown.
            ctrl.pause().stop()
            val fallbackSession =
                CrowVoiceInteractionSession(app).apply {
                    tokenGenerator = { "tok-a11y-scrim" }
                    activityLauncher = {}
                    onSessionFinished = {}
                }
            fallbackSession.onCreateContentView()
            fallbackSession.onShow(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST)
            idleWindowReady()
            shadowOf(android.os.Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.LAUNCH_VERIFY_TIMEOUT_MILLIS))
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_YES,
                fallbackSession.fallbackBackdropView?.importantForAccessibility,
            )
            assertEquals(
                "Dismiss assistant overlay",
                fallbackSession.fallbackBackdropView?.contentDescription,
            )
            assertEquals(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                fallbackSession.fallbackCardView?.importantForAccessibility,
            )
            fallbackSession.onDestroy()
        } finally {
            ctrl.destroy()
        }
    }

    private fun idleWindowReady() {
        shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(CrowVoiceInteractionSession.WINDOW_READY_TIMEOUT_MILLIS))
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    @Test
    fun extractorDropsPasswordsAutofillHintsInvisibleNodesAndEnforcesNodeAndByteLimits() {
        // 1. Password inputTypes, isPassword extra, HTML password/autocomplete, hints, autofillHints,
        // and INVISIBLE/GONE subtrees are all stripped while visible prose is kept.
        val root =
            FakeNode(
                text = "Order Summary",
                children =
                    listOf(
                        // All 4 password inputTypes:
                        FakeNode(
                            text = "secret-text-pw",
                            inputType =
                                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                        ),
                        FakeNode(
                            text = "secret-visible-pw",
                            inputType =
                                InputType.TYPE_CLASS_TEXT or
                                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                        ),
                        FakeNode(
                            text = "secret-web-pw",
                            inputType =
                                InputType.TYPE_CLASS_TEXT or
                                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                        ),
                        FakeNode(
                            text = "1234",
                            inputType =
                                InputType.TYPE_CLASS_NUMBER or
                                    InputType.TYPE_NUMBER_VARIATION_PASSWORD,
                        ),
                        // isPassword extra:
                        FakeNode(text = "secret-extra-pw", isPasswordExtra = true),
                        // Autofill hints: password, credit card, OTP:
                        FakeNode(text = "secret-af-pw", autofillHints = arrayOf("password")),
                        FakeNode(
                            text = "4111-1111-1111-1111",
                            autofillHints = arrayOf("creditCardNumber"),
                        ),
                        FakeNode(
                            text = "999",
                            autofillHints = arrayOf("creditCardSecurityCode"),
                        ),
                        FakeNode(text = "654321", autofillHints = arrayOf("smsOTPCode")),
                        FakeNode(text = "777888", autofillHints = arrayOf("oneTimeCode")),
                        // WebView HTML <input type="password"> & autocomplete:
                        FakeNode(
                            text = "secret-html-pw",
                            htmlTag = "input",
                            htmlAttributes = listOf("type" to "password"),
                        ),
                        FakeNode(
                            text = "secret-html-otp",
                            htmlTag = "input",
                            htmlAttributes = listOf("autocomplete" to "one-time-code"),
                        ),
                        // Hint-based password field:
                        FakeNode(text = "secret-hint-pw", hint = "Enter your password"),
                        // Short tokens count only as whole words: a PIN or CSC field is dropped,
                        // a shipping address or a spinner (both contain "pin") is kept.
                        FakeNode(text = "secret-pin", hint = "Enter PIN"),
                        FakeNode(text = "secret-csc", autofillHints = arrayOf("cc-csc")),
                        FakeNode(text = "12 Main St", autofillHints = arrayOf("shippingAddress")),
                        FakeNode(text = "Fast", hint = "Spinner speed"),
                        // Invisible & GONE subtrees:
                        FakeNode(
                            visibility = View.GONE,
                            text = "hidden-parent",
                            children = listOf(FakeNode(text = "hidden-child-injection")),
                        ),
                        FakeNode(visibility = View.INVISIBLE, text = "invisible-node"),
                        // Normal visible text & contentDescription fallback:
                        FakeNode(text = "2 cups flour"),
                        FakeNode(contentDescription = "Add to shopping list"),
                    ),
            )

        val longLabel = "A".repeat(80)
        val snap =
            AssistStructureExtractor.extractFromTree(
                packageName = "com.android.chrome",
                appLabelResolver = { longLabel },
                webUri =
                    AssistStructureExtractor.sanitizeWebUri(
                        Uri.parse("https://user:pass@example.com:8443/bread?token=xyz#top")
                    ),
                roots = listOf(root),
                capturedAtMillis = 12345L,
            )

        assertNotNull(snap)
        assertEquals("com.android.chrome", snap.packageName)
        assertEquals("A".repeat(50), snap.appLabel)
        assertEquals("https://example.com:8443/bread", snap.webUri)
        assertEquals("Order Summary\n12 Main St\nFast\n2 cups flour\nAdd to shopping list", snap.text)
        assertEquals(12345L, snap.capturedAtMillis)

        // 2. 200-node cap stops BFS traversal cleanly.
        val manyChildren = (1..250).map { i -> FakeNode(text = "item-$i") }
        val cappedNodesSnap =
            AssistStructureExtractor.extractFromTree(
                packageName = "com.example.list",
                appLabelResolver = { "List" },
                webUri = null,
                roots = listOf(FakeNode(text = "root", children = manyChildren)),
                capturedAtMillis = 1L,
            )
        assertNotNull(cappedNodesSnap)
        val lines = cappedNodesSnap.text.lines()
        // Root is node #1, followed by nodes #2..#200 (199 children).
        assertEquals(ScreenSnapshot.MAX_NODES, lines.size)
        assertEquals("item-199", lines.last())
        assertFalse("item-200" in cappedNodesSnap.text)

        // 3. 16 KB UTF-8 byte cap truncates cleanly without splitting multi-byte chars.
        val bigChunks = (1..20).map { FakeNode(text = "ش".repeat(1000)) } // 2 bytes/char * 1000 = 2000 bytes each
        val cappedBytesSnap =
            AssistStructureExtractor.extractFromTree(
                packageName = "com.example.reader",
                appLabelResolver = { "Reader" },
                webUri = null,
                roots = listOf(FakeNode(children = bigChunks)),
                capturedAtMillis = 2L,
            )
        assertNotNull(cappedBytesSnap)
        val utf8Bytes = cappedBytesSnap.text.toByteArray(Charsets.UTF_8)
        assertTrue(utf8Bytes.size <= ScreenSnapshot.MAX_TEXT_BYTES)
        assertTrue(utf8Bytes.size >= ScreenSnapshot.MAX_TEXT_BYTES - 4)
        // Re-decoding round-trips cleanly (no broken UTF-8 sequences or lone surrogates).
        assertEquals(cappedBytesSnap.text, String(utf8Bytes, Charsets.UTF_8))
    }

    @Test
    fun resolveAppLabelUsesPackageManagerAndCapsAt50Chars() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val pkg = "com.example.verylongapp"
        val longName = "Super".repeat(20) // 100 chars
        val pkgInfo =
            PackageInfo().apply {
                packageName = pkg
                applicationInfo =
                    ApplicationInfo().apply {
                        packageName = pkg
                        nonLocalizedLabel = longName
                    }
            }
        shadowOf(app.packageManager).installPackage(pkgInfo)

        val resolved = AssistStructureExtractor.resolveAppLabel(app, pkg)
        assertEquals(50, resolved.length)
        assertEquals(longName.take(50), resolved)

        // Unknown package falls back to packageName (also capped).
        assertEquals("com.unknown.pkg", AssistStructureExtractor.resolveAppLabel(app, "com.unknown.pkg"))
    }

    @Test
    fun libraryManifestDoesNotDeclareOptInAssistantServices() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse("CrowVoiceInteractionService" in manifest, manifest)
        assertFalse("CrowVoiceInteractionSessionService" in manifest, manifest)
        assertFalse("CrowRecognitionService" in manifest, manifest)
        assertFalse("BIND_VOICE_INTERACTION" in manifest, manifest)
        assertFalse("crow_voice_interaction" in manifest, manifest)
    }

    @OptIn(SignalInspection::class)
    @Test
    fun disposingProcessOwnerLeavesZeroSubscribers() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val isDefault = process.assistant.isDefaultAssistant
        val special = process.permissions.special(SpecialAccess.AssistantRole)
        assertSame(isDefault, special)

        runWithOwner(process.owner) {
            effect({ isDefault.value }) { _, _ -> }
        }
        flush()
        assertTrue(subscriberCount(isDefault) > 0)

        process.owner.dispose()

        assertEquals(0, subscriberCount(isDefault))
        assertEquals(0, subscriberCount(process.isForeground))
    }

    private class FakeNode(
        override val visibility: Int = View.VISIBLE,
        override val inputType: Int = 0,
        override val text: CharSequence? = null,
        override val contentDescription: CharSequence? = null,
        override val hint: String? = null,
        override val autofillHints: Array<String>? = null,
        override val isPasswordExtra: Boolean = false,
        override val htmlTag: String? = null,
        override val htmlAttributes: List<Pair<String, String>>? = null,
        private val children: List<FakeNode> = emptyList(),
    ) : AssistStructureExtractor.AssistNodeView {
        override val childCount: Int
            get() = children.size

        override fun childAt(index: Int): AssistStructureExtractor.AssistNodeView? =
            children.getOrNull(index)
    }

    private fun newCallbackProxy(
        service: RecognitionService,
        errors: MutableList<Int>,
    ): RecognitionService.Callback {
        val ctor =
            RecognitionService.Callback::class.java.declaredConstructors.first {
                it.parameterCount in 2..4
            }
        ctor.isAccessible = true
        val listenerClass = Class.forName("android.speech.IRecognitionListener")
        val proxy =
            java.lang.reflect.Proxy.newProxyInstance(
                listenerClass.classLoader,
                arrayOf(listenerClass),
            ) { _, method, args ->
                if (method.name == "onError" && args != null && args.isNotEmpty()) {
                    errors += args[0] as Int
                }
                null
            }
        val params = ctor.parameterTypes
        val callArgs =
            Array<Any?>(params.size) { i ->
                when {
                    params[i].isAssignableFrom(RecognitionService::class.java) -> service
                    params[i].isAssignableFrom(listenerClass) -> proxy
                    params[i] == Int::class.javaPrimitiveType -> 0
                    params[i].name == "android.content.AttributionSource" ->
                        service.attributionSource
                    else -> null
                }
            }
        return ctor.newInstance(*callArgs) as RecognitionService.Callback
    }
}
