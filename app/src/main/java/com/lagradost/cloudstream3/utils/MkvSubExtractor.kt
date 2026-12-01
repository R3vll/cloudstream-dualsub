package com.lagradost.cloudstream3.utils

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.DualSubtitleCue
import com.lagradost.cloudstream3.ui.player.SubtitleData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A text subtitle track pulled out of a Matroska file. */
class MkvSubtitleTrack(
    val number: Long,
    val codec: String,
    val language: String?,
    val name: String?,
    val cues: MutableList<DualSubtitleCue> = ArrayList(),
)

/**
 * Reads the text subtitle tracks (srt, ass/ssa) out of an mkv by streaming the
 * file once. The Chromecast cannot read tracks inside the video, so the phone
 * extracts them, converts them to WebVTT and serves them like any other
 * subtitle. Bitmap subtitles (PGS, VobSub) are not supported.
 */
object MkvSubExtractor {
    private const val ID_EBML = 0x1A45DFA3L
    private const val ID_SEGMENT = 0x18538067L
    private const val ID_INFO = 0x1549A966L
    private const val ID_TRACKS = 0x1654AE6BL
    private const val ID_CLUSTER = 0x1F43B675L
    private const val ID_TIMECODE = 0xE7L
    private const val ID_SIMPLEBLOCK = 0xA3L
    private const val ID_BLOCKGROUP = 0xA0L
    private const val ID_BLOCK = 0xA1L
    private const val ID_BLOCKDURATION = 0x9BL
    private const val ID_TIMECODESCALE = 0x2AD7B1L
    private const val ID_TRACKENTRY = 0xAEL
    private const val ID_TRACKNUMBER = 0xD7L
    private const val ID_TRACKTYPE = 0x83L
    private const val ID_CODECID = 0x86L
    private const val ID_LANGUAGE = 0x22B59CL
    private const val ID_NAME = 0x536EL

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = ConcurrentHashMap<String, Deferred<List<MkvSubtitleTrack>>>()

    /** Extracted tracks for this link; the first call downloads the file, later calls reuse it. */
    suspend fun tracksFor(link: ExtractorLink): List<MkvSubtitleTrack> {
        if (link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH) {
            return emptyList()
        }
        val key = link.url
        val fresh = CompletableDeferred<List<MkvSubtitleTrack>>()
        val existing = cache.putIfAbsent(key, fresh)
        if (existing != null) return existing.await()
        scope.launch {
            try {
                fresh.complete(extract(link))
            } catch (t: Throwable) {
                logError(t)
                fresh.complete(emptyList())
            }
        }
        val result = fresh.await()
        if (result.isEmpty()) cache.remove(key)
        return result
    }

    /** Finds the extracted track matching an embedded SubtitleData from the phone player. */
    fun match(tracks: List<MkvSubtitleTrack>, sub: SubtitleData): MkvSubtitleTrack? {
        if (tracks.isEmpty()) return null
        val lang = normLang(sub.languageCode)
        val sameLang = tracks.filter { lang != null && normLang(it.language) == lang }
        val pool = sameLang.ifEmpty { tracks }
        val label = sub.nameSuffix.trim()
        if (label.isNotEmpty()) {
            pool.firstOrNull { it.name?.trim().equals(label, true) }?.let { return it }
        }
        return pool.first()
    }

