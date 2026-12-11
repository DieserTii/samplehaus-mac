package app.tubehaus.desktop

import app.tubehaus.engine.Net
import app.tubehaus.sampling.analyze.CapturedAudio
import app.tubehaus.ui.AppLog
import com.sun.jna.Pointer
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * SampleHaus: die BPM-/Tonart-Erkennung (der 🎯-Knopf im Notizformular) braucht rohe Mono-Samples
 * des laufenden Videos. iOS lädt dafür das Audio-Format per HTTP-Range-Anfragen selbst (IosAudioTap);
 * der Desktop hat libmpv und lässt eine zweite, stumme mpv-Instanz den Audio-Stream ab der Stelle in
 * eine WAV-Datei dekodieren (ao=pcm, untimed: so schnell wie das Netz und der Dekoder hergeben).
 * Die Datei wird hier gelesen, auf Mono heruntergemischt und als [CapturedAudio] zurückgegeben;
 * die Instanz lebt nur für den einen Aufruf.
 *
 * Fortschritt: time-pos der Dekodier-Instanz minus der Startstelle = schon gelesene Sekunden.
 */
object AudioExtract {

    /** der Grund, warum der letzte Aufruf null geliefert hat ("" = unbekannt); für Platform.lastExtractError */
    @Volatile var lastError = ""
        private set

    suspend fun extract(lib: LibMpv?, url: String?, positionMs: Long, seconds: Int, cache: File,
                        onProgress: (Int) -> Unit): CapturedAudio? {
        lastError = ""
        if (lib == null) return fail("mpv is missing")
        if (url == null) return fail("no audio stream of the open video")
        return withContext(Dispatchers.IO) {
            val startSec = positionMs / 1000.0
            cache.mkdirs()
            val wav = File.createTempFile("samplehaus-", ".wav", cache)
            val ctx = lib.mpv_create()
            if (ctx == null) { wav.delete(); return@withContext fail("mpv wouldn't start") }
            try {
                fun opt(n: String, v: String) { lib.mpv_set_option_string(ctx, n, v) }
                opt("ao", "pcm")
                opt("o", wav.absolutePath)
                opt("terminal", "no")
                opt("really-quiet", "yes")
                opt("video", "no")
                opt("ytdl", "no")
                opt("untimed", "yes")
                opt("audio-client-name", "SampleHaus")
                if (startSec > 0) opt("start", "+%.2f".format(Locale.ROOT, startSec))
                opt("end", "%.2f".format(Locale.ROOT, startSec + seconds))
                Net.serverAuth(url)?.let { opt("http-header-fields", "Authorization: $it") }
                if (lib.mpv_initialize(ctx) < 0) return@withContext fail("mpv wouldn't start")
                lib.mpv_command(ctx, arrayOf("loadfile", url, "replace", null))
                AppLog.log("audio", "Extraktion: ${seconds}s ab ${"%.1f".format(Locale.ROOT, startSec)}s")
                // erst warten, bis mpv die Datei geladen hat: direkt nach loadfile ist der Kern
                // noch idle, und idle-active wäre ein vorzeitiges Ende
                val loadDeadline = System.currentTimeMillis() + 15_000
                while (str(lib, ctx, "path") == null && str(lib, ctx, "eof-reached") != "yes") {
                    ensureActive()
                    if (System.currentTimeMillis() > loadDeadline) return@withContext fail("the audio didn't load")
                    Thread.sleep(100)
                }
                // bis zum Dateiende dekodieren; time-pos meldet die schon geschriebenen Sekunden
                val deadline = System.currentTimeMillis() + 30_000 + seconds * 3_000L
                var reported = -1
                while (true) {
                    ensureActive()
                    if (str(lib, ctx, "eof-reached") == "yes" || str(lib, ctx, "idle-active") == "yes") break
                    if (System.currentTimeMillis() > deadline) return@withContext fail("the audio took too long to read")
                    val pos = str(lib, ctx, "time-pos")?.toDoubleOrNull()
                    if (pos != null) {
                        val loaded = (pos - startSec).toInt().coerceIn(0, seconds)
                        if (loaded != reported) { reported = loaded; onProgress(loaded) }
                    }
                    Thread.sleep(100)
                }
                // mpv schreibt die echten Längen im WAV-Kopf erst beim Ende der Datei
                Thread.sleep(250)
                val audio = readWav(wav) ?: return@withContext fail("the audio didn't decode")
                if (audio.samples.isEmpty()) return@withContext fail("the decoded audio was empty")
                AppLog.log("audio", "dekodiert: ${audio.samples.size / audio.sampleRate}s @ ${audio.sampleRate} Hz")
                audio
            } finally {
                lib.mpv_terminate_destroy(ctx)
                wav.delete()
            }
        }
    }

    private fun fail(msg: String): CapturedAudio? {
        lastError = msg
        AppLog.log("audio", "gescheitert: $msg")
        return null
    }

