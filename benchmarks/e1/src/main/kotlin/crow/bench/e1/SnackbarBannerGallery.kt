package crow.bench.e1

import crow.material3.Button
import crow.material3.FilledTonalButton
import crow.material3.MaterialTheme
import crow.material3.NotificationBannerDuration
import crow.material3.NotificationBannerHost
import crow.material3.NotificationBannerHostState
import crow.material3.OutlinedButton
import crow.material3.SnackbarDuration
import crow.material3.SnackbarHost
import crow.material3.SnackbarHostState
import crow.material3.Surface
import crow.runtime.Ui
import crow.signals.Crow
import crow.signals.getValue
import crow.signals.onCleanup
import crow.signals.setValue
import crow.signals.signal
import crow.ui.Arrangement
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.RoundedCornerShape
import crow.ui.Row
import crow.ui.Text
import crow.ui.border
import crow.ui.dp
import crow.ui.fillMaxWidth
import crow.ui.padding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@Ui
internal fun SnackbarBannerGallery() {
    val scheme = MaterialTheme.colorScheme
    val snackbarState = SnackbarHostState()
    val bannerState = NotificationBannerHostState()
    val scope = CoroutineScope(Dispatchers.Crow + Job())
    onCleanup { scope.cancel() }

    var status by signal("Tap a trigger to show a snackbar or stacked banner")
    var bannerCounter by signal(0)

    Surface(
        modifier =
            Modifier.fillMaxWidth().border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp)),
        shape = RoundedCornerShape(12.dp),
        color = scheme.surfaceContainerLow,
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Text(
                status,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )

            Text(
                "Snackbars (FIFO queue, swipe horizontally)",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 10.dp, bottom = 6.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        scope.launch {
                            val res = snackbarState.showSnackbar("Draft saved to cloud")
                            status = "Snackbar: $res"
                        }
                    }
                ) {
                    Text("Simple")
                }

                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            val res =
                                snackbarState.showSnackbar(
                                    message = "Archived 3 messages from Inbox",
                                    actionLabel = "Undo",
                                    withDismissAction = true,
                                    duration = SnackbarDuration.Long,
                                )
                            status = "Action snackbar: $res"
                        }
                    }
                ) {
                    Text("Action")
                }

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            snackbarState.showSnackbar(
                                "1 of 2: Syncing items…",
                                duration = SnackbarDuration.Short,
                            )
                        }
                        scope.launch {
                            val res =
                                snackbarState.showSnackbar(
                                    message = "2 of 2: All items up to date",
                                    withDismissAction = true,
                                    duration = SnackbarDuration.Short,
                                )
                            status = "Queued snackbars done: $res"
                        }
                    }
                ) {
                    Text("Queue 2")
                }
            }

            Text(
                "In-app banners (stack up to 3, tap to expand, swipe up)",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val n = ++bannerCounter
                        scope.launch {
                            val res =
                                bannerState.showBanner(
                                    title = "Notification #$n",
                                    message = "Tap to expand or swipe up to dismiss",
                                    detail =
                                        "Detailed preview for notification #$n with an inline action button.",
                                    actionLabel = "Open",
                                    duration = NotificationBannerDuration.Long,
                                )
                            status = "Banner #$n: $res"
                        }
                    }
                ) {
                    Text("Push banner")
                }

                FilledTonalButton(
                    onClick = {
                        val base = bannerCounter
                        bannerCounter = base + 3
                        scope.launch {
                            bannerState.showBanner(
                                title = "Sync complete",
                                message = "42 records updated",
                                detail = "Background delta sync finished with zero conflicts.",
                                duration = NotificationBannerDuration.Long,
                            )
                        }
                        scope.launch {
                            bannerState.showBanner(
                                title = "New message from Alex",
                                message = "Are we still on for 3pm?",
                                detail =
                                    "Alex: Let me know if we should move the design review to tomorrow.",
                                actionLabel = "Reply",
                                duration = NotificationBannerDuration.Long,
                            )
                        }
                        scope.launch {
                            val res =
                                bannerState.showBanner(
                                    title = "Release build ready",
                                    message = "v0.9.4 signed and verified",
                                    detail =
                                        "All unit tests, hygiene checks, and release APKs succeeded.",
                                    actionLabel = "Inspect",
                                    duration = NotificationBannerDuration.Long,
                                )
                            status = "Top stacked banner: $res"
                        }
                    }
                ) {
                    Text("Stack 3")
                }
            }
        }
    }

    SnackbarHost(snackbarState)
    NotificationBannerHost(bannerState)
}
