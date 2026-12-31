package dev.ghost.launcher

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Learns how you talk, on the tablet only:
 *  - keeps your recent voice commands and the words and phrases you use most;
 *  - asks the speech recognizer to listen for those words (names, your usual terms);
 *  - picks the recognizer guess that sounds most like you;
 *  - learns from corrections ("no, I said …") and fixes that mistake from then on;
 *  - tells the assistant how you speak, so it answers in your style.
 * "forget how I talk" wipes it.
 */
object SpeechProfile {
    private const val KEEP = 300
    private val STOP = setOf(
        "the", "a", "an", "and", "or", "but", "to", "of", "in", "on", "at", "for", "with", "is", "are", "was",
        "be", "it", "its", "it's", "this", "that", "me", "my", "i", "you", "your", "we", "do", "does", "can",
        "could", "would", "will", "what", "whats", "what's", "how", "please", "hey", "miya", "ghost", "up", "so",
        "just", "like", "get", "got", "im", "i'm", "is", "there", "about", "from", "some", "any", "now", "then")

    private var cache: JSONObject? = null
    private var lastText = ""
    private var lastAt = 0L

    private fun file(ctx: Context) = File(ctx.filesDir, "speech-profile.json")

    @Synchronized private fun data(ctx: Context): JSONObject {
        cache?.let { return it }
        val d = try { JSONObject(file(ctx).readText()) } catch (_: Exception) { JSONObject() }
        if (!d.has("said")) d.put("said", JSONArray())
        if (!d.has("fix")) d.put("fix", JSONObject())
        cache = d
        return d
    }

    @Synchronized private fun save(ctx: Context) {
        try { file(ctx).writeText(data(ctx).toString()) } catch (_: Exception) {}
    }

    private fun said(ctx: Context): List<String> {
        val a = data(ctx).getJSONArray("said")
        return (0 until a.length()).map { a.getString(it) }
    }

    private fun words(s: String) = Regex("[a-z0-9']+").findAll(s.lowercase()).map { it.value }.toList()

    /** Word counts over everything you've said (stop words left out). */
    private fun counts(ctx: Context): Map<String, Int> =
        said(ctx).flatMap { words(it) }.filter { it.length >= 3 && it !in STOP }.groupingBy { it }.eachCount()

    /** Words for the recognizer to listen out for. */
    fun biasWords(ctx: Context): ArrayList<String> {
        val fixes = data(ctx).getJSONObject("fix")
        val fixed = fixes.keys().asSequence().map { fixes.getString(it) }.toList()
        val top = counts(ctx).filter { it.value >= 2 }.entries.sortedByDescending { it.value }.take(40).map { it.key }
        return ArrayList((fixed + top).distinct().take(50))
    }

    /** Of the recognizer's guesses, the one that sounds most like you (its first guess wins ties). */
    fun pick(ctx: Context, guesses: List<String>): String? {
        if (guesses.size <= 1) return guesses.firstOrNull()
        val c = counts(ctx)
        if (c.isEmpty()) return guesses.first()
        return guesses.withIndex().maxByOrNull { (i, g) ->
            val w = words(g)
            val known = w.count { (c[it] ?: 0) >= 2 }.toDouble()
            known / maxOf(1, w.size) * 2.0 - i * 0.6
        }?.value
    }

    /**
     * Takes what was heard, applies the corrections you've taught it, learns from "no, I said …",
     * remembers it, and returns what you meant.
     */
    @Synchronized fun heard(ctx: Context, raw: String): String {
        var text = applyFixes(ctx, raw.trim())
        val corr = Regex("^(?:no[,.]?\\s+)?(?:i said|i meant|i mean|i was saying)\\s+(.+)$", RegexOption.IGNORE_CASE).find(text)
        if (corr != null && lastText.isNotEmpty() && System.currentTimeMillis() - lastAt < 90_000L) {
            text = learnFix(ctx, lastText, corr.groupValues[1].trim())
        }
        val a = data(ctx).getJSONArray("said")
        a.put(text)
        while (a.length() > KEEP) a.remove(0)
        lastText = text; lastAt = System.currentTimeMillis()
        save(ctx)
        if (a.length() % 10 == 0) refreshStyle(ctx)
        return text
    }

    private fun applyFixes(ctx: Context, s: String): String {
        val fixes = data(ctx).getJSONObject("fix")
        var out = s
        for (wrong in fixes.keys()) {
            out = out.replace(Regex("\\b" + Regex.escape(wrong) + "\\b", RegexOption.IGNORE_CASE), fixes.getString(wrong))
        }
        return out
    }

