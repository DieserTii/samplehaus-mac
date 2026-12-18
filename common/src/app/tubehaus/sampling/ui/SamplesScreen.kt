package app.tubehaus.sampling.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.engine.Video
import app.tubehaus.sampling.model.SamplingNote
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Narrow
import app.tubehaus.ui.Screen
import app.tubehaus.ui.Sym
import app.tubehaus.ui.tr

/** ein Song in der Bibliothek: alle Notizen eines Titels zusammengefasst */
private data class SongRow(
    val key: String,
    val title: String,
    val stars: Int,
    val notes: List<SamplingNote>,   // neueste zuerst
    val bpm: String,
    val musicKey: String,
    val tags: List<String>,
    val videoId: String?,
    val newestAt: Long,
)

/** die Video-ID aus dem Link einer Notiz ("watch?v=…" oder "youtu.be/…"), null ohne Link */
private fun videoIdOf(n: SamplingNote): String? {
    val u = n.url
    Regex("[?&]v=([A-Za-z0-9_-]{11})").find(u)?.let { return it.groupValues[1] }
    Regex("youtu\\.be/([A-Za-z0-9_-]{11})").find(u)?.let { return it.groupValues[1] }
    return null
}

/**
 * Die Sample-Bibliothek: alle Sampling-Notizen nach Song gruppiert, mit Suche, Tag-Filter und
 * Sortierung. Timestamps springen ins Video (wie in der Liste unter dem Video).
 */
