package dev.ghost.launcher

import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * "Orbit drawer": every app, in a glass panel that slides up over the home screen, sorted into
 * Comms, Media, Web, Tools, Games and Other. Each app is a glowing ring with a neon line glyph for
 * its kind; apps without a glyph keep their own icon, tinted in the section's colour.
 * Tap opens an app, long-press pins it to the dock. Swipe down, tap outside or press Back to close.
 */
class AppDrawer(context: Context) : FrameLayout(context) {

    class Entry(val label: String, val pkg: String, val icon: Bitmap?, val onOpen: () -> Unit, val onPin: () -> Unit)

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()

    private val panel = FrameLayout(context)
    private val sections = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(sections)
    }
    private val count = TextView(context)
    private var entries: List<Entry> = emptyList()
    var colorIcons = false
    val isOpen get() = visibility == View.VISIBLE

    init {
        visibility = View.GONE
        setBackgroundColor(Color.argb(150, 1, 6, 12))
        isClickable = true
        setOnClickListener { close() }

        panel.background = GradientDrawable().apply {
            cornerRadius = 30 * d
            colors = intArrayOf(Color.argb(235, 7, 26, 40), Color.argb(240, 3, 13, 22))
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            setStroke(dp(1f), Color.argb(80, 127, 233, 255))
        }
        panel.isClickable = true  // taps on the panel don't close it
        panel.elevation = 18 * d

        val head = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        head.addView(View(context).apply {
            background = GradientDrawable().apply { cornerRadius = 3 * d; setColor(Color.argb(110, 127, 233, 255)) }
        }, LinearLayout.LayoutParams(dp(54f), dp(5f)).apply { topMargin = dp(12f) })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(context).apply {
            text = "ALL APPS"; setTextColor(AuroraView.CYAN); letterSpacing = 0.3f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        count.apply { setTextColor(AuroraView.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f) }
        row.addView(count)
        head.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = dp(12f); leftMargin = dp(28f); rightMargin = dp(28f); bottomMargin = dp(6f)
        })
        panel.addView(head, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        panel.addView(scroll, LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { topMargin = dp(62f) })
        addView(panel, LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))

    }

    // Swipe down on the panel (when its list is at the top) to close it. Watched here, before any
    // child sees the touch, so icons and the scrolling list can't hide the start of the swipe.
    private var downY = 0f
    private var atTop = true
    private var dragging = false

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downY = e.rawY; dragging = false; atTop = scroll.scrollY == 0 }
            MotionEvent.ACTION_MOVE -> if (!dragging && atTop && scroll.scrollY == 0 && e.rawY - downY > 16 * d && e.y >= panel.top) {
                dragging = true
                val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel); cancel.recycle()
            }
        }
        if (!dragging) return super.dispatchTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> panel.translationY = max(0f, e.rawY - downY)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                if (panel.translationY > 110 * d) close() else panel.animate().translationY(0f).setDuration(160).start()
            }
        }
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        val lp = panel.layoutParams as LayoutParams
        val want = minOf(w - dp(48f), dp(1100f))
        val top = (h * if (h > w) 0.20f else 0.10f).toInt()
        if (lp.width != want || lp.topMargin != top) {
            lp.width = want; lp.topMargin = top; lp.bottomMargin = dp(14f)
            post { panel.layoutParams = lp; rebuild() }
        }
    }

    fun setApps(list: List<Entry>) {
        entries = list
        if (isOpen) rebuild()
    }

    fun open() {
        if (isOpen) return
        rebuild()
        visibility = View.VISIBLE
        alpha = 0f
        panel.translationY = height * 0.5f
        animate().alpha(1f).setDuration(180).start()
        panel.animate().translationY(0f).setDuration(260).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        scroll.scrollTo(0, 0)
    }

    fun close() {
        if (!isOpen) return
        panel.animate().translationY(height * 0.6f).setDuration(200).start()
        animate().alpha(0f).setDuration(200).withEndAction { visibility = View.GONE; panel.translationY = 0f }.start()
    }

    // ---------------------------------------------------------------- layout

    private class Section(val title: String, val color: Int)
    private val SECTIONS = listOf(
        Section("COMMS", AuroraView.CYAN),
        Section("MEDIA", Color.rgb(190, 120, 255)),
        Section("WEB", Color.rgb(110, 255, 170)),
        Section("TOOLS", Color.rgb(255, 120, 210)),
        Section("GAMES", Color.rgb(255, 196, 92)),
        Section("OTHER", Color.rgb(160, 200, 230)),
    )

    private fun rebuild() {
        sections.removeAllViews()
        count.text = "${entries.size} apps"
        val panelW = (panel.layoutParams?.width ?: 0).takeIf { it > 0 } ?: (width - dp(48f))
        val cellW = dp(98f)
        val cols = max(3, (panelW - dp(40f)) / cellW)
        val grouped = entries.groupBy { sectionOf(it) }
        for ((i, sec) in SECTIONS.withIndex()) {
            val items = grouped[i] ?: continue
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), dp(10f), dp(12f), dp(8f))
                background = GradientDrawable().apply {
                    cornerRadius = 20 * d
                    setColor(Color.argb(12, 127, 233, 255)); setStroke(dp(1f), Color.argb(40, 127, 233, 255))
                }
            }
            box.addView(TextView(context).apply {
                text = "${sec.title}  ·  ${items.size}"; setTextColor(sec.color); letterSpacing = 0.25f
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = dp(8f); bottomMargin = dp(8f) })
            val rows = ceil(items.size / cols.toFloat()).toInt()
            for (r in 0 until rows) {
                val line = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0 until cols) {
                    val e = items.getOrNull(r * cols + c)
                    line.addView(if (e == null) View(context) else cell(e, sec.color, (r * cols + c) * 0.37f),
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }
                box.addView(line, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10f) })
            }
            sections.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                leftMargin = dp(18f); rightMargin = dp(18f); bottomMargin = dp(12f)
            })
        }
        sections.addView(View(context), LinearLayout.LayoutParams(MATCH_PARENT, dp(20f)))
    }

    private fun cell(e: Entry, color: Int, phase: Float): View {
        val v = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true; contentDescription = e.label
            setOnClickListener { close(); e.onOpen() }
            setOnLongClickListener { e.onPin(); true }
            setPadding(0, dp(4f), 0, dp(2f))
        }
        v.addView(NeonIcon(context, glyphFor(e), e.icon, color, phase, colorIcons), LinearLayout.LayoutParams(dp(64f), dp(64f)))
        v.addView(TextView(context).apply {
            text = e.label; setTextColor(AuroraView.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(92f), WRAP_CONTENT).apply { topMargin = dp(3f) })
        return v
    }

    // ---------------------------------------------------------------- sorting

    private fun has(e: Entry, vararg words: String): Boolean {
        val s = (e.pkg + " " + e.label).lowercase()
        return words.any { it in s }
    }

    private fun sectionOf(e: Entry): Int {
        val cat = try {
            context.packageManager.getApplicationInfo(e.pkg, 0).category
        } catch (_: Exception) { ApplicationInfo.CATEGORY_UNDEFINED }
        return when {
            cat == ApplicationInfo.CATEGORY_GAME || has(e, "game", "chess", "puzzle") -> 4
            has(e, "chrome", "browser", "firefox", "brave", "opera", "edge", "internet", "facebook.katana", "instagram",
                "reddit", "twitter", "x.android", "pinterest", "linkedin") -> 2
            has(e, "messag", "mms", "whatsapp", "telegram", "signal", "discord", "slack", "dialer", "phone", "contact",
                "mail", "outlook", "messenger", "teams", "zoom", "skype", "meet", "duo", "viber", "line.android") ||
                cat == ApplicationInfo.CATEGORY_SOCIAL -> 0
            cat == ApplicationInfo.CATEGORY_AUDIO || cat == ApplicationInfo.CATEGORY_VIDEO || cat == ApplicationInfo.CATEGORY_IMAGE ||
                has(e, "music", "spotify", "youtube", "video", "camera", "gallery", "photo", "netflix", "player", "podcast",
                    "radio", "tiktok", "twitch", "prime", "disney", "recorder", "voice", "wansview") -> 1
            cat == ApplicationInfo.CATEGORY_MAPS || cat == ApplicationInfo.CATEGORY_NEWS ||
                has(e, "chrome", "browser", "firefox", "brave", "opera", "edge", "internet", "maps", "news", "drive", "cloud",
                    "store", "shop", "amazon", "ebay", "weather", "wiki", "reddit", "twitter", "facebook", "instagram", "x.android") -> 2
            cat == ApplicationInfo.CATEGORY_PRODUCTIVITY ||
                has(e, "setting", "clock", "alarm", "calendar", "calculator", "files", "myfiles", "note", "keep", "docs",
                    "sheets", "office", "word", "excel", "terminal", "termux", "tailscale", "vpn", "authenticator", "wallet",
                    "pay", "bank", "health", "fit", "remote", "smartthings", "tool", "scanner", "aegis") -> 3
            else -> 5
        }
    }

    private fun glyphFor(e: Entry): String? = when {
        has(e, "setting") -> "gear"
        has(e, "camera", "wansview") -> "camera"
        has(e, "gallery", "photo") -> "photo"
        has(e, "youtube", "video", "netflix", "player", "twitch", "prime", "disney", "tiktok") -> "play"
        has(e, "music", "spotify", "podcast", "radio", "sound") -> "music"
        has(e, "mail", "outlook") -> "mail"
        has(e, "dialer", "phone", "contact", "call") -> "phone"
        has(e, "messag", "mms", "whatsapp", "telegram", "signal", "discord", "slack", "chat", "messenger", "teams", "viber") -> "chat"
        has(e, "maps", "navigat", "waze") -> "map"
        has(e, "chrome", "browser", "firefox", "brave", "opera", "edge", "internet") -> "globe"
        has(e, "calendar") -> "cal"
        has(e, "clock", "alarm", "timer") -> "clock"
        has(e, "game", "chess", "puzzle") -> "game"
        has(e, "wallet", "pay", "bank") -> "wallet"
        has(e, "terminal", "termux", "shell") -> "term"
        has(e, "drive", "cloud", "onedrive", "dropbox") -> "cloud"
        has(e, "store", "shop", "amazon", "ebay") -> "cart"
        has(e, "book", "kindle", "read") -> "book"
        has(e, "battery", "power", "device care") -> "bolt"
        has(e, "tailscale", "vpn", "authenticator", "security", "aegis", "guard", "knox") -> "shield"
        has(e, "files", "myfiles", "file manager") -> "folder"
        has(e, "note", "keep", "docs", "word", "memo") -> "note"
        has(e, "calculator") -> "calc"
        has(e, "weather") -> "cloud"
        has(e, "news") -> "news"
        has(e, "health", "fit") -> "heart"
        else -> null
    }

    // ---------------------------------------------------------------- the icon

    /** A glowing ring with a slowly turning dashed halo and a neon glyph (or the app's own icon, tinted). */
    private class NeonIcon(context: Context, glyph: String?, private val bmp: Bitmap?, private val col: Int,
                           private val phase: Float, private val original: Boolean) : View(context) {
        private val dd = resources.displayMetrics.density
        private val paths = glyph?.let { Glyphs.get(it) }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = col; strokeWidth = 1.4f * dd }
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = col; alpha = 90; strokeWidth = 1f * dd
            pathEffect = DashPathEffect(floatArrayOf(4 * dd, 5 * dd), 0f)
        }
        private val fillP = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = col; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            if (!original) colorFilter = tint(col)
        }
        private val dst = RectF()
        private val m = Matrix()
        private val t0 = System.nanoTime()
        private var shaderFor = 0f

        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }  // for the glow (shadow layer on strokes)

        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val cx = w / 2; val cy = h / 2
            val r = minOf(w, h) / 2 - 7 * dd
            val t = (System.nanoTime() - t0) / 1e9f
            val glow = 0.5f + 0.5f * sin(t * 2.1f + phase)

            if (shaderFor != r) {
                shaderFor = r
                fillP.shader = RadialGradient(cx - r * 0.3f, cy - r * 0.4f, r * 1.4f,
                    intArrayOf(Color.argb(46, 255, 255, 255), Color.argb(22, Color.red(col), Color.green(col), Color.blue(col)), Color.argb(8, 0, 0, 0)),
                    floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            }
            c.drawCircle(cx, cy, r, fillP)
            ring.setShadowLayer((3 + 6 * glow) * dd, 0f, 0f, col)
            c.drawCircle(cx, cy, r, ring)
            c.save(); c.rotate((t * 26 + phase * 40) % 360, cx, cy)
            c.drawCircle(cx, cy, r + 4.5f * dd, halo)
            c.restore()

            if (paths != null) {
                // Glyphs are drawn in a 32 x 32 box.
                val s = r * 1.15f / 32f * 1.5f
                c.save(); c.translate(cx - 16 * s, cy - 16 * s); c.scale(s, s)
                line.strokeWidth = 1.8f
                line.setShadowLayer(2.5f + 2f * glow, 0f, 0f, col)
                for (p in paths) c.drawPath(p, line)
                c.restore()
            } else if (bmp != null) {
                val iw = r * 1.05f
                dst.set(cx - iw / 2, cy - iw / 2, cx + iw / 2, cy + iw / 2)
                c.drawBitmap(bmp, null, dst, bmpPaint)
            }
            if (isShown) postInvalidateDelayed(50)
        }

        companion object {
            fun tint(col: Int): ColorMatrixColorFilter {
                val r = Color.red(col) / 255f; val g = Color.green(col) / 255f; val b = Color.blue(col) / 255f
                return ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
                    0.299f * r * 1.3f, 0.587f * r * 1.3f, 0.114f * r * 1.3f, 0f, 20f * r,
                    0.299f * g * 1.3f, 0.587f * g * 1.3f, 0.114f * g * 1.3f, 0f, 20f * g,
                    0.299f * b * 1.3f, 0.587f * b * 1.3f, 0.114f * b * 1.3f, 0f, 20f * b,
                    0f, 0f, 0f, 1f, 0f)))
            }
        }
    }
}

