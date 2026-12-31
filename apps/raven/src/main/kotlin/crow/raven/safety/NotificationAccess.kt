package crow.raven.safety

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import crow.agent.NotificationBackend
import crow.agent.android.AndroidNotificationBackend
import crow.agent.android.AndroidNotificationStore
import crow.signals.Read
import crow.signals.signal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One installed launchable app shown on the Notification access allow-list screen
 * (`RAVEN-R8.md` §3.2).
 *
 * Kept free of `android.*` types so sorting, filtering, and headless UI tests run cleanly with
 * deterministic app lists without touching real `PackageManager`.
 */
public data class NotificationAppInfo(
    val packageName: String,
    val label: String,
)

/**
 * Process-scoped interface over the per-app notification allow-list and retained ring buffer
 * (`RAVEN-R8.md` §§3.2–3.3).
 */
public interface NotificationAccessStore {
    /** Reactive set of currently allow-listed package names (default empty). */
    public val allowedPackages: Read<Set<String>>

    /** Reactive count of notifications currently retained in the 24-hour ring buffer. */
    public val recentCount: Read<Int>

    /** Returns `true` if [packageName] is unconditionally excluded and must never be listed. */
    public fun isHardExcluded(packageName: String): Boolean

    /** Adds or removes [packageName] on the allow-list and persists atomically off the UI thread. */
    public suspend fun setAllowed(packageName: String, allowed: Boolean): Boolean

    /** Immediately wipes every retained notification from memory and disk. */
    public suspend fun clearRecent()

    /** Loads eligible installed launcher apps, excluding hard-excluded packages, sorted alphabetically. */
    public suspend fun loadEligibleApps(): List<NotificationAppInfo>

    /** The app's launcher icon, or `null` when there is none to show. */
    public suspend fun loadIcon(packageName: String): Drawable? = null
}

/**
 * Process-scoped holder bridging [AndroidNotificationStore], [AndroidNotificationBackend], and
 * installed launcher-app discovery (`RAVEN-R8.md` §3).
 *
 * On pure-JVM hosts without an Android [Context] (such as `TestProcessHost` in unit tests),
 * [store] and [backend] are `null` and the holder safely reports an empty allow-list and zero
 * retained notifications.
 */
public class RavenNotificationAccess(
    /** Durable pre-redacted notification store on Android, or `null` without an Android context. */
    public val store: AndroidNotificationStore?,
    /** Backend wired into `NotificationTools`, or `null` when [store] is absent. */
    public val backend: NotificationBackend? = store?.let(::AndroidNotificationBackend),
    private val installedAppsLoader: suspend () -> List<NotificationAppInfo> = { emptyList() },
    private val iconLoader: suspend (packageName: String) -> Drawable? = { null },
) : NotificationAccessStore, AutoCloseable {
    private val fallbackAllowed: Read<Set<String>> = signal(emptySet())
    private val fallbackRecentCount: Read<Int> = signal(0)

    override val allowedPackages: Read<Set<String>>
        get() = store?.allowedPackages ?: fallbackAllowed

    override val recentCount: Read<Int>
        get() = store?.recentCount ?: fallbackRecentCount

    override fun isHardExcluded(packageName: String): Boolean {
        val clean = packageName.trim()
        if (clean.isEmpty()) return true
        return store?.isHardExcluded(clean) ?: (clean in AndroidNotificationStore.HARD_EXCLUDED_PACKAGES)
    }

    override suspend fun setAllowed(packageName: String, allowed: Boolean): Boolean =
        store?.setAllowed(packageName, allowed) ?: false

    override suspend fun clearRecent() {
        store?.clearRecent()
    }

    override suspend fun loadEligibleApps(): List<NotificationAppInfo> =
        filterAndSortNotificationApps(installedAppsLoader(), ::isHardExcluded)

    override suspend fun loadIcon(packageName: String): Drawable? = iconLoader(packageName)

    override fun close() {
        store?.close()
    }
}

/**
 * Filters out blank and hard-excluded packages, deduplicates by [NotificationAppInfo.packageName],
 * and sorts alphabetically by display label (case-insensitive, tie-breaking on package name), with
 * the apps in [first] ahead of the rest.
 */
internal fun filterAndSortNotificationApps(
    rawApps: List<NotificationAppInfo>,
    isHardExcluded: (String) -> Boolean,
    first: Set<String> = emptySet(),
): List<NotificationAppInfo> =
    rawApps
        .asSequence()
        .map { app ->
            val pkg = app.packageName.trim()
            val label = app.label.trim().ifEmpty { pkg }
            NotificationAppInfo(packageName = pkg, label = label)
        }
        .filter { app -> app.packageName.isNotEmpty() && !isHardExcluded(app.packageName) }
        .distinctBy { it.packageName }
        .sortedWith(
            compareByDescending<NotificationAppInfo> { it.packageName in first }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
                .thenBy { it.packageName }
        )
        .toList()

/**
 * Queries Play-safe `MAIN`/`LAUNCHER` apps via `PackageManager` off the UI thread (`Dispatchers.IO`).
 * Requires `"queryLauncherApps": true` in `crow.jsonc` on Android 11+.
 */
internal suspend fun queryLauncherApps(context: Context): List<NotificationAppInfo> =
    withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved =
            try {
                pm.queryIntentActivities(launcher, 0)
            } catch (_: Exception) {
                emptyList()
            }
        resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label =
                runCatching { info.loadLabel(pm).toString() }.getOrNull()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: pkg
            NotificationAppInfo(packageName = pkg, label = label)
        }
    }

/** [packageName]'s launcher icon, read off the UI thread, or `null` when the app is gone. */
internal suspend fun loadAppIcon(context: Context, packageName: String): Drawable? =
    withContext(Dispatchers.IO) {
        try {
            context.packageManager.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }

/** [packageName]'s name as the launcher shows it, or `null` when the app is gone. */
internal fun appLabel(context: Context, packageName: String): String? =
    try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
