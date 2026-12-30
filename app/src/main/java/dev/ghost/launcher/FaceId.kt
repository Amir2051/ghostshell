package dev.ghost.launcher

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * On-device face recognition for people the user enrolls. Faces are found with YuNet (OpenCV Zoo,
 * MIT) and turned into 128-number face prints with SFace (OpenCV Zoo, Apache 2.0). Only the face
 * prints are stored, in the app's private storage; photos are never saved and nothing leaves the
 * tablet. Unknown faces are reported as "unknown person", never looked up anywhere.
 */
object FaceId {

    class Face(val x: Float, val y: Float, val w: Float, val h: Float, val score: Float, val kps: FloatArray)
    class Match(val face: Face, val name: String?, val similarity: Float)

    private const val DET = "face/face_detection_yunet_2023mar.onnx"
    private const val REC = "face/face_recognition_sface_2021dec.onnx"
    private const val SIZE = 640
    /** OpenCV's recommended cosine threshold for SFace is 0.363; a bit stricter here. */
    private const val DEFAULT_THRESHOLD = 0.40f

    // ArcFace's standard 5-point layout for a 112x112 face: eyes, nose tip, mouth corners.
    private val TEMPLATE = floatArrayOf(38.2946f, 51.6963f, 73.5318f, 51.5014f, 56.0252f, 71.7366f, 41.5493f, 92.3655f, 70.7299f, 92.2041f)

    private var env: OrtEnvironment? = null
    private var det: OrtSession? = null
    private var rec: OrtSession? = null
    private val lock = Any()

    fun available(ctx: Context) = File(ctx.filesDir, DET).exists() && File(ctx.filesDir, REC).exists()
    private fun db(ctx: Context) = File(ctx.filesDir, "face/people.json")
    fun threshold(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).getFloat("faceThreshold", DEFAULT_THRESHOLD)

