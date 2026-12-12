package crow.raven

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import crow.raven.backend.ChatBackends
import crow.raven.backend.FakeBackend
import crow.raven.backend.FakeImageBackend
import crow.raven.conversation.ConversationState
import crow.raven.conversation.LiveMessage
import crow.raven.conversation.TurnRunner
import crow.raven.data.ChatKeys
import crow.raven.data.ChatSettings
import crow.raven.data.ConversationRepository
import crow.raven.data.InMemoryApiKeyStore
import crow.raven.data.MessageRole
import crow.store.InMemoryStoreBackend
import crow.store.ReactiveStore
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.json.JSONObject

/** Compares both receipt paths on the same synthetic conversation, outside a frame or network run. */
public class ReceiptBenchmark : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val scope = MainScope()
        try {
            runOnMainSync {
                ReactiveStore(InMemoryStoreBackend()).use { store ->
                    val fake = FakeBackend(synchronous = true)
                    val images = FakeImageBackend(synchronous = true)
                    TurnRunner(
                        ChatSettings(store),
                        ChatKeys(InMemoryApiKeyStore(), InMemoryApiKeyStore()),
                        ChatBackends(fake, fake, images, images),
                        null,
                        scope,
                    ).use { runner ->
                        val state = ConversationState(ConversationRepository(store), runner)
                        for (size in listOf(100, 1_000, 10_000)) measure(state, size)
                    }
                }
            }
        } finally {
            scope.cancel()
        }
        finish(Activity.RESULT_OK, Bundle())
    }

    private fun measure(state: ConversationState, size: Int) {
        val rows = List(size) { i ->
            val role = if (i % 2 == 0) MessageRole.User else MessageRole.Assistant
            LiveMessage("message-$i", "chat", role, i.toLong())
        }
        state.messages.value = rows
        // Rotate through the last eight user rows. Both calls take inputs the UI already has.
        val indices = IntArray(8) { size - 2 - 2 * it }
        val ids = Array(8) { rows[indices[it]].id }
        fun batch(indexed: Boolean, repetitions: Int): Long {
            var seen = 0
            val start = System.nanoTime()
            repeat(repetitions) { i ->
                val slot = i and 7
                val result =
                    if (indexed) state.isUserMessageSeenAt(indices[slot])
                    else state.isUserMessageSeen(ids[slot])
                if (result) seen++
            }
            val elapsed = System.nanoTime() - start
            check(seen == repetitions)
            return elapsed
        }

        // Give both paths the same number of calls, including warm-up, on this ART process.
        val repetitions = maxOf(64, 100_000 / size)
        for (run in -3..10) {
            val scanFirst = run % 2 == 0
            val first = batch(!scanFirst, repetitions)
            val second = batch(scanFirst, repetitions)
            if (run <= 0) continue
            val data =
                JSONObject()
                    .put("device", android.os.Build.MODEL)
                    .put("build", "debug")
                    .put("messages", size)
                    .put("run", run)
                    .put("repetitions", repetitions)
                    .put("scanNs", if (scanFirst) first else second)
                    .put("lookupNs", if (scanFirst) second else first)
            sendStatus(0, Bundle().apply { putString("sample", data.toString()) })
        }
    }
}
