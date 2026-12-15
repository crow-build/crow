package crow.live.android

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.Window
import crow.ui.node.CrowView
import java.lang.ref.WeakReference

/**
 * Starts the app's [CrowDevAgent] when the process starts, before `Application.onCreate`: Android
 * creates the providers a build's merged manifest declares, and this library declares this one, so
 * a build that includes `crow-live-android` (crow-build's hot-reload debug builds) gets an agent
 * with no app code. It listens on the app's abstract socket ([devAgentSocketName]), inspects the
 * [CrowView] of the activity in front, takes screenshots of its window, and tracks the reactive
 * graph from process start.
 *
 * An app that also starts an agent itself ([attachDevAgent]) on the default endpoint gets a second
 * one that can't bind the socket: use one or the other.
 */
public class CrowDevAgentStarter : ContentProvider() {
    override fun onCreate(): Boolean {
        // Under Robolectric (unit tests, previews, and headless sessions), the host worker starts
        // and drives CrowDevAgent itself; never bind an Android LocalServerSocket here.
        if (isRobolectricRuntime()) return true
        val app = context?.applicationContext as? Application ?: return false
        val front = FrontHostTracker()
        app.registerActivityLifecycleCallbacks(front)
        // Before the app creates any state, so `crow inspect signals` sees all of it.
        AndroidSignalGraphInspector.enable()
        agent =
            CrowDevAgent(
                    endpoint = DevAgentEndpoint.AbstractSocket(devAgentSocketName(app.packageName)),
                    rootProvider = { front.host()?.root },
                    screenshotProvider = { front.window()?.let(::captureWindowPng) },
                    hostProvider = { front.host() },
                    windowProvider = { front.window() },
                )
                .start()
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    internal companion object {
        /** The process's agent; held so it lives as long as the process. */
        @Volatile var agent: CrowDevAgent? = null

        internal fun isRobolectricRuntime(): Boolean =
            Build.FINGERPRINT.equals("robolectric", ignoreCase = true) ||
                System.getProperty("crow.headless.session") != null
    }
}

/** The [CrowView] of the most recently resumed activity (held weakly). */
internal class FrontHostTracker : Application.ActivityLifecycleCallbacks {
    private var activity: WeakReference<Activity>? = null

    fun host(): CrowView? = activity?.get()?.window?.decorView?.let(::findHost)

    /** The window of the activity in front, for screenshots. */
    fun window(): Window? = activity?.get()?.window

    private fun findHost(view: View): CrowView? {
        if (view is CrowView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) findHost(view.getChildAt(i))?.let {
                return it
            }
        }
        return null
    }

    override fun onActivityResumed(activity: Activity) {
        this.activity = WeakReference(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (this.activity?.get() === activity) this.activity = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}

    override fun onActivityStarted(activity: Activity) {}

    override fun onActivityPaused(activity: Activity) {}

    override fun onActivityStopped(activity: Activity) {}

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
}
