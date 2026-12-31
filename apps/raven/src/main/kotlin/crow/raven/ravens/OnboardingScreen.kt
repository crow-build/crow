package crow.raven.ravens

import crow.agent.AgentHome
import crow.agent.AgentIdentity
import crow.lens.Lens
import crow.lens.LensMotion
import crow.lens.LensShape
import crow.lens.ListGroup
import crow.motion.animateFloat
import crow.raven.chrome.pageMargins
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.Signal
import crow.signals.signal
import crow.symbols.Symbols
import crow.symbols.rounded.Bolt
import crow.symbols.rounded.Groups
import crow.symbols.rounded.Lock
import crow.ui.Alignment
import crow.ui.AnimatedContent
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Icon
import crow.ui.Modifier
import crow.ui.Row
import crow.ui.ScrollState
import crow.ui.SizeTransform
import crow.ui.Symbol
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.align
import crow.ui.background
import crow.ui.contentDescription
import crow.ui.dp
import crow.ui.fadeIn
import crow.ui.fadeOut
import crow.ui.fillMaxSize
import crow.ui.fillMaxWidth
import crow.ui.focusController
import crow.ui.height
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.size
import crow.ui.slideInHorizontally
import crow.ui.slideOutHorizontally
import crow.ui.statusBarsPadding
import crow.ui.togetherWith
import crow.ui.using
import crow.ui.verticalScroll
import crow.ui.weight
import crow.ui.width
import crow.ui.widthIn

private const val WELCOME = 0
private const val LOOK = 1
private const val PERSON = 2
private const val STEPS = 3

/**
 * First launch: meet the primary raven, the person's front door (`RAVEN.md` §3). Three short steps
 * under one portrait that takes each choice as it's made: what Raven is, the raven's name and look,
 * and what to call the person (the first line of `USER.md`, optional). Everything can be changed
 * later on the ravens page.
 */
@Ui
internal fun OnboardingScreen(
    @Once ravens: Ravens,
    /** The raven's color as it's picked; the app themes itself with it. */
    @Once color: Signal<Int> = signal(AgentHome.DEFAULT_COLOR),
) {
    val step = signal(WELCOME)
    val name = TextState("Raven")
    val avatar = signal(AgentHome.DEFAULT_AVATAR)
    val personName = TextState("")
    val focus = focusController()
    val scroll = ScrollState()

    fun next() {
        focus.clearFocus()
        if (step.peek() < PERSON) {
            scroll.scrollTo(0)
            step.value = step.peek() + 1
            return
        }
        ravens.createPrimary(
            AgentIdentity(name.text.trim().ifEmpty { "Raven" }, avatar.peek(), color.peek()),
            personName.text,
        )
    }
    onBack(enabled = { step.peek() > WELCOME }) {
        focus.clearFocus()
        step.value = step.peek() - 1
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(scroll)
                .padding(pageMargins())
                .padding(top = 72.dp, bottom = PINNED_ACTION_SPACE + 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RavenPortrait(
                identity = AgentIdentity(name.text, avatar.value, color.value),
                sizeDp = 112f,
            )
            AnimatedContent(
                targetState = step.value,
                modifier = Modifier.fillMaxWidth().padding(top = 36.dp),
                contentAlignment = Alignment.TopCenter,
                transitionSpec = {
                    val forward = if (targetState > initialState) 1 else -1
                    (fadeIn(LensMotion.smooth) +
                        slideInHorizontally(LensMotion.smooth) { it / 3 * forward }) togetherWith
                        (fadeOut(LensMotion.snappy) +
                            slideOutHorizontally(LensMotion.smooth) { -it / 3 * forward }) using
                        SizeTransform(clip = false)
                },
            ) { shown ->
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    when (shown) {
                        WELCOME -> Welcome()
                        LOOK -> {
                            StepTitle("Make it yours", "Give your raven a name and a look.")
                            NameField(
                                state = name,
                                placeholder = "Raven",
                                label = "Name",
                                modifier =
                                    Modifier.widthIn(max = FORM_WIDTH)
                                        .padding(horizontal = 24.dp, vertical = 12.dp),
                                onDone = { focus.clearFocus() },
                            )
                            ListGroup(Modifier.widthIn(max = FORM_WIDTH)) {
                                LookPicker(
                                    avatar = avatar,
                                    color = color,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
                                )
                            }
                        }
                        else -> {
                            StepTitle("What should it call you?", "Leave it empty if you'd rather not say.")
                            NameField(
                                state = personName,
                                placeholder = "Your name",
                                label = "Your name",
                                modifier =
                                    Modifier.widthIn(max = FORM_WIDTH)
                                        .padding(horizontal = 24.dp, vertical = 20.dp),
                                onDone = ::next,
                            )
                        }
                    }
                }
            }
        }
        PinnedAction(
            text =
                when (step.value) {
                    WELCOME -> "Get started"
                    LOOK -> "Continue"
                    else -> "Start"
                },
            onClick = ::next,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
        StepDots(
            current = step.value,
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 20.dp),
        )
    }
}

/** What Raven is, in one line and three promises. */
@Ui
private fun Welcome() {
    Text(
        "Meet Raven",
        style = Lens.typography.largeTitle,
        color = Lens.colors.foreground,
    )
    Text(
        "An assistant that lives on your phone and works only for you.",
        style = Lens.typography.body.copy(textAlign = TextAlign.Center),
        color = Lens.colors.mutedForeground,
        modifier = Modifier.widthIn(max = 320.dp).padding(top = 8.dp),
    )
    Column(
        Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(start = 28.dp, end = 28.dp, top = 40.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Promise(
            Symbols.Rounded.Lock,
            "Yours alone",
            "Chats and memory are kept on your phone. To answer, it talks straight to the model you pick.",
        )
        Promise(
            Symbols.Rounded.Bolt,
            "Gets things done",
            "It sets timers, uses your apps, and asks you before anything that matters.",
        )
        Promise(
            Symbols.Rounded.Groups,
            "One for each job",
            "Add a raven for shopping, study or work, each with a memory of its own.",
        )
    }
}

@Ui
private fun Promise(@Once symbol: Symbol, @Once title: String, @Once body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(
            symbol = symbol,
            size = 24.dp,
            tint = Lens.colors.foreground,
            contentDescription = null,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Lens.typography.headline, color = Lens.colors.foreground)
            Text(body, style = Lens.typography.subheadline, color = Lens.colors.mutedForeground)
        }
    }
}

@Ui
private fun StepTitle(@Once title: String, @Once body: String) {
    Text(
        title,
        style = Lens.typography.title1.copy(textAlign = TextAlign.Center),
        color = Lens.colors.foreground,
        modifier = Modifier.padding(horizontal = 24.dp),
    )
    Text(
        body,
        style = Lens.typography.body.copy(textAlign = TextAlign.Center),
        color = Lens.colors.mutedForeground,
        modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 6.dp),
    )
}

/** Where the person is: a dot for each step, the current one drawn long. */
@Ui
private fun StepDots(current: Int, @Once modifier: Modifier = Modifier) {
    Row(
        modifier.contentDescription("Step ${current + 1} of $STEPS"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (index in 0 until STEPS) {
            val on = animateFloat(LensMotion.smooth) { if (index == current) 1f else 0f }
            Box(
                Modifier.height(6.dp)
                    .width { 6.dp + 14.dp * on.value }
                    .background(
                        if (index == current) Lens.colors.foreground else Lens.colors.quaternaryLabel,
                        LensShape.Capsule,
                    )
            )
        }
    }
}
