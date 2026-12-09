package app.tubehaus.sampling.store

import app.tubehaus.engine.Net
import app.tubehaus.engine.Sys
import app.tubehaus.engine.readTextOrNull
import app.tubehaus.engine.writeText
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.sampling.model.SyncPayload
import app.tubehaus.sampling.model.samplingJson
import app.tubehaus.sampling.sync.ServerSyncClient
import app.tubehaus.ui.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import okio.Path

/**
 * JSON-Datei-Persistenz im Stil von data/Store.kt: liest sampling.json beim Anlegen und
 * schreibt Aenderungen debounced zurueck; die Einstellungen liegen in sampling-settings.json.
 * Die Helfer readTextOrNull und writeText kommen aus engine/Files.kt (okio, laeuft ueberall).
 */
@OptIn(FlowPreview::class)
class SamplingFileStore(private val dir: Path, private val scope: CoroutineScope) {

    private val file = dir / "sampling.json"
    private val settingsFile = dir / "sampling-settings.json"

    private val initial: SyncPayload
    /** Grund, falls sampling.json beim Start nicht gelesen werden konnte ("" = ok) */
    private var initialLoadError = ""

    init {
        initial = try {
            file.readTextOrNull()?.takeIf { it.isNotBlank() }
                ?.let { samplingJson.decodeFromString(SyncPayload.serializer(), it) }
        } catch (e: Exception) {
            // eine unlesbare Datei bleibt liegen, statt sie mit nichts zu ueberschreiben
            initialLoadError = (e::class.simpleName ?: "Exception") + ": " + (e.message ?: "ohne Meldung")
            null
        } ?: SyncPayload(emptyMap(), emptyMap())
    }

    /**
     * Aeltere Eintraege (vor dem 1:1-Anschluss an die Erweiterung) lagen unter Schluesseln wie
     * "tubehaus|https://youtu.be/…" und ohne source-Feld; die Erweiterung schluesselt nach Titel
     * (getSongKey in shared.js). Hier wird einmalig neu verschluesselt und source ergaenzt.
     */
    private fun migrate(p: SyncPayload): SyncPayload {
        var changed = false
        val history = HashMap<String, MutableList<SamplingNote>>()
        for ((oldKey, list) in p.history) for (n in list) {
            var note = n
            if (note.source.isBlank() && (note.related.isNotBlank() || note.url.isNotBlank())) {
                note = note.copy(source = note.related.ifBlank { "tubehaus" })
                changed = true
            }
            val key = note.songKey.ifBlank { oldKey }
            if (key != oldKey) changed = true
            history.getOrPut(key) { mutableListOf() }.add(note)
        }
        return if (changed) SyncPayload(history, p.tombstones, p.ratings) else p
    }

    private val pending = MutableStateFlow<SyncPayload?>(null)

    /** ueber AppState erreichbar: app.sampling.store */
    val store = SamplingStore { payload -> pending.value = payload }

    init {
        // das war der Fehler: die Datei wurde gelesen, aber nie in den Store geladen
        store.load(migrate(initial))
        // Diagnose: womit die App gestartet ist (leerer Speicher kann heissen: Datei unlesbar)
        if (initialLoadError.isNotEmpty())
            AppLog.log("sync", "sampling.json UNLESBAR ($initialLoadError), App startet leer")
        AppLog.log("sync", "Speicher beim Start: ${initial.history.size} Songs, " +
            "${initial.history.values.sumOf { it.size }} Eintraege, ${initial.ratings.size} Ratings, " +
            "${initial.tombstones.size} Tombstones")
        pending.drop(1).debounce(500).onEach { p -> if (p != null) write(p) }.launchIn(scope)
    }

    /** die Einstellungen des Moduls (Vault, Ordner, Vorlage, Sync) */
    val settings = MutableStateFlow(loadSettings())

    /**
     * Sync-Status wie renderSyncStatus() in popup.js der Erweiterung: "" = nicht eingerichtet,
     * sonst die letzte Meldung ("✅ Synchronisiert · 06:49" oder ein Fehler).
     */
    val syncStatus = MutableStateFlow("")
    private val syncLock = Mutex()

    init {
        // Paritaet mit scheduleSync() in popup.js: nach jeder Aenderung (entprellt) einmal
        // abgleichen, und einmal beim Start. Das Ersetzen selbst loest keinen Folge-Sync aus:
        // StateFlow vergleicht, und ein Abgleich ohne Aenderung ergibt denselben Stand.
        store.data.drop(1).debounce(4000).onEach { syncNow() }.launchIn(scope)
        syncNow()
    }

    /** Abgleich mit dem Server, wie syncNow()/doSync() in popup.js; laufende Abgleiche laufen nacheinander */
    fun syncNow() {
        val s = settings.value
        if (s.serverUrl.isBlank()) return
        scope.launch {
            if (!syncLock.tryLock()) return@launch
            try {
                val local = store.data.value
                AppLog.log("sync", "Start zu ${s.serverUrl}: lokal ${local.history.size} Songs, " +
                    "${local.history.values.sumOf { it.size }} Eintraege")
                val client = ServerSyncClient(s.serverUrl, s.token, { nowMs() }) { url, body ->
                    Net.post(url, body, mapOf(
                        "Content-Type" to "application/json",
                        "X-Sample-Notes-Token" to s.token,
                    ))
                }
                val merged = client.sync(local)
                if (merged != store.data.value) {
                    store.replaceMerged(merged)
                    val now = store.data.value
                    AppLog.log("sync", "uebernommen: jetzt ${now.history.size} Songs, " +
                        "${now.history.values.sumOf { it.size }} Eintraege")
                } else AppLog.log("sync", "ok, keine Aenderungen")
                syncStatus.value = "✅ Synchronisiert · " + Sys.shortTime(nowMs())
            } catch (e: Exception) {
                AppLog.log("sync", "FEHLER: ${e::class.simpleName}: ${e.message ?: "ohne Meldung"}")
                syncStatus.value = "❌ Sync-Fehler: " + (e.message ?: e.toString()).take(80)
            } finally {
                syncLock.unlock()
            }
        }
    }

    fun saveSettings(s: SamplingSettings) {
        settings.value = s
        try {
            settingsFile.writeText(samplingJson.encodeToString(SamplingSettings.serializer(), s))
        } catch (e: Exception) {
            // der naechste Aufruf schreibt erneut
        }
    }

    private fun loadSettings(): SamplingSettings = try {
        settingsFile.readTextOrNull()?.let { samplingJson.decodeFromString(SamplingSettings.serializer(), it) }
    } catch (e: Exception) { null } ?: SamplingSettings()

    fun nowMs(): Long = Sys.nowMs()

    private fun write(p: SyncPayload) = try {
        file.writeText(samplingJson.encodeToString(SyncPayload.serializer(), p))
    } catch (e: Exception) {
        // der naechste Eintrag (oder App-Start) schreibt erneut
        AppLog.log("sync", "sampling.json SCHREIBEN FEHLGESCHLAGEN: ${e::class.simpleName}: ${e.message ?: "ohne Meldung"}")
    }
}
