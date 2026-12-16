package app.tubehaus.sampling.store

import app.tubehaus.sampling.model.Dopeness
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.sampling.model.SyncPayload
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Lokale Haltung der Notizen. Die Persistenz wird als Lambda injiziert
 * (SamplingFileStore); die API bleibt gleich.
 */
class SamplingStore(private val persist: suspend (SyncPayload) -> Unit) {

    private val _data = MutableStateFlow(SyncPayload(emptyMap(), emptyMap()))
    val data get() = _data

    fun load(payload: SyncPayload) {
        _data.value = payload
    }

    fun notesFor(songKey: String): List<SamplingNote> =
        _data.value.history[songKey].orEmpty()

    /** die zehn meistgenutzten Tags, fuer die Chips im SamplingSheet */
    fun topTags(limit: Int = 10): List<String> =
        _data.value.history.values.asSequence().flatten()
            .flatMap { n -> n.tags.split(',', ' ') }
            .map { it.trim() }.filter { it.isNotEmpty() }
            .groupingBy { it.lowercase() }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit).map { it.key }

    /** alle je benutzten Tags mit der Zahl ihrer Notizen, haeufigste zuerst (fuer den Tag-Picker) */
    fun allTags(): List<Pair<String, Int>> =
        _data.value.history.values.asSequence().flatten()
            .flatMap { n -> n.tags.split(',', ' ') }
            .map { it.trim() }.filter { it.isNotEmpty() }
            .groupingBy { it.lowercase() }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    /** die Dopeness-Bewertung des Songs (0 = noch keine) */
    fun rating(songKey: String): Int = _data.value.ratings[songKey]?.stars ?: 0

    /** Dopeness setzen (0 = aufheben); "now" = Uhrzeit der Aenderung, entscheidet beim Abgleich */
    suspend fun setRating(songKey: String, stars: Int, now: Long) {
        val current = _data.value
        val ratings = current.ratings.toMutableMap()
        if (stars in 1..5) ratings[songKey] = Dopeness(stars, now) else ratings.remove(songKey)
        apply(current.copy(ratings = ratings))
    }

    suspend fun upsert(note: SamplingNote) {
        val current = _data.value
        val list = current.history[note.songKey].orEmpty().filterNot { it.id == note.id }
        val merged = current.copy(
            history = current.history + (note.songKey to (list + note).sortedBy { it.createdAt })
        )
        apply(merged)
    }

    /** alle Eintraege ueber alle Songs (fuer den Batch-Export "Alle nach Obsidian") */
    fun allNotes(): List<SamplingNote> = _data.value.history.values.flatten()

    /**
     * Batch-Export abgeschlossen: die genannten Eintraege gelten als in Obsidian, mit neuem
     * updatedAt (tombstone-sync-kompatibel, wie markObsidianSent in der Erweiterung).
     */
    suspend fun markObsidianSent(ids: Set<String>, now: Long) {
        if (ids.isEmpty()) return
        val current = _data.value
        var changed = false
        val history = current.history.mapValues { (_, list) ->
            list.map { n ->
                if (n.id in ids && !n.inObsidian) { changed = true; n.copy(inObsidian = true, updatedAt = now) } else n
            }
        }
        if (changed) apply(current.copy(history = history))
    }

    suspend fun delete(note: SamplingNote, now: Long) {
        val (history, tombs) = SamplingMerge.delete(
            _data.value.history, _data.value.tombstones, note, now
        )
        apply(_data.value.copy(history = history, tombstones = tombs))
    }

    suspend fun replaceMerged(incoming: SyncPayload) {
        val current = _data.value
        // Tombstones beider Seiten zusammenführen, wie mergeData() in sync.js: sonst könnte ein
        // Eintrag, der hier gelöscht wurde, über die Gegenstelle zurückkehren
        val tombs = HashMap(current.tombstones)
        for ((id, ts) in incoming.tombstones) if (ts > (tombs[id] ?: 0L)) tombs[id] = ts
        val (history, merged) = SamplingMerge.merge(current.history, incoming.history, tombs)
        // Dopeness: je Song die neuere Bewertung
        val ratings = SamplingMerge.mergeRatings(current.ratings, incoming.ratings)
        apply(current.copy(history = history, tombstones = merged, ratings = ratings))
    }

    /** Restore "Alles ersetzen": der Backup-Inhalt wird unverändert zum neuen Stand (wie replaceContents in sync.js) */
    suspend fun replaceAll(payload: SyncPayload) {
        apply(payload)
    }

    private suspend fun apply(next: SyncPayload) {
        _data.value = next
        persist(next)
    }
}
