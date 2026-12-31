package crow.raven

import android.net.Uri
import crow.agent.AgentHome
import crow.agent.AgentIdentity
import crow.agent.Capability
import crow.agent.CapabilityGrantState
import crow.lens.LensTheme
import crow.motion.Spring
import crow.raven.chrome.lens
import crow.raven.chrome.resolveAccent
import crow.raven.conversation.AttachedScreenContext
import crow.raven.conversation.AttachedShareContext
import crow.raven.conversation.AttachedSharedImage
import crow.raven.conversation.ComposerFocusRequest
import crow.raven.conversation.ConversationScreen
import crow.raven.conversation.MessageFocusRequest
import crow.raven.conversation.ShareAttachments
import crow.raven.data.BackendMode
import crow.raven.data.ChatSettings
import crow.raven.data.MediaItem
import crow.raven.data.MessageRole
import crow.raven.data.MessageStatus
import crow.raven.data.ThemeMode
import crow.raven.media.ImageViewer
import crow.raven.media.MediaScreen
import crow.raven.media.PhotoViewer
import crow.raven.models.ModelPickerScreen
import crow.raven.notify.ApprovalFocusRequest
import crow.raven.notify.RavenDeepLink
import crow.raven.notify.RavenShortcuts
import crow.raven.notify.parseRavenDeepLink
import crow.raven.notify.requestNotificationPermissionIfNeeded
import crow.raven.ravens.AboutYouScreen
import crow.raven.ravens.OnboardingScreen
import crow.raven.ravens.RavenDraft
import crow.raven.ravens.RavenEditorScreen
import crow.raven.ravens.RavenStarter
import crow.raven.ravens.Ravens
import crow.raven.ravens.RavensScreen
import crow.raven.safety.ActivityLogScreen
import crow.raven.safety.NotificationAccessScreen
import crow.raven.safety.PermissionsMatrixScreen
import crow.raven.safety.VaultItemEditorScreen
import crow.raven.safety.VaultScreen
import crow.raven.settings.SettingsPage
import crow.raven.settings.SettingsPageScreen
import crow.raven.settings.SettingsScreen
import crow.runtime.AppHost
import crow.runtime.BackStack
import crow.runtime.CrowApp
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.ProcessHost
import crow.runtime.ResultRoute
import crow.runtime.Ui
import crow.runtime.savedState
import crow.runtime.currentEntry
import crow.runtime.onBack
import crow.signals.Read
import crow.signals.currentCoroutineScope
import crow.signals.derived
import crow.signals.effect
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.signals.signal
import crow.signals.untrack
import crow.system.IncomingShare
import crow.system.shares
import crow.ui.ActivityContracts
import crow.ui.Box
import crow.ui.CupertinoSlideTransition
import crow.ui.GestureZone
import crow.ui.HorizontalPager
import crow.ui.Modifier
import crow.ui.NavGesture
import crow.ui.Orientation
import crow.ui.PagerState
import crow.ui.SettlePolicy
import crow.ui.SpatialNavTransition
import crow.ui.SystemBars
import crow.ui.activityResult
import crow.ui.appContext
import crow.ui.fillMaxSize
import crow.ui.focusController
import crow.ui.interactiveNavGesture
import crow.ui.spatialTransition
import crow.ui.systemDarkTheme
import crow.ui.wallpaperColor
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Top-level navigation destinations in Raven. */
public sealed interface ChatRoute {
    /** The three-page home: ravens, the open raven's conversation, media. */
    public data object Home : ChatRoute

    /** Makes a raven ([ravenId] `null`) or edits one. */
    public data class EditRaven(val ravenId: String?) : ChatRoute

    /** `USER.md`: what every raven knows about the person. */
    public data object AboutYou : ChatRoute

    public data object Settings : ChatRoute

    /** One of Settings' pages. */
    public data class SettingsSection(val page: SettingsPage) : ChatRoute

    /** Every OpenRouter model, to pick the one replies use. */
    public data object Models : ChatRoute

    /**
     * The model for one raven, picked from the editor: finishes with a model id, or `""` to follow
     * Settings' model. [current] is the raven's choice so far, in the same form.
     */
    public data class RavenModel(val current: String) : ChatRoute, ResultRoute<String>

    /** A generated image full screen (from a chat or the Media page). */
    public data class Viewer(val mediaId: String) : ChatRoute

    /** A photo the person sent, full screen: [path] is its file. */
    public data class Photo(val path: String) : ChatRoute

    /** "Who can do what": per-raven capability switches, optionally focused on [ravenId]. */
    public data class Permissions(val ravenId: String? = null) : ChatRoute

    /** Durable activity log across all ravens, or filtered to [ravenId]. */
    public data class ActivityLog(val ravenId: String? = null) : ChatRoute

