package vn.chimto.tv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Bộ nhớ đệm RAM ngắn hạn (60 giây) cho danh sách phát HLS (.m3u8 chính + bản phát đã bỏ quảng cáo):
 * PlayPrefetch nạp trước ngay ở màn chi tiết phim để ExoPlayer phát tập đầu tiên với 0 lượt chờ mạng cho playlist.
 */
object FilmHlsCache {
    internal const val TTL_MS = 60_000L
    private const val MAX_ENTRIES = 24
    private val RES_RE = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE)
    private val BW_RE = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)

    private data class Entry(val bytes: ByteArray, val at: Long)

    private val entries = ConcurrentHashMap<String, Entry>()

    fun get(url: String): ByteArray? {
        if (url.isBlank()) return null
        val now = System.currentTimeMillis()
        val e = entries[url] ?: return null
        if (now - e.at > TTL_MS) {
            entries.remove(url, e)
            return null
        }
        return e.bytes
    }

    fun put(url: String, bytes: ByteArray) {
        if (url.isBlank() || bytes.isEmpty()) return
        val now = System.currentTimeMillis()
        entries.entries.removeIf { now - it.value.at > TTL_MS }
        if (entries.size >= MAX_ENTRIES && !entries.containsKey(url)) {
            entries.entries.sortedBy { it.value.at }
                .take((entries.size - MAX_ENTRIES + 1).coerceAtLeast(1))
                .forEach { entries.remove(it.key) }
        }
        entries[url] = Entry(bytes, now)
    }

    fun clear() {
        entries.clear()
    }

    fun prefetchMasterAndVariant(url: String, referer: String?, wantHeight: Int = Prefs.videoQuality) {
        if (url.isBlank()) return
        runCatching {
            val headers = if (!referer.isNullOrBlank()) mapOf("Referer" to referer) else emptyMap()
            val r = Http.get(url, headers)
            val stripped = FilmHlsFilter.stripAds(r.body)
            val bytes = stripped.toByteArray(Charsets.UTF_8)
            put(url, bytes)
            if (r.url.isNotBlank() && r.url != url) put(r.url, bytes)
            val base = r.url.ifBlank { url }
            val variantUrl = pickVariantUrl(stripped, base, wantHeight) ?: return
            if (get(variantUrl) != null) return
            val vr = Http.get(variantUrl, headers)
            val vBytes = FilmHlsFilter.stripAds(vr.body).toByteArray(Charsets.UTF_8)
            put(variantUrl, vBytes)
            if (vr.url.isNotBlank() && vr.url != variantUrl) put(vr.url, vBytes)
        }
    }

    internal fun pickVariantUrl(masterText: String, baseUrl: String, wantHeight: Int): String? {
        if ("#EXT-X-STREAM-INF" !in masterText) return null
        data class Variant(val uri: String, val height: Int, val bandwidth: Long, val order: Int)
        val variants = ArrayList<Variant>()
        val lines = masterText.lines()
        var pendingInf: String? = null
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                pendingInf = line
                continue
            }
            if (line.startsWith("#")) continue
            val inf = pendingInf ?: continue
            pendingInf = null
            val res = RES_RE.find(inf)
            val w = res?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val h = res?.groupValues?.get(2)?.toIntOrNull() ?: 0
            val effH = if (w >= 3200) 2160 else h
            val bw = BW_RE.find(inf)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            variants += Variant(line, effH, bw, variants.size)
        }
        if (variants.isEmpty()) return null
        val chosen = when {
            variants.size == 1 -> variants.first()
            wantHeight >= 2160 -> variants.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })!!
            else -> {
                val cap = if (wantHeight > 0) wantHeight else 1080
                val fitting = variants.filter { it.height in 1..cap }
                if (fitting.isNotEmpty()) {
                    fitting.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })!!
                } else {
                    variants.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth }) ?: variants.first()
                }
            }
        }
        return runCatching { URL(URL(baseUrl), chosen.uri).toString() }.getOrNull()
    }
}

@OptIn(UnstableApi::class)
class FilmDataSource(private val headers: Map<String, String>) : BaseDataSource(true), HttpDataSource {
    class Factory(private val headers: Map<String, String>) : DataSource.Factory {
        override fun createDataSource(): DataSource = FilmDataSource(headers)
    }

