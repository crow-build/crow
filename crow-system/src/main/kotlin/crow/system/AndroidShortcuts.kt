package crow.system

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import crow.runtime.ProcessHost
import crow.runtime.onShortcutUsed
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import java.util.Locale

/**
 * Android [Shortcuts] implementation backed by platform [ShortcutManager] (API 26–36, zero
 * AndroidX) (`SHORTCUTS.md` §2, §4–5).
 *
 * Defers background `setDynamic` updates when [ShortcutManager.isRateLimitingActive] is `true`
 * until [ProcessHost.isForeground] returns to `true`, refreshes [pinnedIds] on foreground return
 * and via a non-exported pin confirmation broadcast, and listens to [ProcessHost.onShortcutUsed] so
 * `CrowActivity` launches report shortcut usage automatically.
 */
internal class AndroidShortcuts(
    private val process: ProcessHost,
    private val context: Context,
    private val isRateLimiting: (ShortcutManager) -> Boolean = { it.isRateLimitingActive },
) : Shortcuts, AutoCloseable {
    private val lock = Any()
    private val shortcutManager: ShortcutManager? =
        context.getSystemService(ShortcutManager::class.java)
    private val pinnedIdsSignal: Signal<Set<String>> = externalSignal(queryPinnedIds())
    private val pinBroadcastAction: String =
        "crow.system.SHORTCUT_PINNED.${System.identityHashCode(this)}"
    private var pinReceiver: BroadcastReceiver? = null
    private var pendingDynamic: List<Shortcut>? = null
    private var closed: Boolean = false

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
        if (!process.owner.isDisposed) {
            var lastForeground = process.isForeground.peek()
            runWithOwner(process.owner) {
                process.onShortcutUsed { id -> reportUsed(id) }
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

    override fun setDynamic(shortcuts: List<Shortcut>): Boolean {
        val normalized = normalizeDynamicShortcuts(shortcuts, maxDynamicCount)
        return applyDynamic(normalized)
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
        val info = buildShortcutInfo(context, shortcut, effectiveRank = shortcut.rank)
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
        val idSet = ids.toSet()
        synchronized(lock) { pendingDynamic = pendingDynamic?.filterNot { it.id in idSet } }
        val sm = shortcutManager ?: return
        try {
            sm.disableShortcuts(ids, message)
        } catch (t: Throwable) {
            SystemLog.warn(TAG, "disableShortcuts failed for $ids.", t)
        }
    }

    override fun remove(ids: List<String>) {
        if (ids.isEmpty()) return
        for (id in ids) {
            require(id.isNotBlank()) { "Shortcut id must not be blank" }
        }
        val idSet = ids.toSet()
        synchronized(lock) { pendingDynamic = pendingDynamic?.filterNot { it.id in idSet } }
        val sm = shortcutManager ?: return
        try {
            sm.removeDynamicShortcuts(ids)
        } catch (t: Throwable) {
            SystemLog.warn(TAG, "removeDynamicShortcuts failed for $ids.", t)
        }
    }

    override fun removeAll() {
        synchronized(lock) { pendingDynamic = null }
        val sm = shortcutManager ?: return
        try {
            sm.removeAllDynamicShortcuts()
        } catch (t: Throwable) {
            SystemLog.warn(TAG, "removeAllDynamicShortcuts failed.", t)
        }
    }

    override fun close() {
        val receiver =
            synchronized(lock) {
                if (closed) return
                closed = true
                pendingDynamic = null
                val r = pinReceiver
                pinReceiver = null
                r
            } ?: return
        try {
            context.unregisterReceiver(receiver)
        } catch (_: Throwable) {
            // Receiver may already be unregistered during teardown.
        }
    }

    private fun applyDynamic(normalized: List<Shortcut>): Boolean {
        val sm = shortcutManager
        if (sm == null) {
            SystemLog.warn(TAG, "ShortcutManager system service is unavailable.")
            return false
        }
        val rateLimited = runCatching { isRateLimiting(sm) }.getOrDefault(false)
        if (rateLimited) {
            synchronized(lock) { pendingDynamic = normalized }
            SystemLog.warn(
                TAG,
                "ShortcutManager rate limiting is active; deferring ${normalized.size} dynamic shortcut(s) until foreground.",
            )
            return false
        }
        synchronized(lock) { pendingDynamic = null }
        val infos =
            normalized.mapIndexed { index, shortcut ->
                buildShortcutInfo(context, shortcut, effectiveRank = index)
            }
        val applied =
            try {
                sm.setDynamicShortcuts(infos)
            } catch (t: Throwable) {
                SystemLog.warn(TAG, "setDynamicShortcuts failed.", t)
                false
            }
        if (!applied) {
            synchronized(lock) { pendingDynamic = normalized }
        }
        return applied
    }

    private fun onReturnedToForeground() {
        val deferred =
            synchronized(lock) {
                if (closed) return
                pendingDynamic.also { pendingDynamic = null }
            }
        pinnedIdsSignal.value = queryPinnedIds()
        if (deferred == null) return
        val rebounded = deferred.take(maxDynamicCount)
        applyDynamic(rebounded)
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
        internal const val ADAPTIVE_ICON_SIZE_PX: Int = 216
        private const val MONOGRAM_TEXT_SIZE_PX: Float = 64f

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
        ): ShortcutInfo {
            val builder =
                ShortcutInfo.Builder(context, shortcut.id)
                    .setShortLabel(shortcut.shortLabel)
                    .setIntent(buildShortcutIntent(context, shortcut))
                    .setRank(effectiveRank)
            shortcut.longLabel?.let { builder.setLongLabel(it) }
            shortcut.disabledMessage?.let { builder.setDisabledMessage(it) }
            shortcut.icon?.let { iconSpec ->
                buildShortcutIcon(context, iconSpec)?.let { builder.setIcon(it) }
            }
            return builder.build()
        }

        internal fun buildShortcutIcon(context: Context, icon: ShortcutIcon): Icon? =
            when (icon) {
                is ShortcutIcon.Resource -> Icon.createWithResource(context, icon.resId)
                is ShortcutIcon.Monogram -> Icon.createWithAdaptiveBitmap(renderMonogramBitmap(icon))
                is ShortcutIcon.AdaptiveImage -> {
                    val bitmap = decodeAdaptiveBitmapFromBytes(icon.bytes)
                    if (bitmap == null) {
                        SystemLog.warn(TAG, "Failed to decode ShortcutIcon.AdaptiveImage bytes.")
                        null
                    } else {
                        Icon.createWithAdaptiveBitmap(bitmap)
                    }
                }
                is ShortcutIcon.AdaptiveFile -> {
                    val bitmap = decodeAdaptiveBitmapFromFile(icon.path)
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

        internal fun decodeAdaptiveBitmapFromBytes(bytes: ByteArray): Bitmap? =
            decodeSampledAdaptiveBitmap { opts ->
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }

        internal fun decodeAdaptiveBitmapFromFile(path: String): Bitmap? =
            decodeSampledAdaptiveBitmap { opts -> BitmapFactory.decodeFile(path, opts) }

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
            decode: (BitmapFactory.Options) -> Bitmap?
        ): Bitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decode(bounds)?.recycle()
            val options = BitmapFactory.Options()
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                options.inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight)
            }
            val decoded = decode(options) ?: return null
            if (decoded.width <= 0 || decoded.height <= 0) {
                decoded.recycle()
                return null
            }
            val cropped = centerCropAdaptiveBitmap(decoded)
            if (cropped !== decoded) decoded.recycle()
            return cropped
        }

        internal fun renderMonogramBitmap(icon: ShortcutIcon.Monogram): Bitmap {
            val bitmap =
                Bitmap.createBitmap(
                    ADAPTIVE_ICON_SIZE_PX,
                    ADAPTIVE_ICON_SIZE_PX,
                    Bitmap.Config.ARGB_8888,
                )
            bitmap.eraseColor(icon.backgroundColor)
            val canvas = Canvas(bitmap)

            val label = formatMonogramText(icon.text)
            val paint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = icon.textColor
                    textAlign = Paint.Align.CENTER
                    textSize = MONOGRAM_TEXT_SIZE_PX
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                }
            val fm = paint.fontMetrics
            val centerX = ADAPTIVE_ICON_SIZE_PX / 2f
            val baselineY = ADAPTIVE_ICON_SIZE_PX / 2f - (fm.ascent + fm.descent) / 2f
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

        private fun centerCropAdaptiveBitmap(source: Bitmap): Bitmap {
            val size = ADAPTIVE_ICON_SIZE_PX
            val srcW = source.width
            val srcH = source.height
            if (srcW == size && srcH == size && source.config == Bitmap.Config.ARGB_8888) {
                return source
            }
            val cropSide = minOf(srcW, srcH)
            val left = (srcW - cropSide) / 2
            val top = (srcH - cropSide) / 2
            val srcRect = Rect(left, top, left + cropSide, top + cropSide)
            val dstRect = Rect(0, 0, size, size)
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(source, srcRect, dstRect, paint)
            return out
        }
    }
}