    /** Encrypted Vault management screen (`SecureWindow`, `RAVEN-R7.md` §§6, 8). */
    public data object Vault : ChatRoute

    /** Creates (`itemId == null`) or edits one encrypted vault item (`SecureWindow`). */
    public data class VaultEditor(val itemId: String? = null) : ChatRoute

    /** Settings → Safety → Notification access allow-list and retention controls (`RAVEN-R8.md` §3). */
    public data object NotificationAccess : ChatRoute
}

/** A picture full screen: it flies open from its thumbnail and back ([ViewerTransition]). */
private val ChatRoute?.isPicture: Boolean
    get() = this is ChatRoute.Viewer || this is ChatRoute.Photo

/**
 * The image viewer's transition, Photos-style: the image flies between its thumbnail and the screen
 * while the viewer's black backdrop and controls fade over the chat, which stays drawn below.
 * Dragging down anywhere carries the image with the finger, shrinking it as the backdrop clears;
 * letting go flies it home, or puts it back if the drag was short.
 */
internal val ViewerTransition: SpatialNavTransition =
    spatialTransition(
        visibleDepth = 2,
        spring = Spring(380.milliseconds),
        gesture = NavGesture.Drag(Orientation.Vertical, zone = GestureZone.FullScreen),
        // A short pull or a flick dismisses, as in Photos.
        settle = SettlePolicy(distanceThreshold = 0.15f, velocityThresholdDpPerSec = 300f),
        sharedFollowsDrag = true,
    ) { pose ->
        // Under a finger the backdrop clears quickly, so the chat shows while the image is held;
        // opening and closing fade it across the whole flight.
        val rate = if (pose.gestureEvent != null) 3f else 1f
        if (pose.depth < 0f) alpha = (1f + pose.depth * rate).coerceIn(0f, 1f)
    }

/** Pages of the home pager. The app opens on [CHAT]. */
internal object HomePage {
    const val RAVENS: Int = 0
    const val CHAT: Int = 1
    const val MEDIA: Int = 2
    const val COUNT: Int = 3
}

/** Generated zero-boilerplate Android entry point for **Raven** (`crow.raven`). */
@CrowApp(label = "RavenAI")
@Ui
public fun RavenApp(@Once graph: RavenGraph) {
    RavenRoot(graph)
}

