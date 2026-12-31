package dev.ghost.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager

/** Fires GHOST reminders, and re-arms them after a reboot or an app update. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        when (i.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                Reminders.rescheduleAll(ctx); GhostSkills.armBriefing(ctx); PrayerAlarm.armNext(ctx); return
            }
            PrayerAlarm.ACTION -> { PrayerAlarm.onBackup(ctx, i.getStringExtra("prayer").orEmpty().ifEmpty { return }); return }
            BRIEFING -> {
                GhostSkills.armBriefing(ctx)
                if (!GhostService.askAloud("Good morning! Give me my morning briefing.")) GhostService.start(ctx)
                return
            }
        }
        val id = i.getIntExtra("id", 0)
        val text = i.getStringExtra("text").orEmpty().ifEmpty {
            Reminders.list(ctx).firstOrNull { it.id == id }?.text ?: return
        }
        Reminders.remove(ctx, id)

        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "GHOST reminders", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
            enableVibration(true)
        })
        val open = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(1000 + id, Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("GHOST reminder")
            .setContentText(text.replaceFirstChar { it.uppercase() })
            .setStyle(Notification.BigTextStyle().bigText(text.replaceFirstChar { it.uppercase() }))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build())

        GhostBrain.ui?.onStart("reminder", text, true)
        GhostBrain.ui?.onDone("reminder: $text", "reminder", 0.0, true)
        GhostService.say("Reminder. Time to $text.", important = true)
    }

    companion object {
        const val CHANNEL = "ghost-reminders"
        const val BRIEFING = "dev.ghost.launcher.BRIEFING"
    }
}

/** Test hook for adb only (needs the DUMP permission, which apps can't get): starts a prayer wake-up. */
class PrayerTestReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, i: Intent) {
        GhostService.wakeUp(ctx, i.getStringExtra("prayer") ?: "Fajr")
    }
}
