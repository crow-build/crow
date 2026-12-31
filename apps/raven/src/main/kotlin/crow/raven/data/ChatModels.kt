package crow.raven.data

import java.net.URI

/** Role of a message participant in a conversation. */
public enum class MessageRole {
    User,
    Assistant,
}

/** Lifecycle status of a single chat message. */
public enum class MessageStatus {
    Streaming,
    Complete,
    Stopped,
    Refused,
    Error,
}

/** Classified failure category for inline error presentation and recovery actions. */
public enum class ChatErrorKind {
    Auth,
    RateLimit,
    Network,
    Server,
    InvalidRequest,
    /** The OpenRouter account or key has run out of credits (HTTP 402). */
    Credits,
    Refusal,
    MissingKey,
}

/**
 * Models offered in Settings, as OpenRouter model ids. GPT-6 Luna is the default; the others are
 * there to compare against.
 */
public enum class ChatModelOption(
    public val id: String,
    public val label: String,
    public val description: String,
) {
    GptLuna(
        id = "openai/gpt-6-luna",
        label = "GPT-6 Luna",
        description = "Default",
    ),
    GptLunaPro(
        id = "openai/gpt-6-luna-pro",
        label = "GPT-6 Luna Pro",
        description = "OpenAI's larger Luna",
    ),
    ClaudeOpus55(
        id = "anthropic/claude-opus-5.5",
        label = "Claude Opus 5.5",
        description = "Anthropic",
    );

    public companion object {
        public val Default: ChatModelOption = GptLuna

        public fun fromId(id: String): ChatModelOption =
            entries.firstOrNull { it.id == id } ?: Default
    }
}

/**
 * Image models on fal.ai, picked in Settings, as fal endpoint ids. Each takes a `prompt`; the GPT
 * Image models also get their own size and quality settings (see `FalImageBackend`).
 */
public enum class ImageModelOption(
    public val id: String,
    public val label: String,
    public val description: String,
) {
    GptImage(
        id = "openai/gpt-image-2.6/flare/text-to-image",
        label = "GPT Image 2.6",
        description = "OpenAI · Default",
    ),
    GptImageSunburst(
        id = "openai/gpt-image-2.6/sunburst/text-to-image",
        label = "GPT Image 2.6 Sunburst",
        description = "OpenAI · Precision",
    ),
    NanoBananaPro(
        id = "fal-ai/nano-banana-pro",
        label = "Nano Banana Pro",
        description = "Google · Design and text",
    ),
    Flux3(
        id = "blackforestlabs/flux-3/text-to-image",
        label = "FLUX 3",
        description = "Black Forest Labs",
    ),
    Seedream(
        id = "bytedance/seedream/v5.5/text-to-image",
        label = "Seedream 5.5",
        description = "ByteDance",
    ),
    MaiImage(
        id = "microsoft/mai-image-2.7/text-to-image",
        label = "MAI Image 2.7",
        description = "Microsoft",
    ),
    FluxSchnell(
        id = "fal-ai/flux/schnell",
        label = "FLUX.1 schnell",
        description = "Black Forest Labs · Fast drafts",
    );

    public companion object {
        public val Default: ImageModelOption = GptImage
    }
}

/** Reasoning effort sent as OpenRouter's `reasoning.effort` on every request. */
public enum class ChatEffort(
    public val apiValue: String,
    public val label: String,
) {
    Low("low", "Low"),
    Medium("medium", "Medium"),
    High("high", "High");

    public companion object {
        public val Default: ChatEffort = High
    }
}

/**
 * Accent color picked in Settings; drives buttons, links and the send glass. [Raven] takes the open
 * raven's own color, so each conversation looks like its raven. The others are Lens's accents, and
 * [Wallpaper] follows the wallpaper's hue through Lens (its [color] is the fallback when the device
 * reports no wallpaper colors).
 */
public enum class ChatAccent(public val color: Int, public val label: String) {
    Raven(0xFF4F46E5.toInt(), "Each raven's own"),
    Wallpaper(0xFF2563EB.toInt(), "Wallpaper"),
    Blue(0xFF2563EB.toInt(), "Blue"),
    Indigo(0xFF4F46E5.toInt(), "Indigo"),
    Purple(0xFF7C3AED.toInt(), "Purple"),
    Pink(0xFFE11D48.toInt(), "Pink"),
    Teal(0xFF0D9488.toInt(), "Teal"),
    Mint(0xFF10B981.toInt(), "Mint"),
    Zinc(0xFF18181B.toInt(), "Zinc"),
}

/** Theme appearance preference stored in Settings. */
public enum class ThemeMode(public val label: String) {
    /** Follows the phone. */
    System("System"),
    Light("Light"),
    Dark("Dark"),
}

