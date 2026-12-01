package crow.showcase

import crow.lens.LensTheme
import crow.runtime.BackStack
import crow.runtime.LocalAppHost
import crow.runtime.NavHost
import crow.runtime.Once
import crow.runtime.Ui
import crow.showcase.model.LocalShowcaseStore
import crow.showcase.model.ShowcaseStore
import crow.showcase.model.parseStudioDeepLink
import crow.showcase.studios.CarouselPhysicsStudio
import crow.showcase.studios.DataDeviceStudio
import crow.showcase.studios.GesturesChatStudio
import crow.showcase.studios.MainShell
import crow.showcase.studios.OverlaysTourStudio
import crow.showcase.studios.ParallaxScrollStudio
import crow.signals.onCleanup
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

internal sealed interface ShowcaseRoute {
    data object Main : ShowcaseRoute

    data object ParallaxScroll : ShowcaseRoute

    data object CarouselPhysics : ShowcaseRoute

    data object GesturesChat : ShowcaseRoute

    data object OverlaysTour : ShowcaseRoute

    data object DataDevice : ShowcaseRoute
}

@Ui
internal fun ShowcaseRoot(
    @Once store: ShowcaseStore = ShowcaseStore(),
    @Once initialTarget: String? = null,
) {
    val stack = BackStack<ShowcaseRoute>(ShowcaseRoute.Main)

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
        }
    }

    if (initialTarget != null) {
        openTarget(initialTarget)
    }

    val appHost = LocalAppHost.current
    if (appHost != null) {
        val unsubscribe = appHost.onDeepLink { uri ->
            val target = parseStudioDeepLink(uri)
            if (target != null) openTarget(target)
        }
        onCleanup { unsubscribe() }
    }

    // Keep system bar icons legible automatically when flipping Dark <-> Light theme.
    SystemBars(darkIcons = !store.darkTheme.value)

    LocalShowcaseStore(store) {
        LensTheme(
            dark = store.darkTheme.value,
            accent = store.accentColor.value,
        ) {
            // Generous 64 dp start-edge zone so Cupertino swipe-back starts cleanly inside
            // Android's
            // OS system-back edge while leaving centered sliders & pagers free.
            val navTransition =
                CupertinoSlideTransition(
                    gesture =
                        NavGesture.Drag(
                            orientation = Orientation.Horizontal,
                            zone = GestureZone.Edge(64.dp),
                            cooperateWithScroll = true,
                        )
                )
            // Explore's Parallax & Collapsible Bar card opens its studio via uniform-scale
            // container transform morphing smoothly from the card's 26 dp rounded shape.
            val parallaxContainerTransform =
                ContainerTransformNavTransition(
                    sharedKey = "studio-parallax",
                    containerColor = 0xFF09090B.toInt(),
                )
            Box(Modifier.fillMaxSize().interactiveNavGesture(navTransition)) {
                NavHost(
                    stack = stack,
                    transition = navTransition,
                    transitionFor = { _, to ->
                        if (to == ShowcaseRoute.ParallaxScroll) parallaxContainerTransform else null
                    },
                ) { route ->
                    when (route) {
                        ShowcaseRoute.Main -> MainShell(onOpenStudio = { dest -> stack.push(dest) })
                        ShowcaseRoute.ParallaxScroll ->
                            ParallaxScrollStudio(onBack = { stack.pop() })
                        ShowcaseRoute.CarouselPhysics ->
                            CarouselPhysicsStudio(onBack = { stack.pop() })
                        ShowcaseRoute.GesturesChat -> GesturesChatStudio(onBack = { stack.pop() })
                        ShowcaseRoute.OverlaysTour -> OverlaysTourStudio(onBack = { stack.pop() })
                        ShowcaseRoute.DataDevice -> DataDeviceStudio(onBack = { stack.pop() })
                    }
                }
            }
        }
    }
}
