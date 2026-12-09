package crow.bench.splash

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

// Kept identical in benchmarks/splash-crow and benchmarks/splash-androidx.

/**
 * Posts a notification that opens the app, so a cold start from a notification can be recorded (`am
 * broadcast -n <package>/crow.bench.splash.NotifyReceiver`, then kill the process).
 */
class NotifyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("lab", "Splash lab", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open =
            PendingIntent.getActivity(
                context,
                0,
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE,
            )
        nm.notify(
            1,
            Notification.Builder(context, "lab")
                .setSmallIcon(R.drawable.crow_mark)
                .setContentTitle("Splash lab")
                .setContentText("Tap to open")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
