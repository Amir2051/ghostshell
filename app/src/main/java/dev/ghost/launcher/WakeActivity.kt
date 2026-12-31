package dev.ghost.launcher

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The prayer wake-up screen: shows over the lock screen (without unlocking anything), keeps the
 * screen on, and has one big "I'm up" button. Saying "I'm up" does the same.
 */
class WakeActivity : Activity() {
    companion object {
        @Volatile private var current: WakeActivity? = null

        fun update(prayer: String, attempt: Int) {
            current?.runOnUiThread { current?.show(prayer, attempt) }
        }

        fun close() { current?.runOnUiThread { current?.finish() } }
    }

    private lateinit var title: TextView
    private lateinit var sub: TextView
    private lateinit var clock: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        val cyan = Color.parseColor("#3DF5FF")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#05070D"))
            setPadding((32 * d).toInt(), 0, (32 * d).toInt(), 0)
        }
        clock = TextView(this).apply {
            setTextColor(Color.parseColor("#8FA9B8")); textSize = 22f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER
        }
        title = TextView(this).apply {
            setTextColor(cyan); textSize = 64f; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER; letterSpacing = 0.12f
            setShadowLayer(24 * d, 0f, 0f, cyan)
        }
        sub = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 22f; gravity = Gravity.CENTER
            setPadding(0, (12 * d).toInt(), 0, (48 * d).toInt())
        }
        val up = Button(this).apply {
            text = "I'M UP"
            textSize = 30f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#05070D"))
            background = GradientDrawable().apply { cornerRadius = 48 * d; setColor(cyan) }
            setPadding((64 * d).toInt(), (24 * d).toInt(), (64 * d).toInt(), (24 * d).toInt())
            setOnClickListener { if (!GhostService.wakeDismiss()) finish() }
        }
        root.addView(clock); root.addView(title); root.addView(sub); root.addView(up)
        setContentView(root)
        show(GhostService.wakingFor ?: "Prayer", 0)
    }

    private fun show(prayer: String, attempt: Int) {
        clock.text = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        title.text = prayer.uppercase(Locale.US)
        sub.text = (if (attempt > 1) "Still time to wake up · call $attempt\n" else "Time to wake up\n") +
            "Say \"I'm up\" or tap the button"
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    @Deprecated("back button")
    override fun onBackPressed() { /* only "I'm up" ends the wake-up */ }
}
