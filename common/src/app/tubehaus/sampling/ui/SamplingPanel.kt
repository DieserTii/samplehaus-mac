package app.tubehaus.sampling.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import app.tubehaus.engine.Sys
import app.tubehaus.engine.Video
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.sampling.store.SamplingSettings
import app.tubehaus.sampling.sync.ObsidianExporter
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Screen
import app.tubehaus.ui.tr
import okio.FileSystem
import okio.Path.Companion.toPath

/** der Song-Schluessel, unter dem die Notizen dieses Songs liegen: getSongKey() aus shared.js der Erweiterung */
internal fun sampleSongKey(title: String): String = title.trim().lowercase()

/** "1:23" oder "1:02:03" -> Sekunden; null wenn unlesbar */
internal fun parseTimestamp(s: String): Double? {
    val parts = s.trim().split(":")
    if (parts.isEmpty() || parts.size > 3) return null
    var t = 0.0
    for (p in parts) {
        val v = p.toDoubleOrNull() ?: return null
        if (v < 0) return null
        t = t * 60 + v
    }
    return t
}

internal fun formatStamp(sec: Double): String {
    val s = sec.toInt(); val h = s / 3600; val m = (s % 3600) / 60; val r = s % 60
    val pad = { n: Int -> if (n < 10) "0$n" else "$n" }
    return if (h > 0) "$h:" + pad(m) + ":" + pad(r) else "$m:" + pad(r)
}

/**
 * Raeumt den Videotitel fuer die Notiz auf: YouTube-Anhaenge wie "(Official Audio)", "[HD]" oder
 * "(Remastered 2012)" fallen weg, ebenso der Kanalname am Ende ("Song - Kanal", "Song | Kanal";
 * bei "Kuenstler - Topic"-Kanaelen ohne das " - Topic"). Jahre, (Live), (Mono) und andere
 * inhaltliche Angaben bleiben stehen; bleibt nichts Brauchbares uebrig, der Originaltitel.
 */
internal fun cleanSongTitle(title: String, channel: String = ""): String {
    var t = title.trim()
    val ch = channel.trim().removeSuffix("- Topic").trim()
    if (ch.length >= 3) {
        val cut = Regex("""\s*[-–—|_]+\s*""" + Regex.escape(ch) + """\s*$""", RegexOption.IGNORE_CASE)
        val rest = t.replace(cut, "").trim()
        if (rest.length >= 4) t = rest
    }
    t = t.replace(Regex(
        """\s*[\(\[\{]\s*(official\s+)?(music\s+)?(audio|video|visualizer|lyrics?(\s+video)?|mv|hd|hq|4k|remaster(ed)?(\s+\d{4})?|full\s+album(\s+\d{4})?|45\s*rpm)\s*[\)\]\}]""",
        RegexOption.IGNORE_CASE), "")
    t = t.replace(Regex("""\s*[\(\[\{]\s*[\)\]\}]"""), "")
        .replace(Regex("""\s{2,}"""), " ")
        .trim(' ', '-', '|', '–', '—', '_')
    return t.ifBlank { title.trim() }
}

/**
 * Cover fuer den Obsidian-Export: der aktuelle Videoframe als PNG, direkt in den Vault-Ordner auf
 * der Festplatte geschrieben (obsidian:// kann keine Bilddaten, das Bild muss im Vault liegen),
 * eingebettet als "![[Titel.png]]". Ein Bild pro Song (gleicher Name wird ueberschrieben), leer
 * ohne Pfad-Einstellung, ohne laufendes Video oder wenn der Schreibvorgang scheitert.
 */
internal suspend fun coverEmbed(app: AppState, s: SamplingSettings, songTitle: String): String {
    if (s.vaultPath.isBlank()) return ""
    val tmp = app.platform.cacheDir / "screenshot.png"
    if (!app.player.screenshot(tmp.toString())) return ""
    return try {
        val name = ObsidianExporter.safeFileName(songTitle) + ".png"
        val target = s.vaultPath.toPath() / s.folder / name
        target.parent?.let { FileSystem.SYSTEM.createDirectories(it) }
        FileSystem.SYSTEM.copy(tmp, target)
        "![[${name}]]"
    } catch (_: Exception) { "" }
}

/**
 * Die Samples direkt unter dem Video (anstelle der Kommentare): oben das Erfassungsformular wie im
 * Popup der Erweiterung, dauerhaft sichtbar; darunter alle Notizen dieses Songs, die neueste oben.
 * Timestamp antippen springt im Video, Bearbeiten und Loeschen je Notiz.
 */
