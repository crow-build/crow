package crow.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import crow.runtime.LocalProcessHost
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.Lane
import crow.signals.Read
import crow.signals.externalSignal
import crow.signals.flush
import crow.ui.node.androidContext

/** Semantic tactile haptic feedback types mapped to native Android [HapticFeedbackConstants]. */
public enum class HapticType {
    /** Subtle light tick (e.g. token streaming, stepper increment, switch toggle). */
    Light,
    /** Standard button press / tap confirmation. */
    Medium,
    /** Heavy long-press or drag threshold crossing. */
    Heavy,
    /** Picker / ruler / tab selection detent click. */
    Selection,
    /** Action succeeded (API 30+ `CONFIRM`, falls back to virtual key). */
    Success,
    /** Validation failure or blocked action (API 30+ `REJECT`, falls back to long press). */
    Error,
}

/** Triggers native Android haptic feedback on this [View] for [type]. */
public fun View.performHaptic(type: HapticType): Boolean {
    val constant =
        when (type) {
            HapticType.Light ->
                if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE
                else HapticFeedbackConstants.CLOCK_TICK
            HapticType.Medium -> HapticFeedbackConstants.KEYBOARD_TAP
            HapticType.Heavy -> HapticFeedbackConstants.LONG_PRESS
            HapticType.Selection -> HapticFeedbackConstants.CLOCK_TICK
            HapticType.Success ->
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.VIRTUAL_KEY
            HapticType.Error ->
                if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT
                else HapticFeedbackConstants.LONG_PRESS
        }
    return performHapticFeedback(constant)
}

/**
 * Handle captured at mount via [hapticFeedback] so imperative event handlers (`onClick`, drags,
 * gesture callbacks) can trigger native Android haptics cleanly without requiring a `@Ui` context.
 */
public class HapticFeedback internal constructor(private val env: UiEnv) {
    /** Triggers native Android haptic feedback on the active host view for [type]. */
    public fun perform(type: HapticType): Boolean = env.host?.performHaptic(type) == true
}

/**
 * Captures a [HapticFeedback] handle bound to the current Crow host view for calling
 * `haptics.perform(HapticType.*)` from `onClick` and gesture callbacks.
 */
@Ui
public fun hapticFeedback(): HapticFeedback = HapticFeedback((currentUiScope() as UiNodeScope).env)

/** Copies plain [text] to the Android system clipboard with optional [label]. */
public fun Context.copyToClipboard(text: String, label: String = "Copied text") {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Reads the current plain-text primary clip from the Android system clipboard, or `null`. */
public fun Context.readClipboard(): String? {
    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = cm.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(this)?.toString()
}

/**
 * Launches the native Android system share sheet (`ACTION_SEND`) with plain [text].
 *
 * Returns `true` if a share target was launched, or `false` if no activity could handle the intent.
 */
public fun Context.shareText(text: String, title: String? = null): Boolean {
    val send =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
    val chooser =
        Intent.createChooser(send, title).apply {
            if (this@shareText !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return runCatching {
            startActivity(chooser)
            true
        }
        .getOrDefault(false)
}

/**
 * Opens [url] in the app the person uses for it: a web page in their browser, `mailto:` in their
 * mail app, `tel:` in the dialer.
 *
 * Only links another app offers to browsers are opened (Android's `CATEGORY_BROWSABLE`), so text
 * from outside, such as a link in a chat message, can't reach an app's private screens. A URL
 * without a scheme, and the `intent:`, `file:`, `content:` and `javascript:` schemes, are refused.
 *
 * Returns `true` if an app was started, or `false` if [url] was refused or nothing can open it.
 */
public fun Context.openUrl(url: String): Boolean {
    val uri = Uri.parse(url.trim()).normalizeScheme()
    val scheme = uri.scheme
    if (scheme.isNullOrEmpty() || scheme in REFUSED_URL_SCHEMES) return false
    val view =
        Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            if (this@openUrl !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    return runCatching {
            startActivity(view)
            true
        }
        .getOrDefault(false)
}

private val REFUSED_URL_SCHEMES = setOf("intent", "android-app", "file", "content", "javascript", "data")

/**
 * Process-scoped reactive connectivity monitor backed by Android's
 * [ConnectivityManager.registerDefaultNetworkCallback] (zero AndroidX dependencies).
 */
public class NetworkMonitor internal constructor(private val context: Context) : AutoCloseable {
    private val mainLooper: Looper = Looper.getMainLooper()
    private val mainHandler: Handler = Handler(mainLooper)
    @Volatile private var closed: Boolean = false
    private val connectedSignal = externalSignal(queryConnected(), lane = Lane.Immediate)
    private var manager: ConnectivityManager? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** Reactive `true` while the default network has internet capability. Tracked. */
    public val isConnected: Read<Boolean>
        get() = connectedSignal

    init {
        register()
    }

    private fun queryConnected(): Boolean = runCatching {
        val cm =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
        .getOrDefault(true)

    private fun register() {
        val cm =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val hasInternet =
                        runCatching {
                            cm.getNetworkCapabilities(network)
                                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        }
                            .getOrNull() ?: queryConnected()
                    postConnected(hasInternet)
                }

                override fun onLost(network: Network) {
                    postConnected(queryConnected())
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    postConnected(
                        networkCapabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET
                        )
                    )
                }
            }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            manager = cm
            callback = cb
        }
    }

    internal fun postConnected(value: Boolean) {
        if (closed) return
        val apply = Runnable {
            if (closed) return@Runnable
            if (connectedSignal.peek() != value) {
                connectedSignal.value = value
                flush()
            }
        }
        if (Looper.myLooper() === mainLooper) {
            apply.run()
        } else {
            mainHandler.post(apply)
        }
    }

    override fun close() {
        closed = true
        mainHandler.removeCallbacksAndMessages(null)
        val cb = callback ?: return
        callback = null
        runCatching { manager?.unregisterNetworkCallback(cb) }
        manager = null
    }
}

/** [ProcessKey] attaching a single [NetworkMonitor] per Android OS process. */
public val NetworkMonitorProcessKey: ProcessKey<NetworkMonitor> =
    ProcessKey("crow.ui.networkMonitor")

/**
 * Returns a reactive [Read] of whether the device currently has an internet-capable network.
 *
 * When mounted inside a `CrowApplication` (`LocalProcessHost` present), shares a single
 * process-lifetime [NetworkMonitor] registered on [ProcessHost] (automatically unregistered when
 * the process owner disposes). Falls back to an untracked `true` signal in tests without a host.
 */
@Ui
public fun isNetworkConnected(): Read<Boolean> {
    val process = LocalProcessHost.current
    if (process != null) {
        val ctx = runCatching { process.androidContext }.getOrNull()
        if (ctx != null) {
            return process.getOrPut(NetworkMonitorProcessKey) { NetworkMonitor(ctx) }.isConnected
        }
    }
    return externalSignal(true, lane = Lane.Immediate)
}
