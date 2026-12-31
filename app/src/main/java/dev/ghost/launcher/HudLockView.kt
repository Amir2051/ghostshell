package dev.ghost.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Animated HUD lock screen in the style of a film AI's interface: an arc-reactor of rotating rings
 * around the clock (tick ring with a sweeping second marker, segmented arcs, a radar sweep, a
 * seconds arc and a turning reactor core), a shimmering hex grid, drifting particles, live panels
 * (power gauge, systems, a scrolling security log) and an animated fingerprint / swipe-up prompt.
 * Rings draw in when the screen turns on and spin up while authenticating.
 * Tap the core for voice ID; swipe up for the PIN.
 */
class HudLockView(context: Context) : View(context) {

    // Live data, set by LockActivity.
    var battery = -1
    var charging = false
    var voiceOn = false
    var voiceEnrolled = false
    var brain = "GHOST · PC"
    /** A status line shown above the prompt (voice ID progress). */
    var message = ""
    var onCoreTap: (() -> Unit)? = null
    var onSwipeUp: (() -> Unit)? = null

    companion object {
        private val BG = Color.rgb(2, 8, 14)
        private val CY = Color.rgb(127, 233, 255)
        private val CY2 = Color.rgb(40, 170, 230)
        private val AMBER = Color.rgb(255, 184, 77)
        private val FG = Color.rgb(223, 248, 255)
        private val DIM = Color.rgb(98, 150, 170)
        private val RED = Color.rgb(255, 92, 120)
        private fun a(c: Int, alpha: Int) = Color.argb(alpha.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
    }

    private val d = resources.displayMetrics.density
    private val t0 = System.nanoTime()
    private var authAt = -100f
    private val reduceMotion get() =
        android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thin = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    private val light = Typeface.create("sans-serif-light", Typeface.NORMAL)
    private val mono = Typeface.MONOSPACE
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val oval = RectF()
    private val path = Path()
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEE · d MMM yyyy", Locale.getDefault())

    // Hex grid and particles, built for the view size.
    private var hexLines = FloatArray(0)
    private var hexCentres = FloatArray(0)
    private class Dot(var x: Float, var y: Float, val vy: Float, val r: Float, val ph: Float)
    private val dots = ArrayList<Dot>()
    private var sweep: SweepGradient? = null
    private var sweepR = 0f

    private val log = listOf(
        "biometric channel armed", "voice print standby", "perimeter cameras: watching", "uplink to PC: secure",
        "neural core idle · 0.4%", "encryption: AES-256 active", "intrusion sensors nominal", "wake word listener ready",
        "session sealed", "awaiting authorised user",
    )

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        // Flat-topped hexagons.
        val s = 34 * d
        val hw = s * sqrt(3f)
        val lines = ArrayList<Float>(); val centres = ArrayList<Float>()
        var row = 0; var y = -s
        while (y < h + s) {
            var x = if (row % 2 == 0) 0f else hw / 2
            while (x < w + hw) {
                centres += x; centres += y
                for (k in 0 until 3) {  // three edges per hex (the rest come from neighbours)
                    val a1 = (PI / 3 * k + PI / 6).toFloat(); val a2 = (PI / 3 * (k + 1) + PI / 6).toFloat()
                    lines += x + s * cos(a1); lines += y + s * sin(a1); lines += x + s * cos(a2); lines += y + s * sin(a2)
                }
                x += hw
            }
            y += s * 1.5f; row++
        }
        hexLines = lines.toFloatArray(); hexCentres = centres.toFloatArray()
        dots.clear()
        val rnd = Random(11)
        repeat(70) { dots += Dot(rnd.nextFloat() * w, rnd.nextFloat() * h, (6 + rnd.nextFloat() * 18) * d, (0.8f + rnd.nextFloat() * 1.8f) * d, rnd.nextFloat() * 6f) }
        sweep = null
    }

    /** Spin the rings up and show AUTHENTICATING for a moment. */
    fun pulse() { authAt = now() }

    private fun now() = (System.nanoTime() - t0) / 1e9f

    // ---- layout ----
    private val portrait get() = height >= width
    private fun cx() = if (portrait) width / 2f else width * 0.5f
    private fun cy() = if (portrait) height * 0.36f else height * 0.47f
    private fun R() = if (portrait) width * 0.30f else height * 0.27f

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val t = if (reduceMotion) 3f else now()
        val intro = ease((t / 1.6f).coerceIn(0f, 1f))
        val auth = (1f - (t - authAt) / 2.2f).coerceIn(0f, 1f)
        val spin = t + auth * 3f * (t - authAt).coerceAtLeast(0f)  // rings run faster while authenticating
        val cx = cx(); val cy = cy(); val R = R()

