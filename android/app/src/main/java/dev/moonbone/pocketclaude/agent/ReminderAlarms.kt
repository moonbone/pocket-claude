package dev.moonbone.pocketclaude.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import dev.moonbone.pocketclaude.Prefs

/**
 * An alarm per scheduled reminder, so it rings at its time rather than at the next 15-minute
 * sync. Set again from every response that lists the reminders (the sync worker, the screen);
 * alarms are lost on reboot and the next sync puts them back.
 */
object ReminderAlarms {
    /** A reminder the server should already have fired is still rung if it's this late at most. */
    private const val LATE_MS = 10 * 60_000L
    private const val EXTRA_ID = "id"
    private const val EXTRA_TEXT = "text"

    fun sync(context: Context, reminders: List<AgentReminder>) {
        val prefs = Prefs(context)
        val alarms = context.getSystemService(AlarmManager::class.java)
        val now = System.currentTimeMillis()
        val wanted = if (!prefs.agentNotifications) emptyList() else reminders
            .filter { it.state == "scheduled" && it.id.isNotEmpty() && !AgentNotifier.reminderNotified(context, it.id) }
            .mapNotNull { r -> epochMillis(r.at)?.takeIf { it > now - LATE_MS }?.let { r to it } }
        for ((r, at) in wanted) {
            val pending = intent(context, r.id, r.text)
            try {
                if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                } else {
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
                }
            } catch (e: SecurityException) {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            }
        }
        val keep = wanted.map { it.first.id }.toSet()
        // Deleted, dismissed or already fired: their alarm must not ring.
        for (id in prefs.agentAlarms - keep) alarms.cancel(intent(context, id, ""))
        prefs.agentAlarms = keep
    }

    /** One PendingIntent per reminder: the id is in the data URI, which tells them apart (extras don't). */
    private fun intent(context: Context, id: String, text: String): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, ReminderReceiver::class.java)
            .setData(Uri.fromParts("reminder", id, null))
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_TEXT, text),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    internal fun fire(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        if (!Prefs(context).agentNotifications) return
        if (AgentNotifier.claimReminder(context, id)) AgentNotifier.reminder(context, id, intent.getStringExtra(EXTRA_TEXT).orEmpty())
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ReminderAlarms.fire(context, intent)
}
