package crow.ui.node

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Looper
import android.os.Bundle
import crow.runtime.MemoryPressure
import crow.runtime.ProcessHost
import crow.runtime.ProcessKey
import crow.signals.Owner
import crow.signals.Read
import crow.signals.currentOwner
import crow.signals.detachedRoot
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.runWithOwner
import java.io.File

/**
 * Pure-platform base `Application` for Crow apps (APP-PROCESS.md §2 & §4), extending
 * `android.app.Application` directly with zero AndroidX dependencies and zero `ContentProvider`
 * startup overhead.
 *
 * Pre-wires every process-lifetime responsibility out of the box:
 * - Installs [AndroidScheduler] once per process.
 * - Exposes a [ProcessHost] ([processHost]) shared by every [CrowActivity] via
 *   [crow.runtime.LocalProcessHost] and by `Service`s, `BroadcastReceiver`s, `ContentProvider`s,
 *   `Worker`s, and `AppWidgetProvider`s via [Context.crowProcessHost].
 * - Tracks app-wide foreground state ([ProcessHost.isForeground]) across all Activities in the
 *   process via `Application.ActivityLifecycleCallbacks` without AndroidX `ProcessLifecycleOwner`.
 * - Bridges [onTrimMemory] and [onLowMemory] to [ProcessHost.onMemoryPressure].
 * - Provides a thread-safe, owner-disposed capability registry ([ProcessHost.getOrPut]).
 *
 * Most apps should attach a process container via `@CrowApp(process = MyStore::class)` or declare a
 * top-level `@CrowApplication` function and let the `build.crow.app` Gradle plugin generate a
 * `CrowApplication` subclass automatically; subclass `CrowApplication` directly only when you need
 * to implement Android `Application` interfaces (such as WorkManager's `Configuration.Provider`) or
 * override `attachBaseContext`.
 */
public open class CrowApplication : Application() {
    private val androidProcess: AndroidProcessHost = AndroidProcessHost(this)

    @Volatile private var attached: Boolean = false

    /** The [ProcessHost] bridged to this Android `Application`. */
    public val processHost: ProcessHost
        get() {
            if (!attached && baseContext != null) {
                ensureProcessAttached()
            }
            return androidProcess
        }

    /**
     * Ensures [AndroidScheduler] and [processHost] are initialized. Called from [onCreate], and
     * also safe to invoke earlier if a `ContentProvider.onCreate()` accesses a generated process
     * container before `Application.onCreate()` runs.
     */
    protected fun ensureProcessAttached() {
        if (attached) return
        synchronized(this) {
            if (attached) return
            AndroidScheduler.install()
            androidProcess.attach()
            registerActivityLifecycleCallbacks(androidProcess.activityTracker)
            attached = true
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureProcessAttached()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress(
            "DEPRECATION"
        ) // Platform trim constants remain the only zero-AndroidX signal on API 26+.
        val pressure =
            when {
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressure.Critical
                level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                    level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE ->
                    MemoryPressure.Moderate
                else -> null
            }
        if (pressure != null) {
            androidProcess.dispatchMemoryPressure(pressure)
            flush()
        }
    }

    @Deprecated("Platform callback forwarded to MemoryPressure.Critical")
    override fun onLowMemory() {
        @Suppress("DEPRECATION") super.onLowMemory()
        androidProcess.dispatchMemoryPressure(MemoryPressure.Critical)
        flush()
    }
}

/** [ProcessHost] implementation backed by an Android [CrowApplication]. */
internal class AndroidProcessHost(val application: Application) : ProcessHost {
    private val lock = Any()
    private val foregroundSignal = externalSignal(false)
    private val memoryListeners = ArrayList<(MemoryPressure) -> Unit>()
    private val capabilities = LinkedHashMap<ProcessKey<*>, Any>()
    private var startedActivities = 0

    @Volatile private var cachedProcessName: String? = null

    @Volatile private var processOwner: Owner? = null

