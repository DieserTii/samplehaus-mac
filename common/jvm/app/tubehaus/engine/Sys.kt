package app.tubehaus.engine

import coil3.ComponentRegistry
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The few things the shared code needs from the system, Java's way (Android and the desktop).
 * iOS has its own Sys.kt with the same names (common/ios).
 */
object Sys {
    fun nowMs(): Long = System.currentTimeMillis()

    /** for blocking work: files, and the network on the desktop/Android */
    val IO: CoroutineDispatcher = Dispatchers.IO

    /** "2026-10-28T12:00:00+00:00" → epoch seconds */
    fun isoSeconds(s: String): Long? = runCatching { java.time.OffsetDateTime.parse(s).toEpochSecond() }.getOrNull()

    /** "2026-10-28", for file names */
    fun today(): String = java.time.LocalDate.now().toString()
    /** the hour of the day here, 0..23 */
    fun hour(): Int = java.time.LocalTime.now().hour

    /** "7.12.2026", wie toLocaleDateString("de-DE") der Sample-Notes-Erweiterung */
    fun deDate(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("d.M.yyyy").withLocale(Locale.GERMANY)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

    /** "07.12.26, 21:45", wie toLocaleString("de-DE", kurz/kurz) der Sample-Notes-Erweiterung */
    fun deDateTime(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("dd.MM.yy, HH:mm").withLocale(Locale.GERMANY)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

    /** "2026-12-08", für Backup-Dateinamen (wie backupFileName() in backup.js) */
    fun ymd(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd")
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

    /** "07.12.2026 21:45", die Kopfzeile eines Backups (wie der stamp in buildBackupMarkdown) */
    fun deStamp(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withLocale(Locale.GERMANY)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

    /** "2145", für die Snapshot-Backup-Dateinamen ("-HHMM-snapshot.md") */
    fun hmFile(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("HHmm")
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

    /** "2026-12-08T05:49:00.123Z", wie new Date().toISOString() (createdAt im Backup) */
    fun isoUtc(ms: Long): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(ms))

    /** "13:05" (or "1:05 PM"), the device's way */
    fun shortTime(ms: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(ms))

    /** "KR" → "South Korea" (or "대한민국" when [lang] is "ko") */
    fun countryName(code: String, lang: String): String = Locale.forLanguageTag("und-$code").getDisplayCountry(Locale.forLanguageTag(lang)).ifEmpty { code }

    /** "en-US" → "English (United States)" (or "영어(미국)" when [lang] is "ko") */
    fun languageName(code: String, lang: String): String =
        Locale.forLanguageTag(code).getDisplayName(Locale.forLanguageTag(lang)).ifEmpty { code }

    fun deviceLanguage(): String = Locale.getDefault().language
    fun deviceRegion(): String = Locale.getDefault().country

    fun <K : Any, V : Any> concurrentMap(): MutableMap<K, V> = ConcurrentHashMap()

    /** the operating system, for the update check: "Windows 11", "Mac OS X", "Linux" */
    fun osName(): String = System.getProperty("os.name") ?: ""
    fun osArch(): String = System.getProperty("os.arch") ?: ""

    /** images come through the app's one HTTP client */
    fun imageNetwork(b: ComponentRegistry.Builder) {
        b.add(OkHttpNetworkFetcherFactory(callFactory = { Net.client }))
    }
}

/** a lock for a few lines of blocking code (a file write) */
class SysLock {
    fun <T> run(block: () -> T): T = synchronized(this) { block() }
}
