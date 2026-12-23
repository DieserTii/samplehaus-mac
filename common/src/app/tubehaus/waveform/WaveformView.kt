package app.tubehaus.waveform

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tubehaus.ui.AppState
import app.tubehaus.ui.Sym
import app.tubehaus.ui.tr
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Das Zeichnen der Welle, wie draw() in content.js der Waveform-Erweiterung: pro Band auf das
 * Track-Maximum normiert (Bass ergibt Rot, Mitten Grün, Höhen Blau, der Quotient hoch 0,6),
 * gespielter Teil deckend, der Rest halbtransparent, weißer Playhead; ungemessene Balken als
 * graue Mittellinie. Tippen und Ziehen spult (Klick-Seek der Erweiterung).
 */

/** pro Balken vorbereitete Werte: r, g, b und Höhe, je 0..1 */
private class Viz(val n: Int, val r: FloatArray, val g: FloatArray, val b: FloatArray, val h: FloatArray, val measured: BooleanArray)

/** die Normierung der Erweiterung, einmal vorberechnet statt in jedem Bild */
private fun Waveform.viz(): Viz {
    var ml = 1
    var mm = 1
    var mh = 1
    for (i in 0 until n) {
        val o = i * 4
        val l = d[o + 1].toInt() and 0xff
        val m = d[o + 2].toInt() and 0xff
        val h = d[o + 3].toInt() and 0xff
        if (l > ml) ml = l
        if (m > mm) mm = m
        if (h > mh) mh = h
    }
    val aL = WaveformMath.amp(ml)
    val aM = WaveformMath.amp(mm)
    val aH = WaveformMath.amp(mh)
    val r = FloatArray(n)
    val g = FloatArray(n)
    val b = FloatArray(n)
    val h = FloatArray(n)
    val me = BooleanArray(n)
    for (i in 0 until n) {
        val o = i * 4
        val p = d[o].toInt() and 0xff
        me[i] = p > 0
        r[i] = (WaveformMath.amp(d[o + 1].toInt() and 0xff) / aL).pow(0.6).toFloat()
        g[i] = (WaveformMath.amp(d[o + 2].toInt() and 0xff) / aM).pow(0.6).toFloat()
        b[i] = (WaveformMath.amp(d[o + 3].toInt() and 0xff) / aH).pow(0.6).toFloat()
        h[i] = (p / 255f * 1.5f).coerceAtMost(1f)
    }
    return Viz(n, r, g, b, h, me)
}

@Composable
private fun WaveformCanvas(app: AppState, wf: Waveform, modifier: Modifier = Modifier) {
    val viz = remember(wf) { wf.viz() }
    val st by app.player.state.collectAsState()
    fun seek(x: Float, w: Float) {
        val dur = st.durationMs
        if (dur > 0) app.player.seekTo(((x / w.coerceAtLeast(1f)) * dur).toLong().coerceIn(0L, dur))
    }
    Canvas(modifier
        .pointerInput(viz.n) { detectTapGestures { off -> seek(off.x, size.width.toFloat()) } }
        .pointerInput(viz.n) { detectHorizontalDragGestures { change, _ -> change.consume(); seek(change.position.x, size.width.toFloat()) } }
    ) {
        val wpx = size.width
        val hpx = size.height
        if (wpx < 4f || hpx < 2f) return@Canvas
        val pos = if (st.durationMs > 0) (st.positionMs.toFloat() / st.durationMs).coerceIn(0f, 1f) else 0f
        // auf die Pixelbreite verdichten, nie dünner als 1,2 px pro Balken
        val drawn = minOf(viz.n, maxOf(1, (wpx / 1.2f).toInt()))
        val bw = wpx / drawn
        for (j in 0 until drawn) {
            val a = j * viz.n / drawn
            val b = ((j + 1) * viz.n / drawn).coerceAtLeast(a + 1).coerceAtMost(viz.n)
            var best = -1
            var bestH = 0f
            for (i in a until b) if (viz.measured[i] && viz.h[i] > bestH) { bestH = viz.h[i]; best = i }
            val x = j * bw
            if (best < 0) {
                // noch nicht gemessen: die graue Mittellinie der Erweiterung
                drawLine(Color(0xff888888).copy(alpha = 0.35f), Offset(x, hpx / 2f), Offset(x + bw.coerceAtLeast(1f), hpx / 2f), strokeWidth = 1f)
            } else {
                val mx = maxOf(viz.r[best], viz.g[best], viz.b[best], 0.001f)
                val alpha = if ((j + 0.5f) / drawn <= pos) 1f else 0.5f
                val bh = (viz.h[best] * hpx).coerceAtLeast(1f)
                drawRect(Color(viz.r[best] / mx, viz.g[best] / mx, viz.b[best] / mx, alpha),
                    topLeft = Offset(x, (hpx - bh) / 2f), size = Size(bw.coerceAtLeast(1f), bh))
            }
        }
        // der weiße Playhead
        drawRect(Color.White, topLeft = Offset(pos * wpx - 1f, 0f), size = Size(2f, hpx))
    }
}

