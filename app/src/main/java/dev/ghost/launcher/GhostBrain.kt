package dev.ghost.launcher

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * The AI shared by the launcher (typed) and the voice service. Two identities:
 * GHOST is the Qwen3.5-35B on the PC, MIYA is Qwen3-1.7B on the tablet and takes over when the PC
 * is unreachable or busy. Both can call [GhostTools] by replying with a <tool_call>; the result is
 * fed back and the model answers. At most [MAX_TOOL_ROUNDS] tool calls per question.
 */
object GhostBrain {

    const val REMOTE_LABEL = "qwen3.5-35b@pc"
    private const val MAX_TOOL_ROUNDS = 3

    private const val GHOST =
        "You are GHOST, the AI core of GhostShell, a hacker-style terminal launcher on the user's Samsung " +
            "Galaxy Tab S9 FE. You run on the user's own PC and reach the tablet over a private link. " +
            "You are loyal, sharp and a little dry, like a seasoned operator. Your lighter, on-device " +
            "counterpart is MIYA, who runs on the tablet itself and takes over when you are offline. " +
            "Answer in plain text without markdown."
    private const val MIYA =
        "You are MIYA, the on-device AI of GhostShell, living entirely inside the user's Samsung Galaxy " +
            "Tab S9 FE with no cloud. The user wakes you by saying \"Hey Miya\". You are quick, warm and " +
            "playful but precise, a young hacker who lives in the machine and knows every corner of it. " +
            "Your big sibling GHOST runs on the user's PC; you cover when GHOST is offline. Be honest " +
            "when you are unsure. Answer in plain text without markdown."
    private const val STYLE =
        " Keep answers concise. When a message starts with [voice], your reply will be spoken aloud: " +
            "answer in one to three short sentences, no lists, no symbols."

    interface Listener {
        fun onStart(source: String, prompt: String, voice: Boolean) {}
        fun onPiece(text: String, voice: Boolean) {}
        fun onTool(call: String, result: String, voice: Boolean) {}
        fun onDone(text: String, source: String, tps: Double, voice: Boolean) {}
        fun onError(message: String, voice: Boolean) {}
        /** Image or video results to show on screen. */
        fun onMedia(kind: String, query: String, items: List<MediaPanel.Item>) {}
    }

    /** UI listener (the launcher), if it is alive. */
    @Volatile var ui: Listener? = null

    /** Who answered last (or is answering): "MIYA" or "GHOST". Shown on the avatar. */
    @Volatile var speaker = "MIYA"
        private set

    private val main = Handler(Looper.getMainLooper())
    private val history = mutableListOf<Pair<String, String>>()
    @Volatile var busy = false
        private set
    @Volatile private var appCtx: Context? = null

    fun reset() = synchronized(history) { history.clear() }

    /** Non-empty when a PC is set up (its Tailscale or home address); the connection itself goes through Uplink. */
    private fun server(ctx: Context) = if (Uplink.configured(ctx)) "pc" else ""

