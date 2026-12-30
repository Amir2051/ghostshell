package dev.ghost.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * A glass strip of image or video results with thumbnails. Tap one to open it (videos open in
 * YouTube when it's a YouTube link). Thumbnails are fetched over HTTPS only and never saved.
 */
class MediaPanel(context: Context) : LinearLayout(context) {

    class Item(val title: String, val thumb: String, val url: String, val page: String, val kind: String)

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val row = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val heading = TextView(context)
    private var generation = 0

    init {
        orientation = VERTICAL
        visibility = View.GONE
        setPadding(dp(16), dp(10), dp(10), dp(14))
        background = GradientDrawable().apply {
            setColor(Color.argb(232, 3, 16, 26))
            setStroke(dp(1), Color.argb(70, 127, 233, 255))
            cornerRadius = dp(24).toFloat()
        }
        isClickable = true
        val top = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        heading.apply { setTextColor(AuroraView.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); letterSpacing = 0.08f }
        top.addView(heading, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(context).apply {
            text = "✕"; setTextColor(AuroraView.DIM); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER; contentDescription = "Close"
            setOnClickListener { hide() }
        }, LayoutParams(dp(44), dp(36)))
        addView(top, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(row) },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    var onVisibility: ((Boolean) -> Unit)? = null

    fun show(kind: String, query: String, items: List<Item>) {
        if (items.isEmpty()) return
        val gen = ++generation
        heading.text = "${if (kind == "video") "VIDEOS" else "IMAGES"} · $query".uppercase()
        row.removeAllViews()
        val w = if (kind == "video") 220 else 170
        val h = if (kind == "video") 124 else 150
        for (it in items) {
            val img = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply { setColor(Color.argb(30, 127, 233, 255)); cornerRadius = dp(14).toFloat() }
                clipToOutline = true
                outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            }
            val cell = LinearLayout(context).apply {
                orientation = VERTICAL
                isClickable = true
                contentDescription = it.title
                setOnClickListener { _ -> open(it) }
                addView(FrameLayout(context).apply {
                    addView(img, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                    if (it.kind == "video") addView(TextView(context).apply {
                        text = "▶"; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                        setShadowLayer(8f, 0f, 0f, Color.BLACK)
                    }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
                }, LayoutParams(dp(w), dp(h)))
                addView(TextView(context).apply {
                    text = it.title; setTextColor(AuroraView.FG); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                }, LayoutParams(dp(w), LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            row.addView(cell, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(12) })
            pool.execute {
                val bmp = fetch(it.thumb, dp(w))
                if (bmp != null) ui.post { if (gen == generation) img.setImageBitmap(bmp) }
            }
        }
        visibility = View.VISIBLE
        onVisibility?.invoke(true)
    }

    fun hide() {
        if (visibility != View.VISIBLE) return
        generation++
        visibility = View.GONE
        row.removeAllViews()
        onVisibility?.invoke(false)
    }

    private fun open(it: Item) {
        val target = if (it.kind == "video") it.url else it.page.ifBlank { it.url }
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    private fun fetch(url: String, targetW: Int): Bitmap? {
        if (!url.startsWith("https://")) return null
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "GhostShell/2.0")
            val bytes = c.inputStream.use { s ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = s.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 3_000_000) return null
                }
                out.toByteArray()
            }
            c.disconnect()
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var sample = 1
            while (o.outWidth / (sample * 2) >= targetW) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: Exception) { null }
    }

    override fun onDetachedFromWindow() {
        pool.shutdownNow()
        super.onDetachedFromWindow()
    }
}