    override val isDebug: Boolean
        get() = (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    override val processName: String
        get() = cachedProcessName ?: resolveProcessName().also { cachedProcessName = it }

    override val isMainProcess: Boolean
        get() = processName == application.packageName

    override val dataDir: String?
        get() = runCatching { application.filesDir.absolutePath }.getOrNull()

    override val isForeground: Read<Boolean>
        get() = foregroundSignal

    override val owner: Owner
        get() =
            processOwner
                ?: synchronized(lock) {
                    processOwner
                        ?: detachedRoot {
                            // detachedRoot always executes inside the newly created root Owner.
                            currentOwner()!!
                        }
                            .also {
                                // Made here, under the lock: background threads (workers,
                                // receivers) use the
                                // process scope, and Owner's lazy state isn't thread-safe
                                // (OWNER-SCOPE.md §3).
                                it.coroutineScope
                                processOwner = it
                            }
                }

    internal val activityTracker: Application.ActivityLifecycleCallbacks =
        object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityResumed(activity: Activity) = Unit

            override fun onActivityPaused(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) = Unit

            override fun onActivityStarted(activity: Activity) {
                val becameForeground =
                    synchronized(lock) {
                        startedActivities++
                        startedActivities == 1
                    }
                if (becameForeground) {
                    foregroundSignal.value = true
                    flush()
                }
            }

            override fun onActivityStopped(activity: Activity) {
                val becameBackground =
                    synchronized(lock) {
                        if (startedActivities > 0) startedActivities--
                        startedActivities == 0
                    }
                if (becameBackground) {
                    foregroundSignal.value = false
                    flush()
                }
            }
        }

    fun attach() {
        // Touch owner and processName once at attach time so background threads read cached values.
        owner
        processName
    }

    fun dispatchMemoryPressure(pressure: MemoryPressure) {
        val snapshot = synchronized(lock) { memoryListeners.toList() }
        for (listener in snapshot) listener(pressure)
    }

    override fun onMemoryPressure(handler: (MemoryPressure) -> Unit): () -> Unit {
        synchronized(lock) { memoryListeners += handler }
        val remove: () -> Unit = {
            synchronized(lock) { memoryListeners.remove(handler) }
        }
        if (currentOwner() != null) onCleanup(remove)
        return remove
    }

    @Suppress("UNCHECKED_CAST") // ProcessKey<T> binds the stored instance to T.
    override fun <T : Any> getOrPut(key: ProcessKey<T>, create: () -> T): T {
        synchronized(lock) {
            val existing = capabilities[key]
            if (existing != null) return existing as T
            val created =
                if (Looper.getMainLooper().isCurrentThread) {
                    runWithOwner(owner) {
                        val value = create()
                        if (value is AutoCloseable) onCleanup { value.close() }
                        value
                    }
                } else {
                    // The reactive runtime is confined to the main thread: entering the owner here
                    // would swap the owner the main thread is building UI under. The process owner
                    // lives as long as the process, so there's no cleanup to register.
                    create()
                }
            capabilities[key] = created
            return created
        }
    }

    @Suppress("UNCHECKED_CAST") // ProcessKey<T> binds the stored instance to T.
    override fun <T : Any> get(key: ProcessKey<T>): T? =
        synchronized(lock) {
            capabilities[key] as? T
        }

    private fun resolveProcessName(): String {
        if (Build.VERSION.SDK_INT >= 28) {
            val name = runCatching { Application.getProcessName() }.getOrNull()
            if (!name.isNullOrBlank()) return name
        }
        val cmdline = runCatching {
            File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n', '\r')
        }
            .getOrNull()
        if (!cmdline.isNullOrBlank()) return cmdline
        return application.packageName ?: ""
    }
}

/**
 * Extracts the Android `Application` [Context] from an Android-backed [ProcessHost].
 *
 * Lives in `crow-ui` so `crow-runtime` remains 100% platform-free. Throws [IllegalStateException]
 * when called on a non-Android host (such as `TestProcessHost`).
 */
public val ProcessHost.androidContext: Context
    get() =
        (this as? AndroidProcessHost)?.application
            ?: throw IllegalStateException(
                "ProcessHost is not backed by an Android CrowApplication"
            )

/**
 * Returns the [ProcessHost] of the enclosing [CrowApplication], or `null` if hosted in a plain
 * `android.app.Application`. Lets `Service`s, `BroadcastReceiver`s, `ContentProvider`s, `Worker`s,
 * and `AppWidgetProvider`s access `isForeground`, `owner`, `onMemoryPressure`, and attached
 * capabilities without any Activity reference.
 */
public val Context.crowProcessHost: ProcessHost?
    get() = ((this as? CrowApplication) ?: (applicationContext as? CrowApplication))?.processHost
