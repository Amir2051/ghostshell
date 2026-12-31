package dev.ghost.launcher

import android.app.Activity
import android.Manifest
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.net.Uri
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.text.style.ImageSpan
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.widget.Toast
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private data class App(val label: String, val pkg: String, val cls: String, val icon: Bitmap?)

    private var green = Color.rgb(0, 255, 102)
    private var dim = Color.rgb(0, 150, 60)
    private var cyan = Color.rgb(0, 220, 255)
    private var red = Color.rgb(255, 60, 60)
    private var amber = Color.rgb(255, 190, 0)

    /** "aurora" (glass, Reactor colours; default) or "classic" (green terminal). */
    private val aurora by lazy { prefs.getString("theme", "aurora") != "classic" }
    private lateinit var auroraView: AuroraView
    private lateinit var reply: TextView
    private lateinit var dock: LinearLayout
    private lateinit var termWrap: FrameLayout
    private lateinit var kb: GhostKeyboard
    private lateinit var media: MediaPanel
    private lateinit var dockScroll: View
    private lateinit var drawer: AppDrawer
    private lateinit var hud: HudPanel
    private var systemKbOnce = false
    private val useGhostKb get() = aurora && prefs.getBoolean("ghostKeyboard", true)
    private val kbOpen get() = aurora && ::kb.isInitialized && kb.visibility == View.VISIBLE
    private val replyText = StringBuilder()

    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("ghost", MODE_PRIVATE) }

    private lateinit var matrix: MatrixView
    private lateinit var status: TextView
    private lateinit var scroll: ScrollView
    private lateinit var out: TextView
    private lateinit var bar: LinearLayout
    private lateinit var barScroll: HorizontalScrollView
    private lateinit var floating: FloatingAppsView
    private lateinit var input: EditText

    private var apps: List<App> = emptyList()
    private val chat = mutableListOf<JSONObject>()
    private val cmdHistory = mutableListOf<String>()
    private var historyPos = 0
    private var aiBusy = false

    private val server get() = prefs.getString("server", BuildConfig.GHOST_SERVER)!!
    private val favs get() = prefs.getStringSet("favs", emptySet())!!

    private val systemPrompt =
        "You are GHOST, an AI living inside a hacker-style terminal launcher on an Android tablet. " +
            "Answer concisely in plain text (no markdown tables), with a dry, cool terminal personality."

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (aurora) {
            green = AuroraView.FG; dim = AuroraView.DIM; cyan = AuroraView.CYAN
            red = Color.rgb(255, 107, 129); amber = Color.rgb(255, 210, 122)
        }
        if (!prefs.getBoolean("avatarLiveDefault", false))
            prefs.edit().putBoolean("avatarLiveDefault", true).putString("avatarForm", "live").apply()
        if (!prefs.getBoolean("avatarAnimeDefault", false))
            prefs.edit().putBoolean("avatarAnimeDefault", true).putString("avatarForm", "anime").apply()
        buildUi()
        loadApps()
        boot()
        ui.post(tick)
        GhostBrain.ui = brainListener
    }

    override fun onDestroy() {
        super.onDestroy()
        if (GhostBrain.ui === brainListener) GhostBrain.ui = null
    }

    override fun onPause() {
        super.onPause()
        HandGesture.homeVisible = false
        HandGesture.stop()
    }

    override fun onResume() {
        super.onResume()
        matrix.running = prefs.getBoolean("matrix", true)
        loadApps()
        GhostBrain.ui = brainListener
        ensurePermissions()
        // Started (or restarted with the mic) while we're on screen, as Android requires.
        if (!GhostService.listening) GhostService.start(this)
        GhostBrain.warmRemote(this)
        // Hand gestures at the camera, only while this home screen is showing.
        if (aurora && ::drawer.isInitialized) {
            HandGesture.onPalm = { if (!hud.isOpen) { hideKb(); drawer.open() } }
            HandGesture.onFist = { if (hud.isOpen) hud.close() else if (drawer.isOpen) drawer.close() }
            HandGesture.homeVisible = true
            HandGesture.start(this)
        }
        if (useGhostKb && ::input.isInitialized) {
            systemKbOnce = false
            input.showSoftInputOnFocus = false
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        }
    }

    private fun ensurePermissions() {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        for (p in listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALENDAR, Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need += p
        if (need.isNotEmpty() && !prefs.getBoolean("askedPerms4", false)) {
            prefs.edit().putBoolean("askedPerms4", true).apply()
            requestPermissions(need.toTypedArray(), 7)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        GhostService.restart(this)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent?.getBooleanExtra("pickLockAvatar", false) == true) { pickLockAvatar(); return }
        // Home pressed while already home: reset the prompt.
        input.setText("")
        if (aurora) { toggleTerminal(false); hideKb(); media.hide(); drawer.close(); if (::hud.isInitialized) hud.close() }
        scrollDown()
    }

    /** Lets the user choose their lock screen picture (shown in the reactor core instead of MIYA). */
    private fun pickLockAvatar() {
        val i = if (Build.VERSION.SDK_INT >= 33) Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
            else Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        try { @Suppress("DEPRECATION") startActivityForResult(i, 4711) } catch (e: Exception) { Toast.makeText(this, "No photo picker", Toast.LENGTH_SHORT).show() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 4711 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        Thread {
            try {
                val src = android.graphics.ImageDecoder.createSource(contentResolver, uri)
                val bmp = android.graphics.ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                    val s = 900f / maxOf(info.size.width, info.size.height)
                    if (s < 1f) dec.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
                    dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
                java.io.File(filesDir, "lock_avatar.jpg").outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
                runOnUiThread { Toast.makeText(this, "Lock screen picture set", Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Couldn't use that picture", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    @Deprecated("Launcher swallows back")
    override fun onBackPressed() {
        if (aurora && ::hud.isInitialized && hud.isOpen) { hud.close(); return }
        if (aurora && ::drawer.isInitialized && drawer.isOpen) { drawer.close(); return }
        if (kbOpen) { hideKb(); return }
        input.setText("")
    }

    // ---------- UI ----------

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun mono(size: Float, color: Int = green) = TextView(this).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
    }

    private fun buildUi() {
        if (aurora) { buildAurora(); return }
        val root = FrameLayout(this)
        matrix = MatrixView(this)
        root.addView(matrix, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }

        status = mono(13f, dim).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = panel(0xCC000000.toInt())
        }
        col.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        floating = FloatingAppsView(this).apply {
            onLaunch = { pkg -> apps.firstOrNull { it.pkg == pkg }?.let { launch(it) } }
            onLongPress = { pkg -> apps.firstOrNull { it.pkg == pkg }?.let { toggleFav(it) } }
            avatarState = {
                val st = when {
                    GhostBrain.busy -> "thinking"
                    else -> GhostService.state
                }
                val brain = when {
                    LocalLlm.loaded -> "qwen3 loaded"
                    LocalLlm.available(this@MainActivity) -> "qwen3 ready"
                    else -> "no local model"
                }
                FloatingAppsView.AvatarState(st, brain, GhostBrain.speaker)
            }
            onAvatarTap = {
                if (GhostService.listenNow()) print("[vox] listening — speak now", amber)
                else { print("[!] voice service not running — starting it", amber); GhostService.start(this@MainActivity) }
            }
        }
        col.addView(floating, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.25f))

        out = mono(15f).apply {
            setText("", TextView.BufferType.EDITABLE)
            movementMethod = LinkMovementMethod.getInstance()
            setTextIsSelectable(false)
            isFocusable = false
            isFocusableInTouchMode = false
            defaultFocusHighlightEnabled = false
            setLineSpacing(0f, 1.15f)
        }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = panel(0xB3000000.toInt())
            addView(out)
            isFocusable = false
            defaultFocusHighlightEnabled = false
            setOnClickListener { focusInput() }
        }
        col.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { topMargin = dp(4) })

        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        barScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(bar)
        }
        col.addView(barScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = panel(0xE6000000.toInt())
        }
        row.addView(mono(16f, cyan).apply { text = "ghost@s9fe:~$ " })
        input = EditText(this).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(green)
            setHintTextColor(dim)
            hint = "type a command or app name…"
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, action, ev ->
                when {
                    action == EditorInfo.IME_ACTION_GO -> { submit(); true }
                    ev?.keyCode == KeyEvent.KEYCODE_ENTER -> {
                        if (ev.action == KeyEvent.ACTION_DOWN) submit()
                        true
                    }
                    else -> false
                }
            }
            setOnKeyListener { _, code, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> { recall(-1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { recall(1); true }
                    else -> false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = refreshBar(s?.toString().orEmpty())
            })
        }
        row.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
    }

    private fun panel(fill: Int) = GradientDrawable().apply {
        if (aurora) {
            setColor(Color.argb(24, 127, 233, 255))
            setStroke(dp(1), Color.argb(70, 127, 233, 255))
            cornerRadius = dp(22).toFloat()
        } else {
            setColor(fill)
            setStroke(dp(1), Color.argb(140, 0, 255, 102))
            cornerRadius = dp(4).toFloat()
        }
    }

    private fun glass(radius: Int = 22, solid: Boolean = false) = GradientDrawable().apply {
        setColor(if (solid) Color.argb(235, 4, 20, 30) else Color.argb(26, 127, 233, 255))
        setStroke(dp(1), Color.argb(72, 127, 233, 255))
        cornerRadius = dp(radius).toFloat()
    }

    // ---------- Aurora home (glass, Reactor colours) ----------

    private fun buildAurora() {
        val root = FrameLayout(this)
        matrix = MatrixView(this) // kept for commands; not shown in this theme
        auroraView = AuroraView(this).apply {
            state = {
                val st = if (GhostBrain.busy) "thinking" else GhostService.state
                val who = GhostBrain.speaker
                val detail = when (st) {
                    "listening" -> "listening for \"hey miya\""
                    "hearing" -> "hearing you"
                    "thinking" -> if (who == "GHOST") "thinking · pc" else "thinking · on-device"
                    "speaking" -> "speaking"
                    "alert" -> "camera alert"
                    "off" -> "voice off · tap to talk"
                    else -> "tap to talk"
                }
                AuroraView.State(st, who, detail)
            }
            onOrbTap = {
                if (!GhostService.listenNow()) GhostService.start(this@MainActivity)
            }
            onSwipeDown = { hideKb(); hud.open() }
            onCircle = { hideKb(); drawer.open() }
        }
        root.addView(auroraView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Left: status card.
        status = TextView(this).apply {
            setTextColor(green); setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(6).toFloat(), 1f)
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = glass()
        }
        root.addView(status, FrameLayout.LayoutParams(dp(270), WRAP_CONTENT, Gravity.START or Gravity.TOP))

        // Right: MIYA's latest reply.
        reply = TextView(this).apply {
            setTextColor(green); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setLineSpacing(dp(3).toFloat(), 1f)
            maxLines = 9
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = glass()
            text = "Say \"Hey Miya\" or tap Miya."
            setOnClickListener { toggleTerminal(true) }
        }
        root.addView(reply, FrameLayout.LayoutParams(dp(320), WRAP_CONTENT, Gravity.END or Gravity.TOP))

        // Terminal (hidden until asked for): the same output as the classic theme.
        out = mono(15f).apply {
            setText("", TextView.BufferType.EDITABLE)
            movementMethod = LinkMovementMethod.getInstance()
            isFocusable = false; isFocusableInTouchMode = false
            setLineSpacing(0f, 1.15f)
        }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            setPadding(dp(18), dp(14), dp(18), dp(14))
            addView(out)
            setOnClickListener { focusInput() }
        }
        termWrap = FrameLayout(this).apply {
            background = glass(24, solid = true)
            visibility = View.GONE
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(TextView(this@MainActivity).apply {
                text = "✕"; setTextColor(dim); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
                contentDescription = "Close terminal"
                setOnClickListener { toggleTerminal(false) }
            }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.TOP))
        }
        root.addView(termWrap, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            leftMargin = dp(40); rightMargin = dp(40); topMargin = dp(28); bottomMargin = dp(236)
        })

        // Top right: terminal toggle.
        root.addView(TextView(this).apply {
            text = "›_"; setTextColor(cyan); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER
            background = glass(26)
            contentDescription = "Terminal"
            setOnClickListener { toggleTerminal(termWrap.visibility != View.VISIBLE) }
        }, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.END or Gravity.TOP).apply { topMargin = dp(28); rightMargin = dp(40) })

        // Bottom: app matches, input pill, dock.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        barScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar); visibility = View.GONE }
        bottom.addView(barScroll, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(2), dp(14), dp(2))
            background = glass(28)
        }
        pill.addView(TextView(this).apply { text = "❯"; setTextColor(cyan); setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(10) })
        input = EditText(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(green); setHintTextColor(dim)
            hint = "Ask Miya, or type an app or command…"
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setOnEditorActionListener { _, action, ev ->
                when {
                    action == EditorInfo.IME_ACTION_GO -> { submit(); true }
                    ev?.keyCode == KeyEvent.KEYCODE_ENTER -> { if (ev.action == KeyEvent.ACTION_DOWN) submit(); true }
                    else -> false
                }
            }
            setOnKeyListener { _, code, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> { recall(-1); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { recall(1); true }
                    else -> false
                }
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = refreshBar(s?.toString().orEmpty())
            })
        }
        pill.addView(input, LinearLayout.LayoutParams(0, dp(52), 1f))
        pill.addView(android.widget.ImageView(this).apply {
            setImageDrawable(MicDrawable(cyan, 2f * resources.displayMetrics.density))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = "Talk to Miya"
            setOnClickListener { if (!GhostService.listenNow()) GhostService.start(this@MainActivity) }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        bottom.addView(pill, LinearLayout.LayoutParams(dp(560), WRAP_CONTENT).apply { bottomMargin = dp(16) })

        dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(12), dp(18), dp(10))
        }
        dockScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            background = glass(40)
            addView(dock)
        }
        bottom.addView(dockScroll, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))

        // GhostShell's own glass keyboard, shown in place of the dock while typing.
        kb = GhostKeyboard(this, input,
            onGo = { submit() },
            onMic = { hideKb(); if (!GhostService.listenNow()) GhostService.start(this@MainActivity) },
            onSystemKeyboard = {
                hideKb(); systemKbOnce = true
                input.showSoftInputOnFocus = true
                input.requestFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
            },
            onHide = { hideKb() },
        ).apply { visibility = View.GONE }
        bottom.addView(kb, LinearLayout.LayoutParams(kbWidth(), WRAP_CONTENT))

        // Image / video results, shown above the question box.
        media = MediaPanel(this).apply {
            onVisibility = { shown ->
                val m = resources.displayMetrics
                if (m.heightPixels > m.widthPixels && termWrap.visibility != View.VISIBLE) {
                    status.visibility = if (shown) View.GONE else View.VISIBLE
                    reply.visibility = status.visibility
                }
            }
        }
        bottom.addView(media, 0, LinearLayout.LayoutParams(kbWidth(), WRAP_CONTENT).apply { bottomMargin = dp(14) })
        input.showSoftInputOnFocus = !useGhostKb
        applySoftInputMode()
        // A touch (not a click: the first click after returning from another app can be lost).
        input.setOnTouchListener { _, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_UP && useGhostKb && !systemKbOnce) input.post { showKb() }
            false
        }
        input.setOnFocusChangeListener { _, has -> if (has && useGhostKb && !systemKbOnce) showKb() }
        bottom.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val lp = termWrap.layoutParams as FrameLayout.LayoutParams
            val want = v.height + dp(40)
            if (lp.bottomMargin != want) { lp.bottomMargin = want; termWrap.post { termWrap.layoutParams = lp } }
        }
        root.addView(bottom, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(26); leftMargin = dp(40); rightMargin = dp(40)
        })

        // Every app, in a glass drawer that slides up over the home screen.
        drawer = AppDrawer(this).apply { colorIcons = this@MainActivity.colorIcons }
        root.addView(drawer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        // GhostShell's own pull-down control panel (swipe down on the home screen).
        hud = HudPanel(this)
        root.addView(hud, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Not shown in this theme but used by shared code.
        floating = FloatingAppsView(this)
        setContentView(root)
        placeCards()
    }

    /** Landscape: cards beside MIYA. Portrait: side by side in the space under her. */
    private fun placeCards() {
        val m = resources.displayMetrics
        val portrait = m.heightPixels > m.widthPixels
        val side = dp(40)
        (status.layoutParams as FrameLayout.LayoutParams).apply {
            leftMargin = side
            if (portrait) { width = (m.widthPixels - 2 * side - dp(16)) / 2; topMargin = (m.heightPixels * 0.635f).toInt() }
            else { width = dp(270); topMargin = (m.heightPixels * 0.30f).toInt() }
            status.layoutParams = this
        }
        (reply.layoutParams as FrameLayout.LayoutParams).apply {
            rightMargin = side
            if (portrait) { width = (m.widthPixels - 2 * side - dp(16)) / 2; topMargin = (m.heightPixels * 0.635f).toInt() }
            else { width = dp(320); topMargin = (m.heightPixels * 0.30f).toInt() }
            reply.layoutParams = this
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (aurora) status.post {
            placeCards()
            kb.layoutParams = kb.layoutParams.apply { width = kbWidth() }
            media.layoutParams = media.layoutParams.apply { width = kbWidth() }
        }
    }

    private fun kbWidth(): Int {
        val m = resources.displayMetrics
        return minOf(m.widthPixels - dp(88), dp(900))
    }

    /** With the glass keyboard, Android must not bring the system keyboard back on its own. */
    private fun applySoftInputMode() {
        window.setSoftInputMode(
            if (useGhostKb) android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            else android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
    }

    private fun showKb() {
        if (!aurora) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
        kb.visibility = View.VISIBLE
        dockScroll.visibility = View.GONE
        val m = resources.displayMetrics
        if (m.heightPixels > m.widthPixels) { status.visibility = View.GONE; reply.visibility = View.GONE }
    }

    private fun hideKb() {
        if (!aurora || !::kb.isInitialized) return
        kb.visibility = View.GONE
        kb.reset()
        dockScroll.visibility = View.VISIBLE
        if (termWrap.visibility != View.VISIBLE) { status.visibility = View.VISIBLE; reply.visibility = View.VISIBLE }
        if (systemKbOnce) {
            systemKbOnce = false
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
            input.showSoftInputOnFocus = !useGhostKb
        }
    }

    private fun toggleTerminal(show: Boolean) {
        termWrap.visibility = if (show) View.VISIBLE else View.GONE
        val portrait = resources.displayMetrics.run { heightPixels > widthPixels }
        val mediaOpen = ::media.isInitialized && media.visibility == View.VISIBLE
        reply.visibility = if (show || (portrait && mediaOpen)) View.GONE else View.VISIBLE
        status.visibility = reply.visibility
        if (show) scrollDown()
    }

    private fun refreshDock() {
        if (!aurora) return
        dock.removeAllViews()
        // First cell: open the app drawer.
        dock.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), 0, dp(8), 0)
            isClickable = true
            contentDescription = "All apps"
            setOnClickListener { hideKb(); drawer.open() }
            addView(GlyphView(this@MainActivity, "apps", cyan).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(55, 127, 233, 255)); setStroke(dp(1), Color.argb(170, 127, 233, 255))
                }
            }, LinearLayout.LayoutParams(dp(58), dp(58)))
            addView(TextView(this@MainActivity).apply {
                text = "All apps"; setTextColor(cyan); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1; gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT).apply { topMargin = dp(5) })
        })
        val pinned = apps.filter { it.pkg in favs }
        val list = (if (pinned.isEmpty()) apps.take(10) else pinned).take(14)
        for (app in list) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), 0, dp(8), 0)
                isClickable = true
                contentDescription = app.label
                setOnClickListener { launch(app) }
                setOnLongClickListener { toggleFav(app); true }
            }
            cell.addView(FrameLayout(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(30, 127, 233, 255)); setStroke(dp(1), Color.argb(90, 127, 233, 255))
                }
                addView(android.widget.ImageView(this@MainActivity).apply {
                    setImageDrawable(iconOf(app, dp(30)))
                }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            }, LinearLayout.LayoutParams(dp(58), dp(58)))
            cell.addView(TextView(this).apply {
                text = app.label.take(10); setTextColor(dim); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1; gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(72), WRAP_CONTENT).apply { topMargin = dp(5) })
            dock.addView(cell)
        }
    }

    private fun focusInput() {
        input.requestFocus()
        if (useGhostKb && !systemKbOnce) { showKb(); return }
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
    }

    private fun scrollDown() = scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }

    private fun print(text: CharSequence, color: Int = green, newline: Boolean = true) {
        val s = SpannableString(if (newline) "$text\n" else text)
        s.setSpan(ForegroundColorSpan(color), 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.append(s)
        val e = out.editableText
        if (e != null && e.length > 30000) e.delete(0, e.length - 24000)
        scrollDown()
    }

    private fun printLink(label: String, color: Int, onClick: () -> Unit) {
        val s = SpannableString(label)
        s.setSpan(object : ClickableSpan() {
            override fun onClick(widget: View) = onClick()
            override fun updateDrawState(ds: TextPaint) {
                ds.color = color; ds.isUnderlineText = false
            }
        }, 0, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        out.append(s)
    }

    // ---------- status line ----------

    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val tick = object : Runnable {
        override fun run() {
            val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            val mi = ActivityManager.MemoryInfo().also {
                (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
            }
            val usedPct = 100 - (mi.availMem * 100 / mi.totalMem)
            val up = SystemClock.elapsedRealtime() / 1000
            if (aurora) {
                status.text = String.format(Locale.US, "Battery  %d%%%s\nBrain    %s\nVoice    %s\nCamera   %s",
                    level, if (plugged) " ⚡" else "",
                    if (prefs.getBoolean("forceLocal", false)) "MIYA · tablet" else "GHOST · PC",
                    if (GhostService.listening) "\"${GhostService.wakeLabel}\"" else "off",
                    if (System.currentTimeMillis() < prefs.getLong("alertsMutedUntil", 0L)) "muted" else "watching")
                ui.postDelayed(this, 2000)
                return
            }
            status.text = String.format(
                Locale.US, "[%s]  PWR %d%%%s  MEM %d%%  UP %dh%02dm  AI %s  LOCAL %s  VOX %s",
                clock.format(Date()), level, if (plugged) "+" else "", usedPct,
                up / 3600, (up % 3600) / 60,
                if (GhostBrain.busy) "▲▼" else if (prefs.getBoolean("forceLocal", false)) "tablet" else "pc→tablet",
                if (LocalLlm.loaded) "loaded" else if (LocalLlm.available(this@MainActivity)) "ready" else "missing",
                if (GhostService.listening) "\"${GhostService.wakeLabel}\"" else "off"
            )
            ui.postDelayed(this, 1000)
        }
    }

    // ---------- boot ----------

    private fun boot() {
        val lines = listOf(
            "GHOST//SHELL v1.0 — kernel ${System.getProperty("os.version")}" to cyan,
            "[ OK ] mounting /dev/ghost" to dim,
            "[ OK ] loading ${Build.MODEL} hardware profile" to dim,
            "[ OK ] indexing launchable binaries" to dim,
            (if (server.isBlank()) "[ !! ] uplink target: not set (type: server <pc-ip:port>)" else "[ OK ] uplink target: $server") to (if (server.isBlank()) amber else dim),
            "[ OK ] neural core: remote (llama.cpp)" to dim,
            "" to green,
            "Access granted. Type 'help' for commands, or just type to talk to GHOST." to green,
        )
        lines.forEachIndexed { i, (t, c) -> ui.postDelayed({ print(t, c) }, 120L * i) }
    }

    // ---------- apps ----------

    private fun loadApps() = thread {
        val pm = packageManager
        val list = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).filter { it.activityInfo.packageName != packageName }
            .map { App(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.name, iconBitmap(it.loadIcon(pm))) }
            .sortedBy { it.label.lowercase() }
        ui.post {
            apps = list
            updateFloating()
            refreshBar(input.text.toString())
        }
    }

    private fun iconBitmap(d: Drawable?): Bitmap? {
        d ?: return null
        val size = dp(48)
        return try {
            Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
                val c = Canvas(it)
                d.setBounds(0, 0, size, size)
                d.draw(c)
            }
        } catch (e: Exception) { null }
    }

    /** Recolours an icon to phosphor green, keeping its own shape and shading. */
    private val greenFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
        0.299f * 0.15f, 0.587f * 0.15f, 0.114f * 0.15f, 0f, 0f,
        0.299f * 1.25f, 0.587f * 1.25f, 0.114f * 1.25f, 0f, 20f,
        0.299f * 0.5f, 0.587f * 0.5f, 0.114f * 0.5f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )))

    private val colorIcons get() = prefs.getBoolean("colorIcons", false)

    /** Recolours an icon to Reactor cyan for the Aurora theme. */
    private val cyanFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
        0.299f * 0.55f, 0.587f * 0.55f, 0.114f * 0.55f, 0f, 10f,
        0.299f * 1.0f, 0.587f * 1.0f, 0.114f * 1.0f, 0f, 60f,
        0.299f * 1.1f, 0.587f * 1.1f, 0.114f * 1.1f, 0f, 80f,
        0f, 0f, 0f, 1f, 0f,
    )))

    private fun iconOf(app: App, sizePx: Int): Drawable? {
        val bmp = app.icon ?: return null
        return BitmapDrawable(resources, bmp).apply {
            setBounds(0, 0, sizePx, sizePx)
            if (!colorIcons) colorFilter = if (aurora) cyanFilter else greenFilter
        }
    }

    private fun matches(q: String): List<App> {
        val k = q.trim().lowercase()
        if (k.isEmpty()) return emptyList()
        val starts = apps.filter { it.label.lowercase().startsWith(k) }
        val contains = apps.filter { it.label.lowercase().contains(k) && it !in starts }
        return starts + contains
    }

    private fun launch(app: App) {
        print("[>] exec ${app.label}", amber)
        input.setText("")
        try {
            startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(app.pkg, app.cls)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            )
        } catch (e: Exception) {
            print("[x] failed: ${e.message}", red)
        }
    }

    private fun toggleFav(app: App) {
        val set = favs.toMutableSet()
        if (!set.add(app.pkg)) set.remove(app.pkg)
        prefs.edit().putStringSet("favs", set).apply()
        print(if (app.pkg in set) "[+] pinned ${app.label}" else "[-] unpinned ${app.label}", dim)
        refreshBar(input.text.toString())
        updateFloating()
    }

    private fun refreshBar(query: String) {
        bar.removeAllViews()
        val first = query.trim().split(" ").first().lowercase()
        val shown = if (query.isBlank() || first in commands) emptyList() else matches(query).take(12)
        barScroll.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        for (app in shown) {
            bar.addView(mono(13f, green).apply {
                text = app.label.take(12)
                gravity = Gravity.CENTER
                maxLines = 1
                setCompoundDrawables(null, iconOf(app, dp(40)), null, null)
                compoundDrawablePadding = dp(4)
                minWidth = dp(84)
                setPadding(dp(8), dp(8), dp(8), dp(6))
                background = panel(0xCC000000.toInt())
                setOnClickListener { launch(app) }
                setOnLongClickListener { toggleFav(app); true }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
    }

    private fun updateFloating() {
        val all = prefs.getBoolean("floatAll", false)
        val pinned = apps.filter { it.pkg in favs }
        val list = if (all || pinned.isEmpty()) apps else pinned
        floating.iconFilter = if (colorIcons) null else greenFilter
        floating.setItems(list.map { FloatingAppsView.Item(it.pkg, it.label, it.icon) })
        if (aurora) drawer.setApps(apps.map { a -> AppDrawer.Entry(a.label, a.pkg, a.icon, { launch(a) }, { toggleFav(a) }) })
        refreshDock()
    }

    // ---------- commands ----------

    private val commands = setOf(
        "help", "ls", "apps", "drawer", "theme", "avatar", "aegis", "keyboard", "open", "run", "ask", "ai", "clear", "cls", "server",
        "sysinfo", "neofetch", "settings", "matrix", "reset", "pin", "unpin", "whoami", "date", "icons",
        "voice", "wake", "brain", "local", "lock", "float", "lockscreen", "listen", "say", "cloudvoice", "access", "voicelock", "voiceid", "reminders", "remind", "alarm", "timer", "camalerts", "memory", "notes", "todo", "face", "look"
    )

    private fun recall(dir: Int) {
        if (cmdHistory.isEmpty()) return
        historyPos = (historyPos + dir).coerceIn(0, cmdHistory.size)
        val t = cmdHistory.getOrNull(historyPos) ?: ""
        input.setText(t)
        input.setSelection(t.length)
    }

    private fun submit() {
        val line = input.text.toString().trim()
        input.setText("")
        if (aurora) hideKb()
        if (line.isEmpty()) return
        cmdHistory.add(line)
        historyPos = cmdHistory.size
        print("ghost@s9fe:~$ $line", cyan)
        // Aurora: commands show their output in the terminal; questions show in Miya's card.
        val first = line.split(Regex("\\s+"))[0].lowercase(Locale.US)
        if (aurora && first in commands && first !in setOf("theme", "avatar", "drawer", "listen", "lock", "lockscreen")) toggleTerminal(true)
        run(line)
        input.requestFocus()
    }

    private fun run(line: String) {
        val parts = line.split(Regex("\\s+"), 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrElse(1) { "" }.trim()
        when (cmd) {
            "help" -> help()
            "ls", "apps" -> listApps(arg)
            "open", "run" -> openByName(arg)
            "ask", "ai" -> ask(arg)
            "clear", "cls" -> { out.setText("", TextView.BufferType.EDITABLE); matrix.clear() }
            "server" -> setServer(arg)
            "sysinfo", "neofetch" -> sysinfo()
            "aegis" -> {
                // aegis [status|start|tasks|task <id>|approvals|report <id>|new <objective>|kill [id|all]|yes new|yes kill]
                val parts = arg.trim().split(Regex("\\s+"), limit = 2)
                val op = parts.getOrElse(0) { "" }.lowercase(Locale.US).ifEmpty { "status" }
                val rest = parts.getOrElse(1) { "" }
                val a = org.json.JSONObject()
                when (op) {
                    "yes", "confirm" -> a.put("op", rest.ifEmpty { "new" }).put("confirm", true)
                    "new", "investigate" -> a.put("op", "new").put("objective", rest)
                    else -> a.put("op", op).put("task", rest)
                }
                print("[aegis] ${op}…", dim)
                Thread {
                    val r = GhostTools.aegis(this, a)
                        .replace(Regex("Only if they clearly say yes, call aegis with .*$"), "Type: aegis yes ${a.optString("op")}")
                    runOnUiThread { print(r, cyan) }
                }.start()
            }
            "settings" -> startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "matrix" -> {
                val on = !prefs.getBoolean("matrix", true)
                prefs.edit().putBoolean("matrix", on).apply()
                matrix.running = on
                print("[*] matrix ${if (on) "online" else "offline"}", dim)
            }
            "reset" -> { GhostBrain.reset(); print("[*] conversation wiped (long-term memory kept — see 'memory')", dim) }
            "memory" -> memoryCommand(arg)
            "keyboard" -> when (arg.lowercase(Locale.US)) {
                "ghost", "system" -> {
                    prefs.edit().putBoolean("ghostKeyboard", arg.lowercase(Locale.US) == "ghost").apply()
                    hideKb(); input.showSoftInputOnFocus = !useGhostKb; applySoftInputMode()
                    print("keyboard: ${if (useGhostKb) "GhostShell glass keyboard" else "system keyboard"}", dim)
                }
                else -> print("keyboard: ${if (useGhostKb) "ghost" else "system"} · usage: keyboard ghost | keyboard system", dim)
            }
            "drawer" -> if (aurora) drawer.open()
            "avatar" -> {
                val v = arg.lowercase(Locale.US).trim()
                when {
                    v == "anime" || v == "cycle" || v == "live" || v in AuroraView.FORMS -> {
                        prefs.edit().putString("avatarForm", v).apply()
                        print(when (v) {
                            "anime" -> "avatar: live anime MIYA"
                            "cycle" -> "avatar: changes shape and colour every 10 seconds"
                            "live" -> "avatar: live hologram, colour changes every 10 seconds"
                            else -> "avatar: fixed to $v"
                        }, green)
                    }
                    else -> print("avatar: ${prefs.getString("avatarForm", "anime")} · usage: avatar anime | avatar live | avatar cycle | avatar ${AuroraView.FORMS.joinToString("|")}", dim)
                }
            }
            "theme" -> when (arg.lowercase(Locale.US)) {
                "aurora", "classic" -> { prefs.edit().putString("theme", arg.lowercase(Locale.US)).apply(); recreate() }
                else -> print("theme: ${if (aurora) "aurora" else "classic"} · usage: theme aurora | theme classic", dim)
            }
            "face" -> faceCommand(arg)
            "look" -> {
                val back = arg.startsWith("back")
                val q = arg.removePrefix("back").removePrefix("front").trim()
                print("[*] looking through the ${if (back) "back" else "front"} camera…", amber)
                Thread {
                    val r = try { GhostTools.look(this, !back, q) } catch (e: Exception) { "camera failed: ${e.message}" }
                    runOnUiThread { print(r, green) }
                }.start()
            }
            "notes", "todo" -> {
                val a = arg.split(Regex("\\s+"), 2)
                val op = a[0].lowercase(Locale.US)
                val r = when (op) {
                    "", "list" -> GhostTools.note(this, "list", cmd, "")
                    "add", "done", "remove", "clear" -> GhostTools.note(this, op, cmd, a.getOrElse(1) { "" })
                    else -> GhostTools.note(this, "add", cmd, arg)
                }
                print(r, green)
            }
            "local" -> ask(arg, localOnly = true)
            "brain" -> brainStatus(arg)
            "voice" -> {
                val on = when (arg) { "on" -> true; "off" -> false; else -> !prefs.getBoolean("voice", true) }
                prefs.edit().putBoolean("voice", on).apply()
                GhostService.restart(this)
                print("[*] voice ${if (on) "on — say the wake word" else "off"}", dim)
            }
            "wake" -> wakeCommand(arg)
            "lock" -> if (arg.isEmpty()) LockActivity.show(this) else if (!action(line)) print("usage: lock  (or: lock the tablet)", dim)
            "access" -> grantAccess()
            "voicelock" -> {
                if (GhostAdmin.active(this)) print("[+] voice lock ready — say 'lock the tablet'", dim)
                else {
                    print("[*] tap Activate to let GhostShell lock the screen (that's the only power it gets)", amber)
                    startActivity(Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                        .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, GhostAdmin.component(this))
                        .putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                            "Lets GHOST lock the screen when you say 'lock the tablet'. GhostShell gets no other admin powers."))
                }
            }
            "voiceid" -> voiceId(arg)
            "reminders", "remind", "alarm", "timer" -> action(line)
            "camalerts" -> {
                val on = when (arg) { "on" -> true; "off" -> false; else -> !prefs.getBoolean("camAlerts", true) }
                prefs.edit().putBoolean("camAlerts", on).apply()
                print("[*] camera alerts ${if (on) "on — GHOST speaks Wansview motion alerts" else "off"}", dim)
            }
            "cloudvoice" -> {
                val on = when (arg) { "on" -> true; "off" -> false; else -> !prefs.getBoolean("cloudVoice", true) }
                prefs.edit().putBoolean("cloudVoice", on).apply()
                print("[*] voice: ${if (on) "ElevenLabs via PC (falls back to on-device)" else "on-device only"}", dim)
            }
            "say" -> if (!GhostService.say(arg.ifBlank { "GHOST online. All systems nominal." })) print("[x] voice service not running", red)
            "listen" -> {
                if (GhostService.listenNow()) print("[vox] listening — speak now", amber)
                else print("[x] voice service not running (try: voice on)", red)
            }
            "lockscreen" -> {
                val on = when (arg) { "on" -> true; "off" -> false; else -> !prefs.getBoolean("lockscreen", true) }
                prefs.edit().putBoolean("lockscreen", on).apply()
                print("[*] hacker lock screen ${if (on) "on" else "off"}", dim)
                if (on && !Settings.canDrawOverlays(this)) {
                    print("[!] needs 'display over other apps' — opening the setting", amber)
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            "float" -> {
                val all = when (arg) { "all" -> true; "pins", "pinned" -> false; else -> !prefs.getBoolean("floatAll", false) }
                prefs.edit().putBoolean("floatAll", all).apply()
                updateFloating()
                print("[*] floating: ${if (all) "all apps" else "pinned apps (all if none pinned)"}", dim)
            }
            "pin", "unpin" -> {
                val app = matches(arg).firstOrNull()
                if (app == null) print("[x] no app matches '$arg'", red) else toggleFav(app)
            }
            "icons" -> {
                val c = !colorIcons
                prefs.edit().putBoolean("colorIcons", c).apply()
                print("[*] icons: ${if (c) "full colour" else "phosphor green"}", dim)
                refreshBar(input.text.toString())
                updateFloating()
            }
            "whoami" -> print("ghost (uid=0) — operator of ${Build.MODEL}")
            "date" -> print(Date().toString())
            else -> {
                val m = matches(line)
                val exact = m.firstOrNull { it.label.equals(line, ignoreCase = true) }
                when {
                    exact != null -> launch(exact)
                    action(line) -> {}
                    m.size == 1 -> launch(m[0])
                    else -> ask(line)
                }
            }
        }
    }

    private fun help() {
        val rows = listOf(
            "<app name>" to "launch an app (or tap a chip)",
            "ls [filter]" to "list apps — tap a name to launch",
            "ask <text>" to "talk to GHOST (unknown input goes here too)",
            "pin <app>" to "pin/unpin a floating app (or long-press it)",
            "float [all|pins]" to "float all apps, or only pinned ones",
            "local <text>" to "ask the tablet's own Qwen3-1.7B",
            "brain [local|auto]" to "status; force tablet model or PC-first",
            "voice [on|off]" to "always-on wake word listening",
            "wake [model|0.5]" to "list/select wake models, set sensitivity",
            "listen" to "speak a command now (same as tapping GHOST)",
            "say <text>" to "GHOST speaks the text (voice test)",
            "remind me ..." to "e.g. remind me in 20 minutes to check the oven / remind me later to call mom",
            "reminders" to "list reminders (also: cancel reminders)",
            "alarm / timer" to "set an alarm for 7am / set a timer for 10 minutes (Samsung Clock)",
            "access" to "grant notification, contacts and calendar access",
            "cloudvoice" to "toggle the ElevenLabs voice (via the PC)",
            "mute alerts for 2 hours" to "silence spoken camera alerts for a while (or: until 7am / turn on alerts)",
            "voicelock" to "let GHOST lock the tablet by voice ('lock the tablet')",
            "voiceid enroll|test|reset" to "voice ID for the lock screen (threshold <0-1> to tune)",
            "camalerts" to "toggle spoken Wansview camera alerts",
            "lock" to "show the hacker lock screen now",
            "lockscreen [on|off]" to "lock screen when the screen turns off",
            "server <ip:port>" to "set the AI server (now: $server)",
            "reset" to "clear the current conversation",
            "look [back] [question]" to "photo → faces + scene description",
            "face enroll <name> | list | forget <name> | who" to "on-device face recognition",
            "theme aurora|classic" to "switch the home screen look",
            "avatar anime|live|cycle|holo|..." to "live anime MIYA (default), hologram, shape changes every 10 s, or one shape",
            "aegis status|tasks|task|approvals|report|new|kill" to "control AegisGraph on the PC (new/kill: confirm with 'aegis yes new|kill')",
            "keyboard ghost|system" to "GhostShell's glass keyboard, or the system one",
            "memory [forget <x>|clear]" to "what MIYA and GHOST remember about you",
            "notes / todo [add|done|clear] <text>" to "your notes and to-do list (kept on the tablet)",
            "sysinfo" to "system readout",
            "matrix" to "toggle the rain",
            "icons" to "switch icons: green / full colour",
            "settings" to "open Android settings",
            "clear" to "clear the screen",
        )
        rows.forEach { (c, d) -> print(String.format("  %-20s %s", c, d)) }
    }

    private fun listApps(filter: String) {
        val list = if (filter.isBlank()) apps else matches(filter)
        if (list.isEmpty()) { print("[x] nothing found", red); return }
        print("[*] ${list.size} binaries:", dim)
        list.forEachIndexed { i, app ->
            out.append("  ")
            iconOf(app, (out.lineHeight * 1.1f).toInt())?.let { d ->
                val s = SpannableString("\u00A0")
                s.setSpan(ImageSpan(d, ImageSpan.ALIGN_BOTTOM), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.append(s); out.append(" ")
            }
            printLink(String.format("%-22s", app.label.take(22)), green) { launch(app) }
            if (i % 3 == 2 || i == list.lastIndex) out.append("\n")
        }
        scrollDown()
    }

    private fun openByName(name: String) {
        val app = matches(name).firstOrNull()
        if (app == null) print("[x] no app matches '$name'", red) else launch(app)
    }

    private fun setServer(arg: String) {
        if (arg.isBlank()) { print("[*] AI server: http://$server"); return }
        val clean = arg.removePrefix("http://").trimEnd('/')
        prefs.edit().putString("server", clean).apply()
        print("[+] uplink retargeted -> $clean", dim)
    }

    private fun sysinfo() {
        val mi = ActivityManager.MemoryInfo().also {
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it)
        }
        val gb = { b: Long -> String.format(Locale.US, "%.1fG", b / 1073741824.0) }
        val art = listOf("  .-------.  ", "  | >_    |  ", "  |  GHOST|  ", "  '-------'  ", "             ", "             ", "             ")
        val info = listOf(
            "host    ${Build.MANUFACTURER} ${Build.MODEL}",
            "os      Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "kernel  ${System.getProperty("os.version")}",
            "soc     ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE}",
            "memory  ${gb(mi.totalMem - mi.availMem)} / ${gb(mi.totalMem)}",
            "apps    ${apps.size}",
            "ai      http://$server",
        )
        for (i in 0 until maxOf(art.size, info.size)) {
            print(art.getOrElse(i) { "             " } + "  " + info.getOrElse(i) { "" })
        }
    }

    // ---------- AI ----------

    /** Runs a GhostActions command (reminder, alarm, message, media...). Returns false if none matched. */
    private fun action(line: String): Boolean {
        val reply = try { GhostActions.handle(this, line) } catch (e: Exception) { "that failed: ${e.message}" } ?: return false
        print("ghost> ", cyan, newline = false)
        print(reply, green)
        return true
    }

    private fun voiceId(arg: String) {
        val a = arg.split(Regex("\\s+"))
        fun ui(msg: String, c: Int = green) = runOnUiThread { print(msg, c) }
        when (a[0]) {
            "enroll" -> {
                if (!VoiceId.available(this)) { print("[x] voice ID model missing", red); return }
                print("[*] VOICE ID ENROLLMENT — pick a passphrase (4+ words) and say it the same way each time", amber)
                if (!GhostService.enroll(4, { ui(it, amber) }, { ok, msg -> ui((if (ok) "[+] " else "[x] ") + msg, if (ok) green else red) }))
                    print("[x] voice service not running", red)
            }
            "test" -> {
                if (!VoiceId.enrolled(this)) { print("[x] not enrolled — run: voiceid enroll", red); return }
                print("[*] after the beep, say your passphrase", amber)
                if (!GhostService.voiceTest { ui("[voiceid] $it") }) print("[x] voice service not running", red)
            }
            "reset" -> { VoiceId.reset(this); print("[*] voiceprint deleted", dim) }
            "threshold" -> a.getOrNull(1)?.toFloatOrNull()?.let {
                prefs.edit().putFloat("voiceThreshold", it.coerceIn(0.2f, 0.95f)).apply()
                print("[*] voice ID threshold ${"%.2f".format(it.coerceIn(0.2f, 0.95f))} (higher = stricter)", dim)
            } ?: print("threshold is ${"%.2f".format(VoiceId.threshold(this))}", dim)
            else -> print("voice ID: ${if (!VoiceId.available(this)) "model missing" else if (VoiceId.enrolled(this)) "enrolled" else "not enrolled"} · " +
                "threshold ${"%.2f".format(VoiceId.threshold(this))} · usage: voiceid enroll | test | reset | threshold <n>", dim)
        }
    }

    private fun grantAccess() {
        val need = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_CALENDAR, Manifest.permission.CAMERA,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 8)
        if (!android.provider.Settings.System.canWrite(this)) {
            print("[*] allow 'Modify system settings' so MIYA can change brightness, then press back", amber)
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:$packageName")))
        } else if (!GhostNotifications.enabled(this)) {
            print("[*] turn on 'GhostShell' in Notification access, then press back", amber)
            startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } else print("[+] notification access: on", dim)
    }

    private fun faceCommand(arg: String) {
        val a = arg.split(Regex("\\s+"), 2)
        fun ui(msg: String, c: Int = green) = runOnUiThread { print(msg, c) }
        if (!FaceId.available(this)) { print("[x] face models missing: push them to ${filesDir}/face/", red); return }
        if (a[0] in listOf("enroll", "who") && !GhostCamera.allowed(this)) {
            print("[x] camera permission needed — type 'access'", red); return
        }
        when (a[0].lowercase(Locale.US)) {
            "enroll", "add" -> {
                val name = a.getOrElse(1) { "" }.trim().take(40)
                if (name.isEmpty()) { print("usage: face enroll <name>  (only enroll people who agree)", dim); return }
                print("[*] FACE ENROLLMENT: $name — look at the front camera; 5 photos, turn your head slightly between them", amber)
                Thread {
                    val prints = mutableListOf<FloatArray>()
                    var tries = 0
                    while (prints.size < 5 && tries < 9) {
                        tries++
                        try {
                            val b = GhostCamera.capture(this, true, 960)
                            val f = FaceId.biggest(this, b)
                            if (f == null || f.w < b.width * 0.12f) ui("  [-] no clear face, try again", amber)
                            else { prints += FaceId.embed(this, b, f); ui("  [+] photo ${prints.size}/5", dim) }
                            b.recycle()
                        } catch (e: Exception) { ui("  [x] ${e.message}", red); break }
                    }
                    if (prints.size >= 3) { FaceId.enroll(this, name, prints); ui("[+] enrolled $name (${prints.size} photos). Try: face who") }
                    else ui("[x] enrollment failed — not enough clear photos", red)
                }.start()
            }
            "who", "identify" -> {
                print("[*] looking…", amber)
                Thread {
                    try {
                        val b = GhostCamera.capture(this, true, 960)
                        val m = FaceId.identify(this, b)
                        ui(FaceId.describe(m, b.width) + m.joinToString("") { "  [${it.name ?: "?"} ${"%.2f".format(it.similarity)}]" })
                        b.recycle()
                    } catch (e: Exception) { ui("[x] ${e.message}", red) }
                }.start()
            }
            "forget", "remove", "delete" -> print(if (FaceId.forget(this, a.getOrElse(1) { "" }.trim())) "[*] forgotten" else "[x] no such person", dim)
            "threshold" -> a.getOrNull(1)?.toFloatOrNull()?.let {
                prefs.edit().putFloat("faceThreshold", it.coerceIn(0.25f, 0.8f)).apply(); print("[*] face threshold ${it.coerceIn(0.25f, 0.8f)}", dim)
            } ?: print("face threshold ${FaceId.threshold(this)} (higher = stricter)", dim)
            else -> {
                val p = FaceId.people(this).keys
                print(if (p.isEmpty()) "no faces enrolled" else "enrolled: " + p.joinToString(", "), green)
                print("    usage: face enroll <name> | face who | face forget <name> | face threshold <n>", dim)
            }
        }
    }

    private fun memoryCommand(arg: String) {
        val a = arg.split(Regex("\\s+"), 2)
        when (a[0].lowercase(Locale.US)) {
            "forget" -> print(GhostTools.memory(this, "forget", a.getOrElse(1) { "" }), green)
            "clear" -> {
                prefs.edit().remove("memory").apply()
                print("[*] long-term memory cleared", dim)
            }
            "add", "remember" -> print(GhostTools.memory(this, "remember", a.getOrElse(1) { "" }), green)
            else -> {
                val m = GhostTools.memories(this)
                if (m.isEmpty()) print("memory is empty — tell MIYA \"remember that …\"", dim)
                else m.forEachIndexed { i, f -> print("${i + 1}. $f", green) }
                print("    usage: memory | memory add <fact> | memory forget <words> | memory clear", dim)
            }
        }
    }

    private fun ask(q: String, localOnly: Boolean = false) {
        if (q.isBlank()) { print("usage: ask <question>", dim); return }
        if (!GhostBrain.ask(this, q, voice = false, localOnly = localOnly)) {
            print("[!] GHOST is still answering", amber)
        }
    }

    private var answerStart = -1

    /** Prints everything GHOST does, typed or by voice. */
    private val brainListener = object : GhostBrain.Listener {
        override fun onMedia(kind: String, query: String, items: List<MediaPanel.Item>) {
            if (aurora) { hideKb(); media.show(kind, query, items); return }
            items.forEach { item ->
                printLink("  ▸ ${item.title.take(70)}\n", cyan) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if (item.kind == "video") item.url else item.page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                }
            }
        }
        override fun onStart(source: String, prompt: String, voice: Boolean) {
            if (voice && source == "voice") {
                print("[vox] $prompt", amber); return
            }
            if (voice) print("[vox] you said: $prompt", amber)
            if (aurora) { replyText.setLength(0); reply.text = "${GhostBrain.speaker.lowercase(Locale.US).replaceFirstChar { it.uppercase() }} is thinking…" }
            if (answerStart >= 0) print("")
            print(GhostBrain.speaker.lowercase(Locale.US) + "> ", cyan, newline = false)
            print("[$source] ", dim, newline = false)
            answerStart = out.length()
        }
        override fun onPiece(text: String, voice: Boolean) {
            print(text, green, newline = false)
            if (aurora) { replyText.append(text); reply.text = replyText }
        }
        override fun onTool(call: String, result: String, voice: Boolean) {
            print("")
            print("  ⟨tool⟩ $call → ${result.replace('\n', ' ').take(140)}", dim)
        }
        override fun onDone(text: String, source: String, tps: Double, voice: Boolean) {
            if (source == "voice") { print("[vox] $text", amber); if (aurora) reply.text = text; return }
            if (aurora) reply.text = text
            print("")
            if (tps > 0) print(String.format(Locale.US, "  [%s · %.1f tok/s]", source, tps), dim)
            answerStart = -1
        }
        override fun onError(message: String, voice: Boolean) {
            print("")
            print("[x] $message", red)
            if (message.contains("not installed")) print("    push the model to: ${LocalLlm.modelFile(this@MainActivity)}", dim)
            answerStart = -1
        }
    }

    private fun brainStatus(arg: String) {
        when (arg) {
            "local", "tablet" -> prefs.edit().putBoolean("forceLocal", true).apply()
            "auto", "pc" -> prefs.edit().putBoolean("forceLocal", false).apply()
            "unload" -> { Thread { LocalLlm.unload() }.start() }
        }
        val forced = prefs.getBoolean("forceLocal", false)
        print("[*] mode:   ${if (forced) "tablet only" else "PC 35B first, tablet fallback"}")
        print("[*] pc:     http://$server (${GhostBrain.REMOTE_LABEL})")
        print("[*] tablet: ${LocalLlm.LABEL} — " +
            if (LocalLlm.loaded) "loaded in memory" else if (LocalLlm.available(this)) "installed, loads on demand" else "not installed")
        print("    usage: brain local | brain auto | brain unload", dim)
    }

    private fun wakeCommand(arg: String) {
        val dir = GhostService.wakeDir(this)
        val models = dir.listFiles { f -> f.name.endsWith(".onnx") && f.name !in setOf("melspectrogram.onnx", "embedding_model.onnx") }
            ?.map { it.name }?.sorted().orEmpty()
        val current = prefs.getString("wakeModel", "hey_jarvis_v0.1.onnx")
        when {
            arg.isBlank() -> {
                print("[*] wake models in ${dir.path}:")
                models.forEach { print("  ${if (it == current) "*" else " "} $it") }
                print("[*] sensitivity threshold: ${prefs.getFloat("wakeThreshold", 0.5f)} (lower = more sensitive)")
                print("    usage: wake <model name> | wake 0.4", dim)
            }
            arg.toFloatOrNull() != null -> {
                val t = arg.toFloat().coerceIn(0.05f, 0.95f)
                prefs.edit().putFloat("wakeThreshold", t).apply()
                GhostService.restart(this); print("[+] wake threshold -> $t", dim)
            }
            else -> {
                val m = models.firstOrNull { it.startsWith(arg) || it.contains(arg.replace(' ', '_')) }
                if (m == null) print("[x] no wake model matches '$arg'", red)
                else { prefs.edit().putString("wakeModel", m).apply(); GhostService.restart(this); print("[+] wake word -> $m", dim) }
            }
        }
    }
}

/** One neon glyph from [Glyphs], drawn centred (used for the dock's All-apps button). */
private class GlyphView(context: android.content.Context, name: String, private val col: Int) : View(context) {
    private val paths = Glyphs.get(name).orEmpty()
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; color = col; strokeWidth = 1.8f
        strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND
    }
    override fun onDraw(c: Canvas) {
        val s = minOf(width, height) * 0.55f / 32f
        c.save(); c.translate(width / 2f - 16 * s, height / 2f - 16 * s); c.scale(s, s)
        for (path in paths) c.drawPath(path, p)
        c.restore()
    }
}
