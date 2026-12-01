package crow.ui

import android.content.Context
import android.view.View
import crow.runtime.Once
import crow.runtime.Ui
import crow.runtime.currentUiScope
import crow.signals.onCleanup
import crow.signals.renderEffect
import crow.ui.node.NativeViewNode

/**
 * Embeds a platform Android [View] (such as an `EditText`, `WebView`, `MapView`, `VideoView`, or
 * `ComposeView`) inside a Crow UI tree (RFC §17).
 *
 * [factory], [modifier], and [update] are `@Once` and captured at mount:
 * - [factory] runs once on the UI thread with the host's [Context] (the Activity context when
 *   hosted in an Activity) and attaches the created view to the enclosing [crow.ui.node.CrowView].
 * - [update] runs inside a tracked render effect at mount and re-runs on the UI thread whenever any
 *   reactive signal it reads changes.
 * - When the enclosing owner disposes, the view is detached cleanly from the host.
 *
 * Overlays and modal dialogs in the same host paint above embedded native views and intercept
 * touches over them while open. Must be called on the UI thread inside a `@Ui` scope.
 */
@Ui
public fun <V : View> NativeView(
    @Once factory: (Context) -> V,
    @Once modifier: Modifier = Modifier,
    @Once update: (V) -> Unit = {},
) {
    val scope = currentUiScope() as UiNodeScope
    val host = scope.env.host
    val view = factory(host?.context ?: scope.env.context)
    val node = NativeViewNode(view)
    emit(scope, node, modifier)
    if (host != null) node.attachToHost(host)
    renderEffect({ update(view) }) { _, _ -> }
    onCleanup { node.detachFromHost() }
}