/**
 * How much glass the chrome uses, picked in Settings. Stored as Chat's own setting, not a design
 * system type, so data and state never import one; `chrome/` maps it to Lens.
 */
public enum class GlassLook(public val label: String) {
    // Same names as Lens's appearances: the stored setting keeps loading after the rename.
    Liquid("Liquid"),
    Frosted("Frosted"),
    Clear("Clear"),
}

/**
 * What turns the person's voice into composer text (Settings → Dictation). [OnDevice] is the
 * default: free, no key, and the audio never leaves the phone. [Whisper] covers languages the phone
 * can't do offline, with the person's own fal key.
 */
public enum class DictationEngine(public val label: String, public val description: String) {
    OnDevice("On this phone", "Free, no key. Your voice never leaves the phone."),
    Whisper(
        "Whisper on fal",
        "Records, then transcribes with your fal key, billed to your fal account. " +
            "Works for languages this phone can't do offline.",
    ),
}

/** Selects between OpenRouter and the offline FakeBackend (debug/demo). */
public enum class BackendMode(public val label: String) {
    OpenRouter("OpenRouter"),
    Fake("FakeBackend (offline)"),
}

/** Persisted snapshot of one conversation in the list (ordered newest first). */
public data class Conversation(
    public val id: String,
    public val title: String,
    public val createdAtMs: Long,
    public val updatedAtMs: Long,
    public val lastPreview: String = "",
)

/** Persisted snapshot of one message belonging to a [Conversation]. */
public data class ChatMessage(
    public val id: String,
    public val conversationId: String,
    public val role: MessageRole,
    public val text: String,
    public val thinking: String = "",
    public val status: MessageStatus = MessageStatus.Complete,
    public val errorMessage: String? = null,
    public val errorKind: ChatErrorKind? = null,
    public val createdAtMs: Long = 0L,
    /**
     * When the model answered with an image (its `generate_image` tool): the prompt it wrote. The
     * image itself is the [MediaItem] made for this message.
     */
    public val imagePrompt: String? = null,
    /** What a raven did while replying (read a note, saved one), in order. */
    public val steps: List<ReplyStep> = emptyList(),
    /**
     * Durable agent run identifier (`"run_1"`, etc.) linking a raven reply bubble to its
     * `crow-agent` run across kill and recovery (`RAVEN-R6.md` §2).
     */
    public val runId: String? = null,
    /**
     * The person started fresh right after this message: the raven no longer sees it or anything
     * before it (`RAVEN-R5C.md` §3.2). The conversation draws a divider below it.
     */
    public val freshAfter: Boolean = false,
    /**
     * Label of the timer that woke this reply (`InboxEvent.TimerFired`), or `null` for normal
     * replies. Shown as a `"Timer · <label>"` pill above the reply text (`RAVEN-R6.md` §4).
     */
    public val timerLabel: String? = null,
    /**
     * Display name of the raven whose `send_to_raven` message woke this reply (`RAVEN-R8.md` §7),
     * or `null` for normal replies. Shown as a `"From <senderLabel>"` tag above the reply text.
     */
    public val senderLabel: String? = null,
    /**
     * Pictures the person sent with this message, as paths in the raven's workspace
     * (`"shared/photo.jpg"`), so they still resolve after a move to a new phone.
     */
    public val photos: List<String> = emptyList(),
    /**
     * The raven wrote this reply after reading outside content (`RAVEN-R7.md` §4), so a card in it
     * is marked with where it came from and confirms what it sends (`RAVEN-R10.md` §5).
     */
    public val tainted: Boolean = false,
    /** Where that outside content came from ([crow.agent.TaintSources] labels), oldest first. */
    public val taintSources: List<String> = emptyList(),
)

/** One thing a raven did while replying, shown above its answer. */
public data class ReplyStep(
    /** What it does, for the person: "Save memory/tea.md" (the icon shows how it went). */
    public val title: String,
    public val state: StepState = StepState.Done,
    /** The tool call this step shows, while the reply runs; not stored. */
    public val callId: String = "",
    /** What came of it, in a few words: "5 sources · $0.01". */
    public val detail: String = "",
    /** The web pages it read. */
    public val sources: List<ReplySource> = emptyList(),
)

/** A web page a [ReplyStep] read. The page's owner wrote [title], so it promises nothing. */
public data class ReplySource(public val title: String, public val url: String) {
    /** Where [url] leads: "example.com". */
    public val host: String
        get() = runCatching { URI(url).host }.getOrNull()?.removePrefix("www.") ?: url
}

/** Where a [ReplyStep] is. */
public enum class StepState {
    Running,
    Done,
    Failed,
}
