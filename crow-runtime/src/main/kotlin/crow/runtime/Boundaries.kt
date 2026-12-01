package crow.runtime

import crow.signals.Equality
import crow.signals.NotReady
import crow.signals.Owner
import crow.signals.catchErrors
import crow.signals.currentOwner
import crow.signals.loadingBoundary
import crow.signals.renderEffect
import crow.signals.root
import crow.signals.runWithOwner
import crow.signals.signal
import crow.signals.takeNotReadySource
import crow.signals.untrack

/**
 * Shows [fallback] while [content] is waiting for async data (RFC §5.8).
 *
 * [content] is mounted at once, under a [crow.signals.LoadingBoundary]: its bindings run and its
 * resources start, but it stays hidden (laid out, not drawn, no input) and its effects and
 * `onSettled` callbacks wait, until nothing in it is waiting any more. Then it is revealed and
 * [fallback] is removed, in one frame. After that it never shows the fallback again: content that
 * loads again keeps showing its previous data (a transition).
 *
 * Content may also read async values while it is built (`Details(info.value)`): the build stops
 * there, what it built so far is removed, and it is built again once that value is ready, the
 * fallback showing meanwhile (like React's Suspense).
 */
@Ui
public fun Loading(fallback: @Ui () -> Unit, content: @Ui () -> Unit) {
    loading(
        currentUiScope(),
        { scope -> invokeUi(fallback, scope) },
        { scope -> invokeUi(content, scope) },
    )
}

/** [Loading] for code that builds UI without the compiler (and what [Loading] lowers to). */
public fun loading(scope: UiScope, fallback: (UiScope) -> Unit, content: (UiScope) -> Unit) {
    val parent: Owner? = currentOwner()
    val fallbackRegion = scope.openRegion()
    val contentRegion = scope.openRegion()
    contentRegion.setRevealed(false)
    val boundary = loadingBoundary { boundary ->
        mountWhenReady(contentRegion, content)
        boundary
    }
    var shown: Owner? = null
    renderEffect({ boundary.isLoading.value }) { isLoading, _ ->
        if (isLoading) {
            if (shown == null) {
                shown =
                    runWithOwner(parent) {
                        root {
                            fallback(fallbackRegion.scope)
                            currentOwner()
                        }
                    }
            }
        } else {
            shown?.dispose()
            shown = null
            fallbackRegion.clear()
        }
        contentRegion.setRevealed(!isLoading)
    }
}

/** The state of an [Errored] boundary. */
public class ErrorState internal constructor() {
    private val current = signal<Throwable?>(null, equality = Equality.Referential)

    /** The error being shown, or null. Tracked. */
    public val error: Throwable?
        get() = current.value

    /** Remounts the content. */
    public fun retry() {
        current.value = null
    }

    internal fun fail(error: Throwable) {
        if (current.peek() == null) current.value = error
    }
}

/**
 * Catches errors from [content] (RFC §5.8): exceptions thrown while it is built, and errors of its
 * effects, bindings and resources. On an error, [content] is removed (disposing everything it
 * created) and [fallback] is shown with the error and a `retry` that mounts [content] again.
 */
@Ui
public fun Errored(
    fallback: @Ui (error: Throwable, retry: () -> Unit) -> Unit,
    content: @Ui () -> Unit,
) {
    val state = ErrorState()
    // The condition is the tracked selector of the lowered `if`: read the state there, not in a
    // val.
    if (state.error != null) {
        // A fixed value for this fallback (a new error remounts it), so it never reads a cleared
        // error.
        val error = untrack { state.error!! }
        fallback(error, state::retry)
    } else {
        catchErrors({ state.fail(it) }) {
            try {
                content()
            } catch (t: Throwable) {
                if (t === NotReady) throw t
                state.fail(t)
            }
        }
    }
}

/**
 * Mounts [content] into [region]; if building it reads a value that isn't ready, removes what was
 * built and mounts it again once that value is ready. Loading boundaries mount their content this
 * way, and so do `if`/`when` branches and `For` entries: a branch that reads an unready value as it
 * mounts waits like any other content instead of reaching the error boundary as a crash. The wait
 * is a render effect reading the value, so the enclosing loading boundary stays blocked (fallback
 * shown) meanwhile.
 *
 * The failed attempt's owner stays alive, inactive, until the retry: the value it waited on is
 * often created by the content itself (`Details(resource { … }.value)`, a query observed inside the
 * boundary), and disposing it would cancel the very load being waited for.
 */
internal fun mountWhenReady(region: UiRegion, content: (UiScope) -> Unit) {
    val parent: Owner? = currentOwner()
    fun attempt() {
        runWithOwner(parent) {
            root { dispose ->
                try {
                    content(region.scope)
                } catch (t: Throwable) {
                    if (t !== NotReady) throw t
                    val source = takeNotReadySource() ?: throw t
                    region.clear()
                    val failed = currentOwner()
                    failed?.setActive(false) // its effects pause; its loads continue
                    runWithOwner(parent) {
                        root { stopWaiting ->
                            var done = false
                            renderEffect({ source.value }) { _, _ ->
                                if (done) return@renderEffect
                                done = true
                                untrack {
                                    stopWaiting()
                                    dispose()
                                    attempt()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    attempt()
}
