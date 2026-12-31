package dev.ghost.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer

/**
 * Hand gestures at the front camera, only while GhostShell's home screen is showing:
 * an open palm opens the app menu, a closed fist closes it (or the HUD panel).
 * Runs Google's MediaPipe gesture recognizer on the tablet; no frames leave it or are saved.
 * Off by default: "turn on hand gestures".
 */
object HandGesture {
    private const val TAG = "HandGesture"
    private const val W = 320
    private const val H = 240

    fun enabled(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).getBoolean("handGesture", false)
    fun setEnabled(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().putBoolean("handGesture", on).apply()

    /** Set by the home screen while it's on screen. */
    @Volatile var homeVisible = false

    /** Switch on/off from a voice command; starts right away if the home screen is showing. */
    fun switch(ctx: Context, on: Boolean) {
        setEnabled(ctx, on)
        main.post { if (on && homeVisible) start(ctx) else if (!on) stop() }
    }

    var onPalm: (() -> Unit)? = null
    var onFist: (() -> Unit)? = null

    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var recognizer: GestureRecognizer? = null
    @Volatile private var running = false
    @Volatile private var pausedUntil = 0L
    private var lastFrame = 0L
    private var lastLog = 0L
    private var streak = ""
    private var streakCount = 0
    private var cooldownUntil = 0L
    private val main = Handler(Looper.getMainLooper())

    /** Another feature needs the camera (photo questions, face ID): let go of it for a while. */
    fun pause(ms: Long) {
        pausedUntil = SystemClock.elapsedRealtime() + ms
        if (running) { val ctx = lastCtx; stop(); ctx?.let { c -> main.postDelayed({ if (wantRunning) start(c) }, ms) } }
    }

    private var lastCtx: Context? = null
    @Volatile private var wantRunning = false

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        lastCtx = ctx.applicationContext
        wantRunning = true
        if (running || !enabled(ctx) || !GhostCamera.allowed(ctx)) return
        if (SystemClock.elapsedRealtime() < pausedUntil) return
        running = true
        val app = ctx.applicationContext
        thread = HandlerThread("hand-gesture").apply { start() }
        bg = Handler(thread!!.looper)
        bg?.post {
            try {
                if (recognizer == null) {
                    recognizer = GestureRecognizer.createFromOptions(app, GestureRecognizer.GestureRecognizerOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetPath("gesture/gesture_recognizer.task").build())
                        .setRunningMode(RunningMode.IMAGE)
                        .setNumHands(1)
                        .setMinHandDetectionConfidence(0.6f)
                        .build())
                }
                openCamera(app)
            } catch (e: Exception) {
                Log.w(TAG, "start failed", e); stop()
            }
        }
    }

    fun stop() {
        wantRunning = false
        running = false
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; device = null; reader = null
        thread?.quitSafely(); thread = null; bg = null
        streak = ""; streakCount = 0
    }

    @SuppressLint("MissingPermission")
    private fun openCamera(ctx: Context) {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: run { Log.w(TAG, "no front camera"); stop(); return }
        val rotation = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
        val r = ImageReader.newInstance(W, H, ImageFormat.YUV_420_888, 2)
        reader = r
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrame >= 200 && running) {  // ~5 checks a second
                    lastFrame = now
                    classify(yuvToBitmap(img), rotation)
                }
            } catch (e: Exception) { Log.w(TAG, "frame", e) } finally { img.close() }
        }, bg)
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (!running) { d.close(); return }
                device = d
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(r.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (!running) { s.close(); return }
                        session = s
                        val chars = cm.getCameraCharacteristics(id)
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(r.surface)
                            // Gestures don't need smooth video: allow slow frame rates so the camera can
                            // expose longer in a dim room, and lean the exposure bright.
                            chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                                ?.minByOrNull { it.lower }?.let { set(android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                            chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let {
                                set(android.hardware.camera2.CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it.upper)
                            }
                        }
                        s.setRepeatingRequest(req.build(), null, bg)
                        Log.i(TAG, "watching for hand gestures")
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { Log.w(TAG, "camera setup failed"); stop() }
                }, bg)
            }
            override fun onDisconnected(d: CameraDevice) { d.close(); if (device === d) stop() }
            override fun onError(d: CameraDevice, e: Int) { Log.w(TAG, "camera error $e"); d.close(); if (device === d) stop() }
        }, bg)
    }

    private fun classify(frame: Bitmap, rotation: Int) {
        val upright = if (rotation % 360 != 0) {
            val m = android.graphics.Matrix().apply { postRotate(rotation.toFloat()); postScale(-1f, 1f) }
            Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, m, true)
        } else frame
        val res = recognizer?.recognize(BitmapImageBuilder(upright).build()) ?: return
        val top = res.gestures().firstOrNull()?.firstOrNull()
        val name = if (top != null && top.score() >= 0.55f) top.categoryName() else ""
        val t = SystemClock.elapsedRealtime()
        if (t - lastLog > 2000) {
            lastLog = t
            Log.i(TAG, "seen: hands=${res.landmarks().size} gesture=${top?.categoryName() ?: "-"} ${"%.2f".format(top?.score() ?: 0f)} frame=${upright.width}x${upright.height} rot=$rotation ${stats(upright)}")
        }
        if (name == streak) streakCount++ else { streak = name; streakCount = 1 }
        val now = SystemClock.elapsedRealtime()
        if (streakCount == 2 && now >= cooldownUntil) {  // held for ~0.4 s
            when (name) {
                "Open_Palm" -> { cooldownUntil = now + 2500; Log.i(TAG, "open palm"); main.post { onPalm?.invoke() } }
                "Closed_Fist" -> { cooldownUntil = now + 2500; Log.i(TAG, "closed fist"); main.post { onFist?.invoke() } }
            }
        }
    }

    /** Average brightness and contrast of a frame, for the log (no image is kept). */
    private fun stats(b: Bitmap): String {
        var sum = 0L; var sq = 0L; var n = 0
        var y = 0
        while (y < b.height) { var x = 0
            while (x < b.width) { val p = b.getPixel(x, y); val l = ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10
                sum += l; sq += l * l; n++; x += 8 }
            y += 8 }
        val mean = sum.toDouble() / n
        return "light=%.0f contrast=%.0f".format(mean, Math.sqrt(sq.toDouble() / n - mean * mean))
    }

    /** YUV_420_888 frame to a small ARGB bitmap. */
    private fun yuvToBitmap(img: android.media.Image): Bitmap {
        val w = img.width; val h = img.height
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yB = yP.buffer; val uB = uP.buffer; val vB = vP.buffer
        val px = IntArray(w * h)
        for (j in 0 until h) {
            for (i in 0 until w) {
                val y = (yB.get(j * yP.rowStride + i * yP.pixelStride).toInt() and 0xFF)
                val ci = (j / 2) * uP.rowStride + (i / 2) * uP.pixelStride
                val u = (uB.get(ci).toInt() and 0xFF) - 128
                val v = (vB.get((j / 2) * vP.rowStride + (i / 2) * vP.pixelStride).toInt() and 0xFF) - 128
                val r = (y + 1.402f * v).toInt().coerceIn(0, 255)
                val g = (y - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
                val b = (y + 1.772f * u).toInt().coerceIn(0, 255)
                px[j * w + i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        // Dim room: stretch the frame so a hand stands out (up to 5x brighter).
        var sum = 0L
        for (k in px.indices step 7) { val p = px[k]; sum += ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10 }
        val mean = sum.toFloat() / ((px.size + 6) / 7)
        if (mean < 95f) {
            val gain = (110f / maxOf(mean, 8f)).coerceAtMost(5f)
            for (k in px.indices) {
                val p = px[k]
                val r = ((p shr 16 and 255) * gain).toInt().coerceAtMost(255)
                val g = ((p shr 8 and 255) * gain).toInt().coerceAtMost(255)
                val b = ((p and 255) * gain).toInt().coerceAtMost(255)
                px[k] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
