package app.tubehaus.sampling.store

import app.tubehaus.sampling.model.Dopeness
import app.tubehaus.sampling.model.SamplingNote

object SamplingMerge {

    const val TOMBSTONE_TTL_MS: Long = 180L * 24 * 3600 * 1000

    /** Feste Feldreihenfolge wie canonicalEntry() der Erweiterung - NIE aendern. */
    private fun canonical(e: SamplingNote) = e

    fun sanitize(raw: SamplingNote): SamplingNote {
        val created = if (raw.createdAt > 0) raw.createdAt else raw.updatedAt
        return canonical(raw.copy(
            createdAt = created,
            updatedAt = if (raw.updatedAt > 0) raw.updatedAt else created,
        ))
    }

    /**
     * Kommutativer Merge zweier Histories (Map songKey -> Liste) + Tombstones.
     * Neuere updatedAt gewinnt; geloeschte IDs werden ueber Tombstones entfernt.
     */
    fun merge(
        a: Map<String, List<SamplingNote>>,
        b: Map<String, List<SamplingNote>>,
        tombstones: Map<String, Long>,
    ): Pair<Map<String, List<SamplingNote>>, Map<String, Long>> {
        val keys = a.keys + b.keys
        val out = buildMap {
            for (key in keys) {
                val byId = LinkedHashMap<String, SamplingNote>()
                for (note in (a[key].orEmpty() + b[key].orEmpty())) {
                    val n = sanitize(note)
                    val prev = byId[n.id]
                    if (prev == null || n.updatedAt > prev.updatedAt ||
                        (n.updatedAt == prev.updatedAt && n.inObsidian && !prev.inObsidian)
                    ) byId[n.id] = n
                }
                val live = byId.values.filter { t -> tombstones[t.id]?.let { it > 0 } != true }
                if (live.isNotEmpty()) put(key, live.sortedBy { it.createdAt })
            }
        }
        val mergedTombs = HashMap(tombstones)
        for ((_, list) in a) for (n in list) if (n.id !in mergedTombs) mergedTombs[n.id] = 0
        for ((_, list) in b) for (n in list) if (n.id !in mergedTombs) mergedTombs[n.id] = 0
        return out to mergedTombs
    }

    /** Lokale Loeschung: Eintrag entfernen und Tombstone setzen. */
    fun delete(
        history: Map<String, List<SamplingNote>>,
        tombstones: Map<String, Long>,
        note: SamplingNote,
        now: Long,
    ): Pair<Map<String, List<SamplingNote>>, Map<String, Long>> {
        val updated = history.mapValues { (_, list) -> list.filterNot { it.id == note.id } }
            .filterValues { it.isNotEmpty() }
        return updated to (tombstones + (note.id to now))
    }

    /** Abgelaufene Tombstones aufraeumen (beim Sync oder App-Start). */
    fun pruneTombstones(tombstones: Map<String, Long>, now: Long) =
        tombstones.filterValues { now - it < TOMBSTONE_TTL_MS }

    /**
     * Dopeness-Bewertungen zusammenfuehren: je Song gewinnt die neuere Aenderung (at),
     * 0 Sterne heben die Bewertung auf. Fehlt "ratings" (alte Gegenstelle), bleibt alles stehen.
     */
    fun mergeRatings(a: Map<String, Dopeness>, b: Map<String, Dopeness>): Map<String, Dopeness> {
        val out = HashMap(a)
        for ((key, r) in b) {
            val old = out[key]
            if (old == null || r.at > old.at) out[key] = r
        }
        return out.filterValues { it.stars in 1..5 }
    }
}
