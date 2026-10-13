package dev.moonbone.pocketclaude.wear

import android.content.Context

data class Prompt(val label: String, val text: String, val pinned: Boolean = false)

/** One-tap requests: the calendar questions asked most from a wrist, plus whatever was pinned from History. */
object Prompts {
    val builtIn = listOf(
        Prompt("היום ביומן", "מה יש לי היום ביומן?"),
        Prompt("מה הבא", "מה הדבר הבא ביומן שלי?"),
        Prompt("מחר ביומן", "מה יש לי מחר ביומן?"),
        Prompt("השבוע", "מה נשאר לי ביומן השבוע?"),
        Prompt("Today", "What's on my calendar today?"),
        Prompt("What's next", "What's next on my calendar?"),
        Prompt("Tomorrow", "What's on my calendar tomorrow?"),
    )

    fun all(context: Context): List<Prompt> =
        Settings(context).pinned.map { Prompt(it, it, pinned = true) } + builtIn
}
