package dev.ghost.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.util.Log

/**
 * MIYA as a live anime character: animated WebP loops with transparency (assets/anime/miya_<loop>.webp),
 * one per state, crossfaded when her state changes. Every loop starts and ends on the same pose,
 * so switching between them stays smooth.
 */
class AnimeAvatar(context: Context, private val callback: Drawable.Callback) {

    private val loops = HashMap<String, AnimatedImageDrawable>()
    private var cur = "idle"
    private var prev: String? = null
    private var switchedAt = 0L
    private val fadeMs = 350L

    /** Width / height of the loops (0 if none could be loaded). */
    var aspect = 0f
        private set

    init {
        for (name in listOf("idle", "talk", "listen", "think")) {
            try {
                val d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(context.assets, "anime/miya_$name.webp"))
                if (d is AnimatedImageDrawable) {
                    d.callback = callback
                    d.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
                    loops[name] = d
                    if (aspect == 0f) aspect = d.intrinsicWidth.toFloat() / d.intrinsicHeight
                }
            } catch (e: Exception) {
                Log.w("AnimeAvatar", "no loop $name: ${e.message}")
            }
        }
    }

    val ready get() = loops.containsKey("idle")

    fun owns(d: Drawable) = loops.values.any { it === d }

    private fun loopFor(state: String) = when (state) {
        "speaking" -> "talk"
        "hearing", "listening" -> "listen"
        "thinking" -> "think"
        else -> "idle"
    }.let { if (loops.containsKey(it)) it else "idle" }

    /** Draws her into [l, t, r, b] for the given GhostShell state. */
    fun draw(c: Canvas, state: String, l: Int, t: Int, r: Int, b: Int, still: Boolean) {
        val want = loopFor(state)
        val now = System.currentTimeMillis()
        if (want != cur) {
            prev?.let { loops[it]?.stop() }
            prev = cur; cur = want; switchedAt = now
            loops[cur]?.start()
        }
        val p = ((now - switchedAt).toFloat() / fadeMs).coerceIn(0f, 1f)
        if (p >= 1f && prev != null) { loops[prev!!]?.stop(); prev = null }
        if (still) loops.values.forEach { if (it.isRunning) it.stop() } else loops[cur]?.let { if (!it.isRunning) it.start() }

        prev?.let { name ->
            loops[name]?.let { d -> d.setBounds(l, t, r, b); d.alpha = (255 * (1 - p)).toInt(); d.draw(c) }
        }
        loops[cur]?.let { d -> d.setBounds(l, t, r, b); d.alpha = (255 * (if (prev != null) p else 1f)).toInt(); d.draw(c) }
    }

    fun stopAll() = loops.values.forEach { it.stop() }
}
