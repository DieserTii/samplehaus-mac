package app.tubehaus.sampling.sync

import app.tubehaus.sampling.model.SamplingNote
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** wie buildObsidianUri in popup.js: die Notiz ist zu lang fuer den obsidian://-Link */
class ObsidianUriTooLongException : Exception("URI_TOO_LONG")

/**
 * Export nach Obsidian, Zeile fuer Zeile wie die Browser-Erweiterung (popup.js/shared.js):
 * obsidian://advanced-uri, Dateiname = gesaeuberter Titel (safeFileName), mode=append,
 * createIfNotExists=true, Rumpf = "\n<Vorlage>\n---\n" - alle Samples eines Songs landen so
 * untereinander (mit --- getrennt) in derselben Datei im Zielordner, genau wie im Plugin.
 */
class ObsidianExporter(
    /** wie die Plattform externe Adressen oeffnet: app.platform::openExternal */
    private val open: (String) -> Unit,
    private val vault: String,
    private val folder: String = "Sampling-Inbox",
    private val template: String = DEFAULT_TEMPLATE,
) {

    /**
     * Das Markdown der Notiz, wie renderTemplate()+templateValues() in popup.js: Zeilen, in denen
     * alle bekannten Platzhalter leer sind, entfallen komplett; unbekannte bleiben stehen.
     * [dopeness] = die Sterne des Songs ("★★★★☆ 4/5"), leer ohne Bewertung.
     * [screenshot] = die Cover-Einbettung ("![[Titel.png]]"), leer ohne Bild.
     */
    fun render(note: SamplingNote, dateLabel: String, dopeness: String = "", screenshot: String = ""): String {
        val values = placeholders(note, dateLabel) + ("dopeness" to dopeness) + ("screenshot" to screenshot)
        val md = template.split("\n").mapNotNull { line ->
            val known = PLACEHOLDER.findAll(line).map { it.groupValues[1] }.filter { it in values }.toList()
            if (known.isNotEmpty() && known.all { values[it].orEmpty().isBlank() }) null
            else PLACEHOLDER.replace(line) { m -> values[m.groupValues[1]] ?: m.value }
        }.joinToString("\n")
        // eigene Vorlage ohne {screenshot}: die Cover-Einbettung anhaengen, damit das Bild nicht fehlt
        return if (screenshot.isNotBlank() && !md.contains(screenshot)) md + "\n" + screenshot else md
    }

    /** die Werte der Platzhalter, wie templateValues() in popup.js */
    private fun placeholders(n: SamplingNote, dateLabel: String): Map<String, String> {
        val artist = splitArtist(n.title)
        val related = n.related.split(",")
            .map(::cleanLinkText)
            .filter { it.isNotEmpty() }
            .joinToString(", ") { "[[${it}]]" }
        val dataview = listOf(
            "bpm" to n.bpm, "key" to n.musicKey, "speed" to n.speed,
            "timestamp" to n.timestamp, "source" to sourceLabel(n.source), "url" to n.url,
        ).filter { it.second.isNotBlank() }
            .joinToString(" ") { "[${it.first}:: ${it.second}]" }
        return mapOf(
            "title" to n.title,
            "artist" to artist,
            "artistlink" to artistWikilink(artist),
            "timestamp" to n.timestamp,
            "bpm" to n.bpm,
            "key" to n.musicKey,
            "speed" to (normalizeSpeed(n.speed)?.let { s -> "${s}×" } ?: ""),
            "tags" to n.tags,
            "notes" to n.notes.replace("\n", "\n  "), // Folgezeilen bleiben im Listenpunkt
            "source" to sourceLabel(n.source),
            "related" to related,
            "url" to n.url,
            "whosampled" to "https://www.whosampled.com/search/?q=" + ObsidianExporter.percentEncode(n.title),
            "date" to dateLabel,
            "dataview" to dataview,
        )
    }

    /** die obsidian://-URI wie buildObsidianUri() in popup.js (wirft bei zu langen Notizen) */
    fun uriFor(note: SamplingNote, dateLabel: String, dopeness: String = "", screenshot: String = ""): String {
        val fileName = safeFileName(note.title)
        val markdown = "\n" + render(note, dateLabel, dopeness, screenshot) + "\n---\n"
        val params = mutableListOf<String>()
        if (vault.isNotBlank()) params.add("vault=" + ObsidianExporter.percentEncode(vault))
        params.add("filepath=" + ObsidianExporter.percentEncode("$folder/$fileName.md"))
        params.add("mode=append")
        params.add("data=" + ObsidianExporter.percentEncode(markdown))
        params.add("createIfNotExists=true")
        val uri = "obsidian://advanced-uri?" + params.joinToString("&")
        if (uri.length > MAX_URI_LENGTH) throw ObsidianUriTooLongException()
        return uri
    }

    /** oeffnet Obsidian mit der Notiz, wie chrome.tabs.create im Plugin; false = Notiz zu lang */
    fun export(note: SamplingNote, dateLabel: String, dopeness: String = "", screenshot: String = ""): Boolean = try {
        open(uriFor(note, dateLabel, dopeness, screenshot)); true
    } catch (_: ObsidianUriTooLongException) {
        false
    }

    /**
     * Batch ohne Deeplinks: schreibt die Notiz direkt in den Vault-Ordner auf der Festplatte
     * ([vaultRoot] = settings.vaultPath), im selben Ordner, Dateinamen und Block-Aufbau wie der
     * obsidian://-Export mit mode=append - Obsidian nimmt die Datei beim naechsten Oeffnen
     * einfach auf. Serien von Deeplinks gehen dagegen leicht verloren (Obsidian verwirft
     * Links, die zu schnell hintereinander kommen); beim direkten Schreiben kann das nicht
     * passieren. false = der Ordner ist nicht erreichbar oder schreibbar.
     */
    fun exportToVaultDir(note: SamplingNote, dateLabel: String, dopeness: String = "", screenshot: String = "",
                        vaultRoot: Path): Boolean = try {
        val fileName = safeFileName(note.title)
        val markdown = render(note, dateLabel, dopeness, screenshot) + "\n---\n"
        val dir = vaultRoot / folder
        val target = dir / "$fileName.md"
        val fs = FileSystem.SYSTEM
        fs.createDirectories(dir)
        val existing = if (fs.exists(target)) fs.read(target) { readUtf8() } else ""
        // anlegen wie createIfNotExists, anhaengen wie mode=append: mit trennender Leerzeile
        val body = if (existing.isBlank()) markdown else "\n" + markdown
        fs.write(target) { writeUtf8(existing + body) }
        true
    } catch (_: Exception) {
        false
    }

    /** "Kuenstler - Titel" -> "Kuenstler" (leer ohne Trenner), wie splitArtist() in shared.js */
    private fun splitArtist(title: String): String {
        val idx = Regex("""\s[-–—]\s""").find(title)?.range?.first ?: return ""
        return if (idx > 0) title.substring(0, idx).trim() else ""
    }

    /** entfernt Link-gefährliche Zeichen, wie cleanLinkText() in shared.js */
    private fun cleanLinkText(text: String): String = text.replace(Regex("""[\[\]|#^]"""), "").trim()

    /** Wikilink auf den Kuenstler, wie artistWikilink() in shared.js (Wikilinks sind Plugin-Standard) */
    private fun artistWikilink(artist: String): String {
        val name = artist.trim()
        val page = safeFileName(name, "")
        if (page.isEmpty()) return ""
        return if (page == name) "[[${page}]]" else "[[${page}|${cleanLinkText(name).ifBlank { page }}]]"
    }

    /** wie normalizeSpeed() in shared.js: Zahl, aber nicht 1, auf zwei Nachkommastellen gerundet */
    private fun normalizeSpeed(value: String): String? {
        val v = value.trim().replace(",", ".").toDoubleOrNull() ?: return null
        if (v <= 0.0 || v == 1.0) return null
        return (kotlin.math.round(v * 100) / 100.0).toString()
    }

    /** wie sourceLabel()/SOURCES in shared.js */
    fun sourceLabel(id: String): String = SOURCES[id].orEmpty()

    companion object {
        /** wie MAX_URI_LENGTH in popup.js */
        const val MAX_URI_LENGTH = 30000

        private val PLACEHOLDER = Regex("""\{(\w+)\}""")

        /** Dateiname wie safeFileName() in shared.js: ohne verbotene Zeichen, max. 100, ohne Rand-Punkte */
        fun safeFileName(text: String, fallback: String = "Unbenannt"): String =
            text.replace(Regex("""[/\\?%*:|"<>\#\^\[\]]"""), "-")
                .take(100)
                .trim { it == '.' || it.isWhitespace() }
                .ifBlank { fallback }

        /** die Standardvorlage, Zeile fuer Zeile wie DEFAULT_TEMPLATE in shared.js */
        val DEFAULT_TEMPLATE = listOf(
            "- **Timestamp:** {timestamp}",
            "- **BPM:** {bpm}",
            "- **Tonart:** {key}",
            "- **Speed:** {speed}",
            "- **Dopeness:** {dopeness}",
            "- **Künstler:** {artistlink}",
            "- **Quelle:** {source}",
            "- **Verbindungen:** {related}",
            "- **WhoSampled:** [Prüfen]({whosampled})",
            "- **Notiz:** {notes}",
            "- **Tags:** {tags}",
            "- **Link:** [Anhören]({url})",
            "- **Datum:** {date}",
            "{screenshot}",
        ).joinToString("\n")

        /** die Quellen wie SOURCES in shared.js */
        private val SOURCES = mapOf(
            "" to "", "youtube" to "YouTube", "tubehaus" to "TubeHaus", "deezer" to "Deezer",
            "spotify" to "Spotify", "soundcloud" to "SoundCloud", "bandcamp" to "Bandcamp",
            "other" to "Andere",
        )

        /** Common-Main-kompatibles Percent-Encoding, gleichwertig zu strictEncode() in shared.js */
        fun percentEncode(s: String): String = buildString {
            for (b in s.encodeToByteArray()) {
                val c = b.toInt() and 0xFF
                if (c in 0x30..0x39 || c in 0x41..0x5A || c in 0x61..0x7A ||
                    c == 0x2D || c == 0x5F || c == 0x2E || c == 0x7E
                ) append(c.toChar())
                else {
                    append('%')
                    append((c shr 4).toString(16).uppercase())
                    append((c and 0xF).toString(16).uppercase())
                }
            }
        }
    }
}
