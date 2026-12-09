package app.tubehaus.sampling.sync

import app.tubehaus.engine.Sys
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.sampling.store.SamplingSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Backup-Format der Browser-Erweiterung (backup.js), Zeile für Zeile nachgebaut: eine
 * Markdown-Datei mit lesbarer Übersicht und eingebettetem JSON samt SHA-256-Prüfsumme.
 * Markdown, weil Obsidian-Sync-Lösungen Notizen zuverlässig mitnehmen.
 *
 * Was die Erweiterung zusätzlich kann (Ordner-Backup mit File System Access API, Aufräumen
 * alter Sicherungen), gibt es auf iOS nicht: Backups gehen per Advanced-URI in den Vault
 * („In Obsidian sichern“, mode=overwrite über die Zwischenablage) oder als Datei raus.
 */

/** wie BACKUP_FORMAT_VERSION in backup.js */
const val BACKUP_FORMAT_VERSION = 1

/** wie BACKUP_SUBDIR in backupdir.js: der Unterordner im Vault */
const val BACKUP_SUBDIR = "Sampling-Backups"

/** unbrauchbares Backup, Meldungen wie in backup.js */
class BackupFormatException(message: String) : Exception(message)

/** die wiederherstellbaren Einstellungen aus dem Backup (nur die Felder der Erweiterung) */
data class BackupSettings(
    val vault: String = "",
    val folder: String = "Sampling-Inbox",
    val template: String = "",
    val wikilinks: Boolean = true,
    val keyFormat: String = "both",
    val bpmRange: String = "default",
)

/** der Inhalt eines Backups nach normalizeData() in sync.js */
data class BackupPayload(
    val history: Map<String, List<SamplingNote>>,
    val tombstones: Map<String, Long>,
    val settings: BackupSettings? = null,
    val tagStats: Map<String, Long> = emptyMap(),
)

/** das Ergebnis von parseBackup(): Payload plus Prüfinfo */
data class ParsedBackup(
    val payload: BackupPayload,
    val createdAtMs: Long,
    /** "ok" | "mismatch" | "none" */
    val checksum: String,
    /** "json" | "md" */
    val format: String,
)

/** wie backupFileName() in backup.js: "sample-notes-backup-2026-12-08[[-HHMM-snapshot]].md" */
fun backupFileName(nowMs: Long, snapshot: Boolean = false): String {
    val d = Sys.ymd(nowMs)
    return if (snapshot) "sample-notes-backup-$d-${Sys.hmFile(nowMs)}-snapshot.md"
    else "sample-notes-backup-$d.md"
}

/** wie inlineCode() in backup.js: als Code-Span, damit #Tags und [[Links]] nicht aktiv werden */
internal fun inlineCode(text: String, max: Int = 100): String {
    var t = text.replace(Regex("""\s+"""), " ").replace("`", "'").trim()
    if (t.isEmpty()) return ""
    if (t.length > max) t = t.take(max - 1) + "…"
    return "`$t`"
}

/** wie sourceLabel()/SOURCES in shared.js */
private fun sourceLabel(id: String): String = when (id) {
    "youtube" -> "YouTube"; "tubehaus" -> "TubeHaus"; "deezer" -> "Deezer"; "spotify" -> "Spotify"
    "soundcloud" -> "SoundCloud"; "bandcamp" -> "Bandcamp"; "other" -> "Andere"; else -> ""
}

/** wie buildOverview() in backup.js */
private fun buildOverview(history: Map<String, List<SamplingNote>>): String {
    val lines = mutableListOf<String>()
    for (key in history.keys.sorted()) {
        val list = history[key].orEmpty()
        if (list.isEmpty()) continue
        val title = list.first().title.ifBlank { key }.replace(Regex("""[\r\n#\[\]|^]"""), " ").trim()
        lines.add("### $title")
        for (e in list) {
            val parts = mutableListOf(inlineCode(e.timestamp.ifBlank { "00:00" }))
            if (e.bpm.isNotBlank()) parts.add("${e.bpm} BPM")
            if (e.musicKey.isNotBlank()) parts.add(inlineCode(e.musicKey))
            if (sourceLabel(e.source).isNotEmpty()) parts.add(sourceLabel(e.source))
            val head = parts.joinToString(" · ")
            val extra = listOf(inlineCode(e.tags, 60), inlineCode(e.notes)).filter { it.isNotEmpty() }.joinToString(" ")
            lines.add("- $head" + if (extra.isNotEmpty()) " — $extra" else "")
        }
        lines.add("")
    }
    return lines.joinToString("\n")
}

