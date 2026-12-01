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
 * playlists are rewritten so every segment, key and sub-playlist also goes
 * through the proxy with the same headers.
 */
object CastProxy {
    private class Entry(
        val url: String,
        val headers: Map<String, String>,
        val hlsHint: Boolean,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val keyToId = ConcurrentHashMap<String, String>()
    private val counter = AtomicLong(0)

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
                while (true) {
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
        val key = link.url + "|" + headers.toString()
        val id = keyToId.getOrPut(key) {
            val newId = counter.incrementAndGet().toString(36)
            entries[newId] = Entry(link.url, headers, link.isM3u8)
            newId
        }
        val name = link.url.substringBefore('?').substringAfterLast('/')
            .takeIf { it.isNotBlank() && it.length < 80 } ?: "video"
        return "http://$ip:$port/p/$id/$name"
    }

    /** Maps a proxy URL back to the original source URL (other URLs pass through). */
    fun originalUrl(url: String?): String? {
        if (url == null) return null
        val id = Regex("^http://[^/]+/p/([0-9a-z]+)/").find(url)?.groupValues?.get(1)
            ?: return url
        return entries[id]?.url ?: url
    }

    private fun register(url: String, headers: Map<String, String>): String {
        val key = "$url|$headers"
        return keyToId.getOrPut(key) {
            val newId = counter.incrementAndGet().toString(36)
            entries[newId] = Entry(url, headers, false)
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
                val id = Regex("^/p/([0-9a-z]+)(/|$)").find(path)?.groupValues?.get(1)
                val entry = id?.let { entries[it] }
                if (entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val rb = Request.Builder().url(entry.url)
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
                    val reason = resp.message.ifBlank { "OK" }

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

    private fun localIpAddress(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it is Inet4Address && it.isSiteLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }
}
