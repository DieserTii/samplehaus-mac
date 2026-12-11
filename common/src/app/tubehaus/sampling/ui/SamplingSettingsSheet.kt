package app.tubehaus.sampling.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import app.tubehaus.engine.Net
import app.tubehaus.engine.Sys
import app.tubehaus.sampling.model.SyncPayload
import app.tubehaus.sampling.store.SamplingMerge
import app.tubehaus.sampling.store.SamplingSettings
import app.tubehaus.sampling.sync.BACKUP_SUBDIR
import app.tubehaus.sampling.sync.ObsidianExporter
import app.tubehaus.sampling.sync.ServerSyncClient
import app.tubehaus.sampling.sync.backupFileName
import app.tubehaus.sampling.sync.buildBackupMarkdown
import app.tubehaus.sampling.sync.compareWithBackups
import app.tubehaus.sampling.sync.parseBackup
import app.tubehaus.sampling.sync.tagStatsFrom
import app.tubehaus.ui.AppLog
import app.tubehaus.ui.AppState
import app.tubehaus.ui.tr

/** die Einstellungen des Sampling-Moduls: Obsidian (Vault, Ordner, Vorlage), Sync (Server, Token) und Backups */
@Composable
fun SamplingSettingsSheet(app: AppState, onDismiss: () -> Unit) {
    // Desktop (Main.kt) fragt app.typing ab: solange dieses Sheet/Dialog offen ist, keine Player-Kurztasten
    // und kein Esc-zurueck, sonst schlosse sich die Einstellungen beim Tippen eines "t" (Theater-Modus)
    DisposableEffect(Unit) { app.typing.value++; onDispose { app.typing.value-- } }
    val scope = rememberCoroutineScope()
    val current by app.sampling.settings.collectAsState()
    var vault by remember { mutableStateOf(current.vault) }
    var folder by remember { mutableStateOf(current.folder) }
    var vaultPath by remember { mutableStateOf(current.vaultPath) }
    var wavPath by remember { mutableStateOf(current.wavPath) }
    var template by remember { mutableStateOf(current.template) }
    var serverUrl by remember { mutableStateOf(current.serverUrl) }
    var token by remember { mutableStateOf(current.token) }
    var keyFormat by remember { mutableStateOf(current.keyFormat) }
    var bpmRange by remember { mutableStateOf(current.bpmRange) }
    var syncResult by remember { mutableStateOf("") }
    val syncStatus by app.sampling.syncStatus.collectAsState()

    // Desktop: das erste Getippte in einem Textfeld schließt ein ModalBottomSheet (compose-multiplatform #3703),
    // deshalb dort ein eigenes Dialogfenster; auf Touch-Geräten (iOS) bleibt das Sheet
    val body: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(16.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Sample-Einstellungen", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(vault, { vault = it }, label = { Text("Obsidian Vault") }, singleLine = true,
                supportingText = { Text("Der Name deines Vaults, wie im Browser-Plugin.") })
            OutlinedTextField(folder, { folder = it }, label = { Text("Zielordner") }, singleLine = true,
                supportingText = { Text("Standard: Sampling-Inbox") })
            OutlinedTextField(vaultPath, { vaultPath = it }, label = { Text("Vault-Pfad auf der Festplatte") }, singleLine = true,
                supportingText = { Text("Für Cover-Screenshots im Export: absoluter Pfad des Vault-Ordners, z. B. C:\\Users\\du\\Documents\\MeinVault. Leer = Notizen ohne Bild.") })
            OutlinedTextField(wavPath, { wavPath = it }, label = { Text("WAV-Ordner") }, singleLine = true,
                supportingText = { Text("Wohin der WAV-Export speichert. Leer = Musik\\SampleHaus.") })
            OutlinedTextField(template, { template = it }, label = { Text("Notizvorlage") }, minLines = 3,
                supportingText = { Text("Leer = Standardvorlage. Platzhalter: {title} {artist} {artistlink} {timestamp} {bpm} {key} {speed} {source} {related} {tags} {notes} {url} {whosampled} {date} {dataview} {screenshot}") })
            HorizontalDivider()
            // Tonart-Schreibweise wie im Popup der Erweiterung
            Text("Tonart-Schreibweise", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((id, label) in listOf("both" to "Am (8A)", "name" to "Am", "camelot" to "8A")) {
                    FilterChip(selected = keyFormat == id, onClick = { keyFormat = id }, label = { Text(label) })
                }
            }
            // Tempo-Erkennung bevorzugt: entscheidet bei Unsicherheit zwischen halbem und doppeltem Tempo
            Text("Tempo-Erkennung bevorzugt", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((id, label) in listOf("hiphop" to "Hip-Hop (~90)", "default" to "Allgemein (~100)", "dance" to "House (~128)")) {
                    FilterChip(selected = bpmRange == id, onClick = { bpmRange = id }, label = { Text(label) })
                }
            }
            HorizontalDivider()
            OutlinedTextField(serverUrl, { serverUrl = it }, label = { Text("Sync-Server (TubeHaus-Instanz)") }, singleLine = true,
                supportingText = { Text("z. B. https://tube.example.de - dort muss der Sampling-Endpunkt laufen.") })
            OutlinedTextField(token, { token = it }, label = { Text("Sync-Token") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    app.sampling.saveSettings(SamplingSettings(
                        vault = vault.trim(), folder = folder.trim().ifBlank { "Sampling-Inbox" },
                        vaultPath = vaultPath.trim(),
                        wavPath = wavPath.trim(),
                        template = template, serverUrl = serverUrl.trim().trimEnd('/'), token = token.trim(),
                        keyFormat = keyFormat, bpmRange = bpmRange,
                    ))
                    app.sampling.syncNow()
                    onDismiss()
                }) { Text(tr("Save")) }
                OutlinedButton(enabled = serverUrl.isNotBlank(), onClick = {
                    scope.launch {
                        syncResult = try {
                            val s = app.sampling.settings.value
                            val client = ServerSyncClient(s.serverUrl, s.token, { app.sampling.nowMs() }) { url, body ->
                                Net.post(url, body, mapOf(
                                    "Content-Type" to "application/json",
                                    "X-Sample-Notes-Token" to s.token,
                                ))
                            }
                            val merged = client.sync(app.sampling.store.data.value)
                            app.sampling.store.replaceMerged(merged)
                            AppLog.log("sync", "Sync-Knopf: uebernommen, jetzt ${merged.history.size} Songs, " +
                                "${merged.history.values.sumOf { it.size }} Eintraege")
                            "Synchronisiert"
                        } catch (e: Exception) {
                            AppLog.log("sync", "Sync-Knopf FEHLGESCHLAGEN: ${e::class.simpleName}: ${e.message ?: "ohne Meldung"}")
                            "Fehlgeschlagen: " + (e.message ?: e.toString()).take(80)
                        }
                    }
                }) { Text(tr("Sync now")) }
            }
            if (syncStatus.isNotEmpty()) Text(syncStatus, style = MaterialTheme.typography.bodySmall)
            if (syncResult.isNotEmpty()) Text(syncResult, style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            BackupSection(app)
            HorizontalDivider()
            DiagnoseSection(app)
        }
    }
    if (app.platform.touch) {
        ModalBottomSheet(onDismissRequest = onDismiss) { body() }
    } else {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.widthIn(max = 640.dp).heightIn(max = 680.dp), shape = RoundedCornerShape(16.dp)) { body() }
        }
    }
}

