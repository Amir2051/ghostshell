package dev.ghost.launcher

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Always-on GHOST: keeps the wake word listening, puts the hacker lock screen up when the
 * screen turns off, and handles voice commands (open apps, or ask the brain and speak the answer).
 */
class GhostService : Service() {

    companion object {
        private const val TAG = "GhostService"
        private const val CHANNEL = "ghost"
        @Volatile var listening = false
            private set
        @Volatile var wakeLabel = ""
            private set
        /** What GHOST is doing right now, for the avatar: off, listening, hearing, thinking, speaking. */
        @Volatile var state = "off"
            private set
        @Volatile private var instance: GhostService? = null

        /** Start listening for a command immediately, without the wake word (avatar tap). */
        fun listenNow(): Boolean {
            val svc = instance ?: return false
            svc.main.post { svc.onWake(1f) }
            return true
        }

        fun start(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, GhostService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "could not start: ${e.message}")
            }
        }

        fun restart(ctx: Context) {
            ctx.stopService(Intent(ctx, GhostService::class.java))
            start(ctx)
        }

        fun wakeDir(ctx: Context) = File(ctx.filesDir, "wake")

        /** Voice ID: checks the speaker against the enrolled voiceprint (lock screen). */
        fun verifyNow(): Boolean {
            val svc = instance ?: return false
            svc.main.post { svc.verifyVoice() }
            return true
        }

        /** Voice ID enrollment: records [samples] clips of the passphrase. */
        fun enroll(samples: Int, progress: (String) -> Unit, done: (Boolean, String) -> Unit): Boolean {
            val svc = instance ?: return false
            svc.main.post { svc.runEnroll(samples, progress, done) }
            return true
        }

        /** Voice ID test from the terminal: records once and reports the score. */
        fun voiceTest(done: (String) -> Unit): Boolean {
            val svc = instance ?: return false
            svc.withMic({ VoiceId.record() }) { clip ->
                val sp = VoiceId.trimSilence(clip)
                done(if (VoiceId.seconds(sp) < 0.8f) "no speech heard" else {
                    val sc = VoiceId.score(svc, VoiceId.embed(svc, sp))
                    "score %.2f (threshold %.2f) → %s".format(sc, VoiceId.threshold(svc), if (sc >= VoiceId.threshold(svc)) "MATCH" else "no match")
                })
            }
            return true
        }

        /** Flash the avatar red for a few seconds (camera alert). */
        fun alert() {
            val svc = instance ?: return
            svc.main.post {
                val prev = state; state = "alert"
                svc.main.postDelayed({ if (state == "alert") state = if (prev == "alert") "listening" else prev }, 6000)
            }
        }

        /** Asks the assistant something and speaks the answer (daily briefing). */
        fun askAloud(text: String): Boolean {
            val svc = instance ?: return false
            svc.main.post {
                state = "thinking"
                GhostBrain.ask(svc, text, voice = true, extra = object : GhostBrain.Listener {
                    override fun onDone(text: String, source: String, tps: Double, voice: Boolean) = svc.speak(text)
                    override fun onError(message: String, voice: Boolean) = svc.speak("Sorry, $message.")
                })
            }
            return true
        }

        /** The prayer MIYA is waking you for right now, or null. */
        @Volatile var wakingFor: String? = null
            private set

        /** Starts a prayer wake-up: speaks, listens, repeats until you say "I'm up". */
        fun wakeUp(ctx: Context, prayer: String) {
            val svc = instance
            if (svc != null) { svc.main.post { svc.startWakeUp(prayer) }; return }
            start(ctx)
            Handler(Looper.getMainLooper()).postDelayed({ instance?.let { s -> s.main.post { s.startWakeUp(prayer) } } }, 4000)
        }

        /** Ends the wake-up (the "I'm up" button). */
        fun wakeDismiss(): Boolean {
            val svc = instance ?: return false
            svc.main.post { svc.finishWakeUp(true) }
            return true
        }

        /**
         * Speak text in GHOST's voice (used by the `say` command). [important] alerts (reminders, camera
         * alerts, prayers) play on the alarm channel so they get through Do Not Disturb.
         */
        fun say(text: String, important: Boolean = false): Boolean {
            val svc = instance ?: return false
            svc.main.post { if (important) svc.breakThrough(60_000L); svc.speak(text) }
            return true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("ghost", MODE_PRIVATE) }
    private var wake: WakeWord? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var micRefused = false
    private val beep by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 80) }
    private var player: MediaPlayer? = null

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == Intent.ACTION_SCREEN_OFF && prefs.getBoolean("lockscreen", true)) {
                // Put the lock screen up now so it's already there when the screen wakes.
                if (Settings.canDrawOverlays(c)) LockActivity.show(c)
                else Log.w(TAG, "overlay permission missing; lock screen not shown")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "GHOST", NotificationManager.IMPORTANCE_LOW))
        startAsForeground("starting…")
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_OFF))
        Reminders.rescheduleAll(this)
        val google = "com.google.android.tts"
        val engine = try { packageManager.getPackageInfo(google, 0); google } catch (_: Exception) { null }
        tts = TextToSpeech(this, { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            tts?.apply {
                language = Locale.US
                // Backup voice for when the PC can't be reached: the most natural female English
                // voice installed that works offline, at a normal pitch and pace.
                try {
                    voices?.filter { it.locale.language == "en" && !it.isNetworkConnectionRequired &&
                        !it.features.contains("notInstalled") }
                        ?.sortedWith(compareByDescending<android.speech.tts.Voice> { it.quality }
                            .thenByDescending { it.locale.country == "US" }
                            .thenByDescending { Regex("sfg|tpc|iob|female", RegexOption.IGNORE_CASE).containsMatchIn(it.name) })
                        ?.firstOrNull()?.let { voice = it }
                } catch (e: Exception) { Log.w(TAG, "voice pick failed", e) }
                setPitch(1.0f)
                setSpeechRate(1.0f)
                // The engine only renders audio to a file; we play it ourselves from this
                // foreground service so Android doesn't mute it as background playback.
                setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { main.post { play(speechFile) } }
                    @Deprecated("old api") override fun onError(id: String?) {
                        Log.w(TAG, "tts synthesis failed"); main.post { resumeWake() }
                    }
                })
            }
        }, engine)
        startWake()
        main.postDelayed({ prewarmWakeLines() }, 20_000)
        PrayerAlarm.armNext(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        state = "off"
        unregisterReceiver(screen)
        wake?.close(); wake = null
        listening = false
        recognizer?.destroy()
        tts?.shutdown()
    }

    private fun startAsForeground(status: String) {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("GHOST")
            .setContentText(status)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED &&
            prefs.getBoolean("voice", true)
        val fallback = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        try {
            val cam = (if (GhostCamera.allowed(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                (if (GhostTools.locationAllowed(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
            try {
                startForeground(1, n, if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or cam else fallback)
            } catch (e: Exception) {
                // Camera/location refused on their own: keep the mic at least.
                if (!mic) throw e
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
        } catch (e: Exception) {
            // Android won't grant the mic to a service started from the background; the launcher
            // restarts us with the mic the next time it's on screen.
            Log.w(TAG, "mic foreground refused: ${e.message}")
            startForeground(1, n, fallback)
            micRefused = true
        }
    }

    // ---------- wake word ----------

    private fun startWake() {
        if (!prefs.getBoolean("voice", true)) { startAsForeground("voice off — lock screen active"); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startAsForeground("microphone permission needed"); return
        }
        if (micRefused) { startAsForeground("tap GhostShell to resume listening"); return }
        val dir = wakeDir(this)
        val modelName = prefs.getString("wakeModel", "hey_jarvis_v0.1.onnx")!!
        val model = File(dir, modelName)
        if (!File(dir, "melspectrogram.onnx").exists() || !model.exists()) {
            startAsForeground("wake models missing in ${dir.path}"); return
        }
        try {
            wakeLabel = modelName.substringBefore("_v").substringBefore(".onnx").replace('_', ' ')
            wake = WakeWord(dir, model, prefs.getFloat("wakeThreshold", 0.5f)) { score ->
                main.post { onWake(score) }
            }
            wake?.start()
            listening = true
            state = "listening"
            startAsForeground("listening for \"$wakeLabel\"")
        } catch (e: Exception) {
            Log.e(TAG, "wake init failed", e)
            startAsForeground("wake word failed: ${e.message}")
        }
    }

    private fun resumeWake() {
        if (wakingFor != null && wakeAwaitReply) {
            if (adhanNext) { adhanNext = false; playAdhan(); return }
            wakeAwaitReply = false; listenForWakeReply(); return
        }
        if (wakingFor == null) alarmAudio = false
        if (wake != null && !listening) { wake?.start(); listening = true }
        state = if (listening) "listening" else "idle"
    }

    // ---------- voice ID ----------

    private var failures = 0
    private var lockedOutUntil = 0L

    /** Pauses the wake word, runs [work] off the main thread, then hands the result to [then] on main. */
    private fun <T> withMic(work: () -> T, then: (T) -> Unit) {
        wake?.stop(); listening = false
        state = "hearing"
        beep.startTone(ToneGenerator.TONE_PROP_ACK, 150)
        Thread {
            Thread.sleep(200)
            val r = try { work() } catch (e: Exception) { Log.w(TAG, "mic task failed", e); null }
            main.post {
                state = "thinking"
                try { @Suppress("UNCHECKED_CAST") if (r != null) then(r as T) } catch (e: Exception) { Log.w(TAG, "voice id failed", e) }
                if (state == "thinking") resumeWake()
            }
        }.start()
    }

    private fun verifyVoice() {
        if (!VoiceId.available(this) || !VoiceId.enrolled(this)) { LockActivity.voiceStatus("> voice ID not set up — type 'voiceid enroll' in GhostShell"); resumeWake(); return }
        if (System.currentTimeMillis() < lockedOutUntil) {
            LockActivity.voiceStatus("> voice ID locked out — use fingerprint"); resumeWake(); return
        }
        LockActivity.voiceStatus("> voiceprint scan… speak your passphrase_")
        withMic({ VoiceId.record() }) { clip ->
            val speech = VoiceId.trimSilence(clip)
            if (VoiceId.seconds(speech) < 0.8f) { LockActivity.voiceStatus("> no speech detected — try again"); return@withMic }
            val sc = VoiceId.score(this, VoiceId.embed(this, speech))
            Log.i(TAG, "voice id score %.3f".format(sc))
            if (sc >= VoiceId.threshold(this)) {
                failures = 0
                LockActivity.voiceGranted("> VOICEPRINT MATCH %.0f%% — ACCESS GRANTED_".format(sc * 100))
                speak("Voice confirmed. Welcome back.")
            } else {
                failures++
                if (failures >= 3) { lockedOutUntil = System.currentTimeMillis() + 60_000; failures = 0 }
                LockActivity.voiceStatus("> VOICEPRINT REJECTED (%.0f%%)%s".format(sc * 100,
                    if (lockedOutUntil > System.currentTimeMillis()) " — locked out 60s" else ""))
                speak("Access denied.")
            }
        }
    }

    private fun runEnroll(samples: Int, progress: (String) -> Unit, done: (Boolean, String) -> Unit) {
        if (!VoiceId.available(this)) { done(false, "voice ID model missing"); return }
        val embs = mutableListOf<FloatArray>()
        var misses = 0
        fun next(i: Int) {
            if (i > samples) {
                VoiceId.saveVoiceprint(this, embs)
                // Self-consistency: how close each sample is to the final voiceprint.
                val sc = embs.map { VoiceId.score(this, it) }
                done(true, "voiceprint saved (sample match %s)".format(sc.joinToString(" ") { "%.2f".format(it) }))
                return
            }
            progress("[$i/$samples] after the beep, say your passphrase…")
            main.postDelayed({
                withMic({ VoiceId.record() }) { clip ->
                    val sp = VoiceId.trimSilence(clip)
                    if (VoiceId.seconds(sp) < 0.8f) {
                        if (++misses >= 3) { done(false, "no speech heard — enrollment cancelled"); return@withMic }
                        progress("    didn't hear enough speech — again"); main.postDelayed({ next(i) }, 1200); return@withMic
                    }
                    embs += VoiceId.embed(this, sp)
                    progress("    got it (%.1fs of speech)".format(VoiceId.seconds(sp)))
                    main.postDelayed({ next(i + 1) }, 1200)
                }
            }, 1500)
        }
        next(1)
    }

    private fun onWake(score: Float) {
        Log.i(TAG, "wake word detected (%.2f)".format(score))
        // Locked: never run commands (they could read your messages). Offer voice ID instead.
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
            if (VoiceId.enrolled(this)) verifyVoice() else resumeWake()
            return
        }
        wake?.stop(); listening = false
        state = "hearing"
        // Warm up the tablet model while the user is still talking.
        if (LocalLlm.available(this)) Thread { LocalLlm.preload(this) }.start()
        GhostBrain.warmRemote(this)
        GhostBrain.ui?.onStart("voice", "[wake word ${"%.2f".format(score)}] listening…", true)
        beep.startTone(ToneGenerator.TONE_PROP_ACK, 150)
        main.postDelayed({ listenForCommand() }, 250)
    }

    // ---------- speech to text ----------

    /** Set once the on-device recognizer has failed, so we stop trying it. */
    private var onDeviceBroken = false

    private fun listenForCommand() {
        recognizer?.destroy()
        val onDevice = !onDeviceBroken && Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        recognizer = (if (onDevice) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            else SpeechRecognizer.createSpeechRecognizer(this)).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle) {
                    val all = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                    if (replyMode) { replyMode = false; onWakeReply(all); return }
                    val text = SpeechProfile.pick(this@GhostService, all)
                    if (text.isNullOrBlank()) resumeWake() else handle(SpeechProfile.heard(this@GhostService, text))
                }
                override fun onError(error: Int) {
                    Log.w(TAG, "speech error $error (onDevice=$onDevice)")
                    // 11 server disconnected, 12 language not supported, 13 language unavailable:
                    // the on-device engine isn't usable — retry once with the standard recognizer.
                    if (onDevice && error in setOf(5, 11, 12, 13)) {
                        onDeviceBroken = true
                        main.post { listenForCommand() }
                        return
                    }
                    if (replyMode) { replyMode = false; wakeNoReply(); return }
                    GhostBrain.ui?.onError("didn't catch that (speech error $error)", true)
                    speak(if (error == 7 || error == 6) "I didn't catch that." else "Speech recognition failed.")
                }
                override fun onReadyForSpeech(p: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(p: Bundle?) {}
                override fun onEvent(t: Int, p: Bundle?) {}
            })
            startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                // Words learned from how you talk, so names and your usual phrases are heard right.
                if (Build.VERSION.SDK_INT >= 33) {
                    val bias = if (replyMode) arrayListOf("I'm up", "I am up", "I'm awake", "five more minutes")
                        else SpeechProfile.biasWords(this@GhostService)
                    if (bias.isNotEmpty()) putExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, bias)
                }
            })
        }
    }

    // ---------- commands ----------

    private fun handle(text: String) {
        val t = text.trim()
        val lower = t.lowercase(Locale.US)
        val action = try { GhostActions.handle(this, t) } catch (e: Exception) { Log.w(TAG, "action failed", e); null }
        if (action != null) {
            GhostBrain.ui?.onStart("voice", t, true)
            GhostBrain.ui?.onDone(action, "action", 0.0, true)
            speak(action)
            return
        }
        val open = Regex("^(open|launch|start|run)\\s+(.+)$").find(lower)
        if (open != null) {
            val name = open.groupValues[2].removePrefix("the ").removeSuffix(" app").trim()
            val app = findApp(name)
            if (app != null) {
                GhostBrain.ui?.onStart("voice", "open $name", true)
                GhostBrain.ui?.onDone("opening ${app.first}", "voice", 0.0, true)
                speak("Opening ${app.first}")
                startActivity(packageManager.getLaunchIntentForPackage(app.second)
                    ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return)
                return
            }
        }
        state = "thinking"
        val accepted = GhostBrain.ask(this, t, voice = true, extra = object : GhostBrain.Listener {
            override fun onDone(text: String, source: String, tps: Double, voice: Boolean) = speak(text)
            override fun onError(message: String, voice: Boolean) = speak("Sorry, $message.")
        })
        if (!accepted) speak("Still working on the last one.")
    }

    private fun findApp(name: String): Pair<String, String>? {
        val pm = packageManager
        val apps = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
        ).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        return apps.firstOrNull { it.first.equals(name, true) }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(name) }
            ?: apps.firstOrNull { it.first.lowercase().contains(name) }
    }

    private val speechFile by lazy { File(cacheDir, "ghost-speech.wav") }

    /** Skip the ElevenLabs voice until this time after a failure (PC off, not configured). */
    private var cloudRetryAt = 0L

    /** Each new reply bumps this, so speech still being fetched for an older reply is dropped. */
    @Volatile private var speechGen = 0
    private val speechQueue = java.util.ArrayDeque<File>()
    private var speechFetching = false

    /**
     * Speaks through the PC (MIYA's local voice, else ElevenLabs), one sentence group at a time:
     * the first plays while the next is being made, so long replies start quickly. Falls back to
     * the tablet's own voice if the PC can't be reached.
     */
    private fun speak(text: String) {
        state = "speaking"
        player?.release(); player = null
        val gen = ++speechGen
        synchronized(speechQueue) { speechQueue.clear() }
        val clean = text.take(600)
        val parts = speechChunks(clean)
        val offline = !prefs.getBoolean("cloudVoice", true) || System.currentTimeMillis() < cloudRetryAt
        if (offline && !parts.all { voiceCache(it).isFile }) { speakLocal(clean); return }
        speechFetching = true
        Thread {
            for ((i, part) in parts.withIndex()) {
                if (gen != speechGen) return@Thread
                val f = File(cacheDir, "ghost-speech-$i.mp3")
                val cached = voiceCache(part)
                if (cached.isFile) {
                    cached.copyTo(f, overwrite = true); cached.setLastModified(System.currentTimeMillis())
                    synchronized(speechQueue) { speechQueue.add(f) }
                    main.post { pumpSpeech(gen) }
                    continue
                }
                val ok = try {
                    val c = Uplink.open(this, "/tts", 2000) {
                        it.readTimeout = 45000; it.requestMethod = "POST"; it.doOutput = true
                        it.setRequestProperty("Content-Type", "application/json")
                    }
                    c.outputStream.use { it.write(org.json.JSONObject().put("text", part).toString().toByteArray()) }
                    if (c.responseCode == 200) {
                        c.inputStream.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                        if (part.length <= 220) keepVoice(part, f)
                        true
                    }
                    else { Log.i(TAG, "cloud voice unavailable: ${c.responseCode}"); false }
                } catch (e: Exception) { Log.i(TAG, "cloud voice failed: ${e.message}"); false }
                if (gen != speechGen) return@Thread
                if (!ok) {
                    val rest = parts.drop(i).joinToString(" ")
                    main.post {
                        if (gen != speechGen) return@post
                        speechFetching = false
                        cloudRetryAt = System.currentTimeMillis() + 5 * 60_000
                        // Nothing played yet: say it all locally. Otherwise finish the rest locally after what's queued.
                        if (i == 0) speakLocal(rest) else pendingLocal = rest
                        pumpSpeech(gen)
                    }
                    return@Thread
                }
                synchronized(speechQueue) { speechQueue.add(f) }
                main.post { pumpSpeech(gen) }
            }
            main.post { if (gen == speechGen) { speechFetching = false; pumpSpeech(gen) } }
        }.start()
    }

    private var pendingLocal: String? = null

    /** Plays the next fetched part when nothing is playing; wakes listening again when all are done. */
    private fun pumpSpeech(gen: Int) {
        if (gen != speechGen || player != null) return
        val next = synchronized(speechQueue) { speechQueue.poll() }
        when {
            next != null -> play(next) { pumpSpeech(gen) }
            speechFetching -> {}  // the next part is still being made
            pendingLocal != null -> { val t = pendingLocal!!; pendingLocal = null; speakLocal(t) }
            else -> resumeWake()
        }
    }

    /** Splits text into sentence groups of up to ~160 characters (the first one short, to start fast). */
    private fun speechChunks(text: String): List<String> {
        val sentences = Regex("(?<=[.!?…])\\s+").split(text.trim()).filter { it.isNotBlank() }
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (s in sentences) {
            val limit = if (out.isEmpty()) 90 else 160
            if (cur.isNotEmpty() && cur.length + s.length + 1 > limit) { out += cur.toString(); cur.setLength(0) }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out.ifEmpty { listOf(text) }
    }

    private fun speakLocal(text: String) {
        if (!ttsReady) { Log.w(TAG, "tts not ready"); resumeWake(); return }
        state = "speaking"
        val r = tts?.synthesizeToFile(text.take(600), Bundle(), speechFile, "ghost-${System.nanoTime()}")
        if (r != TextToSpeech.SUCCESS) { Log.w(TAG, "synthesizeToFile=$r"); resumeWake() }
    }

    private fun play(f: File, then: (() -> Unit)? = null) {
        val done = then ?: { resumeWake() }
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (alarmAudio) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(f.path)
                setOnCompletionListener { it.release(); player = null; done() }
                setOnErrorListener { mp, what, extra ->
                    Log.w(TAG, "playback error $what/$extra"); mp.release(); player = null; done(); true
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "playback failed: ${e.message}"); player = null; done()
        }
    }

    // ---------- saved voice lines ----------

    /** Short lines MIYA has said before are kept on the tablet: they replay instantly, in her real voice, even offline. */
    private fun voiceCache(text: String): File {
        val h = java.security.MessageDigest.getInstance("SHA-1").digest(text.trim().lowercase(Locale.US).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(filesDir, "voice-cache"), "$h.mp3")
    }

    private fun keepVoice(text: String, f: File) {
        try {
            val dest = voiceCache(text); dest.parentFile?.mkdirs()
            f.copyTo(dest, overwrite = true)
            val all = dest.parentFile?.listFiles().orEmpty()
            if (all.size > 400) all.sortedBy { it.lastModified() }.take(all.size - 400).forEach { it.delete() }
        } catch (e: Exception) { Log.w(TAG, "voice cache: ${e.message}") }
    }

    /** Makes the wake-up lines ahead of time with the free local voice, so they never wait on the PC. */
    private fun prewarmWakeLines() {
        val lines = PrayerAlarm.NAMES.flatMap { p -> (1..4).map { wakeLine(p, it) } + doneLine(p) } + giveUpLine("Fajr")
        // Bump when MIYA's voice changes: the saved lines are deleted and made again in the new voice.
        val version = 2
        val fresh = prefs.getInt("wakeLinesVersion", 0) < version
        if (fresh) lines.forEach { voiceCache(it).delete() }
        Thread {
            for (line in lines) {
                if (voiceCache(line).isFile) continue
                try {
                    val c = Uplink.open(this, "/tts", 2000) {
                        it.readTimeout = 60000; it.requestMethod = "POST"; it.doOutput = true
                        it.setRequestProperty("Content-Type", "application/json")
                    }
                    // Free voice only, except once after a voice change (then the relay's main voice).
                    val req = org.json.JSONObject().put("text", line)
                    if (!fresh) req.put("free", true)
                    c.outputStream.use { it.write(req.toString().toByteArray()) }
                    if (c.responseCode != 200) { Log.i(TAG, "prewarm stopped: ${c.responseCode}"); return@Thread }
                    val tmp = File(cacheDir, "prewarm.mp3")
                    c.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                    keepVoice(line, tmp)
                } catch (e: Exception) { Log.i(TAG, "prewarm stopped: ${e.message}"); return@Thread }
            }
            prefs.edit().putInt("wakeLinesVersion", version).apply()
            Log.i(TAG, "wake lines ready")
        }.start()
    }

    // ---------- prayer wake-up ----------

    /** Play speech on the alarm stream (loud, through Do Not Disturb) during a wake-up. */
    private var alarmAudio = false
    private var wakeAwaitReply = false
    private var replyMode = false
    private var wakeAttempt = 0
    /** Play the adhan once, right after MIYA's first call (skipped if Muslim Pro already played one). */
    private var adhanNext = false
    private var heardOtherAudio = false
    private var wakeStarted = 0L
    private var savedAlarmVol = -1
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private val wakeStep = Runnable { wakeSpeak() }

    private fun wakeLine(p: String, n: Int) = when (n) {
        1 -> "Assalamu alaikum. It's time for $p. Time to wake up. Say, I'm up, when you're awake."
        2 -> if (p == "Fajr") "Wake up, it's Fajr. Prayer is better than sleep. Say, I'm up." else "It's $p time. Please get up and pray. Say, I'm up."
        3 -> "Hey, it's still $p time. Come on, get up. Tell me, I'm up."
        else -> "Wake up! $p is waiting. I'll keep calling you until you say, I'm up."
    }
    private fun doneLine(p: String) =
        if (p == "Fajr") "Alhamdulillah. Good morning. May Allah accept your prayer." else "Great. May Allah accept your prayer."
    private fun giveUpLine(p: String) = "I'll stop calling now. I hope you caught $p."

    // ---------- getting through Do Not Disturb ----------

    private var dndRestore: Int? = null
    private val dndBack = Runnable { restoreDnd() }

    /**
     * Makes the next speech an alarm (Do Not Disturb lets alarms through unless it's set to total silence).
     * In total silence, switches to "alarms only" for [holdMs], then puts the user's setting back.
     */
    private fun breakThrough(holdMs: Long) {
        if (!prefs.getBoolean("dndBypass", true)) return
        alarmAudio = true
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val am = getSystemService(AudioManager::class.java)
            if (nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE) {
                val listener = GhostNotifications.instance
                if (listener != null) {
                    if (dndRestore == null) dndRestore = NotificationManager.INTERRUPTION_FILTER_NONE
                    listener.requestInterruptionFilter(android.service.notification.NotificationListenerService.INTERRUPTION_FILTER_ALARMS)
                    Log.i(TAG, "total silence: alarms allowed for ${holdMs / 1000}s")
                }
            }
            // A muted alarm volume would make the alert silent anyway.
            val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (am.getStreamVolume(AudioManager.STREAM_ALARM) < max / 2 && wakingFor == null) {
                if (savedAlarmVol < 0) savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
                am.setStreamVolume(AudioManager.STREAM_ALARM, max / 2, 0)
                main.postDelayed({
                    if (wakingFor == null && savedAlarmVol >= 0) {
                        try { am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0) } catch (_: Exception) {}
                        savedAlarmVol = -1
                    }
                }, holdMs)
            }
        } catch (e: Exception) { Log.w(TAG, "dnd bypass failed", e) }
        main.removeCallbacks(dndBack)
        main.postDelayed(dndBack, holdMs)
    }

    private fun restoreDnd() {
        if (wakingFor != null) { main.postDelayed(dndBack, 60_000L); return }
        val back = dndRestore ?: return
        dndRestore = null
        try {
            GhostNotifications.instance?.requestInterruptionFilter(
                if (back == NotificationManager.INTERRUPTION_FILTER_NONE)
                    android.service.notification.NotificationListenerService.INTERRUPTION_FILTER_NONE
                else android.service.notification.NotificationListenerService.INTERRUPTION_FILTER_ALL)
            Log.i(TAG, "do not disturb restored")
        } catch (e: Exception) { Log.w(TAG, "dnd restore failed", e) }
    }

    private fun startWakeUp(prayer: String) {
        if (wakingFor != null) return
        Log.i(TAG, "prayer wake-up: $prayer")
        wakingFor = prayer; wakeAttempt = 0; wakeStarted = System.currentTimeMillis()
        heardOtherAudio = false
        breakThrough(60_000L)
        alarmAudio = true
        wakeLock = getSystemService(android.os.PowerManager::class.java)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ghost:prayer").apply { acquire(40 * 60_000L) }
        val am = getSystemService(AudioManager::class.java)
        savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
        try {
            startActivity(Intent(this, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        } catch (e: Exception) { Log.w(TAG, "wake screen failed", e) }
        // Let Muslim Pro's adhan finish before MIYA starts talking.
        waitForQuiet(System.currentTimeMillis() + 4 * 60_000L)
    }

    private fun waitForQuiet(deadline: Long) {
        if (wakingFor == null) return
        val busy = try {
            getSystemService(AudioManager::class.java).activePlaybackConfigurations.any {
                it.audioAttributes.usage != AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
            } && player == null
        } catch (_: Exception) { false }
        if (busy) heardOtherAudio = true
        if (busy && System.currentTimeMillis() < deadline) main.postDelayed({ waitForQuiet(deadline) }, 2000)
        else main.postDelayed(wakeStep, 1500)
    }

    private fun wakeSpeak() {
        val p = wakingFor ?: return
        if (System.currentTimeMillis() - wakeStarted > 30 * 60_000L) {
            val line = giveUpLine(p); finishWakeUp(false); speak(line); return
        }
        wakeAttempt++
        // Louder each time: 70%, 80%, 90%, then full alarm volume.
        val am = getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        val want = (max * minOf(1.0, 0.6 + 0.1 * wakeAttempt)).toInt().coerceAtLeast(savedAlarmVol)
        try { am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0) } catch (_: Exception) {}
        WakeActivity.update(p, wakeAttempt)
        wakeAwaitReply = true
        adhanNext = wakeAttempt == 1 && !heardOtherAudio && prefs.getBoolean("prayerAdhan", true)
        speak(wakeLine(p, wakeAttempt))
    }

    /** The Makkah adhan (CC BY 3.0, see assets/adhan/CREDITS.txt), played on the alarm stream. */
    private fun playAdhan() {
        if (wakingFor == null) return
        val f = File(filesDir, "adhan-makkah.mp3")
        try {
            if (!f.isFile) assets.open("adhan/makkah.mp3").use { inp -> f.outputStream().use { inp.copyTo(it) } }
        } catch (e: Exception) { Log.w(TAG, "adhan missing", e); resumeWake(); return }
        state = "speaking"
        Log.i(TAG, "playing adhan")
        play(f) { resumeWake() }
    }

    private fun listenForWakeReply() {
        if (wakingFor == null) return
        wake?.stop(); listening = false
        state = "hearing"
        replyMode = true
        main.postDelayed({ if (wakingFor != null) listenForCommand() else replyMode = false }, 200)
    }

    private val UP = Regex("\\b(i'?m|i am|im) (up|awake|getting up|wake)\\b|\\b(awake|i'?m up|wide awake|stop|alright|all right|okay i'?m)\\b", RegexOption.IGNORE_CASE)
    private val SNOOZE = Regex("\\b(five|5|ten|10|few|couple) (more )?minutes?\\b|\\bsnooze\\b", RegexOption.IGNORE_CASE)

    private fun onWakeReply(heard: List<String>) {
        val p = wakingFor ?: return
        Log.i(TAG, "wake reply: $heard")
        when {
            heard.any { UP.containsMatchIn(it) } -> { GhostBrain.ui?.onDone("awake for $p", "prayer", 0.0, true); finishWakeUp(true) }
            heard.any { SNOOZE.containsMatchIn(it) } -> {
                val mins = if (heard.any { Regex("\\b(ten|10)\\b").containsMatchIn(it) }) 10 else 5
                resumeWake()
                speak("Okay, $mins more minutes. I'll be back.")
                main.removeCallbacks(wakeStep); main.postDelayed(wakeStep, mins * 60_000L)
            }
            else -> wakeNoReply()
        }
    }

    private fun wakeNoReply() {
        if (wakingFor == null) return
        resumeWake()
        main.removeCallbacks(wakeStep)
        main.postDelayed(wakeStep, if (wakeAttempt < 4) 20_000L else 35_000L)
    }

    private fun finishWakeUp(awake: Boolean) {
        val p = wakingFor ?: return
        wakingFor = null; wakeAwaitReply = false; replyMode = false; adhanNext = false
        player?.release(); player = null
        main.removeCallbacks(wakeStep)
        recognizer?.cancel()
        WakeActivity.close()
        if (awake) speak(doneLine(p))
        // Put the alarm volume back once the last line has played.
        main.postDelayed({
            if (wakingFor == null && savedAlarmVol >= 0) {
                try { getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0) } catch (_: Exception) {}
                savedAlarmVol = -1
            }
        }, 8000)
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }
}
