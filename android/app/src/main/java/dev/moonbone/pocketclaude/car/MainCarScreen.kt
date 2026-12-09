package dev.moonbone.pocketclaude.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.coroutineScope
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.R
import dev.moonbone.pocketclaude.TaskItem
import dev.moonbone.pocketclaude.agent.AgentReminder
import dev.moonbone.pocketclaude.agent.AgentState
import dev.moonbone.pocketclaude.agent.localTime
import dev.moonbone.pocketclaude.ui.placeWhen
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the car shows once loaded: the numbers and lists behind the rows. */
private class CarData(val state: AgentState, val tasks: List<TaskItem>)

/** The first screen: record to the assistant first, then what is waiting, then a quick action. */
class MainCarScreen(carContext: CarContext, private val session: PocketCarSession) : Screen(carContext) {
    private var data: CarData? = null
    private var error: String? = null
    private var loading: Job? = null

    init {
        // Coming back from recording or an answer, what the assistant did meanwhile shows.
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) = load()
        })
    }

    private fun load() {
        if (loading?.isActive == true) return
        loading = lifecycle.coroutineScope.launch {
            try {
                val api = Api(carContext)
                data = CarData(api.agent(), api.tasks())
                error = null
            } catch (e: Exception) {
                error = e.message ?: "אין חיבור לשרת"
            }
            invalidate()
        }
    }

    private fun micIcon() = CarIcon.Builder(IconCompat.createWithResource(carContext, R.drawable.ic_mic))
        .setTint(CarColor.DEFAULT).build()

    private fun record() = screenManager.push(RecordCarScreen(carContext, session))

    override fun onGetTemplate(): Template {
        val builder = ListTemplate.Builder().setTitle("Pocket Claude").setHeaderAction(Action.APP_ICON)
        val loaded = data
        if (loaded == null && error == null) return builder.setLoading(true).build()

        val mic = Action.Builder().setIcon(micIcon()).setOnClickListener { record() }.build()
        builder.setActionStrip(ActionStrip.Builder().addAction(mic).build())

        // The host allows only so many rows; what is cut is the reminders and tasks, never the
        // record row or the quick action.
        val limit = carContext.getCarService(ConstraintManager::class.java)
            .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)
        val recordRow = Row.Builder().setTitle("הקלטת הודעה לעוזר").setImage(micIcon(), Row.IMAGE_TYPE_ICON)
            .setOnClickListener { record() }.build()
        val coffeeRow = Row.Builder().setTitle("הדלקת מכונת הקפה")
            .setOnClickListener { screenManager.push(CommandCarScreen(carContext, session, "תדליק את מכונת הקפה")) }.build()

        // The screen shows about three rows without scrolling, which the driver won't do: the two
        // things to do come first, then what's waiting, then the reminders and tasks to read.
        val rows = mutableListOf<Row>(recordRow, coffeeRow)
        error?.let { rows += Row.Builder().setTitle(it).build() }
        loaded?.let { rows += waiting(it) }
        val info = loaded?.let { infoRows(it) }.orEmpty()
        rows += info.take((limit - rows.size).coerceAtLeast(0))
        return builder.setSingleList(ItemList.Builder().apply { rows.take(limit).forEach { addItem(it) } }.build()).build()
    }

    private fun waiting(d: CarData): List<Row> {
        val n = d.state.actions.count { it.approvable }
        if (n == 0) return emptyList()
        return listOf(
            Row.Builder().setTitle("ממתינים לאישור: $n").addText("באפליקציה בטלפון")
                .setOnClickListener {
                    screenManager.push(CarMessageScreen(carContext, "את האישורים עושים באפליקציה בטלפון, לא ברכב."))
                }.build(),
        )
    }

    /** Up to three upcoming reminders, then up to three open tasks. */
    private fun infoRows(d: CarData): List<Row> {
        val reminders = d.state.reminders.filter { it.state == "scheduled" }
            .sortedWith(compareBy<AgentReminder> { it.place != null }.thenBy { it.at.orEmpty() })
            .take(3)
            .map { r ->
                val whenText = r.place?.let { placeWhen(it) } ?: localTime(r.at)
                Row.Builder().setTitle(r.text).addText(whenText).build()
            }
        val tasks = d.tasks.filter { it.status != "done" }
            .sortedBy { if (it.status == "doing") 0 else 1 }
            .take(3)
            .map { Row.Builder().setTitle(it.title).addText(if (it.status == "doing") "בעבודה" else "לביצוע").build() }
        return reminders + tasks
    }
}
