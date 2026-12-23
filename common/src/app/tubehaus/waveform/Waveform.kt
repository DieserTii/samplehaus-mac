package app.tubehaus.waveform

import app.tubehaus.sampling.analyze.CapturedAudio
import app.tubehaus.ui.AppLog
import app.tubehaus.ui.Platform
import app.tubehaus.ui.VideoPlayer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import okio.FileSystem
import okio.Path

/**
 * 1:1-Port der Waveform-Erweiterung (waveform/content.js): ein Balkenraster über die gesamte
 * Videolänge, je Balken 4 Werte 0..255: [Peak, Bass < 250 Hz, Mitten 250-4000 Hz, Höhen
 * 4000-16000 Hz], in dB quantisiert (dB-Bereich 0..255 für -90..0 dB).
 *
 * Die Erweiterung misst live am laufenden Ton und scannt dafür still im Schnelldurchlauf vor.
 * Die App spielt HLS und kann nichts live abgreifen, deshalb wird das Audio einmal offline
 * dekodiert (Platform.extractAudio, derselbe Weg wie die BPM-Erkennung) und in 1-Minuten-Stücken
 * durch FFT-Fenster in das Raster geschrieben. Gezeichnet wird wie in der Erweiterung: pro Band
 * auf das Track-Maximum normiert, Bass ergibt Rot, Mitten Grün, Höhen Blau, dazu ein weißer
 * Playhead; ungemessene Balken bleiben eine graue Mittellinie.
 */

/** die fertige Welle: [d] ist 4·[n] Bytes vorzeichenlos (Peak/Bass/Mitten/Höhen je 0..255) */
class Waveform(val n: Int, val d: ByteArray, val full: Boolean) {
    /** Balken [i] schon gemessen? */
    fun measured(i: Int): Boolean = (d[i * 4].toInt() and 0xff) != 0

    /** der höchste gemessene Balken (-1 ohne Messung): bis dahin war die Analyse gekommen */
    fun highest(): Int {
        for (i in n - 1 downTo 0) if (measured(i)) return i
        return -1
    }
}

/** was die Watch-Seite über die Welle des offenen Videos weiß */
data class WaveformUi(
    val videoId: String = "",
    /** none: nichts bekannt, idle: wartet auf den Knopf, loading: wird berechnet, ready, error */
    val status: String = "none",
    val wf: Waveform? = null,
    /** 0..1, während geladen wird */
    val progress: Float = 0f,
    val error: String = "",
)

object WaveformMath {

    /** Auflösung wie in der Erweiterung: Balken über die gesamte Länge */
    const val N = 1600
    private const val FFT = 4096

    private val twiddles = HashMap<Int, Pair<DoubleArray, DoubleArray>>()
    private val windows = HashMap<Int, DoubleArray>()

    private fun tw(len: Int): Pair<DoubleArray, DoubleArray> = twiddles.getOrPut(len) {
        val half = len shr 1
        val wr = DoubleArray(half)
        val wi = DoubleArray(half)
        for (k in 0 until half) {
            val a = -2.0 * PI * k / len
            wr[k] = cos(a)
            wi[k] = sin(a)
        }
        wr to wi
    }

