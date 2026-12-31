package dev.ghost.launcher

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Lets GHOST read your notifications out loud ("any new messages?") and speak Wansview camera
 * alerts as they arrive. Notifications stay in memory only and are never sent anywhere.
 */
class GhostNotifications : NotificationListenerService() {

    class Note(val key: String, val pkg: String, val app: String, val title: String, val text: String, val time: Long,
               val lines: List<String> = emptyList())

    companion object {
        /** The running listener, used to switch do-not-disturb. */
        @Volatile var instance: GhostNotifications? = null

        private val notes = ArrayDeque<Note>()
        private val camera = ArrayDeque<Note>()
        private val MESSAGING = listOf("whatsapp", "telegram", "messaging", "mms", "sms", "messenger", "orca",
            "signal", "discord", "slack", "skype", "teams", "viber", "instagram", "snapchat", "line", "wechat")

        fun enabled(ctx: Context): Boolean =
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners").orEmpty()
                .contains(ComponentName(ctx, GhostNotifications::class.java).flattenToString())

        fun isMessaging(pkg: String) = MESSAGING.any { pkg.contains(it, true) }
        private val EMAIL = listOf("android.gm", "email", "mail", "outlook", "proton", "yahoo", "spark", "bluemail")
        fun isEmail(pkg: String) = EMAIL.any { pkg.contains(it, true) }

        /** Chats and emails from the last 24 hours, kept after you dismiss them; memory only, never saved. */
        private val history = ArrayDeque<Note>()
        @Synchronized fun history(): List<Note> {
            val cutoff = System.currentTimeMillis() - 24 * 3600_000L
            history.removeAll { it.time < cutoff }
            return history.toList()
        }

        @Synchronized fun recent(): List<Note> = notes.toList()
        @Synchronized fun cameraLog(): List<Note> = camera.toList()

        @Synchronized private fun remember(n: Note, isCamera: Boolean) {
            notes.removeAll { it.key == n.key }
            notes.addFirst(n)
            while (notes.size > 40) notes.removeLast()
            if (isCamera) { camera.addFirst(n); while (camera.size > 50) camera.removeLast() }
            if (isMessaging(n.pkg) || isEmail(n.pkg)) {
                history.removeAll { it.key == n.key }
                history.addFirst(n)
                while (history.size > 120) history.removeLast()
            }
        }

        @Synchronized private fun forget(key: String) { notes.removeAll { it.key == key } }

        /** The reply button of each chat's latest notification (memory only), so MIYA can answer for you. */
        class Reply(val app: String, val pkg: String, val title: String, val action: Notification.Action, val time: Long)
        private val replies = LinkedHashMap<String, Reply>()
        @Synchronized private fun keepReply(r: Reply) {
            replies.remove(r.title.lowercase()); replies[r.title.lowercase()] = r
            while (replies.size > 60) replies.remove(replies.keys.first())
        }
        /** Finds the newest chat whose name (or app) matches [who]; empty [who] means the newest chat. */
        @Synchronized fun findReply(who: String, app: String = ""): Reply? {
            val cutoff = System.currentTimeMillis() - 24 * 3600_000L
            return replies.values.filter { it.time > cutoff }
                .filter { app.isBlank() || it.app.contains(app, true) || it.pkg.contains(app.replace(" ", ""), true) }
                .filter { who.isBlank() || it.title.contains(who, true) || who.contains(it.title, true) }
                .maxByOrNull { it.time }
        }
    }

    private fun toNote(sbn: StatusBarNotification): Note? {
        val n = sbn.notification ?: return null
        if (sbn.packageName == packageName) return null
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return null
        // Chat apps include the recent conversation; inbox-style email notifications list several mails.
        val lines = mutableListOf<String>()
        try {
            @Suppress("DEPRECATION")
            val arr = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (arr != null) Notification.MessagingStyle.Message.getMessagesFromBundleArray(arr).takeLast(8).forEach { m ->
                val who = m.senderPerson?.name ?: m.sender ?: "me"
                lines += "$who: ${m.text}"
            }
        } catch (_: Exception) {}
        if (lines.isEmpty()) ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.takeLast(8)?.forEach { lines += it.toString() }
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (e: Exception) { sbn.packageName }
        if (isMessaging(sbn.packageName) && title.isNotBlank()) {
            val act = n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true && it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }
                ?: n.actions?.firstOrNull { it.remoteInputs?.isNotEmpty() == true }
            val convo = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.takeIf { it.isNotBlank() } ?: title
            if (act != null) keepReply(Reply(app, sbn.packageName, convo.trim(), act, sbn.postTime))
        }
        return Note(sbn.key, sbn.packageName, app, title.trim(), text.trim(), sbn.postTime, lines)
    }

    private fun isCamera(pkg: String) = pkg.contains("wansview", true) ||
        (GhostActions.cameraPackage(this)?.let { it == pkg } ?: false)

    override fun onListenerConnected() {
        instance = this
        try { activeNotifications?.sortedBy { it.postTime }?.forEach { s -> toNote(s)?.let { remember(it, false) } } } catch (_: Exception) {}
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == PrayerAlarm.MUSLIM_PRO && !sbn.isOngoing) {
            val ex = sbn.notification.extras
            val title = ex.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = ex.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty()
            try { PrayerAlarm.onMuslimPro(this, title, text) } catch (e: Exception) { android.util.Log.w("GhostNotifications", "prayer", e) }
        }
        val n = toNote(sbn) ?: return
        val cam = isCamera(sbn.packageName)
        remember(n, cam)
        val prefs = getSharedPreferences("ghost", MODE_PRIVATE)
        if (cam && prefs.getBoolean("camAlerts", true) && System.currentTimeMillis() >= prefs.getLong("alertsMutedUntil", 0L)) {
            GhostBrain.ui?.onStart("camera", n.title, true)
            GhostBrain.ui?.onDone("camera alert: ${n.title} ${n.text}".trim(), "camera", 0.0, true)
            GhostService.alert()
            GhostService.say("Camera alert. ${n.text.ifEmpty { n.title }}", important = true)
        }
    }

    override fun onListenerDisconnected() { if (instance === this) instance = null }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = forget(sbn.key)
}
