package dev.ghost.launcher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import kotlin.random.Random

/** Falling-glyph background. Draws into an offscreen bitmap so trails fade out. */
class MatrixView(context: Context) : View(context) {

    var running = true
        set(value) {
            field = value
            if (value) invalidate()
        }

    private val glyphs = "アイウエオカキクケコサシスセソタチツテトナニヌネノ0123456789ABCDEF<>/\\{}[]#$%&*".toCharArray()
    private val sizePx = 16f * resources.displayMetrics.scaledDensity
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(180, 255, 200); textSize = sizePx; typeface = Typeface.MONOSPACE
    }
    private val tail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 200, 80); textSize = sizePx; typeface = Typeface.MONOSPACE
    }
    private val fade = Paint().apply { color = Color.argb(28, 0, 0, 0) }

    private var buffer: Bitmap? = null
    private var bufferCanvas: Canvas? = null
    private var drops = FloatArray(0)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0) return
        buffer?.recycle()
        buffer = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            bufferCanvas = Canvas(it).apply { drawColor(Color.BLACK) }
        }
        val cols = (w / sizePx).toInt() + 1
        drops = FloatArray(cols) { Random.nextFloat() * -h / sizePx }
    }

    override fun onDraw(canvas: Canvas) {
        val buf = buffer ?: return
        val c = bufferCanvas ?: return
        if (running) {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fade)
            for (i in drops.indices) {
                val x = i * sizePx
                val y = drops[i] * sizePx
                if (y > 0) {
                    c.drawText(glyphs[Random.nextInt(glyphs.size)].toString(), x, y - sizePx, tail)
                    c.drawText(glyphs[Random.nextInt(glyphs.size)].toString(), x, y, head)
                }
                drops[i] += 1f
                if (y > height && Random.nextFloat() > 0.975f) drops[i] = 0f
            }
        }
        canvas.drawBitmap(buf, 0f, 0f, null)
        if (running && windowVisibility == VISIBLE) postInvalidateDelayed(55)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidate()
    }

    fun clear() {
        bufferCanvas?.drawColor(Color.BLACK)
        invalidate()
    }
}
