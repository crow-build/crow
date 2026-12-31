package crow.agent

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How [AgentRunner] tells a model when each message was sent (see its `timeZone`). */
public object MessageTime {
    /** The system-prompt section that explains the stamps. */
    public const val PROMPT: String =
        """# Time
Each message from the person, and each event, starts with when it was sent in their time zone, like [Thu 2026-12-31 09:41 +01:00]. The newest one is the time now. Use them for anything about dates and times; never write such a stamp yourself."""

    private val format = DateTimeFormatter.ofPattern("EEE yyyy-MM-dd HH:mm xxx", Locale.ENGLISH)

    /** The stamp for a message sent at [millis], as the person's clock in [zone] showed it. */
    public fun stamp(millis: Long, zone: ZoneId): String =
        "[${format.format(Instant.ofEpochMilli(millis).atZone(zone))}]"

    /** [text] without the stamp in front of it, for a fake provider or a test that matches words. */
    public fun unstamped(text: String): String = text.replaceFirst(stampPattern, "")

    private val stampPattern = Regex("""^\[[A-Z][a-z]{2} \d{4}-\d{2}-\d{2} \d{2}:\d{2} [+-]\d{2}:\d{2}] """)

    /** [message] with its stamp in front, or unchanged when it isn't one that carries a time. */
    internal fun stamped(message: ModelMessage, zone: ZoneId): ModelMessage {
        val sentAt = message.sentAtMillis
        if (message.role != ModelRole.User || sentAt == null) return message
        return message.copy(content = "${stamp(sentAt, zone)} ${message.content}")
    }
}
