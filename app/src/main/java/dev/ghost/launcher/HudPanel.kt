package dev.ghost.launcher

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.*
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * GhostShell's own pull-down: swipe down on the home screen and a HUD control panel drops from
 * the top. Hexagon tiles for Wi-Fi, Bluetooth, airplane mode, flashlight, rotation, Do Not
 * Disturb, lock and settings; segmented brightness and volume bars; and notification cards.
 * Android doesn't let apps flip Wi-Fi, Bluetooth or airplane mode, so those tiles show their
 * state and open Android's own small panel. Swipe up, tap below it or press Back to close.
 */
@SuppressLint("ViewConstructor")
class HudPanel(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d
    var accent = Color.parseColor("#3DF5FF")
    private val warm = Color.parseColor("#FF4FD8")
    private val ink = Color.parseColor("#05070D")

    var isOpen = false
        private set
    /** 0 = hidden, 1 = fully down. */
    private var reveal = 0f

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val main = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { if (isOpen) { refresh(); invalidate(); main.postDelayed(this, 1000) } }
    }

    // ---------- live state ----------
    private class Tile(val id: String, val glyph: String, val label: String) {
        var on = false; var sub = ""; val rect = RectF()
    }
    private val tiles = listOf(
        Tile("wifi", "wifi", "WI-FI"), Tile("bt", "bt", "BLUETOOTH"), Tile("plane", "plane", "AIRPLANE"),
        // "LIGHT" becomes "MIYA" (talk now) on tablets without a flash.
        Tile("torch", "torch", "LIGHT"), Tile("rotate", "rotate", "ROTATE"), Tile("dnd", "moon", "DO NOT DISTURB"),
        Tile("lock", "lock", "LOCK"), Tile("settings", "gear", "SETTINGS"))
    private var battery = 0; private var charging = false
    private var brightness = 0.5f; private var volume = 0.5f
    private var torchOn = false
    private var torchId: String? = null
    private val brightRect = RectF(); private val volRect = RectF()
    private val clearRect = RectF(); private val panelRect = RectF()
    private class Card(val note: GhostNotifications.Note, val rect: RectF = RectF())
    private var cards = listOf<Card>()

    init {
        visibility = GONE
        try {
            val cm = context.getSystemService(CameraManager::class.java)
            torchId = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                override fun onTorchModeChanged(id: String, enabled: Boolean) { if (id == torchId) { torchOn = enabled; invalidate() } }
            }, main)
        } catch (_: Exception) {}
    }

    private fun refresh() {
        val ctx = context
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val onWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        tiles[0].on = onWifi
        tiles[0].sub = if (onWifi) {
            @Suppress("DEPRECATION")
            val ssid = try { ctx.applicationContext.getSystemService(WifiManager::class.java).connectionInfo.ssid } catch (_: Exception) { null }
            ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" } ?: "connected"
        } else "off"
        val bt = Settings.Global.getInt(ctx.contentResolver, "bluetooth_on", 0) == 1
        tiles[1].on = bt; tiles[1].sub = if (bt) "on" else "off"
        val plane = Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        tiles[2].on = plane; tiles[2].sub = if (plane) "on" else "off"
        if (torchId == null) { tiles[3].on = GhostService.state == "hearing"; tiles[3].sub = "talk now" }
        else { tiles[3].on = torchOn; tiles[3].sub = if (torchOn) "on" else "off" }
        val rot = Settings.System.getInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        tiles[4].on = rot; tiles[4].sub = if (rot) "auto" else "locked"
        val filter = ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter
        val dnd = filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        tiles[5].on = dnd; tiles[5].sub = if (dnd) "on" else "off"
        tiles[6].sub = "now"; tiles[7].sub = "all"
        val bm = ctx.getSystemService(BatteryManager::class.java)
        battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        charging = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 } ?: false
        brightness = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        val am = ctx.getSystemService(AudioManager::class.java)
        volume = am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        cards = GhostNotifications.recent().sortedByDescending { it.time }.distinctBy { it.key }.take(5).map { Card(it) }
    }

    fun open() {
        if (isOpen) return
        isOpen = true
        refresh()
        visibility = VISIBLE
        animator(1f)
        main.removeCallbacks(tick); main.postDelayed(tick, 1000)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        main.removeCallbacks(tick)
        animator(0f)
    }

    private fun animator(to: Float) {
        android.animation.ValueAnimator.ofFloat(reveal, to).apply {
            duration = 320; interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { reveal = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { if (reveal <= 0.01f) visibility = GONE }
            })
            start()
        }
    }

    // ---------- drawing ----------

    override fun onDraw(c: Canvas) {
        if (reveal <= 0f) return
        val w = width.toFloat()
        // Dim the home screen behind.
        c.drawColor(Color.argb((150 * reveal).toInt(), 0, 0, 0))
        val ph = min(height * 0.9f, layoutHeight(w))
        val top = -(ph + dp(60f)) * (1 - reveal)
        c.save(); c.translate(0f, top)
        val m = dp(18f)
        val inset = (rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0).toFloat()
        panelRect.set(m, inset + dp(10f), w - m, ph + inset)
        drawFrame(c, panelRect)
        var y = panelRect.top + dp(28f)

        // Header: time, date, battery.
        val now = Date()
        text.color = Color.WHITE; text.textSize = dp(46f); text.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        text.textAlign = Paint.Align.LEFT
        c.drawText(SimpleDateFormat("h:mm", Locale.US).format(now), panelRect.left + dp(28f), y + dp(40f), text)
        text.typeface = Typeface.MONOSPACE; text.textSize = dp(14f); text.color = accent
        c.drawText(SimpleDateFormat("EEE · d MMM yyyy", Locale.US).format(now).uppercase(Locale.US) + "   //  MIYA CONTROL", panelRect.left + dp(30f), y + dp(64f), text)
        drawBattery(c, panelRect.right - dp(150f), y + dp(14f))
        y += dp(92f)
        hairline(c, y)
        y += dp(20f)

        // Tiles: two rows of four hexagons.
        val cols = 4
        val cellW = (panelRect.width() - dp(56f)) / cols
        val hex = min(cellW * 0.42f, dp(46f))
        for ((i, t) in tiles.withIndex()) {
            val cx = panelRect.left + dp(28f) + cellW * (i % cols) + cellW / 2
            val cy = y + hex + (i / cols) * (hex * 2 + dp(54f))
            t.rect.set(cx - cellW / 2, cy - hex, cx + cellW / 2, cy + hex + dp(40f))
            drawTile(c, t, cx, cy, hex)
        }
        y += 2 * (hex * 2 + dp(54f)) + dp(4f)
        hairline(c, y)
        y += dp(24f)

        // Brightness and volume bars.
        brightRect.set(panelRect.left + dp(80f), y, panelRect.right - dp(40f), y + dp(26f))
        drawBar(c, brightRect, brightness, "sun", "BRIGHT")
        y += dp(46f)
        volRect.set(panelRect.left + dp(80f), y, panelRect.right - dp(40f), y + dp(26f))
        drawBar(c, volRect, volume, "vol", "VOLUME")
        y += dp(48f)
        hairline(c, y)
        y += dp(22f)

        // Notifications.
        text.textSize = dp(13f); text.color = accent; text.textAlign = Paint.Align.LEFT
        c.drawText("NOTIFICATIONS · ${cards.size}", panelRect.left + dp(30f), y + dp(10f), text)
        text.textAlign = Paint.Align.RIGHT; text.color = if (cards.isEmpty()) Color.argb(90, 255, 255, 255) else warm
        c.drawText("CLEAR ALL ▸", panelRect.right - dp(30f), y + dp(10f), text)
        clearRect.set(panelRect.right - dp(150f), y - dp(14f), panelRect.right - dp(14f), y + dp(26f))
        y += dp(24f)
        if (cards.isEmpty()) {
            text.textAlign = Paint.Align.CENTER; text.color = Color.argb(120, 255, 255, 255); text.textSize = dp(14f)
            c.drawText("// all clear", panelRect.centerX(), y + dp(34f), text)
        }
        for (card in cards) {
            card.rect.set(panelRect.left + dp(26f), y, panelRect.right - dp(26f), y + dp(62f))
            drawCard(c, card)
            y += dp(70f)
        }
        // Grab handle.
        stroke.color = accent; stroke.alpha = 170; stroke.strokeWidth = dp(3f)
        c.drawLine(panelRect.centerX() - dp(36f), panelRect.bottom - dp(14f), panelRect.centerX() + dp(36f), panelRect.bottom - dp(14f), stroke)
        c.restore()
        if (isOpen) postInvalidateDelayed(40)
    }

    private fun layoutHeight(w: Float): Float {
        val cellW = (w - dp(36f) - dp(56f)) / 4
        val hex = min(cellW * 0.42f, dp(46f))
        val rows = maxOf(1, cards.size)
        return dp(10f) + dp(28f) + dp(92f) + dp(20f) + 2 * (hex * 2 + dp(54f)) + dp(4f) + dp(24f) + dp(46f) + dp(48f) +
            dp(22f) + dp(24f) + rows * dp(70f) + dp(36f)
    }

    /** Chamfered glass frame with a moving scan line and corner brackets. */
    private fun drawFrame(c: Canvas, r: RectF) {
        val cut = dp(26f)
        val p = Path().apply {
            moveTo(r.left, r.top); lineTo(r.right, r.top); lineTo(r.right, r.bottom - cut)
            lineTo(r.right - cut, r.bottom); lineTo(r.left + cut, r.bottom); lineTo(r.left, r.bottom - cut); close()
        }
        fill.shader = LinearGradient(0f, r.top, 0f, r.bottom, Color.argb(252, 6, 14, 24), Color.argb(250, 3, 7, 14), Shader.TileMode.CLAMP)
        c.drawPath(p, fill); fill.shader = null
        // Faint grid.
        stroke.strokeWidth = 1f; stroke.color = accent; stroke.alpha = 14
        var gx = r.left; while (gx < r.right) { c.drawLine(gx, r.top, gx, r.bottom, stroke); gx += dp(32f) }
        var gy = r.top; while (gy < r.bottom) { c.drawLine(r.left, gy, r.right, gy, stroke); gy += dp(32f) }
        // Scan line.
        val t = (System.currentTimeMillis() % 4000) / 4000f
        val sy = r.top + r.height() * t
        fill.shader = LinearGradient(0f, sy - dp(40f), 0f, sy, Color.TRANSPARENT, Color.argb(28, Color.red(accent), Color.green(accent), Color.blue(accent)), Shader.TileMode.CLAMP)
        c.save(); c.clipPath(p); c.drawRect(r.left, sy - dp(40f), r.right, sy, fill); c.restore(); fill.shader = null
        // Edge glow and brackets.
        stroke.alpha = 150; stroke.strokeWidth = dp(1.5f); c.drawPath(p, stroke)
        stroke.alpha = 255; stroke.strokeWidth = dp(3f)
        val b = dp(28f)
        c.drawLine(r.left, r.top + b, r.left, r.top, stroke); c.drawLine(r.left, r.top, r.left + b, r.top, stroke)
        c.drawLine(r.right - b, r.top, r.right, r.top, stroke); c.drawLine(r.right, r.top, r.right, r.top + b, stroke)
    }

    private fun hairline(c: Canvas, y: Float) {
        stroke.color = accent; stroke.strokeWidth = 1f; stroke.alpha = 60
        c.drawLine(panelRect.left + dp(24f), y, panelRect.right - dp(24f), y, stroke)
        fill.color = accent; fill.alpha = 200
        c.drawRect(panelRect.left + dp(24f), y - dp(1.5f), panelRect.left + dp(60f), y + dp(1.5f), fill)
    }

    private fun hexPath(cx: Float, cy: Float, r: Float): Path = Path().apply {
        for (k in 0 until 6) {
            val a = Math.toRadians(60.0 * k - 90).toFloat()
            val x = cx + r * cos(a); val y = cy + r * sin(a)
            if (k == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

    private fun drawTile(c: Canvas, t: Tile, cx: Float, cy: Float, r: Float) {
        val col = if (t.id == "dnd" || t.id == "plane") warm else accent
        val hp = hexPath(cx, cy, r)
        if (t.on) {
            fill.shader = RadialGradient(cx, cy, r * 1.6f, Color.argb(150, Color.red(col), Color.green(col), Color.blue(col)), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            c.drawCircle(cx, cy, r * 1.6f, fill); fill.shader = null
            fill.color = col; fill.alpha = 235; c.drawPath(hp, fill)
        } else {
            fill.color = Color.argb(150, 8, 20, 32); c.drawPath(hp, fill)
        }
        stroke.color = col; stroke.alpha = if (t.on) 255 else 170; stroke.strokeWidth = dp(1.8f)
        c.drawPath(hp, stroke)
        // Rotating tick ring on active tiles.
        if (t.on) {
            stroke.strokeWidth = dp(1.2f); stroke.alpha = 140
            val spin = (System.currentTimeMillis() % 6000) / 6000f * 360f
            for (k in 0 until 3) {
                val a0 = spin + k * 120f
                c.drawArc(cx - r * 1.22f, cy - r * 1.22f, cx + r * 1.22f, cy + r * 1.22f, a0, 40f, false, stroke)
            }
        }
        // Glyph.
        val glyph = if (t.id == "torch" && torchId == null) "mic" else t.glyph
        Glyphs.get(glyph)?.let { paths ->
            val s = r * 1.05f / 32f
            c.save(); c.translate(cx - 16 * s, cy - 16 * s); c.scale(s, s)
            stroke.color = if (t.on) ink else col; stroke.alpha = 255; stroke.strokeWidth = 2.2f
            for (p in paths) c.drawPath(p, stroke)
            c.restore()
        }
        text.textAlign = Paint.Align.CENTER
        text.color = Color.WHITE; text.alpha = 230; text.textSize = dp(11.5f)
        c.drawText(if (t.id == "torch" && torchId == null) "MIYA" else t.label, cx, cy + r + dp(20f), text)
        text.color = col; text.alpha = 200; text.textSize = dp(10.5f)
        c.drawText(t.sub.take(16).uppercase(Locale.US), cx, cy + r + dp(35f), text)
        text.alpha = 255
    }

    private fun drawBar(c: Canvas, r: RectF, v: Float, glyph: String, label: String) {
        Glyphs.get(glyph)?.let { paths ->
            val s = dp(26f) / 32f
            c.save(); c.translate(panelRect.left + dp(36f), r.centerY() - 13 * d); c.scale(s, s)
            stroke.color = accent; stroke.alpha = 255; stroke.strokeWidth = 2.2f
            for (p in paths) c.drawPath(p, stroke)
            c.restore()
        }
        val n = 24
        val gap = dp(4f)
        val segW = (r.width() - gap * (n - 1)) / n
        val lit = (v * n).toInt().coerceIn(0, n)
        for (k in 0 until n) {
            val x = r.left + k * (segW + gap)
            val p = Path().apply {
                moveTo(x + dp(5f), r.top); lineTo(x + segW + dp(5f), r.top); lineTo(x + segW, r.bottom); lineTo(x, r.bottom); close()
            }
            if (k < lit) {
                val f = k / (n - 1f)
                fill.color = blend(accent, warm, f * 0.6f); fill.alpha = 230
            } else { fill.color = accent; fill.alpha = 30 }
            c.drawPath(p, fill)
        }
        text.textAlign = Paint.Align.RIGHT; text.color = accent; text.textSize = dp(10.5f)
        c.drawText("$label ${(v * 100).toInt()}%", r.right, r.top - dp(5f), text)
    }

    private fun drawBattery(c: Canvas, x: Float, y: Float) {
        val w = dp(96f); val h = dp(34f)
        stroke.color = accent; stroke.alpha = 220; stroke.strokeWidth = dp(1.6f)
        c.drawRect(x, y, x + w, y + h, stroke)
        c.drawRect(x + w, y + h * 0.32f, x + w + dp(5f), y + h * 0.68f, stroke)
        val col = when { battery <= 15 -> Color.parseColor("#FF3B5C"); charging -> Color.parseColor("#7CFF8A"); else -> accent }
        val segs = 10
        val lit = (battery / 10f).toInt().coerceIn(if (battery > 0) 1 else 0, segs)
        val sw = (w - dp(8f)) / segs
        fill.color = col
        for (k in 0 until lit) { fill.alpha = 220; c.drawRect(x + dp(4f) + k * sw, y + dp(4f), x + dp(4f) + (k + 1) * sw - dp(2f), y + h - dp(4f), fill) }
        text.textAlign = Paint.Align.LEFT; text.color = Color.WHITE; text.textSize = dp(13f)
        c.drawText((if (charging) "⚡" else "") + "$battery%", x, y + h + dp(18f), text)
    }

    private fun drawCard(c: Canvas, card: Card) {
        val r = card.rect
        val cut = dp(10f)
        val p = Path().apply {
            moveTo(r.left + cut, r.top); lineTo(r.right, r.top); lineTo(r.right, r.bottom - cut)
            lineTo(r.right - cut, r.bottom); lineTo(r.left, r.bottom); lineTo(r.left, r.top + cut); close()
        }
        fill.color = Color.argb(170, 10, 26, 40); c.drawPath(p, fill)
        stroke.color = accent; stroke.alpha = 90; stroke.strokeWidth = dp(1f); c.drawPath(p, stroke)
        fill.color = accent; fill.alpha = 230; c.drawRect(r.left, r.top + cut, r.left + dp(3f), r.bottom, fill)
        val n = card.note
        text.textAlign = Paint.Align.LEFT; text.textSize = dp(11f); text.color = accent
        c.drawText(n.app.uppercase(Locale.US).take(28), r.left + dp(16f), r.top + dp(18f), text)
        text.textAlign = Paint.Align.RIGHT; text.color = Color.argb(140, 255, 255, 255)
        c.drawText(SimpleDateFormat("h:mm a", Locale.US).format(Date(n.time)), r.right - dp(16f), r.top + dp(18f), text)
        text.textAlign = Paint.Align.LEFT; text.color = Color.WHITE; text.textSize = dp(14f)
        val line = listOf(n.title, n.text).filter { it.isNotBlank() }.joinToString(" — ")
        val maxW = r.width() - dp(32f)
        val shown = if (text.measureText(line) <= maxW) line else {
            var k = line.length; while (k > 0 && text.measureText(line.take(k) + "…") > maxW) k--; line.take(k) + "…"
        }
        c.drawText(shown, r.left + dp(16f), r.top + dp(44f), text)
    }

    private fun blend(a: Int, b: Int, f: Float) = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt())

    // ---------- touch ----------

    private var downX = 0f; private var downY = 0f
    private var dragBar: RectF? = null
    private var closing = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isOpen) return false
        val top = -(panelRect.bottom + dp(60f)) * (1 - reveal)
        val x = e.x; val y = e.y - top
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; closing = false
                dragBar = when { inBar(brightRect, x, y) -> brightRect; inBar(volRect, x, y) -> volRect; else -> null }
                dragBar?.let { setBar(it, x) }
            }
            MotionEvent.ACTION_MOVE -> {
                val bar = dragBar
                if (bar != null) setBar(bar, x)
                else if (!closing && downY - e.y > dp(60f) && abs(e.x - downX) < downY - e.y) { closing = true; close() }
            }
            MotionEvent.ACTION_UP -> {
                if (dragBar == null && !closing && abs(e.x - downX) < dp(16f) && abs(e.y - downY) < dp(16f)) tap(x, y)
                dragBar = null
            }
        }
        return true
    }

    private fun inBar(r: RectF, x: Float, y: Float) = y in (r.top - dp(14f))..(r.bottom + dp(14f)) && x in (r.left - dp(60f))..(r.right + dp(20f))

    private fun setBar(r: RectF, x: Float) {
        val v = ((x - r.left) / r.width()).coerceIn(0f, 1f)
        if (r === brightRect) {
            brightness = maxOf(0.02f, v)
            if (Settings.System.canWrite(context)) {
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (brightness * 255).toInt())
            }
        } else {
            volume = v
            val am = context.getSystemService(AudioManager::class.java)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, (v * am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).toInt(), 0)
        }
        invalidate()
    }

    private fun tap(x: Float, y: Float) {
        if (y > panelRect.bottom) { close(); return }
        tiles.firstOrNull { it.rect.contains(x, y) }?.let { toggle(it); return }
        if (clearRect.contains(x, y)) {
            try { GhostNotifications.instance?.cancelAllNotifications() } catch (_: Exception) {}
            main.postDelayed({ refresh(); invalidate() }, 300)
            return
        }
        cards.firstOrNull { it.rect.contains(x, y) }?.let { card ->
            val launch = context.packageManager.getLaunchIntentForPackage(card.note.pkg)
            try { GhostNotifications.instance?.cancelNotification(card.note.key) } catch (_: Exception) {}
            if (launch != null) { close(); context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    private fun toggle(t: Tile) {
        val ctx = context
        fun open(i: Intent) { close(); try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
        when (t.id) {
            "wifi" -> open(Intent(Settings.Panel.ACTION_WIFI))
            "bt" -> open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            "plane" -> open(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS))
            "torch" -> torchId?.let { id ->
                try { ctx.getSystemService(CameraManager::class.java).setTorchMode(id, !torchOn) } catch (_: Exception) {}
            } ?: run { close(); if (!GhostService.listenNow()) GhostService.start(ctx) }
            "rotate" -> if (Settings.System.canWrite(ctx))
                Settings.System.putInt(ctx.contentResolver, Settings.System.ACCELEROMETER_ROTATION, if (t.on) 0 else 1)
            else open(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)))
            "dnd" -> GhostNotifications.instance?.requestInterruptionFilter(
                if (t.on) NotificationListenerService.INTERRUPTION_FILTER_ALL else NotificationListenerService.INTERRUPTION_FILTER_PRIORITY)
                ?: open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "lock" -> { close(); main.postDelayed({ GhostAdmin.lock(ctx) }, 350) }
            "settings" -> open(Intent(Settings.ACTION_SETTINGS))
        }
        main.postDelayed({ refresh(); invalidate() }, 250)
    }
}
