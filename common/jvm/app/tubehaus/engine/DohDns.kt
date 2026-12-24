package app.tubehaus.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * DNS with a DNS-over-HTTPS fallback for filtered resolvers.
 *
 * Some routers answer video CDN names (googlevideo.com) with 0.0.0.0 / :: instead of a real
 * address, which made every playback fail ("Playback failed": the local proxy could not fetch
 * a single byte). The system resolver is always asked first and its answer is kept whenever it
 * is usable – LAN servers, custom TubeHaus servers and everything else resolve exactly as
 * before. Only when the answer is empty or contains the any-local address (the filter's sign)
 * do we resolve via DNS-over-HTTPS (Cloudflare, then Google) and cache the result for 10 min.
 * If DoH fails too, the system answer is returned, so behaviour never gets worse than before.
 */
object DohDns : Dns {
    private const val TTL_MS = 10 * 60 * 1000L
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    /** own client for the DoH queries: it uses the system DNS, so it cannot recurse into this resolver */
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val endpoints = listOf(
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/resolve"
    )

    private val json = Json { ignoreUnknownKeys = true }

    override fun lookup(hostname: String): List<InetAddress> {
        val system = try { Dns.SYSTEM.lookup(hostname) } catch (_: Exception) { emptyList() }
        // a usable system answer (no filter sign) always wins – this keeps LAN and custom servers intact
        if (system.isNotEmpty() && system.none { it.isAnyLocalAddress }) return system

        val now = System.currentTimeMillis()
        cache[hostname]?.let { (ts, addrs) ->
            if (now - ts < TTL_MS && addrs.isNotEmpty()) return addrs
        }
        val doh = endpoints.firstNotNullOfOrNull { query(it, hostname) }
        if (!doh.isNullOrEmpty()) {
            cache[hostname] = now to doh
            return doh
        }
        return system
    }

    /** one DoH JSON query (A records only – IPv6 is unusable on the affected networks anyway); null on any failure */
    private fun query(endpoint: String, hostname: String): List<InetAddress>? {
        return try {
            val req = Request.Builder()
                .url("$endpoint?name=$hostname&type=A")
                .header("accept", "application/dns-json")
                .build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                val root = json.parseToJsonElement(r.body?.string() ?: return null).jsonObject
                val answers = root["Answer"]?.jsonArray ?: return null
                answers.mapNotNull { a ->
                    val o = a.jsonObject
                    // type 1 = A (IPv4); CNAMEs (type 5) carry no address themselves
                    if (o["type"]?.jsonPrimitive?.intOrNull != 1) null
                    else o["data"]?.jsonPrimitive?.content
                }.mapNotNull { ip -> runCatching { InetAddress.getByName(ip) }.getOrNull() }
                    .filterNot { it.isAnyLocalAddress }
                    .ifEmpty { null }
            }
        } catch (_: Exception) {
            null
        }
    }
}
