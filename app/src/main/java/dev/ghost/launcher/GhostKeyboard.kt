package dev.ghost.launcher

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * GhostShell's own frosted-glass keyboard for the command bar (Android doesn't let apps restyle
 * the system keyboard). Letters with shift / caps lock, a numbers & symbols layer, backspace that
 * repeats while held, and a row of MIYA suggestions on top.
 */
class GhostKeyboard(
    context: Context,
    private val target: EditText,
    private val onGo: () -> Unit,
    private val onMic: () -> Unit,
    private val onSystemKeyboard: () -> Unit,
    private val onHide: () -> Unit,
) : LinearLayout(context) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()
    private val ui = Handler(Looper.getMainLooper())

    private enum class Shift { OFF, ONCE, LOCK }
    private var shift = Shift.OFF
    private var symbols = false
    private var lastShiftTap = 0L
    private val keyArea = LinearLayout(context).apply { orientation = VERTICAL }

    companion object {
        private val LETTERS = listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")
        private val SYMBOLS = listOf("1234567890", "@#\$%&-+()/", "*\"':;!?")
        private val SUGGESTIONS = listOf(
            "remind me in " to "remind me in…", "set an alarm for " to "alarm", "set a timer for " to "timer",
            "weather in " to "weather", "look" to "look", "notes" to "notes", "todo add " to "to-do", "open " to "open…",
        )
        private const val KEY_H = 50f
        private const val GAP = 6f
    }

    init {
        orientation = VERTICAL
        setPadding(dp(10f), dp(10f), dp(10f), dp(12f))
        background = GradientDrawable().apply {
            setColor(Color.argb(228, 3, 16, 26))
            setStroke(dp(1f), Color.argb(60, 127, 233, 255))
            cornerRadius = dp(26f).toFloat()
        }
        isClickable = true // swallow taps between keys
        addView(suggestionRow(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10f) })
        addView(keyArea, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        build()
    }

    // ---------- look ----------

    private fun glass(fill: Int, pressed: Int, stroke: Int, radius: Float = 12f) = StateListDrawable().apply {
        fun shape(c: Int) = GradientDrawable().apply { setColor(c); setStroke(dp(1f), stroke); cornerRadius = dp(radius).toFloat() }
        addState(intArrayOf(android.R.attr.state_pressed), shape(pressed))
        addState(intArrayOf(), shape(fill))
    }

    private val letterBg get() = glass(Color.argb(23, 127, 233, 255), Color.argb(90, 127, 233, 255), Color.argb(56, 127, 233, 255))
    private val specialBg get() = glass(Color.argb(10, 127, 233, 255), Color.argb(70, 127, 233, 255), Color.argb(76, 127, 233, 255))
    private val accentBg get() = glass(Color.argb(82, 127, 233, 255), Color.argb(150, 127, 233, 255), Color.argb(110, 127, 233, 255))

    private fun keyView(label: String, sizeSp: Float, bg: android.graphics.drawable.Drawable, desc: String = label) =
        TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(AuroraView.FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            background = bg
            contentDescription = desc
            isSoundEffectsEnabled = false
        }

    // ---------- layout ----------

    private fun suggestionRow(): View {
        val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val chips = LinearLayout(context).apply { orientation = HORIZONTAL }
        for ((insert, label) in SUGGESTIONS) {
            chips.addView(TextView(context).apply {
                text = label
                setTextColor(AuroraView.FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
                background = glass(Color.argb(26, 127, 233, 255), Color.argb(90, 127, 233, 255), Color.argb(64, 127, 233, 255), 16f)
                setOnClickListener { tap(this); setText(insert) }
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8f) })
        }
        row.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(chips) },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(keyView("⌨", 17f, specialBg, "Use the system keyboard").apply {
            setTextColor(AuroraView.DIM)
            setOnClickListener { tap(this); onSystemKeyboard() }
        }, LayoutParams(dp(44f), dp(34f)).apply { marginStart = dp(6f) })
        row.addView(keyView("⌄", 18f, specialBg, "Hide keyboard").apply {
            setTextColor(AuroraView.DIM)
            setOnClickListener { tap(this); onHide() }
        }, LayoutParams(dp(44f), dp(34f)).apply { marginStart = dp(6f) })
        return row
    }

    private fun build() {
        keyArea.removeAllViews()
        val rows = if (symbols) SYMBOLS else LETTERS
        rows.forEachIndexed { r, chars ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
            // Row 2 is indented half a key, as on a normal keyboard.
            if (r == 1 && !symbols) row.addView(View(context), LayoutParams(0, 1, 0.5f))
            if (r == 2) row.addView(if (symbols) spacerKey(1.5f) else shiftKey(), weighted(1.5f))
            for (ch in chars) {
                val shown = if (!symbols && shift != Shift.OFF) ch.uppercaseChar() else ch
                row.addView(keyView(shown.toString(), 20f, letterBg).apply {
                    setOnClickListener { tap(this); type(shown.toString()) }
                }, weighted(1f))
            }
            if (r == 1 && !symbols) row.addView(View(context), LayoutParams(0, 1, 0.5f))
            if (r == 2) row.addView(backspaceKey(), weighted(1.5f))
            keyArea.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(KEY_H)).apply { bottomMargin = dp(GAP) })
        }
        val bottom = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
        bottom.addView(keyView(if (symbols) "ABC" else "?123", 15f, specialBg).apply {
            setOnClickListener { tap(this); symbols = !symbols; build() }
        }, weighted(1.5f))
        bottom.addView(android.widget.ImageView(context).apply {
            setImageDrawable(MicDrawable(AuroraView.FG, 2f * d))
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(0, dp(12f), 0, dp(12f))
            background = accentBg
            contentDescription = "Talk to Miya"
            setOnClickListener { tap(this); onMic() }
        }, weighted(1f))
        bottom.addView(keyView("space", 15f, letterBg).apply {
            setTextColor(AuroraView.DIM)
            setOnClickListener { tap(this); type(" ") }
        }, weighted(5f))
        bottom.addView(keyView(if (symbols) "," else ".", 18f, specialBg).apply {
            setOnClickListener { tap(this); type(if (symbols) "," else ".") }
        }, weighted(1f))
        bottom.addView(keyView("go ⏎", 15f, accentBg, "Send").apply {
            setOnClickListener { tap(this); onGo() }
        }, weighted(1.5f))
        keyArea.addView(bottom, LayoutParams(LayoutParams.MATCH_PARENT, dp(KEY_H)))
    }

    private fun weighted(w: Float) = LayoutParams(0, LayoutParams.MATCH_PARENT, w).apply {
        marginStart = dp(GAP / 2); marginEnd = dp(GAP / 2)
    }

    private fun spacerKey(w: Float) = View(context)

    private fun shiftKey() = keyView(
        when (shift) { Shift.OFF -> "⇧"; Shift.ONCE -> "⬆"; Shift.LOCK -> "⇪" }, 18f,
        if (shift == Shift.OFF) specialBg else accentBg, "Shift",
    ).apply {
        setOnClickListener {
            tap(this)
            val now = System.currentTimeMillis()
            shift = when {
                shift == Shift.ONCE && now - lastShiftTap < 400 -> Shift.LOCK
                shift == Shift.OFF -> Shift.ONCE
                else -> Shift.OFF
            }
            lastShiftTap = now
            build()
        }
    }

    private val repeatDelete = object : Runnable {
        override fun run() { delete(); ui.postDelayed(this, 60) }
    }

    private fun backspaceKey() = keyView("⌫", 18f, specialBg, "Delete").apply {
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.isPressed = true; tap(v); delete(); ui.postDelayed(repeatDelete, 450) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; ui.removeCallbacks(repeatDelete) }
            }
            true
        }
    }

    // ---------- editing ----------

    private fun tap(v: View) { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

    private fun type(s: String) {
        val e = target.text
        val a = target.selectionStart.coerceAtLeast(0); val b = target.selectionEnd.coerceAtLeast(0)
        e.replace(minOf(a, b), maxOf(a, b), s)
        if (shift == Shift.ONCE && s.isNotBlank()) { shift = Shift.OFF; build() }
    }

    private fun delete() {
        val e = target.text
        val a = target.selectionStart.coerceAtLeast(0); val b = target.selectionEnd.coerceAtLeast(0)
        when {
            a != b -> e.delete(minOf(a, b), maxOf(a, b))
            a > 0 -> e.delete(Character.offsetByCodePoints(e, a, -1), a)
        }
    }

    private fun setText(s: String) {
        target.setText(s)
        target.setSelection(s.length)
    }

    /** Back to lower-case letters, e.g. after sending. */
    fun reset() {
        if (shift != Shift.OFF || symbols) { shift = Shift.OFF; symbols = false; build() }
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacks(repeatDelete)
        super.onDetachedFromWindow()
    }
}

/** A simple line-drawn microphone icon, so the mic key matches the glass style (emoji don't). */
class MicDrawable(private val color: Int, private val strokePx: Float) : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND
    }
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; val s = minOf(b.width(), b.height()) / 24f
        c.save(); c.translate(b.exactCenterX() - 12 * s, b.exactCenterY() - 12 * s); c.scale(s, s)
        p.color = color; p.strokeWidth = strokePx / s
        c.drawRoundRect(9f, 3f, 15f, 14f, 3f, 3f, p)
        c.drawArc(5f, 4f, 19f, 18f, 0f, 180f, false, p)
        c.drawLine(12f, 18f, 12f, 21f, p)
        c.restore()
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
