package dev.moonbone.pocketclaude

import kotlinx.serialization.Serializable

/** One kind of Claude run; [model] is the owner's choice, null for the recommended one. */
@Serializable
data class ClaudeKind(
    val kind: String,
    val label: String = "",
    val description: String = "",
    val recommended: String = "",
    val model: String? = null,
    val effective: String = "",
)

@Serializable
data class ClaudeSettings(
    val effort: String = "",
    val efforts: List<String> = emptyList(),
    val models: List<String> = emptyList(),
    val kinds: List<ClaudeKind> = emptyList(),
)

/** A kind mapped to null goes back to the recommended model, so nulls are written out. */
@Serializable
data class ClaudeSettingsPatch(val effort: String? = null, val kinds: Map<String, String?>? = null)

/** Claude Code's API-price estimate: with a subscription it measures weight, not a bill. */
@Serializable
data class UsageTotals(
    val runs: Int = 0,
    val errors: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val costUsd: Double = 0.0,
)

@Serializable
data class UsageKind(
    val kind: String,
    val runs: Int = 0,
    val errors: Int = 0,
    val costUsd: Double = 0.0,
    val avgContext: Long = 0,
    val maxContext: Long = 0,
    val avgMs: Long = 0,
)

@Serializable
data class UsageModel(
    val model: String,
    val runs: Int = 0,
    val costUsd: Double = 0.0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
)

@Serializable
data class UsageDay(val day: String, val runs: Int = 0, val costUsd: Double = 0.0)

@Serializable
data class UsageRun(
    val at: String,
    val kind: String = "",
    val model: String = "",
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** The tokens the run sent in its largest turn: input + cache read + cache write. */
    val context: Long = 0,
    val costUsd: Double = 0.0,
    val ms: Long = 0,
    val ok: Boolean = true,
)

@Serializable
data class UsageReport(
    val totals: UsageTotals = UsageTotals(),
    val byKind: List<UsageKind> = emptyList(),
    val byModel: List<UsageModel> = emptyList(),
    val byDay: List<UsageDay> = emptyList(),
    val recent: List<UsageRun> = emptyList(),
)
