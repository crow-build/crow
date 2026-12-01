package crow.ui

import crow.router.Route
import crow.router.router
import crow.runtime.Ui
import crow.ui.node.LNode

/**
 * Navigates to [route] in the enclosing `RouterHost` when tapped and exposes the link semantics
 * role to TalkBack (RFC §16).
 *
 * ```kotlin
 * Link(Routes.Users.Id(user.id)) { Text(user.name) }
 * ```
 *
 * Requires an enclosing `RouterHost` in context; throws if none is present. [route] and [replace]
 * are read untracked when tapped, so changing targets requires no remount. When [replace] is
 * `true`, the current destination is replaced instead of pushed; pushing a route equal to the
 * current top destination is a no-op so rapid double taps open one screen.
 *
 * Must be called on the UI thread inside a `@Ui` scope.
 */
@Ui
public fun Link(
    route: Route,
    modifier: Modifier = Modifier,
    replace: Boolean = false,
    content: @Ui () -> Unit,
) {
    val router = router()
    Box(
        modifier.semanticsRole(LNode.ROLE_LINK).clickable {
            if (replace) router.replace(route) else router.push(route)
        }
    ) {
        content()
    }
}