/** Raven's UI for [graph]: the real one, or one built with fakes in tests and previews. */
@Ui
public fun RavenRoot(
    @Once graph: RavenGraph,
    @Once initialRoute: ChatRoute = ChatRoute.Home,
) {
    val stack = BackStack<ChatRoute>(initialRoute)
    // Owned by the root: a delayed step can't outlive it.
    val scope = currentCoroutineScope()
    // Owned here, not by HomePager, so the viewer's Open thread can bring the chat page forward.
    val pager = PagerState(initialPage = HomePage.CHAT, pageCount = HomePage.COUNT)

    val settings = graph.settings
    val conversation = graph.conversation
    val ravens = graph.ravens
    val assistantRelay = graph.assistantRelay
    val processHost = LocalProcessHost.current
    val appHost = LocalAppHost.current
    val approvalFocus = signal<ApprovalFocusRequest?>(null)
    var approvalFocusSeq = 0L
    val composerFocus = signal<ComposerFocusRequest?>(null)
    var composerFocusSeq = 0L
    val attachedScreen = signal<AttachedScreenContext?>(null)
    val attachedShare = signal<AttachedShareContext?>(null)
    var assistSeq = 0L
    var assistScopeJob: Job? = null
    var scopeGuardJob: Job? = null
    var shareSeq = 0L
    var shareStageJob: Job? = null
    val context = appContext()
    val preparingPhotos = signal(0)

    fun clearAndDeleteAttachedShare() {
        shareSeq++
        shareStageJob?.cancel()
        shareStageJob = null
        preparingPhotos.value = 0
        val previous = attachedShare.peek()
        attachedShare.value = null
        if (previous != null) {
            ShareAttachments.deleteStagedFiles(previous.images)
        }
    }

    fun dismissShareText() {
        val current = attachedShare.peek() ?: return
        attachedShare.value = current.withoutText()
    }

    fun dismissShareImage(workspaceRelativePath: String) {
        val current = attachedShare.peek() ?: return
        val removed = current.images.firstOrNull { it.workspaceRelativePath == workspaceRelativePath }
        if (removed != null) {
            ShareAttachments.deleteStagedFile(removed)
        }
        attachedShare.value = current.withoutImage(workspaceRelativePath)
    }

    // The raven whose composer asked for photos. Saved, so photos picked while Android closed the app
    // behind the picker still reach it.
    val photosFor = savedState("raven.photosFor", "")

    /** Adds the pictures picked for [photosFor] to what's already waiting above its composer. */
    fun addPickedPhotos(uris: List<Uri>) {
        val ravenId = photosFor.peek()
        if (uris.isEmpty() || ravens.list.peek().none { it.id == ravenId }) return
        val conversationId = Ravens.conversationId(ravenId)
        if (attachedShare.peek()?.conversationId != conversationId) clearAndDeleteAttachedShare()
        val room = ShareAttachments.MAX_IMAGES - attachedShare.peek()?.images.orEmpty().size
        val picked = uris.take(room)
        if (picked.isEmpty()) return
        // Whether the raven's model can see them is in this list.
        graph.models.refreshIfStale()
        val seq = shareSeq
        preparingPhotos.value = picked.size
        shareStageJob =
            scope.launch {
                val staged =
                    ShareAttachments.stagePicked(context.contentResolver, picked, ravens.directory.home(ravenId))
                if (seq != shareSeq || ravens.list.peek().none { it.id == ravenId }) {
                    ShareAttachments.deleteStagedFiles(staged)
                    return@launch
                }
                preparingPhotos.value = 0
                if (staged.isEmpty()) return@launch
                val waiting = attachedShare.peek()
                attachedShare.value =
                    waiting?.copy(images = waiting.images + staged)
                        ?: AttachedShareContext(
                            shareId = UUID.randomUUID().toString(),
                            conversationId = conversationId,
                            images = staged,
                        )
            }
    }
    val pickPhotos =
        activityResult(
            "raven.photos",
            ActivityContracts.PickImages(ShareAttachments.MAX_IMAGES),
            onResult = ::addPickedPhotos,
        )

    fun handleIncomingShare(share: IncomingShare) {
        val targetRavenId =
            share.shortcutId
                ?.takeIf { it.startsWith(RavenShortcuts.SHORTCUT_ID_PREFIX) }
                ?.removePrefix(RavenShortcuts.SHORTCUT_ID_PREFIX)
                ?.takeIf { id -> ravens.list.peek().any { it.id == id } }
                ?: ravens.primary()?.id
        if (targetRavenId == null) {
            share.release()
            return
        }
        val targetConvId = Ravens.conversationId(targetRavenId)
        untrack {
            while (stack.canPop) stack.pop()
            if (stack.top.route != ChatRoute.Home) {
                stack.replace(ChatRoute.Home)
            }
        }
        openRaven(graph, targetRavenId)
        pager.scrollToPage(HomePage.CHAT)
        composerFocus.value =
            ComposerFocusRequest(
                conversationId = targetConvId,
                sequence = ++composerFocusSeq,
            )

        clearAndDeleteAttachedShare()
        val seq = shareSeq
        val filterMode = settings.sensitiveFilterMode()
        val prepared = ShareAttachments.prepareText(share, filterMode = filterMode)
        val acceptedImages = ShareAttachments.acceptedImageStreams(share.streams)
        if (acceptedImages.isEmpty()) {
            share.release()
            if (prepared.hasContent) {
                attachedShare.value =
                    AttachedShareContext(
                        shareId = share.id,
                        conversationId = targetConvId,
                        subject = prepared.subject,
                        url = prepared.url,
                        text = prepared.text,
                        truncated = prepared.truncated,
                        images = emptyList(),
                        hiddenItems = prepared.hiddenItems,
                        urlHost = prepared.urlHost,
                    )
            }
            return
        }

        val home = ravens.directory.home(targetRavenId)
        shareStageJob =
            scope.launch {
                var staged: List<AttachedSharedImage> = emptyList()
                try {
                    staged =
                        ShareAttachments.stageImages(
                            streams = acceptedImages,
                            home = home,
                            filterMode = filterMode,
                        )
                } finally {
                    share.release()
                }
                if (seq != shareSeq || ravens.list.peek().none { it.id == targetRavenId }) {
                    ShareAttachments.deleteStagedFiles(staged)
                    return@launch
                }
                val next =
                    AttachedShareContext(
                        shareId = share.id,
                        conversationId = targetConvId,
                        subject = prepared.subject,
                        url = prepared.url,
                        text = prepared.text,
                        truncated = prepared.truncated,
                        images = staged,
                        hiddenItems = prepared.hiddenItems,
                        urlHost = prepared.urlHost,
                    )
                if (next.hasContent) {
                    attachedShare.value = next
                }
            }
    }

    onCleanup {
        assistScopeJob?.cancel()
        scopeGuardJob?.cancel()
        clearAndDeleteAttachedShare()
    }

    // Incoming shares (`ACTION_SEND` / `ACTION_SEND_MULTIPLE` / Direct Share) attach once
    // onboarding has created the primary raven (`SHARE-TARGETS.md` §7, §10 decision 4): until
    // then, `ProcessHost.shares` holds at most one share and delivers it as soon as onboarding
    // finishes (cleaning up on supersede, process close, or 24h retention).
    effect({ ravens.primary() != null }) { hasPrimary, _ ->
        if (hasPrimary) {
            val unsub = processHost?.shares?.onShare { share -> handleIncomingShare(share) }
            if (unsub != null) onCleanup(unsub)
        }
    }
    // Dropping a raven clears any unsubmitted share targeting it and deletes staged files.
    effect({ ravens.list.value }) { profiles, _ ->
        val current = attachedShare.peek() ?: return@effect
        val targetId = Ravens.ravenIdOf(current.conversationId) ?: return@effect
        if (profiles.none { it.id == targetId }) {
            clearAndDeleteAttachedShare()
        }
    }

    // Notification, assistant, and external deep links (`raven://agent/<id>`,
    // `raven://agent/<id>/approval/<aprId>`, `raven://assistant?token=<id>`), ignoring unknown
    // ids or tokens safely (`RAVEN-R6.md` §5, `RAVEN-R8.md` §§4.2–4.3).
    appHost?.onDeepLink { uri ->
        when (val link = parseRavenDeepLink(uri)) {
            null -> return@onDeepLink
            is RavenDeepLink.Agent,
            is RavenDeepLink.Approval -> {
                val ravenId =
                    when (link) {
                        is RavenDeepLink.Agent -> link.ravenId
                        is RavenDeepLink.Approval -> link.ravenId
                    }
                if (ravens.list.peek().none { it.id == ravenId }) return@onDeepLink
                untrack {
                    while (stack.canPop) stack.pop()
                    if (stack.top.route != ChatRoute.Home) {
                        stack.replace(ChatRoute.Home)
                    }
                }
                openRaven(graph, ravenId)
                pager.scrollToPage(HomePage.CHAT)
                if (link is RavenDeepLink.Approval) {
                    approvalFocus.value =
                        ApprovalFocusRequest(
                            conversationId = Ravens.conversationId(ravenId),
                            approvalId = link.approvalId,
                            sequence = ++approvalFocusSeq,
                        )
                }
            }
            is RavenDeepLink.Assistant -> {
                val primary = ravens.primary()
                if (primary == null) {
                    assistantRelay.discard()
                    return@onDeepLink
                }
                val primaryConvId = Ravens.conversationId(primary.id)
                untrack {
                    while (stack.canPop) stack.pop()
                    if (stack.top.route != ChatRoute.Home) {
                        stack.replace(ChatRoute.Home)
                    }
                }
                openRaven(graph, primary.id)
                pager.scrollToPage(HomePage.CHAT)
                composerFocus.value =
                    ComposerFocusRequest(
                        conversationId = primaryConvId,
                        sequence = ++composerFocusSeq,
                    )

                val seq = ++assistSeq
                assistScopeJob?.cancel()
                assistScopeJob = null
                attachedScreen.value = null

                val token = link.token
                if (!settings.includeScreenText.peek() || token == null) {
                    assistantRelay.discard()
                    return@onDeepLink
                }
                // Consume synchronously so single-use tokens can never be replayed.
                val snapshot = assistantRelay.consume(token) ?: return@onDeepLink
                assistScopeJob =
                    scope.launch {
                        val scopes = graph.reactiveScopes.loadAgent(primary.id)
                        if (seq != assistSeq) return@launch
                        if (
                            !settings.includeScreenText.peek() ||
                                scopes[Capability.ScreenContext] == CapabilityGrantState.Denied
                        ) {
                            assistantRelay.discard()
                            attachedScreen.value = null
                            return@launch
                        }
                        attachedScreen.value =
                            AttachedScreenContext(
                                token = token,
                                conversationId = primaryConvId,
                                snapshot = snapshot,
                            )
                    }
            }
            RavenDeepLink.NewMessage -> {
                val primary = ravens.primary() ?: return@onDeepLink
                untrack {
                    while (stack.canPop) stack.pop()
                    if (stack.top.route != ChatRoute.Home) {
                        stack.replace(ChatRoute.Home)
                    }
                }
                openRaven(graph, primary.id)
                pager.scrollToPage(HomePage.CHAT)
                composerFocus.value =
                    ComposerFocusRequest(
                        conversationId = Ravens.conversationId(primary.id),
                        sequence = ++composerFocusSeq,
                    )
            }
            RavenDeepLink.Ravens -> {
                if (ravens.primary() == null) return@onDeepLink
                untrack {
                    while (stack.canPop) stack.pop()
                    if (stack.top.route != ChatRoute.Home) {
                        stack.replace(ChatRoute.Home)
                    }
                }
                pager.scrollToPage(HomePage.RAVENS)
            }
        }
    }
    // Turning screen text off immediately drops any pending chip and discards buffered relay text.
    effect({ settings.includeScreenText.value }) { enabled, _ ->
        if (!enabled) {
            assistSeq++
            assistScopeJob?.cancel()
            assistScopeJob = null
            assistantRelay.discard()
            attachedScreen.value = null
        }
    }
    // Revoking Primary's ScreenContext scope drops any pending chip and discards buffered text.
    effect({ graph.reactiveScopes.version.value }) { _, _ ->
        val current = attachedScreen.peek() ?: return@effect
        val primary = ravens.primary() ?: return@effect
        if (current.conversationId != Ravens.conversationId(primary.id)) return@effect
        scopeGuardJob?.cancel()
        scopeGuardJob =
            scope.launch {
                val scopes = graph.reactiveScopes.loadAgent(primary.id)
                if (scopes[Capability.ScreenContext] == CapabilityGrantState.Denied) {
                    assistantRelay.discard()
                    if (attachedScreen.peek()?.token == current.token) {
                        attachedScreen.value = null
                    }
                }
            }
    }
    // Ask for notifications once, after a raven's first new reply: the person has seen what it does,
    // and the dialog doesn't cover the reply being written (`RAVEN-R6.md` §5).
    val finishedReply = derived {
        val last = conversation.messages.value.lastOrNull()
        val done = last?.role == MessageRole.Assistant && last.status.value == MessageStatus.Complete
        conversation.activeConversationId.value to last?.id?.takeIf { done }
    }
    renderEffect({ finishedReply.value }) { (openConv, reply), previous ->
        val isNew = previous?.first == openConv && previous?.second != reply
        if (isNew && reply != null && openConv != null && Ravens.ravenIdOf(openConv) != null) {
            requestNotificationPermissionIfNeeded(
                appHost = appHost,
                process = processHost,
                settings = settings,
                firstRunOnly = true,
            )
        }
    }
    // Debug-only deep link (`raven-debug://run?backend=fake&prompt=...`) for automated device
    // kill/force-stop verification scripts; completely disabled in release builds.
    registerDebugDeepLink(processHost, appHost, graph)
    // The open raven's conversation shows whenever no other is open: at launch, right after
    // onboarding, and after the open chat or raven is deleted.
    effect({ ravens.selectedId.value to (conversation.activeConversationId.value == null) }) {
        (id, none),
        _ ->
        if (id != null && none) conversation.open(Ravens.conversationId(id))
    }
    val newRaven = RavenDraft()
    val firstColor = signal(AgentHome.DEFAULT_COLOR)
    val systemDark = systemDarkTheme()
    val dark = derived {
        when (settings.theme.value) {
            ThemeMode.System -> systemDark.value
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
        }
    }
    SystemBars(darkIcons = !dark.value)

    val wallpaper = wallpaperColor()
    RavenTheme(
        settings,
        dark = dark.value,
        wallpaper = wallpaper.value,
        color = ravens.selected()?.identity?.color ?: firstColor.value,
    ) {
        // Drag a pushed screen back from anywhere, iOS-style. An edge-only zone never fires on
        // Android 13 with gesture navigation: the system claims the edge for its own back. Only
        // pushed screens get it: on Home it would capture the pager's own swipes.
        val navTransition =
            CupertinoSlideTransition(
                gesture =
                    NavGesture.Drag(
                        orientation = Orientation.Horizontal,
                        zone = GestureZone.FullScreen,
                        cooperateWithScroll = true,
                    )
            )
        // Until onboarding has made the primary raven there's nothing else to show.
        if (ravens.primary() == null) {
            OnboardingScreen(ravens, color = firstColor)
        } else
            Box(Modifier.fillMaxSize()) {
                NavHost(
                    stack = stack,
                    transition = navTransition,
                    transitionFor = { from, to ->
                        if (from.isPicture || to.isPicture) ViewerTransition
                        else null
                    },
                ) { route ->
                    when (route) {
                        ChatRoute.Home ->
                            HomePager(
                                graph = graph,
                                pager = pager,
                                approvalFocus = approvalFocus,
                                composerFocus = composerFocus,
                                screenAttachment = attachedScreen,
                                onClearScreenAttachment = { attachedScreen.value = null },
                                shareAttachment = attachedShare,
                                onDismissShareText = ::dismissShareText,
                                onDismissShareImage = ::dismissShareImage,
                                onConsumeShareAttachment = { attachedShare.value = null },
                                onAddPhotos = {
                                    val open = conversation.activeConversationId.peek()?.let(Ravens::ravenIdOf)
                                    if (open != null) {
                                        photosFor.value = open
                                        pickPhotos(Unit)
                                    }
                                },
                                preparingPhotos = preparingPhotos,
                                onOpenPhoto = { file -> stack.push(ChatRoute.Photo(file.path)) },
                                onOpenSettings = { stack.push(ChatRoute.Settings) },
                                onOpenSettingsPage = { page -> stack.push(ChatRoute.SettingsSection(page)) },
                                onOpenImage = { item -> stack.push(ChatRoute.Viewer(item.id)) },
                                onEditRaven = { id -> stack.push(ChatRoute.EditRaven(id)) },
                                onNewRaven = { starter ->
                                    if (starter != null) newRaven.fill(starter)
                                    stack.push(ChatRoute.EditRaven(null))
                                },
                                onAboutYou = { stack.push(ChatRoute.AboutYou) },
                            )
                        is ChatRoute.EditRaven -> {
                            val existing =
                                route.ravenId?.let { ravens.list.peek().firstOrNull { r -> r.id == it } }
                            // "" follows Settings' model; the editor saves it as no model at all.
                            val model = signal(existing?.model.orEmpty())
                            val pickModel = stack.resultLauncher<String> { id -> if (id != null) model.value = id }
                            val draft = if (existing == null) newRaven else RavenDraft(existing)
                            // The raven being edited, in its own color as that's picked.
                            RavenTheme(
                                settings,
                                dark = dark.value,
                                wallpaper = wallpaper.value,
                                color = draft.color.value,
                            ) {
                                Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                    RavenEditorScreen(
                                        ravens = ravens,
                                        existing = existing,
                                        models = graph.models,
                                        settings = settings,
                                        appModel = settings.modelId,
                                        model = model,
                                        draft = draft,
                                        timers = existing?.let { graph.timers.timers(it.id) },
                                        onCancelTimer = { timerId ->
                                            if (existing != null) graph.timers.cancel(existing.id, timerId)
                                        },
                                        onResumeTimer = { timerId ->
                                            if (existing != null) graph.timers.resume(existing.id, timerId)
                                        },
                                        reactiveScopes = graph.reactiveScopes,
                                        onOpenPermissions = { id -> stack.push(ChatRoute.Permissions(id)) },
                                        onPickModel = { pickModel.launch(ChatRoute.RavenModel(model.peek())) },
                                        onBack = { stack.pop() },
                                        onCreated = { raven ->
                                            stack.pop()
                                            openRaven(graph, raven.id)
                                            pager.scrollToPage(HomePage.CHAT)
                                        },
                                        onDelete = { raven ->
                                            stack.pop()
                                            deleteRaven(graph, raven.id)
                                        },
                                    )
                                }
                            }
                        }
                        ChatRoute.AboutYou ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                AboutYouScreen(ravens = ravens, onBack = { stack.pop() })
                            }
                        ChatRoute.Settings ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                SettingsScreen(
                                    settings = settings,
                                    keys = graph.keys,
                                    models = graph.models,
                                    onOpen = { page -> stack.push(ChatRoute.SettingsSection(page)) },
                                    onBack = { stack.pop() },
                                )
                            }
                        is ChatRoute.SettingsSection ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                SettingsPageScreen(
                                    page = route.page,
                                    settings = settings,
                                    keys = graph.keys,
                                    connector = graph.connector,
                                    models = graph.models,
                                    ravens = ravens,
                                    reactiveScopes = graph.reactiveScopes,
                                    onOpenModels = { stack.push(ChatRoute.Models) },
                                    onOpenPermissions = { stack.push(ChatRoute.Permissions(null)) },
                                    onOpenVault = { stack.push(ChatRoute.Vault) },
                                    onOpenNotificationAccess = { stack.push(ChatRoute.NotificationAccess) },
                                    onBack = { stack.pop() },
                                )
                            }
                        is ChatRoute.Permissions ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                PermissionsMatrixScreen(
                                    ravens = ravens,
                                    reactiveScopes = graph.reactiveScopes,
                                    reactiveVault = graph.reactiveVault,
                                    initialRavenId = route.ravenId,
                                    onOpenActivity = { id -> stack.push(ChatRoute.ActivityLog(id)) },
                                    onOpenVault = { stack.push(ChatRoute.Vault) },
                                    onBack = { stack.pop() },
                                )
                            }
                        is ChatRoute.ActivityLog ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                ActivityLogScreen(
                                    ravens = ravens,
                                    host = graph.ravenReplies.host,
                                    reactiveVault = graph.reactiveVault,
                                    ravenId = route.ravenId,
                                    onBack = { stack.pop() },
                                )
                            }
                        ChatRoute.Vault ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                VaultScreen(
                                    ravens = ravens,
                                    reactiveVault = graph.reactiveVault,
                                    clipboard = graph.sensitiveClipboard,
                                    onAddItem = { stack.push(ChatRoute.VaultEditor(null)) },
                                    onEditItem = { id -> stack.push(ChatRoute.VaultEditor(id)) },
                                    onBack = { stack.pop() },
                                )
                            }
                        is ChatRoute.VaultEditor ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                VaultItemEditorScreen(
                                    ravens = ravens,
                                    reactiveVault = graph.reactiveVault,
                                    existingId = route.itemId,
                                    onSaved = { stack.pop() },
                                    onBack = { stack.pop() },
                                )
                            }
                        ChatRoute.NotificationAccess ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                NotificationAccessScreen(
                                    access = graph.notificationAccess,
                                    onBack = { stack.pop() },
                                )
                            }
                        ChatRoute.Models ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                ModelPickerScreen(
                                    catalog = graph.models,
                                    selected = settings.modelId,
                                    onPick = { id ->
                                        settings.modelId.value = id
                                        stack.pop()
                                    },
                                    onBack = { stack.pop() },
                                )
                            }
                        is ChatRoute.RavenModel ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                                val entry = currentEntry()
                                ModelPickerScreen(
                                    catalog = graph.models,
                                    selected = signal(route.current),
                                    onPick = { id -> entry.finish(id) },
                                    onBack = { stack.pop() },
                                    appDefault = settings.modelId,
                                )
                            }
                        is ChatRoute.Photo ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(ViewerTransition)) {
                                // On black whatever the app's theme, so its buttons are dark glass.
                                RavenTheme(settings, dark = true, wallpaper.value, firstColor.value) {
                                    PhotoViewer(file = File(route.path), onClose = { stack.pop() })
                                }
                            }
                        is ChatRoute.Viewer ->
                            Box(Modifier.fillMaxSize().interactiveNavGesture(ViewerTransition)) {
                                RavenTheme(settings, dark = true, wallpaper.value, firstColor.value) {
                                    ImageViewer(
                                        item =
                                            graph.images.media.items.peek().firstOrNull {
                                                it.id == route.mediaId
                                            },
                                        onClose = { stack.pop() },
                                        onOpenThread = { item ->
                                            // Show the chat under the viewer first and close it once the
                                            // chat has laid the image out: it flies into its bubble.
                                            conversation.open(item.threadId)
                                            pager.scrollToPage(HomePage.CHAT)
                                            scope.launch {
                                                delay(OPEN_THREAD_SETTLE_MS)
                                                stack.pop()
                                            }
                                        },
                                    )
                                }
                            }
                    }
                }
            }
    }
}