/** Neon line glyphs (32 x 32 box), written as small SVG fragments and parsed once. */
object Glyphs {
    private val SRC = mapOf(
        "chat" to listOf("M7 9h18v11H14l-5 4v-4H7z"),
        "camera" to listOf("R6 10 20 14 3", "C16 17 4", "M12 10l2-3h4l2 3"),
        "music" to listOf("M13 22V9l11-2v13", "C10 22 3", "C21 20 3"),
        "map" to listOf("M16 26C16 26 9 19 9 14A7 7 0 0 1 23 14C23 19 16 26 16 26Z", "C16 14 2.5"),
        "globe" to listOf("C16 16 9", "M7 16h18M16 7c3 3 3 15 0 18M16 7c-3 3-3 15 0 18"),
        "gear" to listOf("C16 16 4", "M16 6v3M16 23v3M6 16h3M23 16h3M9 9l2 2M21 21l2 2M23 9l-2 2M11 21l-2 2"),
        "mail" to listOf("R6 9 20 14 2", "M6 10l10 7 10-7"),
        "shield" to listOf("M16 6l9 3v6c0 6-4 9-9 11-5-2-9-5-9-11V9z", "M12 16l3 3 5-6"),
        "play" to listOf("R6 8 20 16 4", "M14 12l6 4-6 4z"),
        "cal" to listOf("R7 8 18 17 2", "M7 13h18M12 6v4M20 6v4"),
        "clock" to listOf("C16 16 9", "M16 11v5l3 3"),
        "game" to listOf("M9 12h14A4 4 0 0 1 27 16l-1 5a2 2 0 0 1-3 1l-3-3h-8l-3 3a2 2 0 0 1-3-1l-1-5A4 4 0 0 1 9 12z", "M11 15v4M9 17h4"),
        "wallet" to listOf("R6 9 20 15 3", "M20 15h6v4h-6z"),
        "phone" to listOf("M10 7l4 1 1 5-2 2c1.5 2.5 2.5 3.5 5 5l2-2 5 1 1 4c-1 2-3 2-5 2C14 25 7 18 7 12c0-2 0-4 3-5z"),
        "photo" to listOf("R6 8 20 16 3", "C12 14 2", "M6 21l6-5 5 4 4-3 5 4"),
        "term" to listOf("R6 8 20 16 3", "M10 13l3 3-3 3M15 19h6"),
        "cloud" to listOf("M10 22h13a5 5 0 0 0 0-10a7 7 0 0 0-13 2a4 4 0 0 0 0 8z"),
        "cart" to listOf("M6 8h3l3 11h11l2-8H11", "C13 23 1.6", "C22 23 1.6"),
        "book" to listOf("M8 8h7a3 3 0 0 1 3 3v14a3 3 0 0 0-3-3H8z", "M18 11a3 3 0 0 1 3-3h3v14h-3a3 3 0 0 0-3 3"),
        "bolt" to listOf("M17 6l-8 12h6l-1 8 8-12h-6z"),
        "folder" to listOf("M6 10a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H8a2 2 0 0 1-2-2z"),
        "note" to listOf("R8 6 16 20 2", "M12 12h8M12 16h8M12 20h5"),
        "calc" to listOf("R8 6 16 20 3", "M11 10h10M12 15h2M18 15h2M12 20h2M18 20h2"),
        "news" to listOf("R6 8 20 16 2", "M10 12h6v5h-6zM19 12h3M19 15h3M10 20h12"),
        "heart" to listOf("M16 25C10 21 6 17.5 6 13a5 5 0 0 1 10-1a5 5 0 0 1 10 1c0 4.5-4 8-10 12z"),
        "apps" to listOf("R7 7 7 7 2", "R18 7 7 7 2", "R7 18 7 7 2", "R18 18 7 7 2"),
        // HUD panel controls
        "wifi" to listOf("M5 13a15 15 0 0 1 22 0", "M9.5 17.5a9 9 0 0 1 13 0", "M13.5 21.5a3.5 3.5 0 0 1 5 0", "C16 25.5 1.3"),
        "bt" to listOf("M10 11l12 10-6 5V6l6 5-12 10"),
        "plane" to listOf("M16 4.5c1.2 0 2 1 2 2.5V13l9 5v3l-9-2.5V24l3 2v2l-5-1.2-5 1.2v-2l3-2v-5.5L5 21v-3l9-5V7c0-1.5.8-2.5 2-2.5z"),
        "torch" to listOf("M11 5h10v4l-3 5v13h-4V14l-3-5z", "M16 17v3"),
        "rotate" to listOf("M24 13a9 9 0 0 0-15.5-3.5", "M8 5.5v4.5h4.5", "M8 19a9 9 0 0 0 15.5 3.5", "M24 26.5V22h-4.5"),
        "moon" to listOf("M20 5.5a10.5 10.5 0 1 0 6.5 15.5a8.5 8.5 0 0 1-6.5-15.5z"),
        "gear" to listOf("C16 16 4", "M16 5v4M16 23v4M5 16h4M23 16h4M8.2 8.2l2.8 2.8M21 21l2.8 2.8M8.2 23.8l2.8-2.8M21 11l2.8-2.8"),
        "sun" to listOf("C16 16 5", "M16 4v3M16 25v3M4 16h3M25 16h3M7.5 7.5l2 2M22.5 22.5l2 2M7.5 24.5l2-2M22.5 9.5l2-2"),
        "vol" to listOf("M6 13h5l6-5v16l-6-5H6z", "M21 12a5 5 0 0 1 0 8", "M24 9a9 9 0 0 1 0 14"),
        "lock" to listOf("R8 14 16 12 2", "M11 14v-3a5 5 0 0 1 10 0v3", "M16 19v3"),
        "mic" to listOf("R12 5 8 14 4", "M8 15a8 8 0 0 0 16 0", "M16 23v4M12 27h8"),
        "bell" to listOf("M10 22v-7a6 6 0 0 1 12 0v7l2 2H8z", "M14 26.5a2 2 0 0 0 4 0"),
    )
    private val cache = HashMap<String, List<Path>>()