    private val extra = HashMap<String, String>()
    private var conn: HttpURLConnection? = null
    private var input: InputStream? = null
    private var uri: Uri? = null
    private var spec: DataSpec? = null
    private var left = C.LENGTH_UNSET.toLong()
    private var code = -1
    private var opened = false
    private var responseHeaders = emptyMap<String, List<String>>()
    private var prefix: ByteArray? = null
    private var prefixPos = 0
    private var prefixEnd = 0

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        var current = dataSpec.uri.toString()
        val fullRead = dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()
        if (fullRead && FilmHlsFilter.isPlaylist(dataSpec.uri.path, null)) {
            FilmHlsCache.get(current)?.let { cached ->
                code = 200
                responseHeaders = emptyMap()
                input = ByteArrayInputStream(cached)
                left = cached.size.toLong()
                opened = true
                transferStarted(dataSpec)
                return left
            }
        }
        var c: HttpURLConnection? = null
        for (hop in 0..9) {
            val reqPath = runCatching { URL(current).path }.getOrNull() ?: dataSpec.uri.path
            val allowGzip = fullRead && FilmHlsFilter.isPlaylist(reqPath, null)
            val proxy = AppProxy.javaProxy()
            val x = (if (proxy != null) URL(current).openConnection(proxy) else URL(current).openConnection()) as HttpURLConnection
            x.instanceFollowRedirects = false
            x.connectTimeout = 15_000
            x.readTimeout = 20_000
            x.setRequestProperty("User-Agent", Http.UA)
            if (!allowGzip) x.setRequestProperty("Accept-Encoding", "identity")
            for ((k, v) in headers) x.setRequestProperty(k, v)
            for ((k, v) in extra) x.setRequestProperty(k, v)
            for ((k, v) in dataSpec.httpRequestHeaders) x.setRequestProperty(k, v)
            if (dataSpec.position != 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) {
                val end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) (dataSpec.position + dataSpec.length - 1).toString() else ""
                x.setRequestProperty("Range", "bytes=${dataSpec.position}-$end")
            }
            val rc = try {
                x.responseCode
            } catch (e: IOException) {
                x.disconnect()
                throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
            }
            if (rc in 300..399 && rc != 304) {
                val loc = x.getHeaderField("Location")
                if (!Http.drainQuietly(x)) x.disconnect()
                if (loc.isNullOrBlank()) break
                current = URL(URL(current), loc).toString()
                if (fullRead && FilmHlsFilter.isPlaylist(runCatching { URL(current).path }.getOrNull(), null)) {
                    FilmHlsCache.get(current)?.let { cached ->
                        uri = Uri.parse(current)
                        code = 200
                        responseHeaders = emptyMap()
                        input = ByteArrayInputStream(cached)
                        left = cached.size.toLong()
                        opened = true
                        transferStarted(dataSpec)
                        return left
                    }
                }
                continue
            }
            c = x
            break
        }
        val cc = c ?: throw HttpDataSource.HttpDataSourceException(
            "Chuyển hướng quá nhiều lần", dataSpec, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            HttpDataSource.HttpDataSourceException.TYPE_OPEN,
        )
        conn = cc
        uri = Uri.parse(current)
        code = cc.responseCode
        @Suppress("SENSELESS_COMPARISON")
        val nonNullHeaders = cc.headerFields.filterKeys { it != null }
        responseHeaders = nonNullHeaders
        if (code !in 200..299) {
            val body = ByteArray(0)
            if (!Http.drainQuietly(cc)) cc.disconnect()
            conn = null
            if (code == 416 && dataSpec.position > 0) {
                // Đã tới cuối tệp
                opened = true
                transferStarted(dataSpec)
                left = 0
                return 0
            }
            throw HttpDataSource.InvalidResponseCodeException(code, cc.responseMessage, null, nonNullHeaders, dataSpec, body)
        }
        // Máy chủ bỏ qua Range (trả 200 cả tệp): tự bỏ phần đầu
        var skip = if (code == 200 && dataSpec.position > 0) dataSpec.position else 0L
        val len = cc.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        left = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            len >= 0 -> len - skip
            else -> C.LENGTH_UNSET.toLong()
        }
        val s = try {
            cc.inputStream
        } catch (e: IOException) {
            cc.disconnect()
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        input = s
        while (skip > 0) {
            val n = s.skip(skip)
            if (n <= 0) {
                if (s.read() < 0) break
                skip--
            } else skip -= n
        }
        try {
            val ct = cc.contentType
            if (dataSpec.position == 0L && FilmHlsFilter.isPlaylist(uri?.path, ct)) {
                val stripped = s.readBounded(4 * 1024 * 1024).let {
                    FilmHlsFilter.stripAds(it.toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
                }
                if (fullRead) {
                    FilmHlsCache.put(current, stripped)
                    val orig = dataSpec.uri.toString()
                    if (orig != current) FilmHlsCache.put(orig, stripped)
                }
                replaceInput(stripped)
            } else if (fullRead &&
                !uri?.path.orEmpty().endsWith(".mp4", true) && !ct.orEmpty().startsWith("video/mp4", true)) {
                val head = ByteArray(4)
                var got = 0
                while (got < head.size) {
                    val n = s.read(head, got, head.size - got)
                    if (n < 0) break
                    got += n
                }
                if (FilmHlsFilter.isPngHeader(head, got)) {
                    // Incremental probe: read 4KB first (catches <3.5KB PNG headers immediately without blocking for 66KB),
                    // expanding to 66KB only if TS sync is not yet found.
                    val probed = FilmHlsFilter.probePngTs(s, head, got)
                    val off = probed.offset
                    if (off > 0 && left != C.LENGTH_UNSET.toLong()) {
                        left = (left - off).coerceAtLeast(0L)
                    }
                    if (off < probed.length) {
                        prefix = probed.buffer
                        prefixPos = off
                        prefixEnd = probed.length
                    }
                } else if (got > 0) {
                    prefix = head
                    prefixPos = 0
                    prefixEnd = got
                }
            }
        } catch (e: IOException) {
            close()
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
        opened = true
        transferStarted(dataSpec)
        return left
    }

    private fun replaceInput(data: ByteArray) {
        val closedOk = runCatching { input?.close() }.isSuccess
        if (!closedOk) runCatching { conn?.disconnect() }
        conn = null
        input = ByteArrayInputStream(data)
        left = data.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val want = if (left == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), left).toInt()
        val n = try {
            val head = prefix
            if (head != null) {
                val count = minOf(want, prefixEnd - prefixPos)
                head.copyInto(buffer, offset, prefixPos, prefixPos + count)
                prefixPos += count
                if (prefixPos >= prefixEnd) {
                    prefix = null
                    prefixPos = 0
                    prefixEnd = 0
                }
                count
            } else input?.read(buffer, offset, want) ?: return C.RESULT_END_OF_INPUT
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, spec!!, HttpDataSource.HttpDataSourceException.TYPE_READ)
        }
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (left != C.LENGTH_UNSET.toLong()) left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun getResponseCode(): Int = code

    override fun close() {
        val curInput = input
        val curConn = conn
        var mustDisconnect = curInput == null || left > 8192L || left == C.LENGTH_UNSET.toLong()
        if (curInput != null) {
            try {
                if (left in 1L..8192L) {
                    val scratch = ByteArray(1024)
                    var rem = left
                    while (rem > 0L) {
                        val n = curInput.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                        if (n < 0) break
                        rem -= n
                    }
                }
                curInput.close()
            } catch (_: IOException) {
                mustDisconnect = true
            }
        }
        if (mustDisconnect) {
            runCatching { curConn?.disconnect() }
        }
        input = null
        conn = null
        prefix = null
        prefixPos = 0
        prefixEnd = 0
        responseHeaders = emptyMap()
        uri = null
        code = -1
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    override fun setRequestProperty(name: String, value: String) {
        extra[name] = value
    }

    override fun clearRequestProperty(name: String) {
        extra.remove(name)
    }

    override fun clearAllRequestProperties() = extra.clear()
}


private fun InputStream.readBounded(max: Int, prefix: ByteArray = ByteArray(0)): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(prefix)
    val buf = ByteArray(8192)
    while (true) {
        val n = read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) throw IOException("Dữ liệu luồng quá lớn")
        out.write(buf, 0, n)
    }
}