/** Opens raven [ravenId]'s conversation. */
internal fun openRaven(graph: RavenGraph, ravenId: String) {
    graph.ravens.selectedId.value = ravenId
    graph.conversation.open(Ravens.conversationId(ravenId))
}

/**
 * Deletes raven [ravenId] with its files, conversation and images, together, so a later raven given
 * the same id never inherits them. If it was open, the selection moves to the primary and the
 * conversation closes; [RavenRoot]'s effect then opens the primary's.
 */
internal fun deleteRaven(graph: RavenGraph, ravenId: String) {
    // Capture timers on the graph thread before entering forget()'s IO callback, since
    // RavenTimers initializes AndroidTimerScheduler's reactive thermal observer on process.owner.
    val timers = graph.timers
    // The graph may close before that callback runs, and a closed graph hands nothing out.
    val ravens = graph.ravens
    // Gone from the list and the screen now; its timers are cancelled and its log closes before
    // its files go (RAVEN-R6.md §§1, 4).
    ravens.delete(ravenId)
    graph.notifications.deleteRaven(ravenId)
    graph.conversation.delete(Ravens.conversationId(ravenId)) {
        timers.cancelAllBeforeDelete(ravenId)
        ravens.deleteFiles(ravenId)
    }
}

/**
 * Ravens, the open conversation and media side by side. Every cold start shows the chat page; back
 * from a side page returns to it (predictive back scrubs the pager); leaving the chat hides the
 * keyboard.
 */
