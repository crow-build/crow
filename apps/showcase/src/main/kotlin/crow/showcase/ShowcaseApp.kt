package crow.showcase

import crow.inject.InjectHost
import crow.lens.Lens
import crow.lens.LensTheme
import crow.query.LocalQueryClient
import crow.runtime.CrowApp
import crow.runtime.LocalAppHost
import crow.runtime.LocalProcessHost
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.Saver
import crow.runtime.Ui
import crow.runtime.savedBackStack
import crow.showcase.carousel.CarouselPhysicsStudio
import crow.showcase.data.parseStudioDeepLink
import crow.showcase.datadevice.DataDeviceStudio
import crow.showcase.explore.MainShell
import crow.showcase.gestures.GesturesChatStudio
import crow.showcase.mixer.AgentMixerStudio
import crow.showcase.overlays.OverlaysTourStudio
import crow.showcase.parallax.ParallaxScrollStudio
import crow.showcase.share.SharedWithShowcasePage
import crow.signals.onCleanup
import crow.signals.signal
import crow.signals.untrack
import crow.symbols.Symbols
import crow.symbols.rounded.Palette
import crow.system.AppShortcuts
import crow.system.IncomingShare
import crow.system.ShortcutIcon
import crow.system.shares
import crow.ui.Box
import crow.ui.ContainerTransformNavTransition
import crow.ui.CupertinoSlideTransition
import crow.ui.GestureZone
import crow.ui.Modifier
import crow.ui.NavGesture
import crow.ui.Orientation
import crow.ui.SystemBars
import crow.ui.dp
import crow.ui.fillMaxSize
import crow.ui.interactiveNavGesture

/** Top-level navigation destinations in Crow Showcase. */
public sealed interface ShowcaseRoute {
    public data object Main : ShowcaseRoute

    public data object ParallaxScroll : ShowcaseRoute

    public data object CarouselPhysics : ShowcaseRoute

    public data object GesturesChat : ShowcaseRoute

    public data object OverlaysTour : ShowcaseRoute

    public data object DataDevice : ShowcaseRoute

    public data object AgentMixer : ShowcaseRoute

    public data class Shared(public val shareId: String) : ShowcaseRoute
}

private val ShowcaseRouteSaver: Saver<ShowcaseRoute> =
    Saver(
        save = { route ->
            when (route) {
                ShowcaseRoute.Main -> "main"
                ShowcaseRoute.ParallaxScroll -> "parallax"
                ShowcaseRoute.CarouselPhysics -> "carousel"
                ShowcaseRoute.GesturesChat -> "gestures"
                ShowcaseRoute.OverlaysTour -> "overlays"
                ShowcaseRoute.DataDevice -> "data"
                ShowcaseRoute.AgentMixer -> "mixer"
                is ShowcaseRoute.Shared -> "main"
            }
        },
        restore = { raw ->
            when (raw as? String) {
                "parallax" -> ShowcaseRoute.ParallaxScroll
                "carousel" -> ShowcaseRoute.CarouselPhysics
                "gestures" -> ShowcaseRoute.GesturesChat
                "overlays" -> ShowcaseRoute.OverlaysTour
                "data" -> ShowcaseRoute.DataDevice
                "mixer" -> ShowcaseRoute.AgentMixer
                else -> ShowcaseRoute.Main
            }
        },
    )

/** Generated zero-boilerplate Android entry point for **Crow Showcase** (`crow.showcase`). */
@CrowApp(label = "Crow Showcase")
@Ui
public fun ShowcaseApp(@Once graph: ShowcaseGraph) {
    ShowcaseRoot(graph = graph)
}

