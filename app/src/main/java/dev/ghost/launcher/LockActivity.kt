package dev.ghost.launcher

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Hacker lock screen shown over Samsung's keyguard whenever the screen turns on.
 * Samsung's lock (PIN/fingerprint) stays in force underneath: touching the fingerprint sensor
 * unlocks it, and swiping up asks Samsung to show its unlock prompt.
 */
class LockActivity : Activity() {

    companion object {
        @Volatile var showing = false
        @Volatile private var current: LockActivity? = null

        /** Shows a voice ID status line on the lock screen. */
        fun voiceStatus(msg: String) { current?.let { a -> a.ui.post { a.voiceLine.text = msg } } }

        /** Voice ID passed: show it, then ask Android for the fingerprint/PIN step. */
        fun voiceGranted(msg: String) {
            current?.let { a -> a.ui.post { a.voiceLine.text = msg; a.ui.postDelayed({ a.authenticate() }, 900) } }
        }
        fun show(ctx: Context) {
            ctx.startActivity(
                Intent(ctx, LockActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            )
        }
    }

    private val green = Color.rgb(0, 255, 102)
    private val dim = Color.rgb(0, 150, 60)
    private val ui = Handler(Looper.getMainLooper())
    private val km by lazy { getSystemService(KEYGUARD_SERVICE) as KeyguardManager }

    private lateinit var matrix: MatrixView
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var info: TextView
    private lateinit var hint: TextView
    private lateinit var voiceLine: TextView
    private var downY = 0f

    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = leave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        buildUi()
        registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT))
    }

    override fun onStart() { super.onStart(); current = this }
    override fun onStop() { if (current === this) current = null; super.onStop() }

    override fun onResume() {
        super.onResume()
        showing = true
        hideBars()
        ui.post(tick)
        typeHint()
    }

    override fun onPause() {
        super.onPause()
        showing = false
        ui.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(unlocked)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Fingerprint unlocked the keyguard behind us: nothing left to guard.
        if (hasFocus && !km.isKeyguardLocked && seenLocked) leave()
        if (km.isKeyguardLocked) seenLocked = true
    }

    private var seenLocked = false

    @Deprecated("Lock screen ignores back")
    override fun onBackPressed() {}

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun mono(size: Float, color: Int) = TextView(this).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private val aurora by lazy { getSharedPreferences("ghost", MODE_PRIVATE).getString("theme", "aurora") != "classic" }

    private fun buildUi() {
        if (aurora) { buildAurora(); return }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        matrix = MatrixView(this)
        root.addView(matrix, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(140), dp(24), dp(80))
        }
        col.addView(mono(14f, dim).apply { text = "GHOST//SHELL — SECURE TERMINAL" })
        clock = mono(96f, green).apply { setShadowLayer(sp(12f), 0f, 0f, Color.argb(200, 0, 255, 102)) }
        col.addView(clock, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(24) })
        date = mono(20f, green)
        col.addView(date)
        info = mono(14f, dim)
        col.addView(info, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(18) })

        col.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        col.addView(mono(22f, green).apply { text = "[ SYSTEM LOCKED ]" })
        hint = mono(15f, green)
        col.addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        voiceLine = mono(15f, Color.rgb(0, 220, 255)).apply {
            text = if (VoiceId.enrolled(this@LockActivity)) "[ 🎤 tap here or say the wake word for voice ID ]" else ""
            setPadding(dp(8), dp(14), dp(8), dp(14))
            setOnClickListener { if (!GhostService.verifyNow()) text = "> voice service not running" }
        }
        col.addView(voiceLine, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(18) })
        col.addView(mono(13f, dim).apply { text = "▲ swipe up for PIN ▲" },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(28) })

        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = e.y
                MotionEvent.ACTION_UP -> if (downY - e.y > dp(120)) authenticate()
            }
            true
        }
        setContentView(root)
    }

    /** Aurora lock: same glass/orb look as the home screen, orb labelled LOCKED. */
    private fun buildAurora() {
        val root = FrameLayout(this)
        matrix = MatrixView(this)
        val voiceOk = VoiceId.enrolled(this)
        root.addView(AuroraView(this).apply {
            state = { AuroraView.State("sleep", "LOCKED",
                if (voiceOk) "tap the orb for voice ID" else "fingerprint or swipe up") }
            onOrbTap = { if (voiceOk && !GhostService.verifyNow()) voiceLine.text = "voice service not running" }
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        fun label(size: Float, color: Int) = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color); gravity = Gravity.CENTER
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), 0, dp(24), dp(48))
        }
        // The background draws the clock; these stay for the shared tick code.
        clock = label(1f, Color.TRANSPARENT); date = label(1f, Color.TRANSPARENT)
        info = label(15f, AuroraView.DIM)
        col.addView(info)
        hint = label(15f, AuroraView.FG)
        col.addView(hint, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        voiceLine = label(15f, AuroraView.CYAN)
        col.addView(voiceLine, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        col.addView(label(13f, AuroraView.DIM).apply {
            text = "⌃  swipe up for PIN"
            setPadding(dp(26), dp(10), dp(26), dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.argb(26, 127, 233, 255)); setStroke(dp(1), Color.argb(72, 127, 233, 255)); cornerRadius = dp(22).toFloat()
            }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(26) })
        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> downY = e.y
                MotionEvent.ACTION_UP -> if (downY - e.y > dp(120)) authenticate()
            }
            true
        }
        setContentView(root)
    }

    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEE dd MMM yyyy", Locale.getDefault())

    private val tick = object : Runnable {
        override fun run() {
            val now = Date()
            clock.text = clockFmt.format(now)
            date.text = dateFmt.format(now).uppercase()
            val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val charging = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            val vox = if (GhostService.listening) "VOX listening" else "VOX off"
            info.text = if (aurora) "Battery $level%${if (charging) " ⚡" else ""}   ·   ${if (GhostService.listening) "voice on" else "voice off"}"
                else "PWR $level%${if (charging) " ⚡" else ""}   ·   $vox"
            ui.postDelayed(this, 1000)
        }
    }

    private fun typeHint() {
        val msg = if (aurora) "Touch the fingerprint sensor to unlock" else "> touch fingerprint sensor to authenticate_"
        hint.text = ""
        msg.forEachIndexed { i, _ -> ui.postDelayed({ hint.text = msg.substring(0, i + 1) }, 30L * i) }
    }

    fun authenticate() {
        if (!km.isKeyguardLocked) { leave(); return }
        km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = leave()
        })
    }

    private fun leave() {
        if (isFinishing) return
        finish()
        overridePendingTransition(0, android.R.anim.fade_out)
    }
}