    private fun hann(n: Int): DoubleArray = windows.getOrPut(n) {
        DoubleArray(n) { i -> 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1)) }
    }

    /** In-place radix-2 FFT (Länge muss Zweierpotenz sein), wie die im Analyzer */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var i = 1
        var j = 0
        while (i < n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
            i++
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val (wr, wi) = tw(len)
            var b = 0
            while (b < n) {
                for (k in 0 until half) {
                    val u = b + k
                    val v = u + half
                    val ar = wr[k] * re[v] - wi[k] * im[v]
                    val ai = wr[k] * im[v] + wi[k] * re[v]
                    re[v] = re[u] - ar
                    im[v] = im[u] - ai
                    re[u] += ar
                    im[u] += ai
                }
                b += len
            }
            len = len shl 1
        }
    }

    /** dB-Quantisierung wie AMP in content.js: [q] (0..255) zurück zur Amplitude */
    fun amp(q: Int): Double = 10.0.pow((q / 255.0 * 90 - 90) / 20.0)

    /**
     * Schreibt [samples] (Mono-PCM ab Sekunde [offsetSec]) in das Raster [d] (4·N Bytes, das
     * Maximum bleibt stehen). [videoSec] ist die Länge des ganzen Videos: Sie bestimmt, in
     * welchen Balken ein Fenster fällt. Ein Fenster pro halber Balkenbreite, damit auch kurze
     * Videos keine Lücken behalten.
     */
    fun accumulate(d: ByteArray, samples: FloatArray, rate: Int, offsetSec: Int, videoSec: Int) {
        if (videoSec <= 0 || rate <= 0 || samples.size < FFT) return
        val win = hann(FFT)
        val winSum = win.sum()
        val hz = rate.toDouble() / FFT
        // die Bandgrenzen wie makeAnalyser() in content.js: Bass bis 250 Hz, Mitten bis 4 kHz, Höhen bis 16 kHz
        val b1 = maxOf(2, (250 / hz).roundToInt())
        val b2 = (4000 / hz).roundToInt()
        val b3 = minOf(FFT / 2, (16000 / hz).roundToInt())
        val bucketLen = rate.toDouble() * videoSec / N
        val hop = maxOf(64, minOf(FFT / 2, (bucketLen / 2).toInt()))
        val re = DoubleArray(FFT)
        val im = DoubleArray(FFT)
        var i = 0
        while (i + FFT <= samples.size) {
            var pk = 0f
            for (k in 0 until FFT) {
                val s = samples[i + k]
                val a = if (s < 0f) -s else s
                if (a > pk) pk = a
                re[k] = s.toDouble() * win[k]
                im[k] = 0.0
            }
            fft(re, im)
            // der Balken, in dessen Zeit die Fenstermitte fällt
            val t = offsetSec + (i + FFT / 2).toDouble() / rate
            val o = ((t / videoSec) * N).toInt().coerceIn(0, N - 1) * 4
            val p = (pk * 255f).toInt().coerceIn(0, 255)
            if (p > (d[o].toInt() and 0xff)) d[o] = p.toByte()
            put(d, o + 1, band(re, im, 1, b1, winSum))
            put(d, o + 2, band(re, im, b1, b2, winSum))
            put(d, o + 3, band(re, im, b2, b3, winSum))
            i += hop
        }
    }

    private fun put(d: ByteArray, o: Int, v: Int) {
        if (v > (d[o].toInt() and 0xff)) d[o] = v.toByte()
    }

    /** Bandenergie in dB quantisiert (0..255 für -90..0 dB), wie band() in content.js */
    private fun band(re: DoubleArray, im: DoubleArray, a: Int, b: Int, winSum: Double): Int {
        var s = 0.0
        for (k in a until b) {
            // Vollskala-Sinus steht danach bei 0 dB, wie getFloatFrequencyData der Erweiterung
            val m = 2.0 * sqrt(re[k] * re[k] + im[k] * im[k]) / winSum
            s += m * m
        }
        val db = 10.0 * log10(s / maxOf(1, b - a) + 1e-12)
        return ((db + 90) / 90 * 255).roundToInt().coerceIn(0, 255)
    }
}

/**
 * Die Welle des offenen Videos: beim Öffnen aus dem Cache (data/waveforms/<id>.wf), sonst im
 * WLAN automatisch vorab berechnet, außerhalb nur auf Knopfdruck. In Stücken à 1 Minute
 * dekodiert (RAM: 60 s · 48 kHz Float ≈ 12 MB je Kopie, Swift und Kotlin, danach wieder frei);
 * nach jedem Stück ist der Zwischenstand gesichert, das Weggehen verliert also nichts. Länger
 * als [maxSeconds] wird nicht vorab gerechnet: der Rest des Videos bleibt grau.
 */
class WaveformModel(private val platform: Platform, private val player: VideoPlayer, private val scope: CoroutineScope) {

    private val _ui = MutableStateFlow(WaveformUi())
    val ui: StateFlow<WaveformUi> = _ui
    private var job: Job? = null

    private val maxSeconds = 1800
    private val chunk = 60

    private fun dir(): Path = platform.dataDir / "waveforms"
    private fun file(id: String): Path = dir() / "$id.wf"