    /**
     * SampleHaus: WAV-Export - derselbe Dekodierlauf wie in extract(), aber die Datei von mpv
     * wird nicht gelesen und auf Mono gemischt, sondern bleibt unverändert liegen (Original-
     * Sample-Rate, Stereo, 16-Bit-PCM). true = [dest] geschrieben.
     */
    suspend fun extractWav(lib: LibMpv?, url: String?, positionMs: Long, seconds: Int, dest: File,
                          onProgress: (Int) -> Unit): Boolean {
        lastError = ""
        if (lib == null) return failB("mpv is missing")
        if (url == null) return failB("no audio stream of the open video")
        return withContext(Dispatchers.IO) {
            val startSec = positionMs / 1000.0
            dest.parentFile?.mkdirs()
            val ctx = lib.mpv_create() ?: return@withContext failB("mpv wouldn't start")
            try {
                fun opt(n: String, v: String) { lib.mpv_set_option_string(ctx, n, v) }
                opt("ao", "pcm")
                opt("o", dest.absolutePath)
                opt("terminal", "no")
                opt("really-quiet", "yes")
                opt("video", "no")
                opt("ytdl", "no")
                opt("untimed", "yes")
                opt("audio-client-name", "SampleHaus")
                if (startSec > 0) opt("start", "+%.2f".format(Locale.ROOT, startSec))
                opt("end", "%.2f".format(Locale.ROOT, startSec + seconds))
                Net.serverAuth(url)?.let { opt("http-header-fields", "Authorization: $it") }
                if (lib.mpv_initialize(ctx) < 0) return@withContext failB("mpv wouldn't start")
                lib.mpv_command(ctx, arrayOf("loadfile", url, "replace", null))
                AppLog.log("audio", "WAV-Export: ${seconds}s ab ${"%.1f".format(Locale.ROOT, startSec)}s nach ${dest.name}")
                val loadDeadline = System.currentTimeMillis() + 15_000
                while (str(lib, ctx, "path") == null && str(lib, ctx, "eof-reached") != "yes") {
                    ensureActive()
                    if (System.currentTimeMillis() > loadDeadline) return@withContext failB("the audio didn't load")
                    Thread.sleep(100)
                }
                val deadline = System.currentTimeMillis() + 30_000 + seconds * 3_000L
                var reported = -1
                while (true) {
                    ensureActive()
                    if (str(lib, ctx, "eof-reached") == "yes" || str(lib, ctx, "idle-active") == "yes") break
                    if (System.currentTimeMillis() > deadline) return@withContext failB("the audio took too long to read")
                    val pos = str(lib, ctx, "time-pos")?.toDoubleOrNull()
                    if (pos != null) {
                        val loaded = (pos - startSec).toInt().coerceIn(0, seconds)
                        if (loaded != reported) { reported = loaded; onProgress(loaded) }
                    }
                    Thread.sleep(100)
                }
                // mpv schreibt die echten Laengen im WAV-Kopf erst beim Ende der Datei
                Thread.sleep(250)
                if (!dest.exists() || dest.length() < 44) return@withContext failB("the audio didn't decode")
                AppLog.log("audio", "WAV geschrieben: ${dest.length() / 1024} KB")
                true
            } finally {
                lib.mpv_terminate_destroy(ctx)
            }
        }
    }

    private fun failB(msg: String): Boolean {
        lastError = msg
        AppLog.log("audio", "gescheitert: $msg")
        return false
    }

    private fun str(lib: LibMpv, ctx: Pointer, name: String): String? {
        val r = lib.mpv_get_property_string(ctx, name) ?: return null
        return try { r.getString(0, "UTF-8") } finally { lib.mpv_free(r) }
    }

    /** eine WAV lesen (16-Bit-PCM oder 32-Bit-Float) und alle Kanäle auf Mono mischen */
    private fun readWav(f: File): CapturedAudio? {
        val b = try { f.readBytes() } catch (_: Exception) { return null }
        if (b.size < 44 || String(b, 0, 4) != "RIFF" || String(b, 8, 4) != "WAVE") return null
        var format = 0; var channels = 0; var rate = 0; var bits = 0
        var off = -1; var len = 0
        var i = 12
        while (i + 8 <= b.size) {
            val id = String(b, i, 4)
            val sz = le32(b, i + 4)
            if (id == "fmt ") {
                format = le16(b, i + 8)
                channels = le16(b, i + 10)
                rate = le32(b, i + 12)
                bits = le16(b, i + 22)
            } else if (id == "data") {
                off = i + 8
                // die Länge im Kopf stimmt erst, nachdem mpv die Datei geschlossen hat; notfalls der Rest
                len = if (sz > 0 && off + sz <= b.size) sz else b.size - off
                break
            }
            if (sz < 0) break // unsinnige Chunk-Länge: beim Rest der Datei bleiben
            i += 8 + sz + (sz and 1)
        }
        if (off < 0 || channels <= 0 || rate <= 0) return null
        val bytesPer = bits / 8
        if (bytesPer <= 0) return null
        val frames = len / (channels * bytesPer)
        val out = FloatArray(frames)
        var p = off
        for (j in 0 until frames) {
            var acc = 0.0
            for (c in 0 until channels) {
                val v: Double = when {
                    format == 3 && bits == 32 -> Float.fromBits(le32(b, p)).toDouble()
                    format == 1 && bits == 16 -> ((le16(b, p).toShort()).toDouble()) / 32768.0
                    format == 1 && bits == 8 -> ((b[p].toInt() and 0xff) - 128) / 128.0
                    else -> return null
                }
                acc += v
                p += bytesPer
            }
            out[j] = (acc / channels).toFloat()
        }
        return CapturedAudio(out, rate)
    }

    private fun le16(b: ByteArray, at: Int) = (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8)

    private fun le32(b: ByteArray, at: Int) =
        (b[at].toInt() and 0xff) or ((b[at + 1].toInt() and 0xff) shl 8) or
        ((b[at + 2].toInt() and 0xff) shl 16) or ((b[at + 3].toInt() and 0xff) shl 24)
}
