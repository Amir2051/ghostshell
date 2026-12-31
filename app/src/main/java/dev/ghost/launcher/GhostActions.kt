package dev.ghost.launcher

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Things GHOST can actually do on the tablet, recognised from plain speech or typing before
 * anything goes to the language model: reminders, alarms, timers, messages, media, calendar,
 * contacts, notifications and the Wansview camera.
 *
 * [handle] returns GHOST's reply when it recognised a command, or null to let the model answer.
 */
object GhostActions {

    private val WORDS = mapOf(
        "a" to "1", "an" to "1", "one" to "1", "two" to "2", "three" to "3", "four" to "4",
        "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10",
        "eleven" to "11", "twelve" to "12", "fifteen" to "15", "twenty" to "20", "thirty" to "30",
        "forty" to "40", "forty-five" to "45", "fifty" to "50", "sixty" to "60", "ninety" to "90",
    )

    private fun normalize(s: String): String {
        var t = " " + s.lowercase(Locale.US).trim().trimEnd('.', '!', '?') + " "
        t = t.replace("a.m.", "am").replace("p.m.", "pm").replace(Regex("(\\d)\\s*([ap])\\.?m\\b"), "$1 $2m")
        t = t.replace(" half an hour", " 30 minutes").replace(" half hour", " 30 minutes")
            .replace(" quarter of an hour", " 15 minutes").replace(" o'clock", "")
        t = Regex("\\b(an?|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty-five|forty|fifty|sixty|ninety)\\b(?= (second|minute|min|hour|hr|day)s?\\b)")
            .replace(t) { WORDS[it.value] ?: it.value }
        return t.replace(Regex("\\s+"), " ").trim()
    }

    // ---------------------------------------------------------------- time phrases

    private class When(val at: Long, val spoken: String)