    /** Works out which words were misheard, remembers the fix, and returns the corrected command. */
    private fun learnFix(ctx: Context, before: String, meant: String): String {
        val p = before.split(Regex("\\s+")); val n = meant.split(Regex("\\s+"))
        val fixes = data(ctx).getJSONObject("fix")
        if (n.size >= p.size - 1 && n.size > 3) {
            // A full restatement: the changed span in the middle is the mistake.
            var a = 0; while (a < p.size && a < n.size && p[a].equals(n[a], true)) a++
            var b = 0; while (b < p.size - a && b < n.size - a && p[p.size - 1 - b].equals(n[n.size - 1 - b], true)) b++
            val wrong = p.subList(a, p.size - b).joinToString(" ")
            val right = n.subList(a, n.size - b).joinToString(" ")
            if (wrong.isNotBlank() && right.isNotBlank() && wrong.split(" ").size <= 4) fixes.put(wrong.lowercase(), right)
            return meant
        }
        // Just the word(s) that were wrong: swap them for the closest-sounding words in what was heard.
        val span = n.size
        var best = -1; var bestScore = Double.MAX_VALUE
        for (i in 0..(p.size - span).coerceAtLeast(0)) {
            val cand = p.subList(i, minOf(p.size, i + span)).joinToString(" ")
            if (words(cand).all { it in STOP }) continue  // "for", "the"… are rarely the misheard word
            val sc = distance(cand.lowercase(), meant.lowercase()).toDouble() / maxOf(cand.length, meant.length)
            if (sc < bestScore) { bestScore = sc; best = i }
        }
        if (best < 0 || bestScore > 0.75) return meant
        val wrong = p.subList(best, minOf(p.size, best + span)).joinToString(" ")
        fixes.put(wrong.lowercase(), meant)
        return (p.subList(0, best) + n + p.subList(minOf(p.size, best + span), p.size)).joinToString(" ")
    }

    private fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = t
            }
        }
        return d[b.length]
    }

    /** A short note on how you talk, for the assistant's instructions (kept stable between updates). */
    fun style(ctx: Context): String =
        ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).getString("speechStyle", "").orEmpty()

    private fun refreshStyle(ctx: Context) {
        val s = said(ctx)
        val note = if (s.size < 15) "" else {
            val avg = s.map { words(it).size }.average()
            val top = counts(ctx).entries.sortedByDescending { it.value }.take(10).map { it.key }
            val pairs = s.flatMap { w -> words(w).zipWithNext { x, y -> "$x $y" } }
                .filter { p -> p.split(" ").any { it !in STOP } }
                .groupingBy { it }.eachCount().filter { it.value >= 3 }.entries.sortedByDescending { it.value }.take(6).map { it.key }
            val polite = s.count { Regex("\\b(please|thanks|thank you)\\b", RegexOption.IGNORE_CASE).containsMatchIn(it) } * 5 > s.size
            "\n\nHow the user talks (learned from their last ${s.size} voice commands): usually about ${avg.toInt()} words" +
                (if (polite) ", polite" else ", direct") +
                (if (top.isNotEmpty()) "; words they use a lot: ${top.joinToString(", ")}" else "") +
                (if (pairs.isNotEmpty()) "; their phrases: ${pairs.joinToString(", ") { "\"$it\"" }}" else "") +
                ". Speech recognition can mishear them: read their words the way they mean them, match their tone, and keep spoken replies about as short as their questions."
        }
        ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().putString("speechStyle", note).apply()
    }

    fun summary(ctx: Context): String {
        val s = said(ctx)
        if (s.isEmpty()) return "I haven't learned anything yet. I learn from your voice commands as you talk to me."
        val top = counts(ctx).entries.sortedByDescending { it.value }.take(8).map { it.key }
        val fixes = data(ctx).getJSONObject("fix")
        val fx = fixes.keys().asSequence().take(5).map { "\"$it\" means \"${fixes.getString(it)}\"" }.toList()
        return "I've learned from ${s.size} things you said. You often say: ${top.joinToString(", ")}." +
            (if (fx.isNotEmpty()) " Fixes you taught me: ${fx.joinToString("; ")}." else "") +
            " Everything stays on this tablet. Say \"forget how I talk\" to wipe it."
    }

    @Synchronized fun clear(ctx: Context) {
        cache = JSONObject().put("said", JSONArray()).put("fix", JSONObject())
        save(ctx)
        ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().remove("speechStyle").apply()
    }
}
