package app.tubehaus.sampling.sync

import app.tubehaus.sampling.model.SyncPayload
import app.tubehaus.sampling.model.samplingJson
import app.tubehaus.sampling.store.SamplingMerge
import app.tubehaus.ui.AppLog

/**
 * Abgleich mit der eigenen TubeHaus-Instanz.
 * Endpunkt (serverseitig zu bauen, Skizze in docs/sampling-sync-server.mjs):
 *   POST {base}/api/sampling/sync
 *     Request : SyncPayload (JSON)
 *     Response: SyncPayload (serverseitig gemerged)
 * Auth: Token-Header, wie die uebrigen TubeHaus-APIs.
 *
 * Zusammenfuehren wie mergeData() in sync.js der Erweiterung: Die Tombstones beider Seiten
 * werden zusammengefuehrt (eine Loeschung soll auch auf den anderen Geraeten ankommen, statt
 * dass der Eintrag beim naechsten Abgleich wieder auftaucht), abgelaufene aufgeraeumt.
 */
class ServerSyncClient(
    private val baseUrl: String,
    private val token: String,
    private val now: () -> Long,
    private val http: suspend (url: String, body: String) -> String, // plattformabhaengig
) {
    suspend fun sync(local: SyncPayload): SyncPayload {
        val pruned = local.copy(tombstones = SamplingMerge.pruneTombstones(local.tombstones, now()))
        val responseText = http("$baseUrl/api/sampling/sync", samplingJson.encodeToString(SyncPayload.serializer(), pruned))
        AppLog.log("sync", "Antwort ${responseText.length / 1024} KB von $baseUrl")
        val response = samplingJson.decodeFromString(SyncPayload.serializer(), responseText)
        AppLog.log("sync", "Server-Stand: ${response.history.size} Songs, " +
            "${response.history.values.sumOf { it.size }} Eintraege, ${response.ratings.size} Ratings")
        // Tombstones beider Seiten vereinigen, wie mergeData() in sync.js
        val tombs = HashMap(pruned.tombstones)
        for ((id, ts) in response.tombstones) if (ts > (tombs[id] ?: 0L)) tombs[id] = ts
        val (history, merged) = SamplingMerge.merge(pruned.history, response.history, tombs)
        // Dopeness: die neuere Bewertung je Song gewinnt (alte Server lassen "ratings" weg)
        val ratings = SamplingMerge.mergeRatings(pruned.ratings, response.ratings)
        return SyncPayload(history, SamplingMerge.pruneTombstones(merged, now()), ratings)
    }
}
