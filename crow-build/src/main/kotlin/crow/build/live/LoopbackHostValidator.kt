package crow.build.live

/**
 * Validates that a `CrowDevAgent` target host is a local loopback address (`127.0.0.1`, `::1`, or
 * `localhost`).
 *
 * The Android dev agent is only ever reached through `adb forward` on loopback, so non-loopback
 * hosts are rejected immediately without DNS lookups or outbound TCP connections.
 */
internal object LoopbackHostValidator {
    fun normalizeAndRequireLoopback(rawHost: String): String {
        val trimmed = rawHost.trim()
        val normalized = if (trimmed == "[::1]") "::1" else trimmed
        val allowed =
            normalized == "127.0.0.1" ||
                normalized == "::1" ||
                normalized.equals("localhost", ignoreCase = true)
        if (!allowed) {
            throw IllegalArgumentException(
                "Invalid CrowDevAgent host '$rawHost': only loopback hosts (127.0.0.1, ::1, localhost) are allowed"
            )
        }
        return if (normalized.equals("localhost", ignoreCase = true)) "localhost" else normalized
    }
}
