@file:kotlin.jvm.JvmMultifileClass
@file:kotlin.jvm.JvmName("WindowKt")

package crow.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.Context
import crow.signals.contextOf
import crow.signals.onCleanup

/**
 * Typed contract for launching an external Android `Activity` and parsing its result without
 * requiring `androidx.activity` (APP-HOST.md §4.4).
 */
public interface ActivityContract<I, O> {
    /** Builds the launch [Intent] for [input]. */
    public fun createIntent(input: I): Intent

    /** Parses the Activity [resultCode] and optional result [intent] into [O]. */
    public fun parseResult(resultCode: Int, intent: Intent?): O
}

/** Built-in [ActivityContract] implementations backed purely by platform Android `Intent`s. */
public object ActivityContracts {
    /** Launches an arbitrary [Intent] and returns the raw `(resultCode, data)` pair. */
    public object StartIntent : ActivityContract<Intent, Pair<Int, Intent?>> {
        override fun createIntent(input: Intent): Intent = input

        override fun parseResult(resultCode: Int, intent: Intent?): Pair<Int, Intent?> =
            resultCode to intent
    }

    /**
     * Opens the system document picker (`ACTION_OPEN_DOCUMENT`) for the given MIME type (e.g.
     * `"image/png"`).
     */
    public object PickFile : ActivityContract<String, Uri?> {
        override fun createIntent(input: String): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = input
            }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == Activity.RESULT_OK) intent?.data else null
    }

    /**
     * Opens the system photo picker for up to [max] pictures (at least 1). The person sees their
     * whole gallery and the app gets only what they pick, so it needs no permission. The result is
     * empty when they pick nothing.
     *
     * Android 13 and later have the photo picker built in; before that the document picker opens,
     * showing pictures. It can't cap the choice, so the result is cut to [max]. Read the pictures
     * soon: access to them ends with the app's process.
     */
    public class PickImages(private val max: Int) : ActivityContract<Unit, List<Uri>> {
        init {
            require(max > 0) { "Pick at least one picture" }
        }

        override fun createIntent(input: Unit): Intent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                    type = "image/*"
                    // The picker refuses a limit of 1 (that's its default) or one above its own.
                    val most = minOf(max, MediaStore.getPickImagesMaxLimit())
                    if (most > 1) putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, most)
                }
            } else {
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, max > 1)
                }
            }

        override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
            if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()
            val clip = intent.clipData
            val several = clip?.let { c -> List(c.itemCount) { c.getItemAt(it).uri } }.orEmpty().filterNotNull()
            return several.ifEmpty { listOfNotNull(intent.data) }.distinct().take(max)
        }
    }

    /**
     * Opens the system save-as picker (`ACTION_CREATE_DOCUMENT`) for `(mimeType, suggestedTitle)`.
     */
    public object CreateDocument : ActivityContract<Pair<String, String>, Uri?> {
        override fun createIntent(input: Pair<String, String>): Intent =
            Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = input.first
                putExtra(Intent.EXTRA_TITLE, input.second)
            }

        override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
            if (resultCode == Activity.RESULT_OK) intent?.data else null
    }
}

/**
 * Process-death-safe Android `Activity` result registry owned by `CrowActivity` (APP-HOST.md §4.4).
 *
 * Persists pending `(requestCode -> key)` mappings in `savedInstanceState` so an external Activity
 * result arriving after process death is buffered and delivered as soon as [activityResult]
 * re-registers `key` during rehydration.
 */
internal class ActivityResultRegistry(private val launcher: (Intent, Int) -> Unit) {
    private var nextCode = BASE_REQUEST_CODE
    private val keyToCode = LinkedHashMap<String, Int>()
    private val codeToKey = LinkedHashMap<Int, String>()
    private val callbacks = LinkedHashMap<String, (Int, Intent?) -> Unit>()
    private val pendingResults = LinkedHashMap<String, Pair<Int, Intent?>>()

    fun register(key: String, onRawResult: (Int, Intent?) -> Unit): Pair<Int, () -> Unit> {
        val code =
            keyToCode.getOrPut(key) {
                val allocated = nextCode++
                codeToKey[allocated] = key
                allocated
            }
        callbacks[key] = onRawResult
        pendingResults.remove(key)?.let { (resCode, data) -> onRawResult(resCode, data) }
        return code to
            {
                if (callbacks[key] === onRawResult) callbacks.remove(key)
            }
    }

    fun launch(code: Int, intent: Intent) {
        launcher(intent, code)
    }

    fun dispatchResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val key = codeToKey[requestCode] ?: return false
        val cb = callbacks[key]
        if (cb != null) {
            cb(resultCode, data)
        } else {
            pendingResults[key] = resultCode to data
        }
        return true
    }

    fun saveState(outState: Bundle) {
        if (keyToCode.isEmpty()) return
        val keys = ArrayList<String>(keyToCode.size)
        val codes = IntArray(keyToCode.size)
        var i = 0
        for ((k, c) in keyToCode) {
            keys += k
            codes[i++] = c
        }
        outState.putStringArrayList(STATE_KEYS, keys)
        outState.putIntArray(STATE_CODES, codes)
        outState.putInt(STATE_NEXT, nextCode)
    }

    fun restoreState(saved: Bundle?) {
        if (saved == null) return
        val keys = saved.getStringArrayList(STATE_KEYS) ?: return
        val codes = saved.getIntArray(STATE_CODES) ?: return
        val n = minOf(keys.size, codes.size)
        for (i in 0 until n) {
            keyToCode[keys[i]] = codes[i]
            codeToKey[codes[i]] = keys[i]
        }
        nextCode = maxOf(nextCode, saved.getInt(STATE_NEXT, BASE_REQUEST_CODE))
    }

    private companion object {
        const val BASE_REQUEST_CODE = 0x4300 // 'C'00: avoids colliding with app request codes
        const val STATE_KEYS = "crow.activityResult.keys"
        const val STATE_CODES = "crow.activityResult.codes"
        const val STATE_NEXT = "crow.activityResult.next"
    }
}

internal val LocalActivityResultRegistry: Context<ActivityResultRegistry?> = contextOf(null)

/**
 * Registers a process-death-safe Activity result launcher under a stable structural [key]
 * (APP-HOST.md §4.4).
 *
 * Returns a `(I) -> Unit` launcher callback to invoke from event handlers. If the OS kills the app
 * process while the external Activity (camera, file picker, browser) is open, `CrowActivity`
 * replays the pending result into [onResult] as soon as [key] re-registers on restore.
 */
@Ui
public fun <I, O> activityResult(
    @Once key: String,
    @Once contract: ActivityContract<I, O>,
    @Once onResult: (O) -> Unit,
): (I) -> Unit {
    val registry =
        LocalActivityResultRegistry.current
            ?: return { _ ->
            } // Graceful no-op when embedded outside CrowActivity / in headless JVM tests.
    val (code, unregister) =
        registry.register(key) { resultCode, data ->
            onResult(contract.parseResult(resultCode, data))
        }
    onCleanup { unregister() }
    return { input ->
        registry.launch(code, contract.createIntent(input))
    }
}
