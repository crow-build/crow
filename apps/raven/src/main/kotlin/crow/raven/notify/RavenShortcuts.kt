package crow.raven.notify

import crow.agent.AgentProfile
import crow.raven.conversation.ConversationState
import crow.raven.data.Conversation
import crow.raven.ravens.Ravens
import crow.runtime.ProcessHost
import crow.signals.Disposable
import crow.signals.effect
import crow.signals.runWithOwner
import crow.system.Shortcut
import crow.system.ShortcutCategories
import crow.system.ShortcutIcon
import crow.system.ShortcutPerson
import crow.system.ShortcutTarget
import crow.system.Shortcuts
import crow.system.shortcuts

/**
 * Process-scoped publisher keeping Android conversation shortcuts synchronized with Raven's active
 * ravens and conversation recency (`SHORTCUTS.md` §6).
 *
 * - Publishes each active raven as a long-lived conversation shortcut (`id = "raven:<agentId>"`,
 *   `target = raven://agent/<agentId>`, a non-bot [ShortcutPerson] (see [conversationShortcut]),
 *   `categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET)` for Direct Share, `locusId = "raven:<agentId>"`,
 *   and a color-matched [ShortcutIcon.Monogram]).
 * - Orders ravens by most recent conversation activity first, then the primary raven, then
 *   [Ravens.list] order. Respects Android's 4-item launcher menu budget together with Raven's two
 *   static shortcuts in `crow.jsonc` (at most [MAX_DYNAMIC_CONVERSATIONS] dynamic items).
 * - Uses [Shortcuts.pushDynamic] when a raven becomes the most recent conversation (avoiding
 *   background `setDynamic` rate limits on Android 11+) and to cache active ravens beyond the
 *   4-item launcher budget as long-lived conversation shortcuts so their `MessagingStyle`
 *   notifications still land in Android's Conversations shade.
 */