    private fun sessions(ctx: Context) {
        if (det != null) return
        val e = OrtEnvironment.getEnvironment().also { env = it }
        val o = OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) }
        det = e.createSession(File(ctx.filesDir, DET).absolutePath, o)
        rec = e.createSession(File(ctx.filesDir, REC).absolutePath, o)
    }

    // ------------------------------------------------------------------ detection (YuNet)

    /** Finds faces in [b]. Coordinates are in [b]'s pixels. */
    fun detect(ctx: Context, b: Bitmap, minScore: Float = 0.75f): List<Face> = synchronized(lock) {
        sessions(ctx)
        // Letterbox into 640x640, keeping the aspect ratio.
        val s = SIZE.toFloat() / max(b.width, b.height)
        val boxed = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        Canvas(boxed).apply {
            drawColor(Color.BLACK)
            drawBitmap(b, Matrix().apply { postScale(s, s) }, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val px = IntArray(SIZE * SIZE).also { boxed.getPixels(it, 0, SIZE, 0, 0, SIZE, SIZE) }
        boxed.recycle()
        val plane = SIZE * SIZE
        val input = FloatArray(3 * plane)
        for (i in 0 until plane) { // BGR, 0..255, as YuNet expects
            val p = px[i]
            input[i] = (p and 0xFF).toFloat()
            input[plane + i] = ((p shr 8) and 0xFF).toFloat()
            input[2 * plane + i] = ((p shr 16) and 0xFF).toFloat()
        }
        val faces = mutableListOf<Face>()
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { t ->
            det!!.run(mapOf(det!!.inputNames.first() to t)).use { r ->
                fun out(name: String) = ((r.get(name).get() as OnnxTensor).floatBuffer).let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } }
                for (stride in intArrayOf(8, 16, 32)) {
                    val cls = out("cls_$stride"); val obj = out("obj_$stride")
                    val box = out("bbox_$stride"); val kps = out("kps_$stride")
                    val cols = SIZE / stride
                    for (i in cls.indices) {
                        val score = sqrt(cls[i].coerceIn(0f, 1f) * obj[i].coerceIn(0f, 1f))
                        if (score < minScore) continue
                        val c = i % cols; val rr = i / cols
                        val cx = (c + box[i * 4]) * stride; val cy = (rr + box[i * 4 + 1]) * stride
                        val w = exp(box[i * 4 + 2]) * stride; val h = exp(box[i * 4 + 3]) * stride
                        val k = FloatArray(10) { j -> ((if (j % 2 == 0) c else rr) + kps[i * 10 + j]) * stride / s }
                        faces += Face((cx - w / 2) / s, (cy - h / 2) / s, w / s, h / s, score, k)
                    }
                }
            }
        }
        nms(faces, 0.3f)
    }

    private fun nms(faces: List<Face>, iouMax: Float): List<Face> {
        val keep = mutableListOf<Face>()
        for (f in faces.sortedByDescending { it.score }) {
            if (keep.none { iou(it, f) > iouMax }) keep += f
        }
        return keep
    }

    private fun iou(a: Face, b: Face): Float {
        val ix = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x))
        val iy = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y))
        val inter = ix * iy
        return inter / (a.w * a.h + b.w * b.h - inter)
    }

    // ------------------------------------------------------------------ face prints (SFace)

    /** Aligns the face to 112x112 with a similarity transform from its 5 landmarks. */
    private fun align(b: Bitmap, f: Face): Bitmap {
        // Least-squares similarity transform (Umeyama, no reflection) from landmarks to template.
        var sx = 0f; var sy = 0f; var tx = 0f; var ty = 0f
        for (i in 0 until 5) { sx += f.kps[2 * i]; sy += f.kps[2 * i + 1]; tx += TEMPLATE[2 * i]; ty += TEMPLATE[2 * i + 1] }
        sx /= 5; sy /= 5; tx /= 5; ty /= 5
        var a = 0f; var bb = 0f; var norm = 0f
        for (i in 0 until 5) {
            val px = f.kps[2 * i] - sx; val py = f.kps[2 * i + 1] - sy
            val qx = TEMPLATE[2 * i] - tx; val qy = TEMPLATE[2 * i + 1] - ty
            a += px * qx + py * qy; bb += px * qy - py * qx; norm += px * px + py * py
        }
        a /= norm; bb /= norm
        val m = Matrix().apply {
            setValues(floatArrayOf(a, -bb, tx - (a * sx - bb * sy), bb, a, ty - (bb * sx + a * sy), 0f, 0f, 1f))
        }
        val out = Bitmap.createBitmap(112, 112, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(b, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** 128-number face print, length 1. */
    fun embed(ctx: Context, b: Bitmap, f: Face): FloatArray = synchronized(lock) {
        sessions(ctx)
        val face = align(b, f)
        val px = IntArray(112 * 112).also { face.getPixels(it, 0, 112, 0, 0, 112, 112) }
        face.recycle()
        val plane = 112 * 112
        val input = FloatArray(3 * plane)
        for (i in 0 until plane) { // RGB, 0..255 (OpenCV FaceRecognizerSF swaps BGR to RGB)
            val p = px[i]
            input[i] = ((p shr 16) and 0xFF).toFloat()
            input[plane + i] = ((p shr 8) and 0xFF).toFloat()
            input[2 * plane + i] = (p and 0xFF).toFloat()
        }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, 112, 112)).use { t ->
            rec!!.run(mapOf("data" to t)).use { r ->
                val v = ((r.get(0) as OnnxTensor).floatBuffer).let { fb -> FloatArray(fb.remaining()).also { fb.get(it) } }
                normalize(v)
            }
        }
    }

    private fun normalize(v: FloatArray): FloatArray {
        val n = sqrt(v.fold(0f) { s, x -> s + x * x }).coerceAtLeast(1e-6f)
        return FloatArray(v.size) { v[it] / n }
    }

    private fun cos(a: FloatArray, b: FloatArray) = a.indices.fold(0f) { s, i -> s + a[i] * b[i] }

    // ------------------------------------------------------------------ enrolled people

    fun people(ctx: Context): Map<String, FloatArray> {
        val f = db(ctx)
        if (!f.exists()) return emptyMap()
        val o = JSONObject(f.readText())
        return o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } } }
    }

    private fun savePeople(ctx: Context, p: Map<String, FloatArray>) {
        val o = JSONObject()
        p.forEach { (k, v) -> o.put(k, org.json.JSONArray(v.map { it.toDouble() })) }
        db(ctx).parentFile?.mkdirs()
        db(ctx).writeText(o.toString())
    }

    /** Adds face prints for [name] (averaged with any they already have). */
    fun enroll(ctx: Context, name: String, prints: List<FloatArray>) {
        val p = people(ctx).toMutableMap()
        val all = prints + listOfNotNull(p[name])
        val mean = FloatArray(128)
        all.forEach { v -> for (i in 0 until 128) mean[i] += v[i] }
        p[name] = normalize(mean)
        savePeople(ctx, p)
    }

    fun forget(ctx: Context, name: String): Boolean {
        val p = people(ctx).toMutableMap()
        val key = p.keys.firstOrNull { it.equals(name, true) } ?: return false
        p.remove(key); savePeople(ctx, p); return true
    }

    /** Biggest face in the photo, for enrollment. */
    fun biggest(ctx: Context, b: Bitmap): Face? = detect(ctx, b).maxByOrNull { it.w * it.h }

    /** Finds faces and names the enrolled ones. */
    fun identify(ctx: Context, b: Bitmap): List<Match> {
        val known = people(ctx)
        val th = threshold(ctx)
        return detect(ctx, b).sortedBy { it.x }.map { f ->
            val v = embed(ctx, b, f)
            val best = known.maxByOrNull { cos(it.value, v) }
            val sim = best?.let { cos(it.value, v) } ?: 0f
            Match(f, if (best != null && sim >= th) best.key else null, sim)
        }
    }

    /** "Sam (left), an unknown person (right)" or "no faces". */
    fun describe(matches: List<Match>, width: Int): String {
        if (matches.isEmpty()) return "No faces visible."
        return matches.joinToString(", ") { m ->
            val cx = m.face.x + m.face.w / 2
            val where = when { matches.size == 1 -> ""; cx < width / 3f -> " (left)"; cx > 2 * width / 3f -> " (right)"; else -> " (middle)" }
            (m.name ?: "an unknown person") + where
        }.replaceFirstChar { it.uppercase() } + "."
    }
}
