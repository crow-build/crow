package crow.raven

import crow.lens.LensTheme
import crow.motion.Spring
import crow.raven.chrome.lens
import crow.raven.chrome.resolveAccent
import crow.raven.conversation.ConversationScreen
import crow.raven.data.MediaItem
import crow.raven.data.ThemeMode
import crow.raven.media.ImageViewer
import crow.raven.media.MediaScreen
import crow.raven.models.ModelPickerScreen
import crow.raven.settings.SettingsScreen
import crow.raven.threads.ThreadsScreen
import crow.runtime.BackStack
import crow.runtime.CrowApp
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.onBack
import crow.signals.currentCoroutineScope
import crow.signals.renderEffect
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
import crow.ui.fillMaxSize
import crow.ui.focusController
import crow.ui.interactiveNavGesture
import crow.ui.spatialTransition
import crow.ui.wallpaperColor
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Top-level navigation destinations in Raven. */
public sealed interface ChatRoute {
    /** The three-page home: threads, chat, media. */
    public data object Home : ChatRoute

    public data object Settings : ChatRoute

    /** Every OpenRouter model, to pick the one replies use. */
    public data object Models : ChatRoute

    /** A generated image full screen (from a chat or the Media page). */
    public data class Viewer(val mediaId: String) : ChatRoute
}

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
    const val THREADS: Int = 0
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
    SystemBars(darkIcons = settings.theme.value == ThemeMode.Light)

    val wallpaper = wallpaperColor()
    LensTheme(
        dark = settings.theme.value == ThemeMode.Dark,
        accent = resolveAccent(settings.accent.value, wallpaper.value),
        glass = settings.glass.value.lens(),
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
        Box(Modifier.fillMaxSize()) {
            NavHost(
                stack = stack,
                transition = navTransition,
                transitionFor = { from, to ->
                    if (from is ChatRoute.Viewer || to is ChatRoute.Viewer) ViewerTransition
                    else null
                },
            ) { route ->
                when (route) {
                    ChatRoute.Home ->
                        HomePager(
                            graph = graph,
                            pager = pager,
                            onOpenSettings = { stack.push(ChatRoute.Settings) },
                            onOpenImage = { item -> stack.push(ChatRoute.Viewer(item.id)) },
                        )
                    ChatRoute.Settings ->
                        Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                            SettingsScreen(
                                settings = settings,
                                keys = graph.keys,
                                models = graph.models,
                                onOpenModels = { stack.push(ChatRoute.Models) },
                                onBack = { stack.pop() },
                            )
                        }
                    ChatRoute.Models ->
                        Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                            ModelPickerScreen(
                                catalog = graph.models,
                                selected = settings.modelId,
                                onBack = { stack.pop() },
                            )
                        }
                    is ChatRoute.Viewer ->
                        Box(Modifier.fillMaxSize().interactiveNavGesture(ViewerTransition)) {
                            ImageViewer(
                                item =
                                    graph.images.media.items.peek().firstOrNull {
                                        it.id == route.mediaId
                                    },
                                onClose = { stack.pop() },
                                onOpenThread = { item ->
                                    // Show the thread under the viewer first, then close it once
                                    // the
                                    // chat has laid the image out, so the image flies into its
                                    // bubble.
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

/**
 * Threads, chat and media side by side. Every cold start shows the chat page; back from a side page
 * returns to it (predictive back scrubs the pager); leaving the chat hides the keyboard.
 */
@Ui
internal fun HomePager(
    @Once graph: RavenGraph,
    @Once pager: PagerState,
    @Once onOpenSettings: () -> Unit,
    @Once onOpenImage: (MediaItem) -> Unit,
) {
    val focus = focusController()
    val state = graph.conversation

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
        if (page == HomePage.THREADS) {
            ThreadsScreen(
                state = state,
                settings = graph.settings,
                keys = graph.keys,
                onNewChat = {
                    state.startNew()
                    pager.animateScrollToPage(HomePage.CHAT)
                },
                onOpenConversation = { id ->
                    state.open(id)
                    pager.animateScrollToPage(HomePage.CHAT)
                },
                onOpenSettings = onOpenSettings,
            )
        } else if (page == HomePage.CHAT) {
            ConversationScreen(
                state = state,
                settings = graph.settings,
                keys = graph.keys,
                onOpenThreads = { pager.animateScrollToPage(HomePage.THREADS) },
                onOpenMedia = { pager.animateScrollToPage(HomePage.MEDIA) },
                onOpenSettings = onOpenSettings,
                onOpenImage = onOpenImage,
            )
        } else {
            MediaScreen(media = graph.images.media, onOpenImage = onOpenImage)
        }
    }
}

/** A few frames for the chat page to lay out the opened thread before the viewer closes onto it. */
private const val OPEN_THREAD_SETTLE_MS = 50L
