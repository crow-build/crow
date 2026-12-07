package crow.raven.ravens

import crow.agent.AgentDirectory
import crow.agent.AgentIdentity
import crow.agent.AgentProfile
import crow.signals.Read
import crow.signals.Signal
import crow.signals.signal
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The person's ravens (`RAVEN.md` §3), kept as open files in [directory]: who they are, the shared
 * `USER.md`, and which one is open. Each raven has one conversation, [conversationId], which
 * [RavenReplies] runs on `crow-agent`.
 *
 * The files are small and read on the calling thread, like the rest of Raven's local state.
 */
public class Ravens(public val directory: AgentDirectory) {
    init {
        // Ravens deleted while their files were still in use, before the process ended.
        for (raven in directory.list()) if (deleting(raven.id)) directory.delete(raven.id)
    }

    private val all: Signal<List<AgentProfile>> = signal(visible())

    /** Every raven, the primary first, then by name. */
    public val list: Read<List<AgentProfile>>
        get() = all

    /**
     * `USER.md` as it is now on disk: what every raven knows about the person. Read fresh each
     * time, since the primary raven may have changed it.
     */
    public fun userNotes(): String = directory.readUser(Int.MAX_VALUE)

    /** The raven whose conversation is open; the primary when the app starts. */
    public val selectedId: Signal<String?> = signal(all.peek().firstOrNull { it.primary }?.id)

    /** The primary raven, or `null` until onboarding has made one. Tracked. */
    public fun primary(): AgentProfile? = all.value.firstOrNull { it.primary }

    /** Raven [id], or `null` if there's none. Tracked. */
    public fun byId(id: String): AgentProfile? = all.value.firstOrNull { it.id == id }

    /** The open raven. Tracked. */
    public fun selected(): AgentProfile? = selectedId.value?.let(::byId)

    /**
     * Onboarding: makes the primary raven from [identity] and, when the person gave one, starts
     * `USER.md` with their [personName]. Selects it.
     */
    public fun createPrimary(identity: AgentIdentity, personName: String): AgentProfile {
        val created =
            directory.create(
                AgentProfile(
                    id = "",
                    identity = identity,
                    soul = DEFAULT_PRIMARY_SOUL,
                    rules = DEFAULT_PRIMARY_RULES,
                    primary = true,
                )
            )
        val name = personName.trim().replace(Regex("\\s+"), " ")
        if (name.isNotEmpty() && directory.readUser(Int.MAX_VALUE).isBlank()) {
            saveUserNotes("- Name: $name")
        }
        refresh()
        selectedId.value = created.id
        return created
    }

    /**
     * Adds a raven from [profile] (never a second primary) and returns it with its new id.
     *
     * When [beforePublish] is supplied, it runs after [directory] assigns the raven's id and
     * **before** [list] publishes the new raven, so per-raven state (such as capability scopes)
     * can be persisted before observers of [list] (like `RavenReplies`'s Simple-default seeding)
     * react to the new raven (`RAVEN-R7.md` §2).
     */
    public fun create(
        profile: AgentProfile,
        beforePublish: (AgentProfile) -> Unit = {},
    ): AgentProfile {
        val created = directory.create(profile.copy(primary = false))
        beforePublish(created)
        refresh()
        return created
    }

    /**
     * Creates a raven off the UI thread on [io], runs [beforePublish] on [io] before [list]
     * publishes the new raven, and then refreshes [list] on the caller's dispatcher.
     *
     * Use this from UI flows that persist capability scopes alongside creation so all disk I/O
     * stays off the UI thread and `ScopeStore.setAgentScopes` strictly precedes any observer of
     * [list] (`RAVEN-R7.md` §§1–2).
     */
    public suspend fun createAsync(
        profile: AgentProfile,
        io: CoroutineContext = Dispatchers.IO,
        beforePublish: suspend (AgentProfile) -> Unit = {},
    ): AgentProfile {
        val created =
            withContext(io) {
                val createdProfile = directory.create(profile.copy(primary = false))
                beforePublish(createdProfile)
                createdProfile
            }
        refresh()
        return created
    }

    /** Saves an edited [profile]; whether it's the primary doesn't change. */
    public fun update(profile: AgentProfile) {
        directory.update(profile)
        refresh()
    }

    /**
     * Deletes raven [id]: it leaves [list] now (if it was selected, the primary is), and its files
     * are marked for [deleteFiles], once nothing writes them. Until they're gone a new raven never
     * gets its id; if the process ends first, the next start deletes them. The primary can't be
     * deleted. Its conversation is the app's to delete (`deleteRaven`).
     */
    public fun delete(id: String) {
        val raven = all.peek().firstOrNull { it.id == id } ?: return
        check(!raven.primary) { "The primary raven can't be deleted" }
        File(directory.home(id).root, DELETING).writeText("")
        refresh()
        if (selectedId.peek() == id) selectedId.value = all.peek().firstOrNull { it.primary }?.id
    }

    /** Deletes the files of raven [id], which [delete] marked; from any thread. */
    public fun deleteFiles(id: String) {
        if (deleting(id)) directory.delete(id)
    }

    private fun deleting(id: String): Boolean = File(directory.home(id).root, DELETING).exists()

    // Marked, or already moved out (mark and all) by deleteFiles on another thread since the list
    // was read: either way it's gone. The mark is checked first, so one can't slip between.
    private fun visible(): List<AgentProfile> = directory.list().filter { !deleting(it.id) && directory.home(it.id).exists() }

    /** Replaces `USER.md` with [text]. */
    public fun saveUserNotes(text: String) {
        directory.writeUser(text)
    }

    private fun refresh() {
        all.value = visible()
    }

    public companion object {
        private const val PREFIX = "raven:"

        /** Marks a raven's home as deleted while its files wait to go. */
        private const val DELETING = ".deleting"

        /** The id of raven [ravenId]'s one conversation. */
        public fun conversationId(ravenId: String): String = PREFIX + ravenId

        /**
         * The raven whose conversation [conversationId] is, or `null` for a chat from before
         * ravens.
         */
        public fun ravenIdOf(conversationId: String): String? =
            conversationId.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)

        /** Avatars offered when making or editing a raven. */
        public val AVATARS: List<String> =
            listOf("🐦‍⬛", "🦉", "🦊", "🐙", "🌿", "🛒", "📚", "🧭", "🎨", "🍳", "💪", "✈️")

        /** Colors offered when making or editing a raven (ARGB). */
        public val COLORS: List<Int> =
            listOf(
                0xFF4F46E5.toInt(), // indigo
                0xFF0EA5E9.toInt(), // sky
                0xFF10B981.toInt(), // emerald
                0xFFF59E0B.toInt(), // amber
                0xFFEF4444.toInt(), // red
                0xFFEC4899.toInt(), // pink
                0xFF8B5CF6.toInt(), // violet
                0xFF64748B.toInt(), // slate
            )

        /** The primary raven's soul until the person writes one. */
        public const val DEFAULT_PRIMARY_SOUL: String =
            "Warm, direct and brief. Say what you think; ask when something matters and is unclear."

        /** The primary raven's job until the person writes one. */
        public const val DEFAULT_PRIMARY_RULES: String =
            "Be the person's front door: help with anything they ask. When a request is clearly " +
                "another raven's job, suggest that raven."
    }
}
