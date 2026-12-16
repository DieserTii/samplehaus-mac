package app.tubehaus.sampling.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.ui.tr

/**
 * Alle je benutzten Tags zur Auswahl ([all]: Tag und die Zahl seiner Notizen, haeufigste zuerst):
 * ein Suchfeld filtert, ein Tipp waehlt ab oder an, "Übernehmen" schreibt die Auswahl in das
 * Tags-Feld. So bleiben die Vorschlaege im Formular klein und trotzdem ist jedes je benutzte
 * Tag erreichbar — nicht nur die zehn haeufigsten.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagPickerDialog(
    all: List<Pair<String, Int>>,
    initial: List<String>,
    onApply: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    // kleingeschrieben wie im Store (topTags/allTags zaehlen klein zusammen)
    val chosen = remember { mutableStateListOf<String>().also { it.addAll(initial.map { s -> s.lowercase() }) } }
    var query by remember { mutableStateOf("") }
    val visible = if (query.isBlank()) all else all.filter { it.first.contains(query.lowercase(), true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Alle Tags (${all.size})") },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(query, { query = it }, label = { Text("Suchen") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                FlowRow(
                    Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((tag, count) in visible) {
                        FilterChip(
                            selected = tag in chosen,
                            onClick = { if (tag in chosen) chosen.remove(tag) else chosen.add(tag) },
                            label = { Text(if (count > 1) "$tag ×$count" else tag, fontSize = 13.sp) },
                        )
                    }
                    if (visible.isEmpty()) Text(
                        if (query.isBlank()) "Noch keine Tags" else "Kein Tag passt zu „$query“",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply(chosen.toList()) }) { Text("Übernehmen") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}
