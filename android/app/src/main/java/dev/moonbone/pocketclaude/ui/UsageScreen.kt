package dev.moonbone.pocketclaude.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.UsageReport
import dev.moonbone.pocketclaude.UsageRun
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val PERIODS = listOf(1, 7, 30)

/** 12345 -> "12.3k", 1234567 -> "1.2M". */
private fun compact(n: Long): String = when {
    n >= 1_000_000 -> String.format(Locale.US, "%.1fM", n / 1_000_000.0)
    n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
    else -> n.toString()
}

private fun dollars(x: Double): String = if (x < 0.1 && x > 0) String.format(Locale.US, "$%.3f", x) else String.format(Locale.US, "$%.2f", x)

private fun seconds(ms: Long): String = String.format(Locale.US, "%.1fs", ms / 1000.0)

/** "claude-opus-4-5-20251101" -> "opus-4-5": the family and version, without the prefix and date. */
private fun shortModel(model: String): String = model.removePrefix("claude-").replace(Regex("-\\d{8}$"), "")

private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())

private fun clock(iso: String): String = try {
    TIME_FORMAT.format(Instant.parse(iso))
} catch (e: Exception) {
    iso
}

/** What the server's Claude runs weigh: tokens and the API-price estimate, over 1, 7 or 30 days. */
@Composable
fun UsageScreen() {
    val context = LocalContext.current
    val api = remember { Api(context) }
    var days by remember { mutableIntStateOf(7) }
    // The kinds' readable names come from the settings; without them the raw kind shows.
    var labels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var report by remember { mutableStateOf<UsageReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    // Counts up on each refresh tap, so the same period loads again.
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        try {
            labels = api.claudeSettings().kinds.associate { it.kind to it.label.ifEmpty { it.kind } }
        } catch (_: Exception) {
        }
    }
    LaunchedEffect(days, reload) {
        loading = true
        error = null
        try {
            report = api.usage(days)
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
        loading = false
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
                PERIODS.forEachIndexed { i, d ->
                    SegmentedButton(
                        selected = d == days,
                        onClick = { days = d },
                        shape = SegmentedButtonDefaults.itemShape(i, PERIODS.size),
                    ) { Text(if (d == 1) "1 day" else "$d days") }
                }
            }
            IconButton(onClick = { reload++ }, enabled = !loading) { Icon(Icons.Default.Refresh, "Refresh") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        val r = report
        if (r == null) {
            if (loading) Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            if (loading) Text("Refreshing…", style = MaterialTheme.typography.bodySmall)
            Summary(r)
            if (r.byDay.isNotEmpty()) {
                Text("Estimated cost per day", style = MaterialTheme.typography.titleMedium)
                DayChart(r)
            }
            if (r.byKind.isNotEmpty()) {
                Text("By kind", style = MaterialTheme.typography.titleMedium)
                r.byKind.forEach { k ->
                    Column {
                        Row {
                            Text(labels[k.kind] ?: k.kind, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(dollars(k.costUsd))
                        }
                        Text(
                            "${k.runs} runs" + (if (k.errors > 0) ", ${k.errors} failed" else "") +
                                " · context ${compact(k.avgContext)} / ${compact(k.maxContext)} tokens · avg ${seconds(k.avgMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (r.byModel.isNotEmpty()) {
                Text("By model", style = MaterialTheme.typography.titleMedium)
                r.byModel.forEach { m ->
                    Column {
                        Row {
                            Text(shortModel(m.model), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(dollars(m.costUsd))
                        }
                        Text(
                            "${m.runs} runs · ${compact(m.inputTokens)} in / ${compact(m.outputTokens)} out",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (r.recent.isNotEmpty()) {
                Text("Recent runs", style = MaterialTheme.typography.titleMedium)
                r.recent.forEachIndexed { i, run ->
                    if (i > 0) HorizontalDivider()
                    RecentRow(run, labels[run.kind] ?: run.kind)
                }
            }
            if (r.totals.runs == 0) Text("No Claude runs in this period.")
        }
        Text(
            "Costs are Claude Code's API-price estimate. On a subscription they show how heavy a run is, not what you pay.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Summary(r: UsageReport) {
    val t = r.totals
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(dollars(t.costUsd), style = MaterialTheme.typography.headlineMedium)
            Text("estimated cost", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("${t.runs} runs" + if (t.errors > 0) ", ${t.errors} failed" else "")
            Text("Tokens: ${compact(t.inputTokens)} in, ${compact(t.outputTokens)} out")
            Text("Cache: ${compact(t.cacheReadTokens)} read, ${compact(t.cacheWriteTokens)} written")
        }
    }
}

/** One bar per day, oldest first; labels are day/month, thinned out when there are many days. */
@Composable
private fun DayChart(r: UsageReport) {
    val bar = MaterialTheme.colorScheme.primary
    val max = (r.byDay.maxOfOrNull { it.costUsd } ?: 0.0).coerceAtLeast(0.0001)
    val n = r.byDay.size
    val step = if (n > 10) 5 else 1
    Column {
        Text(dollars(max), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Canvas(Modifier.fillMaxWidth().height(120.dp)) {
            val slot = size.width / n
            val barWidth = slot * 0.7f
            r.byDay.forEachIndexed { i, d ->
                val h = (size.height * (d.costUsd / max)).toFloat().coerceAtLeast(if (d.costUsd > 0) 2f else 0f)
                drawRoundRect(
                    color = bar,
                    topLeft = Offset(i * slot + (slot - barWidth) / 2, size.height - h),
                    size = Size(barWidth, h),
                    cornerRadius = CornerRadius(3f, 3f),
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            r.byDay.forEachIndexed { i, d ->
                // "2026-12-08" -> "08/12"
                val label = if (i % step == 0 || i == n - 1) "${d.day.takeLast(2)}/${d.day.substring(5, 7)}" else ""
                Text(
                    label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Visible,
                )
            }
        }
    }
}

@Composable
private fun RecentRow(run: UsageRun, label: String) {
    Column(Modifier.padding(vertical = 2.dp)) {
        Row {
            Text(clock(run.at), style = MaterialTheme.typography.bodyMedium)
            Text(
                " $label",
                Modifier.weight(1f),
                color = if (run.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!run.ok) Text("failed ", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Text(dollars(run.costUsd))
        }
        Text(
            "${shortModel(run.model)} · context ${compact(run.context)} · ${compact(run.inputTokens)} in / ${compact(run.outputTokens)} out · ${run.ms} ms",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