public class RavenShortcuts(
    private val process: ProcessHost,
    private val ravens: Ravens,
    private val conversation: ConversationState,
    private val maxDynamicCount: Int = MAX_DYNAMIC_CONVERSATIONS,
) : AutoCloseable {
    private val shortcuts: Shortcuts = process.shortcuts
    private val publishedByRavenId = HashMap<String, Shortcut>()
    private var lastDynamicPublished: List<Shortcut>? = null
    private var mostRecentActiveRavenId: String? = null
    private var syncDisposable: Disposable? = null
    @Volatile private var closed: Boolean = false

    init {
        require(maxDynamicCount >= 0) { "maxDynamicCount must be non-negative: $maxDynamicCount" }
        if (!process.owner.isDisposed) {
            syncDisposable =
                runWithOwner(process.owner) {
                    effect({
                        val profiles = ravens.list.value
                        val recency = buildRecencyMap(conversation.conversations.value)
                        profiles to recency
                    }) { (profiles, recency), _ ->
                        if (!closed) {
                            syncProfiles(profiles, recency)
                        }
                    }
                }
        } else {
            syncProfiles(ravens.list.peek(), buildRecencyMap(conversation.conversations.peek()))
        }
    }

    /**
     * Pushes [ravenId]'s long-lived conversation shortcut at rank `0` via [Shortcuts.pushDynamic].
     * Returns `false` if this publisher is closed or [ravenId] is not an active raven.
     */
    public fun pushConversation(ravenId: String): Boolean {
        if (closed) return false
        val profile = ravens.list.peek().firstOrNull { it.id == ravenId } ?: return false
        val shortcut = conversationShortcut(profile, rank = 0)
        publishedByRavenId[profile.id] = shortcut
        return shortcuts.pushDynamic(shortcut)
    }

    /** Reports launcher usage for [ravenId]'s conversation shortcut. */
    public fun reportUsed(ravenId: String) {
        if (closed || ravenId.isBlank()) return
        shortcuts.reportUsed(shortcutId(ravenId))
    }

    /** Releases reactive subscriptions on [Ravens.list] and [ConversationState.conversations]. */
    override fun close() {
        if (closed) return
        closed = true
        syncDisposable?.dispose()
        syncDisposable = null
        publishedByRavenId.clear()
        lastDynamicPublished = null
        mostRecentActiveRavenId = null
    }

    private fun syncProfiles(
        profiles: List<AgentProfile>,
        recencyByRavenId: Map<String, Long>,
    ) {
        val ordered = orderRavens(profiles, recencyByRavenId)
        val activeIds = profiles.mapTo(HashSet(profiles.size)) { it.id }
        publishedByRavenId.keys.retainAll(activeIds)
        if (mostRecentActiveRavenId !in activeIds) {
            mostRecentActiveRavenId = null
        }

        val budget = minOf(maxDynamicCount, shortcuts.maxDynamicCount).coerceAtLeast(0)
        val top = ordered.take(budget)
        val topShortcuts =
            top.mapIndexed { index, profile -> conversationShortcut(profile, rank = index) }
        val overflow = ordered.drop(budget)
        val overflowShortcuts =
            overflow.mapIndexed { offset, profile ->
                conversationShortcut(profile, rank = budget + offset)
            }

        var pushed = false
        val newestActive = top.firstOrNull()?.takeIf { recencyByRavenId[it.id] != null }
        if (newestActive != null && newestActive.id != mostRecentActiveRavenId) {
            val head = topShortcuts.first()
            shortcuts.pushDynamic(head)
            publishedByRavenId[newestActive.id] = head
            mostRecentActiveRavenId = newestActive.id
            pushed = true
        }

        for ((index, profile) in overflow.withIndex()) {
            val shortcut = overflowShortcuts[index]
            val prev = publishedByRavenId[profile.id]
            if (prev == null || !sameDescriptor(prev, shortcut)) {
                shortcuts.pushDynamic(shortcut)
                publishedByRavenId[profile.id] = shortcut
                pushed = true
            }
        }

        if (topShortcuts != lastDynamicPublished || pushed) {
            shortcuts.setDynamic(topShortcuts)
            lastDynamicPublished = topShortcuts
            for ((index, profile) in top.withIndex()) {
                publishedByRavenId[profile.id] = topShortcuts[index]
            }
        }
    }

    public companion object {
        /** Prefix shared by Raven's conversation shortcut ids (`"raven:<agentId>"`). */
        public const val SHORTCUT_ID_PREFIX: String = "raven:"

        /** Message shown on Home if the user taps a pinned shortcut for a deleted raven. */
        public const val DELETED_MESSAGE: String = "Raven deleted"

        /** Static shortcuts declared in `apps/raven/crow.jsonc` (`new_message`, `ravens`). */
        public const val STATIC_SHORTCUT_COUNT: Int = 2

        /** Launcher long-press menu item budget (static + dynamic). */
        public const val LAUNCHER_MENU_BUDGET: Int = 4

        /** Dynamic conversation slots kept visible alongside Raven's static shortcuts. */
        public const val MAX_DYNAMIC_CONVERSATIONS: Int =
            LAUNCHER_MENU_BUDGET - STATIC_SHORTCUT_COUNT

        /** Canonical conversation shortcut id for [ravenId]: `"raven:<ravenId>"`. */
        public fun shortcutId(ravenId: String): String = SHORTCUT_ID_PREFIX + ravenId

        /** Builds the long-lived conversation [Shortcut] descriptor for [profile]. */
        public fun conversationShortcut(profile: AgentProfile, rank: Int = 0): Shortcut {
            val id = shortcutId(profile.id)
            val name = profile.identity.name.trim().ifEmpty { "Raven" }
            val background = profile.identity.color.takeIf { it != 0 } ?: Ravens.COLORS.first()
            val icon = ShortcutIcon.Monogram(text = monogramText(name), backgroundColor = background)
            return Shortcut(
                id = id,
                shortLabel = name,
                longLabel = name,
                disabledMessage = DELETED_MESSAGE,
                target = ShortcutTarget.Uri(agentDeepLink(profile.id)),
                icon = icon,
                rank = rank,
                longLived = true,
                persons =
                    listOf(
                        ShortcutPerson(
                            name = name,
                            key = id,
                            icon = icon,
                            // Not a bot: Android keeps bot-only shortcuts out of the
                            // Conversations section (no Priority, no bubbles), which is meant
                            // for automated senders; a raven is a companion the user talks to.
                            isBot = false,
                        )
                    ),
                categories = setOf(ShortcutCategories.TEXT_SHARE_TARGET),
                locusId = id,
            )
        }

        /** Computes 1–2 uppercase initials from [name] suitable for [ShortcutIcon.Monogram]. */
        internal fun monogramText(name: String): String {
            val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return "R"
            return if (words.size >= 2) {
                firstCodePoint(words[0]) + firstCodePoint(words[1])
            } else {
                firstCodePoint(words[0])
            }
        }

        private fun firstCodePoint(word: String): String {
            val cp = word.codePointAt(0)
            return String(Character.toChars(cp))
        }

        internal fun buildRecencyMap(conversations: List<Conversation>): Map<String, Long> {
            if (conversations.isEmpty()) return emptyMap()
            val out = HashMap<String, Long>(conversations.size)
            for (conv in conversations) {
                val ravenId = Ravens.ravenIdOf(conv.id) ?: continue
                val existing = out[ravenId]
                if (existing == null || conv.updatedAtMs > existing) {
                    out[ravenId] = conv.updatedAtMs
                }
            }
            return out
        }

        internal fun orderRavens(
            profiles: List<AgentProfile>,
            recencyByRavenId: Map<String, Long>,
        ): List<AgentProfile> =
            profiles.sortedWith(
                compareByDescending<AgentProfile> { recencyByRavenId[it.id] ?: Long.MIN_VALUE }
                    .thenBy { if (it.primary) 0 else 1 }
            )

        private fun sameDescriptor(a: Shortcut, b: Shortcut): Boolean =
            a.id == b.id &&
                a.shortLabel == b.shortLabel &&
                a.longLabel == b.longLabel &&
                a.disabledMessage == b.disabledMessage &&
                a.target == b.target &&
                a.icon == b.icon &&
                a.longLived == b.longLived &&
                a.persons == b.persons &&
                a.categories == b.categories &&
                a.locusId == b.locusId
    }
}
