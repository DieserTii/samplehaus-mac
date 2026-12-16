package app.tubehaus.sampling.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.tubehaus.sampling.sync.ObsidianExporter
import app.tubehaus.ui.AppState
import app.tubehaus.ui.tr
import kotlinx.coroutines.launch

/**
 * WAV-Export: einstellbarer Ausschnitt des laufenden Videos als WAV-Datei (Desktop dekodiert ihn
 * per mpv in Original-Sample-Rate und Stereo, wie es MPC und SP-404 erwarten). Start ist die
 * aktuelle Abspielposition (frei eingenbar), die Länge in Sekunden — oder „Komplett" für die
 * ganze Audio-Datei des Videos; gespeichert wird in den WAV-Ordner aus den
 * Sample-Einstellungen, standardmäßig Musik\SampleHaus.
 */
@Composable
fun WavExportDialog(app: AppState, title: String, channel: String, positionMs: () -> Long, onDismiss: () -> Unit) {
    // Desktop (Main.kt) fragt app.typing ab: solange dieser Dialog offen ist, keine Player-Kurztasten
    DisposableEffect(Unit) { app.typing.value++; onDispose { app.typing.value-- } }
    val scope = rememberCoroutineScope()
    val settings by app.sampling.settings.collectAsState()
    var start by remember { mutableStateOf(formatStamp(positionMs() / 1000.0)) }
    var seconds by remember { mutableStateOf("30") }
    // Komplett-Option: statt eines Ausschnitts die ganze Audio-Datei des Videos exportieren
    var full by remember { mutableStateOf(false) }
    val durationMs = app.player.state.value.durationMs
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf("") }

    val body: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("WAV-Export", style = MaterialTheme.typography.titleMedium)
            Text(cleanSongTitle(title, channel), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(start, { start = it; error = "" }, label = { Text("Start (mm:ss)") },
                    singleLine = true, enabled = !busy && !full, modifier = Modifier.weight(1f))
                OutlinedTextField(seconds, { seconds = it; error = "" }, label = { Text("Länge (s)") },
                    singleLine = true, enabled = !busy && !full, modifier = Modifier.weight(0.6f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (s in listOf(5, 10, 15, 30, 60)) {
                    FilterChip(selected = !full && seconds == s.toString(), onClick = { full = false; seconds = s.toString() },
                        enabled = !busy, label = { Text("$s s") })
                }
                FilterChip(selected = full, onClick = { full = !full },
                    enabled = !busy && durationMs > 0,
                    label = { Text("Komplett" + if (durationMs > 0) " (" + formatStamp(durationMs / 1000.0) + ")" else "") })
            }
            val dir = settings.wavPath.ifBlank { app.platform.wavDir }.trimEnd('/', '\\')
            if (dir.isNotBlank()) Text("Ordner: $dir", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (busy) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.padding(top = 4.dp))
                Text("$progress von ${if (full) (durationMs / 1000).toInt() else (seconds.toIntOrNull() ?: 0)} s gelesen", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (error.isNotEmpty()) Text(error, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.align(Alignment.End)) {
                TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("Cancel")) }
                Button(enabled = !busy, onClick = {
                    // Komplett: die ganze Datei ab 0 (Dauer aus dem Player); Ausschnitt: Start + Länge
                    val sec = if (full) ((durationMs / 1000).coerceAtLeast(1)).toInt()
                              else seconds.trim().toIntOrNull()?.coerceIn(1, 600) ?: 30
                    val startSec = if (full) 0.0 else parseTimestamp(start) ?: (positionMs() / 1000.0)
                    val name = ObsidianExporter.safeFileName(cleanSongTitle(title, channel)) +
                        (if (full) "" else " " + formatStamp(startSec).replace(":", ".")) + ".wav"
                    val dest = "$dir/$name"
                    busy = true; error = ""; progress = 0
                    scope.launch {
                        val ok = app.platform.exportWav((startSec * 1000).toLong(), sec, dest) { p -> progress = p }
                        busy = false
                        if (ok) {
                            onDismiss()
                            app.toast(tr("Saved: ") + dest, "Ordner öffnen") { app.platform.openScreenshot(dir) }
                        } else {
                            val why = app.platform.lastExtractError
                            error = "Export fehlgeschlagen" + if (why.isNotBlank()) ": $why" else ""
                        }
                    }
                }) { Text("Exportieren") }
            }
        }
    }
    // Desktop: Textfelder in einem ModalBottomSheet schließen sich beim ersten Tastendruck
    // (compose-multiplatform #3703), deshalb dort ein eigenes Dialogfenster
    if (app.platform.touch) ModalBottomSheet(onDismissRequest = onDismiss) { body() }
    else Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.widthIn(max = 560.dp), shape = RoundedCornerShape(16.dp)) { body() }
    }
}
