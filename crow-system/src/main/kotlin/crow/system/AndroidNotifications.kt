package crow.system

import android.Manifest
import android.app.Notification as AndroidNotification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import crow.runtime.ProcessHost
import crow.runtime.onPermissionResult
import crow.signals.Read
import crow.signals.Signal
import crow.signals.effect
import crow.signals.externalSignal
import crow.signals.flush
import crow.signals.runWithOwner
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Android [Notifications] implementation backed by platform [NotificationManager] and
 * [CrowNotificationReceiver] (`SYSTEM.md` §1).
 *
 * Uses zero AndroidX dependencies and keeps no post-time state required to handle actions or clear
 * inline-reply spinners across process death.
 */
internal class AndroidNotifications(
    private val process: ProcessHost,
    private val context: Context,
) : Notifications, AutoCloseable {
    private val notificationManager: NotificationManager =
        checkNotNull(context.getSystemService(NotificationManager::class.java)) {
            "NotificationManager system service is unavailable"
        }

    private val registry = HandlerRegistry<ActionEvent, Unit>("notification action")
    private val mutationEpochs = ConcurrentHashMap<String, AtomicLong>()
    /** Shared with `SpecialAccess.Notifications` so the two can never drift (SYSTEM.md §5). */
    private val allowedSource: NotificationsAllowedSource = process.notificationsAllowedSource
    private val channelSignals = ConcurrentHashMap<String, Signal<Boolean>>()
    private val doNotDisturb: Signal<Boolean> = externalSignal(computeDoNotDisturb())
    private var blockStateReceiver: BroadcastReceiver? = null
    private var closed: Boolean = false

    override val enabled: Read<Boolean>
        get() = allowedSource.allowed

    override val isDoNotDisturb: Read<Boolean>
        get() = doNotDisturb

    init {
        registerBlockStateReceiver()

        if (!process.owner.isDisposed) {
            runWithOwner(process.owner) {
                // Refresh enablement when the app returns to the foreground (e.g., from system
                // Settings).
                effect({ process.isForeground.value }) { fg, prev ->
                    if (fg && prev != null) {
                        refreshAllEnabledStates()
                        doNotDisturb.value = computeDoNotDisturb()
                    }
                }

                // Refresh immediately when a runtime POST_NOTIFICATIONS permission dialog finishes.
                process.onPermissionResult { results ->
                    if (Manifest.permission.POST_NOTIFICATIONS in results) {
                        refreshAllEnabledStates()
                    }
                }
            }
        }
    }

    override fun channel(
        id: String,
        name: String,
        importance: Importance,
        description: String?,
    ) {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        require(name.isNotBlank()) { "Notification channel name must not be blank" }
        val channel =
            NotificationChannel(id, name, importance.toAndroidImportance()).apply {
                this.description = description
            }
        notificationManager.createNotificationChannel(channel)
        refreshChannelSignal(id)
    }

    override fun deleteChannel(id: String) {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        notificationManager.deleteNotificationChannel(id)
        refreshChannelSignal(id)
    }

    override fun channelEnabled(id: String): Read<Boolean> {
        require(id.isNotBlank()) { "Notification channel id must not be blank" }
        return channelSignals.computeIfAbsent(id) { externalSignal(computeChannelEnabled(id)) }
    }

    override fun onAction(name: String, handler: suspend (ActionEvent) -> Unit) {
        registry.register(name, handler)
    }

    override fun post(notification: Notification): Boolean {
        checkUserActionsRegisteredInDebug(notification, "notifications.post")

        val appAllowed = allowedSource.refresh()
        if (!appAllowed) {
            refreshTrackedChannels()
            SystemLog.warn(
                TAG,
                "Cannot post notification '${notification.id}': notifications are disabled or POST_NOTIFICATIONS is not granted.",
            )
            return false
        }

        val channelObj = notificationManager.getNotificationChannel(notification.channel)
        if (channelObj != null && channelObj.importance == NotificationManager.IMPORTANCE_NONE) {
            refreshChannelSignal(notification.channel)
            SystemLog.warn(
                TAG,
                "Cannot post notification '${notification.id}': channel '${notification.channel}' is blocked by the user.",
            )
            return false
        }

        val built = buildAndroidNotification(notification)
        return try {
            notificationManager.notify(notification.id, NOTIFICATION_INT_ID, built)
            bumpMutationEpoch(notification.id)
            true
        } catch (e: SecurityException) {
            refreshAllEnabledStates()
            SystemLog.warn(
                TAG,
                "Cannot post notification '${notification.id}': platform rejected notify() with SecurityException.",
                e,
            )
            false
        }
    }

    override fun cancel(id: String) {
        require(id.isNotBlank()) { "Notification id must not be blank" }
        notificationManager.cancel(id, NOTIFICATION_INT_ID)
        bumpMutationEpoch(id)
    }

    internal fun checkUserActionsRegisteredInDebug(notification: Notification, caller: String) {
        for (action in notification.actions) {
            checkPayloadSize(action.payload, label = "NotificationAction payload")
            if (action.open == null && action.handler != FOREGROUND_STOP_HANDLER) {
                registry.checkRegisteredInDebug(process, action.handler, caller)
            }
        }
    }

    internal suspend fun deliverAction(event: ActionEvent): DeliveryResult<Unit> {
        if (event.handler == FOREGROUND_STOP_HANDLER) {
            (process.get(ForegroundProcessKey) as? AndroidForeground)?.cancelTaskById(
                event.payload.toLongOrNull()
            )
            return DeliveryResult.Delivered(Unit)
        }
        return registry.deliver(event.handler, event)
    }

    internal fun mutationEpoch(notificationId: String): Long =
        mutationEpochs[notificationId]?.get() ?: 0L

    internal fun clearReplySpinner(
        notificationId: String,
        replyText: String?,
        isMessagingStyle: Boolean,
    ) {
        val active = runCatching { notificationManager.activeNotifications }.getOrNull() ?: return
        val match =
            active.firstOrNull { sbn ->
                sbn.tag == notificationId && sbn.id == NOTIFICATION_INT_ID
            } ?: return

        val recovered =
            runCatching {
                AndroidNotification.Builder.recoverBuilder(context, match.notification)
            }
                .onFailure { err ->
                    SystemLog.warn(
                        TAG,
                        "Failed to recover notification '$notificationId' while clearing inline-reply spinner.",
                        err,
                    )
                }
                .getOrNull() ?: return

        recovered.setOnlyAlertOnce(true)

        val template = match.notification.extras?.getString(AndroidNotification.EXTRA_TEMPLATE)
        val messaging =
            isMessagingStyle || template == AndroidNotification.MessagingStyle::class.java.name
        if (!messaging && replyText != null) {
            val existing =
                match.notification.extras?.getCharSequenceArray(
                    AndroidNotification.EXTRA_REMOTE_INPUT_HISTORY
                ) ?: emptyArray()
            val updated =
                Array<CharSequence>(minOf(existing.size + 1, MAX_REMOTE_INPUT_HISTORY)) { idx ->
                    if (idx == 0) replyText else existing[idx - 1]
                }
            recovered.setRemoteInputHistory(updated)
        }

        runCatching {
            notificationManager.notify(notificationId, NOTIFICATION_INT_ID, recovered.build())
        }
            .onFailure { err ->
                SystemLog.warn(
                    TAG,
                    "Failed to re-post recovered notification '$notificationId' to clear inline-reply spinner.",
                    err,
                )
            }
    }

    override fun close() {
        if (closed) return
        closed = true
        val receiver = blockStateReceiver ?: return
        blockStateReceiver = null
        runCatching { context.unregisterReceiver(receiver) }
    }

    private fun buildAndroidNotification(notification: Notification): AndroidNotification =
        buildPlatformNotification(
            context = context,
            notification = notification,
            isForegroundService = false,
            actionUriId = notification.id,
            sdkInt = Build.VERSION.SDK_INT,
        )

    internal fun resolveSmallIcon(overrideResId: Int?): Int =
        resolveSmallIcon(context, overrideResId)

    private fun registerBlockStateReceiver() {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> {
                            doNotDisturb.value = computeDoNotDisturb()
                            flush()
                        }
                        NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED -> {
                            refreshAllEnabledStates()
                            flush()
                        }
                        NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED -> {
                            val channelId =
                                intent.getStringExtra(
                                    NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID
                                )
                            if (channelId != null) {
                                refreshChannelSignal(channelId)
                            } else {
                                refreshTrackedChannels()
                            }
                            flush()
                        }
                    }
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
                if (Build.VERSION.SDK_INT >= 28) {
                    addAction(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED)
                    addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
                }
            }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, filter)
        }
        blockStateReceiver = receiver
    }

    private fun computeDoNotDisturb(): Boolean =
        runCatching { notificationManager.currentInterruptionFilter }
            .getOrDefault(NotificationManager.INTERRUPTION_FILTER_ALL)
            .let {
                it != NotificationManager.INTERRUPTION_FILTER_ALL &&
                    it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
            }

    private fun computeAppEnabled(): Boolean =
        NotificationsAllowedSource.queryAndroidAllowed(context)

    private fun computeChannelEnabled(id: String): Boolean {
        if (!computeAppEnabled()) return false
        val ch = notificationManager.getNotificationChannel(id) ?: return false
        return ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun refreshAllEnabledStates() {
        allowedSource.refresh()
        refreshTrackedChannels()
    }

    private fun refreshTrackedChannels() {
        for ((id, signal) in channelSignals) {
            signal.value = computeChannelEnabled(id)
        }
    }

    private fun refreshChannelSignal(id: String) {
        channelSignals[id]?.let { it.value = computeChannelEnabled(id) }
    }

    private fun bumpMutationEpoch(notificationId: String) {
        mutationEpochs.computeIfAbsent(notificationId) { AtomicLong(0L) }.incrementAndGet()
    }

    internal companion object {
        internal const val TAG: String = "CrowSystem"
        internal const val NOTIFICATION_INT_ID: Int = 0
        internal const val DEFAULT_ICON_NAME: String = "ic_notification"
        internal const val SELF_PERSON_NAME: String = "You"
        internal const val MAX_REMOTE_INPUT_HISTORY: Int = 5
        internal const val EXTRA_NOTIFICATION_TAP_TOKEN: String =
            "crow.system.NOTIFICATION_TAP_TOKEN"
        internal const val FOREGROUND_STOP_HANDLER: String = "crow.system.foreground.stop"

        internal fun buildPlatformNotification(
            context: Context,
            notification: Notification,
            isForegroundService: Boolean = false,
            actionUriId: String = notification.id,
            sdkInt: Int = Build.VERSION.SDK_INT,
        ): AndroidNotification {
            val builder =
                AndroidNotification.Builder(context, notification.channel)
                    .setSmallIcon(resolveSmallIcon(context, notification.smallIcon))
                    .setContentTitle(notification.title)
                    .setContentText(notification.text)
                    .setOnlyAlertOnce(notification.onlyAlertOnce)
                    .setAutoCancel(!isForegroundService && notification.onTap != null)

            if (isForegroundService) {
                builder.setOngoing(true)
                if (sdkInt >= Build.VERSION_CODES.S) {
                    builder.setForegroundServiceBehavior(
                        AndroidNotification.FOREGROUND_SERVICE_IMMEDIATE
                    )
                }
            }

            applyStyle(builder, notification)

            notification.shortcutId?.let { shortcutId ->
                builder.setShortcutId(shortcutId)
            }

            notification.onTap?.let { deepLink ->
                builder.setContentIntent(buildTapPendingIntent(context, notification.id, deepLink))
            }

            val isMessaging = notification.style is NotificationStyle.Messaging
            notification.actions.forEachIndexed { index, action ->
                builder.addAction(
                    buildAction(
                        context = context,
                        notificationId = notification.id,
                        actionUriId = actionUriId,
                        index = index,
                        action = action,
                        isMessagingStyle = isMessaging,
                    )
                )
            }

            return builder.build()
        }

        private fun applyStyle(builder: AndroidNotification.Builder, notification: Notification) {
            when (val style = notification.style) {
                NotificationStyle.Default -> Unit
                is NotificationStyle.BigText -> {
                    builder.setStyle(
                        AndroidNotification.BigTextStyle().bigText(style.text ?: notification.text)
                    )
                }
                is NotificationStyle.Progress -> {
                    builder.setProgress(style.max, style.current, style.indeterminate)
                }
                is NotificationStyle.Messaging -> {
                    builder.setStyle(buildMessagingStyle(style))
                }
            }
        }

        private fun buildMessagingStyle(
            style: NotificationStyle.Messaging
        ): AndroidNotification.MessagingStyle {
            return if (Build.VERSION.SDK_INT >= 28) {
                val self = Person.Builder().setName(SELF_PERSON_NAME).build()
                val messagingStyle = AndroidNotification.MessagingStyle(self)
                for (message in style.messages) {
                    val senderPerson: Person? =
                        message.sender?.let { name ->
                            Person.Builder().setName(name).build()
                        }
                    messagingStyle.addMessage(
                        AndroidNotification.MessagingStyle.Message(
                            message.text,
                            message.time,
                            senderPerson,
                        )
                    )
                }
                messagingStyle
            } else {
                @Suppress(
                    "DEPRECATION"
                ) // Required for API 26-27 before android.app.Person (API 28).
                val messagingStyle = AndroidNotification.MessagingStyle(SELF_PERSON_NAME)
                for (message in style.messages) {
                    @Suppress("DEPRECATION")
                    messagingStyle.addMessage(
                        AndroidNotification.MessagingStyle.Message(
                            message.text,
                            message.time,
                            message.sender,
                        )
                    )
                }
                messagingStyle
            }
        }

        private fun buildTapPendingIntent(
            context: Context,
            notificationId: String,
            deepLink: String,
        ): PendingIntent = buildOpenPendingIntent(context, notificationId, deepLink)

        /** Opens [deepLink] in the launcher activity; [key] keeps each tap target's request code apart. */
        private fun buildOpenPendingIntent(
            context: Context,
            key: String,
            deepLink: String,
        ): PendingIntent {
            val intent =
                Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).apply {
                    val launchComponent =
                        context.packageManager
                            .getLaunchIntentForPackage(context.packageName)
                            ?.component
                    if (launchComponent != null) {
                        component = launchComponent
                    } else {
                        setPackage(context.packageName)
                    }
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_NOTIFICATION_TAP_TOKEN, UUID.randomUUID().toString())
                }
            return PendingIntent.getActivity(
                context,
                key.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        private fun buildAction(
            context: Context,
            notificationId: String,
            actionUriId: String,
            index: Int,
            action: NotificationAction,
            isMessagingStyle: Boolean,
        ): AndroidNotification.Action {
            if (action.open != null) {
                return AndroidNotification.Action.Builder(
                        null as Icon?,
                        action.label,
                        buildOpenPendingIntent(context, "$notificationId#$index", action.open),
                    )
                    .requireUnlocked(action.requireUnlocked)
                    .build()
            }
            val isReply = action.reply != null
            val intent =
                Intent(context, CrowNotificationReceiver::class.java).apply {
                    this.action = CrowNotificationReceiver.ACTION_NOTIFICATION_ACTION
                    data = buildActionUri(actionUriId, index)
                    putExtra(CrowNotificationReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                    putExtra(CrowNotificationReceiver.EXTRA_HANDLER_NAME, action.handler)
                    putExtra(CrowNotificationReceiver.EXTRA_PAYLOAD, action.payload)
                    putExtra(CrowNotificationReceiver.EXTRA_IS_REPLY, isReply)
                    putExtra(CrowNotificationReceiver.EXTRA_IS_MESSAGING, isMessagingStyle)
                    // Android 12+ asks for the unlock itself (below); older versions refuse in the
                    // receiver.
                    if (action.requireUnlocked && Build.VERSION.SDK_INT < 31) {
                        putExtra(CrowNotificationReceiver.EXTRA_REQUIRE_UNLOCKED, true)
                    }
                }
            val flags =
                if (isReply) {
                    if (Build.VERSION.SDK_INT >= 31) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                }
            val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
            val actionBuilder =
                AndroidNotification.Action.Builder(
                    null as Icon?,
                    action.label,
                    pendingIntent,
                )
            if (action.reply != null) {
                val remoteInput =
                    RemoteInput.Builder(CrowNotificationReceiver.REMOTE_INPUT_KEY)
                        .setLabel(action.reply.label)
                        .build()
                actionBuilder.addRemoteInput(remoteInput)
            }
            return actionBuilder.requireUnlocked(action.requireUnlocked).build()
        }

        private fun AndroidNotification.Action.Builder.requireUnlocked(
            required: Boolean
        ): AndroidNotification.Action.Builder {
            if (required && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
            return this
        }

        internal fun resolveSmallIcon(context: Context, overrideResId: Int?): Int {
            if (overrideResId != null) return overrideResId
            val appNotifIcon = runCatching {
                context.resources.getIdentifier(DEFAULT_ICON_NAME, "drawable", context.packageName)
            }
                .getOrDefault(0)
            if (appNotifIcon != 0) return appNotifIcon
            val launcherIcon = context.applicationInfo?.icon ?: 0
            if (launcherIcon != 0) return launcherIcon
            return android.R.drawable.sym_def_app_icon
        }

        internal fun buildActionUri(notificationId: String, index: Int): Uri =
            Uri.Builder()
                .scheme("crow-notif")
                .authority("action")
                .appendPath(notificationId)
                .appendPath(index.toString())
                .build()

        internal fun Importance.toAndroidImportance(): Int =
            when (this) {
                Importance.Min -> NotificationManager.IMPORTANCE_MIN
                Importance.Low -> NotificationManager.IMPORTANCE_LOW
                Importance.Default -> NotificationManager.IMPORTANCE_DEFAULT
                Importance.High -> NotificationManager.IMPORTANCE_HIGH
            }
    }
}
