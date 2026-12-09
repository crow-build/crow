package crow.showcase.mixer

import crow.agent.bridge.AgentAction
import crow.agent.bridge.AgentBridge
import crow.agent.bridge.AgentChange
import crow.agent.bridge.AgentPolicy
import crow.agent.bridge.AgentStep
import crow.agent.bridge.AgentValue
import crow.agent.bridge.installAgentBridge
import crow.color.withAlpha
import crow.lens.Badge
import crow.lens.BadgeVariant
import crow.lens.Button
import crow.lens.ButtonSize
import crow.lens.ButtonVariant
import crow.lens.Card
import crow.lens.Input
import crow.lens.Lens
import crow.lens.LensRadius
import crow.lens.RadioGroup
import crow.lens.RadioItem
import crow.lens.Sheet
import crow.lens.Slider
import crow.lens.Switch
import crow.lens.TabContent
import crow.lens.TabList
import crow.lens.TabTrigger
import crow.lens.Tabs
import crow.motion.Motion
import crow.runtime.Once
import crow.runtime.PasswordTransformation
import crow.runtime.TextState
import crow.runtime.Ui
import crow.showcase.chrome.FloatingGlassBackPill
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.provideDelegate
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.East
import crow.symbols.rounded.Equalizer
import crow.symbols.rounded.Key
import crow.symbols.rounded.Refresh
import crow.symbols.rounded.Stop
import crow.symbols.rounded.Tune
import crow.symbols.rounded.West
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.ChangeOrigin
import crow.ui.Column
import crow.ui.FontWeight
import crow.ui.HapticType
import crow.ui.Icon
import crow.ui.ImeAction
import crow.ui.KeyboardOptions
import crow.ui.KeyboardType
import crow.ui.LazyColumn
import crow.ui.Modifier
import crow.ui.PaddingValues
import crow.ui.Role
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.SelectionGroupState
import crow.ui.SheetDetent
import crow.ui.SheetState
import crow.ui.Spacer
import crow.ui.Stroke
import crow.ui.Text
import crow.ui.UiClock
import crow.ui.VerticalScroll
import crow.ui.align
import crow.ui.background
import crow.ui.border
import crow.ui.clickable
import crow.ui.clip
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.drawWithContent
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.hapticFeedback
import crow.ui.height
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.semantics
import crow.ui.statusBarsPadding
import crow.ui.weight
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred

internal data class MixerPreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val crossfader: Float,
    val masterGain: Float,
    val deckATempo: Float,
    val eqLow: Float,
    val eqHigh: Float,
    val deckACue: Boolean,
    val deckBCue: Boolean,
    val syncLock: Boolean,
    val masterMute: Boolean,
)