object FilmHlsFilter {
    private val ad = Regex("""/v\d+/[0-9a-f]{32}/segment_\d+\.ts""")
    private fun isUri(line: String) = line.isNotBlank() && !line.startsWith('#')

    fun stripAds(text: String): String {
        if ("#EXT-X-DISCONTINUITY" !in text) return text
        val out = mutableListOf<String>()
        val blocks = mutableListOf<MutableList<String>>()
        var cur: MutableList<String>? = null
        for (line in text.split('\n')) {
            if (line.startsWith("#EXT-X-DISCONTINUITY") && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE")) {
                cur = mutableListOf(line).also { blocks.add(it) }
            } else if (cur != null || line.startsWith("#EXTINF") || isUri(line)) {
                if (cur == null) cur = mutableListOf<String>().also { blocks.add(it) }
                cur.add(line)
            } else out.add(line)
        }
        for (block in blocks) {
            val uris = block.filter(::isUri)
            out.addAll(if (uris.isNotEmpty() && uris.all(ad::containsMatchIn)) {
                block.filter { it.startsWith("#EXT-X-ENDLIST") }
            } else block)
        }
        return out.joinToString("\n")
    }

    const val PNG_TS_SCAN_LIMIT = 65_536
    const val PNG_TS_PROBE_SIZE = PNG_TS_SCAN_LIMIT + 564
    const val PNG_TS_FAST_PROBE_SIZE = 4_096