/** Showcase root UI wired to [graph] — shared between Android runtime, previews, and tests. */
@Ui
public fun ShowcaseRoot(
    @Once graph: ShowcaseGraph,
    @Once initialTarget: String? = null,
) {
    val store = graph.store
    val stack = savedBackStack("showcase_nav", ShowcaseRoute.Main, ShowcaseRouteSaver)

    fun openTarget(target: String) {
        when (target) {
            "explore",
            "home" -> {
                store.selectedTab.value = 0
                while (stack.canPop) stack.pop()
            }
            "3d",
            "stack",
            "3d-stack",
            "spatial" -> {
                store.selectedTab.value = 1
                while (stack.canPop) stack.pop()
            }
            "glass",
            "shaders" -> {
                store.selectedTab.value = 2
                while (stack.canPop) stack.pop()
            }
            "design",
            "color" -> {
                store.selectedTab.value = 3
                while (stack.canPop) stack.pop()
            }
            "parallax",
            "scroll",
            "collapsible",
            "refresh" -> stack.push(ShowcaseRoute.ParallaxScroll)
            "carousel",
            "physics" -> stack.push(ShowcaseRoute.CarouselPhysics)
            "gestures",
            "chat",
            "reorder" -> stack.push(ShowcaseRoute.GesturesChat)
            "overlays",
            "sheets",
            "tour" -> stack.push(ShowcaseRoute.OverlaysTour)
            "data",
            "device",
            "weather" -> stack.push(ShowcaseRoute.DataDevice)
            "mixer",
            "agent" -> stack.push(ShowcaseRoute.AgentMixer)
        }
    }

    if (initialTarget != null) {
        openTarget(initialTarget)
    }

    val appHost = LocalAppHost.current
    appHost?.onDeepLink { uri ->
        val target = parseStudioDeepLink(uri)
        if (target != null) openTarget(target)
    }

    val receivedShare = signal<IncomingShare?>(null)
    val processHost = LocalProcessHost.current
    processHost?.shares?.onShare { incoming ->
        val previous = receivedShare.peek()
        receivedShare.value = incoming
        if (previous != null && previous !== incoming) {
            previous.release()
        }
        if (stack.top.route is ShowcaseRoute.Shared) {
            stack.replace(ShowcaseRoute.Shared(incoming.id))
        } else {
            stack.push(ShowcaseRoute.Shared(incoming.id))
        }
    }
    onCleanup {
        receivedShare.peek()?.release()
        receivedShare.value = null
    }

    // Publish reactive dynamic shortcuts tinted with the active accent (2 static + 2 dynamic = 4):
    // Design draws a crow-symbols symbol; Data a monogram. Both are drawn off the main thread.
    AppShortcuts {
        val accent = store.accentColor.value
        shortcut(
            id = "design",
            shortLabel = "Design",
            uri = "crow://showcase/design",
            longLabel = "OKLCH Design Studio",
            icon =
                ShortcutIcon.Symbol(
                    Symbols.Rounded.Palette,
                    tint = 0xFFFFFFFF.toInt(),
                    background = accent,
                ),
        )
        shortcut(
            id = "data",
            shortLabel = "Data",
            uri = "crow://showcase/data",
            longLabel = "Live Data & Device",
            icon = ShortcutIcon.Monogram("DD", backgroundColor = accent),
        )
    }

    // Keep system bar icons legible automatically when flipping Dark <-> Light theme.
    SystemBars(darkIcons = !store.darkTheme.value)

    InjectHost(graph) {
        LocalQueryClient(graph.queryClient) {
            LensTheme(
                dark = store.darkTheme.value,
                accent = store.accentColor.value,
            ) {
                val lensColors = Lens.colors
                // Generous 64 dp start-edge zone so Cupertino swipe-back starts cleanly inside
                // Android's OS system-back edge while leaving centered sliders & pagers free.
                val navTransition =
                    CupertinoSlideTransition(
                        gesture =
                            NavGesture.Drag(
                                orientation = Orientation.Horizontal,
                                zone = GestureZone.Edge(64.dp),
                                cooperateWithScroll = true,
                            )
                    )
                Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                    NavHost(
                        stack = stack,
                        transition = navTransition,
                        transitionFor = { _, to ->
                            if (to == ShowcaseRoute.ParallaxScroll) {
                                // Theme-driven container color avoids a black flash in Light mode.
                                ContainerTransformNavTransition(
                                    sharedKey = "studio-parallax",
                                    containerColor = untrack { lensColors.background },
                                )
                            } else {
                                null
                            }
                        },
                    ) { route ->
                        when (route) {
                            ShowcaseRoute.Main ->
                                MainShell(onOpenStudio = { dest -> stack.push(dest) })
                            ShowcaseRoute.ParallaxScroll ->
                                ParallaxScrollStudio(onBack = { stack.pop() })
                            ShowcaseRoute.CarouselPhysics ->
                                CarouselPhysicsStudio(onBack = { stack.pop() })
                            ShowcaseRoute.GesturesChat ->
                                GesturesChatStudio(onBack = { stack.pop() })
                            ShowcaseRoute.OverlaysTour ->
                                OverlaysTourStudio(onBack = { stack.pop() })
                            ShowcaseRoute.DataDevice -> DataDeviceStudio(onBack = { stack.pop() })
                            ShowcaseRoute.AgentMixer -> AgentMixerStudio(onBack = { stack.pop() })
                            is ShowcaseRoute.Shared ->
                                SharedWithShowcasePage(
                                    share = untrack { receivedShare.value },
                                    onDismiss = {
                                        receivedShare.peek()?.release()
                                        receivedShare.value = null
                                        if (stack.canPop) stack.pop()
                                    },
                                )
                        }
                    }
                }
            }
        }
    }
}
