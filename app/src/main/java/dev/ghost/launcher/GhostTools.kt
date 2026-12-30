package dev.ghost.launcher

import android.app.ActivityManager
import android.app.SearchManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.service.notification.NotificationListenerService
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Tools the AI (MIYA on the tablet, GHOST on the PC) can call by itself. Each returns a short
 * plain-text result that goes back to the model. Memory and notes stay on the tablet; web,
 * weather and page lookups are fetched by the PC relay.
 */
object GhostTools {

    /** Compact tool list for the system prompt: short, because the tablet reads it on every load. */
    const val PROMPT =
        "\n\nTOOLS. To use one, reply with ONLY this and nothing else:\n" +
            "<tool_call>{\"name\": \"TOOL\", \"arguments\": {...}}</tool_call>\n" +
            "You then get a <tool_response>; use it to answer. One tool per reply. Never invent tool results. " +
            "Use a tool whenever the user asks you to do something on the tablet or needs live info.\n" +
            "act {\"cmd\"}: run a phone command written in plain English, e.g. \"remind me at 5pm to call mom\", " +
            "\"set an alarm for 7am\", \"set a timer for 10 minutes\", \"text Sam on whatsapp saying hi\", " +
            "\"pause music\", \"next song\", \"what's on my calendar today\", \"add a meeting tomorrow at 3\", " +
            "\"call mom\", \"read my notifications\", \"mute alerts for 2 hours\", \"show camera\", \"lock the tablet\"\n" +
            "open {\"app\", \"query\"}: open an app; with query, search inside it (YouTube, Maps, Play Store, Spotify, browser)\n" +
            "browse {\"q\" or \"url\"}: show a web search or page on screen\n" +
            "location {\"op\": \"where|near|directions|map\", \"what\"}: where the user is; places near them (what = a kind of " +
            "place or food: pizza, cafe, pharmacy, supermarket, atm, gas station, hospital, hotel, park); directions or a map in Maps\n" +
            "messages {\"kind\": \"chat|email|all\", \"from\", \"count\"}: recent chats (WhatsApp, SMS, Telegram…) and emails from notifications\n" +
            "mail {\"from\", \"count\", \"unread\"}: read the email inbox\n" +
            "device {}: battery, storage, memory, network, volume, brightness, do not disturb, time\n" +
            "set {\"what\": \"flashlight|brightness|volume|dnd\", \"value\": \"on|off|0-100\"}\n" +
            "settings {\"page\": \"wifi|bluetooth|display|sound|battery|apps|notifications|location|internet\"}\n" +
            "memory {\"op\": \"remember|recall|forget|list\", \"text\"}: long-term facts about the user\n" +
            "note {\"op\": \"add|list|done|clear\", \"list\": \"notes|todo\", \"text\"}\n" +
            "web {\"q\"}: search the internet\n" +
            "news {\"q\"}: latest news on a topic\n" +
            "images {\"q\"} / videos {\"q\"}: search pictures or videos and put them on screen (always call it when asked to see some)\n" +
            "weather {\"place\"}: weather now and the next days\n" +
            "briefing {\"at\"}: morning briefing (weather, calendar, reminders, to-dos, news); with at=\"7:30\" or \"off\" it is spoken daily\n" +
            "routine {\"op\": \"run|add|list|delete\", \"name\", \"steps\"}: run several steps at once (goodnight, good morning, focus, movie, or the user's own; steps separated by ;)\n" +
            "reply {\"to\", \"text\", \"app\"}: answer a chat that notified the user; it asks for confirmation, then call reply {\"confirm\": true} only after the user says yes\n" +
            "translate {\"text\", \"to\", \"last\": true}: translate text, or the latest chat/email with last\n" +
            "calc {\"expr\"}: maths and percentages\n" +
            "convert {\"amount\", \"from\", \"to\"}: units (km, mi, kg, lb, °C, °F, l, gal…) and currencies at today's rates\n" +
            "read_text {\"camera\": \"back|front\"}: read a letter, label or sign held up to the camera\n" +
            "play {\"query\", \"app\"}: play a song, artist, album or playlist (Spotify or YouTube Music)\n" +
            "aegis {\"op\": \"status|start|tasks|task|approvals|report|new|kill\", \"task\", \"objective\"}: the user's AegisGraph " +
            "security investigation system on the PC. new and kill ask for a yes first, then call again with \"confirm\": true. " +
            "Approving actions and confirming scope are done only in the AegisGraph console\n" +
            "fun {\"kind\": \"trivia|joke|story|word\", \"topic\"}: a quiz question (keep the answer secret until they guess), a joke, a bedtime story, word of the day\n" +
            "page {\"url\"}: read a web page\n" +
            "look {\"camera\": \"front|back\", \"question\"}: take a photo and see it; front faces the user. " +
            "Also names people the user enrolled.\n" +
            "RULES: You do NOT know the battery, storage, network, weather, news, the user's calendar, notes or " +
            "memories unless a tool tells you. Never guess them: call the tool first. If the user asks you to " +
            "do something, call the tool instead of saying you did it. When the user tells you a fact about " +
            "themselves to keep, save it with memory.\n" +
            "EXAMPLES:\n" +
            "user: how much battery do I have\nassistant: <tool_call>{\"name\": \"device\", \"arguments\": {}}</tool_call>\n" +
            "user: wake me at 6:30\nassistant: <tool_call>{\"name\": \"act\", \"arguments\": {\"cmd\": \"set an alarm for 6:30am\"}}</tool_call>\n" +
            "user: turn on the torch\nassistant: <tool_call>{\"name\": \"set\", \"arguments\": {\"what\": \"flashlight\", \"value\": \"on\"}}</tool_call>\n" +
            "user: remember my wifi password is on the fridge\nassistant: <tool_call>{\"name\": \"memory\", \"arguments\": {\"op\": \"remember\", \"text\": \"wifi password is on the fridge\"}}</tool_call>\n" +
            "user: who is in front of me\nassistant: <tool_call>{\"name\": \"look\", \"arguments\": {\"camera\": \"front\", \"question\": \"who is there\"}}</tool_call>\n" +
            "user: is it going to rain in Paris\nassistant: <tool_call>{\"name\": \"weather\", \"arguments\": {\"place\": \"Paris\"}}</tool_call>\n" +
            "user: find a pharmacy near me\nassistant: <tool_call>{\"name\": \"location\", \"arguments\": {\"op\": \"near\", \"what\": \"pharmacy\"}}</tool_call>\n" +
            "user: any new whatsapp messages\nassistant: <tool_call>{\"name\": \"messages\", \"arguments\": {\"kind\": \"chat\", \"from\": \"whatsapp\"}}</tool_call>\n" +
            "user: show me pictures of red pandas\nassistant: <tool_call>{\"name\": \"images\", \"arguments\": {\"q\": \"red pandas\"}}</tool_call>\n" +
            "user: show me videos of baby otters\nassistant: <tool_call>{\"name\": \"videos\", \"arguments\": {\"q\": \"baby otters\"}}</tool_call>\n" +
            "user: good morning\nassistant: <tool_call>{\"name\": \"briefing\", \"arguments\": {}}</tool_call>\n" +
            "user: goodnight miya\nassistant: <tool_call>{\"name\": \"routine\", \"arguments\": {\"op\": \"run\", \"name\": \"goodnight\"}}</tool_call>\n" +
            "user: reply to Sam saying on my way\nassistant: <tool_call>{\"name\": \"reply\", \"arguments\": {\"to\": \"Sam\", \"text\": \"On my way\"}}</tool_call>\n" +
            "user: how much is 50 dollars in euros\nassistant: <tool_call>{\"name\": \"convert\", \"arguments\": {\"amount\": 50, \"from\": \"USD\", \"to\": \"EUR\"}}</tool_call>\n" +
            "user: what's aegis doing\nassistant: <tool_call>{\"name\": \"aegis\", \"arguments\": {\"op\": \"status\"}}</tool_call>\n" +
            "user: read me the latest aegis report\nassistant: <tool_call>{\"name\": \"aegis\", \"arguments\": {\"op\": \"report\", \"task\": \"latest\"}}</tool_call>\n" +
            "user: quiz me on history\nassistant: <tool_call>{\"name\": \"fun\", \"arguments\": {\"kind\": \"trivia\", \"topic\": \"history\"}}</tool_call>\n" +
            "user: play Daft Punk\nassistant: <tool_call>{\"name\": \"play\", \"arguments\": {\"query\": \"Daft Punk\"}}</tool_call>\n" +
            "user: play lofi music on youtube\nassistant: <tool_call>{\"name\": \"open\", \"arguments\": {\"app\": \"youtube\", \"query\": \"lofi music\"}}</tool_call>"