@Composable
fun SamplingPanel(app: AppState, videoId: String, title: String, channel: String = "") {
    val scope = rememberCoroutineScope()
    val payload by app.sampling.store.data.collectAsState()
    val settings by app.sampling.settings.collectAsState()
    // chronologisch, die neueste oben
    val notes = payload.history[sampleSongKey(title)].orEmpty().sortedByDescending { it.createdAt }

    var settingsOpen by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<SamplingNote?>(null) }
    var confirmDelete by remember { mutableStateOf<SamplingNote?>(null) }
    var wavOpen by remember { mutableStateOf(false) }
    // Batch-Export "Alle -> Obsidian": laeuft gerade? Ergebnis als Kurzmeldung
    var obsidianBatch by remember { mutableStateOf("") }
    var obsidianBusy by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Samples") + if (notes.isNotEmpty()) " (${notes.size})" else "",
                 fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            // Batch wie in der Erweiterung: alle noch nicht gesendeten Eintraege aller Songs,
            // pro Eintrag eine eigene obsidian://-URI (kurze Links), danach als gesendet markieren
            if (settings.vault.isNotBlank()) TextButton(enabled = !obsidianBusy, onClick = {
                scope.launch {
                    obsidianBusy = true
                    obsidianBatch = "Sende…"
                    val pending = app.sampling.store.allNotes().filter { !it.inObsidian }
                    if (pending.isEmpty()) { obsidianBatch = "Alles schon in Obsidian"; obsidianBusy = false }
                    else {
                        val exporter = ObsidianExporter(
                            app.platform::openExternal, settings.vault, settings.folder,
                            settings.template.ifBlank { ObsidianExporter.DEFAULT_TEMPLATE },
                        )
                        val sent = mutableSetOf<String>()
                        // zwei Wege: mit gesetztem Vault-Pfad direkt in die Dateien schreiben
                        // (zuverlaessig, Deeplinks gehen in Serien leicht verloren), sonst wie
                        // bisher Notiz fuer Notiz als obsidian://-Link - nur mit mehr Abstand,
                        // damit Obsidian keine verwirft
                        val root = settings.vaultPath.trim()
                        if (root.isNotBlank()) {
                            for (n in pending) {
                                val ok = exporter.exportToVaultDir(
                                    n, n.dateTime.ifBlank { Sys.deDate(app.sampling.nowMs()) },
                                    dopenessText(app.sampling.store.rating(n.songKey)),
                                    "", root.toPath(),
                                )
                                if (ok) sent.add(n.id)
                            }
                        } else {
                            for (n in pending) {
                                // wie beim erneuten Senden einer Notiz: Datum der Notiz, nicht das heutige
                                val ok = exporter.export(
                                    n, n.dateTime.ifBlank { Sys.deDate(app.sampling.nowMs()) },
                                    dopenessText(app.sampling.store.rating(n.songKey)),
                                )
                                if (ok) {
                                    sent.add(n.id)
                                    delay(1000) // Obsidian verwirft Links, die zu schnell hintereinander kommen
                                }
                            }
                        }
                        app.sampling.store.markObsidianSent(sent, app.sampling.nowMs())
                        obsidianBatch = if (root.isNotBlank()) "${sent.size} von ${pending.size} in den Vault geschrieben"
                                        else "${sent.size} von ${pending.size} gesendet"
                        obsidianBusy = false
                    }
                }
            }) { Text("Alle → Obsidian") }
            if (obsidianBatch.isNotEmpty()) Text(obsidianBatch, style = MaterialTheme.typography.labelSmall)
            // ähnliche Musik: Radio + Graben aus den Tags, nur über YouTube
            TextButton(onClick = { app.go(Screen.Similar(videoId, title)) }) { Text(tr("Similar music")) }
            // Ausschnitt als WAV speichern (Desktop: mpv dekodiert ihn)
            if (app.platform.canExportWav) TextButton(onClick = { wavOpen = true }) { Text("WAV") }
            TextButton(onClick = { settingsOpen = true }) { Text(tr("Settings")) }
        }
        // das Erfassungsformular wie im Popup der Erweiterung: dauerhaft sichtbar, kein Aufklappen
        val songKey = sampleSongKey(title)
        // Desktop (Main.kt) fragt app.typing ab: solange ein Feld dieses Formulars fokussiert ist,
        // keine Player-Kurztasten ("t" schaltete sonst den Theater-Modus um, Leertaste pausierte, ...)
        var formFocus by remember { mutableStateOf(false) }
        DisposableEffect(Unit) { onDispose { if (formFocus) app.typing.value-- } }
        Box(Modifier.onFocusChanged { f ->
            if (f.hasFocus != formFocus) {
                formFocus = f.hasFocus
                app.typing.value += if (f.hasFocus) 1 else -1
            }
        }) {
        SamplingNoteForm(
            videoId = videoId,
            title = title,
            channel = channel,
            positionMs = { app.player.state.value.positionMs },
            speed = { app.player.state.value.speed },
            topTags = app.sampling.store.topTags(100),
            allTags = app.sampling.store.allTags(),
            nowMillis = { app.sampling.nowMs() },
            onSave = { n -> scope.launch { saveNote(app, n) } },
            onObsidian = if (settings.vault.isNotBlank()) { n ->
                scope.launch {
                    saveNote(app, n)
                    // Cover-Screenshot des aktuellen Frames, wenn der Vault-Pfad gesetzt ist
                    val shot = coverEmbed(app, settings, n.title)
                    // wie im Plugin: frisch gespeicherte Notizen bekommen das heutige Datum ins Markdown
                    val ok = ObsidianExporter(
                        app.platform::openExternal, settings.vault, settings.folder,
                        settings.template.ifBlank { ObsidianExporter.DEFAULT_TEMPLATE },
                    ).export(n, Sys.deDate(app.sampling.nowMs()), dopenessText(app.sampling.store.rating(songKey)), shot)
                    if (ok) app.sampling.store.upsert(n.copy(inObsidian = true, updatedAt = app.sampling.nowMs()))
                }
            } else null,
            keyFormat = settings.keyFormat,
            bpmCenter = when (settings.bpmRange) { "hiphop" -> 90.0; "dance" -> 128.0; else -> 100.0 },
            extractAudio = app.platform::extractAudio,
            rating = app.sampling.store.rating(songKey),
            onRating = { stars -> scope.launch { app.sampling.store.setRating(songKey, stars, app.sampling.nowMs()) } },
        )
        }
        if (notes.isEmpty()) {
            Text(tr("No samples yet"), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                 modifier = Modifier.padding(top = 8.dp))
        }
        for (n in notes) {
            NoteRow(
                n = n,
                canObsidian = settings.vault.isNotBlank(),
                onSeek = { sec -> app.player.seekTo((sec * 1000).toLong()) },
                onObsidian = {
                    scope.launch {
                        // Cover-Screenshot des aktuellen Frames, wenn der Vault-Pfad gesetzt ist
                        val shot = coverEmbed(app, settings, n.title)
                        // wie im Plugin beim erneuten Senden: Datum der Notiz, nicht das heutige
                        val ok = ObsidianExporter(
                            app.platform::openExternal, settings.vault, settings.folder,
                            settings.template.ifBlank { ObsidianExporter.DEFAULT_TEMPLATE },
                        ).export(n, n.dateTime.ifBlank { Sys.deDate(app.sampling.nowMs()) }, dopenessText(app.sampling.store.rating(n.songKey)), shot)
                        if (ok) app.sampling.store.upsert(n.copy(inObsidian = true, updatedAt = app.sampling.nowMs()))
                    }
                },
                onEdit = { edit = n },
                onDelete = { confirmDelete = n },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant, thickness = 0.5.dp)
        }
    }

    edit?.let { n ->
        // Desktop: waehrend des Bearbeitens keine Player-Kurztasten und kein Esc-zurueck (app.typing, Main.kt)
        DisposableEffect(Unit) { app.typing.value++; onDispose { app.typing.value-- } }
        EditNoteDialog(
            n = n,
            topTags = app.sampling.store.topTags(),
            allTags = app.sampling.store.allTags(),
            nowMillis = { app.sampling.nowMs() },
            onSave = { changed ->
                scope.launch {
                    app.sampling.store.upsert(changed)
                    edit = null
                }
            },
            onCancel = { edit = null },
        )
    }
    confirmDelete?.let { n ->
        DisposableEffect(Unit) { app.typing.value++; onDispose { app.typing.value-- } }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(tr("Delete note")) },
            text = { Text(tr("This sample note is deleted on this device and, via sync, everywhere.")) },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        app.sampling.store.delete(n, app.sampling.nowMs())
                        confirmDelete = null
                    }
                }) { Text(tr("Delete")) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(tr("Cancel")) } },
        )
    }
    if (settingsOpen) SamplingSettingsSheet(app, onDismiss = { settingsOpen = false })
    if (wavOpen) WavExportDialog(app, title, channel, { app.player.state.value.positionMs }) { wavOpen = false }
}

