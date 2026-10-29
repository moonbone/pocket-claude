package dev.moonbone.pocketclaude.tasks

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.CheckBox
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.state.GlanceStateDefinition
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.MainActivity
import dev.moonbone.pocketclaude.R
import dev.moonbone.pocketclaude.TaskItem
import kotlinx.serialization.builtins.ListSerializer

/**
 * Home screen widget (sized for 3×2): the open tasks, in progress first, each with a checkbox
 * that marks it done. Tapping a task opens it in the app. The widget can't reach the server
 * itself, so the task list is kept in its state and pushed by whoever just fetched it: the
 * Tasks tab, the hourly worker, and the widget's own buttons.
 */
class TasksWidget : GlanceAppWidget() {
    override val stateDefinition: GlanceStateDefinition<*> = PreferencesGlanceStateDefinition

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent { GlanceTheme { Content(context) } }
    }

    @Composable
    private fun Content(context: Context) {
        val stored = currentState<Preferences>()[KEY_TASKS]
        val tasks = stored?.let { runCatching { Api.json.decodeFromString(LIST, it) }.getOrNull() }.orEmpty()
            .filter { it.status != "done" }
            .sortedBy { if (it.status == "doing") 0 else 1 }
        val colors = GlanceTheme.colors

        Column(
            GlanceModifier.fillMaxSize().appWidgetBackground().background(colors.widgetBackground)
                .cornerRadius(20.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (stored == null) "Tasks" else "Tasks · ${tasks.size}",
                    style = TextStyle(color = colors.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold),
                    modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity(openApp(context, null))),
                )
                Image(
                    ImageProvider(R.drawable.ic_refresh),
                    "Refresh",
                    colorFilter = ColorFilter.tint(colors.onSurfaceVariant),
                    modifier = GlanceModifier.size(32.dp).padding(6.dp).clickable(actionRunCallback<RefreshAction>()),
                )
                Image(
                    ImageProvider(R.drawable.ic_add),
                    "Add a task",
                    colorFilter = ColorFilter.tint(colors.primary),
                    modifier = GlanceModifier.size(32.dp).padding(4.dp).clickable(actionStartActivity(openApp(context, null))),
                )
            }
            when {
                stored == null -> Hint("Open the app once to load your tasks")
                tasks.isEmpty() -> Hint("Nothing open 🎉")
                else -> LazyColumn(GlanceModifier.fillMaxSize()) {
                    items(tasks, itemId = { it.id.hashCode().toLong() }) { TaskRow(context, it) }
                }
            }
        }
    }

    @Composable
    private fun Hint(text: String) {
        Text(text, style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 13.sp), modifier = GlanceModifier.padding(top = 8.dp))
    }

    @Composable
    private fun TaskRow(context: Context, task: TaskItem) {
        val doing = task.status == "doing"
        Row(GlanceModifier.fillMaxWidth().padding(vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            CheckBox(
                checked = false,
                onCheckedChange = actionRunCallback<MarkDoneAction>(actionParametersOf(TASK_ID to task.id)),
            )
            Spacer(GlanceModifier.width(2.dp))
            Text(
                (if (doing) "▶ " else "") + task.title,
                maxLines = 1,
                style = TextStyle(
                    color = if (doing) GlanceTheme.colors.primary else GlanceTheme.colors.onSurface,
                    fontSize = 14.sp,
                    fontWeight = if (doing) FontWeight.Medium else FontWeight.Normal,
                ),
                modifier = GlanceModifier.defaultWeight().clickable(actionStartActivity(openApp(context, task.id))),
            )
        }
    }

    companion object {
        private val KEY_TASKS = stringPreferencesKey("tasks")
        private val LIST = ListSerializer(TaskItem.serializer())
        val TASK_ID = ActionParameters.Key<String>("taskId")

        /** The task id goes in the data too, so each row's PendingIntent stays distinct. */
        fun openApp(context: Context, taskId: String?) = Intent(context, MainActivity::class.java)
            .setData(Uri.parse("pocketclaude://tasks/${taskId.orEmpty()}"))
            .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_TASKS)
            .apply { taskId?.let { putExtra(MainActivity.EXTRA_TASK, it) } }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        /** Shows [tasks] on every placed widget. */
        suspend fun publish(context: Context, tasks: List<TaskItem>) {
            val ids = GlanceAppWidgetManager(context).getGlanceIds(TasksWidget::class.java)
            if (ids.isEmpty()) return
            val json = Api.json.encodeToString(LIST, tasks)
            ids.forEach { id ->
                updateAppWidgetState(context, id) { it[KEY_TASKS] = json }
                TasksWidget().update(context, id)
            }
        }

        /** Fetches the tasks and shows them; failures leave the widget as it was. */
        suspend fun refresh(context: Context) {
            runCatching { publish(context, Api(context).tasks()) }
        }
    }
}

class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        TasksWidget.refresh(context)
    }
}

class MarkDoneAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val id = parameters[TasksWidget.TASK_ID] ?: return
        runCatching { Api(context).updateTask(id, status = "done") }
        TasksWidget.refresh(context)
    }
}

class TasksWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = TasksWidget()

    override fun onUpdate(context: Context, appWidgetManager: android.appwidget.AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        // A newly placed widget starts empty: load the tasks in the background.
        WorkManager.getInstance(context).enqueueUniqueWork(
            "tasks-widget-refresh",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<WidgetRefreshWorker>().build(),
        )
    }
}

class WidgetRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        TasksWidget.refresh(applicationContext)
        return Result.success()
    }
}
