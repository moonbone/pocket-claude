package dev.moonbone.pocketclaude.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.moonbone.pocketclaude.MainActivity
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.R

/** The agent's notifications: what it flagged in the feed, and reminders at their time. */
object AgentNotifier {
    internal const val CHANNEL = "agent"
    internal const val CHANNEL_REMINDERS = "agent-reminders"
    private const val TAG = "agent"
    private const val TAG_REMINDER = "agent-reminder"
    /**
     * What Android Auto can read aloud and answer by voice: shown as messages from the assistant,
     * with Reply. Approval cards (`action`) stay plain: approving is done on the phone only.
     */
    private val CONVERSATIONAL = setOf("reply", "reminder", "brief", "note", "result", "error")
    /** More than this many new items become one summary notification. */
    private const val MAX_SEPARATE = 3
    /** How long a notified reminder id is remembered: well past any feed item that could follow it. */
    private const val REMEMBER_MS = 7 * 24 * 3600_000L

    /**
     * True while the Assistant screen is on screen. What arrives meanwhile is seen there, so the
     * sync worker doesn't notify it (the screen also moves [Prefs.agentSeq] past it).
     */
    @Volatile
    var screenVisible = false

    internal fun allowed(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun channels(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL, "Assistant", NotificationManager.IMPORTANCE_DEFAULT),
                // Reminders are the owner's own "tell me at"; they should make a sound and peek.
                NotificationChannel(CHANNEL_REMINDERS, "Assistant reminders", NotificationManager.IMPORTANCE_HIGH),
            ),
        )
    }

    internal fun openAssistant(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        2,
        Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_AGENT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * Records that the reminder [id] was notified. False if it already was: the alarm and the
     * `reminder` feed item the server adds at the same time must ring once between them.
     */
    @Synchronized
    fun claimReminder(context: Context, id: String): Boolean {
        val prefs = Prefs(context)
        val now = System.currentTimeMillis()
        val kept = prefs.agentNotifiedReminders.filter { (it.substringAfterLast('@').toLongOrNull() ?: 0) > now - REMEMBER_MS }
        if (kept.any { it.substringBeforeLast('@') == id }) return false
        prefs.agentNotifiedReminders = (kept + "$id@$now").toSet()
        return true
    }

    @Synchronized
    fun reminderNotified(context: Context, id: String) =
        Prefs(context).agentNotifiedReminders.any { it.substringBeforeLast('@') == id }

    fun reminder(context: Context, id: String, text: String) {
        if (!allowed(context)) return
        channels(context)
        val builder = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAssistant(context))
            .setAutoCancel(true)
        val thread = AssistantMessaging.Thread(CHANNEL_REMINDERS, TAG_REMINDER, id.hashCode(), "תזכורת: $text", System.currentTimeMillis())
        val notification = AssistantMessaging.decorate(context, builder, thread)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        NotificationManagerCompat.from(context).notify(TAG_REMINDER, id.hashCode(), notification)
    }

    /** The answer to a request from the assistant overlay, when the overlay closed before it came. */
    fun commandReply(context: Context, text: String, failed: Boolean) {
        if (text.isBlank() || !allowed(context)) return
        channels(context)
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openAssistant(context))
            .setAutoCancel(true)
        val thread = AssistantMessaging.Thread(CHANNEL, TAG, id, if (failed) "הבקשה נכשלה: $text" else text, System.currentTimeMillis())
        NotificationManagerCompat.from(context).notify(TAG, id, AssistantMessaging.decorate(context, builder, thread).build())
    }

    /** New feed items the agent flagged; each its own notification, or one summary for many. */
    fun items(context: Context, all: List<FeedItem>) {
        if (all.isEmpty() || !allowed(context)) return
        channels(context)
        val manager = NotificationManagerCompat.from(context)
        // Waiting for the owner right now: always its own, and it peeks, like a reminder.
        val (urgent, items) = all.partition { it.urgent }
        for (item in urgent) {
            val text = item.text.orEmpty()
            val notification = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
                .setSmallIcon(R.drawable.ic_notification)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentTitle(item.title.orEmpty())
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(openAssistant(context))
                .setAutoCancel(true)
                // The page in the browser gives up after this long.
                .setTimeoutAfter(10 * 60_000L)
                .build()
            manager.notify(TAG, item.seq.toInt(), notification)
        }
        if (items.isEmpty()) return
        if (items.size <= MAX_SEPARATE) {
            for (item in items) {
                val (title, text) = describe(item)
                val builder = NotificationCompat.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentIntent(openAssistant(context))
                    .setAutoCancel(true)
                val notification = if (item.kind in CONVERSATIONAL) {
                    val thread = AssistantMessaging.Thread(CHANNEL, TAG, item.seq.toInt(), messageText(item), System.currentTimeMillis())
                    AssistantMessaging.decorate(context, builder, thread).build()
                } else {
                    builder.setContentTitle(title)
                        .setContentText(text)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                        .build()
                }
                manager.notify(TAG, item.seq.toInt(), notification)
            }
            return
        }
        val approvals = items.count { it.kind == "action" }
        val title = if (approvals > 0) {
            "$approvals waiting for your approval · ${items.size} new from the assistant"
        } else {
            "${items.size} new from the assistant"
        }
        val style = NotificationCompat.InboxStyle()
        // Approvals first: they are what needs the owner.
        items.sortedByDescending { it.kind == "action" }.take(6).forEach { item ->
            val (t, text) = describe(item)
            style.addLine(if (text.isBlank()) t else "$t: $text")
        }
        if (items.size > 6) style.setSummaryText("+${items.size - 6} more")
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText("Tap to open the assistant")
            .setStyle(style)
            .setNumber(items.size)
            .setContentIntent(openAssistant(context))
            .setAutoCancel(true)
            .build()
        manager.notify(TAG, 0, notification)
    }

    /** The feed notifications (not the reminders), once the owner opens the screen that shows them. */
    fun cancelFeed(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching { manager.activeNotifications.filter { it.tag == TAG }.forEach { manager.cancel(TAG, it.id) } }
    }

    /** One message for the car to read: the answer itself, or the title and then the text. */
    private fun messageText(item: FeedItem): String {
        val title = item.title.orEmpty().trim()
        val text = item.text.orEmpty().trim()
        return when {
            item.kind == "reply" || title.isEmpty() -> text.ifEmpty { title }
            text.isEmpty() -> title
            else -> "$title\n$text"
        }
    }

    private fun describe(item: FeedItem): Pair<String, String> {
        val title = item.title.orEmpty()
        val text = item.text.orEmpty()
        return when (item.kind) {
            "action" -> "Waiting for your approval: ${title.ifBlank { "an action" }}" to text
            "brief" -> title.ifBlank { "Your morning brief" } to text
            "task" -> "New task: $title" to text
            "work" -> "Research done: $title" to text
            "result" -> title.ifBlank { "Approved action" } to text
            "reply" -> "The assistant answered" to text
            "reminder" -> "Reminder" to text
            "error" -> "The assistant ran into a problem" to text
            else -> title.ifBlank { "Assistant" } to text
        }
    }
}