@Ui
internal fun HomePager(
    @Once graph: RavenGraph,
    @Once pager: PagerState,
    @Once approvalFocus: Read<ApprovalFocusRequest?>? = null,
    @Once composerFocus: Read<ComposerFocusRequest?>? = null,
    @Once screenAttachment: Read<AttachedScreenContext?>? = null,
    @Once onClearScreenAttachment: () -> Unit = {},
    @Once shareAttachment: Read<AttachedShareContext?>? = null,
    @Once onDismissShareText: () -> Unit = {},
    @Once onDismissShareImage: (String) -> Unit = {},
    @Once onConsumeShareAttachment: () -> Unit = {},
    @Once onAddPhotos: (() -> Unit)? = null,
    @Once preparingPhotos: Read<Int>? = null,
    @Once onOpenPhoto: (File) -> Unit = {},
    @Once onOpenSettings: () -> Unit,
    @Once onOpenSettingsPage: (SettingsPage) -> Unit = {},
    @Once onOpenImage: (MediaItem) -> Unit,
    @Once onEditRaven: (String) -> Unit,
    @Once onNewRaven: (RavenStarter?) -> Unit = {},
    @Once onAboutYou: () -> Unit,
) {
    val focus = focusController()
    val state = graph.conversation
    val messageFocus = signal<MessageFocusRequest?>(null)

    renderEffect({ pager.targetPage }) { page, _ ->
        if (page != HomePage.CHAT) focus.clearFocus()
    }
    onBack(
        enabled = { pager.targetPage != HomePage.CHAT },
        preview = { pager.backPreview(HomePage.CHAT) },
    ) {
        pager.animateScrollToPage(HomePage.CHAT)
    }

    HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
        if (page == HomePage.RAVENS) {
            RavensScreen(
                ravens = graph.ravens,
                state = state,
                onOpenRaven = { id ->
                    openRaven(graph, id)
                    pager.animateScrollToPage(HomePage.CHAT)
                },
                onEditRaven = onEditRaven,
                onNewRaven = onNewRaven,
                replies = graph.ravenReplies,
                onAboutYou = onAboutYou,
                onOpenConversation = { id ->
                    state.open(id)
                    pager.animateScrollToPage(HomePage.CHAT)
                },
                onOpenSettings = onOpenSettings,
                onOpenHit = { hit ->
                    focus.clearFocus()
                    val raven = Ravens.ravenIdOf(hit.conversationId)
                    if (raven != null) openRaven(graph, raven) else state.open(hit.conversationId)
                    messageFocus.value = MessageFocusRequest(hit.messageId, hit.find)
                    pager.animateScrollToPage(HomePage.CHAT)
                },
            )
        } else if (page == HomePage.CHAT) {
            ConversationScreen(
                state = state,
                ravens = graph.ravens,
                settings = graph.settings,
                keys = graph.keys,
                connector = graph.connector,
                approvalFocus = approvalFocus,
                composerFocus = composerFocus,
                messageFocus = messageFocus,
                screenAttachment = screenAttachment,
                onClearScreenAttachment = onClearScreenAttachment,
                shareAttachment = shareAttachment,
                onDismissShareText = onDismissShareText,
                onDismissShareImage = onDismissShareImage,
                onConsumeShareAttachment = onConsumeShareAttachment,
                onAddPhotos = onAddPhotos,
                preparingPhotos = preparingPhotos,
                models = graph.models,
                onOpenPhoto = onOpenPhoto,
                onOpenRavens = { pager.animateScrollToPage(HomePage.RAVENS) },
                onOpenMedia = { pager.animateScrollToPage(HomePage.MEDIA) },
                onOpenSettings = onOpenSettingsPage,
                onOpenImage = onOpenImage,
            )
        } else {
            MediaScreen(media = graph.images.media, onOpenImage = onOpenImage)
        }
    }
}