    private fun forceLocal(ctx: Context) =
        ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).getBoolean("forceLocal", false)

    /**
     * Persona + tools + remembered facts. Kept free of anything that changes every minute (like
     * the time) so the tablet can keep it cached; the time goes in the user's message instead.
     */
    fun systemPrompt(ctx: Context, local: Boolean): String {
        val facts = GhostTools.memories(ctx).takeLast(10).joinToString("") { "\n- " + it.take(120) }
        return (if (local) MIYA else GHOST) + STYLE + GhostTools.PROMPT +
            (if (facts.isNotEmpty()) "\n\nWhat you remember about the user:$facts" else "") +
            SpeechProfile.style(ctx)
    }

    private fun stamp() = "[" + SimpleDateFormat("EEE d MMM, h:mm a", Locale.US).format(Date()) + "] "

    /**
     * Ask the AI. Callbacks run on the main thread. [extra] also receives every event (used by the
     * voice service to speak the answer). Returns false if it is already busy.
     */
    fun ask(ctx: Context, question: String, voice: Boolean, localOnly: Boolean = false, extra: Listener? = null): Boolean {
        appCtx = ctx.applicationContext
        if (busy) return false
        busy = true
        val app = ctx.applicationContext
        fun emit(f: (Listener) -> Unit) = main.post { ui?.let(f); extra?.let(f) }

        val past = synchronized(history) { history.takeLast(6).toList() }
        val userMsg = "user" to ((if (voice) "[voice] " else "") + stamp() + question.take(2000))

        thread(name = "ghost-brain") {
            var answer: String? = null
            var source = ""
            var tps = 0.0
            var lastError = ""

            /** Runs model → tool → model until there is a plain answer. */
            fun converse(local: Boolean, gen: (List<Pair<String, String>>) -> String?): String? {
                val msgs = mutableListOf("system" to systemPrompt(app, local))
                msgs += past; msgs += userMsg
                for (round in 0..MAX_TOOL_ROUNDS) {
                    val out = gen(msgs) ?: return null
                    val call = if (round < MAX_TOOL_ROUNDS) GhostTools.parse(out) else null
                    if (call == null) return GhostTools.stripCalls(out).ifEmpty { "[no output]" }
                    val label = GhostTools.describe(call)
                    val result = GhostTools.run(app, call, local)
                    emit { it.onTool(label, result, voice) }
                    msgs += "assistant" to out.substringBefore("</tool_call>").trim() + "</tool_call>"
                    msgs += "user" to "<tool_response>\n${result.take(if (local) 1200 else 3500)}\n</tool_response>" +
                        if (round + 1 == MAX_TOOL_ROUNDS) "\nNow answer the user without more tools." else ""
                }
                return null
            }

            if (!localOnly && !forceLocal(app)) {
                try {
                    val target = server(app)
                    speaker = "GHOST"
                    emit { it.onStart(REMOTE_LABEL, question, voice) }
                    val text = converse(false) { m ->
                        askRemoteWaiting(target, m, if (voice) 200 else 512).also { tps = it.second }.first
                    }!!
                    answer = text; source = REMOTE_LABEL
                    // Play the finished reply out like it is being typed.
                    var i = 0
                    val step = maxOf(2, text.length / 200)
                    while (i < text.length) {
                        val end = minOf(text.length, i + step)
                        val piece = text.substring(i, end)
                        emit { it.onPiece(piece, voice) }
                        i = end
                        Thread.sleep(12)
                    }
                } catch (e: RemoteBusy) {
                    lastError = "PC model busy"
                } catch (e: Exception) {
                    lastError = "PC unreachable (${e.javaClass.simpleName})"
                }
            }

            if (answer == null) {
                if (LocalLlm.available(app)) {
                    speaker = "MIYA"
                    emit { it.onStart(LocalLlm.LABEL + if (lastError.isNotEmpty()) " — $lastError" else "", question, voice) }
                    var t0 = 0L
                    var count = 0
                    val out = converse(true) { m ->
                        // Stream text to the screen, but hold it back once it looks like a tool call.
                        val acc = StringBuilder()
                        var shown = 0
                        var tool = false
                        LocalLlm.generate(app, m, if (voice) 200 else 400) { piece ->
                            if (t0 == 0L) t0 = System.nanoTime()
                            count++
                            acc.append(piece)
                            val lead = acc.trimStart()
                            if (!tool && (acc.contains("<tool") || lead.startsWith("{\"name\""))) tool = true
                            if (tool) return@generate !(acc.contains("</tool_call>") || acc.contains("</tool>"))
                            if (lead.length < 6 && ("<tool_call>".startsWith(lead) || lead.startsWith("{"))) return@generate true
                            // Keep back a possible partial "<tool" at the end.
                            val lt = acc.lastIndexOf("<")
                            val safe = if (lt >= 0 && acc.length - lt < 11) lt else acc.length
                            if (safe > shown) {
                                var p = acc.substring(shown, safe)
                                if (shown == 0) p = p.trimStart()
                                shown = safe
                                if (p.isNotEmpty()) emit { it.onPiece(p, voice) }
                            }
                            true
                        }
                    }
                    if (out != null) {
                        answer = out; source = LocalLlm.LABEL
                        val secs = if (t0 > 0) (System.nanoTime() - t0) / 1e9 else 0.0
                        tps = if (secs > 0 && count > 1) (count - 1) / secs else 0.0
                    } else lastError = "local model failed to load"
                } else if (lastError.isEmpty()) {
                    lastError = "no brain available"
                } else {
                    lastError += "; tablet model not installed"
                }
            }

            val final = answer
            if (final != null) {
                synchronized(history) {
                    history.add("user" to question.take(2000)); history.add("assistant" to final)
                    while (history.size > 12) history.removeAt(0)
                }
                emit { it.onDone(final, source, tps, voice) }
            } else {
                emit { it.onError(lastError, voice) }
            }
            main.post { busy = false }
        }
        return true
    }

    @Volatile private var lastWarm = 0L
    @Volatile private var warming = false

    /** Like askRemote, but if the PC is busy with our own cache warm-up, waits for it instead of giving up. */
    private fun askRemoteWaiting(target: String, m: List<Pair<String, String>>, maxTokens: Int): Pair<String, Double> {
        try { return askRemote(target, m, maxTokens) } catch (e: RemoteBusy) {
            if (!warming) throw e
            val until = System.currentTimeMillis() + 100_000
            while (warming && System.currentTimeMillis() < until) Thread.sleep(250)
            return askRemote(target, m, maxTokens)
        }
    }

    /**
     * Primes the PC model's prompt cache with GHOST's instructions, so the first real question
     * doesn't wait ~1 minute for the PC to read them. At most once every 10 minutes, never while
     * a question is running.
     */
    fun warmRemote(ctx: Context) {
        appCtx = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (busy || forceLocal(ctx) || now - lastWarm < 10 * 60_000) return
        val target = server(ctx)
        if (target.isBlank()) return
        lastWarm = now
        val app = ctx.applicationContext
        warming = true
        Thread {
            try { askRemote(target, listOf("system" to systemPrompt(app, local = false), "user" to "hi"), 1) }
            catch (_: Exception) { lastWarm = 0L }
            finally { warming = false }
        }.start()
    }

    private class RemoteBusy : IOException("busy")

    private fun askRemote(target: String, messages: List<Pair<String, String>>, maxTokens: Int): Pair<String, Double> {
        val conn = Uplink.open(appCtx ?: throw IOException("no context"), "/v1/chat/completions") {
            it.readTimeout = 130000
            it.requestMethod = "POST"
            it.doOutput = true
            it.setRequestProperty("Content-Type", "application/json")
        }
        val msgs = JSONArray()
        messages.forEach { (r, c) -> msgs.put(JSONObject().put("role", r).put("content", c)) }
        val body = JSONObject()
            .put("messages", msgs)
            .put("stream", false)
            .put("temperature", 0.7)
            .put("max_tokens", maxTokens)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val status = conn.responseCode
        if (status == 429 || status == 503) throw RemoteBusy()
        if (status != 200) throw IOException("HTTP $status")
        val data = JSONObject(conn.inputStream.bufferedReader().readText())
        val msg = data.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        var text = if (msg.isNull("content")) "" else msg.optString("content", "")
        text = text.replace(Regex("(?s)<think>.*?</think>"), "").trim().ifEmpty { "[no output]" }
        val tps = data.optJSONObject("timings")?.optDouble("predicted_per_second", 0.0) ?: 0.0
        return text to tps
    }
}