/** wie countEntries() in sync.js */
private fun countEntries(history: Map<String, List<SamplingNote>>): Int {
    var n = 0
    for (list in history.values) n += list.size
    return n
}

/** ein Eintrag als JSON, Feldreihenfolge wie canonicalEntry() in sync.js (NIE aendern) */
private fun noteJson(n: SamplingNote): JsonObject = buildJsonObject {
    put("id", n.id)
    put("createdAt", n.createdAt)
    put("updatedAt", n.updatedAt)
    put("inObsidian", n.inObsidian)
    put("title", n.title)
    put("timestamp", n.timestamp)
    put("bpm", n.bpm)
    put("musicKey", n.musicKey)
    put("speed", n.speed)
    put("tags", n.tags)
    put("notes", n.notes)
    put("related", n.related)
    put("source", n.source)
    put("url", n.url)
    put("dateTime", n.dateTime)
}

/**
 * Tag-Statistik für den Backup-Datensatz. Die Erweiterung zählt je Speichern (tag_stats),
 * die App leitet die Häufigkeiten aus den Einträgen ab - dieselben Chips, gleiche Sortierung.
 */
fun tagStatsFrom(history: Map<String, List<SamplingNote>>): Map<String, Long> {
    val counts = LinkedHashMap<String, Long>()
    for (list in history.values) for (n in list)
        for (t in n.tags.split(',', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() })
            counts[t] = (counts[t] ?: 0L) + 1
    return counts
}

/** das JSON mit einer Einrückungsebene, Zeichen für Zeichen wie JSON.stringify(payload, null, 1) in backup.js */
private fun stringifyJson(el: JsonElement, level: Int = 0): String = when (el) {
    is JsonPrimitive -> el.toString()
    is JsonArray -> if (el.isEmpty()) "[]" else
        "[\n" + el.joinToString(",\n") { " ".repeat(level + 1) + stringifyJson(it, level + 1) } +
            "\n" + " ".repeat(level) + "]"
    is JsonObject -> if (el.isEmpty()) "{}" else
        "{\n" + el.entries.joinToString(",\n") { (k, v) ->
            " ".repeat(level + 1) + jsonStringKey(k) + ": " + stringifyJson(v, level + 1)
        } + "\n" + " ".repeat(level) + "}"
    else -> "null"
}

/** ein Objekt-Schlüssel mit den Escapes von JSON.stringify (Song-Titel können alles enthalten) */
private fun jsonStringKey(k: String): String = buildString {
    append('"')
    for (c in k) when {
        c == '\\' -> append("\\\\")
        c == '"' -> append("\\\"")
        c == '\n' -> append("\\n")
        c == '\r' -> append("\\r")
        c == '\t' -> append("\\t")
        c == '\b' -> append("\\b")
        c == '\u000C' -> append("\\f")
        c.code < 0x20 -> append("\\u" + c.code.toString(16).padStart(4, '0'))
        else -> append(c)
    }
    append('"')
}

