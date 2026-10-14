package dev.moonbone.pocketclaude.wear.tile

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.text.format.DateFormat
import androidx.concurrent.futures.SuspendToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.buttonGroup
import androidx.wear.protolayout.material3.icon
import androidx.wear.protolayout.material3.iconButton
import androidx.wear.protolayout.material3.iconEdgeButton
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.material3.titleCard
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.CountUpTimeReference
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.data.TimeDifferenceComplicationText
import androidx.wear.watchface.complications.data.TimeDifferenceStyle
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.google.common.util.concurrent.ListenableFuture
import java.time.Instant
import dev.moonbone.pocketclaude.wear.Ask
import dev.moonbone.pocketclaude.wear.History
import dev.moonbone.pocketclaude.wear.MainActivity
import dev.moonbone.pocketclaude.wear.PhoneRecording
import dev.moonbone.pocketclaude.wear.MeetingActivity
import dev.moonbone.pocketclaude.wear.Prompts
import dev.moonbone.pocketclaude.wear.R
import dev.moonbone.pocketclaude.wear.Settings

private const val RES_VERSION = "2"
private const val MIC = "mic"
private const val RECORD = "record"

// A reply older than this is stale on a glanceable tile; quick prompts take its place.
private const val FRESH_MS = 3 * 60 * 60_000L

/** Swipe to it from the watch face: one tap to talk, start/stop a meeting recording on the phone, and the latest reply or a quick prompt. */
class AskTileService : TileService() {
    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> =
        SuspendToFutureAdapter.launchFuture {
            val layout = materialScope(this@AskTileService, requestParams.deviceConfiguration) {
                primaryLayout(
                    titleSlot = { text("Claude".layoutString) },
                    mainSlot = { main() },
                    bottomSlot = {
                        iconEdgeButton(onClick = launch("talk", MainActivity.ACTION_TALK), iconContent = { icon(MIC) })
                    },
                )
            }
            TileBuilders.Tile.Builder()
                .setResourcesVersion(RES_VERSION)
                .setFreshnessIntervalMillis(30 * 60_000L)
                .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout))
                .build()
        }

    private fun MaterialScope.main() = when {
        !Settings(this@AskTileService).configured -> titleCard(
            onClick = launch("setup"),
            title = { text("Set up".layoutString) },
            content = { text("Open the app to get the token from the phone".layoutString, maxLines = 3) },
        )

        Ask.inFlight.value > 0 -> titleCard(
            onClick = launch("working"),
            title = { text("Thinking…".layoutString) },
            content = { text(Ask.state.value.heard.ifEmpty { "I'll buzz when it's ready" }.layoutString, maxLines = 3) },
        )

        PhoneRecording.current(this@AskTileService).since != null -> titleCard(
            onClick = launch("meeting-stop", activity = MeetingActivity::class.java.name, flags = mapOf(MeetingActivity.EXTRA_START to false)),
            title = { text("● Recording on the phone".layoutString) },
            content = {
                val since = DateFormat.getTimeFormat(this@AskTileService).format(PhoneRecording.current(this@AskTileService).since!!)
                text("Since $since · tap to stop".layoutString, maxLines = 2)
            },
        )

        // A meeting button always, next to the latest reply (while fresh) or a quick prompt.
        else -> buttonGroup {
            buttonGroupItem {
                iconButton(
                    onClick = launch("meeting-start", activity = MeetingActivity::class.java.name, flags = mapOf(MeetingActivity.EXTRA_START to true)),
                    iconContent = { icon(RECORD) },
                )
            }
            val last = History(this@AskTileService).list().firstOrNull()
            buttonGroupItem {
                if (last != null && System.currentTimeMillis() - last.time < FRESH_MS) {
                    textButton(
                        onClick = launch("last", extras = mapOf(MainActivity.EXTRA_HISTORY to last.time.toString())),
                        labelContent = { text(last.text.layoutString, maxLines = 2) },
                    )
                } else {
                    val prompt = Prompts.builtIn.first()
                    textButton(
                        onClick = launch("prompt0", extras = mapOf(MainActivity.EXTRA_PROMPT to prompt.text)),
                        labelContent = { text(prompt.label.layoutString, maxLines = 2) },
                    )
                }
            }
        }
    }

    private fun launch(
        id: String,
        action: String? = null,
        extras: Map<String, String> = emptyMap(),
        activity: String = MainActivity::class.java.name,
        flags: Map<String, Boolean> = emptyMap(),
    ): ModifiersBuilders.Clickable {
        val target = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(activity)
        flags.forEach { (k, v) -> target.addKeyToExtraMapping(k, ActionBuilders.AndroidBooleanExtra.Builder().setValue(v).build()) }
        action?.let { target.addKeyToExtraMapping(MainActivity.EXTRA_ACTION, ActionBuilders.AndroidStringExtra.Builder().setValue(it).build()) }
        extras.forEach { (k, v) -> target.addKeyToExtraMapping(k, ActionBuilders.AndroidStringExtra.Builder().setValue(v).build()) }
        return clickable(ActionBuilders.LaunchAction.Builder().setAndroidActivity(target.build()).build(), id)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        SuspendToFutureAdapter.launchFuture {
            ResourceBuilders.Resources.Builder()
                .setVersion(RES_VERSION)
                .addIdToImageMapping(
                    RECORD,
                    ResourceBuilders.ImageResource.Builder()
                        .setAndroidResourceByResId(ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(R.drawable.ic_record).build())
                        .build(),
                )
                .addIdToImageMapping(
                    MIC,
                    ResourceBuilders.ImageResource.Builder()
                        .setAndroidResourceByResId(ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(R.drawable.ic_mic).build())
                        .build(),
                )
                .build()
        }
}

