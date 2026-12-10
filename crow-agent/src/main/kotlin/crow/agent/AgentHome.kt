package crow.agent

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Who an agent is (`RAVEN.md` §3): its [name], an [avatar] (one emoji or letter) and a [color]
 * (ARGB), shown wherever the agent appears.
 */
public data class AgentIdentity(
    val name: String,
    val avatar: String,
    val color: Int,
)

/**
 * An agent as the person sees and edits it: [identity]; [soul], its tone and values; [rules], its
 * job and limits; the [model] it runs on (null: the app's default); and whether it's the [primary]
 * agent, the front door that keeps `USER.md`.
 *
 * Stored as open markdown files in an [AgentHome], so a person (or another tool) can read and edit
 * them as text.
 */
public data class AgentProfile(
    val id: String,
    val identity: AgentIdentity,
    val soul: String = "",
    val rules: String = "",
    val model: String? = null,
    val primary: Boolean = false,
)

/**
 * One agent's files under [root]: `IDENTITY.md` (`key: value` lines), `SOUL.md`, `RULES.md`, and
 * its [workspace], where its [memory] lives (`memory/INDEX.md` is the short index every run loads).
 * Writes are atomic (a synced temporary file moved over the old one), so a crash never leaves half
 * a file; `IDENTITY.md` is written last, so a profile that [exists] is complete.
 */
public class AgentHome(public val root: File) {
    /** The folder the agent's workspace tools are confined to. */
    public val workspace: File = File(root, "workspace")

    /** The agent's memory notes, inside [workspace] so its tools can read and write them. */
    public val memory: File = File(workspace, "memory")

    /** The memory index loaded into every run's prompt. */
    public val memoryIndex: File = File(memory, "INDEX.md")

    /** Which workspace files hold only clean text; kept outside the workspace ([FileTrust]). */
    public val trust: FileTrust = FileTrust(workspace, File(root, "provenance"))

    /** Durable timer store file (`timers.json`) for this agent (`RAVEN-R6.md` §4). */
    public val timersFile: File = File(root, "timers.json")

    private val identityFile = File(root, "IDENTITY.md")
    private val soulFile = File(root, "SOUL.md")
    private val rulesFile = File(root, "RULES.md")

    /** The agent's id: its folder's name. */
    public val id: String
        get() = root.name

    /** `true` once a profile has been written here. */
    public fun exists(): Boolean = identityFile.isFile

    /**
     * Reads the profile. Missing files read as empty; an `IDENTITY.md` edited by hand keeps working
     * (unknown keys are ignored, a bad color falls back to [DEFAULT_COLOR]).
     */
    public fun readProfile(): AgentProfile {
        val fields = parseFields(identityFile.readTextOrEmpty())
        return AgentProfile(
            id = id,
            identity =
                AgentIdentity(
                    name = fields["name"]?.takeIf { it.isNotBlank() } ?: id,
                    avatar = fields["avatar"]?.takeIf { it.isNotBlank() } ?: DEFAULT_AVATAR,
                    color = fields["color"]?.let(::parseColor) ?: DEFAULT_COLOR,
                ),
            soul = soulFile.readTextOrEmpty().trim(),
            rules = rulesFile.readTextOrEmpty().trim(),
            model = fields["model"]?.takeIf { it.isNotBlank() },
            primary = fields["primary"]?.trim()?.equals("true", ignoreCase = true) == true,
        )
    }

    /**
     * Writes [profile] (its id must be this folder's) and creates the workspace and memory index.
     */
    public fun writeProfile(profile: AgentProfile) {
        require(profile.id == id) { "Profile ${profile.id} doesn't belong in $root" }
        root.mkdirs()
        memory.mkdirs()
        val identity = buildString {
            appendLine("name: ${profile.identity.name.oneLine()}")
            appendLine("avatar: ${profile.identity.avatar.oneLine()}")
            appendLine("color: ${formatColor(profile.identity.color)}")
            profile.model?.let { appendLine("model: ${it.oneLine()}") }
            if (profile.primary) appendLine("primary: true")
        }
        writeAtomically(soulFile, profile.soul.trim() + "\n")
        writeAtomically(rulesFile, profile.rules.trim() + "\n")
        if (!memoryIndex.exists()) {
            writeAtomically(memoryIndex, "")
            trust.trust(memoryIndex, ByteArray(0))
        }
        writeAtomically(identityFile, identity)
    }

    /** The memory index, cut to [maxChars] so a growing index never crowds out the conversation. */
    public fun readMemoryIndex(maxChars: Int = MEMORY_INDEX_LIMIT): String = memoryIndexText(maxChars).text

