package app.tubehaus.ui

import app.tubehaus.engine.Sys
import okio.FileSystem
import okio.Path

/**
 * SampleHaus: ein kleines Diagnoseprotokoll für Fehler, die im Streifen nur als Kurzfassung
 * stehen (etwa die Waveform, die an einer festen Stelle abbricht). Jede Meldung bekommt Zeit
 * und Kennung; die Datei (applog.txt im Datenordner) bleibt auf die letzten Kilobyte
 * begrenzt, damit sie nie anschwillt. Ansehen lässt sie sich in den Sample-Einstellungen
 * (Abschnitt „Diagnose“) und von dort in die Zwischenablage kopieren.
 *
 * absichtlich simpel: ein Objekt, eine Datei, kein Wechseln von Ordnern, keine Abhängigkeiten
 * außer okio; Logger-Aufrufe dürfen aus jedem Kontext kommen und dürfen nie die App werfen.
 * Bewusst ohne synchronized/@Volatile (gibt es im Native-Build nicht): das Protokoll ist
 * nur eine Debug-Ausgabe, ein gelegentlich überholter Lese-Schreib-Lauf verliert allenfalls
 * eine Zeile und stürzt nie ab.
 */
object AppLog {

    private var dir: Path? = null
    private const val MAX_CHARS = 64 * 1024
    private const val MAX_LINES = 500

    /** einmal beim Start mit dem Datenordner der App verbinden (AppState ruft das) */
    fun init(dataDir: Path) { dir = dataDir }

    private fun file(): Path? = dir?.let { it / "applog.txt" }

    /** eine Zeile anhängen; Fehler beim Schreiben gehen bewusst still unter (Protokoll darf nie stören) */
    fun log(tag: String, msg: String) {
        val f = file() ?: return
        try {
            val old = if (FileSystem.SYSTEM.exists(f)) FileSystem.SYSTEM.read(f) { readUtf8() } else ""
            var out = old + "${Sys.deDateTime(Sys.nowMs())} [$tag] ${msg.replace('\n', ' ').take(500)}\n"
            if (out.length > MAX_CHARS) {
                out = out.split('\n').filter { it.isNotBlank() }.takeLast(MAX_LINES).joinToString("\n") + "\n"
            }
            FileSystem.SYSTEM.write(f) { writeUtf8(out) }
        } catch (_: Exception) {
        }
    }

    /** das ganze Protokoll für die Anzeige ("" wenn noch nichts geschrieben wurde) */
    fun tail(): String {
        val f = file() ?: return ""
        return try {
            if (FileSystem.SYSTEM.exists(f)) FileSystem.SYSTEM.read(f) { readUtf8() } else ""
        } catch (_: Exception) {
            ""
        }
    }

    /** das Protokoll leeren, etwa nach einem Löschen aller Waveform-Daten */
    fun clear() {
        val f = file() ?: return
        try {
            if (FileSystem.SYSTEM.exists(f)) FileSystem.SYSTEM.delete(f)
        } catch (_: Exception) {
        }
    }
}
