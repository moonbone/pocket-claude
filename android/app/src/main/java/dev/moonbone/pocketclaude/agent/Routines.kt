package dev.moonbone.pocketclaude.agent

import kotlinx.serialization.Serializable

/** A tool a routine may use when it runs, as the server names it: an id for the icon, a label to read. */
@Serializable
data class RoutineScope(val id: String = "", val label: String = "")

/** How the last run of a routine ended; [text] is what it reported. */
@Serializable
data class RoutineRun(val at: String? = null, val ok: Boolean = true, val text: String? = null)

/** `GET /agent/routines`: something the assistant does once at a set time or on a schedule. */
@Serializable
data class Routine(
    val id: String = "",
    val title: String = "",
    val instruction: String = "",
    /** The schedule in words, as the server wrote it. */
    val `when`: String = "",
    val scopes: List<RoutineScope> = emptyList(),
    /** pending (waits for the owner's approval), active, paused or done. */
    val state: String = "pending",
    val lastRun: RoutineRun? = null,
    val nextRun: String? = null,
    val runs: Int = 0,
)

@Serializable
data class RoutineList(val routines: List<Routine> = emptyList())

@Serializable
data class RoutineStateRequest(val state: String)