private val MIXER_PRESETS: List<MixerPreset> =
    listOf(
        MixerPreset("p01", "Club Warmup", "Balanced floor · 120 BPM", 0.50f, 70f, 120f, 2f, 0f, true, false, true, false),
        MixerPreset("p02", "Deep House", "Warm low end · 125 BPM", 0.35f, 78f, 125f, 4f, -2f, true, true, true, false),
        MixerPreset("p03", "Berlin Techno", "Driving punch · 135 BPM", 0.50f, 88f, 135f, 6f, 2f, true, false, true, false),
        MixerPreset("p04", "Sunset Terrace", "Crisp highs · 115 BPM", 0.60f, 68f, 115f, 0f, 4f, false, true, true, false),
        MixerPreset("p05", "Acid Bassline", "Mid scoop · 130 BPM", 0.25f, 82f, 130f, 6f, 4f, true, false, true, false),
        MixerPreset("p06", "Midnight Garage", "Tight groove · 130 BPM", 0.45f, 76f, 130f, 4f, 2f, true, true, true, false),
        MixerPreset("p07", "Vocal Boost", "Clean presence · 110 BPM", 0.50f, 74f, 110f, -2f, 6f, false, false, false, false),
        MixerPreset("p08", "Lo-Fi Vinyl", "Soft top rolloff · 90 BPM", 0.40f, 64f, 90f, 2f, -6f, true, false, false, false),
        MixerPreset("p09", "Festival Peak", "Full energy · 140 BPM", 0.50f, 95f, 140f, 8f, 4f, true, true, true, false),
        MixerPreset("p10", "Sub Heavy", "Deep rumble · 125 BPM", 0.30f, 80f, 125f, 10f, -2f, true, false, true, false),
        MixerPreset("p11", "Dub Echo", "Spacious mix · 115 BPM", 0.65f, 72f, 115f, 4f, 2f, false, true, true, false),
        MixerPreset("p12", "Radio Edit", "Flat broadcast · 120 BPM", 0.50f, 75f, 120f, 0f, 0f, false, false, true, false),
        MixerPreset("p13", "Minimal Pulse", "Focused center · 125 BPM", 0.50f, 78f, 125f, 2f, 2f, true, false, true, false),
        MixerPreset("p14", "Breakbeat Cut", "Deck B lead · 135 BPM", 0.80f, 84f, 135f, 4f, 4f, false, true, true, false),
        MixerPreset("p15", "Ambient Drift", "Gentle fade · 85 BPM", 0.55f, 58f, 85f, -4f, 2f, false, false, false, false),
        MixerPreset("p16", "Disco Filter", "Bright sparkle · 120 BPM", 0.45f, 79f, 120f, 2f, 6f, true, true, true, false),
        MixerPreset("p17", "Warehouse Raw", "Hard floor · 145 BPM", 0.50f, 92f, 145f, 8f, 2f, true, false, true, false),
        MixerPreset("p18", "Afro Groove", "Percussive warmth · 115 BPM", 0.40f, 76f, 115f, 4f, 2f, true, true, true, false),
        MixerPreset("p19", "Synthwave Drive", "Retro shimmer · 110 BPM", 0.50f, 80f, 110f, 2f, 6f, false, true, true, false),
        MixerPreset("p20", "Acoustic Live", "Natural balance · 95 BPM", 0.50f, 70f, 95f, -2f, 2f, false, false, false, false),
        MixerPreset("p21", "Late Night Dub", "Deep low cut · 115 BPM", 0.70f, 66f, 115f, 6f, -4f, false, true, true, false),
        MixerPreset("p22", "Detuned Trance", "Wide high lift · 140 BPM", 0.50f, 86f, 140f, 4f, 8f, true, true, true, false),
        MixerPreset("p23", "Jungle Chop", "Fast breaks · 160 BPM", 0.20f, 88f, 160f, 6f, 4f, true, false, true, false),
        MixerPreset("p24", "Sunrise Ambient", "Soft outro · 85 BPM", 0.75f, 60f, 85f, -2f, 4f, false, true, false, false),
    )

private const val CROSSFADE_DURATION_MS: Float = 2_000f

private data class PendingMixerApproval(
    val reason: String,
    val targetLabel: String,
    val waitedForSummary: String?,
    val decision: CompletableDeferred<Boolean>,
)

/**
 * Interactive **Agent Bridge Mixer Demo** (`AGENT-BRIDGE.md` §11 slice B2).
 *
 * Installs a window-scoped [AgentBridge] with a Lens [Sheet] confirmation flow for `agentConfirm`
 * actions, exposes continuous and stepped sliders, toggles, tabs, a 24-item scrolling preset list,
 * an `agentSecret` OpenRouter API key field in Settings (in-memory only, never logged or
 * persisted), a live highlight ring following [AgentBridge.activeStep] /
 * [AgentBridge.activeComponent], and a settled change feed backed by [AgentBridge.subscribe].
 */