    /** Finds a time phrase in [t]; returns the time and [t] with the phrase removed. */
    private fun parseWhen(t: String, now: Calendar = Calendar.getInstance()): Pair<When, String>? {
        val rel = Regex("\\b(?:in|after) (\\d+) (second|sec|minute|min|hour|hr|day)s?(?: and (\\d+) (minute|min)s?)?\\b").find(t)
        if (rel != null) {
            val n = rel.groupValues[1].toLong()
            val unit = rel.groupValues[2]
            val ms = when (unit) { "second", "sec" -> 1_000L; "minute", "min" -> 60_000L; "hour", "hr" -> 3_600_000L; else -> 86_400_000L } * n +
                (rel.groupValues[3].toLongOrNull() ?: 0L) * 60_000L
            val word = when (unit) { "sec" -> "second"; "min" -> "minute"; "hr" -> "hour"; else -> unit }
            val spoken = "in $n $word${if (n == 1L) "" else "s"}" +
                (rel.groupValues[3].takeIf { it.isNotEmpty() }?.let { " and $it minutes" } ?: "")
            return When(System.currentTimeMillis() + ms, spoken) to t.removeRange(rel.range)
        }
        val tomorrow = Regex("\\btomorrow\\b").containsMatchIn(t)
        val at = Regex("\\b(?:at |for )?(\\d{1,2})(?::(\\d{2}))? ?(am|pm)\\b|\\bat (\\d{1,2})(?::(\\d{2}))?\\b").find(t)
        if (at != null) {
            val g = at.groupValues
            var h = (g[1].ifEmpty { g[4] }).toInt()
            val m = (g[2].ifEmpty { g[5] }).toIntOrNull() ?: 0
            val ampm = g[3]
            if (h > 23 || m > 59) return null
            val c = now.clone() as Calendar
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0); c.set(Calendar.MINUTE, m)
            if (ampm == "pm" && h < 12) h += 12
            if (ampm == "am" && h == 12) h = 0
            c.set(Calendar.HOUR_OF_DAY, h)
            if (tomorrow) c.add(Calendar.DAY_OF_YEAR, 1)
            else if (c.timeInMillis <= now.timeInMillis) {
                // "at 5" with no am/pm: take the next 5 o'clock that's still ahead.
                if (ampm.isEmpty() && h < 12) c.add(Calendar.HOUR_OF_DAY, 12)
                if (c.timeInMillis <= now.timeInMillis) c.add(Calendar.DAY_OF_YEAR, 1)
            }
            var rest = t.removeRange(at.range)
            if (tomorrow) rest = rest.replace(Regex("\\btomorrow\\b"), "")
            return When(c.timeInMillis, describe(c.timeInMillis)) to rest
        }
        val named = listOf(
            "tomorrow morning" to (1 to 9), "tomorrow afternoon" to (1 to 15), "tomorrow evening" to (1 to 18),
            "tomorrow night" to (1 to 20), "this morning" to (0 to 9), "this afternoon" to (0 to 15),
            "this evening" to (0 to 18), "tonight" to (0 to 20), "tomorrow" to (1 to 9),
        )
        for ((phrase, dh) in named) {
            val r = Regex("\\b$phrase\\b").find(t) ?: continue
            val c = now.clone() as Calendar
            c.add(Calendar.DAY_OF_YEAR, dh.first)
            c.set(Calendar.HOUR_OF_DAY, dh.second); c.set(Calendar.MINUTE, 0); c.set(Calendar.SECOND, 0)
            if (c.timeInMillis <= now.timeInMillis) c.timeInMillis = now.timeInMillis + 3_600_000L
            return When(c.timeInMillis, describe(c.timeInMillis)) to t.removeRange(r.range)
        }
        Regex("\\b(later|in a bit|in a while)\\b").find(t)?.let {
            return When(System.currentTimeMillis() + 3_600_000L, "in an hour") to t.removeRange(it.range)
        }
        return null
    }

    private fun describe(at: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = at }
        val today = Calendar.getInstance()
        val time = SimpleDateFormat("h:mm a", Locale.US).format(Date(at))
        val dayDiff = (c.get(Calendar.YEAR) - today.get(Calendar.YEAR)) * 366 + c.get(Calendar.DAY_OF_YEAR) - today.get(Calendar.DAY_OF_YEAR)
        return when (dayDiff) {
            0 -> "at $time"
            1 -> "tomorrow at $time"
            else -> "on " + SimpleDateFormat("EEE MMM d 'at' h:mm a", Locale.US).format(Date(at))
        }
    }

    private fun cleanTask(s: String) = s.replace(Regex("\\s+"), " ").trim()
        .replace(Regex("^(to|that|about|i need to|i have to|i should|me to)\\s+"), "")
        .replace(Regex("\\s+(to|at|on|in|for)$"), "")
        .trim(' ', ',', '.')

    // ---------------------------------------------------------------- entry point

    fun handle(ctx: Context, raw: String): String? {
        val t = normalize(raw)
        if (Regex("^(lock|lock up|lock down|lock (the |my )?(tablet|screen|device|phone|it))$").matches(t)) {
            if (!GhostAdmin.active(ctx)) return "I need device admin to lock the tablet. Type 'voicelock' in GhostShell to set it up."
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ GhostAdmin.lock(ctx) }, 1600)
            return "Locking down."
        }
        return prayer(ctx, t) ?: speech(ctx, t) ?: dnd(ctx, t) ?: gestures(ctx, t) ?: lockFace(ctx, t) ?: mute(ctx, t) ?: reminders(ctx, t) ?: alarms(ctx, t) ?: messaging(ctx, t) ?: media(ctx, t)
            ?: calendar(ctx, t) ?: contacts(ctx, t) ?: notifications(ctx, t) ?: camera(ctx, t)
    }

    // ---------------------------------------------------------------- prayer wake-ups

    private fun prayer(ctx: Context, t: String): String? {
        val names = PrayerAlarm.NAMES
        fun named(s: String) = names.filter { Regex("\\b${it.lowercase()}\\b").containsMatchIn(s.replace("zuhr", "dhuhr").replace("duhr", "dhuhr").replace("ddhuhr", "dhuhr")) }.toSet()
        if (Regex("^(what are |show |list |tell me )?(the |today'?s |my )?(prayer|salah|salat|namaz) times( today)?$").matches(t))
            return PrayerAlarm.describe(ctx)
        Regex("^(when is|what time is) (fajr|dhuhr|zuhr|asr|maghrib|isha)( today| tomorrow)?$").find(t)?.let { m ->
            val n = named(m.groupValues[2]).firstOrNull() ?: return null
            val tm = PrayerAlarm.times(ctx)?.firstOrNull { it.first == n } ?: return PrayerAlarm.describe(ctx)
            return "$n is at about ${java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(tm.second)} by my estimate. Muslim Pro's alert will wake me for it."
        }
        if (Regex("^(turn off|stop|disable|cancel) (the |my |all )?prayer (wake ?ups?|alarms?|alerts?)$").matches(t)) {
            PrayerAlarm.setEnabled(ctx, false); return "Prayer wake-ups are off."
        }
        if (Regex("^(turn on|start|enable) (the |my )?prayer (wake ?ups?|alarms?|alerts?)$").matches(t)) {
            PrayerAlarm.setEnabled(ctx, true); return "Prayer wake-ups are on. I'll wake you until you say I'm up."
        }
        if (Regex("^(wake me( up)? for|only wake me( up)? for) (all|every|all the|all five) (prayers?|salah)$").matches(t)) {
            PrayerAlarm.setWakeFor(ctx, names.toSet()); PrayerAlarm.setEnabled(ctx, true); return "I'll wake you for all five prayers."
        }
        Regex("^(only )?wake me( up)? (only )?for (.+)$").find(t)?.let { m ->
            val set = named(m.groupValues[4]); if (set.isEmpty()) return null
            PrayerAlarm.setWakeFor(ctx, set); PrayerAlarm.setEnabled(ctx, true)
            return "Okay. I'll wake you for ${set.joinToString(" and ")}, and just announce the others."
        }
        if (Regex("^(turn off|stop|disable|no) (the )?(adhan|athan|azan)( in the wake ?ups?)?$").matches(t)) {
            ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().putBoolean("prayerAdhan", false).apply()
            return "Okay, no adhan. I'll just call you."
        }
        if (Regex("^(turn on|play|enable) (the )?(adhan|athan|azan)( in the wake ?ups?)?$").matches(t)) {
            ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().putBoolean("prayerAdhan", true).apply()
            return "The Makkah adhan will play after my first call."
        }
        Regex("^test (the )?(prayer|fajr|dhuhr|asr|maghrib|isha)( wake ?up| alarm)?$").find(t)?.let { m ->
            val n = named(m.groupValues[2]).firstOrNull() ?: "Fajr"
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ GhostService.wakeUp(ctx, n) }, 4000)
            return "Testing the $n wake-up in a few seconds. Say I'm up to stop it."
        }
        Regex("^(use |set )?(the )?prayer (method|calculation) (to )?(isna|mwl|muslim world league|egypt|egyptian|makkah|umm al qura|karachi)$").find(t)?.let { m ->
            val key = when { m.groupValues[5].startsWith("muslim") -> "mwl"; m.groupValues[5].startsWith("egypt") -> "egypt"
                m.groupValues[5].startsWith("umm") -> "makkah"; else -> m.groupValues[5] }
            ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE).edit().putString("prayerMethod", key).apply()
            PrayerAlarm.armNext(ctx)
            return "Using ${PrayerAlarm.method(ctx).label} for my backup prayer times."
        }
        return null
    }

    // ---------------------------------------------------------------- do not disturb

    /** Lock screen operator: your own picture and callsign, or MIYA by default. */
    private fun lockFace(ctx: Context, t: String): String? {
        val prefs = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)
        if (Regex("^(change|set|pick|choose) (my |the )?lock ?screen (picture|photo|avatar|image)$").matches(t)) {
            ctx.startActivity(android.content.Intent(ctx, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("pickLockAvatar", true))
            return "Pick a picture. It will show in the middle of your lock screen."
        }
        if (Regex("^(reset|remove|clear) (my |the )?lock ?screen (picture|photo|avatar|image)$").matches(t)) {
            java.io.File(ctx.filesDir, "lock_avatar.jpg").delete()
            return "Done. MIYA is back on your lock screen."
        }
        Regex("^(?:set my callsign to|call me|my callsign is) (.{1,16}?)(?: on the lock ?screen)?$").find(t)?.let { m ->
            val name = m.groupValues[1].trim()
            prefs.edit().putString("lockCallsign", name).apply()
            return "Your lock screen callsign is now ${name.uppercase()}."
        }
        if (Regex("^(reset|remove|clear) (my )?callsign$").matches(t)) {
            prefs.edit().remove("lockCallsign").apply(); return "Callsign cleared. The lock screen shows MIYA."
        }
        return null
    }

    private fun gestures(ctx: Context, t: String): String? {
        if (Regex("^(turn on|enable|start|use) (the )?(hand|camera|palm) gestures?$").matches(t)) {
            if (!GhostCamera.allowed(ctx)) return "I need camera permission for hand gestures. Allow it in Settings first."
            HandGesture.switch(ctx, true)
            return "Hand gestures on. On the home screen, show me an open palm to open your apps, and a fist to close them."
        }
        if (Regex("^(turn off|disable|stop) (the )?(hand|camera|palm) gestures?$").matches(t)) {
            HandGesture.switch(ctx, false); return "Hand gestures off. The camera is free."
        }
        return null
    }

    private fun dnd(ctx: Context, t: String): String? {
        val p = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)
        if (Regex("^(let|allow) (important |your )?alerts (through|past|bypass) (do not disturb|dnd)$|^(bypass|break through|override) (do not disturb|dnd)( for important alerts)?$").matches(t)) {
            p.edit().putBoolean("dndBypass", true).apply()
            return "Okay. Prayer wake-ups, reminders and camera alerts will get through Do Not Disturb."
        }
        if (Regex("^(respect|obey|follow|don'?t bypass|do not bypass|stop bypassing) (do not disturb|dnd)$").matches(t)) {
            p.edit().putBoolean("dndBypass", false).apply()
            return "Okay. When Do Not Disturb is on, I'll stay quiet."
        }
        return null
    }

    // ---------------------------------------------------------------- how you talk

    private fun speech(ctx: Context, t: String): String? {
        if (Regex("^(what have you learned|what did you learn|what do you know) about (how i talk|my speech|the way i talk|my voice)$|^speech profile$").matches(t))
            return SpeechProfile.summary(ctx)
        if (Regex("^(forget|erase|delete|reset|clear) (how i talk|my speech( profile)?|the way i talk|what you learned about how i talk)$").matches(t)) {
            SpeechProfile.clear(ctx); return "Done. I've forgotten how you talk and I'll start learning again."
        }
        return null
    }

    // ---------------------------------------------------------------- muting alerts

    private fun mute(ctx: Context, t: String): String? {
        val prefs = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)
        if (Regex("^(?:turn on|unmute|enable|resume|restore) (?:the |my |all )?(?:camera |alert |spoken )?(?:alerts|notifications|alert notifications|notification alerts)$").matches(t)) {
            prefs.edit().putLong("alertsMutedUntil", 0L).apply()
            return "Alerts are back on."
        }
        val m = Regex("^(?:turn off|mute|silence|disable|pause|stop|snooze|hold) (?:the |my |all )?(?:camera |alert |spoken )?(?:alerts|notifications|alert notifications|notification alerts)\\b(.*)$").find(t)
            ?: return null
        val rest = " " + m.groupValues[1].trim() + " "
        val phrase = rest.replace(Regex(" for (?=\\d)"), " in ").replace(" until ", " at ").replace(" till ", " at ")
            .replace(Regex(" for (the rest of the day|today)"), " at 11:59 pm").replace(" for the night", " tomorrow morning")
        val w = parseWhen(phrase.trim())?.first
        if (w == null && Regex("\\b(forever|indefinitely|until i say)\\b").containsMatchIn(t)) {
            prefs.edit().putLong("alertsMutedUntil", Long.MAX_VALUE).apply()
            return "Alerts are off until you turn them back on."
        }
        val until = w?.at ?: (System.currentTimeMillis() + 3_600_000L)
        prefs.edit().putLong("alertsMutedUntil", until).apply()
        val spoken = if (w != null) describe(until) else "for an hour"
        return "Camera alerts muted ${if (spoken.startsWith("at") || spoken.startsWith("tomorrow") || spoken.startsWith("on")) "until ${spoken.removePrefix("at ")}" else spoken}. I'll still log them."
    }

    // ---------------------------------------------------------------- reminders

    private fun reminders(ctx: Context, t: String): String? {
        if (Regex("^(what are |list |show |read )?(my )?reminders$|^what reminders do i have$|^any reminders$").matches(t)) {
            val list = Reminders.list(ctx)
            if (list.isEmpty()) return "You have no reminders."
            return "You have ${list.size} reminder${if (list.size == 1) "" else "s"}: " +
                list.joinToString("; ") { "${it.text} ${describe(it.at)}" } + "."
        }
        if (Regex("^(cancel|clear|delete|remove) (all )?(my )?reminders$").matches(t)) {
            val n = Reminders.clear(ctx)
            return if (n == 0) "There were no reminders to cancel." else "Cancelled $n reminder${if (n == 1) "" else "s"}."
        }
        Regex("^(?:cancel|delete|remove) (?:the )?reminder (?:to |about )?(.+)$").find(t)?.let {
            val r = Reminders.cancelMatching(ctx, it.groupValues[1])
            return if (r == null) "I couldn't find a reminder about ${it.groupValues[1]}." else "Cancelled the reminder to ${r.text}."
        }
        val m = Regex("^(?:hey )?(?:please )?(?:remind me|set a reminder|reminder|add a reminder)\\b(.*)$").find(t) ?: return null
        var body = m.groupValues[1]
        val w = parseWhen(body)
        val whenAt = w?.first ?: When(System.currentTimeMillis() + 3_600_000L, "in an hour")
        if (w != null) body = w.second
        val task = cleanTask(body.replace(Regex("^\\s*(for|to)\\s+"), " "))
        if (task.isEmpty()) return "What should I remind you about?"
        Reminders.add(ctx, whenAt.at, task)
        return "Okay, I'll remind you to $task ${whenAt.spoken}."
    }

    // ---------------------------------------------------------------- alarms and timers (Samsung Clock)

    private fun alarms(ctx: Context, t: String): String? {
        Regex("^(?:set |start )?(?:a )?timer (?:for )?(\\d+) (second|minute|hour)s?$|^(?:set |start )?(?:a )?(\\d+) (second|minute|hour)s? timer$").find(t)?.let {
            val g = it.groupValues
            val n = (g[1].ifEmpty { g[3] }).toInt(); val unit = g[2].ifEmpty { g[4] }
            val secs = n * when (unit) { "second" -> 1; "minute" -> 60; else -> 3600 }
            val ok = start(ctx, Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "GHOST timer")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
            return if (ok) "Timer set for $n $unit${if (n == 1) "" else "s"}." else "I couldn't reach the Clock app."
        }
        if (Regex("^(show|list|what are) (my )?alarms$").matches(t)) {
            start(ctx, Intent(AlarmClock.ACTION_SHOW_ALARMS)); return "Here are your alarms."
        }
        val m = Regex("^(?:set (?:an |the |my )?alarm|wake me up|alarm|set alarm)\\b(.*)$").find(t) ?: return null
        val w = parseWhen(m.groupValues[1]) ?: return "What time should the alarm go off?"
        val c = Calendar.getInstance().apply { timeInMillis = w.first.at }
        val label = cleanTask(w.second.replace(Regex("^\\s*(for|to|called|labelled|labeled)\\s+"), " ")).ifEmpty { "GHOST" }
        val ok = start(ctx, Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, c.get(Calendar.HOUR_OF_DAY))
            .putExtra(AlarmClock.EXTRA_MINUTES, c.get(Calendar.MINUTE))
            .putExtra(AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true))
        return if (ok) "Alarm set for ${SimpleDateFormat("h:mm a", Locale.US).format(c.time)}." else "I couldn't reach the Clock app."
    }

    // ---------------------------------------------------------------- messages

    private fun messaging(ctx: Context, t: String): String? {
        val m = Regex("^(?:send (?:a )?(?:message|text|whatsapp|sms) to|text|message|whatsapp|tell) (.+?)(?: on (whatsapp|telegram|sms|messages|signal))?(?:,)? (?:saying|that says|that|to say|say)\\b(.+)$").find(t)
            ?: return null
        val who = m.groupValues[1].trim()
        var via = m.groupValues[2]
        val body = m.groupValues[3].trim().replaceFirstChar { it.uppercase() }
        if (via.isEmpty() && t.startsWith("whatsapp")) via = "whatsapp"
        if (via == "telegram") {
            val ok = start(ctx, Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, body).setPackage("org.telegram.messenger"))
            return if (ok) "Telegram is open with your message. Pick $who and tap send." else "Telegram isn't installed."
        }
        val contact = findContact(ctx, who) ?: return if (!can(ctx, Manifest.permission.READ_CONTACTS))
            "I need contacts access to find $who. Type 'access' to grant it." else "I couldn't find $who in your contacts."
        val digits = contact.second.filter { it.isDigit() || it == '+' }
        if (via.isEmpty()) via = if (installed(ctx, "com.whatsapp")) "whatsapp" else "sms"
        val ok = if (via == "whatsapp") start(ctx, Intent(Intent.ACTION_VIEW,
                Uri.parse("https://api.whatsapp.com/send?phone=${digits.removePrefix("+")}&text=${enc(body)}")).setPackage("com.whatsapp"))
            else start(ctx, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$digits")).putExtra("sms_body", body))
        val app = if (via == "whatsapp") "WhatsApp" else "Messages"
        return if (ok) "$app is open with your message to ${contact.first}. Tap send when it looks right." else "I couldn't open $app."
    }

    // ---------------------------------------------------------------- media

    private fun media(ctx: Context, t: String): String? {
        val am = ctx.getSystemService(AudioManager::class.java)
        fun key(code: Int) {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        Regex("^play (.+) on (spotify|youtube music|youtube)$").find(t)?.let {
            val q = it.groupValues[1]
            val ok = when (it.groupValues[2]) {
                "spotify" -> start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:${enc(q)}")).setPackage("com.spotify.music"))
                "youtube music" -> start(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://music.youtube.com/search?q=${enc(q)}")).setPackage("com.google.android.apps.youtube.music"))
                else -> start(ctx, Intent(Intent.ACTION_SEARCH).putExtra("query", q).setPackage("com.google.android.youtube"))
            }
            return if (ok) "Searching ${it.groupValues[2]} for $q." else "${it.groupValues[2]} isn't installed."
        }
        return when {
            Regex("^(play|resume|play music|resume music|continue)( the music)?$").matches(t) -> { key(KeyEvent.KEYCODE_MEDIA_PLAY); "Playing." }
            Regex("^(pause|stop|pause music|stop music|stop the music|pause the music)$").matches(t) -> { key(KeyEvent.KEYCODE_MEDIA_PAUSE); "Paused." }
            Regex("^(next|skip|next song|next track|skip this song|skip song)$").matches(t) -> { key(KeyEvent.KEYCODE_MEDIA_NEXT); "Next track." }
            Regex("^(previous|previous song|previous track|go back a song|last song)$").matches(t) -> { key(KeyEvent.KEYCODE_MEDIA_PREVIOUS); "Previous track." }
            Regex("^(turn (the )?volume up|volume up|louder|turn it up)$").matches(t) -> {
                repeat(2) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }; "Volume up." }
            Regex("^(turn (the )?volume down|volume down|quieter|turn it down)$").matches(t) -> {
                repeat(2) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI) }; "Volume down." }
            Regex("^(mute|mute (the )?(volume|sound|music))$").matches(t) -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); "Muted." }
            else -> Regex("^(?:set )?(?:the )?volume (?:to )?(\\d{1,3})(?: percent|%)?$").find(t)?.let {
                val pct = it.groupValues[1].toInt().coerceIn(0, 100)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (max * pct + 50) / 100, AudioManager.FLAG_SHOW_UI)
                "Volume at $pct percent."
            }
        }
    }

    // ---------------------------------------------------------------- calendar

    private fun calendar(ctx: Context, t: String): String? {
        val ask = Regex("^(?:what(?:'s| is) on|what do i have|what(?:'s| is) my (?:schedule|agenda|calendar)|any (?:meetings|events)|my (?:schedule|agenda|calendar)|what(?:'s| is) on my calendar)(?: for)? ?(today|tomorrow)?(?: on my calendar)?$").find(t)
        if (ask != null) {
            if (!can(ctx, Manifest.permission.READ_CALENDAR)) return "I need calendar access. Type 'access' to grant it."
            val tomorrow = ask.groupValues[1] == "tomorrow"
            val start = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                if (tomorrow) add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(start.toString()).appendPath((start + 86_400_000L).toString()).build()
            val events = mutableListOf<String>()
            ctx.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.ALL_DAY),
                null, null, CalendarContract.Instances.BEGIN)?.use { c ->
                while (c.moveToNext() && events.size < 8) {
                    val title = c.getString(0) ?: "(untitled)"
                    events += if (c.getInt(2) == 1) "$title, all day"
                        else "$title at ${SimpleDateFormat("h:mm a", Locale.US).format(Date(c.getLong(1)))}"
                }
            }
            val day = if (tomorrow) "tomorrow" else "today"
            return if (events.isEmpty()) "Nothing on your calendar $day." else "$day you have: ${events.joinToString("; ")}."
        }
        val add = Regex("^(?:add|create|schedule|put) (?:a |an )?(meeting|event|appointment|call)(?: called| named| for| about)? ?(.*)$").find(t) ?: return null
        val w = parseWhen(add.groupValues[2])
        val title = cleanTask((w?.second ?: add.groupValues[2]).replace(Regex("\\b(on my calendar|to my calendar|to the calendar)\\b"), ""))
            .ifEmpty { add.groupValues[1].replaceFirstChar { it.uppercase() } }
        val begin = w?.first?.at ?: (System.currentTimeMillis() + 3_600_000L)
        val ok = start(ctx, Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title.replaceFirstChar { it.uppercase() })
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, begin + 3_600_000L))
        return if (ok) "Calendar is open with $title ${describe(begin)}. Tap save to add it." else "I couldn't open the calendar."
    }

    // ---------------------------------------------------------------- contacts

    private fun contacts(ctx: Context, t: String): String? {
        Regex("^(?:call|dial|phone|ring) (.+)$").find(t)?.let {
            val c = findContact(ctx, it.groupValues[1]) ?: return if (!can(ctx, Manifest.permission.READ_CONTACTS))
                "I need contacts access. Type 'access' to grant it." else "I couldn't find ${it.groupValues[1]} in your contacts."
            start(ctx, Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(c.second)}")))
            return "Ready to call ${c.first}. Tap the call button."
        }
        Regex("^what(?:'s| is) (.+?)(?:'s|s)? (?:phone )?number$").find(t)?.let {
            val c = findContact(ctx, it.groupValues[1]) ?: return "I couldn't find ${it.groupValues[1]} in your contacts."
            return "${c.first}: ${c.second}."
        }
        return null
    }

    private fun findContact(ctx: Context, name: String): Pair<String, String>? {
        if (!can(ctx, Manifest.permission.READ_CONTACTS)) return null
        val n = name.removePrefix("my ").trim()
        val found = mutableListOf<Pair<String, String>>()
        ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$n%"), null)?.use { c ->
            while (c.moveToNext()) found += (c.getString(0) ?: "") to (c.getString(1) ?: "")
        }
        return found.firstOrNull { it.first.equals(n, true) }
            ?: found.firstOrNull { it.first.lowercase().startsWith(n) }
            ?: found.firstOrNull()
    }

    // ---------------------------------------------------------------- notifications

    private fun notifications(ctx: Context, t: String): String? {
        val m = Regex("^(?:read|check|what are|show|any) ?(?:me )?(?:my )?(?:new |recent |latest )?(notifications|messages|texts|emails|alerts)(?: from (.+))?$|^(?:did|has) (?:anyone|anybody) (?:message|text|email)(?:ed)? me$|^what did i miss$").find(t)
            ?: return null
        if (!GhostNotifications.enabled(ctx)) return "I need notification access to read those. Type 'access' to turn it on."
        val from = m.groupValues.getOrNull(2).orEmpty()
        val kind = m.groupValues.getOrNull(1).orEmpty()
        var list = GhostNotifications.recent()
        if (kind == "emails") list = list.filter { it.pkg.contains("gm") || it.pkg.contains("mail") || it.pkg.contains("outlook") }
        if (kind == "messages" || kind == "texts") list = list.filter { GhostNotifications.isMessaging(it.pkg) }
        if (from.isNotEmpty()) list = list.filter { it.title.contains(from, true) || it.app.contains(from, true) }
        if (list.isEmpty()) return "Nothing new${if (from.isNotEmpty()) " from $from" else ""}."
        val top = list.take(5)
        return "${list.size} new. " + top.joinToString(" ") { "${it.app}: ${it.title}${if (it.text.isNotEmpty()) " says ${it.text.take(120)}" else ""}." }
    }

    // ---------------------------------------------------------------- Wansview camera

    fun cameraPackage(ctx: Context): String? = ctx.packageManager
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .firstOrNull { it.activityInfo.packageName.contains("wansview", true) || it.loadLabel(ctx.packageManager).toString().contains("wansview", true) }
        ?.activityInfo?.packageName

    private fun camera(ctx: Context, t: String): String? {
        if (Regex("^(?:any )?(?:camera|motion) (?:alerts|events|notifications)$|^(?:did|has) the camera (?:see|detect) anything$|^any motion$").matches(t)) {
            val alerts = GhostNotifications.cameraLog()
            if (alerts.isEmpty()) return if (GhostNotifications.enabled(ctx)) "No camera alerts since I started watching."
                else "I need notification access to see camera alerts. Type 'access' to turn it on."
            return "${alerts.size} camera alert${if (alerts.size == 1) "" else "s"}. Latest: " +
                alerts.take(3).joinToString("; ") { "${it.title} ${it.text} ${describe(it.time).replace("at ", "at ")}".trim() } + "."
        }
        if (!Regex("^(?:show|check|view|watch)(?: me)? (?:the |my )?(?:house |home |security |wansview )?(?:camera|cam|feed|camera feed|live view)$|^open (?:the |my )?(?:house|home|security|wansview) (?:camera|cam)$|^(?:open )?wansview$").matches(t)) return null
        val pkg = cameraPackage(ctx) ?: return "The Wansview app isn't installed."
        start(ctx, ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return "I couldn't open Wansview.")
        return "Opening the camera."
    }

    // ---------------------------------------------------------------- helpers

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun can(ctx: Context, p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun installed(ctx: Context, pkg: String) =
        try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (e: PackageManager.NameNotFoundException) { false }

    private fun start(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true
    } catch (e: ActivityNotFoundException) { false } catch (e: SecurityException) { false }
}

