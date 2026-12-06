package dev.moonbone.pocketclaude.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import dev.moonbone.pocketclaude.wear.tile.AskComplicationService
import dev.moonbone.pocketclaude.wear.tile.MeetingComplicationService
import dev.moonbone.pocketclaude.wear.tile.AskTileService

/** Haptics: the reply is text on a wrist that may not be looked at, so it has to be felt. */
object Buzz {
    fun tick(context: Context) = vibrate(context, VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
    fun reply(context: Context) = vibrate(context, VibrationEffect.createWaveform(longArrayOf(0, 70, 90, 70), -1))
    fun error(context: Context) = vibrate(context, VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))

    private fun vibrate(context: Context, effect: VibrationEffect) {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        vibrator?.vibrate(effect)
    }
}

object Notify {
    private const val WORKING = "working"
    private const val REPLIES = "replies"
    const val WORKING_ID = 1

    private fun channels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(WORKING, "Waiting for Claude", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(
            NotificationChannel(REPLIES, "Replies", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 70, 90, 70)
            },
        )
    }

    private fun open(context: Context, requestCode: Int, intent: Intent = Intent()): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            intent.setClass(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** The foreground service's notification, shown on the watch face as an ongoing activity. */
    fun working(context: Context, heard: String?): Notification {
        channels(context)
        val touch = open(context, 0)
        val builder = NotificationCompat.Builder(context, WORKING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Asking Claude…")
            .setContentText(heard?.ifEmpty { null } ?: "I'll buzz when the reply is in")
            .setContentIntent(touch)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setSilent(true)
        OngoingActivity.Builder(context, WORKING_ID, builder)
            .setStaticIcon(R.drawable.ic_mic)
            .setTouchIntent(touch)
            .setStatus(Status.Builder().addTemplate("Asking Claude").build())
            .build()
            .apply(context)
        return builder.build()
    }

    fun updateWorking(context: Context, heard: String?) {
        if (canPost(context)) context.getSystemService(NotificationManager::class.java).notify(WORKING_ID, working(context, heard))
    }

    fun reply(context: Context, entry: HistoryEntry) {
        if (!canPost(context)) return Buzz.reply(context)
        channels(context)
        val notification = NotificationCompat.Builder(context, REPLIES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (entry.error) "Claude couldn't do it" else entry.text)
            .setContentText(entry.reply)
            .setStyle(NotificationCompat.BigTextStyle().bigText(entry.reply))
            .setContentIntent(open(context, entry.time.toInt(), Intent().putExtra(MainActivity.EXTRA_HISTORY, entry.time.toString())))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(entry.time.toInt(), notification)
    }

    private fun canPost(context: Context) =
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

/** The tile and the complication show "thinking" and the last reply, so they're told on every change. */
object Surfaces {
    fun refresh(context: Context) {
        runCatching { TileService.getUpdater(context).requestUpdate(AskTileService::class.java) }
        runCatching {
            ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, AskComplicationService::class.java)).requestUpdateAll()
            ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, MeetingComplicationService::class.java)).requestUpdateAll()
        }
    }
}