/** Diagnoseprotokoll (AppLog): die letzten Meldungen von Waveform und Audio-Extraktion */
@Composable
private fun DiagnoseSection(app: AppState) {
    var show by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    Text("Diagnose", style = MaterialTheme.typography.labelLarge)
    Text(
        "Das Protokoll der letzten Waveform- und Audio-Läufe (Fehler, Stück-Fortschritt, Index). " +
            "Bei Problemen: hier kopieren und mitgeben.",
        style = MaterialTheme.typography.bodySmall
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { show = true }) { Text("Protokoll anzeigen") }
        OutlinedButton(onClick = {
            app.platform.copyToClipboard(AppLog.tail())
            copied = true
        }) { Text("Kopieren") }
        OutlinedButton(onClick = {
            AppLog.clear()
            copied = false
        }) { Text("Leeren") }
    }
    if (copied) Text("Kopiert.", style = MaterialTheme.typography.bodySmall)
    if (show) {
        val log by remember { mutableStateOf(AppLog.tail()) }
        AlertDialog(
            onDismissRequest = { show = false },
            title = { Text("Diagnoseprotokoll") },
            text = {
                Text(
                    log.ifBlank { "Noch keine Einträge. Starte eine Waveform-Analyse und öffne das Protokoll erneut." },
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = { Button(onClick = { show = false }) { Text("Schließen") } },
        )
    }
}

/** Backup & Wiederherstellung, wie der Abschnitt im Popup der Erweiterung */
@Composable
private fun BackupSection(app: AppState) {
    val scope = rememberCoroutineScope()
    val settings by app.sampling.settings.collectAsState()
    var msg by remember { mutableStateOf("") }
    var pendingRestore by remember { mutableStateOf<app.tubehaus.sampling.sync.ParsedBackup?>(null) }
    var restoreWithSettings by remember { mutableStateOf(false) }
    var replaceArmed by remember { mutableStateOf(false) }
    var preRestoreSnapshot by remember { mutableStateOf<SyncPayload?>(null) }

    Text("Backup & Wiederherstellung", style = MaterialTheme.typography.titleMedium)

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Advanced URI legt die Datei im Vault an, der Inhalt kommt aus der Zwischenablage
        // (sendBackupToObsidian in popup.js)
        OutlinedButton(enabled = settings.vault.isNotBlank(), onClick = {
            val s = settings
            val data = app.sampling.store.data.value
            if (countEntries(data.history) == 0) { msg = "Nichts zu sichern – noch keine Einträge"; return@OutlinedButton }
            val md = buildBackupMarkdown(data.history, data.tombstones, s, tagStatsFrom(data.history), app.sampling.nowMs())
            if (!app.platform.copyToClipboard(md)) { msg = "Zwischenablage nicht verfügbar"; return@OutlinedButton }
            val params = mutableListOf<String>()
            if (s.vault.isNotBlank()) params.add("vault=" + ObsidianExporter.percentEncode(s.vault))
            params.add("filepath=" + ObsidianExporter.percentEncode("$BACKUP_SUBDIR/${backupFileName(app.sampling.nowMs())}"))
            params.add("mode=overwrite")
            params.add("clipboard=true")
            app.platform.openExternal("obsidian://advanced-uri?" + params.joinToString("&"))
            msg = "An Obsidian gesendet (über die Zwischenablage)"
        }) { Text("In Obsidian sichern") }

        OutlinedButton(onClick = {
            val data = app.sampling.store.data.value
            if (countEntries(data.history) == 0) { msg = "Nichts zu sichern – noch keine Einträge"; return@OutlinedButton }
            val md = buildBackupMarkdown(data.history, data.tombstones, settings, tagStatsFrom(data.history), app.sampling.nowMs())
            app.platform.saveFile(backupFileName(app.sampling.nowMs()), "text/markdown", md.encodeToByteArray()) { ok ->
                msg = if (ok) "Backup-Datei erstellt" else "Backup abgebrochen"
            }
        }) { Text("Als Datei sichern") }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // vergleicht jeden Eintrag mit den gewählten Backup-Dateien (verifyBackup in popup.js;
        // ein Ordnerzugriff wie im Browser gibt es auf iOS nicht, deshalb per Dateiauswahl)
        OutlinedButton(onClick = {
            app.platform.openTextFiles { files ->
                val live = app.sampling.store.data.value.history
                val histories = files.mapNotNull { (_, text) -> runCatching { parseBackup(text) }.getOrNull() }
                    .map { it.payload.history }
                if (histories.isEmpty()) { msg = "Kein lesbares Backup dabei"; return@openTextFiles }
                val (_, missing) = compareWithBackups(live, histories)
                msg = if (missing.isEmpty()) {
                    "✅ Alle ${countEntries(live)} Einträge sind in den Backups enthalten"
                } else {
                    "⚠️ ${missing.size} Einträge fehlen im Backup:\n" + missing.take(5).joinToString("\n") {
                        "• ${it.second.title.ifBlank { it.first }} ${it.second.timestamp}"
                    }
                }
            }
        }) { Text("Backup prüfen") }

        OutlinedButton(onClick = {
            app.platform.openTextFile { text ->
                if (text == null) return@openTextFile
                pendingRestore = try {
                    parseBackup(text)
                } catch (e: Exception) {
                    msg = "Kein gültiges Backup: " + (e.message ?: "").take(60)
                    null
                }
                replaceArmed = false
                restoreWithSettings = (pendingRestore?.payload?.settings != null) && settings.vault.isBlank()
            }
        }) { Text("Wiederherstellen") }
    }

    if (preRestoreSnapshot != null) {
        OutlinedButton(onClick = {
            scope.launch {
                preRestoreSnapshot?.let { app.sampling.store.replaceAll(it) }
                preRestoreSnapshot = null
                msg = "Wiederherstellung zurückgenommen"
            }
        }) { Text("Wiederherstellen rückgängig") }
    }
    if (msg.isNotEmpty()) Text(msg, style = MaterialTheme.typography.bodySmall)

    pendingRestore?.let { parsed ->
        val payload = parsed.payload
        val entries = countEntries(payload.history)
        val data = app.sampling.store.data.value
        val tombs = HashMap(data.tombstones)
        for ((id, ts) in payload.tombstones) if (ts > (tombs[id] ?: 0L)) tombs[id] = ts
        val (mergedHistory, _) = SamplingMerge.merge(data.history, payload.history, tombs)
        val added = countEntries(mergedHistory) - countEntries(data.history)
        val (_, notInBackup) = compareWithBackups(data.history, listOf(payload.history))

        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Backup wiederherstellen") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Backup vom " + if (parsed.createdAtMs > 0) Sys.deDateTime(parsed.createdAtMs) else "unbekannten Datum")
                    Text("${payload.history.size} ${if (payload.history.size == 1) "Song" else "Songs"} · $entries ${if (entries == 1) "Eintrag" else "Einträge"}" +
                        if (payload.settings != null) " · mit Einstellungen" else "")
                    Text(
                        when (parsed.checksum) {
                            "ok" -> "✅ Prüfsumme stimmt"
                            "mismatch" -> "⚠️ Prüfsumme weicht ab – die Datei wurde evtl. verändert"
                            else -> "ℹ️ Ohne Prüfsumme (älteres Format)"
                        }, style = MaterialTheme.typography.bodySmall)
                    Text("Aktuell in der App: ${countEntries(data.history)} Einträge", style = MaterialTheme.typography.bodySmall)
                    if (entries > 0) Text("„Zusammenführen“ ergänzt $added Einträge", style = MaterialTheme.typography.bodySmall)
                    if (notInBackup.isNotEmpty() && entries > 0)
                        Text("⚠️ „Alles ersetzen“ entfernt ${notInBackup.size} aktuelle Einträge, die nicht im Backup sind",
                            style = MaterialTheme.typography.bodySmall)
                    if (payload.settings != null) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = restoreWithSettings, onCheckedChange = { restoreWithSettings = it })
                        Text("Einstellungen mit übernehmen", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = entries > 0 || payload.settings != null, onClick = {
                        scope.launch {
                            preRestoreSnapshot = app.sampling.store.data.value
                            app.sampling.store.replaceMerged(SyncPayload(payload.history, payload.tombstones))
                            applyRestoredSettings(app, restoreWithSettings, payload.settings)
                            pendingRestore = null
                            msg = "Backup zusammengeführt"
                        }
                    }) { Text("Zusammenführen") }
                    TextButton(enabled = entries > 0, onClick = {
                        if (!replaceArmed) {
                            replaceArmed = true
                            // zweistufig wie in popup.js: nach 4 s wieder entschärfen
                            scope.launch {
                                kotlinx.coroutines.delay(4000)
                                replaceArmed = false
                            }
                        } else {
                            replaceArmed = false
                            scope.launch {
                                preRestoreSnapshot = app.sampling.store.data.value
                                app.sampling.store.replaceAll(SyncPayload(payload.history, payload.tombstones))
                                applyRestoredSettings(app, restoreWithSettings, payload.settings)
                                pendingRestore = null
                                msg = "Backup eingespielt"
                            }
                        }
                    }) { Text(if (replaceArmed) "Sicher? Ersetzt alles" else "Alles ersetzen") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRestore = null; replaceArmed = false }) { Text("Abbrechen") }
            },
        )
    }
}

/** wie applyRestore() in popup.js: Einstellungen aus dem Backup übernehmen (ohne Server/Token der App) */
private fun applyRestoredSettings(app: AppState, withSettings: Boolean, s: app.tubehaus.sampling.sync.BackupSettings?) {
    if (!withSettings || s == null) return
    val cur = app.sampling.settings.value
    app.sampling.saveSettings(cur.copy(
        vault = s.vault, folder = s.folder, template = s.template,
        keyFormat = s.keyFormat, bpmRange = s.bpmRange,
    ))
}

private fun countEntries(history: Map<String, List<app.tubehaus.sampling.model.SamplingNote>>): Int {
    var n = 0
    for (list in history.values) n += list.size
    return n
}
