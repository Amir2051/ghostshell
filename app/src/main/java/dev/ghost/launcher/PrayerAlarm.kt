package dev.ghost.launcher

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.*

/**
 * Prayer wake-ups. Muslim Pro's prayer alerts are the main trigger (it knows your exact times and
 * settings). As a backup, MIYA works the times out herself from the tablet's location and, a few
 * minutes after each one, starts the wake-up if Muslim Pro's alert never came.
 */
object PrayerAlarm {
    const val ACTION = "dev.ghost.launcher.PRAYER"
    const val MUSLIM_PRO = "com.bitsmedia.android.muslimpro"
    val NAMES = listOf("Fajr", "Dhuhr", "Asr", "Maghrib", "Isha")

    /** Backup alarm goes off this long after the calculated time, so Muslim Pro gets first go. */
    private const val BACKUP_DELAY = 4 * 60_000L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("prayerWake", true)

    /** Which prayers wake you (all five by default). */
    fun wakeFor(ctx: Context): Set<String> =
        prefs(ctx).getString("prayerWakeFor", NAMES.joinToString(","))!!.split(",").map { it.trim() }.filter { it in NAMES }.toSet()

    fun setWakeFor(ctx: Context, names: Set<String>) =
        prefs(ctx).edit().putString("prayerWakeFor", NAMES.filter { it in names }.joinToString(",")).apply()

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("prayerWake", on).apply()
        if (on) armNext(ctx) else cancel(ctx)
    }

    /** Recognises a prayer alert from Muslim Pro and returns the prayer's name, or null. */
    fun prayerIn(title: String, text: String): String? {
        val s = "$title $text".lowercase()
        // Pre-prayer reminders ("15 minutes until Asr") aren't the prayer itself.
        if (Regex("\\b(minutes?|mins?|until|before|left|remaining|tomorrow|next|upcoming|in \\d)\\b").containsMatchIn(s)) return null
        return when {
            Regex("\\b(fajr|subuh|subh|fajar)\\b").containsMatchIn(s) -> "Fajr"
            Regex("\\b(dhuhr|zuhr|zohr|duhr|dhuhur|zuhur|jumu'?ah)\\b").containsMatchIn(s) -> "Dhuhr"
            Regex("\\b(asr|asar)\\b").containsMatchIn(s) -> "Asr"
            Regex("\\b(maghrib|magrib)\\b").containsMatchIn(s) -> "Maghrib"
            Regex("\\b(isha|ishaa|isya)\\b").containsMatchIn(s) -> "Isha"
            else -> null
        }
    }

    /** Called for every Muslim Pro notification. */
    fun onMuslimPro(ctx: Context, title: String, text: String) {
        if (!enabled(ctx)) return
        val name = prayerIn(title, text) ?: return
        // Only near that prayer's time (stops a "next prayer" status note from waking you early).
        val at = times(ctx)?.firstOrNull { it.first == name }?.second
        if (at != null && abs(System.currentTimeMillis() - at) > 25 * 60_000L) return
        trigger(ctx, name, "Muslim Pro")
    }

    /** Called by the backup alarm. Skips if Muslim Pro already started this prayer's wake-up. */
    fun onBackup(ctx: Context, name: String) {
        armNext(ctx)
        if (!enabled(ctx)) return
        trigger(ctx, name, "backup")
    }

    private fun trigger(ctx: Context, name: String, from: String) {
        val p = prefs(ctx)
        val key = "prayerDone_$name"
        // One wake-up per prayer: ignore repeats within 40 minutes (Muslim Pro + backup, re-posts).
        if (System.currentTimeMillis() - p.getLong(key, 0L) < 40 * 60_000L) return
        p.edit().putLong(key, System.currentTimeMillis()).apply()
        if (name !in wakeFor(ctx)) {
            GhostService.say("It's time for $name.", important = true)
            return
        }
        GhostBrain.ui?.onStart("prayer", "$name ($from)", true)
        GhostService.wakeUp(ctx, name)
    }

    // ---------- backup times ----------

    data class Method(val label: String, val fajr: Double, val isha: Double, val ishaMinutes: Int = 0)

    val METHODS = mapOf(
        "isna" to Method("ISNA (North America)", 15.0, 15.0),
        "mwl" to Method("Muslim World League", 18.0, 17.0),
        "egypt" to Method("Egyptian Authority", 19.5, 17.5),
        "makkah" to Method("Umm al-Qura, Makkah", 18.5, 0.0, 90),
        "karachi" to Method("Karachi", 18.0, 18.0),
    )

    fun method(ctx: Context) = METHODS[prefs(ctx).getString("prayerMethod", "isna")] ?: METHODS.getValue("isna")
    fun hanafi(ctx: Context) = prefs(ctx).getBoolean("prayerHanafi", false)

    /** Last known tablet location, remembered so the backup still works when location is off. */
    fun location(ctx: Context): Pair<Double, Double>? {
        val p = prefs(ctx)
        try {
            val lm = ctx.getSystemService(LocationManager::class.java)
            val loc = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            if (loc != null) {
                p.edit().putFloat("prayerLat", loc.latitude.toFloat()).putFloat("prayerLng", loc.longitude.toFloat()).apply()
                return loc.latitude to loc.longitude
            }
        } catch (_: Exception) {}
        if (!p.contains("prayerLat")) return null
        return p.getFloat("prayerLat", 0f).toDouble() to p.getFloat("prayerLng", 0f).toDouble()
    }

    /** Today's five times (epoch ms) for the given day, or null without a location. */
    fun times(ctx: Context, day: Calendar = Calendar.getInstance()): List<Pair<String, Long>>? {
        val (lat, lng) = location(ctx) ?: return null
        return compute(lat, lng, day, method(ctx), hanafi(ctx))
    }

    fun compute(lat: Double, lng: Double, day: Calendar, m: Method, hanafi: Boolean): List<Pair<String, Long>> {
        val y = day.get(Calendar.YEAR); val mo = day.get(Calendar.MONTH) + 1; val d = day.get(Calendar.DAY_OF_MONTH)
        val tz = day.timeZone.getOffset(day.timeInMillis) / 3_600_000.0
        val jd = julian(y, mo, d) - lng / (15 * 24.0)
        val (decl, eqt) = sun(jd + 0.5)
        val noon = fix24(12 - eqt) + tz - lng / 15
        fun t(angle: Double): Double {
            val v = (-sin(rad(angle)) - sin(rad(decl)) * sin(rad(lat))) / (cos(rad(decl)) * cos(rad(lat)))
            return deg(acos(v.coerceIn(-1.0, 1.0))) / 15
        }
        val asrArg = atan(1 / ((if (hanafi) 2.0 else 1.0) + tan(rad(abs(lat - decl)))))
        val asrV = (sin(asrArg) - sin(rad(decl)) * sin(rad(lat))) / (cos(rad(decl)) * cos(rad(lat)))
        val asr = noon + deg(acos(asrV.coerceIn(-1.0, 1.0))) / 15
        val maghrib = noon + t(0.833)
        val isha = if (m.ishaMinutes > 0) maghrib + m.ishaMinutes / 60.0 else noon + t(m.isha)
        val hours = listOf(noon - t(m.fajr), noon + 1 / 60.0, asr, maghrib, isha)
        val base = (day.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return NAMES.zip(hours.map { base + (it * 3_600_000).roundToLong() })
    }

    private fun rad(x: Double) = x * PI / 180
    private fun deg(x: Double) = x * 180 / PI
    private fun fix24(h: Double) = ((h % 24) + 24) % 24
    private fun fix360(a: Double) = ((a % 360) + 360) % 360

    private fun julian(y0: Int, m0: Int, d: Int): Double {
        var y = y0; var m = m0
        if (m <= 2) { y -= 1; m += 12 }
        val a = floor(y / 100.0); val b = 2 - a + floor(a / 4)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + d + b - 1524.5
    }

    /** Sun declination (degrees) and equation of time (hours) for a Julian date. */
    private fun sun(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fix360(357.529 + 0.98560028 * d)
        val q = fix360(280.459 + 0.98564736 * d)
        val l = fix360(q + 1.915 * sin(rad(g)) + 0.020 * sin(rad(2 * g)))
        val e = 23.439 - 0.00000036 * d
        val ra = fix24(deg(atan2(cos(rad(e)) * sin(rad(l)), cos(rad(l)))) / 15)
        val decl = deg(asin(sin(rad(e)) * sin(rad(l))))
        return decl to (q / 15 - ra)
    }

    // ---------- scheduling ----------

    private fun pending(ctx: Context, name: String) = PendingIntent.getBroadcast(
        ctx, 7700, Intent(ctx, ReminderReceiver::class.java).setAction(ACTION).putExtra("prayer", name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** The next prayer still to come: (name, time). */
    fun next(ctx: Context): Pair<String, Long>? {
        val now = System.currentTimeMillis()
        val today = times(ctx) ?: return null
        today.firstOrNull { it.second + BACKUP_DELAY > now }?.let { return it }
        val tomorrow = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, 1) }
        return times(ctx, tomorrow)?.first()
    }

    fun armNext(ctx: Context) {
        if (!enabled(ctx)) return
        val (name, at) = next(ctx) ?: return
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = pending(ctx, name)
        val fire = maxOf(at + BACKUP_DELAY, System.currentTimeMillis() + 5_000L)
        try {
            if (android.os.Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fire, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fire, pi)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fire, pi)
        }
    }

    fun cancel(ctx: Context) = ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx, ""))

    fun describe(ctx: Context): String {
        val t = times(ctx) ?: return "I don't know where the tablet is yet, so I can't work out prayer times. Turn on location once."
        val fmt = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
        val wf = wakeFor(ctx)
        return "Prayer times today (${method(ctx).label}, my backup estimate; Muslim Pro's alerts come first): " +
            t.joinToString(", ") { "${it.first} ${fmt.format(it.second)}" + if (it.first in wf) "" else " (no wake-up)" } +
            if (enabled(ctx)) "." else ". Prayer wake-ups are off."
    }
}
