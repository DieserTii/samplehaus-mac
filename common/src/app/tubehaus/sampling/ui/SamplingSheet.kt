package app.tubehaus.sampling.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Sys
import app.tubehaus.sampling.analyze.Analyzer
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.ui.tr
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Das Erfassungsformular, 1:1 wie das Popup der Browser-Erweiterung: Timestamp mit "Jetzt",
 * Speed, BPM mit Tap-Tempo und Halb-/Doppel-Tempo, Tonart, Tags mit Chips, Notizen und Speichern,
 * dazu die BPM-/Tonart-Erkennung aus dem Ton des laufenden Videos.
 * Dauerhaft unter dem Video sichtbar, kein aufklappendes Fenster.
 */
@Composable
fun SamplingNoteForm(
    videoId: String,
    title: String,
    /** Kanalname des Videos: fuer cleanSongTitle, damit er nicht im Notiztitel landet */
    channel: String = "",
    positionMs: () -> Long,
    speed: () -> Float,
    topTags: List<String>,
    /** alle je benutzten Tags mit Zähler (Store.allTags) für den Tag-Picker */
    allTags: List<Pair<String, Int>> = emptyList(),
    nowMillis: () -> Long,
    onSave: (SamplingNote) -> Unit,
    /** gesetzt, wenn ein Vault konfiguriert ist: speichert und oeffnet die Notiz in Obsidian */
    onObsidian: ((SamplingNote) -> Unit)? = null,
    /** Tonart-Schreibweise: "both" = Am (8A), "name" = Am, "camelot" = 8A */
    keyFormat: String = "both",
    /** bevorzugtes Tempo fuer die Oktav-Entscheidung (Plugin: 90/100/128) */
    bpmCenter: Double = 100.0,
    /** holt [seconds] Ton ab [positionMs] aus dem laufenden Video; null laesst die Erkennung weg */
    extractAudio: (suspend (positionMs: Long, seconds: Int, onProgress: (Int) -> Unit) -> app.tubehaus.sampling.analyze.CapturedAudio?)? = null,
    /** die Dopeness-Bewertung des Songs (0..5 Sterne, 0 = noch keine) */
    rating: Int = 0,
    onRating: ((Int) -> Unit)? = null,
) {
    var ts by remember { mutableStateOf(formatStamp(positionMs() / 1000.0)) }
    var speedText by remember { mutableStateOf(formatSpeed(speed())) }
    // Tags als TextFieldValue: autoHash() aendert den Text waehrend des Tippens, und die
    // String-Variante des Textfelds kann den Cursor dabei nicht mitverschieben (er blieb vor
    // dem gerade getippten Buchstaben stehen, weil die eingefuegte Raute die Position verschob)
    var tagsValue by remember { mutableStateOf(TextFieldValue("#sample #chops")) }
    val tags = tagsValue.text
    var bpm by remember { mutableStateOf("") }
    var musicKey by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    val taps = remember { mutableStateListOf<Long>() }
    // "Jetzt" setzt den Timestamp und springt gleich ins Notizfeld, um weiterzuschreiben
    val notesFocus = remember { FocusRequester() }

    // ohne Nachkommastelle, wenn es keine braucht (120 statt 120.0)
    fun cleanBpm(v: Double): String = if (v == v.toInt().toDouble()) v.toInt().toString() else "${(v * 10).toInt() / 10.0}"

    fun buildNote(): SamplingNote {
        val now = nowMillis()
        return SamplingNote(
            id = newId(now), createdAt = now, updatedAt = now,
            title = cleanSongTitle(title, channel),
            timestamp = ts.trim().ifBlank { formatStamp(positionMs() / 1000.0) },
            bpm = bpm.trim(), musicKey = musicKey.trim(),
            speed = speedText.trim().ifBlank { formatSpeed(speed()) },
            tags = tags.trim(), notes = notes.trim(),
            source = "tubehaus", related = "",
            url = "https://youtu.be/" + videoId,
            dateTime = Sys.deDateTime(now),
        )
    }

    fun afterSave(msg: String) {
        status = msg
        ts = formatStamp(positionMs() / 1000.0)
        speedText = formatSpeed(speed())
        tagsValue = TextFieldValue("#sample #chops")
        bpm = ""; musicKey = ""; notes = ""
        taps.clear()
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // der bereinigte Titel, unter dem die Notiz gespeichert wird: Kanalname und YouTube-Anhaenge sind weg
        Text(tr("Song") + ": " + cleanSongTitle(title, channel), fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Timestamp mit "Jetzt"-Knopf und Speed, wie im Popup nebeneinander
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(ts, { ts = it; status = "" }, label = { Text(tr("Timestamp")) }, singleLine = true,
                trailingIcon = {
                    TextButton(onClick = {
                        ts = formatStamp(positionMs() / 1000.0)
                        runCatching { notesFocus.requestFocus() }
                    }) { Text(tr("Now")) }
                },
                modifier = Modifier.weight(1f))
            OutlinedTextField(speedText, { speedText = it; status = "" }, label = { Text("Speed ×") }, singleLine = true,
                modifier = Modifier.weight(0.4f))
        }
        // BPM mit Tap-/ Halb-/ Doppel-Tempo, daneben die Tonart
        OutlinedTextField(bpm, { bpm = it; status = "" }, label = { Text("BPM") }, singleLine = true,
            trailingIcon = {
                Row {
                    TextButton(onClick = {
                        val now = nowMillis()
                        taps.add(now)
                        taps.removeAll { now - it > 4000 }
                        if (taps.size >= 2) {
                            val avg = taps.zipWithNext { a, b -> b - a }.average()
                            if (avg > 0) bpm = cleanBpm(60000.0 / avg)
                        }
                    }) { Text(tr("Tap")) }
                    TextButton(onClick = { bpm.toDoubleOrNull()?.let { bpm = cleanBpm(it / 2) } }) { Text("÷2") }
                    TextButton(onClick = { bpm.toDoubleOrNull()?.let { bpm = cleanBpm(it * 2) } }) { Text("×2") }
                }
            },
            modifier = Modifier.fillMaxWidth())
        OutlinedTextField(musicKey, { musicKey = it; status = "" }, label = { Text(tr("Key")) }, singleLine = true)
        // Dopeness: 5 Sterne je Song, synchronisiert und in Obsidian als eigene Zeile;
        // ein Tipp auf den schon gewaehlten Stern hebt die Bewertung auf
        if (onRating != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("Dopeness"), style = MaterialTheme.typography.labelLarge)
                Row {
                    for (i in 1..5) {
                        Text(if (i <= rating) "★" else "☆", fontSize = 24.sp, color = Color(0xFFFFB300),
                            modifier = Modifier.clickable { onRating(if (i == rating) 0 else i) })
                    }
                }
            }
        }
        // BPM & Tonart aus dem Ton des Videos, wie der 🎯-Knopf des Popups: 15 s ab der Stelle,
        // an der der Knopf gedrueckt wird (offline aus dem Audio-Format geladen)
        if (extractAudio != null) {
            val scope = rememberCoroutineScope()
            var analyzing by remember { mutableStateOf(false) }
            var countdown by remember { mutableStateOf(0) }
            OutlinedButton(enabled = !analyzing, onClick = {
                analyzing = true
                countdown = 15
                status = "Hole den Ton ab dieser Stelle…"
                scope.launch {
                    // der Countdown zaehlt runter, wie viele der 15 s noch nicht geladen sind
                    val startMs = positionMs()
                    val audio = extractAudio(startMs, 15) { done -> countdown = 15 - done }
                    countdown = 0
                    if (audio == null) {
                        analyzing = false
                        status = "Kein Ton erhalten: bitte erneut versuchen"
                        return@launch
                    }
                    val haveSec = audio.samples.size / audio.sampleRate
                    status = "Erkenne…"
                    val res = withContext(Dispatchers.Default) { Analyzer.analyzeAudio(audio.samples, audio.sampleRate, bpmCenter) }
                    analyzing = false
                    if (res.silent) {
                        status = "Der Ton war zu leise"
                        return@launch
                    }
                    res.bpm?.let { b -> bpm = Analyzer.formatBpm(b.bpm) }
                    res.key?.let { k -> musicKey = Analyzer.formatKey(k, keyFormat) }
                    val result = listOfNotNull(
                        res.bpm?.let { Analyzer.formatBpm(it.bpm) + " BPM (" + Analyzer.confidenceLabel(it.confidence) + ")" },
                        res.key?.let { Analyzer.formatKey(it, keyFormat) + " (" + Analyzer.confidenceLabel(it.confidence) + ")" },
                    ).joinToString(" · ").ifEmpty { "Nichts erkannt" }
                    status = if (haveSec < 15) "Aus ${haveSec}s: $result" else result
                }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (analyzing) (if (countdown > 0) "🎯 $countdown…" else "Erkenne…") else "🎯 BPM & Tonart erkennen") }
        }
        // Tags mit Vorschlaegen: beim Tippen live gefiltert (wie pickChips im Popup), ein Tipp
        // uebernimmt den Tag an Ort und Stelle; fertige Tags oder leer = die haeufigsten zuerst;
        // dahinter der Picker mit ALLEN je benutzten Tags (durchsuchbar, mit Zaehler)
        val typedTokens = tags.split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() }
        val currentToken = typedTokens.lastOrNull()?.lowercase() ?: ""
        val filtering = currentToken.isNotEmpty() && topTags.none { it.equals(currentToken, true) }
        val suggestions =
            (if (filtering) topTags.filter { it.lowercase().contains(currentToken) } else topTags).take(10)
        var tagPickerOpen by remember { mutableStateOf(false) }
        if (suggestions.isNotEmpty() || allTags.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(suggestions) { tag ->
                FilterChip(
                    selected = typedTokens.any { it.equals(tag, true) },
                    onClick = {
                        val parts = if (filtering && typedTokens.none { it.equals(tag, true) })
                            typedTokens.dropLast(1) + tag
                        else {
                            val p = typedTokens.toMutableList()
                            val idx = p.indexOfFirst { it.equals(tag, true) }
                            if (idx >= 0) { p.removeAt(idx); p } else { p.add(0, tag); p }
                        }
                        val joined = parts.joinToString(" ") + " "
                        tagsValue = TextFieldValue(joined, TextRange(joined.length))
                        status = ""
                    },
                    label = { Text(tag) },
                )
            }
            if (allTags.isNotEmpty()) item {
                FilterChip(
                    selected = false,
                    onClick = { tagPickerOpen = true },
                    label = { Text("Alle Tags (${allTags.size})") },
                )
            }
        }
        if (tagPickerOpen) TagPickerDialog(
            all = allTags,
            initial = typedTokens,
            onApply = { list ->
                val joined = list.joinToString(" ") + " "
                tagsValue = TextFieldValue(joined, TextRange(joined.length))
                status = ""
                tagPickerOpen = false
            },
            onDismiss = { tagPickerOpen = false },
        )
        // die Raute vor jedem Tag entsteht von selbst, nichts muss mehr getippt werden
        OutlinedTextField(tagsValue, { v ->
            val transformed = autoHash(v.text)
            tagsValue = if (transformed == v.text) v else {
                // autoHash() fuegt nur Rauten VOR Zeichen ein und loescht/nimmt nichts um:
                // der Cursor wandert einfach um die Anzahl der Einfuegungen vor ihm mit
                val cursor = v.selection.end
                val before = autoHash(v.text.take(cursor)).length - cursor
                TextFieldValue(transformed, TextRange(cursor + before))
            }
            status = ""
        }, label = { Text(tr("Tags")) }, singleLine = true)
        OutlinedTextField(notes, { notes = it; status = "" },
            label = { Text(tr("Note")) }, minLines = 2,
            modifier = Modifier.fillMaxWidth().focusRequester(notesFocus))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = { val n = buildNote(); onSave(n); afterSave(tr("Saved")) }) { Text(tr("Save")) }
            if (onObsidian != null) OutlinedButton(onClick = {
                val n = buildNote(); onObsidian(n); afterSave(tr("Saved to Obsidian"))
            }) { Text(tr("Save to Obsidian")) }
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
        }
    }
}

/** die Wiedergabegeschwindigkeit als Text, wie das Speed-Feld der Erweiterung ("1.5", nicht "1.5x") */
internal fun formatSpeed(speed: Float): String = "${(speed * 100).toInt() / 100.0}"

/**
 * Setzt vor jedes Tag automatisch die Raute, wie gewuenscht: tippen genuegt, "#sample #chops"
 * entsteht von selbst. Trenner (Leerzeichen, Komma) bleiben erhalten, auch am Ende beim Weitertippen.
 */
internal fun autoHash(s: String): String =
    Regex("(^|[\\s,])(?!#)([^\\s#,])").replace(s) { m -> m.groupValues[1] + "#" + m.groupValues[2] }

/** die Dopeness-Sterne als Text ("★★★★☆ 4/5"), leer ohne Bewertung */
internal fun dopenessText(stars: Int): String =
    if (stars in 1..5) "★".repeat(stars) + "☆".repeat(5 - stars) + " $stars/5" else ""

private fun newId(now: Long): String =
    "n" + now.toString(36) + Random.nextInt(0x10000, 0xFFFFF).toString(36)
