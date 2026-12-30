package dev.ghost.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/** App icons drifting around like particles. Tap to launch, drag/fling to move, long-press to pin. */
class FloatingAppsView(context: Context) : View(context) {

    class Item(val key: String, val label: String, val icon: Bitmap?)

    private class Bubble(val item: Item, var x: Float, var y: Float, var vx: Float, var vy: Float)

    /** GHOST's avatar: state is one of off/idle/listening/hearing/thinking/speaking. */
    class AvatarState(val state: String, val brain: String, val name: String = "MIYA")

    var avatarState: (() -> AvatarState)? = null
    var onAvatarTap: (() -> Unit)? = null
    private val avatar = Bubble(Item(AVATAR, "GHOST", null), 0f, 0f, 12f, -9f)

    var onLaunch: ((String) -> Unit)? = null
    var onLongPress: ((String) -> Unit)? = null
    var iconFilter: ColorFilter? = null
        set(value) { field = value; iconPaint.colorFilter = value; invalidate() }

    private val density = resources.displayMetrics.density
    private var bubbles = listOf<Bubble>()
    private var size = 56f * density
    private val maxSpeed = 38f * density // px per second
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 230, 100); typeface = Typeface.MONOSPACE; textAlign = Paint.Align.CENTER
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Color.argb(150, 0, 255, 102)
    }
    private val src = Rect()
    private val dst = RectF()
    private var lastFrame = 0L

    private var grabbed: Bubble? = null
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var tracker: VelocityTracker? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPress = Runnable {
        val b = grabbed ?: return@Runnable
        if (!moved && b !== avatar) { performHapticFeedback(HAPTIC_FEEDBACK_ENABLED); onLongPress?.invoke(b.item.key); grabbed = null }
    }

    fun setItems(items: List<Item>) {
        val old = bubbles.associateBy { it.item.key }
        val w = max(width, 1).toFloat()
        val h = max(height, 1).toFloat()
        bubbles = items.map { item ->
            old[item.key]?.let { Bubble(item, it.x, it.y, it.vx, it.vy) }
                ?: Bubble(item, Random.nextFloat() * w, Random.nextFloat() * h, randV(), randV())
        }
        resize()
        invalidate()
    }

    companion object { const val AVATAR = "__ghost__" }

    private fun randV() = (Random.nextFloat() - 0.5f) * maxSpeed

    private fun resize() {
        if (width == 0 || bubbles.isEmpty()) return
        // Shrink icons when there are many so the swarm still fits.
        val cell = sqrt(width.toFloat() * height / bubbles.size)
        size = (cell / 1.9f).coerceIn(34f * density, 64f * density)
        label.textSize = max(9f * density, size * 0.2f)
        glow.strokeWidth = 1f * density
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        for (b in bubbles) {
            if (b.x > w || b.y > h || b.x == 0f) { b.x = Random.nextFloat() * w; b.y = Random.nextFloat() * h }
        }
        resize()
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastFrame == 0L) 0f else min(0.05f, (now - lastFrame) / 1e9f)
        lastFrame = now
        val half = size / 2
        val w = width.toFloat()
        val h = height.toFloat() - label.textSize * 1.4f

        for (b in bubbles) {
            if (b !== grabbed) {
                // Gentle random wander, capped speed, bounce off the edges.
                b.vx += (Random.nextFloat() - 0.5f) * maxSpeed * dt * 2
                b.vy += (Random.nextFloat() - 0.5f) * maxSpeed * dt * 2
                val sp = hypot(b.vx, b.vy)
                val cap = if (sp > maxSpeed * 1.2f) 0.96f else 1f
                b.vx *= cap; b.vy *= cap
                if (avatarState != null) {
                    val dx = b.x - avatar.x; val dy = b.y - avatar.y
                    val d = hypot(dx, dy)
                    val keep = avatarRadius() * 2.1f
                    if (d in 0.1f..keep) {
                        val push = (keep - d) / keep * maxSpeed * 6 * dt
                        b.vx += dx / d * push * 10; b.vy += dy / d * push * 10
                    }
                }
                b.x += b.vx * dt
                b.y += b.vy * dt
                if (b.x < half) { b.x = half; b.vx = -b.vx }
                if (b.x > w - half) { b.x = w - half; b.vx = -b.vx }
                if (b.y < half) { b.y = half; b.vy = -b.vy }
                if (b.y > h - half) { b.y = h - half; b.vy = -b.vy }
            }
            val icon = b.item.icon
            dst.set(b.x - half, b.y - half, b.x + half, b.y + half)
            if (icon != null) {
                src.set(0, 0, icon.width, icon.height)
                canvas.drawBitmap(icon, src, dst, iconPaint)
            }
            if (b === grabbed) canvas.drawOval(dst.left - 6, dst.top - 6, dst.right + 6, dst.bottom + 6, glow)
            canvas.drawText(b.item.label.take(11), b.x, b.y + half + label.textSize * 1.15f, label)
        }
        drawAvatar(canvas, dt, w, h)
        if (windowVisibility == VISIBLE) postInvalidateOnAnimation()
    }

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); textAlign = Paint.Align.CENTER }
    private var blinkAt = 0f

    private fun avatarRadius() = max(size * 1.3f, 62f * density)

    private fun stateColor(st: String) = when (st) {
        "listening" -> Color.rgb(0, 255, 102)
        "hearing" -> Color.rgb(255, 190, 0)
        "thinking" -> Color.rgb(0, 220, 255)
        "speaking" -> Color.rgb(180, 120, 255)
        "alert" -> Color.rgb(255, 40, 40)
        "idle" -> Color.rgb(0, 160, 70)
        else -> Color.rgb(200, 60, 60)
    }

    private fun drawAvatar(c: Canvas, dt: Float, w: Float, h: Float) {
        val provider = avatarState ?: return
        val st = provider()
        val col = stateColor(st.state)
        val r = avatarRadius()
        val b = avatar
        if (b.x == 0f && b.y == 0f) { b.x = w / 2; b.y = h / 2 }
        if (b !== grabbed) {
            b.x += b.vx * dt; b.y += b.vy * dt
            if (b.x < r) { b.x = r; b.vx = -b.vx }
            if (b.x > w - r) { b.x = w - r; b.vx = -b.vx }
            if (b.y < r) { b.y = r; b.vy = -b.vy }
            if (b.y > h - r) { b.y = h - r; b.vy = -b.vy }
            val sp = hypot(b.vx, b.vy)
            if (sp > maxSpeed * 0.6f) { b.vx *= 0.97f; b.vy *= 0.97f }
            if (sp < maxSpeed * 0.2f) { b.vx += (Random.nextFloat() - 0.5f) * 4; b.vy += (Random.nextFloat() - 0.5f) * 4 }
        }
        val t = System.nanoTime() / 1e9f
        val cx = b.x; val cy = b.y

        // State effect around the head.
        ring.color = col
        when (st.state) {
            "listening", "idle" -> for (k in 0 until 3) {   // slow sonar ripples
                val phase = ((t * 0.6f + k / 3f) % 1f)
                ring.strokeWidth = 2f * density
                ring.alpha = ((1 - phase) * 160).toInt()
                c.drawCircle(cx, cy, r * (1f + phase * 0.9f), ring)
            }
            "hearing", "alert" -> {                            // fast pulse
                val p = (sin(t * 12f) + 1) / 2
                ring.strokeWidth = (3 + p * 4) * density; ring.alpha = 220
                c.drawCircle(cx, cy, r * (1.12f + p * 0.12f), ring)
            }
            "thinking" -> {                                    // orbiting arcs
                ring.strokeWidth = 4f * density; ring.alpha = 230
                for (k in 0 until 3) {
                    val a = (t * 220f + k * 120f) % 360f
                    c.drawArc(cx - r * 1.25f, cy - r * 1.25f, cx + r * 1.25f, cy + r * 1.25f, a, 60f, false, ring)
                }
            }
            "speaking" -> {                                    // voice bars
                fill.color = col
                for (k in 0 until 24) {
                    val ang = k * (Math.PI * 2 / 24)
                    val len = r * (0.15f + 0.35f * ((sin(t * 9f + k * 1.7f) + 1) / 2))
                    val x1 = cx + cos(ang).toFloat() * r * 1.1f; val y1 = cy + sin(ang).toFloat() * r * 1.1f
                    val x2 = cx + cos(ang).toFloat() * (r * 1.1f + len); val y2 = cy + sin(ang).toFloat() * (r * 1.1f + len)
                    ring.strokeWidth = 3f * density; ring.alpha = 220
                    c.drawLine(x1, y1, x2, y2, ring)
                }
            }
            else -> { ring.strokeWidth = 2f * density; ring.alpha = 90; c.drawCircle(cx, cy, r * 1.1f, ring) }
        }

        // Head: dark visor with glowing outline.
        fill.color = Color.argb(235, 0, 12, 4)
        c.drawCircle(cx, cy, r, fill)
        ring.strokeWidth = 3f * density; ring.alpha = 255
        c.drawCircle(cx, cy, r, ring)

        // Eyes (blink every few seconds; squint while thinking).
        if (t > blinkAt + 4f + Random.nextFloat()) blinkAt = t
        val blink = t - blinkAt < 0.15f
        val eyeH = when { blink -> r * 0.05f; st.state == "thinking" -> r * 0.12f; st.state == "hearing" -> r * 0.38f; else -> r * 0.28f }
        val eyeW = r * 0.22f
        fill.color = col
        fill.setShadowLayer(12f * density, 0f, 0f, col)
        for (side in listOf(-1, 1)) {
            val ex = cx + side * r * 0.36f; val ey = cy - r * 0.12f
            c.drawRoundRect(ex - eyeW / 2, ey - eyeH / 2, ex + eyeW / 2, ey + eyeH / 2, eyeW / 3, eyeW / 3, fill)
        }
        fill.clearShadowLayer()

        // Mouth: flat when idle, moving while speaking.
        ring.strokeWidth = 3f * density
        val mw = r * 0.5f; val my = cy + r * 0.42f
        if (st.state == "speaking") {
            val open = r * 0.06f + r * 0.12f * ((sin(t * 14f) + 1) / 2)
            c.drawRoundRect(cx - mw / 2, my - open, cx + mw / 2, my + open, open, open, ring)
        } else c.drawLine(cx - mw / 2, my, cx + mw / 2, my, ring)

        // Name tag.
        tag.color = col
        tag.textSize = max(13f * density, r * 0.24f)
        fill.color = Color.argb(200, 0, 0, 0)
        val bw = max(tag.measureText(st.name), label.measureText("${st.brain} · ${st.state}")) / 2 + 10 * density
        c.drawRoundRect(cx - bw, cy + r + tag.textSize * 0.2f, cx + bw, cy + r + tag.textSize * 2.9f, 8 * density, 8 * density, fill)
        c.drawText(st.name, cx, cy + r + tag.textSize * 1.3f, tag)
        label.color = col
        c.drawText("${st.brain} · ${st.state}", cx, cy + r + tag.textSize * 2.5f, label)
        label.color = Color.rgb(0, 230, 100)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        lastFrame = 0L
        if (visibility == VISIBLE) invalidate()
    }

    private fun hit(x: Float, y: Float): Bubble? {
        val r = size * 0.65f
        return bubbles.lastOrNull { hypot(it.x - x, it.y - y) < r }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                grabbed = (if (avatarState != null && hypot(avatar.x - e.x, avatar.y - e.y) < avatarRadius() * 1.2f) avatar else null)
                    ?: hit(e.x, e.y) ?: return false
                downX = e.x; downY = e.y; moved = false
                tracker = VelocityTracker.obtain().also { it.addMovement(e) }
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val b = grabbed ?: return false
                tracker?.addMovement(e)
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) { moved = true; removeCallbacks(longPress) }
                if (moved) { b.x = e.x; b.y = e.y }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                val b = grabbed
                if (b != null) {
                    if (!moved) { if (b === avatar) onAvatarTap?.invoke() else onLaunch?.invoke(b.item.key) }
                    else tracker?.let {
                        it.addMovement(e); it.computeCurrentVelocity(1000)
                        b.vx = it.xVelocity.coerceIn(-maxSpeed * 25, maxSpeed * 25)
                        b.vy = it.yVelocity.coerceIn(-maxSpeed * 25, maxSpeed * 25)
                    }
                }
                grabbed = null; tracker?.recycle(); tracker = null
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress); grabbed = null; tracker?.recycle(); tracker = null
            }
        }
        return super.onTouchEvent(e)
    }
}
