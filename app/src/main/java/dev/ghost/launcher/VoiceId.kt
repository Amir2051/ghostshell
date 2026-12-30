package dev.ghost.launcher

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Speaker verification ("is this the owner's voice?") with the CAM++ model from 3D-Speaker,
 * run fully on the tablet. Your voiceprint is a 512-number average stored in the app's private
 * storage; audio is never saved or sent anywhere.
 *
 * This is an extra layer only: it clears GhostShell's lock screen, and Samsung's PIN or
 * fingerprint still has to open the tablet.
 */
object VoiceId {
    private const val SR = 16000
    private const val FRAME = 400
    private const val SHIFT = 160
    private const val NFFT = 512
    private const val MELS = 80
    const val CLIP_MS = 3500

    fun modelFile(ctx: Context) = File(ctx.filesDir, "voiceid/campplus.onnx")
    private fun printFile(ctx: Context) = File(ctx.filesDir, "voiceid/voiceprint.bin")
    fun available(ctx: Context) = modelFile(ctx).isFile
    fun enrolled(ctx: Context) = printFile(ctx).isFile

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null

    @Synchronized private fun session(ctx: Context): OrtSession {
        session?.let { return it }
        val e = OrtEnvironment.getEnvironment().also { env = it }
        return e.createSession(modelFile(ctx).absolutePath, OrtSession.SessionOptions().apply { setIntraOpNumThreads(4) })
            .also { session = it }
    }

    // ------------------------------------------------------------------ audio

    /** Records [ms] of audio from the mic (caller must have stopped the wake word first). */
    @SuppressLint("MissingPermission")
    fun record(ms: Int = CLIP_MS): ShortArray {
        val total = SR * ms / 1000
        val minBuf = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SR,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, SR))
        val out = ShortArray(total)
        try {
            rec.startRecording()
            var got = 0
            while (got < total) { val n = rec.read(out, got, total - got); if (n <= 0) break; got += n }
        } finally { rec.stop(); rec.release() }
        return out
    }

    /** Keeps only the voiced part of a clip (simple energy gate) so silence doesn't dilute it. */
    fun trimSilence(x: ShortArray): FloatArray {
        val win = 320
        val energies = (0 until x.size / win).map { w ->
            var s = 0.0; for (i in w * win until (w + 1) * win) s += x[i].toDouble() * x[i]; sqrt(s / win)
        }
        val peak = energies.maxOrNull() ?: 0.0
        val keep = energies.withIndex().filter { it.value > peak * 0.12 && it.value > 150 }.map { it.index }
        if (keep.isEmpty()) return FloatArray(0)
        val a = max(0, keep.first() - 5) * win
        val b = minOf(x.size, (keep.last() + 6) * win)
        return FloatArray(b - a) { x[a + it] / 32768f }
    }

    /** Seconds of speech in a trimmed clip. */
    fun seconds(x: FloatArray) = x.size / SR.toFloat()

    // ------------------------------------------------------------------ features (Kaldi fbank)

    private val window = FloatArray(FRAME) { (0.5 - 0.5 * cos(2 * PI * it / (FRAME - 1))).pow(0.85).toFloat() }
    private val melBank: Array<FloatArray> by lazy {
        fun mel(f: Double) = 1127.0 * ln(1 + f / 700.0)
        val lo = mel(20.0); val hi = mel(SR / 2.0)
        val step = (hi - lo) / (MELS + 1)
        Array(MELS) { m ->
            val l = lo + m * step; val c = l + step; val r = c + step
            FloatArray(NFFT / 2 + 1) { k ->
                val f = mel(k * SR.toDouble() / NFFT)
                when { f <= l || f >= r -> 0f; f <= c -> ((f - l) / (c - l)).toFloat(); else -> ((r - f) / (r - c)).toFloat() }
            }
        }
    }

    private fun fbank(x: FloatArray): Array<FloatArray> {
        val frames = if (x.size < FRAME) 0 else 1 + (x.size - FRAME) / SHIFT
        val re = DoubleArray(NFFT); val im = DoubleArray(NFFT)
        val feats = Array(frames) { FloatArray(MELS) }
        for (f in 0 until frames) {
            val off = f * SHIFT
            var mean = 0.0
            for (i in 0 until FRAME) mean += x[off + i]
            mean /= FRAME
            val fr = DoubleArray(FRAME) { (x[off + it] - mean) * 32768.0 }
            for (i in FRAME - 1 downTo 1) fr[i] -= 0.97 * fr[i - 1]
            fr[0] -= 0.97 * fr[0]
            re.fill(0.0); im.fill(0.0)
            for (i in 0 until FRAME) re[i] = fr[i] * window[i]
            fft(re, im)
            val power = DoubleArray(NFFT / 2 + 1) { re[it] * re[it] + im[it] * im[it] }
            for (m in 0 until MELS) {
                var e = 0.0; val w = melBank[m]
                for (k in power.indices) if (w[k] != 0f) e += w[k] * power[k]
                feats[f][m] = ln(max(e, 1.19e-7)).toFloat()
            }
        }
        // Per-utterance mean normalisation.
        if (frames > 0) for (m in 0 until MELS) {
            var s = 0f; for (f in 0 until frames) s += feats[f][m]
            val mu = s / frames
            for (f in 0 until frames) feats[f][m] -= mu
        }
        return feats
    }

    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k + len / 2] = re[i + k] - ar; im[i + k + len / 2] = im[i + k] - ai
                    re[i + k] += ar; im[i + k] += ai
                    val nr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    // ------------------------------------------------------------------ embeddings

    fun embed(ctx: Context, speech: FloatArray): FloatArray {
        val feats = fbank(speech)
        require(feats.size >= 50) { "too little speech" }
        val s = session(ctx)
        val flat = FloatBuffer.allocate(feats.size * MELS)
        feats.forEach { flat.put(it) }; flat.rewind()
        OnnxTensor.createTensor(env, flat, longArrayOf(1, feats.size.toLong(), MELS.toLong())).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val v = (r[0].value as Array<FloatArray>)[0]
                return normalize(v)
            }
        }
    }

    private fun normalize(v: FloatArray): FloatArray {
        var n = 0.0; for (x in v) n += x * x
        val inv = (1 / sqrt(n.coerceAtLeast(1e-12))).toFloat()
        return FloatArray(v.size) { v[it] * inv }
    }

    fun saveVoiceprint(ctx: Context, samples: List<FloatArray>) {
        val mean = FloatArray(samples[0].size)
        samples.forEach { s -> for (i in mean.indices) mean[i] += s[i] }
        val v = normalize(mean)
        printFile(ctx).parentFile?.mkdirs()
        DataOutputStream(printFile(ctx).outputStream()).use { o -> o.writeInt(v.size); v.forEach { o.writeFloat(it) } }
    }

    fun reset(ctx: Context) = printFile(ctx).delete()

    private fun voiceprint(ctx: Context): FloatArray? = try {
        DataInputStream(printFile(ctx).inputStream()).use { i -> FloatArray(i.readInt()) { i.readFloat() } }
    } catch (e: Exception) { null }

    /** Cosine similarity between this embedding and the stored voiceprint (−1..1). */
    fun score(ctx: Context, emb: FloatArray): Float {
        val p = voiceprint(ctx) ?: return -1f
        var s = 0f; for (i in p.indices) s += p[i] * emb[i]
        return s
    }

    fun threshold(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).getFloat("voiceThreshold", 0.55f)
}