/** wie buildBackupMarkdown() in backup.js; [settings] ohne Server/Token (gehören nicht in den Vault) */
fun buildBackupMarkdown(
    history: Map<String, List<SamplingNote>>,
    tombstones: Map<String, Long>,
    settings: SamplingSettings?,
    tagStats: Map<String, Long>,
    nowMs: Long,
): String {
    val createdAt = Sys.isoUtc(nowMs)
    val payload = buildJsonObject {
        put("app", "sample-notes")
        put("version", BACKUP_FORMAT_VERSION)
        put("createdAt", createdAt)
        put("history", buildJsonObject {
            for ((key, list) in history) put(key, JsonArray(list.map(::noteJson)))
        })
        put("tombstones", buildJsonObject {
            for ((id, ts) in tombstones) put(id, ts)
        })
        put("settings", settings?.let { s ->
            buildJsonObject {
                put("vault", s.vault)
                put("folder", s.folder)
                put("template", s.template.ifBlank { ObsidianExporter.DEFAULT_TEMPLATE })
                put("wikilinks", true)
                put("keyFormat", s.keyFormat)
                put("bpmRange", s.bpmRange)
            }
        } ?: JsonNull)
        put("tagStats", buildJsonObject {
            for ((t, n) in tagStats.entries.take(500)) put(t.take(80), n)
        })
    }
    val json = stringifyJson(payload)
    val hash = sha256Hex(json)
    val stamp = Sys.deStamp(nowMs)
    return listOf(
        "---",
        "app: sample-notes",
        "type: backup",
        "version: $BACKUP_FORMAT_VERSION",
        "created: $createdAt",
        "songs: ${history.size}",
        "entries: ${countEntries(history)}",
        "sha256: $hash",
        "---",
        "",
        "# Sample-Notes-Backup $stamp",
        "",
        "> Automatisch erzeugt. Zum Wiederherstellen im Addon *Backup wiederherstellen* wählen.",
        "> Der Abschnitt *Rohdaten* enthält die eigentlichen Daten und sollte nicht verändert werden.",
        "",
        "## Übersicht",
        "",
        buildOverview(history),
        "## Rohdaten",
        "",
        "````json",
        json,
        "````",
        "",
    ).joinToString("\n")
}

/* ---------- Wiederherstellung ---------- */

/** wie sanitizeSettings() in backup.js: nur bekannte Felder mit passendem Typ */
internal fun sanitizeBackupSettings(obj: JsonElement?): BackupSettings? {
    val o = obj as? JsonObject ?: return null
    var any = false
    var vault = ""
    var folder = "Sampling-Inbox"
    var template = ""
    var wikilinks = true
    var keyFormat = "both"
    var bpmRange = "default"
    (o["vault"] as? JsonPrimitive)?.takeIf { it.isString }?.let { vault = it.content.take(200); any = true }
    (o["folder"] as? JsonPrimitive)?.takeIf { it.isString && it.content.trim().isNotEmpty() }
        ?.let { folder = it.content.take(200); any = true }
    (o["template"] as? JsonPrimitive)?.takeIf { it.isString && it.content.trim().isNotEmpty() }
        ?.let { template = it.content.take(4000); any = true }
    (o["wikilinks"] as? JsonPrimitive)?.booleanOrNull?.let { wikilinks = it; any = true }
    (o["keyFormat"] as? JsonPrimitive)?.takeIf { it.content in listOf("name", "camelot", "both") }
        ?.let { keyFormat = it.content; any = true }
    (o["bpmRange"] as? JsonPrimitive)?.takeIf { it.content in listOf("hiphop", "default", "dance") }
        ?.let { bpmRange = it.content; any = true }
    return if (any) BackupSettings(vault, folder, template, wikilinks, keyFormat, bpmRange) else null
}

/** wie sanitizeTagStats() in backup.js */
internal fun sanitizeTagStats(obj: JsonElement?): Map<String, Long> {
    val out = LinkedHashMap<String, Long>()
    val o = obj as? JsonObject ?: return out
    for ((tag, v) in o.entries.take(500)) {
        val n = (v as? JsonPrimitive)?.longOrNull
            ?: (v as? JsonPrimitive)?.doubleOrNull?.toLong() ?: continue
        if (tag.isNotEmpty() && !Regex("""[\s,]""").containsMatchIn(tag) && n > 0)
            out[tag.take(80)] = minOf(n, 1_000_000L)
    }
    return out
}

/** "2026-12-08T05:49:00.123Z" (oder mit Offset) -> Millisekunden, 0 wenn unlesbar */
internal fun parseIsoMs(s: String): Long {
    val m = Regex("""(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,6}))?(Z|[+-]\d{2}:?\d{2})?""")
        .find(s.trim().trim('"')) ?: return 0
    val (y, mo, d, h, mi, sec) = m.destructured
    val days = daysFromCivil(y.toLong(), mo.toLong(), d.toLong())
    var ms = ((days * 24 + h.toLong()) * 60 + mi.toLong()) * 60 * 1000 + sec.toLong() * 1000 +
        (m.groupValues[7].padEnd(3, '0').take(3).toIntOrNull() ?: 0)
    val off = m.groupValues[8]
    if (off.isNotEmpty() && off != "Z") {
        val sign = if (off.startsWith('-')) -1 else 1
        val hh = off.substring(1, 3).toIntOrNull() ?: 0
        val mm = off.substring(3).trimStart(':').take(2).toIntOrNull() ?: 0
        ms -= sign * (hh * 60 + mm) * 60 * 1000
    }
    return ms
}

