package dev.ghost.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * MIYA's everyday skills: morning briefing, routines, replying to chats (always confirmed first),
 * translation, maths and conversions, reading text through the camera, playing music by name,
 * and trivia, jokes, stories and a word of the day.
 */
object GhostSkills {

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ morning briefing

    fun briefing(ctx: Context, max: Int): String {
        val now = Date()
        val out = StringBuilder()
        out.append("BRIEFING for ").append(SimpleDateFormat("EEEE d MMMM, h:mm a", Locale.US).format(now)).append(".\n")
        val city = try { GhostTools.here(ctx)?.city.orEmpty() } catch (e: Exception) { "" }
        if (city.isNotBlank()) {
            val w = GhostTools.remote(ctx, "weather", JSONObject().put("place", city), 500)
            out.append("Weather: ").append(w.lines().take(3).joinToString(" ")).append("\n")
        }
        val cal = GhostTools.onMain { GhostActions.handle(ctx, "what's on my calendar today") }
        if (!cal.isNullOrBlank()) out.append("Calendar: ").append(cal).append("\n")
        val endOfDay = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59) }.timeInMillis
        val rem = Reminders.list(ctx).filter { it.at <= endOfDay }.sortedBy { it.at }
        out.append("Reminders today: ").append(if (rem.isEmpty()) "none" else rem.joinToString("; ") {
            "${it.text} at ${SimpleDateFormat("h:mm a", Locale.US).format(Date(it.at))}"
        }).append("\n")
        val todo = GhostTools.list(ctx, "todo")
        if (todo.isNotEmpty()) out.append("To-do: ").append(todo.take(5).joinToString("; ")).append("\n")
        val news = GhostTools.remote(ctx, "news", JSONObject().put("q", "top news today"), 700)
        if (!news.startsWith("The PC") && !news.startsWith("No ")) {
            out.append("Top news: ").append(news.lines().take(3).joinToString(" | ") { it.substringBefore(" — ").removePrefix("1. ").removePrefix("2. ").removePrefix("3. ") }).append("\n")
        }
        out.append("Speak this as a friendly, short morning briefing (under 80 words).")
        return out.toString().take(max)
    }

    /** Sets (or clears, with "off") the daily spoken briefing time, e.g. "7:30" or "7am". */
    fun scheduleBriefing(ctx: Context, at: String): String {
        val v = at.lowercase(Locale.US).trim()
        if (v == "off" || v == "none" || v == "cancel") {
            prefs(ctx).edit().remove("briefingAt").apply()
            ctx.getSystemService(AlarmManager::class.java).cancel(briefingIntent(ctx))
            return "Daily briefing turned off."
        }
        val m = Regex("^(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?$").find(v.replace(".", "")) ?: return "Give a time like 7:30 or 7am."
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        if (m.groupValues[3] == "pm" && h < 12) h += 12
        if (m.groupValues[3] == "am" && h == 12) h = 0
        if (h > 23 || min > 59) return "That isn't a valid time."
        prefs(ctx).edit().putInt("briefingAt", h * 60 + min).apply()
        armBriefing(ctx)
        return String.format(Locale.US, "Every morning at %d:%02d I'll give you your briefing out loud.", h, min)
    }

    private fun briefingIntent(ctx: Context) = PendingIntent.getBroadcast(ctx, 777,
        Intent(ctx, ReminderReceiver::class.java).setAction(ReminderReceiver.BRIEFING),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Arms the next daily briefing; called when set, after each one, and after a reboot. */
    fun armBriefing(ctx: Context) {
        val at = prefs(ctx).getInt("briefingAt", -1)
        if (at < 0) return
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, at / 60); set(Calendar.MINUTE, at % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis() + 30_000) add(Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
        ctx.getSystemService(AlarmManager::class.java).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, briefingIntent(ctx))
    }

    // ------------------------------------------------------------------ routines

    private val DEFAULT_ROUTINES = linkedMapOf(
        "goodnight" to listOf("dnd on", "brightness 10", "pause music", "say Good night. Do not disturb is on."),
        "good morning" to listOf("dnd off", "brightness 70", "briefing"),
        "focus" to listOf("dnd on", "set a timer for 25 minutes", "say Focus mode on for 25 minutes."),
        "movie" to listOf("dnd on", "brightness 40", "volume 60"),
    )

    private fun routines(ctx: Context): LinkedHashMap<String, List<String>> {
        val all = LinkedHashMap(DEFAULT_ROUTINES)
        try {
            val o = JSONObject(prefs(ctx).getString("routines", "{}")!!)
            o.keys().forEach { k ->
                val arr = o.getJSONArray(k)
                if (arr.length() == 0) all.remove(k) else all[k] = (0 until arr.length()).map { arr.getString(it) }
            }
        } catch (_: Exception) {}
        return all
    }

    private fun saveRoutine(ctx: Context, name: String, steps: List<String>) {
        val o = try { JSONObject(prefs(ctx).getString("routines", "{}")!!) } catch (e: Exception) { JSONObject() }
        o.put(name, JSONArray(steps))
        prefs(ctx).edit().putString("routines", o.toString()).apply()
    }

    fun routine(ctx: Context, op: String, name: String, steps: String, max: Int): String {
        val all = routines(ctx)
        val n = name.lowercase(Locale.US).trim().removeSuffix(" routine").removeSuffix(" mode")
        return when (op.lowercase(Locale.US)) {
            "list", "" -> if (n.isNotBlank() && op.isBlank()) run(ctx, all, n, max)
                else all.entries.joinToString("\n") { "${it.key}: ${it.value.joinToString("; ")}" }
            "add", "create", "save", "set" -> {
                val list = steps.split(";", "\n", ",").map { it.trim() }.filter { it.isNotEmpty() }
                if (n.isBlank() || list.isEmpty()) return "Give the routine a name and its steps, separated by semicolons."
                saveRoutine(ctx, n, list); "Saved the \"$n\" routine: ${list.joinToString("; ")}."
            }
            "delete", "remove" -> {
                if (n !in all) return "There's no routine called \"$n\"."
                saveRoutine(ctx, n, emptyList()); "Deleted the \"$n\" routine."
            }
            else -> run(ctx, all, n, max)
        }
    }

    private fun run(ctx: Context, all: Map<String, List<String>>, n: String, max: Int): String {
        val key = all.keys.firstOrNull { it == n } ?: all.keys.firstOrNull { n.contains(it) || it.contains(n) }
            ?: return "There's no routine called \"$n\". I know: ${all.keys.joinToString(", ")}."
        val results = all.getValue(key).map { step -> runStep(ctx, step, max) }
        return "Ran \"$key\":\n" + results.joinToString("\n") { "- $it" }
    }

    private fun runStep(ctx: Context, step: String, max: Int): String {
        val s = step.trim(); val l = s.lowercase(Locale.US)
        return try {
            when {
                l.startsWith("say ") -> s.substring(4)
                l == "briefing" -> briefing(ctx, max)
                Regex("^(dnd|do not disturb|flashlight|torch) (on|off)$").matches(l) ->
                    GhostTools.onMain { GhostTools.set(ctx, l.substringBeforeLast(" "), l.substringAfterLast(" ")) }.orEmpty()
                Regex("^(brightness|volume) \\d{1,3}%?$").matches(l) ->
                    GhostTools.onMain { GhostTools.set(ctx, l.substringBefore(" "), l.substringAfter(" ")) }.orEmpty()
                l.startsWith("open ") -> GhostTools.onMain { GhostTools.openApp(ctx, s.substring(5)) }.orEmpty()
                l.startsWith("play ") -> music(ctx, s.substring(5), "")
                else -> GhostTools.onMain { GhostActions.handle(ctx, s) } ?: "skipped \"$s\" (I don't know that step)"
            }
        } catch (e: Exception) { "\"$s\" failed" }
    }

    // ------------------------------------------------------------------ reply to chats (two steps)

    private class Pending(val r: GhostNotifications.Companion.Reply, val text: String, val at: Long)
    @Volatile private var pending: Pending? = null

    fun reply(ctx: Context, to: String, text: String, app: String, confirm: Boolean): String {
        if (confirm) {
            val p = pending ?: return "There's no reply waiting to be sent."
            if (System.currentTimeMillis() - p.at > 180_000) { pending = null; return "That reply expired; ask me again." }
            pending = null
            return send(ctx, p)
        }
        if (!GhostNotifications.enabled(ctx)) return "I need notification access to reply. Type 'access' to turn it on."
        if (text.isBlank()) return "What should the reply say?"
        val r = GhostNotifications.findReply(to, app)
            ?: return "I can only reply to a chat that sent you a notification in the last 24 hours, and I found none" +
                (if (to.isNotBlank()) " from $to" else "") + ". I can open the app with your message instead (act: text $to saying …)."
        pending = Pending(r, text.trim(), System.currentTimeMillis())
        return "NOT SENT YET. Ask the user exactly: \"Send to ${r.title} on ${r.app}: '${text.trim()}'?\" " +
            "Only if they clearly say yes, call reply with {\"confirm\": true}. If they say no, say it's cancelled."
    }

    fun cancelReply() { pending = null }

    private fun send(ctx: Context, p: Pending): String {
        val inputs = p.r.action.remoteInputs ?: return "That chat can't be answered from a notification."
        val intent = Intent()
        val results = Bundle()
        inputs.forEach { results.putCharSequence(it.resultKey, p.text) }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        return try {
            p.r.action.actionIntent.send(ctx, 0, intent)
            "Sent to ${p.r.title} on ${p.r.app}: \"${p.text}\"."
        } catch (e: PendingIntent.CanceledException) {
            "That chat's notification is gone, so I couldn't send it. Open ${p.r.app} to reply."
        }
    }

    // ------------------------------------------------------------------ translate

    fun translate(text: String, to: String, last: Boolean): String {
        var src = text.trim()
        var from = ""
        if (src.isBlank() || last) {
            val n = GhostNotifications.history().firstOrNull() ?: return "There's no recent chat or email to translate."
            src = (n.lines.lastOrNull() ?: n.text).take(800)
            from = " (the latest message, from ${n.title} on ${n.app})"
        }
        val lang = to.ifBlank { "English" }
        return "TRANSLATE$from into $lang. Reply with the translation only, then the source language in brackets:\n$src"
    }

    // ------------------------------------------------------------------ maths

    /** Evaluates plain maths on the tablet: + - * / ^ %, brackets, sqrt, sin/cos/tan (degrees), log, ln, pi. */
    fun calc(expr: String): String {
        var e = expr.lowercase(Locale.US).trim().removePrefix("what is").removePrefix("what's").removeSuffix("?").trim()
        e = e.replace("×", "*").replace("÷", "/").replace(Regex("(?<=\\d)\\s*x\\s*(?=\\d)"), "*")
            .replace(" plus ", "+").replace(" minus ", "-").replace(" times ", "*").replace(" divided by ", "/")
            .replace(Regex("(\\d+(?:\\.\\d+)?)\\s*%\\s*of\\s*"), "($1/100)*").replace("%", "/100")
            .replace("square root of", "sqrt").replace(",", "")
        return try {
            val v = Parser(e).parse()
            val shown = if (v == Math.rint(v) && kotlin.math.abs(v) < 1e15) v.toLong().toString()
                else String.format(Locale.US, "%.6g", v).trimEnd('0').trimEnd('.')
            "$expr = $shown"
        } catch (ex: Exception) { "I couldn't work that out: ${ex.message}" }
    }

    private class Parser(val s: String) {
        var i = 0
        fun parse(): Double { val v = expr(); skip(); if (i < s.length) throw IllegalArgumentException("unexpected '${s[i]}'"); return v }
        fun skip() { while (i < s.length && s[i] == ' ') i++ }
        fun eat(c: Char): Boolean { skip(); if (i < s.length && s[i] == c) { i++; return true }; return false }
        fun expr(): Double { var v = term(); while (true) v = when { eat('+') -> v + term(); eat('-') -> v - term(); else -> return v } }
        fun term(): Double { var v = power(); while (true) v = when { eat('*') -> v * power(); eat('/') -> v / power(); else -> return v } }
        fun power(): Double { val b = unary(); return if (eat('^')) b.pow(power()) else b }
        fun unary(): Double = if (eat('-')) -unary() else if (eat('+')) unary() else atom()
        fun atom(): Double {
            skip()
            if (eat('(')) { val v = expr(); if (!eat(')')) throw IllegalArgumentException("missing )"); return v }
            val st = i
            if (i < s.length && (s[i].isDigit() || s[i] == '.')) {
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                return s.substring(st, i).toDouble()
            }
            while (i < s.length && s[i].isLetter()) i++
            val name = s.substring(st, i)
            if (name == "pi") return PI
            if (name == "e") return Math.E
            val arg = atom()
            return when (name) {
                "sqrt" -> sqrt(arg); "sin" -> sin(arg * PI / 180); "cos" -> cos(arg * PI / 180); "tan" -> tan(arg * PI / 180)
                "log" -> log10(arg); "ln" -> ln(arg)
                else -> throw IllegalArgumentException(if (name.isEmpty()) "nothing to calculate" else "unknown '$name'")
            }
        }
    }

    // ------------------------------------------------------------------ read text through the camera

    fun readText(ctx: Context, front: Boolean): String {
        if (!GhostCamera.allowed(ctx)) return "I need camera permission: the user should type 'access' in GhostShell."
        val photo = GhostCamera.capture(ctx, front)
        val jpeg = GhostCamera.jpeg(photo)
        photo.recycle()
        val text = GhostTools.vision(ctx, jpeg,
            "Read out all the text in this image exactly as written, line by line. If there is no readable text, say 'No readable text'.")
        return "Text seen: $text\n(Read it out, or summarise it if it's long.)"
    }

    // ------------------------------------------------------------------ music by name

    fun music(ctx: Context, query: String, app: String): String {
        if (query.isBlank()) return "What should I play?"
        val pm = ctx.packageManager
        fun has(p: String) = pm.getLaunchIntentForPackage(p) != null
        val a = app.lowercase(Locale.US)
        val pkg = when {
            "youtube" in a -> "com.google.android.apps.youtube.music"
            "spotify" in a -> "com.spotify.music"
            has("com.spotify.music") -> "com.spotify.music"
            has("com.google.android.apps.youtube.music") -> "com.google.android.apps.youtube.music"
            else -> null
        }
        if (pkg != null && !has(pkg)) return "${if ("spotify" in pkg) "Spotify" else "YouTube Music"} isn't installed."
        val label = when (pkg) { "com.spotify.music" -> "Spotify"; null -> "your music app"; else -> "YouTube Music" }
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(SearchManager.QUERY, query)
            .putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (pkg != null) i.setPackage(pkg)
        return GhostTools.onMain {
            try { ctx.startActivity(i); "Playing \"$query\" on $label." } catch (e: Exception) { "Couldn't start $label." }
        } ?: "Couldn't start $label."
    }

    // ------------------------------------------------------------------ fun & learning

    fun funStuff(ctx: Context, kind: String, topic: String, max: Int): String {
        val k = kind.lowercase(Locale.US)
        return when {
            "story" in k -> "Tell a calm bedtime story of about 150 words" +
                (if (topic.isNotBlank()) " about $topic" else "") + ", gentle and cosy, with a soft ending. No tool needed."
            "joke" in k -> GhostTools.relay(ctx, JSONObject().put("name", "joke").put("max", max))
            "word" in k -> GhostTools.relay(ctx, JSONObject().put("name", "word").put("max", max))
            else -> GhostTools.relay(ctx, JSONObject().put("name", "trivia").put("q", topic).put("max", max))
        }
    }
}
