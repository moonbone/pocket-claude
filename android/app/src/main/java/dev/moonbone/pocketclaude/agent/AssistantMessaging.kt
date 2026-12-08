package dev.moonbone.pocketclaude.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import dev.moonbone.pocketclaude.R
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The assistant's notifications as a conversation. Android Auto only reads out, and lets the
 * driver answer by voice, notifications that are messages with a Reply action, so the
 * assistant's notifications are built that way; the phone shows them like any chat notification.
 */
object AssistantMessaging {
    const val KEY_REPLY = "reply_text"
    private const val ACTION_REPLY = "dev.moonbone.pocketclaude.ASSISTANT_REPLY"
    private const val ACTION_MARK_READ = "dev.moonbone.pocketclaude.ASSISTANT_MARK_READ"
    private const val EXTRA_CHANNEL = "channel"
    private const val EXTRA_TAG = "tag"
    private const val EXTRA_ID = "id"
    private const val EXTRA_TEXT = "text"
    private const val EXTRA_AT = "at"

    /** One notification: where it is posted, and the assistant's message in it. */
    data class Thread(val channel: String, val tag: String, val id: Int, val text: String, val at: Long) {
        fun toIntent(context: Context, action: String): Intent = Intent(context, AssistantReplyReceiver::class.java)
            .setAction(action)
            .putExtra(EXTRA_CHANNEL, channel).putExtra(EXTRA_TAG, tag).putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_TEXT, text).putExtra(EXTRA_AT, at)

        companion object {
            fun from(intent: Intent) = Thread(
                intent.getStringExtra(EXTRA_CHANNEL).orEmpty(),
                intent.getStringExtra(EXTRA_TAG).orEmpty(),
                intent.getIntExtra(EXTRA_ID, 0),
                intent.getStringExtra(EXTRA_TEXT).orEmpty(),
                intent.getLongExtra(EXTRA_AT, System.currentTimeMillis()),
            )
        }
    }

    private fun assistant() = Person.Builder().setName("Pocket Claude").setKey("assistant").build()
    private fun owner() = Person.Builder().setName("אני").setKey("owner").build()

    /**
     * Makes [builder] a message from the assistant with the two actions Android Auto looks for.
     * [sent] is what the owner just answered, shown under the assistant's message; [status] says
     * where that answer is ("שולח…", "נשלח").
     */
    fun decorate(
        context: Context,
        builder: NotificationCompat.Builder,
        thread: Thread,
        sent: String? = null,
        status: String? = null,
    ): NotificationCompat.Builder {
        val style = NotificationCompat.MessagingStyle(owner()).setConversationTitle("העוזר")
        style.addMessage(thread.text, thread.at, assistant())
        if (sent != null) style.addMessage(sent, System.currentTimeMillis(), null as Person?)
        // Distinct per notification and per action, or one notification's button would act on another's.
        val code = "${thread.tag}:${thread.id}".hashCode()
        val remote = RemoteInput.Builder(KEY_REPLY).setLabel("תשובה לעוזר").build()
        // Mutable: the system puts the typed text into this intent.
        val replyIntent = PendingIntent.getBroadcast(
            context, code * 2, thread.toIntent(context, ACTION_REPLY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val readIntent = PendingIntent.getBroadcast(
            context, code * 2 + 1, thread.toIntent(context, ACTION_MARK_READ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val reply = NotificationCompat.Action.Builder(R.drawable.ic_notification, "השב", replyIntent)
            .addRemoteInput(remote)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        val read = NotificationCompat.Action.Builder(R.drawable.ic_notification, "סמן כנקרא", readIntent)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
            .setShowsUserInterface(false)
            .build()
        return builder.setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .addAction(reply)
            .addAction(read)
            .apply { if (status != null) setSubText(status) }
    }

    /** Posts the notification again with the owner's answer in it; this also ends the reply's spinner. */
    internal fun repost(context: Context, thread: Thread, sent: String, status: String) {
        if (!AgentNotifier.allowed(context)) return
        val builder = NotificationCompat.Builder(context, thread.channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(AgentNotifier.openAssistant(context))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        val notification = decorate(context, builder, thread, sent, status).build()
        NotificationManagerCompat.from(context).notify(thread.tag, thread.id, notification)
    }

    internal fun onAction(context: Context, intent: Intent) {
        val thread = Thread.from(intent)
        when (intent.action) {
            ACTION_MARK_READ -> NotificationManagerCompat.from(context).cancel(thread.tag, thread.id)
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()?.trim()
                if (text.isNullOrEmpty()) return
                repost(context, thread, text, "שולח…")
                AssistantReplyWorker.enqueue(context, thread, text)
            }
        }
    }
}

/** Reply and Mark as read on the assistant's notifications, from the phone or from the car. */
class AssistantReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AssistantMessaging.onAction(context, intent)
}

/**
 * Sends the owner's answer to the assistant. A job rather than a call from the receiver: in the
 * car the network comes and goes, and a receiver has seconds. The answer to it arrives as the
 * next notification, through [AgentRunWorker].
 */
class AssistantReplyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val thread = AssistantMessaging.Thread(
            inputData.getString("channel").orEmpty(),
            inputData.getString("tag").orEmpty(),
            inputData.getInt("id", 0),
            inputData.getString("text").orEmpty(),
            inputData.getLong("at", System.currentTimeMillis()),
        )
        val sent = inputData.getString("sent").orEmpty()
        try {
            val result = Api(applicationContext).sendAgentMessage(sent)
            AssistantMessaging.repost(applicationContext, thread, sent, "נשלח")
            result.run?.let { AgentRunWorker.enqueue(applicationContext, it.id) }
            return Result.success()
        } catch (e: ApiException) {
            // A refusal won't change by asking again; a server error might.
            if (e.code < 500) return fail(thread, sent)
        } catch (e: IOException) {
            // No network right now.
        }
        return if (runAttemptCount >= 4) fail(thread, sent) else Result.retry()
    }

    private fun fail(thread: AssistantMessaging.Thread, sent: String): Result {
        AssistantMessaging.repost(applicationContext, thread, sent, "השליחה נכשלה")
        return Result.failure()
    }

    companion object {
        fun enqueue(context: Context, thread: AssistantMessaging.Thread, sent: String) {
            val request = OneTimeWorkRequestBuilder<AssistantReplyWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        "channel" to thread.channel, "tag" to thread.tag, "id" to thread.id,
                        "text" to thread.text, "at" to thread.at, "sent" to sent,
                    ),
                )
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
