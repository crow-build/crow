package crow.build.resolve

import java.time.Duration

/**
 * Says so when a server limits requests and a download has to wait: without a word, those waits (up
 * to a minute each) look like a hang.
 *
 * Downloads run in parallel and wait together, so only the first that had to wait is named, until
 * it's done.
 */
internal class ThrottleNotices(private val onProgress: (ResolveProgress) -> Unit) {
    private val waiting = LinkedHashSet<Download>()

    /** The download of [file] from [server], from its first attempt until it's [finished]. */
    inner class Download(private val server: String, private val file: String) {
        /**
         * Sleeps for [delay]. The notice is repeated every second, because other downloads' progress
         * replaces it, and `crow` drops what arrives in a step's first seconds when its output isn't
         * a terminal. The text stays the same, so there it's printed once.
         */
        fun sleep(delay: Duration) {
            synchronized(waiting) { waiting += this }
            val label = "$server is limiting requests, waiting ${delay.toSeconds()} s to retry"
            val end = System.nanoTime() + delay.toNanos()
            while (true) {
                val leftMs = (end - System.nanoTime()) / 1_000_000L
                if (leftMs <= 0L) return
                if (synchronized(waiting) { waiting.first() === this }) {
                    onProgress(ResolveProgress(message = "$label: $file", label = label, item = file))
                }
                Thread.sleep(minOf(leftMs, REPEAT_MS))
            }
        }

        fun finished() {
            synchronized(waiting) { waiting -= this }
        }
    }

    companion object {
        private const val REPEAT_MS = 1_000L

        private val current = ThreadLocal<ThrottleNotices?>()

        /** Where this thread's downloads report their waits, or `null` when nobody listens. */
        fun current(): ThrottleNotices? = current.get()

        fun <T> with(notices: ThrottleNotices?, block: () -> T): T {
            val outer = current.get()
            current.set(notices)
            try {
                return block()
            } finally {
                current.set(outer)
            }
        }
    }
}
