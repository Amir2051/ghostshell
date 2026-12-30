package dev.ghost.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File

/**
 * Qwen3-1.7B running on the tablet through llama.cpp.
 * Loaded on first use and unloaded after a few idle minutes so it doesn't crowd out other apps.
 */
object LocalLlm {
    init { System.loadLibrary("ghostllm") }

    const val MODEL_NAME = "qwen3-1.7b-q4_k_m.gguf"
    const val LABEL = "qwen3-1.7b@tablet"
    private const val CTX = 3072
    private const val THREADS = 4
    private const val IDLE_UNLOAD_MS = 5 * 60 * 1000L

    interface PieceSink { fun onPiece(bytes: ByteArray): Boolean }

    private external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): Boolean
    private external fun nativeUnload()
    private external fun nativeGenerate(
        roles: Array<String>, contents: Array<String>, maxTokens: Int, temp: Float, sink: PieceSink
    ): ByteArray?
    external fun nativeStop()

    @Volatile var loaded = false
        private set
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val unloadTask = Runnable { Thread { unload() }.start() }

    fun modelFile(ctx: Context) = File(ctx.filesDir, "models/$MODEL_NAME")
    fun available(ctx: Context) = modelFile(ctx).let { it.exists() && it.length() > 100_000_000 }

    /**
     * Load the model ahead of time (e.g. as soon as the wake word fires) and read MIYA's system
     * prompt into the KV cache, so the first answer only has to process the question.
     */
    fun preload(ctx: Context) = synchronized(lock) {
        main.removeCallbacks(unloadTask)
        if (!loaded && available(ctx)) loaded = nativeLoad(modelFile(ctx).absolutePath, CTX, THREADS)
        if (loaded) {
            val sys = GhostBrain.systemPrompt(ctx, local = true)
            nativeGenerate(arrayOf("system"), arrayOf(sys), 0, 0.7f, object : PieceSink {
                override fun onPiece(bytes: ByteArray) = false
            })
        }
        main.postDelayed(unloadTask, IDLE_UNLOAD_MS)
    }

    fun unload() = synchronized(lock) {
        if (loaded) { nativeUnload(); loaded = false }
    }

    /**
     * Blocking: call from a background thread. Returns null if the model is missing or fails.
     * [onPiece] returns false to stop generating (e.g. once a tool call is complete).
     */
    fun generate(
        ctx: Context, messages: List<Pair<String, String>>, maxTokens: Int, onPiece: (String) -> Boolean
    ): String? = synchronized(lock) {
        main.removeCallbacks(unloadTask)
        try {
            if (!loaded) {
                if (!available(ctx)) return null
                loaded = nativeLoad(modelFile(ctx).absolutePath, CTX, THREADS)
                if (!loaded) return null
            }
            // Qwen3 soft switch: answer directly, no hidden reasoning.
            val msgs = messages.toMutableList()
            val lastUser = msgs.indexOfLast { it.first == "user" }
            if (lastUser >= 0) msgs[lastUser] = "user" to (msgs[lastUser].second + " /no_think")

            var inThink = false
            val raw = nativeGenerate(
                msgs.map { it.first }.toTypedArray(), msgs.map { it.second }.toTypedArray(),
                maxTokens, 0.7f,
                object : PieceSink {
                    override fun onPiece(bytes: ByteArray): Boolean {
                        var s = String(bytes, Charsets.UTF_8)
                        if (s.contains("<think>")) { inThink = true; s = s.substringBefore("<think>") }
                        if (inThink) {
                            if (!s.contains("</think>")) return true
                            inThink = false; s = s.substringAfter("</think>")
                        }
                        return if (s.isNotEmpty()) onPiece(s) else true
                    }
                }
            ) ?: return null
            String(raw, Charsets.UTF_8).replace(Regex("(?s)<think>.*?</think>"), "").trim()
        } finally {
            main.postDelayed(unloadTask, IDLE_UNLOAD_MS)
        }
    }
}