/** der dünne Fortschrittsstrich beim Laden */
@Composable
private fun ProgressLine(progress: Float, color: Color = Color.White) {
    Box(Modifier.fillMaxWidth().height(2.dp)) {
        Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).fillMaxHeight().background(color))
    }
}

/** die Welle als Overlay im Player (Einstellung "player"): klein und halbtransparent */
@Composable
fun WaveformStrip(app: AppState, modifier: Modifier = Modifier) {
    val ui by app.waveforms.ui.collectAsState()
    when (ui.status) {
        "idle" -> Surface(
            modifier = modifier.clip(RoundedCornerShape(50)).clickable { app.waveforms.start(ui.videoId) },
            color = Color.Black.copy(alpha = 0.55f),
            shape = RoundedCornerShape(50),
        ) {
            Text(
                tr("Load waveform"),
                color = Color.White, fontSize = 11.sp,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        "error" -> Surface(
            modifier = modifier.clip(RoundedCornerShape(8.dp)).clickable { app.waveforms.start(ui.videoId) },
            color = Color.Black.copy(alpha = 0.55f),
            shape = RoundedCornerShape(8.dp),
        ) {
            // der Grund des Abbruchs statt eines knappen "Erneut versuchen": Tippen setzt fort
            Text(
                if (ui.error.isEmpty()) tr("Try again") else ui.error,
                color = Color(0xffffb0b0), fontSize = 10.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        "loading", "ready" -> {
            val wf = ui.wf ?: return
            Column(modifier) {
                Box(Modifier.fillMaxWidth().height(26.dp).clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.45f))) {
                    if (wf.highest() >= 0) {
                        WaveformCanvas(app, wf, Modifier.fillMaxSize().padding(horizontal = 2.dp))
                    } else if (ui.status == "loading") {
                        // noch kein Balken gemessen: der Zustand als Text, sonst wäre der Streifen leer und stumm
                        Text(tr("Analyzing audio") + " " + (ui.progress * 100).roundToInt() + " %",
                            color = Color.White.copy(alpha = 0.85f), fontSize = 10.sp,
                            modifier = Modifier.align(Alignment.Center))
                    }
                    // stimmt die Welle nicht zum Video: Video neu laden und die Welle von vorn rechnen
                    Box(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp).size(22.dp)
                        .clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.6f)).clickable {
                            app.waveforms.reload(ui.videoId); app.playback.reload()
                        }, contentAlignment = Alignment.Center) {
                        Icon(Sym.Replay.outline, tr("Reload video"), Modifier.size(14.dp), tint = Color.White)
                    }
                }
                if (ui.status == "loading") {
                    Box(Modifier.fillMaxWidth().padding(top = 2.dp)) { ProgressLine(ui.progress) }
                }
            }
        }
    }
}

/** die Welle unter dem Video (Einstellung "below"): mit Titel, Knopf und Fortschritt */
@Composable
fun WaveformSection(app: AppState) {
    val ui by app.waveforms.ui.collectAsState()
    if (ui.status == "none") return
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Waveform"), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.width(10.dp))
            when (ui.status) {
                "loading" -> Text(tr("Analyzing audio") + " " + (ui.progress * 100).roundToInt() + " %",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.7f))
                "idle" -> TextButton(onClick = { app.waveforms.start(ui.videoId) }) { Text(tr("Load waveform")) }
                "error" -> {
                    if (ui.error.isNotEmpty()) Text(tr(ui.error), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { app.waveforms.start(ui.videoId) }) { Text(tr("Try again")) }
                }
                "ready" -> if (ui.wf?.full == false) TextButton(onClick = { app.waveforms.start(ui.videoId) }) { Text(tr("Load waveform")) }
            }
            Spacer(Modifier.weight(1f))
            // stimmt die Welle nicht zum Video: Video neu laden und die Welle von vorn rechnen
            TextButton(onClick = { app.waveforms.reload(ui.videoId); app.playback.reload() }) { Text(tr("Reload video")) }
        }
        val wf = ui.wf
        if (wf != null && (ui.status == "loading" || ui.status == "ready")) {
            Box(Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                WaveformCanvas(app, wf, Modifier.fillMaxSize())
                if (ui.status == "loading") Box(Modifier.align(Alignment.TopCenter).fillMaxWidth()) { ProgressLine(ui.progress) }
            }
        }
    }
}