    class Call(val name: String, val args: JSONObject)

    private val main = Handler(Looper.getMainLooper())
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ghost", Context.MODE_PRIVATE)

    /** Finds a tool call in model output: Qwen's <tool_call>…</tool_call>, <tool>…</tool>, or bare JSON. */
    fun parse(text: String): Call? {
        val body = Regex("(?s)<tool(?:_call)?>\\s*(.*?)\\s*(?:</tool(?:_call)?>|$)").find(text)?.groupValues?.get(1)
            ?: text.trim().takeIf { it.startsWith("{\"name\"") }
            ?: return null
        val s = body.indexOf('{'); val e = body.lastIndexOf('}')
        if (s < 0 || e <= s) return null
        return try {
            val o = JSONObject(body.substring(s, e + 1))
            val name = o.optString("name").trim().lowercase(Locale.US)
            if (name.isEmpty()) null
            else Call(name, o.optJSONObject("arguments") ?: o.optJSONObject("args") ?: o.optJSONObject("parameters") ?: JSONObject())
        } catch (e: Exception) { null }
    }

    /** Removes any tool-call markup from a final answer. */
    fun stripCalls(text: String) = text.replace(Regex("(?s)<tool(?:_call|_response)?>.*?(</tool(?:_call|_response)?>|$)"), "")
        .replace(Regex("(?s)<think>.*?</think>"), "").trim()