/**
 * Eine neue Notiz speichern und das Video in die Playlist "kommentiert" legen: jedes Video,
 * zu dem es eine Notiz gibt, laesst sich so in der Bibliothek wiederfinden.
 */
private suspend fun saveNote(app: AppState, n: SamplingNote) {
    app.sampling.store.upsert(n)
    val v = app.playback.video ?: return
    val id = app.store.lib.value.playlists.entries
        .firstOrNull { it.value.title.trim().equals("kommentiert", ignoreCase = true) }?.key
        ?: app.store.newPlaylist("kommentiert", v)
    if (!app.store.inList(id, v.id)) app.store.setInList(id, v, true)
}

@Composable
private fun NoteRow(
    n: SamplingNote,
    canObsidian: Boolean,
    onSeek: (Double) -> Unit,
    onObsidian: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // der Timestamp springt dorthin, gros genug zum Antippen
            Text(formatStamp(parseTimestamp(n.timestamp) ?: 0.0),
                 color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                 modifier = Modifier.clickable(onClick = { parseTimestamp(n.timestamp)?.let(onSeek) }))
            if (n.bpm.isNotBlank()) Text("  ·  ${n.bpm} BPM", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (n.musicKey.isNotBlank()) Text("  ·  ${n.musicKey}", fontSize = 13.sp, fontWeight = FontWeight.Bold)
            if (n.speed.isNotBlank() && n.speed != "1") Text("  ·  ${n.speed}×", fontSize = 12.sp)
            Spacer(Modifier.weight(1f))
            if (canObsidian) TextButton(onClick = onObsidian) { Text(tr("Obsidian")) }
            TextButton(onClick = onEdit) { Text(tr("Edit")) }
            TextButton(onClick = onDelete) { Text(tr("Delete")) }
        }
        if (n.tags.isNotBlank()) Text(n.tags, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
             modifier = Modifier.padding(top = 2.dp))
        if (n.notes.isNotBlank()) Text(n.notes, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
        if (n.dateTime.isNotBlank() || n.inObsidian) Text(
            n.dateTime.ifBlank { "-" } + if (n.inObsidian) " · ✅ in Obsidian" else "",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
    }
}

/** eine Notiz bearbeiten: Timestamp, Tags, BPM, Tonart, Text */
@Composable
private fun EditNoteDialog(
    n: SamplingNote,
    topTags: List<String>,
    allTags: List<Pair<String, Int>> = emptyList(),
    nowMillis: () -> Long,
    onSave: (SamplingNote) -> Unit,
    onCancel: () -> Unit,
) {
    var ts by remember { mutableStateOf(n.timestamp) }
    var tags by remember { mutableStateOf(n.tags) }
    var bpm by remember { mutableStateOf(n.bpm) }
    var musicKey by remember { mutableStateOf(n.musicKey) }
    var notes by remember { mutableStateOf(n.notes) }
    val selected = remember { mutableStateListOf<String>().also { it.addAll(n.tags.split(' ', ',').map(String::trim).filter(String::isNotEmpty)) } }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(tr("Edit note")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(ts, { ts = it }, label = { Text(tr("Timestamp")) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tag in topTags.filter { it !in selected }.take(8)) {
                        FilterChip(
                            selected = tag in selected,
                            onClick = {
                                if (tag in selected) { selected.remove(tag); tags = selected.joinToString(" ") }
                                else { selected.add(tag); tags = selected.joinToString(" ") }
                            },
                            label = { Text(tag) },
                        )
                    }
                }
                // alle je benutzten Tags: der Picker zeigt sie mit Zaehler, durchsuchbar
                if (allTags.isNotEmpty()) {
                    var tagPickerOpen by remember { mutableStateOf(false) }
                    TextButton(onClick = { tagPickerOpen = true }) { Text("Alle Tags (${allTags.size})") }
                    if (tagPickerOpen) TagPickerDialog(
                        all = allTags,
                        initial = selected.toList(),
                        onApply = { list ->
                            selected.clear()
                            selected.addAll(list)
                            tags = list.joinToString(" ")
                            tagPickerOpen = false
                        },
                        onDismiss = { tagPickerOpen = false },
                    )
                }
                OutlinedTextField(tags, {
                    tags = autoHash(it)
                    selected.clear()
                    selected.addAll(it.split(' ', ',').map(String::trim).filter(String::isNotEmpty))
                }, label = { Text(tr("Tags")) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(bpm, { bpm = it }, label = { Text("BPM") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(musicKey, { musicKey = it }, label = { Text(tr("Key")) }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(notes, { notes = it }, label = { Text(tr("Note")) }, minLines = 3)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(n.copy(
                    timestamp = ts.trim(), tags = tags.trim(), bpm = bpm.trim(),
                    musicKey = musicKey.trim(), notes = notes.trim(),
                    updatedAt = nowMillis(),
                ))
            }) { Text(tr("Save")) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(tr("Cancel")) } },
    )
}