    /** beim Öffnen des Videos: aus dem Cache, sonst im WLAN automatisch, sonst auf den Knopf warten */
    fun open(videoId: String, durationMs: Long, auto: Boolean) {
        if (videoId.isEmpty()) return
        var s = _ui.value
        if (s.videoId != videoId) {
            job?.cancel()
            job = null
            s = WaveformUi(videoId = videoId)
            _ui.value = s
        }
        if (job?.isActive == true || s.status == "ready") return
        // Livestreams (keine bekannte oder eine absurde Länge) bekommen keine Welle
        if (durationMs <= 0 || durationMs > 24L * 3600 * 1000) return
        val cached = load(videoId)
        if (cached != null) {
            _ui.value = WaveformUi(videoId, "ready", cached)
            // eine halbe Welle wird im WLAN von selbst weitergerechnet
            if (auto && !cached.full) start(videoId)
            return
        }
        if (auto) start(videoId)
        else if (s.status == "none") _ui.value = s.copy(status = "idle")
    }

    /** Analyse starten (der Knopf): eine vorhandene Teilwelle wird fortgesetzt */
    fun start(videoId: String) {
        if (videoId.isEmpty() || job?.isActive == true || !platform.canWaveform) return
        val durationMs = player.state.value.durationMs
        if (durationMs <= 0) return
        job?.cancel()
        job = scope.launch {
            val id = videoId
            val videoSec = (durationMs / 1000).toInt()
            if (videoSec <= 0) return@launch
            val capSec = minOf(videoSec, maxSeconds)
            val cached = load(id)
            if (cached != null && cached.full) {
                _ui.update { if (it.videoId == id) it.copy(status = "ready", wf = cached, progress = 1f) else it }
                return@launch
            }
            val acc = cached?.d?.copyOf() ?: ByteArray(4 * WaveformMath.N)
            var from = 0
            if (cached != null) {
                val hi = cached.highest()
                if (hi >= 0) from = minOf(capSec, (((hi + 1).toDouble() / cached.n) * videoSec).roundToInt())
            }
            AppLog.log("welle", "Analyse $id: Video ${videoSec}s, gerechnet bis ${capSec}s, fort ab ${from}s")
            if (from >= capSec) {
                val done = Waveform(WaveformMath.N, acc, videoSec <= maxSeconds)
                save(id, done)
                AppLog.log("welle", "bereits vollstaendig: $id")
                _ui.update { if (it.videoId == id) it.copy(status = "ready", wf = done, progress = 1f) else it }
                return@launch
            }
            _ui.update {
                if (it.videoId == id) it.copy(status = "loading", wf = Waveform(WaveformMath.N, acc.copyOf(), false),
                    progress = if (capSec > 0) from.toFloat() / capSec else 0f, error = "") else it
            }
            var t = from
            try {
                while (t < capSec) {
                    val secs = minOf(chunk, capSec - t)
                    val audio = readChunk(id, t, secs, capSec)
                    if (audio == null) {
                        // auch nach Wiederholungen nicht lesbar: der Zwischenstand bleibt gesichert,
                        // der Grund steht im UI, und der Knopf setzt ab dem letzten Stueck fort
                        val why = platform.lastExtractError
                        val at = "${t / 60}:${(t % 60).toString().padStart(2, '0')}"
                        val of = "${capSec / 60}:${(capSec % 60).toString().padStart(2, '0')}"
                        AppLog.log("welle", "Stück ab ${at} gescheitert: ${why.ifEmpty { "Grund fehlt" }} (von $of)")
                        if (Waveform(WaveformMath.N, acc, false).highest() >= 0) save(id, Waveform(WaveformMath.N, acc, false))
                        _ui.update {
                            if (it.videoId == id) it.copy(status = "error", wf = Waveform(WaveformMath.N, acc.copyOf(), false),
                                error = if (why.isEmpty()) "Audio nicht lesbar bei $at von $of (Grund fehlt)" else "$why (bei $at von $of)") else it
                        }
                        return@launch
                    }
                    withContext(Dispatchers.Default) { WaveformMath.accumulate(acc, audio.samples, audio.sampleRate, t, videoSec) }
                    // diagnostisch wichtig: dekodiert, aber digital stumm? Sonst bliebe die Welle leerg und stumm
                    if (t == from && Waveform(WaveformMath.N, acc, false).highest() < 0) {
                        AppLog.log("welle", "dekodiertes Stück ab ${t}s ist digital stumm")
                        _ui.update { if (it.videoId == id) it.copy(status = "error", error = "The decoded audio was silent") else it }
                        return@launch
                    }
                    t += secs
                    // Zwischenstand sichern: das Weggehen verliert so höchstens das laufende Stück
                    save(id, Waveform(WaveformMath.N, acc, false))
                    AppLog.log("welle", "Stück bis ${t}s ok (${capSec}s Ziel)")
                    _ui.update {
                        if (it.videoId == id) it.copy(wf = Waveform(WaveformMath.N, acc.copyOf(), false),
                            progress = if (capSec > 0) (t.toFloat() / capSec).coerceIn(0f, 1f) else 0f) else it
                    }
                }
                val done = Waveform(WaveformMath.N, acc, videoSec <= maxSeconds)
                save(id, done)
                AppLog.log("welle", "fertig: $id")
                _ui.update { if (it.videoId == id) it.copy(status = "ready", wf = done, progress = 1f) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Netz- oder Dekodierfehler: der Zwischenstand bleibt gesichert, der Grund steht im UI
                val kind = e::class.simpleName ?: "Exception"
                AppLog.log("welle", "Ausnahme: $kind: ${e.message ?: "ohne Meldung"}")
                if (Waveform(WaveformMath.N, acc, false).highest() >= 0) save(id, Waveform(WaveformMath.N, acc, false))
                _ui.update {
                    if (it.videoId == id) it.copy(status = "error", wf = Waveform(WaveformMath.N, acc.copyOf(), false),
                        error = platform.lastExtractError.ifEmpty { "$kind: ${e.message ?: "ohne Meldung"}" }) else it
                }
            }
        }
    }

    /**
     * Ein Stueck Ton laden, tolerant gegen einzelne Netzfehler: erst nach drei Versuchen (mit
     * wachsender Pause) gilt es als gescheitert. Zuvor war ein einziger Fehlschlag das Ende der
     * ganzen Analyse, obwohl der naechste Versuch meist glueckt.
     */
    private suspend fun readChunk(id: String, t: Int, secs: Int, capSec: Int): CapturedAudio? {
        repeat(3) { attempt ->
            yield()
            try {
                val a = platform.extractAudio(t * 1000L, secs) { loaded ->
                    _ui.update { u ->
                        if (u.videoId == id && u.status == "loading" && capSec > 0)
                            u.copy(progress = ((t + loaded).toFloat() / capSec).coerceIn(0f, 1f)) else u
                    }
                }
                if (a != null) return a
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (attempt < 2) delay(1500L * (attempt + 1))
        }
        return null
    }

    /** die Watch-Seite wurde verlassen: die Analyse stoppt (der Zwischenstand ist pro Stück gesichert) */
    fun close() {
        job?.cancel()
        job = null
    }

    /**
     * Neuladen (der Knopf an der Welle): die gesicherte Welle wegwerfen und von vorn rechnen -
     * eine Welle, die nicht zum Video passt (falsche Dauer, falscher Stand), bekommt so keine
     * zweite Chance. Der Knopf daneben laedt auch das Video selbst neu (Playback.reload).
     */
    fun reload(videoId: String) {
        if (videoId.isEmpty() || !platform.canWaveform) return
        job?.cancel()
        job = null
        runCatching { FileSystem.SYSTEM.delete(file(videoId)) }
        _ui.value = WaveformUi(videoId = videoId)
        start(videoId)
    }

    private fun load(id: String): Waveform? = try {
        val f = file(id)
        if (!FileSystem.SYSTEM.exists(f)) null
        else FileSystem.SYSTEM.read(f) {
            val head = readUtf8(4)
            val n = readInt()
            if (head != "SWF1" || n != WaveformMath.N) null
            else {
                val full = readByte().toInt() != 0
                val d = ByteArray(4 * n)
                readFully(d)
                Waveform(n, d, full)
            }
        }
    } catch (_: Exception) { null }

    private fun save(id: String, wf: Waveform) {
        try {
            FileSystem.SYSTEM.createDirectories(dir())
            FileSystem.SYSTEM.write(file(id)) {
                writeUtf8("SWF1")
                writeInt(wf.n)
                writeByte(if (wf.full) 1 else 0)
                write(wf.d, 0, wf.d.size)
            }
        } catch (_: Exception) { }
    }
}
