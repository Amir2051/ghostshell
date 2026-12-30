package dev.ghost.launcher

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.nio.FloatBuffer

/**
 * openWakeWord, ported to Android with ONNX Runtime. Same streaming pipeline as the Python
 * library: 80 ms audio chunks -> mel spectrogram -> 96-dim speech embeddings -> wake model.
 */
class WakeWord(
    dir: File,
    wakeModel: File,
    private val threshold: Float = 0.5f,
    private val onWake: (Float) -> Unit,
) {
    private val env = OrtEnvironment.getEnvironment()
    private val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1) }
    private val melSession = env.createSession(File(dir, "melspectrogram.onnx").path, opts)
    private val embSession = env.createSession(File(dir, "embedding_model.onnx").path, opts)
    private val wakeSession = env.createSession(wakeModel.path, opts)
    private val wakeFrames: Int = (wakeSession.inputInfo.values.first().info as ai.onnxruntime.TensorInfo).shape[1].toInt().let { if (it <= 0) 16 else it }

    @Volatile private var running = false
    private var worker: Thread? = null

    // Streaming buffers.
    private val raw = ShortArray(CHUNK + CONTEXT)
    private val mel = ArrayDeque<FloatArray>()
    private val feats = ArrayDeque<FloatArray>()
    private var cooldown = 0

    @Volatile var lastScore = 0f
        private set

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        reset()
        worker = Thread({
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, CHUNK * 4)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) { Log.e(TAG, "mic unavailable"); running = false; return@Thread }
            rec.startRecording()
            val chunk = ShortArray(CHUNK)
            try {
                while (running) {
                    var got = 0
                    while (got < CHUNK && running) {
                        val n = rec.read(chunk, got, CHUNK - got)
                        if (n <= 0) break
                        got += n
                    }
                    if (got < CHUNK) continue
                    process(chunk)
                }
            } catch (e: Exception) {
                Log.e(TAG, "wake loop failed", e)
            } finally {
                rec.stop(); rec.release()
            }
        }, "wake-word").also { it.start() }
    }

    fun stop() {
        running = false
        worker?.join(1500)
        worker = null
    }

    fun close() {
        stop()
        melSession.close(); embSession.close(); wakeSession.close()
    }

    private fun reset() {
        raw.fill(0)
        mel.clear(); repeat(EMB_WINDOW) { mel.addLast(FloatArray(32) { 1f }) }
        feats.clear()
        cooldown = 0
    }

    private fun process(chunk: ShortArray) {
        // Keep the last CONTEXT samples so mel frames line up across chunks.
        System.arraycopy(raw, CHUNK, raw, 0, CONTEXT)
        System.arraycopy(chunk, 0, raw, CONTEXT, CHUNK)

        // 1) Mel spectrogram (input is raw int16 values as float).
        val audio = FloatArray(raw.size) { raw[it].toFloat() }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(audio), longArrayOf(1, audio.size.toLong())).use { t ->
            melSession.run(mapOf(melSession.inputNames.first() to t)).use { r ->
                val t0 = r[0] as OnnxTensor
                val flat = FloatArray(t0.info.shape.fold(1L) { a, b -> a * b }.toInt())
                flatten(t0.value, flat, intArrayOf(0))
                for (f in 0 until flat.size / 32) mel.addLast(FloatArray(32) { flat[f * 32 + it] / 10f + 2f })
            }
        }
        while (mel.size > MEL_KEEP) mel.removeFirst()

        // 2) Embedding of the latest 76 mel frames.
        val win = FloatArray(EMB_WINDOW * 32)
        val start = mel.size - EMB_WINDOW
        for (i in 0 until EMB_WINDOW) System.arraycopy(mel[start + i], 0, win, i * 32, 32)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(win), longArrayOf(1, EMB_WINDOW.toLong(), 32, 1)).use { t ->
            embSession.run(mapOf(embSession.inputNames.first() to t)).use { r ->
                val flat = FloatArray(96)
                flatten(r[0].value, flat, intArrayOf(0))
                feats.addLast(flat)
            }
        }
        while (feats.size > wakeFrames) feats.removeFirst()
        if (feats.size < wakeFrames) return

        // 3) Wake word score over the last N embeddings.
        val f = FloatArray(wakeFrames * 96)
        feats.forEachIndexed { i, e -> System.arraycopy(e, 0, f, i * 96, 96) }
        val score = OnnxTensor.createTensor(env, FloatBuffer.wrap(f), longArrayOf(1, wakeFrames.toLong(), 96)).use { t ->
            wakeSession.run(mapOf(wakeSession.inputNames.first() to t)).use { r ->
                val o = FloatArray(1); flatten(r[0].value, o, intArrayOf(0)); o[0]
            }
        }
        lastScore = score
        if (cooldown > 0) { cooldown--; return }
        if (score >= threshold) {
            cooldown = 25 // ~2 s
            feats.clear()
            onWake(score)
        }
    }

    private fun flatten(v: Any?, out: FloatArray, idx: IntArray) {
        when (v) {
            is FloatArray -> for (x in v) if (idx[0] < out.size) out[idx[0]++] = x
            is Array<*> -> for (x in v) flatten(x, out, idx)
        }
    }

    companion object {
        private const val TAG = "GhostWake"
        const val CHUNK = 1280       // 80 ms at 16 kHz
        const val CONTEXT = 480      // 3 hops of 160 samples
        const val EMB_WINDOW = 76
        const val MEL_KEEP = 200
    }
}