@Composable
fun SamplesScreen(app: AppState) {
    val payload by app.sampling.store.data.collectAsState()
    var query by remember { mutableStateOf("") }
    var selectedTags by remember { mutableStateOf(setOf<String>()) }
    var sort by remember { mutableIntStateOf(0) }
    var open by remember { mutableStateOf<String?>(null) }
    val c = MaterialTheme.colorScheme

    val songs = remember(payload) {
        payload.history.entries
            .filter { it.value.isNotEmpty() }
            .map { (key, list) ->
                val notes = list.sortedByDescending { it.createdAt }
                SongRow(
                    key = key,
                    title = notes.first().title,
                    stars = payload.ratings[key]?.stars ?: 0,
                    notes = notes,
                    bpm = notes.firstOrNull { it.bpm.isNotBlank() }?.bpm ?: "",
                    musicKey = notes.firstOrNull { it.musicKey.isNotBlank() }?.musicKey ?: "",
                    tags = notes.flatMap { it.tags.split(',', ' ') }
                        .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                    videoId = notes.firstNotNullOfOrNull { videoIdOf(it) },
                    newestAt = notes.maxOf { it.updatedAt },
                )
            }
    }
    val topTags = remember(payload) { app.sampling.store.topTags(12) }
    val q = query.trim().lowercase()
    val shown = songs.filter { s ->
        (selectedTags.isEmpty() || selectedTags.all { want -> s.tags.any { it.equals(want, ignoreCase = true) } }) &&
            (q.isEmpty() || s.title.lowercase().contains(q) || s.tags.any { it.lowercase().contains(q) } ||
                s.notes.any { it.notes.lowercase().contains(q) || it.bpm.lowercase().contains(q) || it.musicKey.lowercase().contains(q) })
    }.let { list ->
        when (sort) {
            1 -> list.sortedWith(compareByDescending<SongRow> { it.stars }.thenByDescending { it.newestAt })
            2 -> list.sortedBy { it.title.lowercase() }
            else -> list.sortedByDescending { it.newestAt }
        }
    }

    Narrow {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            item {
                Text(tr("Samples"), style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(start = 4.dp, top = 20.dp, bottom = 4.dp))
                Text(
                    if (songs.isEmpty()) tr("No samples yet")
                    else "${songs.size} " + tr("songs") + " · " + songs.sumOf { it.notes.size } + " " + tr("notes"),
                    fontSize = 13.sp, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp),
                )
            }
            if (songs.isNotEmpty()) item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it; },
                    singleLine = true,
                    placeholder = { Text(tr("Search samples")) },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                )
            }
            if (topTags.isNotEmpty()) item {
                Row {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                        items(topTags) { t ->
                            FilterChip(
                                selected = selectedTags.any { it.equals(t, ignoreCase = true) },
                                onClick = {
                                    selectedTags = if (selectedTags.any { it.equals(t, ignoreCase = true) })
                                        selectedTags.filterNot { it.equals(t, ignoreCase = true) }.toSet()
                                    else selectedTags + t
                                },
                                label = { Text(t) },
                            )
                        }
                    }
                    if (selectedTags.isNotEmpty() || query.isNotEmpty()) IconButton(
                        onClick = { selectedTags = emptySet(); query = "" },
                        modifier = Modifier.padding(start = 4.dp),
                    ) {
                        Icon(Sym.Close.outline, tr("Clear filter"), modifier = Modifier.size(18.dp))
                    }
                }
            }
            if (songs.isNotEmpty()) item {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp, bottom = 10.dp)) {
                    FilterChip(selected = sort == 0, onClick = { sort = 0 }, label = { Text(tr("Newest")) })
                    FilterChip(selected = sort == 1, onClick = { sort = 1 }, label = { Text(tr("Dopeness")) })
                    FilterChip(selected = sort == 2, onClick = { sort = 2 }, label = { Text(tr("Title")) })
                }
            }
            if (songs.isNotEmpty() && shown.isEmpty()) item {
                Text(tr("Nothing found"), Modifier.padding(start = 4.dp, top = 20.dp), color = c.onSurfaceVariant)
            }
            items(shown) { s ->
                Column(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(14.dp))
                        .background(c.surfaceContainer).clickable {
                            // a click jumps to the video, at the newest note that has a timestamp (a song
                            // without a video unfolds its notes, as the whole card did before)
                            val vid = s.videoId
                            if (vid != null) {
                                val start = s.notes.firstNotNullOfOrNull { parseTimestamp(it.timestamp) }
                                app.playback.open(Video(vid, s.title), startSec = start?.toLong())
                                app.go(Screen.Watch(vid))
                            } else open = if (open == s.key) null else s.key
                        }
                        .padding(14.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.title, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val meta = buildList {
                                add("${s.notes.size} " + tr("notes"))
                                if (s.bpm.isNotEmpty()) add(s.bpm + " BPM")
                                if (s.musicKey.isNotEmpty()) add(s.musicKey)
                                if (s.tags.isNotEmpty()) add(s.tags.joinToString(" "))
                            }
                            if (meta.isNotEmpty()) Text(meta.joinToString(" · "), fontSize = 12.sp, color = c.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
                        }
                        val stars = dopenessText(s.stars)
                        if (stars.isNotEmpty()) Text("★".repeat(s.stars), fontSize = 16.sp, color = Color(0xFFFFB300),
                            modifier = Modifier.padding(start = 10.dp))
                        val vid = s.videoId
                        if (vid != null) IconButton(onClick = { app.go(Screen.Similar(vid, s.title)) }) {
                            Icon(Sym.Explore.outline, tr("Similar music"), modifier = Modifier.size(18.dp))
                        }
                        // the card's own click goes to the video: the notes unfold over this button
                        IconButton(onClick = { open = if (open == s.key) null else s.key }) {
                            Icon(if (open == s.key) Sym.KeyboardArrowUp.outline else Sym.KeyboardArrowDown.outline,
                                tr("notes"), modifier = Modifier.size(18.dp))
                        }
                    }
                    if (open == s.key) Column(Modifier.padding(top = 8.dp)) {
                        for (n in s.notes) Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Text(n.timestamp.ifBlank { "-" },
                                Modifier.clip(RoundedCornerShape(6.dp)).background(c.surfaceVariant)
                                    .clickable {
                                        val vid = s.videoId ?: return@clickable
                                        app.playback.open(Video(vid, s.title), startSec = parseTimestamp(n.timestamp)?.toLong())
                                        app.go(Screen.Watch(vid))
                                    }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                fontSize = 13.sp, color = c.primary, fontWeight = FontWeight.Bold)
                            Text(n.notes.ifBlank { n.tags }, Modifier.padding(start = 10.dp).weight(1f),
                                fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
