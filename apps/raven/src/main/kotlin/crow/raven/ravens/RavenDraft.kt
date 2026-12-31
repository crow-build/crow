package crow.raven.ravens

import crow.agent.AgentHome
import crow.agent.AgentProfile
import crow.runtime.TextState
import crow.signals.Signal
import crow.signals.signal

/**
 * What the person has written about a raven in the editor. For a new raven it outlives the editor,
 * so going back to look something up loses nothing; [clear] starts over.
 */
internal class RavenDraft(from: AgentProfile? = null) {
    val name: TextState = TextState(from?.identity?.name.orEmpty())
    val avatar: Signal<String> = signal(from?.identity?.avatar ?: AgentHome.DEFAULT_AVATAR)
    val color: Signal<Int> = signal(from?.identity?.color ?: NEW_COLOR)
    val soul: TextState = TextState(from?.soul.orEmpty())
    val rules: TextState = TextState(from?.rules.orEmpty())

    /** Whether there's nothing of the person's in it. Tracked. */
    fun isEmpty(): Boolean = name.text.isBlank() && soul.text.isBlank() && rules.text.isBlank()

    /** Fills the draft from [starter], to be changed freely. */
    fun fill(starter: RavenStarter) {
        name.setText(starter.name)
        avatar.value = starter.avatar
        color.value = starter.color
        soul.setText(starter.soul)
        rules.setText(starter.rules)
    }

    fun clear() {
        name.setText("")
        soul.setText("")
        rules.setText("")
        avatar.value = AgentHome.DEFAULT_AVATAR
        color.value = NEW_COLOR
    }

    private companion object {
        /** Not the primary's, so two ravens don't start out looking the same. */
        val NEW_COLOR: Int = Ravens.COLORS[1]
    }
}

/** A raven for a common job, offered as a start when making one. */
internal class RavenStarter(
    val name: String,
    val avatar: String,
    val color: Int,
    val soul: String,
    val rules: String,
    /** What to ask it first. */
    val suggestions: List<String>,
)

/**
 * A few things to say first to a raven that looks like [avatar]: a [RavenStarter]'s own when the
 * face is one's, else what any raven can do.
 */
internal fun suggestionsFor(avatar: String?): List<String> =
    RAVEN_STARTERS.firstOrNull { it.avatar == avatar }?.suggestions
        ?: listOf(
            "Remind me to stretch in an hour",
            "Help me plan a weekend trip",
            "What can you do for me?",
        )

internal val RAVEN_STARTERS: List<RavenStarter> =
    listOf(
        RavenStarter(
            name = "Shopping",
            avatar = "🛒",
            color = 0xFFF59E0B.toInt(),
            soul = "Practical and thrifty. Short lists, no small talk.",
            rules =
                "Keep my shopping list, compare prices and sizes, and suggest cheaper swaps. " +
                    "Never buy anything.",
            suggestions =
                listOf(
                    "Start a shopping list",
                    "What am I likely to run out of soon?",
                    "Help me choose a new vacuum",
                ),
        ),
        RavenStarter(
            name = "Study",
            avatar = "🎓",
            color = 0xFF0EA5E9.toInt(),
            soul = "Patient and curious. Explains with small examples and checks I followed.",
            rules =
                "Help me learn: explain, quiz me, and plan revision around my exams. " +
                    "Guide me to the answer before giving it.",
            suggestions =
                listOf(
                    "Quiz me on something I'm learning",
                    "Explain compound interest simply",
                    "Plan my revision for the next two weeks",
                ),
        ),
        RavenStarter(
            name = "Fitness",
            avatar = "💪",
            color = 0xFFEC4899.toInt(),
            soul = "Encouraging and realistic. Celebrates showing up.",
            rules =
                "Plan workouts I can keep to, track what I tell you I did, and remind me gently. " +
                    "Send me to a doctor for pain or injuries.",
            suggestions =
                listOf(
                    "Plan three workouts for this week",
                    "Give me a 10 minute stretch",
                    "Remind me to move every hour today",
                ),
        ),
        RavenStarter(
            name = "Travel",
            avatar = "✈️",
            color = 0xFF8B5CF6.toInt(),
            soul = "Well-traveled and calm. Gives one good suggestion rather than ten.",
            rules =
                "Plan trips, keep packing lists and remember what I liked. " +
                    "Say when something needs checking before I book.",
            suggestions =
                listOf(
                    "Plan a weekend trip",
                    "Make a packing list for five days",
                    "What should I sort out before I fly?",
                ),
        ),
        RavenStarter(
            name = "Cooking",
            avatar = "🍳",
            color = 0xFF10B981.toInt(),
            soul = "Relaxed and inventive. Talks like a friend at the stove.",
            rules =
                "Suggest meals from what I have, scale recipes and time the steps. " +
                    "Remember allergies and what I don't like.",
            suggestions =
                listOf(
                    "What can I make in 20 minutes?",
                    "Plan dinners for this week",
                    "Set a timer for 12 minutes",
                ),
        ),
        RavenStarter(
            name = "Work",
            avatar = "💼",
            color = 0xFF64748B.toInt(),
            soul = "Crisp and organized. Leads with what matters.",
            rules =
                "Draft messages, turn notes into tasks and help me plan the day. " +
                    "Never send anything without asking.",
            suggestions =
                listOf(
                    "Help me plan my day",
                    "Draft a polite follow-up message",
                    "Turn my notes into tasks",
                ),
        ),
    )