    /** Short description for the terminal, e.g. `weather Paris`. */
    fun describe(c: Call): String {
        val v = c.args.keys().asSequence().map { c.args.optString(it) }.filter { it.isNotBlank() }.joinToString(" · ")
        return if (v.isEmpty()) c.name else "${c.name} $v"
    }

    /** Runs a tool. Blocking: call from a background thread. [local] keeps results short for the tablet model. */
    fun run(ctx: Context, c: Call, local: Boolean): String = try {
        val a = c.args
        fun arg(vararg k: String) = k.firstNotNullOfOrNull { a.optString(it).trim().takeIf { s -> s.isNotEmpty() } }.orEmpty()
        val r = when (c.name) {
            "act", "action", "command" -> onMain { GhostActions.handle(ctx, arg("cmd", "command", "text")) }
                ?: "That command isn't supported. Supported: reminders, alarms, timers, messages, media, calendar, calls, notifications, alert muting, camera, lock."
            "open", "open_app", "launch" -> onMain { openApp(ctx, arg("app", "name"), arg("query", "q", "search")) }
            "browse", "show_web", "open_url" -> onMain { browse(ctx, arg("url"), arg("q", "query")) }
            "location", "where", "places", "near", "directions", "navigate", "map" ->
                location(ctx, arg("op").ifEmpty { c.name }, arg("what", "to", "place", "query", "q"), if (local) 1100 else 2500)
            "messages", "chats", "notifications", "read_messages" ->
                messages(ctx, arg("kind").ifEmpty { "all" }, arg("from", "app", "who"), a.optInt("count", 5), if (local) 1100 else 3000)
            "mail", "email", "emails", "inbox" -> mail(ctx, a, if (local) 1100 else 3000)
            "device", "status", "device_status" -> device(ctx)
            "set", "control" -> onMain { set(ctx, arg("what", "setting"), arg("value", "state")) }
            "settings", "open_settings" -> onMain { settings(ctx, arg("page", "name")) }
            "memory", "remember", "recall" -> memory(ctx, if (c.name == "memory") arg("op") else c.name, arg("text", "fact", "query"))
            "note", "notes", "todo" -> note(ctx, arg("op").ifEmpty { "add" }, arg("list").ifEmpty { if (c.name == "todo") "todo" else "notes" }, arg("text", "item"))
            "weather" -> {
                if (arg("place", "city", "location").isEmpty()) here(ctx)?.let { a.put("place", it.city) }
                remote(ctx, c.name, a, if (local) 1100 else 3000)
            }
            "web", "search", "web_search", "page", "read_page", "news" -> remote(ctx, c.name, a, if (local) 1100 else 3000)
            "images", "image", "pictures", "photos", "videos", "video" ->
                mediaSearch(ctx, if (c.name.startsWith("vid")) "videos" else "images", arg("q", "query", "what"), if (local) 900 else 2000)
            "briefing", "morning_briefing", "brief" ->
                if (arg("at", "time").isNotEmpty()) GhostSkills.scheduleBriefing(ctx, arg("at", "time")) else GhostSkills.briefing(ctx, if (local) 1100 else 2500)
            "routine", "routines", "run_routine" ->
                GhostSkills.routine(ctx, arg("op", "action").ifEmpty { if (arg("steps").isNotEmpty()) "add" else if (arg("name").isNotEmpty()) "run" else "list" },
                    arg("name", "routine"), arg("steps"), if (local) 1100 else 2500)
            "reply", "reply_chat", "respond" -> GhostSkills.reply(ctx, arg("to", "who", "name"), arg("text", "message"), arg("app"),
                a.optBoolean("confirm", false) || arg("confirm").equals("yes", true))
            "cancel_reply" -> { GhostSkills.cancelReply(); "Cancelled; nothing was sent." }
            "translate", "translation" -> GhostSkills.translate(arg("text"), arg("to", "language", "lang"), a.optBoolean("last", false))
            "calc", "calculate", "math", "maths" -> GhostSkills.calc(arg("expr", "expression", "q"))
            "convert", "conversion", "currency", "units" -> GhostTools.relay(ctx, JSONObject().put("name", "convert")
                .put("amount", a.optDouble("amount", 1.0)).put("from", arg("from")).put("to", arg("to")).put("max", 600))
            "read_text", "read", "ocr", "scan" -> GhostSkills.readText(ctx, arg("camera").contains("front", true))
            "play", "music", "play_music" -> GhostSkills.music(ctx, arg("query", "q", "song", "artist"), arg("app"))
            "aegis", "aegisgraph", "aegis_graph", "defense", "investigation" -> aegis(ctx, a)
            "fun", "trivia", "joke", "story", "word", "quiz" ->
                GhostSkills.funStuff(ctx, arg("kind", "type").ifEmpty { c.name }, arg("topic", "about", "q"), if (local) 900 else 2000)
            "look", "camera", "see", "vision" -> look(ctx, !arg("camera").contains("back", true), arg("question", "q"))
            else -> "Unknown tool '${c.name}'."
        }
        r.toString()
    } catch (e: Exception) {
        "Tool failed: ${e.message ?: e.javaClass.simpleName}"
    }