    /** [readMemoryIndex] with whether it can be trusted, from one read ([FileTrust.read]). */
    public fun memoryIndexText(maxChars: Int = MEMORY_INDEX_LIMIT): TrustedText {
        val index = trust.read(memoryIndex)
        // The app names the index, so its name is always clean; one made before records existed
        // (R5b) gets a record here. Its content is still checked against the recorded sum.
        if (memoryIndex.isFile && !trust.nameTrusted(memoryIndex)) {
            trust.trust(memoryIndex, ByteArray(0))
        }
        return index.copy(text = index.text.trim().cap(maxChars))
    }

    public companion object {
        /** The avatar of an agent whose identity names none. */
        public const val DEFAULT_AVATAR: String = "🐦‍⬛"

        /** The color of an agent whose identity names none (indigo). */
        public const val DEFAULT_COLOR: Int = 0xFF4F46E5.toInt()

        /** How much of the memory index a run's prompt carries. */
        public const val MEMORY_INDEX_LIMIT: Int = 4_000

        /** `#RRGGBB` (opaque) or `#AARRGGBB`. */
        public fun formatColor(argb: Int): String =
            if (argb ushr 24 == 0xFF) "#%06X".format(argb and 0xFFFFFF) else "#%08X".format(argb)

        /** Parses `#RRGGBB` or `#AARRGGBB`; null for anything else. */
        public fun parseColor(text: String): Int? {
            val hex = text.trim().removePrefix("#")
            if (hex.length != 6 && hex.length != 8) return null
            val value = hex.toLongOrNull(16) ?: return null
            return if (hex.length == 6) (0xFF000000L or value).toInt() else value.toInt()
        }
    }
}

/**
 * Every agent's home under [root] (one folder per agent) and the person's shared [userFile]
 * (`USER.md`): what the agents know about the person, kept by the primary agent and read by all.
 */
public class AgentDirectory(public val root: File) {
    /** `USER.md`: facts and preferences about the person, shared by every agent. */
    public val userFile: File = File(root, "USER.md")

    /** Whether `USER.md` holds only text the person saved or a clean run wrote ([FileTrust]). */
    public val userTrust: FileTrust = FileTrust(root, File(root, "provenance"))

    internal val agentsDir: File = File(root, "agents")

    /** Where a deleted agent's home goes to be deleted, outside [agentsDir]. */
    private val trashDir = File(root, "trash")

    /** Per-root monitor shared across all [AgentDirectory] instances and [WorkspaceTools] `USER.md` ops. */
    private val lock: Any = lockFor(root)

    /** The agents, primary first, then by name. */
    public fun list(): List<AgentProfile> =
        synchronized(lock) {
            (agentsDir.listFiles()?.toList() ?: emptyList())
                .filter { it.isDirectory }
                .map(::AgentHome)
                // Read, then checked: one moved out by a deletion meanwhile is left out, not listed
                // with empty files.
                .mapNotNull { home -> home.takeIf { it.exists() }?.readProfile()?.takeIf { home.exists() } }
                .sortedWith(compareBy<AgentProfile>({ !it.primary }, { it.identity.name.lowercase() }))
        }

    /** The home of agent [id] (which may not exist yet). */
    public fun home(id: String): AgentHome {
        require(isValidId(id)) { "Not an agent id: '$id'" }
        return AgentHome(File(agentsDir, id))
    }

    /** The primary agent, if onboarding has made one. */
    public fun primary(): AgentProfile? = synchronized(lock) { list().firstOrNull { it.primary } }

    /**
     * Creates an agent from [profile] under a new id made from its name (`shopping`, `shopping-2`)
     * and returns it with that id. A second primary is refused: there is one front door.
     */
    public fun create(profile: AgentProfile): AgentProfile =
        synchronized(lock) {
            if (profile.primary) check(primary() == null) { "There already is a primary agent" }
            val base = slug(profile.identity.name)
            var id = base
            var n = 2
            while (home(id).exists()) {
                check(n < 1000) { "Too many agents named '${profile.identity.name}'" }
                id = "$base-${n++}"
            }
            val created = profile.copy(id = id)
            home(id).writeProfile(created)
            created
        }

    /** Saves an edited [profile] over the existing one with its id. */
    public fun update(profile: AgentProfile) {
        synchronized(lock) {
            val home = home(profile.id)
            check(home.exists()) { "No agent '${profile.id}'" }
            val current = home.readProfile()
            // The front door is chosen at onboarding: an edit can't add or remove it.
            home.writeProfile(profile.copy(primary = current.primary))
        }
    }

