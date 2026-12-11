package app.tubehaus.sampling.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Music
import app.tubehaus.engine.Song
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Narrow
import app.tubehaus.ui.SongRow
import app.tubehaus.ui.tr
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Suchbegriffe zum Graben: aus den Tags des Songs (Genre + Epoche, z. B. "soul funk 70s") und
 * vom Interpreten im Titel ("Kuenstler - Titel"). Alles laeuft ueber die YouTube-Suche der App,
 * ohne Drittanbieter. Ohne Tags und ohne Interpreten bleibt nur das Radio.
 */
internal fun digQueries(title: String, tags: List<String>): List<String> {
    val era = tags.firstOrNull { Regex("""^(19|20)?\d0?s$|^(19|20)\d\d$""").matches(it) }
    val genres = tags.filter { it != era }.take(2)
    val artist = title.split(Regex("""\s[-–—]\s""")).firstOrNull()?.trim()
        ?.takeIf { it.isNotEmpty() && it.length < 40 }
    val qs = mutableListOf<String>()
    if (genres.isNotEmpty()) {
        val g = genres.joinToString(" ") + (era?.let { " $it" } ?: "")
        qs += g
        qs += "rare $g"
        qs += "$g mix"
    }
    if (artist != null) {
        qs += "$artist full album"
        qs += "$artist deep cuts"
    }
    return qs.take(5)
}

/** was beim Graben nicht in die Liste soll: Reactions, Karaoke, verlangsame 8-D-Versionen, Stunden-Loops */
private val JUNK = Regex("""(?i)\b(reaction|reacts|karaoke|8d|slowed|sped up|nightcore|1 hour|10 hours|loop)\b""")

/**
 * Aehnliche Musik zum laufenden/ausgewaehlten Song, nur ueber YouTube: das Radio (YouTubes eigene
 * Mix-Playlist zu dem Video) und Grabbares aus Tag-Suchen (seltene Stuecke, Mixes, Alben).
 * Antippen spielt den Song mit der jeweiligen Liste als Warteschlange, Radio laeuft danach weiter.
 */
@Composable
fun SimilarScreen(app: AppState, videoId: String, title: String) {
    val payload by app.sampling.store.data.collectAsState()
    val tags = remember(payload, title) {
        payload.history[sampleSongKey(title)].orEmpty()
            .flatMap { it.tags.split(',') }.map { it.trim().removePrefix("#") }
            .filter { it.isNotEmpty() }.distinct()
    }
    var radio by remember { mutableStateOf<List<Song>>(emptyList()) }
    var digs by remember { mutableStateOf<List<Pair<String, List<Song>>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(videoId, tags) {
        loading = true
        coroutineScope {
            val r = async { runCatching { Music.radio(videoId) }.getOrDefault(emptyList()) }
            val queries = digQueries(title, tags)
            val found = queries.map { q -> async { q to runCatching { Music.songsFor(q) }.getOrDefault(emptyList()) } }
            radio = r.await().filter { it.id != videoId }.take(25)
            val seen = mutableSetOf(videoId)
            digs = found.mapNotNull { task ->
                val (q, list) = task.await()
                val clean = list.filter { seen.add(it.id) && !JUNK.containsMatchIn(it.title) }.take(12)
                if (clean.isEmpty()) null else q to clean
            }
            loading = false
        }
    }
    val c = MaterialTheme.colorScheme
    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                Text(tr("Similar music"), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 4.dp, top = 20.dp))
                Text(cleanSongTitle(title), fontSize = 13.sp, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp))
                if (tags.isNotEmpty()) Text(tags.joinToString(" ") { "#$it" }, fontSize = 12.sp, color = c.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
            }
            if (loading) item { Row(Modifier.padding(start = 4.dp, top = 40.dp)) { CircularProgressIndicator() } }
            if (radio.isNotEmpty()) {
                item(key = "hr") { DigHeader(tr("Radio")) }
                itemsIndexed(radio, key = { _, s -> "r" + s.id }) { i, s ->
                    SongRow(app, s) { app.playback.playSongs(radio, i, radio = true) }
                }
            }
            for ((q, list) in digs) {
                item(key = "h$q") { DigHeader(q) }
                itemsIndexed(list, key = { _, s -> "d" + s.id }) { i, s ->
                    SongRow(app, s) { app.playback.playSongs(list, i, radio = true) }
                }
            }
            if (!loading && radio.isEmpty() && digs.isEmpty()) item {
                Text(tr("Nothing found"), Modifier.padding(start = 4.dp, top = 20.dp), color = c.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun DigHeader(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(start = 4.dp, top = 18.dp, bottom = 4.dp))
}
