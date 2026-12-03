package dev.moonbone.pocketclaude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.agent.PurchaseRecord
import kotlinx.coroutines.CancellationException

/**
 * What the assistant bought or paid: each with its date, who was paid, the amount and the
 * confirmation number, and the screenshots kept from the payment page and the confirmation.
 */
@Composable
fun PaymentsScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var list by remember { mutableStateOf<List<PurchaseRecord>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        try {
            list = Api(context).purchases()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = e.message ?: e.toString()
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Payment history", style = MaterialTheme.typography.titleLarge)
        }
        val items = list
        when {
            error != null -> Text("Couldn't load the history: $error", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            items == null -> CircularProgressIndicator(Modifier.padding(16.dp))
            items.isEmpty() -> Text("Nothing paid through the assistant yet.", modifier = Modifier.padding(16.dp))
            else -> LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(items, key = { it.id }) { PaymentCard(it) }
            }
        }
    }
}

@Composable
private fun PaymentCard(p: PurchaseRecord) {
    val paid = p.status == "ordered"
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val who = p.bill?.payee?.takeIf { it.isNotBlank() } ?: p.host
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(who, style = contentDirection(MaterialTheme.typography.titleMedium), modifier = Modifier.weight(1f))
                val total = p.result?.total?.takeIf { it.isNotBlank() } ?: listOfNotNull(p.summary?.total, p.summary?.currency).joinToString(" ")
                Text(total, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Text(
                listOfNotNull(
                    (p.updated ?: p.created)?.take(10),
                    if (paid) "Paid" else if (p.needsCheck) "May have gone through: check" else "Failed",
                    p.result?.orderNumber?.takeIf { it.isNotBlank() }?.let { "Confirmation $it" },
                    p.host.takeIf { it != who },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = if (paid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
            p.bill?.subject?.takeIf { it.isNotBlank() }?.let { Field("Bill", listOfNotNull(it, p.bill.invoice?.takeIf { i -> i.isNotBlank() }?.let { i -> "invoice $i" }).joinToString(", ")) }
            if (p.bill == null) p.request?.takeIf { it.isNotBlank() }?.let { Field("What", it) }
            (p.result?.message ?: p.error)?.takeIf { it.isNotBlank() }?.let { SelectionContainer { Text(it, style = contentDirection(MaterialTheme.typography.bodyMedium)) } }
            ShotRow(p.id, p.orderShots, "Confirmation")
            ShotRow(p.id, p.shots, "Before paying")
        }
    }
}
