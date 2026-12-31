package dev.ghost.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.PointF
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Aurora home background in Reactor colours: deep navy with slow cyan light, a large clock, and
 * MIYA as a hologram standing on a light pad. She reacts to her state:
 * listening/hearing (ripples on the pad, mic glows), thinking (eyes up, dots orbit her head),
 * speaking (mouth moves, brighter), alert (red), sleep (eyes closed, dim; used on the lock screen).
 * Pref "avatarForm": "live" (default) keeps her as the live hologram (breathing, head tilt, swaying
 * hair, glancing eyes, lip movement) while her colour changes every 10 seconds; "cycle" also changes
 * her shape every 10 seconds; one shape name keeps that shape and colour. A swipe down opens the HUD panel; drawing a circle opens the app drawer.
 */
class AuroraView(context: Context) : View(context) {

    class State(val state: String, val name: String, val detail: String)

    var state: () -> State = { State("idle", "MIYA", "") }
    var onOrbTap: (() -> Unit)? = null
    /** Swipe down anywhere: GhostShell's HUD pull-down panel. */
    var onSwipeDown: (() -> Unit)? = null
    /** Draw a circle with one finger: the app drawer. */
    var onCircle: (() -> Unit)? = null
    private val trail = ArrayList<PointF>()

    companion object {
        val BG = Color.rgb(2, 10, 16)
        val CYAN = Color.rgb(127, 233, 255)
        val BLUE = Color.rgb(26, 107, 255)
        val FG = Color.rgb(223, 248, 255)
        val DIM = Color.rgb(111, 168, 184)
        val ALERT = Color.rgb(255, 92, 120)

        // The avatar is drawn in a 240 x 260 box, the same coordinates as the design sample.
        private const val BOX_W = 240f
        private const val BOX_H = 260f

        /** Avatar shapes, in the order they cycle. */
        val FORMS = listOf("holo", "orb", "robot", "ghost", "cat", "crystal")
        private const val PERIOD = 10f
        private const val FADE = 1.2f

        /** Colour palettes: main glow, deep shade, and the three background lights. */
        class Palette(val col: Int, val deep: Int, val b1: Int, val b2: Int, val b3: Int)
        private val PALETTES = listOf(
            Palette(CYAN, BLUE, Color.argb(90, 26, 107, 255), Color.argb(60, 127, 233, 255), Color.argb(70, 10, 125, 158)),       // reactor
            Palette(Color.rgb(232, 128, 255), Color.rgb(110, 40, 220), Color.argb(90, 110, 40, 220), Color.argb(60, 232, 128, 255), Color.argb(70, 80, 20, 140)),  // neon violet
            Palette(Color.rgb(110, 255, 160), Color.rgb(0, 140, 80), Color.argb(80, 0, 140, 80), Color.argb(55, 110, 255, 160), Color.argb(65, 0, 90, 70)),        // matrix green
            Palette(Color.rgb(255, 196, 92), Color.rgb(220, 90, 20), Color.argb(85, 220, 90, 20), Color.argb(55, 255, 196, 92), Color.argb(65, 140, 50, 10)),      // solar amber
            Palette(Color.rgb(255, 128, 190), Color.rgb(200, 30, 110), Color.argb(85, 200, 30, 110), Color.argb(55, 255, 128, 190), Color.argb(65, 120, 20, 80)),  // rose
            Palette(Color.rgb(200, 220, 255), Color.rgb(90, 110, 255), Color.argb(85, 90, 110, 255), Color.argb(55, 200, 220, 255), Color.argb(65, 50, 60, 160)),  // ice
        )

        private fun mix(a: Int, b: Int, p: Float): Int {
            val q = 1 - p
            return Color.argb((Color.alpha(a) * q + Color.alpha(b) * p).toInt(), (Color.red(a) * q + Color.red(b) * p).toInt(),
                (Color.green(a) * q + Color.green(b) * p).toInt(), (Color.blue(a) * q + Color.blue(b) * p).toInt())
        }
    }

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = FG; textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
    private val wave = Path()
    private val clock = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val date = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault())
    private val t0 = System.nanoTime()
    private val reduceMotion get() =
        android.provider.Settings.Global.getFloat(context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    // ---- avatar shapes (box coordinates) ----
    private val shoulders = Path().apply {
        moveTo(42f, 232f); cubicTo(46f, 196f, 80f, 186f, 102f, 180f); lineTo(138f, 180f)
        cubicTo(160f, 186f, 194f, 196f, 198f, 232f); close()
    }
    private val neck = Path().apply { addRect(107f, 150f, 133f, 184f, Path.Direction.CW) }
    private val head = Path().apply { addOval(RectF(78f, 62f, 162f, 162f), Path.Direction.CW) }
    private val hair = Path().apply {
        moveTo(74f, 150f); cubicTo(68f, 120f, 66f, 62f, 120f, 54f); cubicTo(172f, 60f, 174f, 118f, 166f, 150f)
        cubicTo(160f, 132f, 160f, 112f, 156f, 96f); cubicTo(134f, 98f, 110f, 92f, 94f, 80f)
        cubicTo(88f, 104f, 84f, 128f, 74f, 150f); close()
    }
    private val hairOutline = Path().apply {
        moveTo(74f, 150f); cubicTo(68f, 120f, 66f, 62f, 120f, 54f); cubicTo(172f, 60f, 174f, 118f, 166f, 150f); close()
    }
    private val silhouette = Path().apply {
        op(shoulders, Path.Op.UNION); op(neck, Path.Op.UNION); op(head, Path.Op.UNION); op(hairOutline, Path.Op.UNION)
    }
    private val headset = Path().apply { moveTo(76f, 100f); cubicTo(78f, 58f, 162f, 58f, 164f, 100f) }
    private val micArm = Path().apply { moveTo(74f, 128f); quadTo(80f, 150f, 104f, 147f) }
    private val cone = Path().apply { moveTo(70f, 246f); lineTo(170f, 246f); lineTo(150f, 120f); lineTo(90f, 120f); close() }
    private val smile = Path().apply { moveTo(111f, 141f); quadTo(120f, 147f, 129f, 141f) }
    private val oval = RectF()

    // Orb
    private val orb = Path().apply { addCircle(120f, 128f, 64f, Path.Direction.CW) }
    // Robot
    private val robotHead = Path().apply {
        addRoundRect(RectF(70f, 66f, 170f, 156f), 22f, 22f, Path.Direction.CW)
        addRect(60f, 96f, 70f, 126f, Path.Direction.CW); addRect(170f, 96f, 180f, 126f, Path.Direction.CW)
    }
    private val robotBody = Path().apply {
        addRect(108f, 156f, 132f, 178f, Path.Direction.CW)
        moveTo(56f, 232f); lineTo(70f, 182f); quadTo(72f, 176f, 80f, 176f); lineTo(160f, 176f)
        quadTo(168f, 176f, 170f, 182f); lineTo(184f, 232f); close()
    }
    private val robotSil = Path().apply { op(robotHead, Path.Op.UNION); op(robotBody, Path.Op.UNION) }
    // Cat ears (added to the hologram)
    private val ears = Path().apply {
        moveTo(80f, 92f); lineTo(84f, 40f); lineTo(112f, 62f); close()
        moveTo(128f, 62f); lineTo(156f, 40f); lineTo(160f, 92f); close()
    }
    private val catSil = Path().apply { op(silhouette, Path.Op.UNION); op(ears, Path.Op.UNION) }
    // Crystal
    private val crystal = Path().apply {
        moveTo(120f, 34f); lineTo(176f, 100f); lineTo(120f, 234f); lineTo(64f, 100f); close()
    }
    // Ghost (rebuilt each frame so the hem waves)
    private val ghost = Path()
    // The live hologram's side locks of hair (rebuilt each frame so they sway)
    private val lock = Path()

    private var formName = "anime"
    /** The live anime MIYA (assets/anime); used when avatarForm is "anime". */
    private var animeOrNull: AnimeAvatar? = null
    private val anime: AnimeAvatar get() = animeOrNull ?: AnimeAvatar(context, this).also { animeOrNull = it }

    override fun verifyDrawable(who: android.graphics.drawable.Drawable) =
        super.verifyDrawable(who) || animeOrNull?.owns(who) == true
    private var formReadAt = 0L

    private var bodyShaderColor = 0
    private var bodyShader: Shader? = null
    private var hairShader: Shader? = null

    /** Where the avatar's box sits on screen. */
    private fun boxHeight() = min(width, height) * 0.38f
    private fun boxTop() = height * 0.43f - boxHeight() / 2
    private fun boxLeft() = width / 2f - boxHeight() * BOX_W / BOX_H / 2

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val t = if (reduceMotion) 0f else (System.nanoTime() - t0) / 1e9f
        val st = state()

        // Which shape and colours: change every PERIOD seconds, fading over FADE seconds.
        if (System.currentTimeMillis() - formReadAt > 1000) {
            formReadAt = System.currentTimeMillis()
            formName = context.getSharedPreferences("ghost", Context.MODE_PRIVATE).getString("avatarForm", "anime") ?: "anime"
        }
        val cycling = formName !in FORMS && formName != "anime" && !reduceMotion        // colours change ("live" and "cycle")
        val shapes = cycling && formName == "cycle"               // shapes change too
        val idx = if (cycling) (t / PERIOD).toInt() else 0
        val into = if (cycling) t - idx * PERIOD else FADE
        val p = if (idx == 0) 1f else (into / FADE).coerceIn(0f, 1f)
        val fixed = FORMS.indexOf(formName).coerceAtLeast(0)
        val formNow = if (shapes) idx % FORMS.size else fixed
        val formPrev = if (shapes) (idx + FORMS.size - 1) % FORMS.size else fixed
        fun pal(i: Int) = PALETTES[(i + i / PALETTES.size) % PALETTES.size]
        val palNow = if (cycling) pal(idx) else PALETTES[0]
        val palPrev = if (cycling && idx > 0) pal(idx - 1) else palNow
        val pe = p * p * (3 - 2 * p)  // ease
        val col = mix(palPrev.col, palNow.col, pe)
        val deep = mix(palPrev.deep, palNow.deep, pe)
        accent = col

        // Background and slow-drifting light.
        c.drawColor(BG)
        blob(c, w * (0.08f + 0.02f * sin(t * 0.07f)), -h * 0.12f, w * 0.55f, mix(palPrev.b1, palNow.b1, pe))
        blob(c, w * (0.88f + 0.02f * sin(t * 0.05f + 1)), h * 0.02f, w * 0.48f, mix(palPrev.b2, palNow.b2, pe))
        blob(c, w * (0.45f + 0.03f * sin(t * 0.04f + 2)), h * 1.02f, w * 0.5f, mix(palPrev.b3, palNow.b3, pe))

        // Clock.
        clockPaint.textSize = h * 0.13f
        val now = Date()
        c.drawText(clock.format(now), w / 2, h * 0.19f, clockPaint)
        text.color = DIM; text.textSize = 17 * d; text.letterSpacing = 0.04f
        c.drawText(date.format(now), w / 2, h * 0.19f + 30 * d, text)

        // MIYA.
        val bh = boxHeight(); val k = bh / BOX_H
        val left = boxLeft(); val top = boxTop()
        if (formName == "anime" && anime.ready) {
            // Live anime MIYA: a soft glow behind her, then the loop for her state.
            val ah = bh * 1.38f; val aw = ah * anime.aspect
            val acx = w / 2; val abot = top + bh + 6 * d
            val glowCol = if (st.state == "alert") ALERT else col
            blob(c, acx, abot - ah * 0.45f, ah * 0.62f, Color.argb(if (st.state == "sleep") 30 else 70, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol)))
            anime.draw(c, st.state, (acx - aw / 2).toInt(), (abot - ah).toInt(), (acx + aw / 2).toInt(), abot.toInt(),
                still = reduceMotion || st.state == "sleep")
        } else {
        c.save()
        c.translate(left, top)
        c.scale(k, k)
        if (p < 1f && formPrev != formNow) {
            c.saveLayerAlpha(-30f, -30f, BOX_W + 30, BOX_H + 30, (255 * (1 - pe)).toInt())
            drawAvatar(c, st.state, t, FORMS[formPrev], col, deep, padToo = true)
            c.restore()
            c.saveLayerAlpha(-30f, -30f, BOX_W + 30, BOX_H + 30, (255 * pe).toInt())
            drawAvatar(c, st.state, t, FORMS[formNow], col, deep, padToo = false)
            c.restore()
        } else drawAvatar(c, st.state, t, FORMS[formNow], col, deep, padToo = true)
        c.restore()
        }

        // Voice wave under the pad.
        val waveCol = if (st.state == "alert") ALERT else col
        val cx = w / 2
        val wy = top + bh + 14 * d
        val amp = when (st.state) { "speaking" -> 12f; "hearing" -> 8f; "listening" -> 3f; else -> 1.5f } * d
        val ww = bh * 0.75f
        wave.reset()
        var x = -ww / 2
        while (x <= ww / 2) {
            val fade = 1f - (2 * x / ww) * (2 * x / ww)
            val y = wy + sin(x / (9 * d) + t * 6) * amp * fade * (0.6f + 0.4f * sin(t * 3 + x / (30 * d)))
            if (x == -ww / 2) wave.moveTo(cx + x, y) else wave.lineTo(cx + x, y)
            x += 3 * d
        }
        stroke.shader = null; stroke.clearShadowLayer()
        stroke.color = waveCol; stroke.alpha = if (st.state == "sleep") 110 else 220; stroke.strokeWidth = 2 * d
        c.drawPath(wave, stroke)

        // Name and state.
        text.color = FG; text.textSize = 20 * d; text.letterSpacing = 0.5f
        c.drawText(st.name, cx + 5 * d, wy + 34 * d, text)
        text.color = if (st.state == "alert") ALERT else DIM; text.textSize = 13 * d; text.letterSpacing = 0.15f
        c.drawText(st.detail, cx, wy + 56 * d, text)

        postInvalidateDelayed(if (reduceMotion && st.state == "idle") 1000 else 33)
    }

    /** The avatar's current main colour (the screen around her can follow it). */
    @Volatile var accent = CYAN
        private set

    /** Draws one avatar shape in box coordinates. */
    private fun drawAvatar(c: Canvas, s: String, t: Float, form: String, baseCol: Int, baseDeep: Int, padToo: Boolean) {
        val alert = s == "alert"
        val sleep = s == "sleep"
        val col = if (alert) ALERT else baseCol
        val deep = if (alert) Color.rgb(140, 20, 50) else baseDeep
        val r = Color.red(col); val g = Color.green(col); val b = Color.blue(col)

        // Pad, light cone and ripples (these don't bob). Drawn once during a fade.
        if (padToo) {
            fill.shader = null
            fill.color = col; fill.alpha = if (sleep) 10 else 18
            c.drawPath(cone, fill)
            if (s == "listening" || s == "hearing" || alert) {
                for (i in 0 until 3) {
                    val ph = ((t * (if (s == "hearing") 0.9f else 0.45f)) + i / 3f) % 1f
                    stroke.color = col; stroke.alpha = ((1 - ph) * 170).toInt(); stroke.strokeWidth = 1.6f
                    oval.set(120 - 70 - ph * 60, 246 - 9 - ph * 8, 120 + 70 + ph * 60, 246 + 9 + ph * 8)
                    c.drawOval(oval, stroke)
                }
            }
            stroke.color = col; stroke.alpha = if (sleep) 120 else 210; stroke.strokeWidth = 2f
            oval.set(50f, 237f, 190f, 255f); c.drawOval(oval, stroke)
            fill.color = col; fill.alpha = if (sleep) 50 else 90
            oval.set(76f, 241f, 164f, 251f); c.drawOval(oval, fill)
        }

        // Body: bobs and flickers like a projection.
        val bob = -sin(t * 1.57f) * 5f - (if (form == "ghost" || form == "orb" || form == "crystal") 6f + 4f * sin(t * 1.1f) else 0f)
        val speaking = s == "speaking"
        val flick = when {
            sleep -> 0.55f
            speaking -> 0.95f + 0.05f * sin(t * 9)
            else -> 0.78f + 0.12f * sin(t * 2.4f) + if (sin(t * 0.7f) > 0.985f) -0.3f else 0f
        }
        c.save()
        c.translate(0f, bob)

        if (bodyShader == null || bodyShaderColor != col) {
            bodyShaderColor = col
            bodyShader = LinearGradient(0f, 40f, 0f, 236f,
                Color.argb(115, r, g, b), Color.argb(30, Color.red(deep), Color.green(deep), Color.blue(deep)), Shader.TileMode.CLAMP)
            hairShader = LinearGradient(0f, 54f, 0f, 150f, Color.argb(120, r, g, b), Color.argb(70, r, g, b), Shader.TileMode.CLAMP)
        }
        val a = (255 * flick).toInt().coerceIn(0, 255)
        stroke.color = col; stroke.alpha = a; stroke.strokeWidth = 1.6f
        stroke.setShadowLayer(6f, 0f, 0f, Color.argb((160 * flick).toInt().coerceIn(0, 255), r, g, b))
        fun part(path: Path, shader: Shader? = bodyShader) {
            fill.shader = shader; fill.alpha = a
            c.drawPath(path, fill); c.drawPath(path, stroke)
            fill.shader = null
        }

        // Shape, and where its face sits: eye height, eye spread, mouth height, head centre for the thinking dots.
        var tilted = false
        var eyeY = 118f; var eyeDx = 17f; var mouthY = 143f; var headY = 70f
        val sil: Path = when (form) {
            "orb" -> {
                part(orb)
                // Two energy rings turning around the core.
                stroke.alpha = (a * 0.7f).toInt()
                for (k in 0 until 2) {
                    c.save(); c.rotate(t * (if (k == 0) 40f else -28f) + k * 60f, 120f, 128f)
                    oval.set(36f, 112f, 204f, 144f); c.drawOval(oval, stroke)
                    c.restore()
                }
                stroke.alpha = a
                eyeY = 122f; mouthY = 146f; headY = 128f
                orb
            }
            "robot" -> {
                part(robotBody); part(robotHead)
                // Antenna with a blinking tip, and a chest light.
                c.drawLine(120f, 66f, 120f, 44f, stroke)
                fill.color = if ((t * 1.5f) % 1f < 0.5f) Color.WHITE else col; fill.alpha = 255
                c.drawCircle(120f, 40f, 5f, fill)
                fill.color = col; fill.alpha = (120 + 100 * abs(sin(t * 2f))).toInt()
                c.drawCircle(120f, 204f, 7f, fill)
                eyeY = 108f; eyeDx = 20f; mouthY = 136f; headY = 70f
                robotSil
            }
            "ghost" -> {
                ghost.reset()
                ghost.moveTo(66f, 214f)
                ghost.lineTo(66f, 118f)
                ghost.cubicTo(66f, 40f, 174f, 40f, 174f, 118f)
                ghost.lineTo(174f, 214f)
                val n = 5; val seg = 108f / n
                for (i in 0 until n) {
                    val x0 = 174f - i * seg
                    val dip = 14f + 5f * sin(t * 3f + i)
                    ghost.quadTo(x0 - seg / 2, 214f + if (i % 2 == 0) dip else -dip * 0.3f, x0 - seg, 214f)
                }
                ghost.close()
                part(ghost)
                // Little arms that wave.
                val wave = 6f * sin(t * 2.2f)
                c.drawLine(66f, 150f, 48f, 136f + wave, stroke)
                c.drawLine(174f, 150f, 192f, 136f - wave, stroke)
                eyeY = 112f; mouthY = 138f; headY = 72f
                ghost
            }
            "crystal" -> {
                part(crystal)
                // Facets.
                stroke.alpha = (a * 0.6f).toInt()
                c.drawLine(64f, 100f, 176f, 100f, stroke)
                c.drawLine(120f, 34f, 98f, 100f, stroke); c.drawLine(120f, 34f, 142f, 100f, stroke)
                c.drawLine(98f, 100f, 120f, 234f, stroke); c.drawLine(142f, 100f, 120f, 234f, stroke)
                stroke.alpha = a
                // Sparkles.
                for (i in 0 until 3) {
                    val ph = (t * 0.6f + i / 3f) % 1f
                    fill.color = Color.WHITE; fill.alpha = (sin(ph * Math.PI.toFloat()) * 230).toInt()
                    c.drawCircle(84f + i * 36f, 60f + ((i * 53) % 90), 2.4f, fill)
                }
                eyeY = 122f; eyeDx = 13f; mouthY = 144f; headY = 100f
                crystal
            }
            "holo" -> {  // the live hologram girl
                // Breathing: shoulders rise and widen a little.
                val br = 1f + 0.018f * sin(t * 1.75f)
                c.save(); c.scale(br, br, 120f, 236f); part(shoulders); part(neck); c.restore()
                // Head tilts slowly, leans in while hearing, and the rest of the face follows.
                val tilt = 2.6f * sin(t * 1.05f) + 1.2f * sin(t * 0.37f + 1f) +
                    (if (s == "hearing") 4f else 0f) + (if (s == "thinking") -3f else 0f)
                c.save(); c.rotate(tilt, 120f, 168f); tilted = true
                // Side locks of hair sway behind and beside the face.
                val sw = 4.5f * sin(t * 1.6f); val sw2 = 4.5f * sin(t * 1.6f + 0.9f)
                lock.reset()
                lock.moveTo(80f, 104f); lock.quadTo(70f + sw * 0.5f, 140f, 72f + sw, 182f); lock.quadTo(86f + sw * 0.4f, 150f, 92f, 108f); lock.close()
                lock.moveTo(160f, 104f); lock.quadTo(170f + sw2 * 0.5f, 140f, 168f + sw2, 182f); lock.quadTo(154f + sw2 * 0.4f, 150f, 148f, 108f); lock.close()
                part(lock, hairShader)
                part(head); part(hair, hairShader)
                silhouette
            }
            else -> {  // "cat": the hologram girl with ears
                part(ears, hairShader)
                part(shoulders); part(neck); part(head); part(hair, hairShader)
                catSil
            }
        }

        // Scanlines, clipped to the outline and drifting down.
        c.save()
        c.clipPath(sil)
        stroke.clearShadowLayer()
        stroke.alpha = (70 * flick).toInt(); stroke.strokeWidth = 1.3f
        var y = 30f + (t * 6f) % 4f
        while (y < 236f) { c.drawLine(30f, y, 210f, y, stroke); y += 4f }
        // A brighter band of light sweeps down through her every few seconds.
        if (!sleep && !reduceMotion) {
            val by = ((t / 3.2f) % 1f) * 250f - 10f
            fill.shader = LinearGradient(0f, by - 9f, 0f, by + 9f,
                intArrayOf(Color.TRANSPARENT, Color.argb(70, r, g, b), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
            fill.alpha = 255
            c.drawRect(30f, by - 9f, 210f, by + 9f, fill)
            fill.shader = null
        }
        c.restore()

        // Eyes: blink every few seconds; look up while thinking; closed while asleep.
        val thinking = s == "thinking"
        val glance = form == "holo" && !thinking && !reduceMotion
        val ex = if (thinking) 2f else if (glance) 2.8f * sin(t * 0.6f) * sin(t * 0.23f + 1f) else 0f
        val ey = if (thinking) -3f else if (glance) 0.9f * sin(t * 0.41f) else 0f
        if (sleep) {
            stroke.color = FG; stroke.alpha = 200; stroke.strokeWidth = 1.8f
            for (cxE in floatArrayOf(120 - eyeDx, 120 + eyeDx)) c.drawLine(cxE - 7, eyeY + 1, cxE + 7, eyeY + 1, stroke)
        } else {
            val phase = (t % 4.5f) / 4.5f
            val blink = if (!reduceMotion && phase > 0.94f && phase < 0.975f) 0.12f else 1f
            for (cxE in floatArrayOf(120 - eyeDx, 120 + eyeDx)) {
                val exx = cxE + ex; val eyy = eyeY + ey
                fill.shader = RadialGradient(exx, eyy, 7f, intArrayOf(Color.WHITE, col, deep), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
                fill.alpha = 255
                if (form == "robot") oval.set(exx - 9, eyy - 3.5f * blink, exx + 9, eyy + 3.5f * blink)
                else oval.set(exx - 7, eyy - 4.5f * blink, exx + 7, eyy + 4.5f * blink)
                c.drawOval(oval, fill)
            }
            fill.shader = null
        }

        // Mouth: moves while speaking.
        if (speaking) {
            val open = 1.5f + 3.5f * abs(sin(t * 11f)) * (0.6f + 0.4f * abs(sin(t * 3.7f)))
            fill.color = FG; fill.alpha = 230
            oval.set(113f, mouthY - open / 2, 127f, mouthY + open / 2)
            c.drawOval(oval, fill)
        } else {
            stroke.color = FG; stroke.alpha = 220; stroke.strokeWidth = 1.8f
            if (form == "robot") { c.drawLine(108f, mouthY, 132f, mouthY, stroke) }
            else { c.save(); c.translate(0f, mouthY - 143f); c.drawPath(smile, stroke); c.restore() }
        }

        // Headset and mic (hologram shapes only).
        val micOn = s == "listening" || s == "hearing"
        if (form == "holo" || form == "cat") {
            stroke.color = FG; stroke.alpha = (200 * flick).toInt().coerceIn(0, 255); stroke.strokeWidth = 2.2f
            c.drawPath(headset, stroke)
            fill.color = col; fill.alpha = a
            oval.set(68f, 106f, 80f, 128f); c.drawRoundRect(oval, 6f, 6f, fill)
            stroke.color = col; stroke.alpha = a; stroke.strokeWidth = 2f
            c.drawPath(micArm, stroke)
            val micR = if (micOn) 2.6f + 1.6f * abs(sin(t * 5f)) else 2.6f
            fill.color = if (micOn) Color.WHITE else FG; fill.alpha = 255
            if (micOn) fill.setShadowLayer(5f, 0f, 0f, col)
            c.drawCircle(105f, 147f, micR, fill)
            fill.clearShadowLayer()
        } else if (micOn) {
            // Other shapes show listening as a pulsing glow ring.
            val hearing = s == "hearing"
            stroke.color = col; stroke.strokeWidth = if (hearing) 2f else 1.2f
            stroke.alpha = if (hearing) (140 + 100 * abs(sin(t * 5f))).toInt() else (25 + 20 * abs(sin(t * 1.5f))).toInt()
            c.drawCircle(120f, eyeY + 12, 30f + (if (hearing) 4f * abs(sin(t * 5f)) else 0f), stroke)
        }

        // Thinking: three dots orbit the head.
        if (thinking) {
            for (i in 0 until 3) {
                val ang = t * 2.4f + i * 2.094f
                val front = sin(ang) > 0
                fill.color = col; fill.alpha = if (front) 255 else 120
                c.drawCircle(120 + cos(ang) * 70, headY + sin(ang) * 14, if (front) 3.6f else 2.6f, fill)
            }
        }
        if (tilted) c.restore()
        c.restore()
        stroke.clearShadowLayer()
    }

    private fun blob(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        fill.shader = RadialGradient(x, y, r, intArrayOf(color, Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
        fill.alpha = 255
        c.drawCircle(x, y, r, fill)
        fill.shader = null
    }

    private var downX = 0f
    private var downY = 0f
    private var swiped = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; swiped = false; trail.clear(); trail.add(PointF(e.x, e.y)) }
            MotionEvent.ACTION_MOVE -> {
                trail.add(PointF(e.x, e.y))
                // A straight, quick drag down (a circle wanders sideways, so it doesn't count).
                if (!swiped && e.y - downY > 110 * d && abs(e.x - downX) < (e.y - downY) * 0.45f &&
                    trail.all { abs(it.x - downX) < (e.y - downY) * 0.5f + 30 * d } && e.eventTime - e.downTime < 900) {
                    swiped = true; onSwipeDown?.invoke()
                }
            }
            MotionEvent.ACTION_UP -> if (!swiped && isCircle()) { onCircle?.invoke() }
            else if (!swiped && abs(e.y - downY) < 20 * d && abs(e.x - downX) < 20 * d) {
                val bh = boxHeight(); val bw = bh * BOX_W / BOX_H
                if (e.x in boxLeft()..(boxLeft() + bw) && e.y in boxTop()..(boxTop() + bh)) { performClick(); onOrbTap?.invoke() }
            }
        }
        return true
    }

    /** True when the finger's path went most of the way round a loop of reasonable size and came back near its start. */
    private fun isCircle(): Boolean {
        if (trail.size < 12) return false
        val cx = trail.map { it.x }.average().toFloat(); val cy = trail.map { it.y }.average().toFloat()
        val radii = trail.map { kotlin.math.hypot(it.x - cx, it.y - cy) }
        val r = radii.average().toFloat()
        if (r < 45 * d || r > 400 * d) return false
        // Roughly round: most points near the average radius.
        if (radii.count { abs(it - r) < r * 0.45f } < trail.size * 0.75f) return false
        var swept = 0.0
        for (i in 1 until trail.size) {
            val a0 = kotlin.math.atan2((trail[i - 1].y - cy).toDouble(), (trail[i - 1].x - cx).toDouble())
            val a1 = kotlin.math.atan2((trail[i].y - cy).toDouble(), (trail[i].x - cx).toDouble())
            var da = a1 - a0
            if (da > Math.PI) da -= 2 * Math.PI
            if (da < -Math.PI) da += 2 * Math.PI
            swept += da
        }
        return abs(Math.toDegrees(swept)) >= 290
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }
}