    internal class ProbeResult(val buffer: ByteArray, val length: Int, val offset: Int)

    fun isPngHeader(b: ByteArray, len: Int = b.size) =
        len >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4e.toByte() && b[3] == 0x47.toByte()

    /** Offset of the first MPEG-TS sync sequence (4x 0x47 at 188-byte stride) inside a PNG-wrapped segment, or 0 if none. */
    fun pngTsOffset(data: ByteArray, len: Int = data.size): Int {
        if (!isPngHeader(data, len)) return 0
        val limit = minOf(len - 564, PNG_TS_SCAN_LIMIT)
        for (i in 8 until limit) {
            if (data[i] == 0x47.toByte() &&
                data[i + 188] == 0x47.toByte() &&
                data[i + 376] == 0x47.toByte() &&
                data[i + 564] == 0x47.toByte()
            ) {
                return i
            }
        }
        return 0
    }

    /**
     * Incremental PNG-TS probe: reads [PNG_TS_FAST_PROBE_SIZE] (4 KB) first and returns immediately if TS sync is found
     * (typical 1x1 PNG disguise is < 1 KB), expanding up to [PNG_TS_PROBE_SIZE] (~66 KB) only when needed.
     */
    internal fun probePngTs(input: InputStream, head: ByteArray, headLen: Int): ProbeResult {
        var probe = ByteArray(minOf(PNG_TS_FAST_PROBE_SIZE, PNG_TS_PROBE_SIZE))
        head.copyInto(probe, 0, 0, headLen)
        var probeLen = headLen
        var eof = false
        while (probeLen < probe.size) {
            val n = input.read(probe, probeLen, probe.size - probeLen)
            if (n < 0) {
                eof = true
                break
            }
            probeLen += n
        }
        var off = pngTsOffset(probe, probeLen)
        if (off == 0 && !eof && probe.size < PNG_TS_PROBE_SIZE) {
            probe = probe.copyOf(PNG_TS_PROBE_SIZE)
            while (probeLen < probe.size) {
                val n = input.read(probe, probeLen, probe.size - probeLen)
                if (n < 0) break
                probeLen += n
            }
            off = pngTsOffset(probe, probeLen)
        }
        return ProbeResult(probe, probeLen, off)
    }

    fun unwrapPngTs(data: ByteArray): ByteArray {
        val off = pngTsOffset(data, data.size)
        return if (off > 0) data.copyOfRange(off, data.size) else data
    }

    /** Streaming PNG-TS unwrap: probes 4 KB first (up to [PNG_TS_PROBE_SIZE] if needed) and streams the rest without buffering the whole segment. */
    fun unwrapPngTsStream(input: InputStream): InputStream {
        val head = ByteArray(4)
        var got = 0
        while (got < head.size) {
            val n = input.read(head, got, head.size - got)
            if (n < 0) break
            got += n
        }
        val res = if (isPngHeader(head, got)) {
            probePngTs(input, head, got)
        } else {
            ProbeResult(head, got, 0)
        }
        val probe = res.buffer
        val probeLen = res.length
        return object : InputStream() {
            private var pos = res.offset
            override fun read(): Int {
                if (pos < probeLen) return probe[pos++].toInt() and 0xFF
                return input.read()
            }

            override fun read(b: ByteArray, dstOff: Int, len: Int): Int {
                if (len == 0) return 0
                if (pos < probeLen) {
                    val count = minOf(len, probeLen - pos)
                    probe.copyInto(b, dstOff, pos, pos + count)
                    pos += count
                    return count
                }
                return input.read(b, dstOff, len)
            }

            override fun close() = input.close()
        }
    }

    fun isPlaylist(path: String?, contentType: String?) = path.orEmpty().let {
        it.endsWith(".m3u8", true) || it.endsWith(".m3u", true) || contentType.orEmpty().contains("mpegurl", true)
    }
}