    private fun normLang(code: String?): String? {
        val c = code?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "und" } ?: return null
        val base = c.substringBefore('-').substringBefore('_')
        return try {
            Locale(base).isO3Language
        } catch (_: Exception) {
            base
        }
    }

    private class Reader(val ins: InputStream) {
        var pos = 0L
        var lastLen = 0

        fun read(): Int {
            val b = ins.read()
            if (b >= 0) pos++
            return b
        }

        fun readByte(): Int {
            val b = read()
            if (b < 0) throw EOFException()
            return b
        }

        fun readBytes(n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = ins.read(buf, off, n - off)
                if (r < 0) throw EOFException()
                off += r
                pos += r
            }
            return buf
        }

        fun skip(n: Long) {
            var left = n
            while (left > 0) {
                val s = ins.skip(left)
                if (s <= 0) {
                    readByte()
                    left--
                } else {
                    pos += s
                    left -= s
                }
            }
        }

        fun readId(): Long {
            val first = readByte()
            var len = 1
            var mask = 0x80
            while (first and mask == 0 && len <= 4) {
                mask = mask shr 1
                len++
            }
            var id = first.toLong()
            for (i in 1 until len) id = (id shl 8) or readByte().toLong()
            return id
        }

        /** Returns the value, or -1 for an unknown size. Sets lastLen. */
        fun readVint(): Long {
            val first = readByte()
            var len = 1
            var mask = 0x80
            while (first and mask == 0 && len <= 8) {
                mask = mask shr 1
                len++
            }
            var value = (first and (mask - 1)).toLong()
            var allOnes = value == (mask - 1).toLong()
            for (i in 1 until len) {
                val b = readByte()
                if (b != 0xFF) allOnes = false
                value = (value shl 8) or b.toLong()
            }
            lastLen = len
            return if (allOnes) -1 else value
        }

        fun readUInt(size: Int): Long {
            var v = 0L
            for (b in readBytes(size)) v = (v shl 8) or (b.toLong() and 0xFF)
            return v
        }
    }

    private fun parseTracks(bytes: ByteArray): List<MkvSubtitleTrack> {
        val out = ArrayList<MkvSubtitleTrack>()
        val r = Reader(ByteArrayInputStream(bytes))
        try {
            while (r.pos < bytes.size) {
                val id = r.readId()
                val size = r.readVint()
                if (size < 0) break
                if (id != ID_TRACKENTRY) {
                    r.skip(size)
                    continue
                }
                val entry = r.readBytes(size.toInt())
                val er = Reader(ByteArrayInputStream(entry))
                var number = -1L
                var type = -1L
                var codec = ""
                var lang: String? = null
                var name: String? = null
                while (er.pos < entry.size) {
                    val eid = er.readId()
                    val esize = er.readVint()
                    if (esize < 0) break
                    when (eid) {
                        ID_TRACKNUMBER -> number = er.readUInt(esize.toInt())
                        ID_TRACKTYPE -> type = er.readUInt(esize.toInt())
                        ID_CODECID -> codec = String(er.readBytes(esize.toInt()), Charsets.UTF_8).trim('\u0000')
                        ID_LANGUAGE -> lang = String(er.readBytes(esize.toInt()), Charsets.UTF_8).trim('\u0000')
                        ID_NAME -> name = String(er.readBytes(esize.toInt()), Charsets.UTF_8).trim('\u0000')
                        else -> er.skip(esize)
                    }
                }
                val textCodec = codec.startsWith("S_TEXT/UTF8") ||
                        codec.startsWith("S_TEXT/ASS") || codec.startsWith("S_TEXT/SSA")
                if (type == 17L && number >= 0 && textCodec) {
                    out += MkvSubtitleTrack(number, codec, lang, name)
                }
            }
        } catch (_: EOFException) {
        }
        return out
    }

    private fun cueText(track: MkvSubtitleTrack, payload: ByteArray): String? {
        val raw = String(payload, Charsets.UTF_8)
        val text = if (track.codec.startsWith("S_TEXT/UTF8")) {
            raw
        } else {
            // ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            raw.split(",", limit = 9).getOrNull(8) ?: return null
        }
        return text
            .replace(Regex("\\{[^}]*\\}"), "")
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", " ")
            .replace("\r\n", "\n")
            .trim()
            .takeIf { it.isNotEmpty() }
    }

    private fun extract(link: ExtractorLink): List<MkvSubtitleTrack> {
        val rb = Request.Builder().url(link.url)
        link.headers.forEach { (k, v) -> rb.header(k, v) }
        if (link.referer.isNotBlank() && link.headers.keys.none { it.equals("referer", true) }) {
            rb.header("Referer", link.referer)
        }
        val client = app.baseClient.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        client.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val r = Reader(java.io.BufferedInputStream(resp.body.byteStream(), 256 * 1024))
            var scaleNs = 1_000_000L
            var tracks: List<MkvSubtitleTrack> = emptyList()
            var clusterMs = 0L
            var pending: Triple<MkvSubtitleTrack, Long, ByteArray>? = null

            fun flush(durationMs: Long?) {
                val p = pending ?: return
                pending = null
                val text = cueText(p.first, p.third) ?: return
                p.first.cues += DualSubtitleCue(p.second, p.second + (durationMs ?: 4000L), text)
            }

            fun readBlock(size: Long) {
                val end = r.pos + size
                val track = r.readVint()
                val trackLen = r.lastLen
                val rel = (r.readByte() shl 8) or r.readByte()
                val relSigned = rel.toShort().toInt()
                val flags = r.readByte()
                val headerLen = trackLen + 3
                val sub = tracks.firstOrNull { it.number == track }
                if (sub == null || (flags and 0x06) != 0) {
                    r.skip(end - r.pos)
                    return
                }
                val payload = r.readBytes((size - headerLen).toInt())
                val startMs = (clusterMs + relSigned) * scaleNs / 1_000_000L
                pending = Triple(sub, startMs, payload)
            }

            try {
                var first = true
                while (true) {
                    val id = r.readId()
                    if (first) {
                        first = false
                        if (id != ID_EBML) return emptyList() // not a Matroska file
                    }
                    val size = r.readVint()
                    if (id != ID_BLOCKDURATION) flush(null)
                    when (id) {
                        ID_SEGMENT, ID_CLUSTER, ID_BLOCKGROUP -> Unit // descend
                        ID_INFO -> {
                            val bytes = r.readBytes(size.toInt())
                            val ir = Reader(ByteArrayInputStream(bytes))
                            while (ir.pos < bytes.size) {
                                val iid = ir.readId()
                                val isize = ir.readVint()
                                if (isize < 0) break
                                if (iid == ID_TIMECODESCALE) scaleNs = ir.readUInt(isize.toInt())
                                else ir.skip(isize)
                            }
                        }

                        ID_TRACKS -> {
                            tracks = parseTracks(r.readBytes(size.toInt()))
                            if (tracks.isEmpty()) return emptyList()
                        }

                        ID_TIMECODE -> clusterMs = r.readUInt(size.toInt())
                        ID_SIMPLEBLOCK, ID_BLOCK -> readBlock(size)
                        ID_BLOCKDURATION -> {
                            val d = r.readUInt(size.toInt())
                            flush(d * scaleNs / 1_000_000L)
                        }

                        else -> if (size >= 0) r.skip(size) else return@use tracks
                    }
                }
            } catch (_: EOFException) {
            }
            flush(null)
            return tracks.onEach { t -> t.cues.sortBy { it.startMs } }
        }
        return emptyList()
    }
}
