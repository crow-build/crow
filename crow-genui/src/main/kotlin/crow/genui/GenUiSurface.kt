package crow.genui

import crow.runtime.For
import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.getValue
import crow.signals.provideDelegate
import crow.signals.untrack
import crow.ui.Box
import crow.ui.Modifier

/** How a card treats remote media a catalog component would load. */
public enum class GenUiRemoteMediaPolicy {
    /** Shows a placeholder; the media loads when the person taps it. */
    OnTap,

    /** Never loads remote media. */
    Block,

    /** Loads remote media straight away. Only for cards from trusted sources. */
    Load,
}

/**
 * Where a card came from, which decides how its actions run. A card from a run that read outside
 * text (a notification, a web page, a share) is [tainted]: the app confirms what each action
 * does before it happens and names [taintSources] while it asks.
 *
 * @property sourceNames What the card calls [taintSources] to the person reading it. Sources are
 *   often ids an app keeps for its own checks (`notification:com.whatsapp`): give their names here
 *   ("a WhatsApp notification"). The sources themselves when left out.
 */
public data class GenUiSecurityPolicy(
    public val tainted: Boolean = false,
    public val taintSources: List<String> = emptyList(),
    public val remoteMedia: GenUiRemoteMediaPolicy = GenUiRemoteMediaPolicy.OnTap,
    public val sourceNames: List<String> = taintSources,
)

/**
 * What the app does when the person taps a control that reaches outside the card. The card has
 * already resolved state into the text and arguments. Every call says whether the card is
 * tainted, so the app can confirm, mark the message untrusted, or require approval.
 */
public interface GenUiActionHandler {
    /** Sends [text] as the person's message. */
    public fun onSendMessage(text: String, security: GenUiSecurityPolicy)

    /** Runs the app's tool [toolName] with [argumentsJson], under the app's own approvals. */
    public fun onCallTool(toolName: String, argumentsJson: String, security: GenUiSecurityPolicy)

    /** Opens [url], always `https://`. */
    public fun onOpenUrl(url: String, security: GenUiSecurityPolicy)
}

/**
 * What a design system's component function gets to draw one node: the [node], its typed props
 * ([props]), the card's [state], and the way to run its events ([fire]). Children are drawn with
 * the `child` slot [GenUiSurface] passes next to the context.
 */
public class GenUiRenderContext
internal constructor(
    public val node: GenUiNode,
    public val state: GenUiStreamState,
    public val security: GenUiSecurityPolicy,
    private val handler: GenUiActionHandler,
) {
    /** The card's local state. */
    public val store: GenUiStateStore
        get() = state.store

    /**
     * This node's props decoded as [type]'s, or `null` when the node is another type. The parser
     * already checked them against the catalog, so they decode.
     */
    public fun <P> props(type: GenUiComponentType<P>): P? =
        if (node.type == type.type) type.props.safeParseJson(node.props).getOrNull() else null

    /** [template] with each `{{/path}}` filled in, tracking those paths. */
    public fun text(template: String): String = store.interpolate(template)

    /** The children of this node that render under it, in order. Reactive. */
    public val childIds: List<String>
        get() = state.childrenOf(node.id)

    /** Whether this node's event [event] does anything. */
    public fun hasEvent(event: String): Boolean = node.on.containsKey(event)

    /**
     * Runs the action of this node's [event], if any. A send that includes a required input
     * left empty doesn't go; the input shows it is missing instead.
     */
    public fun fire(event: String) {
        val action = node.on[event] ?: return
        untrack {
            when (action) {
                is GenUiAction.SetState -> store.set(action.path, action.value)
                is GenUiAction.SendMessage -> {
                    if (state.checkRequired(action.includeState).isEmpty()) {
                        handler.onSendMessage(store.resolveMessage(action), security)
                    }
                }
                is GenUiAction.CallTool ->
                    handler.onCallTool(action.tool, store.resolveArgs(action.args).toJsonString(), security)
                is GenUiAction.OpenUrl -> handler.onOpenUrl(action.url, security)
            }
        }
    }

    /** Writes the person's [value] at [path] and clears its missing mark. */
    public fun write(path: String, value: GenUiValue) {
        store.set(path, value)
        state.clearMissing(path)
    }
}

/**
 * Draws a card from [state]. [component] draws one node: it receives the node's context and a
 * `child` slot that draws a child by id, and dispatches on `context.node.type` to the design
 * system's own controls (see `BasicGenUiComponent`). Until the root's line arrives the surface
 * shows [placeholder]; when the spec ends without a renderable root, or names a version this
 * library can't read, it shows [fallbackContent] with the spec's plain-text fallback.
 *
 * Each node mounts once and updates on its own: a streamed line never rebuilds its siblings.
 */
@Ui
public fun GenUiSurface(
    @Once state: GenUiStreamState,
    @Once actionHandler: GenUiActionHandler,
    @Once component: @Ui (context: GenUiRenderContext, child: @Ui (id: String) -> Unit) -> Unit,
    @Once fallbackContent: @Ui (fallbackText: String) -> Unit,
    @Once securityPolicy: GenUiSecurityPolicy = GenUiSecurityPolicy(),
    @Once modifier: Modifier = Modifier,
    @Once placeholder: @Ui () -> Unit = {},
) {
    val header by { state.header.value }
    val renderable by {
        header.version == GenUiSpec.SPEC_VERSION && state.node(header.rootId).value != null
    }
    Box(modifier) {
        if (renderable) {
            For(listOf(header.rootId), key = { it }) { rootId ->
                GenUiNodeView(rootId, state, securityPolicy, actionHandler, component)
            }
        } else if (header.isClosed || header.version != GenUiSpec.SPEC_VERSION) {
            fallbackContent(header.fallback)
        } else {
            placeholder()
        }
    }
}

@Ui
private fun GenUiNodeView(
    @Once id: String,
    @Once state: GenUiStreamState,
    @Once security: GenUiSecurityPolicy,
    @Once handler: GenUiActionHandler,
    @Once component: @Ui (context: GenUiRenderContext, child: @Ui (id: String) -> Unit) -> Unit,
) {
    val node by { state.node(id).value }
    // A new node value (a patch, a replacing line) remounts this node only.
    For(listOfNotNull(node), key = { it }) { current ->
        val context = GenUiRenderContext(current, state, security, handler)
        val visible by { current.visible?.let { state.store.evaluate(it) } ?: true }
        if (visible) {
            component(context) { childId -> GenUiNodeView(childId, state, security, handler, component) }
        }
    }
}
