package crow.guide

import crow.runtime.Once
import crow.runtime.Ui
import crow.signals.effect
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.AnchorRef
import crow.ui.BalloonArrow
import crow.ui.BalloonBase
import crow.ui.BalloonScope
import crow.ui.BalloonState
import crow.ui.Dp
import crow.ui.FocusPolicy
import crow.ui.Modifier
import crow.ui.OverlayProperties
import crow.ui.OverlayTier
import crow.ui.PopupAlignment
import crow.ui.PopupSide
import crow.ui.UiThread
import crow.ui.dp
import crow.ui.userInteractionClock
import kotlin.time.Duration

/**
 * Scope passed to an [InlineTip]'s content slot, exposing the [dismiss] action that retires the tip
 * in its [TipCenter].
 */
public class InlineTipScope
internal constructor(
    /** The tip currently displayed in this slot. */
    public val tip: Tip,
    private val onDismiss: (InvalidationReason) -> Unit,
) {
    /**
     * Dismisses and invalidates [tip] in its [TipCenter] (defaults to
     * [InvalidationReason.Dismissed]).
     */
    public fun dismiss(reason: InvalidationReason = InvalidationReason.Dismissed) {
        onDismiss(reason)
    }
}

/**
 * Displays [tip] inline in the normal layout flow (TipKit-style inline tip, GUIDES.md §8) without
 * covering adjacent UI.
 *
 * Registers [tip] with [center] (defaulting to [LocalTipCenter]) for priority arbitration, renders
 * [content] only while [TipCenter.shouldShow] is `true`, and records a display once per appearance.
 * All parameters are `@Once` and read on the UI thread.
 *
 * @param tip The [Tip] whose rules govern visibility.
 * @param center Optional explicit [TipCenter]; defaults to [LocalTipCenter].
 * @param content Inline card content receiving [InlineTipScope].
 */
@Ui
public fun InlineTip(
    @Once tip: Tip,
    @Once center: TipCenter? = null,
    @Once content: @Ui InlineTipScope.() -> Unit,
) {
    val activeCenter = center ?: LocalTipCenter.current
    val unregister = activeCenter.registerMounted(tip)
    onCleanup { unregister() }

    var visible by signal(false)
    var recordedDisplay = false
    effect({ activeCenter.evaluateSlot(tip, alreadyShowing = recordedDisplay) }) { eligible, _ ->
        visible = eligible
        if (eligible && !recordedDisplay) {
            recordedDisplay = true
            activeCenter.markDisplayed(tip)
        } else if (!eligible) {
            recordedDisplay = false
        }
    }

    val scope =
        InlineTipScope(tip) { reason ->
            visible = false
            activeCenter.invalidate(tip, reason)
        }
    if (visible) {
        scope.content()
    }
}

/**
 * Displays a rule-driven floating balloon for [tip] anchored beside [anchor] via core [BalloonBase]
 * at [OverlayTier.BalloonOrTooltip] (GUIDES.md §2, §3 & §8).
 *
 * Automatically prevents timing races:
 * - Waits until [anchor] is attached (`AnchorRef.isAttached`) before opening so the balloon never
 *   flashes at `(0, 0)` on the first frame.
 * - Enforces [TipCenter.quietWindowMs] against [userInteractionClock] so tips do not pop up while
 *   the user is actively tapping or scrolling.
 * - Records display counts via [TipCenter.markDisplayed] and retires [tip] with
 *   [InvalidationReason.Dismissed] when dismissed by the user (outside tap, back, Escape, or
 *   timeout).
 *
 * All parameters are `@Once` and captured at mount on the UI thread.
 *
 * @param tip The [Tip] whose rules govern when this balloon opens.
 * @param anchor Target anchor attached via `Modifier.anchor(anchor)`.
 * @param center Optional explicit [TipCenter]; defaults to [LocalTipCenter].
 * @param side Preferred side of [anchor] (flips automatically if space is insufficient).
 * @param alignment Alignment along the anchor's edge.
 * @param arrow Directional arrow dimensions.
 * @param cornerRadius Balloon body corner radius.
 * @param gap Gap between the anchor edge and the arrow tip.
 * @param duration Optional auto-dismiss timeout (scaled by Android's accessibility timeout
 *   setting).
 * @param surface Design system modifier painting the balloon body and arrow (for example,
 *   `Modifier.balloonBackground` or `Modifier.balloonGlass`).
 * @param transition Optional custom enter/exit layer modifier.
 * @param content Balloon body content receiving [BalloonScope].
 */
@Ui
public fun TipBalloon(
    @Once tip: Tip,
    @Once anchor: AnchorRef,
    @Once center: TipCenter? = null,
    @Once side: PopupSide = PopupSide.Above,
    @Once alignment: PopupAlignment = PopupAlignment.Center,
    @Once arrow: BalloonArrow = BalloonArrow(),
    @Once cornerRadius: Dp = 14.dp,
    @Once gap: Dp = 2.dp,
    @Once duration: Duration? = null,
    @Once surface: (BalloonScope) -> Modifier = { Modifier },
    @Once transition: ((BalloonScope) -> Modifier)? = null,
    @Once content: @Ui BalloonScope.() -> Unit,
) {
    val activeCenter = center ?: LocalTipCenter.current
    val unregister = activeCenter.registerMounted(tip)
    onCleanup { unregister() }

    val state = BalloonState(visible = false)
    val lastTouch = userInteractionClock()
    var recordedDisplay = false

    fun openNow() {
        if (!anchor.isAttached) return
        if (!recordedDisplay) {
            recordedDisplay = true
            activeCenter.markDisplayed(tip)
        }
        state.show()
    }

    effect({
        activeCenter.evaluateSlot(tip, alreadyShowing = recordedDisplay) && anchor.isAttached
    }) { ready, _ ->
        if (!ready) {
            recordedDisplay = false
            state.dismiss()
            return@effect
        }
        if (recordedDisplay) return@effect
        val waitMs = activeCenter.remainingQuietMs(lastTouch())
        if (waitMs <= 0L) {
            openNow()
        } else {
            val cancel =
                UiThread.postDelayed(waitMs) {
                    val recheck = activeCenter.remainingQuietMs(lastTouch())
                    if (
                        recheck <= 0L &&
                            activeCenter.evaluateSlot(tip, alreadyShowing = recordedDisplay) &&
                            anchor.isAttached
                    ) {
                        openNow()
                    }
                }
            onCleanup { cancel() }
        }
    }

    BalloonBase(
        state = state,
        anchor = anchor,
        side = side,
        alignment = alignment,
        arrow = arrow,
        cornerRadius = cornerRadius,
        gap = gap,
        duration = duration,
        onDismissRequest = {
            state.dismiss()
            activeCenter.invalidate(tip, InvalidationReason.Dismissed)
        },
        properties =
            OverlayProperties(
                modal = false,
                consumeOutsideTaps = false,
                focusPolicy = FocusPolicy.None,
                paneTitle = null,
                tier = OverlayTier.BalloonOrTooltip,
            ),
        surface = surface,
        transition = transition,
        content = content,
    )
}