/** wie parseBackup() in backup.js: Markdown mit JSON-Block, reines JSON oder alte Exporte */
fun parseBackup(text: String): ParsedBackup {
    val raw = text.removePrefix("﻿").replace(Regex("""\r\n?"""), "\n").trim()
    if (raw.isEmpty()) throw BackupFormatException("Datei ist leer")

    var checksum = "none"
    var format = "json"
    val obj: JsonObject = if (raw.startsWith("{")) {
        try { parseJson(raw) } catch (e: Exception) { throw BackupFormatException("JSON ist beschädigt") }
    } else {
        val block = Regex("""^`{3,}json[^\n]*\n([\s\S]*?)\n`{3,}[ \t]*$""", RegexOption.MULTILINE).find(raw)
            ?: throw BackupFormatException("Kein Backup-Block gefunden")
        format = "md"
        val parsed = try { parseJson(block.groupValues[1]) }
        catch (e: Exception) { throw BackupFormatException("Backup-Daten sind beschädigt") }
        val declared = Regex("""^sha256:\s*([0-9a-f]{64})\s*$""", RegexOption.MULTILINE)
            .find(raw.substringBefore("\n## Rohdaten"))
        if (declared != null) checksum =
            if (sha256Hex(block.groupValues[1]) == declared.groupValues[1]) "ok" else "mismatch"
        parsed
    }
    val (history, tombstones) = normalizeBackupData(obj)
    val createdAt = parseIsoMs(
        (obj["createdAt"] as? JsonPrimitive)?.content
            ?: (obj["exportedAt"] as? JsonPrimitive)?.content
            ?: (obj["updatedAt"] as? JsonPrimitive)?.content ?: ""
    )
    return ParsedBackup(
        payload = BackupPayload(history, tombstones, sanitizeBackupSettings(obj["settings"]), sanitizeTagStats(obj["tagStats"])),
        createdAtMs = createdAt,
        checksum = checksum,
        format = format,
    )
}

private fun parseJson(text: String): JsonObject {
    val el = Json.parseToJsonElement(text)
    return el as? JsonObject ?: throw BackupFormatException("Ungültiges Format")
}

/** wie summarizeBackup() in backup.js */
data class BackupSummary(val songs: Int, val entries: Int, val hasSettings: Boolean, val createdAtMs: Long, val checksum: String)

fun summarizeBackup(parsed: ParsedBackup): BackupSummary = BackupSummary(
    songs = parsed.payload.history.size,
    entries = countEntries(parsed.payload.history),
    hasSettings = parsed.payload.settings != null,
    createdAtMs = parsed.createdAtMs,
    checksum = parsed.checksum,
)

/**
 * Einträge, die im Backup stehen, aber jetzt weder im Speicher noch als gelöscht markiert sind -
 * das Merkmal von Datenverlust. Wie vanishedEntryCount() in backup.js.
 */
fun vanishedEntryCount(prevHistory: Map<String, List<SamplingNote>>, currentHistory: Map<String, List<SamplingNote>>, tombstones: Map<String, Long>): Int {
    val current = entryIdSet(currentHistory)
    var n = 0
    for (id in entryIdSet(prevHistory))
        if (id !in current && !(tombstones[id]?.let { it > 0 } ?: false)) n++
    return n
}

/** welche Einträge des Speichers in keinem der Backups stehen - wie compareWithBackups() in backup.js */
fun compareWithBackups(liveHistory: Map<String, List<SamplingNote>>, backupHistories: List<Map<String, List<SamplingNote>>>): Pair<Int, List<Pair<String, SamplingNote>>> {
    val inBackup = HashSet<String>()
    for (h in backupHistories) inBackup.addAll(entryIdSet(h))
    val missing = mutableListOf<Pair<String, SamplingNote>>()
    var liveCount = 0
    for ((key, list) in liveHistory) for (e in list) {
        liveCount++
        if (e.id !in inBackup) missing.add(key to e)
    }
    return liveCount to missing
}
