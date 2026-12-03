package crow.ui.test

import android.os.SystemClock
import android.view.MotionEvent
import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentKey
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentStep
import crow.agent.bridge.AgentStepRecord
import crow.agent.bridge.AgentValue
import crow.agent.bridge.REDACTED_TEXT
import crow.agent.bridge.installAgentBridge
import crow.runtime.HostLifecycle
import crow.runtime.InputTransformation
import crow.runtime.TextState
import crow.runtime.onBack
import crow.signals.getValue
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Box
import crow.ui.ButtonBase
import crow.ui.Column
import crow.ui.DialogBase
import crow.ui.DisclosureBase
import crow.ui.DisclosureState
import crow.ui.HorizontalPager
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PagerState
import crow.ui.RadioButtonBase
import crow.ui.RangeSliderBase
import crow.ui.Role
import crow.ui.Row
import crow.ui.SliderBase
import crow.ui.SwitchBase
import crow.ui.Text
import crow.ui.TextField
import crow.ui.clickable
import crow.ui.combinedClickable
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.height
import crow.ui.padding
import crow.ui.semantics
import crow.ui.size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AgentBridgeB1Test {

    @Test
    fun singleInstallGuardRejectsSecondInstallAndCleansUpOnUnmount() {
        var showBridge by signal(true)
        var secondFailed = false
        var reinstalled: AgentBridge? = null

        headless {
            if (showBridge) {
                installAgentBridge()
                try {
                    installAgentBridge()
                } catch (_: IllegalStateException) {
                    secondFailed = true
                }
            }
            if (!showBridge) {
                reinstalled = installAgentBridge()
            }
        }.use { app ->
            assertTrue(secondFailed, "Second live installAgentBridge must throw")
            showBridge = false
            app.frame()
            assertNotNull(reinstalled, "Re-install after previous owner cleanup must succeed")
        }
    }

    @Test
    fun resolutionTiersAmbiguityPlaceSyntaxAndTombstones() {
        var showDelete by signal(true)
        var clicked = ""

        headless {
            Column(Modifier.fillMaxSize()) {
                Text("Notifications", modifier = Modifier.semantics { heading() })
                ButtonBase(onClick = { clicked = "digest" }) { Text("Weekly digest") }
                ButtonBase(onClick = { clicked = "save" }) { Text("Save") }
                ButtonBase(onClick = { clicked = "save-draft" }) { Text("Save draft") }
                if (showDelete) {
                    ButtonBase(onClick = { clicked = "delete" }) { Text("Delete") }
                }
                SliderBase(
                    value = 0.5f,
                    onValueChange = {},
                    valueRange = 0f..1f,
                    modifier = Modifier.fillMaxWidth().height(40.dp).semantics { contentDescription = "Volume" },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )
            }
        }.use { app ->
            val agent = app.agent()
            val snap = agent.snapshot()
            val deleteComp = snap.components.first { it.label == "Delete" }

            // Tier 1: exact ref
            val byRef = agent.act(AgentStep(deleteComp.ref, AgentAction.Press()))
            assertTrue(byRef.ok, byRef.error?.message)
            assertEquals("delete", clicked)

            // Tier 2: kind: prefix (exact unique slider)
            val byKind = agent.act(AgentStep("kind:slider", AgentAction.Expect(AgentKey.Value, AgentValue.Number(0.5))))
            assertTrue(byKind.ok, byKind.error?.message)

            // kind: never falls through to label tiers
            val badKind = agent.act(AgentStep("kind:nonexistent", AgentAction.Press()))
            assertFalse(badKind.ok)
            assertTrue(badKind.error?.message?.contains("Unknown component kind") == true)

            // Tier 3: strict ambiguity rejection — exact "Save" MUST NOT beat partial "Save draft"
            val ambiguous = agent.act(AgentStep("Save", AgentAction.Press()))
            assertFalse(ambiguous.ok, "Exact label must never win over partial whole-word match")
            val msg = ambiguous.error?.message.orEmpty()
            assertTrue(msg.contains("Save") && msg.contains("Save draft"), "Candidates should be listed: $msg")

            // Place syntax: "Notifications > Weekly digest"
            val byPlace = agent.act(AgentStep("Notifications > Weekly digest", AgentAction.Press()))
            assertTrue(byPlace.ok, byPlace.error?.message)
            assertEquals("digest", clicked)

            // Ref tombstone after unmount
            showDelete = false
            app.frame()
            val gone = agent.act(AgentStep(deleteComp.ref, AgentAction.Press()))
            assertFalse(gone.ok)
            val goneMsg = gone.error?.message.orEmpty()
            assertTrue(
                goneMsg.contains(deleteComp.ref) && goneMsg.contains("no longer on screen"),
                "Expected tombstone message, got: $goneMsg",
            )
        }
    }

    @Test
    fun unicodeAndMultiScriptResolution() {
        val hits = ArrayList<String>()
        headless {
            Column(Modifier.fillMaxSize()) {
                ButtonBase(onClick = { hits += "latin" }) { Text("Région") }
                ButtonBase(onClick = { hits += "persian" }) { Text("تنظیمات") }
                ButtonBase(onClick = { hits += "cjk" }) { Text("アカウント設定") }
                ButtonBase(onClick = { hits += "thai" }) { Text("การตั้งค่าบัญชี") }
            }
        }.use { app ->
            val agent = app.agent()
            val res =
                agent.act(
                    AgentStep("Region", AgentAction.Press()),
                    AgentStep("تنظيمات", AgentAction.Press()),
                    AgentStep("設定", AgentAction.Press()),
                    AgentStep("ตั้งค่า", AgentAction.Press()),
                )
            assertTrue(res.ok, res.error?.message)
            assertEquals(listOf("latin", "persian", "cjk", "thai"), hits)
        }
    }

    @Test
    fun secretRedactionZeroOraclesAndAgentHidden() {
        val secretField = TextState("super-secret-value")
        val digitsOnly =
            TextState("1234").apply {
                inputTransformation = InputTransformation { edit, _ ->
                    if (edit.toString().any { !it.isDigit() }) edit.revertAllChanges()
                }
            }
        val audit = ArrayList<AgentStepRecord>()

        headless {
            installAgentBridge(AgentPolicy(onStep = { audit += it }))
            Column(Modifier.fillMaxSize()) {
                TextField(
                    state = secretField,
                    keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth().height(48.dp).semantics { label = "API Key" },
                )
                Box(Modifier.semantics { agentSecret() }) {
                    TextField(
                        state = digitsOnly,
                        modifier = Modifier.fillMaxWidth().height(48.dp).semantics { label = "PIN" },
                    )
                }
                Column(Modifier.semantics { agentHidden() }) {
                    ButtonBase(onClick = {}) { Text("Recovery Code 9999") }
                }
            }
        }.use { app ->
            val agent = app.agent()
            val snap = agent.snapshot()

            // agentHidden completely absent
            assertTrue(snap.components.none { it.label?.contains("Recovery") == true })

            // Secret values redacted
            val apiKey = snap.components.first { it.label == "API Key" }
            assertTrue(apiKey.secret)
            assertEquals(AgentValue.Text(REDACTED_TEXT), apiKey.value)

            // query() never matches redacted secret text
            assertTrue(agent.query(text = "super-secret-value").components.isEmpty())

            // expect() refuses to inspect secret
            val expectRes =
                agent.act(
                    AgentStep("API Key", AgentAction.Expect(AgentKey.Value, AgentValue.Text("super-secret-value")))
                )
            assertFalse(expectRes.ok)
            assertTrue(expectRes.error?.message?.contains("secret", ignoreCase = true) == true)

            // setText on secret returns "set" and produces ZERO changes (no equality oracle)
            val setSame = agent.act(AgentStep("API Key", AgentAction.SetText("super-secret-value")))
            assertTrue(setSame.ok, setSame.error?.message)
            assertEquals("set", setSame.results[0].message)
            assertTrue(setSame.changes.isEmpty(), "Editing a secret must produce zero AgentChange entries")

            val setDiff = agent.act(AgentStep("API Key", AgentAction.SetText("new-secret-999")))
            assertTrue(setDiff.ok, setDiff.error?.message)
            assertEquals("set", setDiff.results[0].message)
            assertTrue(setDiff.changes.isEmpty(), "Editing a secret must produce zero AgentChange entries")
            assertEquals("new-secret-999", secretField.text)

            // Audit record must NOT contain plaintext secret
            val lastAudit = audit.last()
            val auditedAction = lastAudit.step.action as AgentAction.SetText
            assertEquals(REDACTED_TEXT, auditedAction.text)

            // Secret field whose InputTransformation reverts the edit returns "refused"
            val refused = agent.act(AgentStep("PIN", AgentAction.SetText("not-digits")))
            assertFalse(refused.ok)
            assertTrue(refused.error?.message?.contains("refused") == true)
            assertEquals("1234", digitsOnly.text)
        }
    }

    @Test
    fun policyConfirmWithoutAllowRefusalAndSuspendingAllow() {
        var deleted = false
        var showConfirmSheet by signal(false)
        var pendingDecision: CompletableDeferred<Boolean>? = null

        // 1. Default policy (no allow) refuses agentConfirm
        headless {
            Column(Modifier.fillMaxSize()) {
                ButtonBase(
                    onClick = { deleted = true },
                    modifier = Modifier.semantics { agentConfirm("Deletes the project") },
                ) { Text("Delete forever") }
            }
        }.use { app ->
            val res = app.agent().act(AgentStep("Delete forever", AgentAction.Press()))
            assertFalse(res.ok)
            assertTrue(
                res.error?.message?.contains("Needs a person: \"Deletes the project\"") == true,
                "Unexpected message: ${res.error?.message}",
            )
            assertFalse(deleted)
        }

        // 2. Suspending allow: blocking act() points to start(); start() lets test tap Approve
        headless {
            installAgentBridge(
                AgentPolicy(
                    allow = { req ->
                        if (req.confirm == null) true
                        else {
                            val d = CompletableDeferred<Boolean>()
                            pendingDecision = d
                            showConfirmSheet = true
                            val ans = d.await()
                            showConfirmSheet = false
                            ans
                        }
                    }
                )
            )
            Column(Modifier.fillMaxSize()) {
                ButtonBase(
                    onClick = { deleted = true },
                    modifier = Modifier.semantics { agentConfirm("Deletes the project") },
                ) { Text("Delete forever") }
                DialogBase(
                    open = showConfirmSheet,
                    onDismissRequest = { pendingDecision?.complete(false) },
                ) {
                    Column {
                        Text("Confirm")
                        ButtonBase(onClick = { pendingDecision?.complete(true) }) { Text("Approve") }
                        ButtonBase(onClick = { pendingDecision?.complete(false) }) { Text("Deny") }
                    }
                }
            }
        }.use { app ->
            val agent = app.agent()

            // Blocking act() fails clearly pointing to agent.start()
            val err = assertFailsWith<IllegalStateException> {
                agent.act(AgentStep("Delete forever", AgentAction.Press()))
            }
            assertTrue(err.message?.contains("agent.start") == true, "Got: ${err.message}")
            pendingDecision?.complete(false)
            showConfirmSheet = false
            app.settle()

            // Denial returns "The person said no to ..."
            val denyHandle = agent.start(AgentStep("Delete forever", AgentAction.Press()))
            app.settle()
            assertFalse(denyHandle.isDone)
            app.tap("Deny")
            val denyRes = denyHandle.result()
            assertFalse(denyRes.ok)
            assertTrue(
                denyRes.error?.message?.contains("The person said no to \"Deletes the project\"") == true,
                "Got: ${denyRes.error?.message}",
            )
            assertFalse(deleted)

            // Approval settles dialog, re-checks target, and presses Delete forever!
            val approveHandle = agent.start(AgentStep("Delete forever", AgentAction.Press()))
            app.settle()
            app.tap("Approve")
            val approveRes = approveHandle.result()
            assertTrue(approveRes.ok, approveRes.error?.message)
            assertTrue(deleted)
        }
    }

    @Test
    fun personFirstTouchAndInactiveWindowGating() {
        var pressed = false
        headless {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                ButtonBase(onClick = { pressed = true }, modifier = Modifier.size(200.dp, 60.dp)) {
                    Text("Crossfader")
                }
                Box(Modifier.size(200.dp, 200.dp))
            }
        }.use { app ->
            val agent = app.agent()
            val btnBounds = app.find("Crossfader")
            val downTime = SystemClock.uptimeMillis()

            // Touch directly on Crossfader -> names target!
            val downOnTarget =
                MotionEvent.obtain(
                    downTime,
                    downTime,
                    MotionEvent.ACTION_DOWN,
                    btnBounds.centerX * app.density,
                    btnBounds.centerY * app.density,
                    0,
                )
            app.host.dispatchTouchEvent(downOnTarget)
            downOnTarget.recycle()

            val touchedRes = agent.act(AgentStep("Crossfader", AgentAction.Press()))
            assertFalse(touchedRes.ok)
            assertTrue(
                touchedRes.error?.message?.contains("Someone is using Crossfader") == true,
                "Expected target-specific message, got: ${touchedRes.error?.message}",
            )
            assertFalse(pressed)

            // Release pointer
            val upOnTarget =
                MotionEvent.obtain(
                    downTime,
                    downTime + 10,
                    MotionEvent.ACTION_UP,
                    btnBounds.centerX * app.density,
                    btnBounds.centerY * app.density,
                    0,
                )
            app.host.dispatchTouchEvent(upOnTarget)
            upOnTarget.recycle()
            app.frame(0)

            // Inactive window refuses by default
            app.setLifecycle(HostLifecycle.Background)
            val bgRes = agent.act(AgentStep("Crossfader", AgentAction.Press()))
            assertFalse(bgRes.ok)
            assertTrue(bgRes.error?.message?.contains("not active") == true)

            app.setLifecycle(HostLifecycle.Active)
            val okRes = agent.act(AgentStep("Crossfader", AgentAction.Press()))
            assertTrue(okRes.ok, okRes.error?.message)
            assertTrue(pressed)
        }
    }

    @Test
    fun allCoreActionsIdempotenceAndReadBack() {
        var checked by signal(false)
        var submitted = false
        val textState =
            TextState("").apply {
                inputTransformation = InputTransformation { edit, _ ->
                    val up = edit.toString().uppercase()
                    if (up != edit.toString()) edit.replace(0, edit.length, up)
                }
            }
        var sliderVal by signal(0.2f)
        var rangeVal by signal(20f..80f)
        var selectedTab by signal("Overview")
        var selectedTheme by signal("Light")
        val pagerState = PagerState(initialPage = 0, pageCount = 3)
        val disclosureState = DisclosureState(initialExpanded = false)
        var customRan = false
        var backRan = false
        var longPressed = false
        var doublePressed = false

        headless {
            onBack {
                backRan = true
            }
            Column(Modifier.fillMaxSize()) {
                Box(
                    Modifier.combinedClickable(
                        onClick = {},
                        onLongClick = { longPressed = true },
                        onDoubleClick = { doublePressed = true },
                    )
                        .semantics {
                            role = Role.Button
                            action("Archive") {
                                customRan = true
                                true
                            }
                        }
                ) { Text("Card") }

                SwitchBase(checked = checked, onCheckedChange = { checked = it }) {
                    Text("Notifications")
                }

                TextField(
                    state = textState,
                    onImeAction = {
                        submitted = true
                        true
                    },
                    modifier = Modifier.fillMaxWidth().height(40.dp).semantics { label = "Code" },
                )

                SliderBase(
                    value = sliderVal,
                    onValueChange = { sliderVal = it },
                    valueRange = 0f..1f,
                    steps = 3, // stops: 0.0, 0.25, 0.5, 0.75, 1.0
                    modifier = Modifier.fillMaxWidth().height(40.dp).semantics { contentDescription = "Gain" },
                    track = { Box(Modifier.fillMaxWidth().height(4.dp)) },
                    thumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )

                RangeSliderBase(
                    value = rangeVal,
                    onValueChange = { rangeVal = it },
                    valueRange = 0f..100f,
                    modifier = Modifier.fillMaxWidth().height(40.dp).semantics { contentDescription = "Price" },
                    track = { _, _ -> Box(Modifier.fillMaxWidth().height(4.dp)) },
                    startThumb = { Box(Modifier.size(16.dp, 16.dp)) },
                    endThumb = { Box(Modifier.size(16.dp, 16.dp)) },
                )

                Row(
                    Modifier.semantics {
                        role = Role.TabList
                        contentDescription = "Sections"
                    }
                ) {
                    Box(
                        Modifier.clickable { selectedTab = "Overview" }
                            .semantics {
                                role = Role.Tab
                                selected { selectedTab == "Overview" }
                            }
                    ) { Text("Overview") }
                    Box(
                        Modifier.clickable { selectedTab = "Stats" }
                            .semantics {
                                role = Role.Tab
                                selected { selectedTab == "Stats" }
                            }
                    ) { Text("Stats") }
                }

                Row(
                    Modifier.semantics {
                        role = Role.RadioGroup
                        contentDescription = "Theme"
                    }
                ) {
                    RadioButtonBase(selected = selectedTheme == "Light", onClick = { selectedTheme = "Light" }) {
                        Text("Light")
                    }
                    RadioButtonBase(selected = selectedTheme == "Dark", onClick = { selectedTheme = "Dark" }) {
                        Text("Dark")
                    }
                }

                HorizontalPager(
                    state = pagerState,
                    pageLabels = { idx -> listOf("Alpha", "Beta", "Gamma")[idx] },
                    modifier = Modifier.fillMaxWidth().height(60.dp).semantics { contentDescription = "Deck" },
                ) { page ->
                    Text("Page $page")
                }

                DisclosureBase(
                    state = disclosureState,
                    trigger = { Text("Advanced") },
                    content = { Text("Details") },
                )

                LazyColumn(
                    items = List(40) { it },
                    key = { it },
                    modifier = Modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = "Presets" },
                ) { i ->
                    Box(Modifier.fillMaxWidth().height(40.dp)) {
                        ButtonBase(onClick = {}) { Text("Preset $i") }
                    }
                }
            }
        }.use { app ->
            val agent = app.agent()

            val res =
                agent.act(
                    AgentStep("Card", AgentAction.LongPress),
                    AgentStep("Card", AgentAction.DoublePress),
                    AgentStep("Card", AgentAction.Perform("Archive")),
                    AgentStep("Notifications", AgentAction.SetChecked(true)),
                    AgentStep("Notifications", AgentAction.SetChecked(true)), // idempotent!
                    AgentStep("Code", AgentAction.SetText("abc", submit = true)),
                    AgentStep("Gain", AgentAction.SetNumber(0.72)), // snaps to 0.75
                    AgentStep("Price", AgentAction.SetRange(10.0, 90.0)),
                    AgentStep("Sections", AgentAction.Select("Stats")),
                    AgentStep("Theme", AgentAction.Select("Dark")),
                    AgentStep("Deck", AgentAction.Select("Gamma")),
                    AgentStep("Advanced", AgentAction.Expand),
                    AgentStep("Advanced", AgentAction.Collapse),
                    AgentStep("Presets", AgentAction.ScrollTo("Preset 18")),
                    AgentStep("", AgentAction.Back),
                )
            assertTrue(res.ok, res.error?.message)
            assertTrue(longPressed)
            assertTrue(doublePressed)
            assertTrue(customRan)
            assertTrue(checked)
            assertEquals("ABC", textState.text)
            assertTrue(res.results[5].transformed, "Uppercase transform should report transformed=true")
            assertTrue(submitted)
            assertEquals(0.75f, sliderVal, 0.001f)
            assertEquals(10f, rangeVal.start, 0.01f)
            assertEquals(90f, rangeVal.endInclusive, 0.01f)
            assertEquals("Stats", selectedTab)
            assertEquals("Dark", selectedTheme)
            assertEquals(2, pagerState.currentPage)
            assertFalse(disclosureState.isExpanded)
            assertTrue(backRan)

            // Invalid range rejected before execution
            val badRange = agent.act(AgentStep("Price", AgentAction.SetRange(80.0, 20.0)))
            assertFalse(badRange.ok)
            assertTrue(badRange.error?.message?.contains("must not exceed") == true)
        }
    }

    @Test
    fun assertAgentReadyPassesCleanScreenAndFlagsUnnamedOrDuplicateControls() {
        // Clean screen passes
        headless {
            Column(Modifier.fillMaxSize()) {
                ButtonBase(onClick = {}) { Text("Continue") }
                ButtonBase(onClick = {}) { Text("Cancel") }
            }
        }.use { app ->
            app.assertAgentReady()
        }

        // Unnamed button and duplicate siblings fail with actionable diagnostics
        headless {
            Column(Modifier.fillMaxSize()) {
                ButtonBase(onClick = {}) { Box(Modifier.size(24.dp, 24.dp)) }
                ButtonBase(onClick = {}) { Text("Remove") }
                ButtonBase(onClick = {}) { Text("Remove") }
            }
        }.use { app ->
            val err = assertFailsWith<AssertionError> { app.assertAgentReady() }
            val msg = err.message.orEmpty()
            assertTrue(msg.contains("unnamed button"), "Expected unnamed button issue: $msg")
            assertTrue(msg.contains("Remove"), "Expected duplicate Remove issue: $msg")
        }
    }

    @Test
    fun snapshotPaginationAnd500NodeSanity() {
        headless {
            Column(Modifier.fillMaxSize()) {
                for (i in 0 until 120) {
                    ButtonBase(onClick = {}) { Text("Item $i") }
                }
            }
        }.use { app ->
            val agent = app.agent()
            val p1 = agent.snapshot(from = 0)
            assertEquals(100, p1.components.size)
            assertEquals(100, p1.more)
            val p2 = agent.snapshot(from = 100)
            assertEquals(20, p2.components.size)
            assertNull(p2.more)
        }
    }

    @Test
    fun selectOnConfirmMarkedItemEnforcesPolicyAndPreResolutionSetTextIsRedacted() {
        var deletedTab = false
        val audit = ArrayList<AgentStepRecord>()
        var showSecret by signal(true)

        headless {
            installAgentBridge(AgentPolicy(onStep = { audit += it }))
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.semantics {
                        role = Role.TabList
                        contentDescription = "DangerTabs"
                    }
                ) {
                    Box(
                        Modifier.clickable { }
                            .semantics {
                                role = Role.Tab
                                selected = true
                            }
                    ) { Text("Safe") }
                    Box(
                        Modifier.clickable { deletedTab = true }
                            .semantics {
                                role = Role.Tab
                                selected = false
                                agentConfirm("Wipes all data")
                            }
                    ) { Text("Wipe") }
                }
                if (showSecret) {
                    TextField(
                        state = TextState(""),
                        keyboardOptions = KeyboardOptions(type = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth().height(40.dp).semantics { label = "Secret" },
                    )
                }
            }
        }.use { app ->
            val agent = app.agent()
            val secretRef = agent.snapshot().components.first { it.label == "Secret" }.ref

            // Select on a tab marked agentConfirm MUST fail closed without allow (no bypass!)
            val res = agent.act(AgentStep("DangerTabs", AgentAction.Select("Wipe")))
            assertFalse(res.ok)
            assertTrue(
                res.error?.message?.contains("Needs a person: \"Wipes all data\"") == true,
                "Expected confirm refusal, got: ${res.error?.message}",
            )
            assertFalse(deletedTab)

            // Pre-resolution SetText failure (departed password ref) MUST redact SetText in audit!
            showSecret = false
            app.frame()
            val failedSet = agent.act(AgentStep(secretRef, AgentAction.SetText("my-leaked-password")))
            assertFalse(failedSet.ok)
            val audited = audit.last().step.action as AgentAction.SetText
            assertEquals(REDACTED_TEXT, audited.text)
        }
    }
}
