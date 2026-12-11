package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * On-phone proxy for casting sources that need a Referer or custom headers.
 *
 * The Chromecast fetches the video URL itself and cannot send those headers.
 * The phone registers the source here, the TV is given a plain
 * http://phone-ip:port/... URL, and every request from the TV is forwarded to
 * the real server with the right headers (Range requests included). HLS
 * playlists and DASH manifests are rewritten so every segment, key and
 * sub-playlist also goes through the proxy with the same headers.
 */
object CastProxy {
    /** How long a registered proxy entry stays usable before it expires. */
    private const val ENTRY_TTL_MS = 2 * 60 * 60 * 1000L // 2 hours

    private class Entry(
        val url: String,
        val headers: Map<String, String>,
        val hlsHint: Boolean,
        /** True when the link is DASH: its manifest needs MPD rewriting. */
        val dashHint: Boolean = false,
        /**
         * True for manifest/base entries: the TV resolves relative segment
         * paths against this entry's URL, so the request path suffix is
         * resolved against [url] instead of being ignored.
         */
        val isBase: Boolean = false,
        val createdAtMs: Long = System.currentTimeMillis(),
    ) {
        fun isExpired(): Boolean =
            System.currentTimeMillis() - createdAtMs > ENTRY_TTL_MS
    }

    private val entries = ConcurrentHashMap<String, Entry>()
    private val keyToId = ConcurrentHashMap<String, String>()
    private val counter = AtomicLong(0)

    /** Drops entries older than [ENTRY_TTL_MS] so they do not live forever. */
    private fun pruneExpired() {
        val expiredIds = entries.entries
            .filter { it.value.isExpired() }
            .map { it.key }
        if (expiredIds.isEmpty()) return
        expiredIds.forEach { entries.remove(it) }
        keyToId.entries.removeIf { it.value in expiredIds }
    }

    @Volatile
    private var socket: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"

    private val client: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    @Synchronized
    fun ensureStarted(): Boolean {
        if (socket != null) return true
        return try {
            val server = ServerSocket(0)
            socket = server
            port = server.localPort
            thread(isDaemon = true, name = "CastProxy") {
                // Ends when stop() closes the socket and clears it.
                while (socket != null) {
                    try {
                        val c = server.accept()
                        thread(isDaemon = true, name = "CastProxyConn") { serve(c) }
                    } catch (_: Exception) {
                    }
                }
            }
            true
        } catch (t: Throwable) {
            logError(t)
            false
        }
    }