    fun get(name: String): List<Path>? = SRC[name]?.let { src ->
        cache.getOrPut(name) { src.map { try { parse(it) } catch (e: Exception) { android.util.Log.w("Glyphs", "bad glyph $name: $it", e); Path() } } }
    }

    private fun parse(s: String): Path {
        val p = Path()
        val n by lazy { s.substring(1).trim().split(Regex("[ ,]+")).map { it.toFloat() } }
        when (s[0]) {
            'R' -> p.addRoundRect(RectF(n[0], n[1], n[0] + n[2], n[1] + n[3]), n[4], n[4], Path.Direction.CW)
            'C' -> p.addCircle(n[0], n[1], n[2], Path.Direction.CW)
            else -> svg(s, p)
        }
        return p
    }

    /** A small SVG path parser: M L H V C Q A Z, absolute and relative. */
    private fun svg(d: String, p: Path) {
        val tok = Regex("[MmLlHhVvCcQqAaZz]|-?\\d*\\.?\\d+").findAll(d).map { it.value }.toList()
        var i = 0
        var cmd = 'M'
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        fun num() = tok[i++].toFloat()
        while (i < tok.size) {
            if (tok[i][0].isLetter()) cmd = tok[i++][0]
            val rel = cmd.isLowerCase()
            val ox = if (rel) x else 0f; val oy = if (rel) y else 0f
            when (cmd.uppercaseChar()) {
                'M' -> { x = ox + num(); y = oy + num(); p.moveTo(x, y); sx = x; sy = y; cmd = if (rel) 'l' else 'L' }
                'L' -> { x = ox + num(); y = oy + num(); p.lineTo(x, y) }
                'H' -> { x = ox + num(); p.lineTo(x, y) }
                'V' -> { y = oy + num(); p.lineTo(x, y) }
                'C' -> {
                    val a = ox + num(); val b = oy + num(); val c2 = ox + num(); val d2 = oy + num()
                    x = ox + num(); y = oy + num(); p.cubicTo(a, b, c2, d2, x, y)
                }
                'Q' -> { val a = ox + num(); val b = oy + num(); x = ox + num(); y = oy + num(); p.quadTo(a, b, x, y) }
                'A' -> {
                    val rx = num(); val ry = num(); val rot = num(); val large = num() != 0f; val sweep = num() != 0f
                    val nx = ox + num(); val ny = oy + num()
                    arc(p, x, y, rx, ry, rot, large, sweep, nx, ny); x = nx; y = ny
                }
                'Z' -> { p.close(); x = sx; y = sy }
            }
        }
    }