@Ui
internal fun AgentMixerStudio(@Once onBack: () -> Unit) {
    val haptics = hapticFeedback()
    val lensColors = Lens.colors

    // Mixer state
    val crossfader = signal(0.50f) // continuous 0..1
    val masterGain = signal(72f) // continuous 0..100
    val deckATempo = signal(120f) // stepped 80..160 (steps = 15 -> 5 BPM)
    val eqLow = signal(0f) // stepped -12..12 (steps = 11 -> 2 dB)
    val eqHigh = signal(0f) // stepped -12..12 (steps = 11 -> 2 dB)
    val deckACue = signal(true)
    val deckBCue = signal(false)
    val syncLock = signal(true)
    val masterMute = signal(false)
    val activePresetName = signal("Default")

    // A timed crossfade is long-running app work an agent can wait on (waitUntil). It ramps on
    // frames from Motion.clock rather than an Animatable: act() settles finite animations between
    // steps, so a 2 s Animatable would make press("Fade to Deck B") block until the fade ended.
    val fadeActive = signal(false)
    val fadeTargetLabel = signal<String?>(null)
    var fadeToken = 0

    fun cancelCrossfade() {
        fadeToken++
        fadeActive.value = false
        fadeTargetLabel.value = null
    }

    fun startCrossfade(targetValue: Float, targetName: String) {
        cancelCrossfade()
        val startValue = crossfader.peek()
        val clock = Motion.clock
        // Like every Crow animation, snap when there is no frame clock or animations are off.
        if (clock == null || Motion.timeScale <= 0f || abs(targetValue - startValue) < 1e-4f) {
            crossfader.value = targetValue
            return
        }
        val token = ++fadeToken
        val startMs = UiClock.uptimeMillis()
        fadeActive.value = true
        fadeTargetLabel.value = targetName

        fun nextFrame() {
            clock.requestFrame {
                // A newer fade, Stop Fade, a manual drag or leaving the screen bumped the token.
                if (fadeToken != token) return@requestFrame
                val elapsed = (UiClock.uptimeMillis() - startMs) * Motion.timeScale
                val progress = (elapsed / CROSSFADE_DURATION_MS).coerceIn(0f, 1f)
                crossfader.value = startValue + (targetValue - startValue) * progress
                if (progress < 1f) {
                    nextFrame()
                } else {
                    fadeActive.value = false
                    fadeTargetLabel.value = null
                }
            }
        }
        nextFrame()
    }

    onCleanup { cancelCrossfade() }

    // Tabs & Settings state (API key stays strictly in memory — never logged or persisted!)
    val tabState = SelectionGroupState.single("mixer", allowEmpty = false)
    val apiKeyState = TextState("")
    val selectedModel = signal("Claude Sonnet")

    // Lens approval sheet state for agentConfirm steps
    val approvalSheetState = SheetState(detents = listOf(SheetDetent.Medium))
    val pendingApproval = signal<PendingMixerApproval?>(null)

    fun resolveApproval(approved: Boolean) {
        val current = pendingApproval.peek() ?: return
        approvalSheetState.hide()
        pendingApproval.value = null
        current.decision.complete(approved)
    }

    fun resetMixer() {
        cancelCrossfade()
        crossfader.value = 0.50f
        masterGain.value = 72f
        deckATempo.value = 120f
        eqLow.value = 0f
        eqHigh.value = 0f
        deckACue.value = true
        deckBCue.value = false
        syncLock.value = true
        masterMute.value = false
        activePresetName.value = "Default"
    }

    fun applyPreset(preset: MixerPreset) {
        cancelCrossfade()
        crossfader.value = preset.crossfader
        masterGain.value = preset.masterGain
        deckATempo.value = preset.deckATempo
        eqLow.value = preset.eqLow
        eqHigh.value = preset.eqHigh
        deckACue.value = preset.deckACue
        deckBCue.value = preset.deckBCue
        syncLock.value = preset.syncLock
        masterMute.value = preset.masterMute
        activePresetName.value = preset.name
    }

    // Install the window's AgentBridge scoped to this screen's Owner.
    val bridge =
        installAgentBridge(
            AgentPolicy(
                allow = { request ->
                    val confirmReason = request.confirm ?: return@AgentPolicy true
                    val decision = CompletableDeferred<Boolean>()
                    pendingApproval.value =
                        PendingMixerApproval(
                            reason = confirmReason,
                            targetLabel = request.component?.label ?: request.step.target,
                            waitedForSummary = formatWaitedFor(request.waitedFor),
                            decision = decision,
                        )
                    approvalSheetState.show()
                    try {
                        decision.await()
                    } finally {
                        approvalSheetState.hide()
                        if (pendingApproval.peek()?.decision === decision) {
                            pendingApproval.value = null
                        }
                    }
                }
            )
        )

    // Live settled change feed via bridge.subscribe (auto-disposed on cleanup).
    val recentChanges = signal<List<String>>(emptyList())
    val subscription =
        bridge.subscribe { change ->
            val entry = formatChangeEntry(change)
            recentChanges.value = (listOf(entry) + recentChanges.peek()).take(6)
        }
    onCleanup { subscription.dispose() }

    Box(Modifier.fillMaxSize().background(Lens.colors.background)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Live Agent Status Banner (tracks activeStep & activeComponent reactively)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Badge(
                    text = "Preset: ${activePresetName.value}",
                    variant = BadgeVariant.Secondary,
                )
                val statusLabel by {
                    val s = bridge.activeStep.value
                    val c = bridge.activeComponent.value
                    if (s != null) "Agent: ${c?.label ?: s.target}" else "Agent Ready"
                }
                if (bridge.activeStep.value != null) {
                    Badge(text = statusLabel, variant = BadgeVariant.Default)
                } else {
                    Badge(text = statusLabel, variant = BadgeVariant.Outline)
                }
            }

            // 3-Tab Console Navigation (Mixer / Presets / Settings)
            Tabs(state = tabState, modifier = Modifier.fillMaxSize()) {
                TabList(
                    modifier =
                        Modifier.fillMaxWidth()
                            .activeAgentRing(bridge, "Console Tabs", lensColors)
                            .semantics { contentDescription = "Console Tabs" }
                ) {
                    TabTrigger(value = "mixer", label = "Mixer", modifier = Modifier.weight(1f))
                    TabTrigger(value = "presets", label = "Presets", modifier = Modifier.weight(1f))
                    TabTrigger(value = "settings", label = "Settings", modifier = Modifier.weight(1f))
                }

                Spacer(Modifier.height(12.dp))

                // --- Tab 1: Mixer Controls ---
                TabContent(value = "mixer", modifier = Modifier.fillMaxSize()) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxWidth().padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            // Continuous Faders
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    SectionTitle("Master Deck")

                                    MixerSliderRow(
                                        bridge = bridge,
                                        label = "Crossfader",
                                        readout = formatCrossfader(crossfader.value),
                                        value = crossfader.value,
                                        onValueChange = {
                                            cancelCrossfade()
                                            crossfader.value = it
                                        },
                                        valueRange = 0f..1f,
                                        steps = 0,
                                    )

                                    // Timed crossfade: an agent can start a fade and waitUntil the
                                    // Crossfader passes a value before its next step.
                                    Column(
                                        Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                "Timed crossfade · 2 s",
                                                style = Lens.typography.footnote,
                                                color = Lens.colors.mutedForeground,
                                            )
                                            val fadeStatus by {
                                                val dest = fadeTargetLabel.value
                                                if (fadeActive.value && dest != null) {
                                                    "Fading to $dest"
                                                } else {
                                                    "Fade Idle"
                                                }
                                            }
                                            if (fadeActive.value) {
                                                Badge(text = fadeStatus, variant = BadgeVariant.Default)
                                            } else {
                                                Badge(text = fadeStatus, variant = BadgeVariant.Secondary)
                                            }
                                        }
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Button(
                                                onClick = {
                                                    haptics.perform(HapticType.Selection)
                                                    startCrossfade(0f, "Deck A")
                                                },
                                                variant = ButtonVariant.Outline,
                                                size = ButtonSize.Sm,
                                                modifier =
                                                    Modifier.weight(1f)
                                                        .contentDescription("Fade to Deck A")
                                                        .activeAgentRing(bridge, "Fade to Deck A", lensColors),
                                            ) {
                                                Icon(Symbols.Rounded.West, size = 16.dp, contentDescription = null)
                                                Text("Deck A")
                                            }
                                            Button(
                                                onClick = {
                                                    haptics.perform(HapticType.Selection)
                                                    cancelCrossfade()
                                                },
                                                enabled = fadeActive.value,
                                                variant = ButtonVariant.Secondary,
                                                size = ButtonSize.IconSm,
                                                modifier =
                                                    Modifier.contentDescription("Stop Fade")
                                                        .activeAgentRing(bridge, "Stop Fade", lensColors),
                                            ) {
                                                Icon(Symbols.Rounded.Stop, size = 18.dp, contentDescription = null)
                                            }
                                            Button(
                                                onClick = {
                                                    haptics.perform(HapticType.Selection)
                                                    startCrossfade(1f, "Deck B")
                                                },
                                                variant = ButtonVariant.Default,
                                                size = ButtonSize.Sm,
                                                modifier =
                                                    Modifier.weight(1f)
                                                        .contentDescription("Fade to Deck B")
                                                        .activeAgentRing(bridge, "Fade to Deck B", lensColors),
                                            ) {
                                                Text("Deck B")
                                                Icon(Symbols.Rounded.East, size = 16.dp, contentDescription = null)
                                            }
                                        }
                                    }

                                    MixerSliderRow(
                                        bridge = bridge,
                                        label = "Master Gain",
                                        readout = "${masterGain.value.roundToInt()}%",
                                        value = masterGain.value,
                                        onValueChange = { masterGain.value = it },
                                        valueRange = 0f..100f,
                                        steps = 0,
                                    )
                                }
                            }

                            // Stepped Faders
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    SectionTitle("Tone & Tempo")

                                    MixerSliderRow(
                                        bridge = bridge,
                                        label = "Deck A Tempo",
                                        readout = "${deckATempo.value.roundToInt()} BPM",
                                        value = deckATempo.value,
                                        onValueChange = { deckATempo.value = it },
                                        valueRange = 80f..160f,
                                        steps = 15,
                                    )

                                    MixerSliderRow(
                                        bridge = bridge,
                                        label = "EQ Low",
                                        readout = formatDb(eqLow.value),
                                        value = eqLow.value,
                                        onValueChange = { eqLow.value = it },
                                        valueRange = -12f..12f,
                                        steps = 11,
                                    )

                                    MixerSliderRow(
                                        bridge = bridge,
                                        label = "EQ High",
                                        readout = formatDb(eqHigh.value),
                                        value = eqHigh.value,
                                        onValueChange = { eqHigh.value = it },
                                        valueRange = -12f..12f,
                                        steps = 11,
                                    )
                                }
                            }

                            // Toggles
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    SectionTitle("Routing & Switches")

                                    MixerToggleRow(
                                        bridge = bridge,
                                        label = "Deck A Cue",
                                        checked = deckACue.value,
                                        onCheckedChange = { deckACue.value = it },
                                    )
                                    MixerToggleRow(
                                        bridge = bridge,
                                        label = "Deck B Cue",
                                        checked = deckBCue.value,
                                        onCheckedChange = { deckBCue.value = it },
                                    )
                                    MixerToggleRow(
                                        bridge = bridge,
                                        label = "Sync Lock",
                                        checked = syncLock.value,
                                        onCheckedChange = { syncLock.value = it },
                                    )
                                    MixerToggleRow(
                                        bridge = bridge,
                                        label = "Master Mute",
                                        checked = masterMute.value,
                                        onCheckedChange = { masterMute.value = it },
                                    )
                                }
                            }

                            // Protected Reset Action (agentConfirm -> Lens Sheet)
                            Card(Modifier.fillMaxWidth()) {
                                Row(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        SectionTitle("Console Actions")
                                        Text(
                                            "Requires human approval via Lens sheet.",
                                            style = Lens.typography.footnote,
                                            color = Lens.colors.mutedForeground,
                                        )
                                    }
                                    Button(
                                        onClick = {
                                            haptics.perform(HapticType.Heavy)
                                            resetMixer()
                                        },
                                        variant = ButtonVariant.Destructive,
                                        size = ButtonSize.Md,
                                        modifier =
                                            Modifier.activeAgentRing(bridge, "Reset", lensColors).semantics {
                                                agentConfirm(
                                                    "Resets all mixer faders, toggles, and presets to defaults"
                                                )
                                            },
                                    ) {
                                        Icon(
                                            Symbols.Rounded.Refresh,
                                            size = 16.dp,
                                            tint = 0xFFFFFFFF.toInt(),
                                        )
                                        Text("Reset")
                                    }
                                }
                            }

                            // Settled Change Log (from bridge.subscribe)
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SectionTitle("Recent Settled Changes")
                                    if (recentChanges.value.isEmpty()) {
                                        Text(
                                            "No settled changes yet. Adjust a control or drive via AgentBridge.",
                                            style = Lens.typography.footnote,
                                            color = Lens.colors.mutedForeground,
                                        )
                                    } else {
                                        Text(
                                            recentChanges.value.joinToString("\n"),
                                            style = Lens.typography.caption1,
                                            color = Lens.colors.foreground,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // --- Tab 2: Scrolling Preset List (24 items) ---
                TabContent(value = "presets", modifier = Modifier.fillMaxSize()) {
                    Column(
                        Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionTitle("Mix Presets")
                        LazyColumn(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .weight(1f)
                                    .activeAgentRing(bridge, "Preset List", lensColors)
                                    .semantics { contentDescription = "Preset List" },
                            contentPadding = PaddingValues(bottom = 24.dp),
                        ) {
                            items(MIXER_PRESETS, key = { it.id }) { preset ->
                                val isSelected by { activePresetName.value == preset.name }
                                val rowShape = RoundedCornerShape(LensRadius.lg)
                                Row(
                                    Modifier.fillMaxWidth()
                                        .padding(vertical = 4.dp)
                                        .activeAgentRing(bridge, preset.name, lensColors)
                                        .clip(rowShape)
                                        .background(
                                            if (isSelected) Lens.colors.accent.withAlpha(0.14f)
                                            else Lens.colors.card,
                                            rowShape,
                                        )
                                        .border(
                                            1.dp,
                                            if (isSelected) Lens.colors.accent else Lens.colors.border,
                                            rowShape,
                                        )
                                        .clickable {
                                            haptics.perform(HapticType.Selection)
                                            applyPreset(preset)
                                        }
                                        .semantics {
                                            role = Role.Button
                                            contentDescription = preset.name
                                        }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            preset.name,
                                            style =
                                                Lens.typography.headline.copy(
                                                    fontWeight = FontWeight.SemiBold
                                                ),
                                            color = Lens.colors.foreground,
                                        )
                                        Text(
                                            preset.subtitle,
                                            style = Lens.typography.footnote,
                                            color = Lens.colors.mutedForeground,
                                        )
                                    }
                                    if (isSelected) {
                                        Badge("Active", variant = BadgeVariant.Default)
                                    }
                                }
                            }
                        }
                    }
                }

                // --- Tab 3: Settings (agentSecret OpenRouter API key) ---
                TabContent(value = "settings", modifier = Modifier.fillMaxSize()) {
                    VerticalScroll(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxWidth().padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    SectionTitle("Model Settings")
                                    Text(
                                        "Typed at runtime and held only in memory. Marked agentSecret() so snapshots, queries, changes, and audit records never expose the key.",
                                        style = Lens.typography.footnote,
                                        color = Lens.colors.mutedForeground,
                                    )

                                    Input(
                                        state = apiKeyState,
                                        placeholder = "OpenRouter API Key",
                                        keyboardOptions =
                                            KeyboardOptions(
                                                type = KeyboardType.Password,
                                                imeAction = ImeAction.Done,
                                            ),
                                        outputTransformation = PasswordTransformation,
                                        leading = {
                                            Icon(Symbols.Rounded.Key, size = 18.dp)
                                        },
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .activeAgentRing(bridge, "OpenRouter API Key", lensColors)
                                                .semantics { agentSecret() },
                                    )

                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val configured by { apiKeyState.text.isNotEmpty() }
                                        if (configured) {
                                            Badge(text = "Key configured", variant = BadgeVariant.Default)
                                        } else {
                                            Badge(text = "No key set", variant = BadgeVariant.Secondary)
                                        }
                                        Button(
                                            onClick = { apiKeyState.clear() },
                                            variant = ButtonVariant.Outline,
                                            size = ButtonSize.Sm,
                                        ) {
                                            Text("Clear API Key")
                                        }
                                    }
                                }
                            }

                            Card(Modifier.fillMaxWidth()) {
                                Column(
                                    Modifier.fillMaxWidth().padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SectionTitle("Model Profile")
                                    RadioGroup(
                                        Modifier.fillMaxWidth()
                                            .activeAgentRing(bridge, "Model", lensColors)
                                            .semantics { contentDescription = "Model" }
                                    ) {
                                        for (choice in
                                            listOf("Claude Sonnet", "Gemini Flash", "GPT-4o")) {
                                            RadioItem(
                                                selected = selectedModel.value == choice,
                                                onClick = { selectedModel.value = choice },
                                                label = choice,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Floating Liquid Glass Back Pill
        Box(
            Modifier.align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(top = 10.dp, start = 16.dp)
        ) {
            FloatingGlassBackPill(title = "Agent Mixer", onBack = onBack)
        }

        // Lens Approval Sheet for agentConfirm steps
        Sheet(
            state = approvalSheetState,
            onDismissRequest = { resolveApproval(false) },
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Symbols.Rounded.Equalizer, size = 20.dp, tint = Lens.colors.accent)
                    Text(
                        "Confirm agent action",
                        style = Lens.typography.title3.copy(fontWeight = FontWeight.SemiBold),
                        color = Lens.colors.foreground,
                        modifier = Modifier.semantics { heading() },
                    )
                }

                if (pendingApproval.value != null) {
                    Badge(
                        text = pendingApproval.value?.targetLabel ?: "",
                        variant = BadgeVariant.Secondary,
                    )
                    Text(
                        pendingApproval.value?.reason ?: "",
                        style = Lens.typography.body,
                        color = Lens.colors.foreground,
                    )
                    if (pendingApproval.value?.waitedForSummary != null) {
                        Text(
                            pendingApproval.value?.waitedForSummary ?: "",
                            style = Lens.typography.footnote,
                            color = Lens.colors.mutedForeground,
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Button(
                        onClick = { resolveApproval(false) },
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = { resolveApproval(true) },
                        variant = ButtonVariant.Destructive,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Approve")
                    }
                }
            }
        }
    }
}

@Ui
private fun SectionTitle(@Once title: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Symbols.Rounded.Tune, size = 15.dp, tint = Lens.colors.accent)
        Text(
            title,
            style = Lens.typography.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = Lens.colors.foreground,
            modifier = Modifier.semantics { heading() },
        )
    }
}