    /**
     * Stops the proxy and forgets every registered entry. Call when a cast
     * session ends so proxied source URLs do not stay reachable on the LAN
     * after the TV has disconnected. A later cast restarts it on demand.
     */
    @Synchronized
    fun stop() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        port = 0
        entries.clear()
        keyToId.clear()
    }

    /** True when the link cannot be fetched by the TV without help. */
    fun needsProxy(link: ExtractorLink): Boolean =
        link.headers.isNotEmpty() || link.referer.isNotBlank()

    /** Whether the proxy can run here (needs a LAN address for the TV to reach). */
    fun available(): Boolean = ensureStarted() && localIpAddress() != null

    private fun buildHeaders(link: ExtractorLink): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out.putAll(link.headers)
        if (link.referer.isNotBlank() && out.keys.none { it.equals("referer", true) }) {
            out["Referer"] = link.referer
        }
        if (out.keys.none { it.equals("user-agent", true) }) out["User-Agent"] = DEFAULT_UA
        return out
    }

    /**
     * URL the TV should load for this link: the proxy URL for sources that
     * need headers, the original URL otherwise or when the proxy is unavailable.
     */
    fun castUrl(link: ExtractorLink): String {
        if (!needsProxy(link)) return link.url
        if (!available()) return link.url
        val ip = localIpAddress() ?: return link.url
        val headers = buildHeaders(link)
        pruneExpired()
        val key = link.url + "|" + headers.toString()
        val id = keyToId.getOrPut(key) {
            val newId = counter.incrementAndGet().toString(36)
            entries[newId] = Entry(link.url, headers, link.isM3u8, link.type == ExtractorLinkType.DASH)
            newId
        }
        val name = link.url.substringBefore('?').substringAfterLast('/')
            .takeIf { it.isNotBlank() && it.length < 80 } ?: "video"
        val proxyUrl = "http://$ip:$port/p/$id/$name"
        println("CAST PROXY: TV will load $proxyUrl for ${link.url}")
        return proxyUrl
    }

    /** Maps a proxy URL back to the original source URL (other URLs pass through). */
    fun originalUrl(url: String?): String? {
        if (url == null) return null
        val id = Regex("^http://[^/]+/p/([0-9a-z]+)/").find(url)?.groupValues?.get(1)
            ?: return url
        val entry = entries[id]?.takeIf { !it.isExpired() } ?: return url
        return entry.url
    }

    private fun register(url: String, headers: Map<String, String>): String {
        pruneExpired()
        val key = "$url|$headers"
        return keyToId.getOrPut(key) {
            val newId = counter.incrementAndGet().toString(36)
            entries[newId] = Entry(url, headers, false)
            newId
        }
    }

    /**
     * Registers a manifest/base URL the TV resolves relative segment paths
     * against (DASH `<BaseURL>`). Unlike [register], requests to this entry
     * resolve their path suffix against the entry URL, so segment templates
     * such as `seg-$Number$.m4s` keep working.
     */
    private fun registerBase(url: String, headers: Map<String, String>): String {
        pruneExpired()
        val key = "$url|$headers|base"
        return keyToId.getOrPut(key) {
            val newId = counter.incrementAndGet().toString(36)
            entries[newId] = Entry(url, headers, false, isBase = true)
            newId
        }
    }

    private fun proxyRef(ip: String, id: String, url: String): String {
        val name = url.substringBefore('?').substringAfterLast('/').take(60)
        return "http://$ip:$port/p/$id/$name"
    }

    private val cors = "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Access-Control-Expose-Headers: *\r\n"

    private fun serve(sock: Socket) {
        try {
            sock.soTimeout = 60_000
            sock.use { s ->
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                val reqHeaders = HashMap<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) reqHeaders[line.substring(0, i).trim().lowercase()] =
                        line.substring(i + 1).trim()
                }
                val parts = requestLine.split(' ')
                val method = parts.getOrNull(0)?.uppercase() ?: return
                val path = parts.getOrNull(1) ?: return
                val out = s.getOutputStream()

                if (method == "OPTIONS") {
                    out.write("HTTP/1.1 204 No Content\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val pathMatch = Regex("^/p/([0-9a-z]+)(?:/(.*))?$").find(path)
                val id = pathMatch?.groupValues?.get(1)
                // Path after the entry id, e.g. a DASH segment the receiver
                // resolved against a proxied BaseURL.
                val suffix = pathMatch?.groupValues?.getOrNull(2).orEmpty()
                val entry = id?.let { entries[it] }?.takeIf { !it.isExpired() }
                    ?: run {
                        // Expired entries are gone for good, not just stale.
                        if (id != null) {
                            entries.remove(id)
                            keyToId.entries.removeIf { it.value == id }
                        }
                        null
                    }
                if (entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                // Base entries (DASH manifests) serve the path the receiver
                // resolved against them; plain entries serve their fixed URL
                // and ignore the trailing file name, as before.
                val upstreamUrl = if (entry.isBase && suffix.isNotEmpty()) {
                    resolve(entry.url, suffix) ?: entry.url
                } else {
                    entry.url
                }
                val rb = Request.Builder().url(upstreamUrl)
                entry.headers.forEach { (k, v) -> rb.header(k, v) }
                reqHeaders["range"]?.let { rb.header("Range", it) }
                if (method == "HEAD") rb.head()

                client.newCall(rb.build()).execute().use { resp ->
                    val body = resp.body
                    val upstreamType = resp.header("Content-Type") ?: ""
                    val finalUrl = resp.request.url.toString()
                    val isPlaylist = method == "GET" && resp.code == 200 && (
                            entry.hlsHint ||
                                    upstreamType.contains("mpegurl", true) ||
                                    finalUrl.substringBefore('?').lowercase().endsWith(".m3u8")
                            )
                    val isManifest = method == "GET" && resp.code == 200 && (
                            entry.dashHint ||
                                    upstreamType.contains("dash+xml", true) ||
                                    finalUrl.substringBefore('?').lowercase().endsWith(".mpd")
                            )
                    val reason = resp.message.ifBlank { "OK" }

                    if (isManifest) {
                        val text = body.string()
                        val rewritten = rewriteManifest(text, finalUrl, entry.headers)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        out.write(
                            ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/dash+xml\r\n" +
                                    cors +
                                    "Cache-Control: no-cache\r\n" +
                                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        out.write(bytes)
                        out.flush()
                        return@use
                    }

                    if (isPlaylist) {
                        val text = body.string()
                        val rewritten = rewritePlaylist(text, finalUrl, entry.headers)
                        val bytes = rewritten.toByteArray(Charsets.UTF_8)
                        out.write(
                            ("HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/vnd.apple.mpegurl\r\n" +
                                    cors +
                                    "Cache-Control: no-cache\r\n" +
                                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        out.write(bytes)
                        out.flush()
                        return@use
                    }

                    val sb = StringBuilder("HTTP/1.1 ${resp.code} $reason\r\n")
                    if (upstreamType.isNotBlank()) sb.append("Content-Type: $upstreamType\r\n")
                    resp.header("Content-Length")?.let { sb.append("Content-Length: $it\r\n") }
                    resp.header("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
                    sb.append("Accept-Ranges: ").append(resp.header("Accept-Ranges") ?: "bytes").append("\r\n")
                    sb.append(cors).append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                    if (method != "HEAD") {
                        body.byteStream().copyTo(out, 64 * 1024)
                    }
                    out.flush()
                }
            }
        } catch (_: Exception) {
            // The TV closes connections on seek; nothing to report.
        }
    }

    private fun resolve(base: String, ref: String): String? {
        return try {
            URI(base).resolve(ref.trim()).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun rewritePlaylist(text: String, baseUrl: String, headers: Map<String, String>): String {
        val ip = localIpAddress() ?: return text
        val uriAttr = Regex("URI=\"([^\"]*)\"")
        fun proxied(ref: String): String {
            val abs = resolve(baseUrl, ref) ?: return ref
            return proxyRef(ip, register(abs, headers), abs)
        }
        val sb = StringBuilder()
        for (line in text.lines()) {
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> sb.append(line)
                trimmed.startsWith("#") ->
                    sb.append(uriAttr.replace(line) { m -> "URI=\"" + proxied(m.groupValues[1]) + "\"" })

                else -> sb.append(proxied(trimmed))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /**
     * Rewrites a DASH manifest (MPD) so the receiver fetches everything
     * through the proxy with the source's headers, mirroring [rewritePlaylist]:
     *
     * - `<BaseURL>` values become proxied base entries, so relative segment
     *   paths the receiver resolves against them reach the proxy.
     * - Concrete `media` / `initialization` URLs (SegmentTemplate without
     *   template variables, SegmentURL) are registered individually.
     * - Template variables (`$Number$`, `$Time$`, …) are left untouched:
     *   the receiver substitutes them first and the result resolves against
     *   the proxied BaseURL, which the proxy serves as a base entry.
     */
    private fun rewriteManifest(text: String, baseUrl: String, headers: Map<String, String>): String {
        val ip = localIpAddress() ?: return text
        fun proxied(ref: String): String {
            val abs = resolve(baseUrl, ref.trim()) ?: return ref
            return proxyRef(ip, register(abs, headers), abs)
        }
        fun proxiedBase(ref: String): String {
            val abs = resolve(baseUrl, ref.trim()) ?: return ref
            return proxyRef(ip, registerBase(abs, headers), abs)
        }
        var out = Regex("<BaseURL>([^<]+)</BaseURL>").replace(text) { m ->
            "<BaseURL>" + proxiedBase(m.groupValues[1]) + "</BaseURL>"
        }
        val mediaAttr = Regex("(media|initialization)=\"([^\"]*)\"")
        out = mediaAttr.replace(out) { m ->
            val value = m.groupValues[2]
            // Template variables are substituted by the receiver; proxying
            // the literal template would register a bogus upstream URL.
            if ('$' in value) m.value
            else "${m.groupValues[1]}=\"" + proxied(value) + "\""
        }
        return out
    }

    private fun localIpAddress(): String? {
        return try {
            // The first site-local address in interface order is not
            // necessarily the Wi-Fi one the TV can reach: a VPN (tun),
            // mobile (rmnet) or tethering interface can come first, and
            // the TV then gets a proxy URL it can never connect to, so
            // the stream plays on the phone and never starts on the TV.
            // Prefer Wi-Fi / ethernet, skip VPN and mobile interfaces,
            // and prefer the usual home-LAN ranges.
            val candidates = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { iface -> iface.inetAddresses.toList().map { iface to it } }
                .filter { (_, addr) ->
                    !addr.isLoopbackAddress && addr is Inet4Address && addr.isSiteLocalAddress
                }
            fun score(iface: NetworkInterface, addr: Inet4Address): Int {
                val name = iface.name.lowercase()
                var score = 0
                when {
                    name.startsWith("wlan") || name.startsWith("eth") -> score += 10
                    name.startsWith("tun") || name.startsWith("ppp") ||
                        name.startsWith("rmnet") || name.startsWith("ccmni") -> score -= 10
                }
                val ip = addr.hostAddress ?: ""
                when {
                    ip.startsWith("192.168.") -> score += 3
                    ip.startsWith("10.") -> score += 2
                    ip.startsWith("172.") -> score += 1
                }
                return score
            }
            candidates.maxByOrNull { (iface, addr) -> score(iface, addr as Inet4Address) }
                ?.second?.hostAddress
        } catch (_: Exception) {
            null
        }
    }
}
