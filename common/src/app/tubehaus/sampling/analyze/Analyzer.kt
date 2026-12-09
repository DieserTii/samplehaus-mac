package app.tubehaus.sampling.analyze

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 1:1-Port von analyzer.js der Sample-Notes-Erweiterung: BPM- und Tonart-Erkennung auf rohen
 * Mono-Audio-Samples (Float32). Reine Mathematik, keine Plattform-APIs.
 *
 * BPM:    Onset-Staerke (Spektralfluss) -> Autokorrelation -> Kamm-Bewertung ueber Vielfache
 *         der Taktperiode -> Tempo-Prior (bevorzugt ~100 BPM).
 * Tonart: Chroma (Tonhoehenklassen) aus langen FFT-Fenstern -> Krumhansl-Kessler-Profile
 *         fuer Dur/Moll.
 */
object Analyzer {

    // ---------- FFT ----------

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

    /** In-place radix-2 FFT (Laenge muss Zweierpotenz sein). */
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
            val w = tw(len)
            val wr = w.first
            val wi = w.second
            var base = 0
            while (base < n) {
                for (k in 0 until half) {
                    val a = base + k
                    val b = a + half
                    val tr = re[b] * wr[k] - im[b] * wi[k]
                    val ti = re[b] * wi[k] + im[b] * wr[k]
                    re[b] = re[a] - tr
                    im[b] = im[a] - ti
                    re[a] += tr
                    im[a] += ti
                }
                base += len
            }
            len = len shl 1
        }
    }

    /** Blockmittelung = einfacher Tiefpass + Downsampling */
    private fun decimate(samples: FloatArray, factor: Int): FloatArray {
        if (factor <= 1) return samples
        val n = samples.size / factor
        val out = FloatArray(n)
        for (i in 0 until n) {
            var s = 0.0
            val base = i * factor
            for (j in 0 until factor) s += samples[base + j].toDouble()
            out[i] = (s / factor).toFloat()
        }
        return out
    }

    private fun rms(samples: FloatArray): Double {
        if (samples.isEmpty()) return 0.0
        var s = 0.0
        for (x in samples) s += x.toDouble() * x
        return sqrt(s / samples.size)
    }

    // ---------- BPM ----------

    private const val BPM_MIN = 60.0
    private const val BPM_MAX = 200.0
    private const val BPM_PRIOR_CENTER = 100.0
    private const val BPM_PRIOR_SIGMA_OCT = 1.0
    private val COMB_WEIGHTS = doubleArrayOf(1.0, 0.7, 0.5, 0.35)

    private class Onset(val env: DoubleArray, val hopSec: Double)

    private fun onsetEnvelope(samples: FloatArray, sampleRate: Int): Onset? {
        val factor = maxOf(1, (sampleRate / 11025.0).roundToInt())
        val x = decimate(samples, factor)
        val fs = sampleRate.toDouble() / factor
        val n = 512
        val hop = 64
        val win = hann(n)
        val nFrames = (x.size - n) / hop + 1
        if (nFrames < 200) return null
        val bins = n / 2
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var prev = DoubleArray(bins)
        var cur = DoubleArray(bins)
        val flux = DoubleArray(nFrames)
        for (t in 0 until nFrames) {
            val off = t * hop
            for (i in 0 until n) {
                re[i] = x[off + i] * win[i]
                im[i] = 0.0
            }
            fft(re, im)
            var f = 0.0
            for (k in 1 until bins) {
                cur[k] = ln(1.0 + 10.0 * hypot(re[k], im[k]))
                val d = cur[k] - prev[k]
                if (d > 0 && t > 0) f += d
            }
            flux[t] = f / bins
            val tmp = prev
            prev = cur
            cur = tmp
        }
        // lokalen Mittelwert (~0,5 s) abziehen und gleichrichten
        val hopSec = hop / fs
        val w = maxOf(3, (0.5 / hopSec).roundToInt())
        val prefix = DoubleArray(nFrames + 1)
        for (i in 0 until nFrames) prefix[i + 1] = prefix[i] + flux[i]
        val env = DoubleArray(nFrames)
        for (i in 0 until nFrames) {
            val a = maxOf(0, i - (w shr 1))
            val b = minOf(nFrames, i + (w shr 1) + 1)
            env[i] = maxOf(0.0, flux[i] - (prefix[b] - prefix[a]) / (b - a))
        }
        var m = 0.0
        for (i in 0 until nFrames) m += env[i]
        m /= nFrames
        for (i in 0 until nFrames) env[i] -= m
        return Onset(env, hopSec)
    }

    private fun autocorrelate(env: DoubleArray, maxLag: Int): DoubleArray {
        val n = env.size
        val ac = DoubleArray(maxLag + 2)
        for (l in 0..maxLag + 1) {
            var s = 0.0
            for (i in 0 until n - l) s += env[i] * env[i + l]
            ac[l] = s / (n - l)
        }
        val zero = if (ac[0] != 0.0) ac[0] else 1e-12
        for (l in ac.indices) ac[l] = maxOf(0.0, ac[l] / zero)
        return ac
    }

    private fun interp(arr: DoubleArray, x: Double): Double {
        val i = x.toInt()
        if (i < 0 || i + 1 >= arr.size) return 0.0
        val f = x - i
        return arr[i] * (1 - f) + arr[i + 1] * f
    }

    data class BpmResult(val bpm: Double, val confidence: Double)

    /** [center]: bevorzugtes Tempo fuer die Oktav-Entscheidung (Plugin: 90/100/128 je nach Einstellung). */
    fun estimateBpm(samples: FloatArray, sampleRate: Int, center: Double = BPM_PRIOR_CENTER): BpmResult? {
        val o = onsetEnvelope(samples, sampleRate) ?: return null
        val env = o.env
        val hopSec = o.hopSec
        val maxLag = (ceil(60.0 / BPM_MIN / hopSec) * COMB_WEIGHTS.size).toInt() + 2
        if (env.size < maxLag * 2) return null
        val ac = autocorrelate(env, maxLag)
        var bestBpm = 0.0
        var bestWeighted = -1.0
        var bestRaw = 0.0
        var bpm = BPM_MIN
        while (bpm <= BPM_MAX) {
            val lag = 60.0 / bpm / hopSec
            var raw = 0.0
            for (k in COMB_WEIGHTS.indices) raw += COMB_WEIGHTS[k] * interp(ac, lag * (k + 1))
            val prior = exp(-0.5 * (log2(bpm / center) / BPM_PRIOR_SIGMA_OCT).pow(2))
            if (raw * prior > bestWeighted) {
                bestWeighted = raw * prior
                bestBpm = bpm
                bestRaw = raw
            }
            bpm += 0.25
        }
        if (bestRaw <= 0.0) return null
        // Staerke der Periodizitaet (0 = Rauschen, >1 = sehr klarer Beat)
        val confidence = maxOf(0.0, minOf(1.0, bestRaw / 1.2))
        return BpmResult(bestBpm, confidence)
    }

    // ---------- Tonart ----------

    private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    private val MAJOR_NAMES = arrayOf("C", "Db", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    private val MINOR_NAMES = arrayOf("Cm", "C#m", "Dm", "Ebm", "Em", "Fm", "F#m", "Gm", "Abm", "Am", "Bbm", "Bm")

    private fun pearson(a: DoubleArray, b: DoubleArray): Double {
        val n = a.size
        var ma = 0.0
        var mb = 0.0
        for (i in 0 until n) { ma += a[i]; mb += b[i] }
        ma /= n
        mb /= n
        var num = 0.0
        var da = 0.0
        var db = 0.0
        for (i in 0 until n) {
            val x = a[i] - ma
            val y = b[i] - mb
            num += x * y
            da += x * x
            db += y * y
        }
        return if (da != 0.0 && db != 0.0) num / sqrt(da * db) else 0.0
    }

    /** Camelot-Code (z. B. "8A" = A-Moll, "8B" = C-Dur) */
    fun camelotCode(pc: Int, minor: Boolean): String {
        val majorPc = if (minor) (pc + 3) % 12 else pc
        val n = ((majorPc * 7) % 12 + 7) % 12 + 1
        return n.toString() + if (minor) "A" else "B"
    }

    private fun chromaFromSamples(samples: FloatArray, sampleRate: Int): DoubleArray? {
        val factor = maxOf(1, (sampleRate / 22050.0).roundToInt())
        val x = decimate(samples, factor)
        val fs = sampleRate.toDouble() / factor
        val n = 8192
        val hop = 4096
        val nFrames = (x.size - n) / hop + 1
        if (nFrames < 3) return null
        val win = hann(n)
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        val binLo = ceil(80.0 * n / fs).toInt()
        val binHi = minOf(n / 2 - 1, (4000.0 * n / fs).toInt())
        val chroma = DoubleArray(12)
        val fc = DoubleArray(12)
        for (t in 0 until nFrames) {
            val off = t * hop
            for (i in 0 until n) {
                re[i] = x[off + i] * win[i]
                im[i] = 0.0
            }
            fft(re, im)
            fc.fill(0.0)
            var sum = 0.0
            for (k in binLo..binHi) {
                val w = sqrt(hypot(re[k], im[k]))
                val midi = 69.0 + 12.0 * log2(k * fs / n / 440.0)
                val pcf = ((midi % 12.0) + 12.0) % 12.0
                val lo = pcf.toInt()
                val frac = pcf - lo
                fc[lo % 12] += w * (1 - frac)
                fc[(lo + 1) % 12] += w * frac
                sum += w
            }
            if (sum < 1e-6) continue // stilles Fenster
            for (i in 0 until 12) chroma[i] += fc[i] / sum // jedes Fenster zaehlt gleich
        }
        return chroma
    }

    data class KeyResult(val pc: Int, val minor: Boolean, val name: String, val camelot: String, val r: Double, val confidence: Double)

    fun estimateKey(samples: FloatArray, sampleRate: Int): KeyResult? {
        val chroma = chromaFromSamples(samples, sampleRate) ?: return null
        // dur und moll je Grundton; die Konfidenz kommt aus dem Abstand zwischen den beiden Besten
        val results = ArrayList<Triple<Int, Boolean, Double>>(24)
        for (tonic in 0 until 12) {
            val rotated = DoubleArray(12) { i -> chroma[(tonic + i) % 12] }
            results.add(Triple(tonic, false, pearson(rotated, MAJOR_PROFILE)))
            results.add(Triple(tonic, true, pearson(rotated, MINOR_PROFILE)))
        }
        results.sortByDescending { it.third }
        val best = results[0]
        val second = results[1]
        val name = if (best.second) MINOR_NAMES[best.first] else MAJOR_NAMES[best.first]
        val confidence = maxOf(0.0, minOf(1.0, (best.third - second.third) / 0.1))
        return KeyResult(best.first, best.second, name, camelotCode(best.first, best.second), best.third, confidence)
    }

    // ---------- Formatierung ----------

    /** [format]: "both" -> "Am (8A)", "name" -> "Am", "camelot" -> "8A" */
    fun formatKey(key: KeyResult, format: String): String = when (format) {
        "name" -> key.name
        "camelot" -> key.camelot
        else -> key.name + " (" + key.camelot + ")"
    }

    fun formatBpm(bpm: Double): String {
        val r = round(bpm * 10) / 10.0
        return if (abs(r - round(r)) < 0.25) round(r).toInt().toString() else r.toString()
    }

    fun confidenceLabel(c: Double): String = if (c >= 0.6) "hoch" else if (c >= 0.3) "mittel" else "niedrig"

    class Analysis(val silent: Boolean, val level: Double, val bpm: BpmResult?, val key: KeyResult?)

    /** Komplettanalyse. [silent] = true, wenn praktisch kein Signal vorhanden war. */
    fun analyzeAudio(samples: FloatArray, sampleRate: Int, bpmCenter: Double = BPM_PRIOR_CENTER): Analysis {
        val level = rms(samples)
        if (level < 0.002) return Analysis(true, level, null, null)
        return Analysis(false, level, estimateBpm(samples, sampleRate, bpmCenter), estimateKey(samples, sampleRate))
    }
}

/** Mono-PCM aus dem laufenden Player, wie der Tab-Capture der Erweiterung */
class CapturedAudio(val samples: FloatArray, val sampleRate: Int)
