package app.tubehaus.sampling.sync

import app.tubehaus.sampling.model.SamplingNote
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Die ID- und Normalisierungs-Logik der Browser-Erweiterung (sync.js), für Backups und Restore:
 * Alte Einträge ohne ID bekommen dieselbe, aus dem Inhalt abgeleitete ID wie in der Erweiterung
 * ("l" + cyrb53 über "key|legacySignatur|dateTime"), damit App und Erweiterung beim Abgleich
 * dieselben Einträge erkennen und sich nichts verdoppelt.
 */

/** cyrb53 aus sync.js: 53-Bit-Hash in Basis 36; identisch zur Erweiterung, NIE aendern. */
internal fun hashString(str: String): String {
    var h1 = 0xdeadbeef.toInt()
    var h2 = 0x41c6ce57.toInt()
    for (ch in str) {
        val c = ch.code
        h1 = (h1 xor c) * 0x9E3779B1.toInt()
        h2 = (h2 xor c) * 0x5F356495.toInt()
    }
    h1 = ((h1 xor (h1 ushr 16)) * 0x85EBCA77.toInt()) xor ((h2 xor (h2 ushr 13)) * 0xC2B2AE3D.toInt())
    h2 = ((h2 xor (h2 ushr 16)) * 0x85EBCA77.toInt()) xor ((h1 xor (h1 ushr 13)) * 0xC2B2AE3D.toInt())
    return (4294967296L * (h2 and 0x1FFFFF) + (h1.toLong() and 0xFFFFFFFFL)).toString(36)
}

/**
 * "24.10.26, 14:30" (de-DE) -> Millisekunden, bewusst als UTC gelesen, damit jedes Geraet
 * denselben Wert berechnet - wie parseLegacyDateTime() in sync.js (Tagerechnung nach
 * Howard Hinnant, prueft gegen Date.UTC inkl. Schaltjahren 1900/2000/2100).
 */
internal fun parseLegacyDateTime(str: String): Long {
    val m = Regex("""(\d{1,2})\.(\d{1,2})\.(\d{2,4})[,\s]+(\d{1,2}):(\d{2})""").find(str) ?: return 0
    val year = m.groupValues[3].toInt().let { if (it < 100) 2000 + it else it }
    val days = daysFromCivil(year.toLong(), m.groupValues[2].toLong(), m.groupValues[1].toLong())
    return ((days * 24 + m.groupValues[4].toLong()) * 60 + m.groupValues[5].toLong()) * 60 * 1000
}

/** Tage seit 1970-01-01 (Howard Hinnant, days_from_civil); Monat 1..12. */
internal fun daysFromCivil(year: Long, month: Long, day: Long): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146097 + doe - 719468
}

/** eingefrorene Signatur alter Eintraege, NIE aendern (legacyIdSignature in sync.js) */
private fun legacyIdSignature(timestamp: String, notes: String, bpm: String, tags: String, musicKey: String, related: String, speed: String) =
    listOf(timestamp, notes, bpm, tags, musicKey, related, speed).joinToString("\u0001")

/**
 * Ergänzt id/createdAt/updatedAt wie ensureEntryFields() in sync.js; für aus JSON gelesene
 * Roh-Einträge (können jedes Feld missen).
 */
private fun ensureEntryFields(key: String, raw: RawEntry): SamplingNote {
    val id = raw.id.ifBlank {
        "l" + hashString("$key|${legacyIdSignature(raw.timestamp, raw.notes, raw.bpm, raw.tags, raw.musicKey, raw.related, raw.speed)}|${raw.dateTime}")
    }
    val created = if (raw.createdAt > 0) raw.createdAt else parseLegacyDateTime(raw.dateTime)
    return SamplingNote(
        id = id,
        createdAt = created,
        updatedAt = if (raw.updatedAt > 0) raw.updatedAt else created,
        inObsidian = raw.inObsidian,
        title = raw.title, timestamp = raw.timestamp, bpm = raw.bpm, musicKey = raw.musicKey,
        speed = raw.speed, tags = raw.tags, notes = raw.notes, related = raw.related,
        source = raw.source, url = raw.url, dateTime = raw.dateTime,
    )
}

/** die Textfelder eines Eintrags, so wie sie im JSON stehen (oder eben nicht) */
private class RawEntry(
    var id: String = "", var createdAt: Long = 0, var updatedAt: Long = 0, var inObsidian: Boolean = false,
    var title: String = "", var timestamp: String = "", var bpm: String = "", var musicKey: String = "",
    var speed: String = "", var tags: String = "", var notes: String = "", var related: String = "",
    var source: String = "", var url: String = "", var dateTime: String = "",
)

private fun str(o: JsonObject, name: String): String = (o[name] as? JsonPrimitive)?.content ?: ""

private fun lng(o: JsonObject, name: String): Long = (o[name] as? JsonPrimitive)?.longOrNull ?: 0

private fun rawFrom(o: JsonObject): RawEntry = RawEntry().apply {
    id = str(o, "id")
    createdAt = lng(o, "createdAt")
    updatedAt = lng(o, "updatedAt")
    inObsidian = (o["inObsidian"] as? JsonPrimitive)?.booleanOrNull ?: false
    title = str(o, "title"); timestamp = str(o, "timestamp"); bpm = str(o, "bpm")
    musicKey = str(o, "musicKey"); speed = str(o, "speed"); tags = str(o, "tags")
    notes = str(o, "notes"); related = str(o, "related"); source = str(o, "source")
    url = str(o, "url"); dateTime = str(o, "dateTime")
}

/** getSongKey() in shared.js: bereinigter Titel, kleingeschrieben */
internal fun songKeyOf(title: String): String = title.trim().lowercase()

/**
 * Prüft/normalisiert ein importiertes oder aus einem Backup gelesenes JSON-Objekt wie
 * normalizeData() in sync.js: akzeptiert { history, tombstones }, einen alten Export oder
 * eine nackte History-Map; ergänzt fehlende IDs und Felder; verbraucht keine Fremdfelder.
 */
internal fun normalizeBackupData(obj: JsonObject): Pair<Map<String, List<SamplingNote>>, Map<String, Long>> {
    val rawHistory = when {
        obj["history"] is JsonObject -> obj["history"] as JsonObject
        obj.keys.any { it == "app" || it == "version" || it == "tombstones" } -> JsonObject(emptyMap())
        else -> obj
    }
    val history = LinkedHashMap<String, MutableList<SamplingNote>>()
    for ((rawKey, list) in rawHistory) {
        val key = songKeyOf(rawKey)
        val arr = (list as? JsonArray) ?: continue
        if (key.isEmpty()) continue
        for (item in arr) {
            val o = item as? JsonObject ?: continue
            val e = ensureEntryFields(key, rawFrom(o))
            history.getOrPut(key) { mutableListOf() }.add(e)
        }
    }
    val tombstones = LinkedHashMap<String, Long>()
    (obj["tombstones"] as? JsonObject)?.let { t ->
        for ((id, ts) in t) {
            val v = (ts as? JsonPrimitive)?.longOrNull ?: 0
            if (id.isNotEmpty() && v > 0) tombstones[id] = v
        }
    }
    return history to tombstones
}

/** die IDs aller Eintraege einer History, wie entryIdSet() in backup.js */
internal fun entryIdSet(history: Map<String, List<SamplingNote>>): Set<String> {
    val ids = HashSet<String>()
    for (list in history.values) for (e in list) ids.add(e.id)
    return ids
}