/** GHOST's own reminders: stored in prefs, fired by an exact alarm, spoken out loud and notified. */
object Reminders {
    class Item(val id: Int, val at: Long, val text: String)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)

    fun list(ctx: Context): List<Item> {
        val a = JSONArray(prefs(ctx).getString("reminders", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { Item(it.getInt("id"), it.getLong("at"), it.getString("text")) }.sortedBy { it.at }
    }

    private fun save(ctx: Context, items: List<Item>) {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("id", it.id).put("at", it.at).put("text", it.text)) }
        prefs(ctx).edit().putString("reminders", a.toString()).apply()
    }

    fun add(ctx: Context, at: Long, text: String): Item {
        val id = (prefs(ctx).getInt("reminderSeq", 0) + 1).also { prefs(ctx).edit().putInt("reminderSeq", it).apply() }
        val item = Item(id, at, text)
        save(ctx, list(ctx) + item)
        schedule(ctx, item)
        return item
    }

    fun remove(ctx: Context, id: Int) {
        save(ctx, list(ctx).filterNot { it.id == id })
        ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, id, ""))
    }

    fun clear(ctx: Context): Int {
        val all = list(ctx)
        all.forEach { remove(ctx, it.id) }
        return all.size
    }

    fun cancelMatching(ctx: Context, words: String): Item? {
        val hit = list(ctx).firstOrNull { it.text.contains(words, true) || words.contains(it.text, true) } ?: return null
        remove(ctx, hit.id)
        return hit
    }

    /** Re-arms every stored reminder (after a reboot or app update). Fires overdue ones now. */
    fun rescheduleAll(ctx: Context) = list(ctx).forEach { schedule(ctx, it) }

    private fun pending(ctx: Context, id: Int, text: String) = PendingIntent.getBroadcast(
        ctx, id, Intent(ctx, ReminderReceiver::class.java).putExtra("id", id).putExtra("text", text),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun schedule(ctx: Context, item: Item) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val at = maxOf(item.at, System.currentTimeMillis() + 2_000L)
        val pi = pending(ctx, item.id, item.text)
        val show = PendingIntent.getActivity(ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        try {
            if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}
