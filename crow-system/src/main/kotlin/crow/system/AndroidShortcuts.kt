package crow.system

import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.LocusId
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import crow.runtime.EXTRA_SHORTCUT_ID
import crow.runtime.MemoryPressure
import crow.runtime.ProcessHost
import crow.runtime.onShortcutUsed
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.onCleanup
import crow.signals.runWithOwner
import crow.ui.toAdaptiveIconBitmap
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Android [Shortcuts] implementation backed by platform [ShortcutManager] (API 26–36, zero
 * AndroidX) (`SHORTCUTS.md` §2, §2.3, §4–5).
 *
 * **One ordered queue.** Every change to [ShortcutManager] ([setDynamic], [pushDynamic], [remove],
 * [disable], [removeAll]) runs on a single-file worker off the main thread, in the order it was
 * called, so reactive [AppShortcuts] / [Shortcuts.sync] effects never block `Dispatchers.Crow`
 * and a later call always lands after an earlier one: a `pushDynamic` followed by an
 * `AppShortcuts` re-sync caches the long-lived shortcut and then replaces the dynamic list, just
 * as Android would if both ran at once. Drawing icons happens on that worker too. A `setDynamic`
 * that a newer `setDynamic` replaces before its turn is skipped, since the newer one replaces its
 * whole list anyway.
 *
 * Drawn icons stay in a small content-keyed LRU cache ([ShortcutIconCache]) that trims on
 * [MemoryPressure] and clears on [close]. Background `setDynamic` updates are deferred while
 * [ShortcutManager.isRateLimitingActive] is `true` and replayed when [ProcessHost.isForeground]
 * returns; [pinnedIds] refreshes on foreground return and through a non-exported pin
 * confirmation broadcast; [ProcessHost.onShortcutUsed] reports `CrowActivity` launches.
 */