/** A watch-face shortcut: tap to talk. Shows "…" while Claude is working. */
class AskComplicationService : SuspendingComplicationDataSourceService() {
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? =
        data(request.complicationType, Ask.inFlight.value > 0)

    override fun getPreviewData(type: ComplicationType): ComplicationData? = data(type, false)

    private fun data(type: ComplicationType, working: Boolean): ComplicationData? {
        val description = PlainComplicationText.Builder("Ask Claude").build()
        val icon = Icon.createWithResource(this, R.drawable.ic_mic)
        val tap = talkIntent(this)
        return when (type) {
            ComplicationType.SHORT_TEXT ->
                ShortTextComplicationData.Builder(PlainComplicationText.Builder(if (working) "…" else "Ask").build(), description)
                    .setMonochromaticImage(MonochromaticImage.Builder(icon).build())
                    .setTapAction(tap)
                    .build()

            ComplicationType.MONOCHROMATIC_IMAGE ->
                MonochromaticImageComplicationData.Builder(MonochromaticImage.Builder(icon).build(), description)
                    .setTapAction(tap)
                    .build()

            ComplicationType.SMALL_IMAGE ->
                SmallImageComplicationData.Builder(SmallImage.Builder(Icon.createWithResource(this, R.drawable.ic_launcher), SmallImageType.ICON).build(), description)
                    .setTapAction(tap)
                    .build()

            else -> null
        }
    }
}

fun talkIntent(context: Context): PendingIntent = PendingIntent.getActivity(
    context,
    1,
    Intent(context, MainActivity::class.java)
        .putExtra(MainActivity.EXTRA_ACTION, MainActivity.ACTION_TALK),
    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
)

/** A watch-face shortcut that starts or stops a meeting recording on the phone; counts up while it records. */
class MeetingComplicationService : SuspendingComplicationDataSourceService() {
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? =
        data(request.complicationType, PhoneRecording.current(this).since)

    override fun getPreviewData(type: ComplicationType): ComplicationData? = data(type, null)

    private fun data(type: ComplicationType, since: Long?): ComplicationData? {
        val description = PlainComplicationText.Builder(if (since != null) "Stop the meeting recording" else "Record a meeting on the phone").build()
        val icon = Icon.createWithResource(this, if (since != null) R.drawable.ic_stop else R.drawable.ic_record)
        val tap = PendingIntent.getActivity(
            this,
            2,
            MeetingActivity.intent(this, start = since == null),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return when (type) {
            ComplicationType.SHORT_TEXT -> {
                val text = if (since != null) {
                    TimeDifferenceComplicationText.Builder(TimeDifferenceStyle.STOPWATCH, CountUpTimeReference(Instant.ofEpochMilli(since))).build()
                } else {
                    PlainComplicationText.Builder("Meet").build()
                }
                ShortTextComplicationData.Builder(text, description)
                    .setMonochromaticImage(MonochromaticImage.Builder(icon).build())
                    .setTapAction(tap)
                    .build()
            }

            ComplicationType.MONOCHROMATIC_IMAGE ->
                MonochromaticImageComplicationData.Builder(MonochromaticImage.Builder(icon).build(), description)
                    .setTapAction(tap)
                    .build()

            ComplicationType.SMALL_IMAGE ->
                SmallImageComplicationData.Builder(SmallImage.Builder(icon, SmallImageType.ICON).build(), description)
                    .setTapAction(tap)
                    .build()

            else -> null
        }
    }
}