    /** SVG elliptical arc to cubic curves (rotation is ignored: the glyphs only use circles). */
    private fun arc(p: Path, x0: Float, y0: Float, rxIn: Float, ryIn: Float, @Suppress("UNUSED_PARAMETER") rot: Float,
                    large: Boolean, sweep: Boolean, x1: Float, y1: Float) {
        if (x0 == x1 && y0 == y1) return
        var rx = abs(rxIn); var ry = abs(ryIn)
        val dx = (x0 - x1) / 2; val dy = (y0 - y1) / 2
        val lam = dx * dx / (rx * rx) + dy * dy / (ry * ry)
        if (lam > 1) { rx *= sqrt(lam); ry *= sqrt(lam) }
        val num = rx * rx * ry * ry - rx * rx * dy * dy - ry * ry * dx * dx
        val den = rx * rx * dy * dy + ry * ry * dx * dx
        var co = sqrt(max(0f, num / den))
        if (large == sweep) co = -co
        val cxp = co * rx * dy / ry; val cyp = -co * ry * dx / rx
        val cx = cxp + (x0 + x1) / 2; val cy = cyp + (y0 + y1) / 2
        fun ang(ux: Float, uy: Float, vx: Float, vy: Float): Float {
            val dot = ux * vx + uy * vy; val len = sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy))
            val a = acos((dot / len).coerceIn(-1f, 1f))
            return if (ux * vy - uy * vx < 0) -a else a
        }
        val t1 = ang(1f, 0f, (dx - cxp) / rx, (dy - cyp) / ry)
        var dt = ang((dx - cxp) / rx, (dy - cyp) / ry, (-dx - cxp) / rx, (-dy - cyp) / ry)
        if (!sweep && dt > 0) dt -= (2 * Math.PI).toFloat() else if (sweep && dt < 0) dt += (2 * Math.PI).toFloat()
        val segs = ceil(abs(dt) / (Math.PI / 2)).toInt().coerceAtLeast(1)
        val step = dt / segs
        val k = 4f / 3f * tan(step / 4)
        var a = t1
        for (s in 0 until segs) {
            val c1 = cos(a); val s1 = sin(a); val c2 = cos(a + step); val s2 = sin(a + step)
            p.cubicTo(cx + rx * (c1 - k * s1), cy + ry * (s1 + k * c1),
                cx + rx * (c2 + k * s2), cy + ry * (s2 - k * c2),
                cx + rx * c2, cy + ry * s2)
            a += step
        }
    }
}
