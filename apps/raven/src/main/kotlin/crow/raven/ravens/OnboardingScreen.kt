package crow.raven.ravens

import crow.agent.AgentHome
import crow.agent.AgentIdentity
import crow.lens.Lens
import crow.lens.ListGroup
import crow.lens.ListTextField
import crow.runtime.Once
import crow.runtime.TextState
import crow.runtime.Ui
import crow.signals.signal
import crow.ui.Alignment
import crow.ui.Arrangement
import crow.ui.Box
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.ScrollState
import crow.ui.Text
import crow.ui.TextAlign
import crow.ui.align
import crow.ui.background
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.imePadding
import crow.ui.navigationBarsPadding
import crow.ui.padding
import crow.ui.statusBarsPadding
import crow.ui.verticalScroll

/**
 * First launch: meet the primary raven, the person's front door (`RAVEN.md` §3). The person names
 * it, picks its look, and may say what to call them (the first line of `USER.md`). Everything can
 * be changed later on the ravens page.
 */
@Ui
internal fun OnboardingScreen(@Once ravens: Ravens) {
    val name = TextState("Raven")
    val avatar = signal(AgentHome.DEFAULT_AVATAR)
    val color = signal(AgentHome.DEFAULT_COLOR)
    val personName = TextState("")

    fun start() {
        val identity =
            AgentIdentity(
                name = name.text.trim().ifEmpty { "Raven" },
                avatar = avatar.peek(),
                color = color.peek(),
            )
        ravens.createPrimary(identity, personName.text)
    }

    Box(Modifier.fillMaxSize().background(Lens.colors.groupedBackground)) {
        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(ScrollState())
                .padding(top = 40.dp, bottom = PINNED_ACTION_SPACE),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RavenAvatar(
                identity = AgentIdentity(name.text, avatar.value, color.value),
                sizeDp = 88f,
            )
            Text(
                "Meet your raven",
                style = Lens.typography.title1,
                color = Lens.colors.foreground,
                modifier = Modifier.padding(top = 12.dp),
            )
            Text(
                "It's your front door: it helps with anything, and when a job deserves its own " +
                    "raven, it says so. Its files stay on this phone, and you can change all of " +
                    "this later.",
                style = Lens.typography.subheadline.copy(textAlign = TextAlign.Center),
                color = Lens.colors.mutedForeground,
                modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp),
            )
            IdentityFields(name = name, avatar = avatar, color = color)
            ListGroup(
                header = "YOU",
                footer = "Optional. Your ravens read it from About you, which you can edit.",
            ) {
                ListTextField(
                    label = "Your name",
                    state = personName,
                    placeholder = "What should it call you?",
                    labelWidth = 104.dp,
                    divider = false,
                )
            }
        }
        PinnedAction(
            text = "Start",
            onClick = ::start,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}