        background(c, w, h, t, cx, cy, R)
        topBar(c, w, t)

        c.save()
        val sc = 0.85f + 0.15f * intro
        c.scale(sc, sc, cx, cy)
        reactor(c, t, spin, intro, auth, cx, cy, R)
        c.restore()
        centreText(c, t, intro, auth, cx, cy, R)

        panels(c, w, h, t, intro, cx, cy, R)
        operator(c, w, h, t, intro, cy, R)
        prompt(c, w, h, t, auth)

        postInvalidateOnAnimation()
    }

    private fun ease(p: Float) = 1 - (1 - p) * (1 - p) * (1 - p)

    // ---------------------------------------------------------------- background
    private fun background(c: Canvas, w: Float, h: Float, t: Float, cx: Float, cy: Float, R: Float) {
        c.drawColor(BG)
        fill.shader = RadialGradient(cx, cy, R * 2.6f, intArrayOf(a(CY2, 55), a(CY2, 12), Color.TRANSPARENT), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, fill); fill.shader = null

        // Hex grid: a slow wave of light ripples outward from the reactor.
        stroke.strokeWidth = 1f * d; stroke.pathEffect = null
        stroke.color = a(CY, 14); c.drawLines(hexLines, stroke)
        fill.color = CY
        var i = 0
        while (i < hexCentres.size) {
            val x = hexCentres[i]; val y = hexCentres[i + 1]
            val dist = hypot(x - cx, y - cy)
            val wave = sin(dist / (90 * d) - t * 1.4f)
            if (wave > 0.82f) { fill.alpha = ((wave - 0.82f) / 0.18f * 70).toInt(); c.drawCircle(x, y, 1.6f * d, fill) }
            i += 2
        }
        // Drifting particles.
        for (p in dots) {
            p.y -= p.vy / 60f
            if (p.y < -10) { p.y = h + 10; p.x = Random.nextFloat() * w }
            fill.color = a(CY, (60 + 90 * (0.5f + 0.5f * sin(t * 2 + p.ph))).toInt())
            c.drawCircle(p.x, p.y, p.r, fill)
        }
        // Scanline glint across the screen.
        val sy = ((t / 7f) % 1f) * (h + 200 * d) - 100 * d
        fill.shader = LinearGradient(0f, sy - 60 * d, 0f, sy + 60 * d, intArrayOf(Color.TRANSPARENT, a(CY, 16), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        c.drawRect(0f, sy - 60 * d, w, sy + 60 * d, fill); fill.shader = null
    }

    private fun topBar(c: Canvas, w: Float, t: Float) {
        val y = 46 * d; val pad = 32 * d
        text.textAlign = Paint.Align.LEFT; text.typeface = mono; text.textSize = 13 * d; text.letterSpacing = 0.25f
        text.color = a(CY, 200); c.drawText("GHOST//SHELL  ·  MIYA DEFENSE GRID", pad, y, text)
        text.textAlign = Paint.Align.RIGHT; text.color = a(AMBER, 230)
        c.drawText("SECURE", w - pad - 18 * d, y, text)
        fill.color = a(AMBER, (140 + 115 * abs(sin(t * 2.2f))).toInt()); c.drawCircle(w - pad - 6 * d, y - 4.5f * d, 4 * d, fill)
        // Divider with a travelling glint.
        stroke.strokeWidth = 1f * d; stroke.color = a(CY, 50); c.drawLine(pad, y + 16 * d, w - pad, y + 16 * d, stroke)
        val gx = pad + ((t / 3.5f) % 1f) * (w - 2 * pad)
        stroke.shader = LinearGradient(gx - 80 * d, 0f, gx + 80 * d, 0f, intArrayOf(Color.TRANSPARENT, CY, Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        stroke.strokeWidth = 2f * d; c.drawLine(max(pad, gx - 80 * d), y + 16 * d, min(w - pad, gx + 80 * d), y + 16 * d, stroke)
        stroke.shader = null
        text.textAlign = Paint.Align.CENTER; text.letterSpacing = 0f
    }

    // ---------------------------------------------------------------- the reactor
    private fun arc(c: Canvas, cx: Float, cy: Float, r: Float, start: Float, sweepDeg: Float, width: Float, color: Int, glow: Boolean = false) {
        oval.set(cx - r, cy - r, cx + r, cy + r)
        if (glow) {
            stroke.strokeWidth = width * 3.2f; stroke.color = a(color, 40); c.drawArc(oval, start, sweepDeg, false, stroke)
        }
        stroke.strokeWidth = width; stroke.color = color
        c.drawArc(oval, start, sweepDeg, false, stroke)
    }

    private val ringPath = android.graphics.Path()
    private val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }

    /** Text running around a circle, turned by [deg] degrees; repeated to fill the whole ring. */
    private fun codeRing(c: Canvas, cx: Float, cy: Float, r: Float, deg: Float, code: String, size: Float, color: Int) {
        if (Color.alpha(color) == 0) return
        codePaint.textSize = size; codePaint.color = color; codePaint.letterSpacing = 0.08f
        codePaint.setShadowLayer(6 * d, 0f, 0f, a(CY, 120))
        val circ = (2 * PI * r).toFloat()
        val unit = codePaint.measureText(code)
        val reps = max(1, (circ / unit).toInt())
        var line = code.repeat(reps)
        while (codePaint.measureText(line) < circ * 0.985f) line += " "
        ringPath.reset(); ringPath.addCircle(cx, cy, r, android.graphics.Path.Direction.CW)
        c.save(); c.rotate(deg % 360f, cx, cy)
        c.drawTextOnPath(line, ringPath, 0f, size * 0.35f, codePaint)
        c.restore()
        codePaint.clearShadowLayer()
    }

    private fun reactor(c: Canvas, t: Float, spin: Float, intro: Float, auth: Float, cx: Float, cy: Float, R: Float) {
        val accent = if (auth > 0f) blend(CY, AMBER, auth) else CY
        val drawIn = { k: Float -> ease(((intro * 1.6f) - k).coerceIn(0f, 1f)) }  // staggered draw-in per ring

        // a. Outer frame ring with four turning brackets.
        val ra = R * 1.34f
        stroke.pathEffect = null
        arc(c, cx, cy, ra, 0f, 360f * drawIn(0f), 1f * d, a(CY, 70))
        for (k in 0 until 4) arc(c, cx, cy, ra + 7 * d, spin * 8f + k * 90f, 28f * drawIn(0f), 3f * d, a(accent, 220), glow = true)
        // Small triangles pointing in, at the four brackets.
        fill.color = a(accent, 200)
        for (k in 0 until 4) {
            val ang = Math.toRadians((spin * 8f + k * 90f + 14f).toDouble())
            val x = cx + (ra + 20 * d) * cos(ang).toFloat(); val y = cy + (ra + 20 * d) * sin(ang).toFloat()
            path.reset(); val s = 6 * d
            val ux = cos(ang).toFloat(); val uy = sin(ang).toFloat()
            path.moveTo(x - ux * s, y - uy * s); path.lineTo(x + ux * s - uy * s, y + uy * s + ux * s); path.lineTo(x + ux * s + uy * s, y + uy * s - ux * s); path.close()
            c.drawPath(path, fill)
        }

        // b. Tick ring: 120 ticks, the ones near the second marker light up.
        val rb = R * 1.22f
        val cal = Calendar.getInstance()
        val secF = cal.get(Calendar.SECOND) + cal.get(Calendar.MILLISECOND) / 1000f
        val secAng = secF * 6f - 90f
        val ticks = (120 * drawIn(0.15f)).toInt()
        for (k in 0 until ticks) {
            val ang = k * 3f - 90f
            var diff = (secAng - ang) % 360f; if (diff < 0) diff += 360f
            val lit = if (diff < 60f) 1f - diff / 60f else 0f
            val long = k % 10 == 0
            val r1 = rb - (if (long) 14 else 7) * d
            val rad = Math.toRadians(ang.toDouble())
            stroke.strokeWidth = (if (long) 2.2f else 1.3f) * d
            stroke.color = if (lit > 0) blend(a(CY, 80), a(accent, 255), lit) else a(CY, if (long) 120 else 60)
            c.drawLine(cx + r1 * cos(rad).toFloat(), cy + r1 * sin(rad).toFloat(), cx + rb * cos(rad).toFloat(), cy + rb * sin(rad).toFloat(), stroke)
        }
        // Second marker.
        run {
            val rad = Math.toRadians(secAng.toDouble())
            val x = cx + (rb + 10 * d) * cos(rad).toFloat(); val y = cy + (rb + 10 * d) * sin(rad).toFloat()
            fill.color = a(accent, 255); c.drawCircle(x, y, 4.2f * d, fill)
            fill.color = a(accent, 60); c.drawCircle(x, y, 10 * d, fill)
        }

        // c. Segmented arcs turning the other way.
        val rc = R * 1.08f
        val segs = floatArrayOf(0f, 70f, 95f, 40f, 150f, 85f, 255f, 60f)
        for (k in segs.indices step 2) arc(c, cx, cy, rc, -spin * 20f + segs[k], segs[k + 1] * drawIn(0.3f), 6f * d, a(CY, 190), glow = true)
        // Its thin inner guide.
        arc(c, cx, cy, rc - 9 * d, 0f, 360f * drawIn(0.3f), 1f * d, a(CY, 45))

        // d. Radar sweep band.
        val rd = R * 0.93f
        if (sweep == null || sweepR != rd) {
            sweepR = rd
            sweep = SweepGradient(0f, 0f, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, a(CY, 20), a(CY, 140)), floatArrayOf(0f, 0.55f, 0.9f, 1f))
        }
        c.save(); c.translate(cx, cy); c.rotate(spin * 70f)
        stroke.shader = sweep; stroke.strokeWidth = R * 0.12f; stroke.alpha = (255 * drawIn(0.45f)).toInt()
        oval.set(-rd, -rd, rd, rd); c.drawArc(oval, 0f, 360f, false, stroke)
        stroke.shader = null; stroke.alpha = 255
        stroke.color = a(CY, 230); stroke.strokeWidth = 2f * d
        c.drawLine(rd - R * 0.06f, 0f, rd + R * 0.06f, 0f, stroke)
        c.restore()
        // Blips the sweep "finds".
        for (k in 0 until 4) {
            val ang = k * 97f + 30f
            var since = ((spin * 70f - ang) % 360f); if (since < 0) since += 360f
            val fade = (1f - since / 300f).coerceIn(0f, 1f)
            if (fade > 0) {
                val rad = Math.toRadians(ang.toDouble()); val rr = rd + (k % 3 - 1) * R * 0.035f
                fill.color = a(if (k == 2) AMBER else CY, (230 * fade).toInt())
                c.drawCircle(cx + rr * cos(rad).toFloat(), cy + rr * sin(rad).toFloat(), 3f * d, fill)
            }
        }

        // e. Rings of code turning in opposite directions.
        codeRing(c, cx, cy, R * 0.815f, spin * 9f, codeText.CODE_IN, R * 0.050f, a(CY, (200 * drawIn(0.6f)).toInt()))
        codeRing(c, cx, cy, R * 1.15f, -spin * 6f, codeText.CODE_OUT, R * 0.042f, a(CY, (150 * drawIn(0.4f)).toInt()))

        // f. Seconds arc.
        val rf = R * 0.76f
        arc(c, cx, cy, rf, -90f, secF / 60f * 360f * drawIn(0.7f), 3f * d, a(accent, 240), glow = true)

        // g. Reactor core: a dark disc, a pulsing rim and six turning segments behind the clock.
        val rg = R * 0.70f
        fill.shader = RadialGradient(cx, cy, rg, intArrayOf(a(BG, 235), a(Color.rgb(4, 30, 46), 220), a(CY2, 60)), floatArrayOf(0f, 0.8f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, rg, fill); fill.shader = null
        val pulse = 0.5f + 0.5f * sin(t * 2.4f)
        arc(c, cx, cy, rg, 0f, 360f * drawIn(0.8f), (1.5f + pulse) * d, a(accent, (120 + 100 * pulse).toInt()), glow = true)
        for (k in 0 until 6) arc(c, cx, cy, rg * 0.9f, spin * 12f + k * 60f + 8f, 34f * drawIn(0.9f), 4f * d, a(CY, 55))
    }

    private fun centreText(c: Canvas, t: Float, intro: Float, auth: Float, cx: Float, cy: Float, R: Float) {
        val alpha = (255 * ((intro - 0.35f) / 0.65f).coerceIn(0f, 1f)).toInt()
        val pic = operatorPic
        val anim = miya
        val r = R * 0.66f
        if (pic != null || anim != null) {
            // The operator in the reactor core: a round portrait, framed on the face and shoulders.
            clipPath.reset(); clipPath.addCircle(cx, cy, r, android.graphics.Path.Direction.CW)
            c.save(); c.clipPath(clipPath)
            if (pic != null) {
                picPaint.alpha = alpha
                val scale = (2 * r) / (pic.width * 0.86f)
                val dw = pic.width * scale; val dh = pic.height * scale
                val top = cy - r - dh * 0.06f
                oval.set(cx - dw / 2, top, cx + dw / 2, top + dh)
                c.drawBitmap(pic, null, oval, picPaint)
            } else if (anim != null) {
                // MIYA: her head and shoulders fill the core.
                val dw = 2 * r * 1.05f
                val dh = dw * anim.intrinsicHeight / anim.intrinsicWidth.coerceAtLeast(1)
                val top = (cy - r * 0.92f).toInt()
                anim.setBounds((cx - dw / 2).toInt(), top, (cx + dw / 2).toInt(), (top + dh).toInt())
                anim.alpha = alpha
                anim.draw(c)
            }
            val sy = cy - r + ((t * 0.3f) % 1f) * 2 * r
            fill.shader = LinearGradient(0f, sy - 30 * d, 0f, sy, intArrayOf(Color.TRANSPARENT, a(if (auth > 0f) AMBER else CY, 80 * alpha / 255)), null, Shader.TileMode.CLAMP)
            c.drawRect(cx - r, sy - 30 * d, cx + r, sy, fill); fill.shader = null
            // Darken the rim so the portrait melts into the core.
            fill.shader = RadialGradient(cx, cy, r, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, a(BG, 200 * alpha / 255)), floatArrayOf(0f, 0.78f, 1f), Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r, fill); fill.shader = null
            c.restore()
        }
        // Callsign tag at the bottom of the core.
        text.textAlign = Paint.Align.CENTER; text.typeface = mono; text.textSize = R * 0.06f; text.letterSpacing = 0.35f
        val tag = if (auth > 0f) "AUTHENTICATING" else if (callsign.isEmpty()) "MIYA · ONLINE" else "OPERATOR · $callsign"
        val tw = text.measureText(tag) + 24 * d
        fill.color = a(BG, 210 * alpha / 255); oval.set(cx - tw / 2, cy + r * 0.80f, cx + tw / 2, cy + r * 0.80f + R * 0.11f)
        c.drawRoundRect(oval, 6 * d, 6 * d, fill)
        stroke.color = a(if (auth > 0f) AMBER else CY, 180 * alpha / 255); stroke.strokeWidth = 1f * d; c.drawRoundRect(oval, 6 * d, 6 * d, stroke)
        text.color = a(if (auth > 0f) AMBER else CY, alpha)
        c.drawText(tag, cx + text.letterSpacing * text.textSize / 2, oval.centerY() + text.textSize * 0.35f, text)
        text.letterSpacing = 0f
    }

    private fun blend(x: Int, y: Int, p: Float): Int {
        val q = 1 - p
        return Color.argb((Color.alpha(x) * q + Color.alpha(y) * p).toInt(), (Color.red(x) * q + Color.red(y) * p).toInt(),
            (Color.green(x) * q + Color.green(y) * p).toInt(), (Color.blue(x) * q + Color.blue(y) * p).toInt())
    }

    // ---------------------------------------------------------------- panels
    private fun bracketBox(c: Canvas, l: Float, tp: Float, r: Float, b: Float, title: String, alpha: Int) {
        fill.color = a(Color.rgb(6, 26, 40), (150 * alpha / 255f).toInt())
        oval.set(l, tp, r, b); c.drawRoundRect(oval, 10 * d, 10 * d, fill)
        stroke.color = a(CY, (60 * alpha / 255f).toInt()); stroke.strokeWidth = 1f * d
        c.drawRoundRect(oval, 10 * d, 10 * d, stroke)
        val k = 16 * d
        stroke.color = a(CY, alpha); stroke.strokeWidth = 2f * d
        c.drawLine(l, tp + k, l, tp, stroke); c.drawLine(l, tp, l + k, tp, stroke)
        c.drawLine(r - k, tp, r, tp, stroke); c.drawLine(r, tp, r, tp + k, stroke)
        c.drawLine(l, b - k, l, b, stroke); c.drawLine(l, b, l + k, b, stroke)
        c.drawLine(r - k, b, r, b, stroke); c.drawLine(r, b, r, b - k, stroke)
        text.textAlign = Paint.Align.LEFT; text.typeface = mono; text.textSize = 11 * d; text.letterSpacing = 0.3f
        text.color = a(AMBER, alpha); c.drawText(title, l + 16 * d, tp + 24 * d, text)
        text.letterSpacing = 0f
    }

    private fun panels(c: Canvas, w: Float, h: Float, t: Float, intro: Float, cx: Float, cy: Float, R: Float) {
        val alpha = (255 * ((intro - 0.5f) / 0.5f).coerceIn(0f, 1f)).toInt()
        if (alpha == 0) return
        val pad = 32 * d; val gap = 16 * d
        val boxes: List<RectF> = if (portrait) {
            val top = cy + R * 1.55f; val bh = min(170 * d, h * 0.80f - top)
            val bw = (w - 2 * pad - 2 * gap) / 3
            List(3) { i -> RectF(pad + i * (bw + gap), top, pad + i * (bw + gap) + bw, top + bh) }
        } else {
            val bw = min(300 * d, cx - R * 1.6f - pad); val bh = 150 * d
            listOf(RectF(pad, cy - bh - gap / 2, pad + bw, cy - gap / 2), RectF(pad, cy + gap / 2, pad + bw, cy + gap / 2 + bh),
                RectF(w - pad - bw, cy - bh / 2 - 40 * d, w - pad, cy + bh / 2 + 40 * d))
        }
        if (boxes[0].width() < 120 * d || boxes[0].height() < 100 * d) return

        // POWER: a gauge.
        boxes[0].let { b ->
            bracketBox(c, b.left, b.top, b.right, b.bottom, "POWER", alpha)
            val gr = min(b.width() * 0.30f, (b.height() - 40 * d) * 0.42f)
            val gx = b.centerX(); val gy = b.top + 38 * d + gr
            val lvl = (battery.coerceIn(0, 100)) / 100f
            stroke.strokeCap = Paint.Cap.ROUND
            arc(c, gx, gy, gr, 135f, 270f, 6f * d, a(CY, (40 * alpha / 255f).toInt()))
            val col = if (battery in 0..15 && !charging) RED else CY
            arc(c, gx, gy, gr, 135f, 270f * lvl, 6f * d, a(col, alpha), glow = true)
            stroke.strokeCap = Paint.Cap.BUTT
            text.textAlign = Paint.Align.CENTER; text.typeface = light; text.textSize = gr * 0.55f
            text.color = a(FG, alpha); c.drawText(if (battery >= 0) "$battery%" else "--", gx, gy + gr * 0.2f, text)
            text.typeface = mono; text.textSize = 10 * d; text.letterSpacing = 0.2f
            text.color = a(if (charging) AMBER else DIM, alpha)
            c.drawText(if (charging) "CHARGING" else "ON BATTERY", gx, gy + gr * 0.62f, text)
            text.letterSpacing = 0f
        }

        // SYSTEMS: status rows with live dots.
        boxes[1].let { b ->
            bracketBox(c, b.left, b.top, b.right, b.bottom, "SYSTEMS", alpha)
            val rows = listOf(
                Triple("VOICE", if (voiceOn) "ONLINE" else "OFF", voiceOn),
                Triple("VOICE ID", if (voiceEnrolled) "ARMED" else "NOT SET", voiceEnrolled),
                Triple("BRAIN", brain, true),
                Triple("LOCK", "ENGAGED", true),
            )
            val lh = min(26 * d, (b.height() - 44 * d) / rows.size)
            text.typeface = mono; text.textSize = min(12 * d, lh * 0.5f)
            rows.forEachIndexed { i, (k, v, ok) ->
                val y = b.top + 46 * d + i * lh
                text.textAlign = Paint.Align.LEFT; text.color = a(DIM, alpha); c.drawText(k, b.left + 16 * d, y, text)
                text.textAlign = Paint.Align.RIGHT; text.color = a(if (ok) FG else DIM, alpha); c.drawText(v, b.right - 26 * d, y, text)
                fill.color = a(if (ok) CY else RED, (alpha * (0.6f + 0.4f * abs(sin(t * 2f + i)))).toInt())
                c.drawCircle(b.right - 15 * d, y - 4 * d, 3.2f * d, fill)
            }
        }

        // LOG: lines scroll up and type in.
        boxes[2].let { b ->
            bracketBox(c, b.left, b.top, b.right, b.bottom, "SECURITY LOG", alpha)
            c.save(); c.clipRect(b.left + 8 * d, b.top + 32 * d, b.right - 8 * d, b.bottom - 8 * d)
            val lh = 20 * d
            val per = 2.4f
            val n = (t / per).toInt(); val within = (t % per) / per
            val rows = max(1, ((b.height() - 44 * d) / lh).toInt())
            text.typeface = mono; text.textSize = min(11 * d, b.width() / 26f); text.textAlign = Paint.Align.LEFT
            for (i in 0 until rows) {
                val idx = n - (rows - 1 - i)
                if (idx < 0) continue
                val line = "> " + log[idx % log.size]
                val y = b.top + 48 * d + i * lh - ease(min(1f, within * 4f)) * 0f
                val shown = if (i == rows - 1) line.take((line.length * min(1f, within * 2.5f)).toInt()) else line
                text.color = a(if (i == rows - 1) CY else DIM, alpha)
                c.drawText(shown + if (i == rows - 1 && within < 0.6f && (t * 4).toInt() % 2 == 0) "_" else "", b.left + 14 * d, y, text)
            }
            c.restore()
        }
    }

    // ---------------------------------------------------------------- operator ID card
    /** The owner's anime avatar (assets/operator/rz.webp) as an operator ID card, bottom left. */
    /**
     * Who the lock screen shows in the reactor core. By default MIYA (her live anime loop); anyone can
     * set their own picture ("change my lock screen picture") and callsign ("set my callsign to Neo").
     */
    private val callsign: String =
        context.getSharedPreferences("ghost", Context.MODE_PRIVATE).getString("lockCallsign", "")!!.trim().uppercase(Locale.getDefault())
    private val who = callsign.ifEmpty { "MIYA" }
    private val handle = who.lowercase(Locale.getDefault()).replace(Regex("[^a-z0-9]+"), "")
    private val binary = who.take(3).map { Integer.toBinaryString(it.code).padStart(8, '0') }.joinToString(" ")
    private val codeText = object {
        val CODE_IN = "fn unlock(op: $who) { verify(voice, face)?; grant(ROOT); }  0x7F3A  "
        val CODE_OUT = "sudo ./ghost --operator=$who --mode=secure  |  while(true){ scan(perimeter); }  |  " +
            "import miya.core as ai  |  ssh $handle@ghostshell -p 2222  |  $binary  |  "
    }

    /** The user's own picture, if they set one (filesDir/lock_avatar.jpg). */
    private val operatorPic: android.graphics.Bitmap? by lazy {
        val f = java.io.File(context.filesDir, "lock_avatar.jpg")
        if (f.isFile) try { android.graphics.BitmapFactory.decodeFile(f.path) } catch (e: Exception) { null } else null
    }

    /** MIYA's live anime loop, used when there is no custom picture. */
    private val miya: android.graphics.drawable.Drawable? by lazy {
        if (operatorPic != null) null else try {
            android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(context.assets, "anime/miya_idle.webp"))
                .also { (it as? android.graphics.drawable.AnimatedImageDrawable)?.start() }
        } catch (e: Exception) { null }
    }
    private val picPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipPath = android.graphics.Path()

    /** Right edge of the operator card when it's drawn, else -1 (the sensor prompt moves beside it). */
    private var operatorRight = -1f

    private fun operator(c: Canvas, w: Float, h: Float, t: Float, intro: Float, cy: Float, R: Float) {
        operatorRight = -1f
        if (!portrait) return
        val alpha = (255 * ((intro - 0.6f) / 0.4f).coerceIn(0f, 1f)).toInt()
        if (alpha == 0) return
        val pad = 32 * d
        val panelsTop = cy + R * 1.55f
        val top = panelsTop + min(170 * d, h * 0.80f - panelsTop) + 18 * d
        val bottom = h - 22 * d
        val right = w / 2 - 62 * d
        if (bottom - top < 150 * d || right - pad < 220 * d) return
        operatorRight = right
        val locked = "SYSTEM LOCKED"
        bracketBox(c, pad, top, right, bottom, locked, alpha)
        val now = Date()
        val mid = (pad + right) / 2
        text.textAlign = Paint.Align.CENTER
        text.typeface = thin; text.textSize = min((bottom - top) * 0.42f, (right - pad) * 0.30f); text.letterSpacing = 0.02f
        text.color = a(FG, alpha); text.setShadowLayer(14 * d, 0f, 0f, a(CY, 150))
        val ty = top + (bottom - top) * 0.62f
        c.drawText(clockFmt.format(now), mid, ty, text); text.clearShadowLayer()
        text.typeface = light; text.textSize = 13 * d; text.letterSpacing = 0.12f; text.color = a(DIM, alpha)
        c.drawText(dateFmt.format(now).uppercase(Locale.getDefault()), mid, ty + 30 * d, text)
        if (voiceEnrolled) {
            text.typeface = mono; text.textSize = 10 * d; text.letterSpacing = 0.2f
            text.color = a(CY, (alpha * (0.55f + 0.45f * abs(sin(t * 1.6f)))).toInt())
            c.drawText("TAP CORE · VOICE ID", mid, ty + 52 * d, text)
        }
        text.letterSpacing = 0f
    }

    // ---------------------------------------------------------------- prompt
    private fun prompt(c: Canvas, w: Float, h: Float, t: Float, auth: Float) {
        val cx = if (operatorRight > 0) (operatorRight + w) / 2 else w / 2
        val fy = h - 150 * d
        // Fingerprint glyph: concentric arcs with a scanning line.
        val pulse = 0.5f + 0.5f * sin(t * 2.6f)
        fill.color = a(CY, (30 + 40 * pulse).toInt()); c.drawCircle(cx, fy, 40 * d + 6 * d * pulse, fill)
        stroke.color = a(CY, 90); stroke.strokeWidth = 1.2f * d; c.drawCircle(cx, fy, 44 * d, stroke)
        stroke.strokeCap = Paint.Cap.ROUND
        // Ridges: nested loops open at the bottom, like a real print.
        for (k in 0 until 6) {
            val r = (4 + k * 4.6f) * d
            val gapDeg = 70f - k * 6f
            arc(c, cx, fy, r, 90f + gapDeg / 2, 360f - gapDeg - (k % 2) * 25f, 2f * d, a(CY, 200 - k * 12))
        }
        stroke.strokeCap = Paint.Cap.BUTT
        val sy = fy - 28 * d + ((t * 0.9f) % 1f) * 56 * d
        stroke.shader = LinearGradient(cx - 34 * d, 0f, cx + 34 * d, 0f, intArrayOf(Color.TRANSPARENT, if (auth > 0) AMBER else CY, Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        stroke.strokeWidth = 2f * d; c.drawLine(cx - 34 * d, sy, cx + 34 * d, sy, stroke); stroke.shader = null

        text.textAlign = Paint.Align.CENTER; text.typeface = mono; text.textSize = 13 * d; text.letterSpacing = 0.25f
        if (message.isNotBlank()) {
            text.color = a(CY, 255); c.drawText(message.uppercase(Locale.getDefault()).take(48), cx, fy - 64 * d, text)
        }
        text.color = a(FG, 220)
        c.drawText("TOUCH SENSOR  ·  OR SWIPE UP", cx, fy + 74 * d, text)
        // Chevrons rising.
        for (k in 0 until 3) {
            val ph = ((t * 1.2f) - k * 0.25f) % 1f
            val alpha = (sin((if (ph < 0) ph + 1 else ph) * PI).toFloat() * 230).toInt()
            stroke.color = a(CY, alpha); stroke.strokeWidth = 2f * d; stroke.strokeCap = Paint.Cap.ROUND
            val y = fy + 112 * d - k * 10 * d
            c.drawLine(cx - 12 * d, y, cx, y - 7 * d, stroke); c.drawLine(cx, y - 7 * d, cx + 12 * d, y, stroke)
        }
        stroke.strokeCap = Paint.Cap.BUTT
        text.letterSpacing = 0f
    }

    // ---------------------------------------------------------------- touch
    private var downX = 0f
    private var downY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y }
            MotionEvent.ACTION_UP -> {
                if (downY - e.y > 120 * d) { pulse(); onSwipeUp?.invoke() }
                else if (abs(e.y - downY) < 20 * d && hypot(e.x - cx(), e.y - cy()) < R() * 0.75f) { performClick(); pulse(); onCoreTap?.invoke() }
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