    internal fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var out: T? = null
        var err: Throwable? = null
        val done = CountDownLatch(1)
        main.post { try { out = block() } catch (t: Throwable) { err = t } finally { done.countDown() } }
        done.await(10, TimeUnit.SECONDS)
        err?.let { throw it }
        return out
    }

    // ------------------------------------------------------------------ apps & settings

    internal fun openApp(ctx: Context, name: String, query: String = ""): String {
        if (name.isBlank()) return if (query.isNotBlank()) browse(ctx, "", query) else "Which app?"
        if (query.isNotBlank()) searchIn(ctx, name, query)?.let { return it }
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { it.activityInfo.packageName != ctx.packageName }
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val n = name.lowercase(Locale.US).removePrefix("the ").removeSuffix(" app").trim()
        val hit = apps.firstOrNull { it.first.equals(n, true) }
            ?: apps.firstOrNull { it.first.lowercase(Locale.US).startsWith(n) }
            ?: apps.firstOrNull { it.first.lowercase(Locale.US).contains(n) }
            ?: apps.firstOrNull { it.second.contains(n.replace(" ", ""), true) }
            ?: return "No app called '$name' is installed."
        val i = pm.getLaunchIntentForPackage(hit.second)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return "${hit.first} can't be opened."
        ctx.startActivity(i)
        return "Opened ${hit.first}."
    }

    /** Opens a search inside a known app. Null if the app isn't one we know how to search. */
    private fun searchIn(ctx: Context, app: String, q: String): String? {
        val n = app.lowercase(Locale.US)
        val enc = Uri.encode(q)
        val pm = ctx.packageManager
        fun installed(p: String) = pm.getLaunchIntentForPackage(p) != null
        val (intent, label) = when {
            "youtube" in n -> Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$enc")).apply {
                if (installed("com.google.android.youtube")) setPackage("com.google.android.youtube")
            } to "YouTube"
            "map" in n -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$enc")) to "Maps"
            "play" in n || "store" in n -> Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$enc")) to "the Play Store"
            "spotify" in n -> Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:$enc")).setPackage("com.spotify.music")
                .takeIf { installed("com.spotify.music") }?.let { it to "Spotify" } ?: return "Spotify isn't installed."
            "chrome" in n || "browser" in n || "google" in n || "internet" in n || "web" in n -> return browse(ctx, "", q)
            else -> return null
        }
        return try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Searching $label for \"$q\"."
        } catch (e: Exception) { "Couldn't open $label." }
    }

    private fun browse(ctx: Context, url: String, q: String): String {
        val target = when {
            url.startsWith("https://") || url.startsWith("http://") -> url
            url.isNotBlank() && !url.contains(" ") && url.contains(".") -> "https://$url"
            q.isNotBlank() -> "https://www.google.com/search?q=" + Uri.encode(q)
            else -> return "What should I look up?"
        }
        return try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            if (q.isNotBlank() && url.isBlank()) "Showing web results for \"$q\"." else "Opened $target."
        } catch (e: Exception) { "No browser is installed." }
    }

    // ------------------------------------------------------------------ location

    fun locationAllowed(ctx: Context) =
        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    class Here(val lat: Double, val lon: Double, val accuracy: Float, val city: String)

    /** The tablet's current position: a fresh fix if one comes within ~10 s, else the newest known. */
    internal fun here(ctx: Context): Here? {
        if (!locationAllowed(ctx)) return null
        val lm = ctx.getSystemService(LocationManager::class.java)
        val providers = listOf("fused", LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { p -> lm.allProviders.contains(p) && try { lm.isProviderEnabled(p) } catch (e: Exception) { false } }
        if (providers.isEmpty()) return null
        var best: Location? = try {
            providers.mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time }
        } catch (e: SecurityException) { null }
        if (best == null || System.currentTimeMillis() - best.time > 120_000) {
            val got = CountDownLatch(1)
            var fresh: Location? = null
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    lm.getCurrentLocation(providers.first(), null, ctx.mainExecutor) { l -> fresh = l; got.countDown() }
                    got.await(10, TimeUnit.SECONDS)
                }
            } catch (e: SecurityException) {}
            if (fresh != null) best = fresh
        }
        val l = best ?: return null
        val city = try {
            @Suppress("DEPRECATION")
            Geocoder(ctx, Locale.getDefault()).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()
                ?.let { it.locality ?: it.subAdminArea ?: it.adminArea }.orEmpty()
        } catch (e: Exception) { "" }
        return Here(l.latitude, l.longitude, l.accuracy, city)
    }

    private fun location(ctx: Context, op: String, what: String, max: Int): String {
        val o = op.lowercase(Locale.US)
        val wantsPlace = o in listOf("directions", "navigate", "map", "show")
        if (wantsPlace) {
            if (what.isBlank()) return "Where to?"
            val enc = Uri.encode(what)
            val nav = o == "directions" || o == "navigate"
            return onMain {
                val gmaps = ctx.packageManager.getLaunchIntentForPackage("com.google.android.apps.maps") != null
                val i = if (nav && gmaps) Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$enc")).setPackage("com.google.android.apps.maps")
                        else Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$enc"))
                try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); if (nav) "Opened directions to $what." else "Showing $what on the map." }
                catch (e: Exception) { "No maps app is installed." }
            } ?: "Couldn't open Maps."
        }
        if (!locationAllowed(ctx)) return "I don't have location permission. Type 'access' to allow it."
        val h = here(ctx) ?: return "I can't get a location fix. Is location turned on? (I can open location settings.)"
        if (o in listOf("near", "nearby", "find", "places", "search") && what.isNotBlank()) {
            return relay(ctx, JSONObject().put("name", "places").put("lat", h.lat).put("lon", h.lon).put("what", what).put("max", max))
        }
        val addr = relay(ctx, JSONObject().put("name", "reverse").put("lat", h.lat).put("lon", h.lon).put("max", max))
        val where = if (addr.startsWith("Address:")) addr else "Near ${h.city.ifEmpty { "an unknown town" }}."
        return String.format(Locale.US, "%s (%.5f, %.5f, accurate to about %d m)", where, h.lat, h.lon, h.accuracy.toInt())
    }

    // ------------------------------------------------------------------ chats & email

    private fun ago(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60_000
        return when { m < 1 -> "just now"; m < 60 -> "${m}m ago"; m < 1440 -> "${m / 60}h ago"; else -> "yesterday" }
    }

    private fun messages(ctx: Context, kind: String, from: String, count: Int, max: Int): String {
        if (!GhostNotifications.enabled(ctx)) return "I need notification access to read chats and emails. Type 'access' to turn it on."
        val k = kind.lowercase(Locale.US)
        var list = GhostNotifications.history()
        list = when {
            "mail" in k -> list.filter { GhostNotifications.isEmail(it.pkg) }
            "chat" in k || "message" in k || "text" in k || "sms" in k -> list.filter { GhostNotifications.isMessaging(it.pkg) }
            else -> list
        }
        if (from.isNotBlank()) list = list.filter {
            it.title.contains(from, true) || it.app.contains(from, true) || it.pkg.contains(from.replace(" ", ""), true) ||
                it.lines.any { l -> l.startsWith(from, true) }
        }
        if (list.isEmpty()) return "No ${if ("mail" in k) "emails" else if (k == "all") "chats or emails" else "chats"}" +
            "${if (from.isNotBlank()) " from $from" else ""} in the last 24 hours. (I only see what arrives as a notification.)"
        val out = StringBuilder("${list.size} in the last 24 hours, newest first:\n")
        for (n in list.take(count.coerceIn(1, 10))) {
            out.append("- ${n.app} · ${n.title} · ${ago(n.time)}\n")
            if (n.lines.isNotEmpty()) n.lines.forEach { out.append("    $it\n") }
            else if (n.text.isNotBlank()) out.append("    ${n.text.take(400)}\n")
            if (out.length > max) break
        }
        return out.toString().take(max)
    }

    private fun mail(ctx: Context, a: JSONObject, max: Int): String {
        val r = relay(ctx, JSONObject().put("name", "mail").put("max", max)
            .put("from", a.optString("from", a.optString("who"))).put("count", a.optInt("count", 5))
            .put("unread", a.optBoolean("unread", false)))
        if (r != "NOT_CONFIGURED") return r
        return messages(ctx, "email", a.optString("from"), a.optInt("count", 5), max) +
            "\n(Full inbox reading isn't set up on the PC, so these come from email notifications.)"
    }

    private fun mediaSearch(ctx: Context, kind: String, q: String, max: Int): String {
        if (q.isBlank()) return "What should I look for?"
        val raw = relayRaw(ctx, JSONObject().put("name", kind).put("q", q).put("max", max)) ?: return "The PC is unreachable, so I can't search right now."
        val arr = raw.optJSONArray("media")
        val items = (0 until (arr?.length() ?: 0)).map { i ->
            val o = arr!!.getJSONObject(i)
            MediaPanel.Item(o.optString("title"), o.optString("thumb"), o.optString("url"), o.optString("page"), o.optString("kind"))
        }
        if (items.isNotEmpty()) main.post { GhostBrain.ui?.onMedia(kind.dropLast(1), q, items) }
        val r = raw.optString("result", "No result.")
        return if (items.isEmpty()) r else "$r\n(They are on screen now. Tell the user briefly; no other tool is needed.)"
    }

    internal fun relayRaw(ctx: Context, body: JSONObject): JSONObject? {
        if (!Uplink.configured(ctx)) return null
        val conn = try { Uplink.open(ctx, "/tool", 3000) {
            it.readTimeout = 40000; it.requestMethod = "POST"; it.doOutput = true
            it.setRequestProperty("Content-Type", "application/json")
        } } catch (e: Exception) { return null }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode != 200) null else JSONObject(conn.inputStream.bufferedReader().readText())
        } catch (e: Exception) { null } finally { conn.disconnect() }
    }

    /** AegisGraph on the PC: everything is checked and confirmed on the PC side (see server/ghost_aegis.py). */
    fun aegis(ctx: Context, a: JSONObject): String {
        val body = JSONObject().put("name", "aegis").put("max", 2500)
        for (k in listOf("op", "task", "objective")) a.optString(k).takeIf { it.isNotBlank() }?.let { body.put(k, it) }
        if (a.optBoolean("confirm", false) || a.optString("confirm").equals("yes", true)) body.put("confirm", true)
        return relay(ctx, body)
    }

    internal fun relay(ctx: Context, body: JSONObject): String {
        if (!Uplink.configured(ctx)) return "No PC is set up, so I can't look that up."
        val conn = try { Uplink.open(ctx, "/tool", 3000) {
            it.readTimeout = 40000; it.requestMethod = "POST"; it.doOutput = true
            it.setRequestProperty("Content-Type", "application/json")
        } } catch (e: Exception) { return "The PC is unreachable, so I can't look that up right now." }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode != 200) "Lookup failed (HTTP ${conn.responseCode})."
            else JSONObject(conn.inputStream.bufferedReader().readText()).optString("result", "No result.")
        } catch (e: Exception) {
            "The PC is unreachable, so I can't look that up right now."
        } finally { conn.disconnect() }
    }

    private fun settings(ctx: Context, page: String): String {
        val p = page.lowercase(Locale.US)
        val action = when {
            "wifi" in p || "wi-fi" in p -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
            "internet" in p || "network" in p || "data" in p ->
                if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_INTERNET_CONNECTIVITY else Settings.ACTION_WIRELESS_SETTINGS
            "bluetooth" in p -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" in p || "screen" in p || "bright" in p -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" in p || "volume" in p -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
            "battery" in p || "power" in p -> Intent.ACTION_POWER_USAGE_SUMMARY
            "app" in p -> Settings.ACTION_APPLICATION_SETTINGS
            "notif" in p -> "android.settings.NOTIFICATION_SETTINGS"
            "location" in p || "gps" in p -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "storage" in p -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "date" in p || "time" in p -> Settings.ACTION_DATE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Opened ${page.ifBlank { "settings" }} settings."
        } catch (e: Exception) {
            ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "Opened settings."
        }
    }

    // ------------------------------------------------------------------ device status & controls

    internal fun device(ctx: Context): String {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val st = StatFs(Environment.getDataDirectory().path)
        val free = st.availableBytes / 1e9; val total = st.totalBytes / 1e9
        val mi = ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
        val caps = try {
            ctx.getSystemService(ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
        } catch (e: Exception) { null }
        val net = when {
            caps == null -> "offline or unknown"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "connected"
        } + if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) " + VPN" else ""
        val am = ctx.getSystemService(AudioManager::class.java)
        val vol = 100 * am.getStreamVolume(AudioManager.STREAM_MUSIC) / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val bright = try { 100 * Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255 } catch (e: Exception) { -1 }
        val auto = try { Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == 1 } catch (e: Exception) { false }
        val dnd = when (ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> "off"
            NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "on (priority only)"
            NotificationManager.INTERRUPTION_FILTER_NONE -> "on (total silence)"
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> "on (alarms only)"
            else -> "unknown"
        }
        val muted = prefs(ctx).getLong("alertsMutedUntil", 0L).takeIf { it > System.currentTimeMillis() }
        return "Time ${SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.US).format(Date())}. " +
            "Battery $level%${if (charging) ", charging" else ""}. " +
            "Storage ${"%.0f".format(free)} GB free of ${"%.0f".format(total)} GB. " +
            "RAM ${"%.1f".format(mi.availMem / 1e9)} GB free. Network: $net. Media volume $vol%. " +
            (if (bright >= 0) "Brightness $bright%${if (auto) " (auto)" else ""}. " else "") +
            "Do not disturb $dnd." +
            (muted?.let { " GhostShell alerts muted until ${SimpleDateFormat("h:mm a", Locale.US).format(Date(it))}." } ?: "")
    }

    internal fun set(ctx: Context, what: String, value: String): String {
        val w = what.lowercase(Locale.US); val v = value.lowercase(Locale.US).trim()
        val on = v in listOf("on", "true", "enable", "enabled", "yes", "1")
        val off = v in listOf("off", "false", "disable", "disabled", "no", "0")
        val pct = Regex("\\d+").find(v)?.value?.toIntOrNull()?.coerceIn(0, 100)
        return when {
            "flash" in w || "torch" in w -> {
                if (!on && !off) return "Say on or off for the flashlight."
                val cam = ctx.getSystemService(CameraManager::class.java)
                val id = cam.cameraIdList.firstOrNull {
                    cam.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return "This tablet has no flashlight."
                cam.setTorchMode(id, on); "Flashlight ${if (on) "on" else "off"}."
            }
            "bright" in w -> {
                val p = pct ?: when { on -> 100; off -> 10; else -> return "Give brightness as 0 to 100." }
                if (!Settings.System.canWrite(ctx)) return "I need permission to change brightness: the user should type 'access' in GhostShell."
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (p * 255 / 100).coerceIn(1, 255))
                "Brightness set to $p%."
            }
            "vol" in w -> {
                val am = ctx.getSystemService(AudioManager::class.java)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val p = pct ?: when { off -> 0; on -> 50; else -> return "Give volume as 0 to 100." }
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (p * max + 50) / 100, AudioManager.FLAG_SHOW_UI); "Volume set to $p%."
            }
            "dnd" in w || "disturb" in w || "silent" in w -> {
                if (!on && !off) return "Say on or off for do not disturb."
                val l = GhostNotifications.instance ?: return "I need notification access for that: the user should type 'access' in GhostShell."
                l.requestInterruptionFilter(if (on) NotificationListenerService.INTERRUPTION_FILTER_PRIORITY else NotificationListenerService.INTERRUPTION_FILTER_ALL)
                "Do not disturb ${if (on) "on (priority only)" else "off"}."
            }
            else -> "I can set flashlight, brightness, volume or dnd."
        }
    }

    // ------------------------------------------------------------------ memory & notes (tablet only)

    internal fun list(ctx: Context, key: String): MutableList<String> {
        val a = try { JSONArray(prefs(ctx).getString(key, "[]")) } catch (e: Exception) { JSONArray() }
        return MutableList(a.length()) { a.getString(it) }
    }

    private fun save(ctx: Context, key: String, items: List<String>) =
        prefs(ctx).edit().putString(key, JSONArray(items).toString()).apply()

    private fun words(s: String) = s.lowercase(Locale.US).split(Regex("[^a-z0-9]+")).filter { it.length > 2 }.toSet()

    private fun best(items: List<String>, q: String): List<String> {
        val w = words(q)
        if (w.isEmpty()) return emptyList()
        return items.map { it to words(it).intersect(w).size + if (it.contains(q, true)) 3 else 0 }
            .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
    }

    /** Facts MIYA and GHOST keep about the user, newest last. */
    fun memories(ctx: Context): List<String> = list(ctx, "memory")

    fun memory(ctx: Context, op: String, text: String): String {
        val items = list(ctx, "memory")
        return when (op.lowercase(Locale.US)) {
            "remember", "save", "add", "store" -> {
                val t = text.trim().take(200)
                if (t.isEmpty()) return "Nothing to remember."
                items.removeAll { it.equals(t, true) }
                items.add(t)
                while (items.size > 60) items.removeAt(0)
                save(ctx, "memory", items); "Saved to memory: $t"
            }
            "recall", "search", "find", "get" -> best(items, text).take(5).joinToString("\n").ifEmpty {
                if (items.isEmpty()) "Memory is empty." else "Nothing in memory about that."
            }
            "forget", "delete", "remove" -> {
                val hits = items.filter { it.contains(text, true) }.ifEmpty { best(items, text).take(1) }
                if (hits.isEmpty()) return "Nothing matching to forget."
                items.removeAll(hits.toSet()); save(ctx, "memory", items)
                "Forgot: ${hits.joinToString("; ")}"
            }
            else -> items.takeLast(20).joinToString("\n").ifEmpty { "Memory is empty." }
        }
    }

    fun note(ctx: Context, op: String, which: String, text: String): String {
        val key = if (which.lowercase(Locale.US).startsWith("todo") || which.contains("task", true)) "todo" else "notes"
        val label = if (key == "todo") "to-do list" else "notes"
        val items = list(ctx, key)
        return when (op.lowercase(Locale.US)) {
            "add", "save", "new", "create" -> {
                val t = text.trim().take(300)
                if (t.isEmpty()) return "Nothing to add."
                items.add(t); save(ctx, key, items); "Added to $label: $t"
            }
            "done", "remove", "delete", "complete", "check" -> {
                val hit = items.firstOrNull { it.contains(text, true) } ?: best(items, text).firstOrNull()
                    ?: return "Couldn't find that in the $label."
                items.remove(hit); save(ctx, key, items); "Removed from $label: $hit"
            }
            "clear" -> { save(ctx, key, emptyList()); "Cleared the $label (${items.size} items)." }
            else -> if (items.isEmpty()) "The $label is empty."
            else items.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        }
    }

    // ------------------------------------------------------------------ camera vision

    /** Photo → enrolled faces (on the tablet) + scene description (PC vision model). Photo is not stored. */
    fun look(ctx: Context, front: Boolean, question: String): String {
        if (!GhostCamera.allowed(ctx)) return "I need camera permission: the user should type 'access' in GhostShell."
        val photo = GhostCamera.capture(ctx, front)
        val faces = if (FaceId.available(ctx)) try { "People: " + FaceId.describe(FaceId.identify(ctx, photo), photo.width) } catch (e: Exception) { "" } else ""
        val scene = vision(ctx, GhostCamera.jpeg(photo), question)
        photo.recycle()
        return listOf(faces, "Scene: $scene").filter { it.isNotBlank() }.joinToString(" ")
    }

    internal fun vision(ctx: Context, jpeg: ByteArray, question: String): String {
        val conn = try { Uplink.open(ctx, "/vision", 3000) {
            it.readTimeout = 150000; it.requestMethod = "POST"; it.doOutput = true
            it.setRequestProperty("Content-Type", "image/jpeg")
            it.setRequestProperty("X-Question", java.net.URLEncoder.encode(question.take(300), "UTF-8"))
        } } catch (e: Exception) { return "the PC is unreachable, so I can only recognise enrolled faces right now." }
        return try {
            conn.outputStream.use { it.write(jpeg) }
            if (conn.responseCode != 200) "vision failed (HTTP ${conn.responseCode})."
            else JSONObject(conn.inputStream.bufferedReader().readText()).optString("result", "nothing")
        } catch (e: Exception) {
            "the PC is unreachable, so I can only recognise enrolled faces right now."
        } finally { conn.disconnect() }
    }

    // ------------------------------------------------------------------ web (via the PC relay)

    internal fun remote(ctx: Context, name: String, a: JSONObject, max: Int): String {
        val tool = when (name) { "search", "web_search" -> "web"; "read_page" -> "page"; else -> name }
        val body = JSONObject().put("name", tool).put("max", max)
            .put("q", a.optString("q", a.optString("query")))
            .put("place", a.optString("place", a.optString("city", a.optString("location"))))
            .put("url", a.optString("url"))
        val conn = try { Uplink.open(ctx, "/tool", 3000) {
            it.readTimeout = 30000; it.requestMethod = "POST"; it.doOutput = true
            it.setRequestProperty("Content-Type", "application/json")
        } } catch (e: Exception) { return "The PC is unreachable, so I can't go online right now." }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode != 200) "Lookup failed (HTTP ${conn.responseCode})."
            else JSONObject(conn.inputStream.bufferedReader().readText()).optString("result", "No result.")
        } catch (e: Exception) {
            "The PC is unreachable, so I can't go online right now."
        } finally { conn.disconnect() }
    }
}