/** A few frames for the chat page to lay out the opened thread before the viewer closes onto it. */
private const val OPEN_THREAD_SETTLE_MS = 50L

private const val DEBUG_RUN_PREFIX = "raven-debug://run"

private fun registerDebugDeepLink(processHost: ProcessHost?, appHost: AppHost?, graph: RavenGraph) {
    if (processHost?.isDebug == true && appHost != null) {
        appHost.onDeepLink { uri -> handleDebugDeepLink(uri, graph) }
    }
}

/**
 * Debug-only deep link driving offline device tests (`apps/raven/scripts/device-kill-test.sh`):
 * `raven-debug://run?backend=fake&prompt=trigger:twostep+5000`.
 */
private fun handleDebugDeepLink(uri: String, graph: RavenGraph) {
    if (!uri.startsWith(DEBUG_RUN_PREFIX)) return
    val query = uri.substringAfter('?', "")
    val params =
        query
            .split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val k = pair.substringBefore('=')
                val v = java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                k to v
            }
    if (params["backend"] == "fake") {
        graph.settings.backend.value = BackendMode.Fake
    }
    if (params["biometric"] == "1") {
        graph.ravenReplies.enableDebugBiometricTool()
    }
    val primary =
        graph.ravens.primary()
            ?: graph.ravens.createPrimary(
                AgentIdentity("Huginn", "🐦‍⬛", Ravens.COLORS.first()),
                "",
            )
    openRaven(graph, primary.id)
    val prompt = params["prompt"]?.trim().orEmpty()
    if (prompt.isNotEmpty()) {
        graph.conversation.send(prompt)
        graph.store.flushDisk()
    }
}

/** Lens as Settings asks for it; [color] is the accent when each raven brings its own. */
@Ui
private fun RavenTheme(
    @Once settings: ChatSettings,
    dark: Boolean,
    wallpaper: Int?,
    color: Int,
    @Once content: @Ui () -> Unit,
) {
    LensTheme(
        dark = dark,
        accent = resolveAccent(settings.accent.value, wallpaper, color),
        glass = settings.glass.value.lens(),
        content = content,
    )
}
