package crow.bench.textrtl

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import crow.runtime.Ui
import crow.signals.Read
import crow.signals.signal
import crow.ui.Column
import crow.ui.Modifier
import crow.ui.Text
import crow.ui.TextStyle
import crow.ui.background
import crow.ui.dp
import crow.ui.enableEdgeToEdge
import crow.ui.fillMaxSize
import crow.ui.node.AndroidScheduler
import crow.ui.node.CrowView
import crow.ui.padding
import crow.ui.setContent
import crow.ui.sp

/**
 * Gives [ROWS] single-line labels new text on every frame for [FRAMES] frames and records frame
 * times, so each frame measures and shapes every label again. `am broadcast -a crow.textrtl.START
 * --es script <latin|latin-slow|arabic|hebrew>` starts a run; one JSON line goes to
 * `TextRtlMetrics`.
 *
 * `latin-slow` is Latin text that starts with U+FEFF (zero width, draws nothing), which Crow's text
 * node counts as right-to-left: the same glyphs off the single-line fast path. Latin vs latin-slow
 * is the cost of the path; latin-slow vs Arabic or Hebrew is the cost of the script.
 */
class TextActivity : Activity() {
    private lateinit var recorder: FrameMetricsRecorder
    private val main = Handler(Looper.getMainLooper())
    private val frame = signal(0)
    private val script = signal("latin")
    private var receiver: BroadcastReceiver? = null
    private var running = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AndroidScheduler.install()
        recorder = FrameMetricsRecorder(this).also { it.start() }
        val host = CrowView(this)
        setContentView(host)
        enableEdgeToEdge()
        host.setContent { Labels(frame, script) }
        val r =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_START || running) return
                    run(intent.getStringExtra("script") ?: "latin")
                }
            }
        receiver = r
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(r, IntentFilter(ACTION_START), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(r, IntentFilter(ACTION_START))
        }
    }

    private fun run(name: String) {
        running = true
        script.value = name
        // Let the script switch land before counting frames.
        main.postDelayed(
            {
                recorder.reset()
                val startedAt = SystemClock.uptimeMillis()
                var left = FRAMES
                val tick =
                    object : Choreographer.FrameCallback {
                        override fun doFrame(frameTimeNanos: Long) {
                            frame.value = frame.value + 1
                            if (--left > 0) {
                                Choreographer.getInstance().postFrameCallback(this)
                            } else {
                                val ms = SystemClock.uptimeMillis() - startedAt
                                main.postDelayed(
                                    {
                                        recorder.dump(
                                            "\"script\":\"$name\",\"rows\":$ROWS,\"textFrames\":$FRAMES,\"runMs\":$ms"
                                        )
                                        Log.i(FrameMetricsRecorder.TAG, "done")
                                        running = false
                                    },
                                    300,
                                )
                            }
                        }
                    }
                Choreographer.getInstance().postFrameCallback(tick)
            },
            500,
        )
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        receiver?.let { runCatching { unregisterReceiver(it) } }
        recorder.stop()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "crow.textrtl.START"
        const val ROWS = 40
        const val FRAMES = 600
    }
}

private val Words =
    mapOf(
        "latin" to
            listOf(
                "account",
                "settings",
                "message",
                "network",
                "privacy",
                "storage",
                "battery",
                "display",
                "sound",
                "update",
                "profile",
                "history",
                "contacts",
                "calendar",
                "camera",
                "gallery",
                "download",
                "language",
                "keyboard",
                "security",
            ),
        "arabic" to
            listOf(
                "الحساب",
                "الإعدادات",
                "رسالة",
                "الشبكة",
                "الخصوصية",
                "التخزين",
                "البطارية",
                "الشاشة",
                "الصوت",
                "تحديث",
                "الملف",
                "السجل",
                "جهات",
                "التقويم",
                "الكاميرا",
                "المعرض",
                "تنزيل",
                "اللغة",
                "لوحة",
                "الأمان",
            ),
        "hebrew" to
            listOf(
                "חשבון",
                "הגדרות",
                "הודעה",
                "רשת",
                "פרטיות",
                "אחסון",
                "סוללה",
                "תצוגה",
                "צליל",
                "עדכון",
                "פרופיל",
                "היסטוריה",
                "אנשי",
                "לוח",
                "מצלמה",
                "גלריה",
                "הורדה",
                "שפה",
                "מקלדת",
                "אבטחה",
            ),
    )

/** Row [row]'s text on frame [f]: three words and a number, new on every frame. */
private fun label(script: String, row: Int, f: Int): String {
    val words = Words[if (script == "latin-slow") "latin" else script] ?: Words.getValue("latin")
    val n = words.size
    val text =
        words[(row * 7 + f) % n] +
            " " +
            words[(row * 11 + 3 * f) % n] +
            " " +
            words[(row * 13 + 5 * f) % n] +
            " " +
            (f * 64 + row)
    return if (script == "latin-slow") "﻿" + text else text
}

@Ui
private fun Labels(frame: Read<Int>, script: Read<String>) {
    Column(Modifier.fillMaxSize().background(0xFFFFFFFF.toInt()).padding(16.dp)) {
        for (row in 0 until TextActivity.ROWS) {
            Text(
                label(script.value, row, frame.value),
                style = TextStyle(fontSize = 14.sp),
                maxLines = 1,
            )
        }
    }
}