    /**
     * Deletes agent [id] with its memory and workspace. The primary can't be deleted. Its home
     * leaves [list] in one step (moved out, then deleted), so no reader or crash ever finds it half
     * deleted, and [create] never hands out its id while any of it is left. What a crash left to
     * delete goes with the next deletion.
     */
    public fun delete(id: String) {
        synchronized(lock) {
            val home = home(id)
            if (!home.exists()) return
            check(!home.readProfile().primary) { "The primary agent can't be deleted" }
            trashDir.mkdirs()
            val moved = File(trashDir, "$id-${java.util.UUID.randomUUID()}")
            // Moved by another delete meanwhile: already done.
            if (!home.root.renameTo(moved)) check(!home.exists()) { "Couldn't delete agent '$id'" }
            trashDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /**
     * Replaces `USER.md` with [text] and updates [userTrust] atomically under this directory's
     * per-root lock (`RAVEN-R6.md` §7).
     *
     * Pass [trusted] = `true` (default) when the person wrote or reviewed every word, or `false`
     * when a tainted run wrote it so later runs keep treating `USER.md` as untrusted until saved
     * by the person.
     */
    public fun writeUser(text: String, trusted: Boolean = true) {
        synchronized(lock) {
            val bytes =
                text.trim().let { if (it.isEmpty()) "" else it + "\n" }.toByteArray(Charsets.UTF_8)
            writeAtomically(userFile, bytes)
            if (trusted) userTrust.trust(userFile, bytes) else userTrust.distrust(userFile)
        }
    }

    /** `USER.md`, cut to [maxChars]. */
    public fun readUser(maxChars: Int = USER_LIMIT): String = userText(maxChars).text

    /** [readUser] with whether it can be trusted, from one read ([FileTrust.read]). */
    public fun userText(maxChars: Int = USER_LIMIT): TrustedText =
        synchronized(lock) {
            userTrust.read(userFile).let { it.copy(text = it.text.trim().cap(maxChars)) }
        }

    /**
     * The system prompt for agent [id] ([AgentPrompt.compose]) with its provenance: untrusted when
     * `USER.md` or the agent's memory index is. The profile files are written only by the app from
     * the person's input, so they're trusted. Each agent hears about the others. [extraSections]
     * are the host's own trusted sections ([AgentPrompt.compose]).
     */
    public fun prompt(
        id: String,
        workspaceTools: Boolean = true,
        extraSections: List<String> = emptyList(),
    ): TrustedText =
        synchronized(lock) {
            val home = home(id)
            val profile = home.readProfile()
            val user = userText()
            val index = home.memoryIndexText()
            val text =
                AgentPrompt.compose(
                    profile = profile,
                    user = user.text,
                    memoryIndex = index.text,
                    others = list().filter { it.id != id },
                    workspaceTools = workspaceTools,
                    extraSections = extraSections,
                )
            val untrusted = user.untrusted || index.untrusted
            val sources =
                if (untrusted) {
                    TaintSources.collect(user.taintSources + index.taintSources)
                } else {
                    emptyList()
                }
            TrustedText(text, if (untrusted) Provenance.Untrusted else Provenance.Trusted, sources)
        }

    public companion object {
        /** How much of `USER.md` a run's prompt carries. */
        public const val USER_LIMIT: Int = 4_000

        /**
         * Lowercase letters, digits and dashes, starting with a letter or digit, at most 40 long.
         */
        public fun isValidId(id: String): Boolean = ID.matches(id)

        /**
         * An id made from [name]: `"Shopping Raven"` → `shopping-raven`; `agent` when nothing's
         * left.
         */
        public fun slug(name: String): String =
            name
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                // Room for a `-999` suffix within the 40-character id.
                .take(36)
                .trim('-')
                .ifEmpty { "agent" }

        private val ID = Regex("[a-z0-9][a-z0-9-]{0,39}")
        private val LOCKS = ConcurrentHashMap<String, Any>()

        /**
         * Returns the process-wide monitor guarding [AgentDirectory] operations and `USER.md`
         * reads/writes/edits under [root].
         */
        internal fun lockFor(root: File): Any = LOCKS.computeIfAbsent(root.canonicalPath) { Any() }
    }
}

private fun parseFields(text: String): Map<String, String> =
    text
        .lineSequence()
        .mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null
            else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }
        .toMap()

private fun String.oneLine(): String = replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()

private fun String.cap(maxChars: Int): String =
    if (length <= maxChars) this
    else take(maxChars).trimEnd() + "\n…(cut here: the rest is too long)"

internal fun File.readTextOrEmpty(): String =
    try {
        if (isFile) readText() else ""
    } catch (_: java.io.FileNotFoundException) {
        // Deleted between the check and the read.
        ""
    }

/**
 * Writes [text] to a uniquely named sibling temporary file, syncs it to disk, and moves it over
 * [file] in one step: a crash or power loss leaves the old file or the new one, never an empty or
 * half one, and two writers never share a temporary file.
 */
internal fun writeAtomically(file: File, text: String) {
    writeAtomically(file, text.toByteArray(Charsets.UTF_8))
}

/** [writeAtomically] for raw [bytes]. */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val dir = checkNotNull(file.absoluteFile.parentFile) { "No folder for $file" }
    dir.mkdirs()
    val tmp = File.createTempFile(".${file.name}.", ".tmp", dir)
    try {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        tmp.delete()
    }
}