internal class AndroidShortcuts(
    private val process: ProcessHost,
    private val context: Context,
    private val isRateLimiting: (ShortcutManager) -> Boolean = { it.isRateLimitingActive },
    workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    maxCacheEntries: Int = DEFAULT_ICON_CACHE_CAPACITY,
    private val iconRasterizer: ((Context, ShortcutIcon, Int) -> Icon?)? = null,
) : Shortcuts, AutoCloseable {
    private val lock = Any()
    private val shortcutManager: ShortcutManager? =
        context.getSystemService(ShortcutManager::class.java)
    private val pinnedIdsSignal: Signal<Set<String>> = externalSignal(queryPinnedIds())
    private val pinBroadcastAction: String =
        "crow.system.SHORTCUT_PINNED.${System.identityHashCode(this)}"
    private val workJob: CompletableJob = SupervisorJob()

    // limitedParallelism(1) runs queued work first in, first out, one at a time; each task below
    // is plain blocking code with no suspension point, so tasks never interleave.
    private val workScope: CoroutineScope =
        CoroutineScope(
            workJob +
                workDispatcher.limitedParallelism(1) +
                CoroutineExceptionHandler { _, throwable ->
                    SystemLog.warn(TAG, "Shortcut update failed.", throwable)
                }
        )

    internal val iconCache: ShortcutIconCache = ShortcutIconCache(maxCacheEntries)

    private var pinReceiver: BroadcastReceiver? = null
    /** A list deferred by background rate limiting, replayed on the next foreground return. */
    private var pendingDynamic: List<Shortcut>? = null
    /** The dynamic list as this instance last asked for it (API 26–29 [pushDynamic] merges here). */
    private var requestedDynamic: List<Shortcut> = emptyList()
    /** Bumped by every [setDynamic]; a queued set runs only if no newer set was called. */
    private var dynamicListSeq: Long = 0L
    private var lastQueued: Job? = null
    private var closed: Boolean = false

    internal val isRasterScopeCancelled: Boolean
        get() = workJob.isCancelled

    override val maxDynamicCount: Int
        get() {
            val sm = shortcutManager ?: return 0
            val maxPerActivity = runCatching { sm.maxShortcutCountPerActivity }.getOrDefault(0)
            val staticCount = queryManifestShortcutCount(sm)
            return (maxPerActivity - staticCount).coerceAtLeast(0)
        }

    override val isPinSupported: Boolean
        get() =
            runCatching { shortcutManager?.isRequestPinShortcutSupported == true }.getOrDefault(
                false
            )

    override val pinnedIds: Read<Set<String>>
        get() = pinnedIdsSignal

    init {
        if (process.owner.isDisposed) {
            closed = true
            workJob.cancel()
        } else {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                onCleanup { close() }
                process.onShortcutUsed { id -> reportUsed(id) }
                process.onMemoryPressure { pressure -> onMemoryPressure(pressure) }
                effect({ process.isForeground.value }) { fg, _ ->
                    val wasForeground = lastForeground
                    lastForeground = fg
                    if (fg && !wasForeground) {
                        onReturnedToForeground()
                    }
                }
            }
        }
    }

    override fun setDynamic(shortcuts: List<Shortcut>): Boolean =
        applyDynamic(normalizeDynamicShortcuts(shortcuts, maxDynamicCount))

    override fun pushDynamic(shortcut: Shortcut): Boolean {
        val sm = shortcutManager
        if (sm == null) {
            SystemLog.warn(TAG, "ShortcutManager system service is unavailable.")
            return false
        }
        if (Build.VERSION.SDK_INT < 30) {
            // No pushDynamicShortcut before API 30: merge into the list we last asked for, in rank
            // order, and publish that (lowest-ranked entries beyond maxDynamicCount drop).
            val current = synchronized(lock) { if (closed) return false else requestedDynamic }
            val merged = current.filterNot { it.id == shortcut.id } + shortcut
            return applyDynamic(normalizeDynamicShortcuts(merged, maxDynamicCount))
        }
        // pushDynamicShortcut isn't rate limited, so it never waits for the foreground.
        return enqueue(
            onCaller = {
                requestedDynamic = requestedDynamic.filterNot { it.id == shortcut.id } + shortcut
            }
        ) {
            val info = buildInfo(shortcut, effectiveRank = shortcut.rank, sizePx = targetIconSizePx())
            try {
                sm.pushDynamicShortcut(info)
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "pushDynamicShortcut failed for '${shortcut.id}'.", t)
            }
        }
    }

    override fun reportUsed(id: String) {
        require(id.isNotBlank()) { "Shortcut id must not be blank" }
        val sm = shortcutManager ?: return
        try {
            sm.reportShortcutUsed(id)
        } catch (t: Throwable) {
            SystemLog.warn(TAG, "Failed to report shortcut usage for '$id'.", t)
        }
    }

    override fun requestPin(shortcut: Shortcut): ShortcutPinResult {
        if (synchronized(lock) { closed }) return ShortcutPinResult.Unsupported
        val sm = shortcutManager ?: return ShortcutPinResult.Unsupported
        if (!isPinSupported) return ShortcutPinResult.Unsupported
        val currentPinned = queryPinnedIds()
        pinnedIdsSignal.value = currentPinned
        if (shortcut.id in currentPinned) return ShortcutPinResult.AlreadyPinned

        ensurePinReceiverRegistered()
        val callbackIntent =
            Intent(pinBroadcastAction)
                .setPackage(context.packageName)
                .putExtra(EXTRA_SHORTCUT_ID, shortcut.id)
        val callbackPending =
            PendingIntent.getBroadcast(
                context,
                shortcut.id.hashCode(),
                callbackIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        // Drawn on the calling thread (through the cache) so the launcher's answer can be returned.
        val info = buildInfo(shortcut, effectiveRank = shortcut.rank, sizePx = targetIconSizePx())
        val accepted =
            try {
                sm.requestPinShortcut(info, callbackPending.intentSender)
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "requestPinShortcut failed for '${shortcut.id}'.", t)
                false
            }
        return if (accepted) ShortcutPinResult.Requested else ShortcutPinResult.Unsupported
    }

    override fun disable(ids: List<String>, message: String) {
        require(message.isNotBlank()) { "Shortcut disabled message must not be blank" }
        if (ids.isEmpty()) return
        for (id in ids) {
            require(id.isNotBlank()) { "Shortcut id must not be blank" }
        }
        val sm = shortcutManager ?: return
        val idSet = ids.toSet()
        enqueue(onCaller = { forget(idSet) }) {
            try {
                sm.disableShortcuts(ids, message)
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "disableShortcuts failed for $ids.", t)
            }
        }
    }

    override fun remove(ids: List<String>, includeLongLived: Boolean) {
        if (ids.isEmpty()) return
        for (id in ids) {
            require(id.isNotBlank()) { "Shortcut id must not be blank" }
        }
        val sm = shortcutManager ?: return
        val idSet = ids.toSet()
        enqueue(onCaller = { forget(idSet) }) {
            try {
                sm.removeDynamicShortcuts(ids)
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "removeDynamicShortcuts failed for $ids.", t)
            }
            if (includeLongLived && Build.VERSION.SDK_INT >= 30) {
                try {
                    sm.removeLongLivedShortcuts(ids)
                } catch (t: Throwable) {
                    SystemLog.warn(TAG, "removeLongLivedShortcuts failed for $ids.", t)
                }
            }
        }
    }

    override fun removeAll() {
        val sm = shortcutManager ?: return
        enqueue(
            onCaller = {
                pendingDynamic = null
                requestedDynamic = emptyList()
            }
        ) {
            try {
                sm.removeAllDynamicShortcuts()
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "removeAllDynamicShortcuts failed.", t)
            }
        }
    }

    override fun close() {
        val receiver: BroadcastReceiver?
        synchronized(lock) {
            if (closed) return
            closed = true
            pendingDynamic = null
            requestedDynamic = emptyList()
            receiver = pinReceiver
            pinReceiver = null
        }
        workJob.cancel()
        iconCache.clear()
        if (receiver != null) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Throwable) {
                // Receiver may already be unregistered during teardown.
            }
        }
    }

    /** Blocks until everything queued so far has run. For tests only. */
    internal fun awaitPendingPublish(timeoutMs: Long = 5_000L) {
        val last = synchronized(lock) { lastQueued } ?: return
        runBlocking { withTimeout(timeoutMs) { last.join() } }
    }

    /** Drops [ids] from the deferred and requested lists so a replay can't bring them back. */
    private fun forget(ids: Set<String>) {
        pendingDynamic = pendingDynamic?.filterNot { it.id in ids }
        requestedDynamic = requestedDynamic.filterNot { it.id in ids }
    }

    /**
     * Runs [onCaller] under [lock] on the calling thread, then queues [work] behind everything
     * queued before it. Returns `false` once closed.
     */
    private fun enqueue(onCaller: () -> Unit = {}, work: () -> Unit): Boolean =
        synchronized(lock) {
            if (closed) return false
            onCaller()
            lastQueued = workScope.launch { if (!isClosed()) work() }
            true
        }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun applyDynamic(normalized: List<Shortcut>): Boolean {
        val sm = shortcutManager
        if (sm == null) {
            SystemLog.warn(TAG, "ShortcutManager system service is unavailable.")
            return false
        }
        if (runCatching { isRateLimiting(sm) }.getOrDefault(false)) {
            synchronized(lock) {
                if (closed) return false
                dynamicListSeq++
                pendingDynamic = normalized
                requestedDynamic = normalized
            }
            SystemLog.warn(
                TAG,
                "ShortcutManager rate limiting is active; deferring ${normalized.size} dynamic shortcut(s) until foreground.",
            )
            return false
        }
        var seq = 0L
        return enqueue(
            onCaller = {
                seq = ++dynamicListSeq
                pendingDynamic = null
                requestedDynamic = normalized
            }
        ) {
            if (!isLatestList(seq)) return@enqueue
            val sizePx = targetIconSizePx()
            val infos = ArrayList<ShortcutInfo>(normalized.size)
            for ((index, shortcut) in normalized.withIndex()) {
                // A newer list arrived while drawing: stop, it replaces this one anyway.
                if (!isLatestList(seq)) return@enqueue
                infos += buildInfo(shortcut, effectiveRank = index, sizePx = sizePx)
            }
            if (!isLatestList(seq)) return@enqueue
            val applied =
                try {
                    sm.setDynamicShortcuts(infos)
                } catch (t: Throwable) {
                    SystemLog.warn(TAG, "setDynamicShortcuts failed.", t)
                    false
                }
            if (!applied) {
                synchronized(lock) { if (!closed && seq == dynamicListSeq) pendingDynamic = normalized }
            }
        }
    }

    private fun isLatestList(seq: Long): Boolean =
        synchronized(lock) { !closed && seq == dynamicListSeq }

    /** Draws [shortcut]'s icons (through the cache) and builds its [ShortcutInfo]. */
    private fun buildInfo(shortcut: Shortcut, effectiveRank: Int, sizePx: Int): ShortcutInfo =
        buildShortcutInfo(
            context = context,
            shortcut = shortcut,
            effectiveRank = effectiveRank,
            resolvedIcon = shortcut.icon?.let { resolveShortcutIcon(it, sizePx) },
            resolvedPersonIcons =
                if (Build.VERSION.SDK_INT >= 29) {
                    shortcut.persons.map { p -> p.icon?.let { resolveShortcutIcon(it, sizePx) } }
                } else {
                    emptyList()
                },
        )

    private fun targetIconSizePx(): Int {
        val density =
            runCatching { context.resources.displayMetrics.density }.getOrDefault(2f)
        return if (density.isFinite() && density > 0f) {
            adaptiveIconSizePx(density)
        } else {
            ADAPTIVE_ICON_SIZE_PX
        }
    }

    internal fun resolveShortcutIcon(icon: ShortcutIcon, sizePx: Int = ADAPTIVE_ICON_SIZE_PX): Icon? {
        if (isClosed()) return null
        val key = ShortcutIconCacheKey.from(icon, sizePx)
        val rasterize: () -> Icon? = {
            if (iconRasterizer != null) {
                iconRasterizer.invoke(context, icon, sizePx)
            } else {
                buildShortcutIcon(context, icon, sizePx)
            }
        }
        if (key == null) return rasterize()
        val resolved = iconCache.getOrPut(key, rasterize)
        if (isClosed()) {
            iconCache.clear()
            return null
        }
        return resolved
    }

    private fun onMemoryPressure(pressure: MemoryPressure) {
        when (pressure) {
            MemoryPressure.Moderate -> iconCache.trimTo(iconCache.maxEntries / 2)
            MemoryPressure.Critical -> iconCache.clear()
        }
    }

    private fun onReturnedToForeground() {
        val deferred: List<Shortcut>?
        synchronized(lock) {
            if (closed) return
            deferred = pendingDynamic
            pendingDynamic = null
        }
        pinnedIdsSignal.value = queryPinnedIds()
        if (deferred == null) return
        applyDynamic(deferred.take(maxDynamicCount))
    }

    private fun ensurePinReceiverRegistered() {
        synchronized(lock) {
            if (closed || pinReceiver != null) return
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (intent?.action != pinBroadcastAction) return
                        pinnedIdsSignal.value = queryPinnedIds()
                        flush()
                    }
                }
            val filter = IntentFilter(pinBroadcastAction)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(receiver, filter)
            }
            pinReceiver = receiver
        }
    }

    private fun queryManifestShortcutCount(sm: ShortcutManager): Int =
        runCatching {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT >= 30) {
                    val modern = sm.getShortcuts(ShortcutManager.FLAG_MATCH_MANIFEST)
                    if (modern.isNotEmpty()) modern.size else sm.manifestShortcuts.size
                } else {
                    sm.manifestShortcuts.size
                }
            }
            .getOrDefault(0)

    private fun queryPinnedIds(): Set<String> {
        val sm = shortcutManager ?: return emptySet()
        return runCatching {
                @Suppress("DEPRECATION")
                val list =
                    if (Build.VERSION.SDK_INT >= 30) {
                        val modern = sm.getShortcuts(ShortcutManager.FLAG_MATCH_PINNED)
                        if (modern.isNotEmpty()) modern else sm.pinnedShortcuts
                    } else {
                        sm.pinnedShortcuts
                    }
                list.mapTo(LinkedHashSet()) { it.id }
            }
            .getOrDefault(emptySet())
    }

    internal companion object {
        internal const val TAG: String = "CrowSystem"
        /** `108 dp` at `2×` (xhdpi): the smallest adaptive icon bitmap we publish. */
        internal const val ADAPTIVE_ICON_SIZE_PX: Int = 216

        /** `108 dp` at `3×`: larger bitmaps only grow the Binder payload, not the sharpness. */
        internal const val ADAPTIVE_ICON_MAX_SIZE_PX: Int = 324

        /** The adaptive icon size for [density], clamped to `216..324` px. */
        internal fun adaptiveIconSizePx(density: Float): Int {
            require(density.isFinite() && density > 0f) {
                "Adaptive icon density must be positive and finite: $density"
            }
            return (108f * density)
                .roundToInt()
                .coerceIn(ADAPTIVE_ICON_SIZE_PX, ADAPTIVE_ICON_MAX_SIZE_PX)
        }
        internal const val DEFAULT_ICON_CACHE_CAPACITY: Int = 16
        private const val MONOGRAM_BASE_TEXT_RATIO: Float = 64f / 216f
        private const val MONOGRAM_SAFE_WIDTH_RATIO: Float = 56f / 108f

        internal fun buildShortcutIntent(context: Context, shortcut: Shortcut): Intent {
            val uri = Uri.parse(shortcut.target.toUriString())
            return Intent(Intent.ACTION_VIEW, uri).apply {
                val launchComponent =
                    context.packageManager
                        .getLaunchIntentForPackage(context.packageName)
                        ?.component
                if (launchComponent != null) {
                    component = launchComponent
                } else {
                    setPackage(context.packageName)
                }
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_SHORTCUT_ID, shortcut.id)
            }
        }

        internal fun buildShortcutInfo(
            context: Context,
            shortcut: Shortcut,
            effectiveRank: Int,
            resolvedIcon: Icon? = shortcut.icon?.let { buildShortcutIcon(context, it) },
            resolvedPersonIcons: List<Icon?> =
                if (Build.VERSION.SDK_INT >= 29 && shortcut.persons.isNotEmpty()) {
                    shortcut.persons.map { p -> p.icon?.let { buildShortcutIcon(context, it) } }
                } else {
                    emptyList()
                },
        ): ShortcutInfo {
            val builder =
                ShortcutInfo.Builder(context, shortcut.id)
                    .setShortLabel(shortcut.shortLabel)
                    .setIntent(buildShortcutIntent(context, shortcut))
                    .setRank(effectiveRank)
            shortcut.longLabel?.let { builder.setLongLabel(it) }
            shortcut.disabledMessage?.let { builder.setDisabledMessage(it) }
            resolvedIcon?.let { builder.setIcon(it) }
            if (shortcut.categories.isNotEmpty()) {
                builder.setCategories(shortcut.categories)
            }
            if (Build.VERSION.SDK_INT >= 29) {
                if (shortcut.longLived) {
                    builder.setLongLived(true)
                }
                if (shortcut.persons.isNotEmpty()) {
                    val platformPersons =
                        Array(shortcut.persons.size) { idx ->
                            val person = shortcut.persons[idx]
                            val personBuilder =
                                Person.Builder()
                                    .setName(person.name)
                                    .setBot(person.isBot)
                                    .setImportant(person.isImportant)
                            person.key?.let { personBuilder.setKey(it) }
                            resolvedPersonIcons.getOrNull(idx)?.let { personBuilder.setIcon(it) }
                            personBuilder.build()
                        }
                    builder.setPersons(platformPersons)
                }
                shortcut.locusId?.let { builder.setLocusId(LocusId(it)) }
            }
            return builder.build()
        }

        internal fun buildShortcutIcon(
            context: Context,
            icon: ShortcutIcon,
            sizePx: Int = ADAPTIVE_ICON_SIZE_PX,
        ): Icon? =
            when (icon) {
                is ShortcutIcon.Resource -> Icon.createWithResource(context, icon.resId)
                is ShortcutIcon.Symbol ->
                    Icon.createWithAdaptiveBitmap(
                        icon.symbol.toAdaptiveIconBitmap(
                            tint = icon.tint,
                            background = icon.background,
                            sizePx = sizePx,
                            style = icon.style,
                            context = context,
                        )
                    )
                is ShortcutIcon.Monogram ->
                    Icon.createWithAdaptiveBitmap(renderMonogramBitmap(icon, sizePx))
                is ShortcutIcon.AdaptiveImage -> {
                    val bitmap = decodeAdaptiveBitmapFromBytes(icon.bytes, sizePx)
                    if (bitmap == null) {
                        SystemLog.warn(TAG, "Failed to decode ShortcutIcon.AdaptiveImage bytes.")
                        null
                    } else {
                        Icon.createWithAdaptiveBitmap(bitmap)
                    }
                }
                is ShortcutIcon.AdaptiveFile -> {
                    val bitmap = decodeAdaptiveBitmapFromFile(icon.path, sizePx)
                    if (bitmap == null) {
                        SystemLog.warn(
                            TAG,
                            "Failed to decode ShortcutIcon.AdaptiveFile at '${icon.path}'.",
                        )
                        null
                    } else {
                        Icon.createWithAdaptiveBitmap(bitmap)
                    }
                }
            }

        internal fun decodeAdaptiveBitmapFromBytes(
            bytes: ByteArray,
            targetSizePx: Int = ADAPTIVE_ICON_SIZE_PX,
        ): Bitmap? =
            decodeSampledAdaptiveBitmap(targetSizePx) { opts ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }

        internal fun decodeAdaptiveBitmapFromFile(
            path: String,
            targetSizePx: Int = ADAPTIVE_ICON_SIZE_PX,
        ): Bitmap? =
            decodeSampledAdaptiveBitmap(targetSizePx) { opts ->
                BitmapFactory.decodeFile(path, opts)
            }

        internal fun computeInSampleSize(
            srcWidth: Int,
            srcHeight: Int,
            targetSizePx: Int = ADAPTIVE_ICON_SIZE_PX,
        ): Int {
            val minSide = minOf(srcWidth, srcHeight)
            if (minSide <= 0 || targetSizePx <= 0) return 1
            var sampleSize = 1
            while (minSide / (sampleSize * 2) >= targetSizePx) {
                sampleSize *= 2
            }
            return sampleSize
        }

        private fun decodeSampledAdaptiveBitmap(
            targetSizePx: Int,
            decode: (BitmapFactory.Options) -> Bitmap?,
        ): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decode(bounds)?.recycle()
            val options = BitmapFactory.Options()
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                options.inSampleSize =
                    computeInSampleSize(bounds.outWidth, bounds.outHeight, targetSizePx)
            }
            val decoded = decode(options) ?: return null
            if (decoded.width <= 0 || decoded.height <= 0) {
                decoded.recycle()
                return null
            }
            // Keep a square image already between 216 px and the target as is: scaling it up would
            // only blur it.
            if (
                decoded.width == decoded.height &&
                    decoded.width in ADAPTIVE_ICON_SIZE_PX..targetSizePx &&
                    decoded.config == Bitmap.Config.ARGB_8888
            ) {
                return decoded
            }
            val cropped = centerCropAdaptiveBitmap(decoded, targetSizePx)
            if (cropped !== decoded) decoded.recycle()
            return cropped
        }

        /**
         * Center-crops [source] full bleed into a new square `ARGB_8888` bitmap of [sizePx]. Never
         * mutates or recycles [source]; a hardware bitmap is copied to software first.
         */
        internal fun centerCropAdaptiveBitmap(source: Bitmap, sizePx: Int): Bitmap {
            require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
            require(!source.isRecycled && source.width > 0 && source.height > 0) {
                "Source bitmap must be non-recycled with positive dimensions"
            }
            val readable =
                if (source.config == Bitmap.Config.HARDWARE) {
                    checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false)) {
                        "Failed to copy a hardware bitmap to software"
                    }
                } else {
                    source
                }
            try {
                val side = minOf(readable.width, readable.height)
                // Crop to an exact square before scaling: API 26-28 Skia bleeds pixels from
                // outside a srcRect into a filtered scale.
                val square =
                    if (readable.width == readable.height) {
                        readable
                    } else {
                        Bitmap.createBitmap(
                            readable,
                            (readable.width - side) / 2,
                            (readable.height - side) / 2,
                            side,
                            side,
                        )
                    }
                try {
                    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                    Canvas(out)
                        .drawBitmap(
                            square,
                            Rect(0, 0, side, side),
                            Rect(0, 0, sizePx, sizePx),
                            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG),
                        )
                    return out
                } finally {
                    if (square !== readable) square.recycle()
                }
            } finally {
                if (readable !== source) readable.recycle()
            }
        }

        internal fun renderMonogramBitmap(
            icon: ShortcutIcon.Monogram,
            sizePx: Int = ADAPTIVE_ICON_SIZE_PX,
        ): Bitmap {
            require(sizePx > 0) { "Adaptive icon sizePx must be positive: $sizePx" }
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(icon.backgroundColor)
            val canvas = Canvas(bitmap)

            val label = formatMonogramText(icon.text)
            val baseTextSize = sizePx * MONOGRAM_BASE_TEXT_RATIO
            val paint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = icon.textColor
                    textAlign = Paint.Align.CENTER
                    textSize = baseTextSize
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
            val maxSafeWidth = sizePx * MONOGRAM_SAFE_WIDTH_RATIO
            val measured = paint.measureText(label)
            if (measured > maxSafeWidth && measured > 0f) {
                paint.textSize = baseTextSize * (maxSafeWidth / measured)
            }
            val fm = paint.fontMetrics
            val centerX = sizePx / 2f
            val baselineY = sizePx / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, centerX, baselineY, paint)
            return bitmap
        }

        internal fun formatMonogramText(raw: String): String {
            val trimmed = raw.trim()
            val out = StringBuilder(4)
            var count = 0
            var i = 0
            while (i < trimmed.length && count < 2) {
                val cp = trimmed.codePointAt(i)
                if (!Character.isWhitespace(cp)) {
                    out.appendCodePoint(cp)
                    count++
                }
                i += Character.charCount(cp)
            }
            return out.toString().uppercase(Locale.ROOT)
        }
    }
}