@Ui
private fun MixerSliderRow(
    @Once bridge: AgentBridge,
    @Once label: String,
    readout: String,
    value: Float,
    @Once onValueChange: (Float) -> Unit,
    @Once valueRange: ClosedFloatingPointRange<Float>,
    @Once steps: Int,
) {
    val colors = Lens.colors
    Column(
        Modifier.fillMaxWidth()
            .activeAgentRing(bridge, label, colors)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = Lens.typography.callout, color = Lens.colors.foreground)
            Text(readout, style = Lens.typography.footnote, color = Lens.colors.accent)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
    }
}

@Ui
private fun MixerToggleRow(
    @Once bridge: AgentBridge,
    @Once label: String,
    checked: Boolean,
    @Once onCheckedChange: (Boolean) -> Unit,
) {
    val colors = Lens.colors
    Row(
        Modifier.fillMaxWidth()
            .activeAgentRing(bridge, label, colors)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Lens.typography.callout, color = Lens.colors.foreground)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

/**
 * Draws a crisp reactive accent highlight ring around whichever control [AgentBridge.activeStep] /
 * [AgentBridge.activeComponent] is currently operating on. Runs purely in the draw phase so moving
 * the ring triggers zero relayout.
 */
private fun Modifier.activeAgentRing(
    bridge: AgentBridge,
    label: String,
    colors: crow.lens.LensColors,
): Modifier =
    drawWithContent {
        drawContent()
        val comp = bridge.activeComponent.value
        val step = bridge.activeStep.value
        val active =
            (comp != null && comp.label.equals(label, ignoreCase = true)) ||
                (step != null && step.target.equals(label, ignoreCase = true))
        if (active) {
            val strokePx = 2.5.dp.toPx()
            val half = strokePx * 0.5f
            drawRoundRect(
                color = colors.accent,
                cornerRadius = LensRadius.md.toPx(),
                left = half,
                top = half,
                right = width - half,
                bottom = height - half,
                style = Stroke(strokePx),
            )
        }
    }

private fun formatCrossfader(value: Float): String {
    val pct = ((value - 0.5f) * 200f).roundToInt()
    return when {
        pct < -3 -> "Deck A ${-pct}%"
        pct > 3 -> "Deck B $pct%"
        else -> "Center"
    }
}

private fun formatDb(db: Float): String {
    val rounded = db.roundToInt()
    return if (rounded > 0) "+$rounded dB" else "$rounded dB"
}

private fun formatWaitedFor(waitedFor: List<AgentStep>): String? {
    if (waitedFor.isEmpty()) return null
    val parts =
        waitedFor.mapNotNull { step ->
            val w = step.action as? AgentAction.WaitUntil ?: return@mapNotNull null
            val v =
                when (val av = w.value) {
                    is AgentValue.Text -> "\"${av.value}\""
                    is AgentValue.Number -> av.value.toString()
                    is AgentValue.Bool -> av.value.toString()
                    AgentValue.Null -> "null"
                }
            "${step.target} ${w.key.serialName} ${w.op.symbol} $v"
        }
    return if (parts.isEmpty()) null else "Triggered after: ${parts.joinToString(" and ")}"
}

private fun formatChangeEntry(change: AgentChange): String {
    val who =
        when (change.origin) {
            ChangeOrigin.Person -> "Person"
            ChangeOrigin.Agent -> "Agent"
            ChangeOrigin.App -> "App"
        }
    val target = change.label ?: change.ref
    val afterStr =
        when (val v = change.after) {
            is AgentValue.Text -> v.value
            is AgentValue.Number -> ((v.value * 100.0).roundToInt() / 100.0).toString()
            is AgentValue.Bool -> if (v.value) "on" else "off"
            AgentValue.Null,
            null -> "null"
        }
    return "[$who] $target.${change.key.serialName} → $afterStr"
}
