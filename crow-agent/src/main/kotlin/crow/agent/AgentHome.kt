package crow.agent

import java.io.File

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
 * One agent's files under [root]: `IDENTITY.md` (`key: value` lines), `SOUL.md`, `RULES.md`, and its
 * [workspace], where its [memory] lives (`memory/INDEX.md` is the short index every run loads).
 * Writes are atomic (a temporary file renamed over the old one), so a crash never leaves half a
 * file.
 */
public class AgentHome(public val root: File) {
    /** The folder the agent's workspace tools are confined to. */
    public val workspace: File = File(root, "workspace")

    /** The agent's memory notes, inside [workspace] so its tools can read and write them. */
    public val memory: File = File(workspace, "memory")

    /** The memory index loaded into every run's prompt. */
    public val memoryIndex: File = File(memory, "INDEX.md")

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

    /** Writes [profile] (its id must be this folder's) and creates the workspace and memory index. */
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
        writeAtomically(identityFile, identity)
        writeAtomically(soulFile, profile.soul.trim() + "\n")
        writeAtomically(rulesFile, profile.rules.trim() + "\n")
        if (!memoryIndex.exists()) writeAtomically(memoryIndex, "")
    }

    /** The memory index, cut to [maxChars] so a growing index never crowds out the conversation. */
    public fun readMemoryIndex(maxChars: Int = MEMORY_INDEX_LIMIT): String =
        memoryIndex.readTextOrEmpty().trim().cap(maxChars)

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

    private val agentsDir = File(root, "agents")

    /** The agents, primary first, then by name. */
    public fun list(): List<AgentProfile> =
        (agentsDir.listFiles()?.toList() ?: emptyList())
            .filter { it.isDirectory }
            .map(::AgentHome)
            .filter { it.exists() }
            .map { it.readProfile() }
            .sortedWith(compareBy<AgentProfile>({ !it.primary }, { it.identity.name.lowercase() }))

    /** The home of agent [id] (which may not exist yet). */
    public fun home(id: String): AgentHome {
        require(isValidId(id)) { "Not an agent id: '$id'" }
        return AgentHome(File(agentsDir, id))
    }

    /** The primary agent, if onboarding has made one. */
    public fun primary(): AgentProfile? = list().firstOrNull { it.primary }

    /**
     * Creates an agent from [profile] under a new id made from its name (`shopping`, `shopping-2`)
     * and returns it with that id. A second primary is refused: there is one front door.
     */
    public fun create(profile: AgentProfile): AgentProfile {
        if (profile.primary) check(primary() == null) { "There already is a primary agent" }
        val base = slug(profile.identity.name)
        var id = base
        var n = 2
        while (home(id).exists()) id = "$base-${n++}"
        val created = profile.copy(id = id)
        home(id).writeProfile(created)
        return created
    }

    /** Saves an edited [profile] over the existing one with its id. */
    public fun update(profile: AgentProfile) {
        val home = home(profile.id)
        check(home.exists()) { "No agent '${profile.id}'" }
        val current = home.readProfile()
        // The front door is chosen at onboarding: an edit can't add or remove it.
        home.writeProfile(profile.copy(primary = current.primary))
    }

    /** Deletes agent [id] with its memory and workspace. The primary can't be deleted. */
    public fun delete(id: String) {
        val home = home(id)
        if (!home.exists()) return
        check(!home.readProfile().primary) { "The primary agent can't be deleted" }
        home.root.deleteRecursively()
    }

    /** `USER.md`, cut to [maxChars]. */
    public fun readUser(maxChars: Int = USER_LIMIT): String = userFile.readTextOrEmpty().trim().cap(maxChars)

    public companion object {
        /** How much of `USER.md` a run's prompt carries. */
        public const val USER_LIMIT: Int = 4_000

        /** Lowercase letters, digits and dashes, starting with a letter or digit, at most 40 long. */
        public fun isValidId(id: String): Boolean = ID.matches(id)

        /** An id made from [name]: `"Shopping Raven"` → `shopping-raven`; `agent` when nothing's left. */
        public fun slug(name: String): String =
            name.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .take(36)
                .trim('-')
                .ifEmpty { "agent" }

        private val ID = Regex("[a-z0-9][a-z0-9-]{0,39}")
    }
}

private fun parseFields(text: String): Map<String, String> =
    text.lineSequence()
        .mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null
            else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }
        .toMap()

private fun String.oneLine(): String = replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()

private fun String.cap(maxChars: Int): String =
    if (length <= maxChars) this else take(maxChars).trimEnd() + "\n…(cut; read the file for the rest)"

internal fun File.readTextOrEmpty(): String = if (isFile) readText() else ""

/** Writes [text] to a sibling temporary file and renames it over [file]. */
internal fun writeAtomically(file: File, text: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, ".${file.name}.tmp")
    tmp.writeText(text)
    if (!tmp.renameTo(file)) {
        // Some file systems won't rename over an existing file.
        file.delete()
        check(tmp.renameTo(file)) { "Couldn't write $file" }
    }
}
