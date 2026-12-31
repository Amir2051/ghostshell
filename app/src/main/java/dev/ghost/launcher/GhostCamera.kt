package dev.ghost.launcher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Takes one photo with the tablet camera, without a preview on screen (Android still shows its
 * green camera dot). Photos are kept in memory only, never saved to storage.
 */
object GhostCamera {

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Blocking (about 1.5 s): call from a background thread. [front] picks the selfie camera. */
    fun capture(ctx: Context, front: Boolean, maxSide: Int = 1280): Bitmap {
        HandGesture.pause(20_000L)  // free the front camera for this photo
        if (!allowed(ctx)) throw IllegalStateException("camera permission not granted")
        val cm = ctx.getSystemService(CameraManager::class.java)
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: cm.cameraIdList.first()
        val ch = cm.getCameraCharacteristics(id)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // Smallest JPEG size that is at least maxSide wide (keeps capture and upload quick).
        val sizes = map.getOutputSizes(ImageFormat.JPEG).sortedBy { it.width * it.height }
        val size = sizes.firstOrNull { maxOf(it.width, it.height) >= maxSide } ?: sizes.last()
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val isFront = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT

        val thread = HandlerThread("ghost-cam").apply { start() }
        val h = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        val dummy = SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
        val preview = Surface(dummy)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var jpeg: ByteArray? = null
        var error: String? = null
        val opened = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val shot = CountDownLatch(1)
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; opened.countDown() }
                override fun onDisconnected(d: CameraDevice) { error = "camera disconnected"; d.close(); opened.countDown() }
                override fun onError(d: CameraDevice, e: Int) { error = "camera error $e (in use by another app?)"; d.close(); opened.countDown() }
            }, h)
            if (!opened.await(5, TimeUnit.SECONDS) || device == null) throw IllegalStateException(error ?: "camera did not open")
            val d = device!!
            @Suppress("DEPRECATION")
            d.createCaptureSession(listOf(preview, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; ready.countDown() }
                override fun onConfigureFailed(s: CameraCaptureSession) { error = "camera setup failed"; ready.countDown() }
            }, h)
            if (!ready.await(5, TimeUnit.SECONDS) || session == null) throw IllegalStateException(error ?: "camera setup timed out")
            val s = session!!
            // Let auto-exposure and focus settle on the hidden preview first.
            s.setRepeatingRequest(d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build(), null, h)
            Thread.sleep(1200)
            reader.setOnImageAvailableListener({ r ->
                r.acquireLatestImage()?.use { img ->
                    val buf = img.planes[0].buffer
                    jpeg = ByteArray(buf.remaining()).also { buf.get(it) }
                }
                shot.countDown()
            }, h)
            s.capture(d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.JPEG_QUALITY, 88.toByte())
            }.build(), null, h)
            if (!shot.await(5, TimeUnit.SECONDS) || jpeg == null) throw IllegalStateException("no photo arrived")
        } finally {
            try { session?.close() } catch (_: Exception) {}
            try { device?.close() } catch (_: Exception) {}
            reader.close(); preview.release(); dummy.release()
            thread.quitSafely()
        }
        val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg!!.size)
        // Turn the sensor image upright for the tablet's current orientation (landscape or portrait).
        val rotation = ctx.display?.rotation ?: Surface.ROTATION_0
        val deg = when (rotation) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
        val turn = if (isFront) (sensor + deg) % 360 else (sensor - deg + 360) % 360
        val m = Matrix().apply { if (turn != 0) postRotate(turn.toFloat()) }
        val scale = maxSide.toFloat() / maxOf(raw.width, raw.height)
        if (scale < 1f) m.postScale(scale, scale)
        return if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    fun jpeg(b: Bitmap, quality: Int = 85): ByteArray =
        java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()

    @Suppress("unused") private val unusedSize = Size(0, 0)
}
