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

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        var current = dataSpec.uri.toString()
        var c: HttpURLConnection? = null
        for (hop in 0..9) {
            val proxy = AppProxy.javaProxy()
            val x = (if (proxy != null) URL(current).openConnection(proxy) else URL(current).openConnection()) as HttpURLConnection
            x.instanceFollowRedirects = false
            x.connectTimeout = 15_000
            x.readTimeout = 20_000
            x.setRequestProperty("User-Agent", Http.UA)
            x.setRequestProperty("Accept-Encoding", "identity")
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
                x.disconnect()
                if (loc.isNullOrBlank()) break
                current = URL(URL(current), loc).toString()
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
        responseHeaders = cc.headerFields.filterKeys { it != null }
        if (code !in 200..299) {
            val body = ByteArray(0)
            val h = cc.headerFields.filterKeys { it != null }
            cc.disconnect()
            conn = null
            if (code == 416 && dataSpec.position > 0) {
                // Đã tới cuối tệp
                opened = true
                transferStarted(dataSpec)
                left = 0
                return 0
            }
            throw HttpDataSource.InvalidResponseCodeException(code, cc.responseMessage, null, h, dataSpec, body)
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
                replaceInput(s.readBounded(4 * 1024 * 1024).let {
                    FilmHlsFilter.stripAds(it.toString(Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
                })
            } else if (dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong() &&
                !uri?.path.orEmpty().endsWith(".mp4", true) && !ct.orEmpty().startsWith("video/mp4", true)) {
                val head = ByteArray(4)
                var got = 0
                while (got < head.size) {
                    val n = s.read(head, got, head.size - got)
                    if (n < 0) break
                    got += n
                }
                if (FilmHlsFilter.isPngHeader(head, got)) {
                    replaceInput(FilmHlsFilter.unwrapPngTs(s.readBounded(32 * 1024 * 1024, head)))
                } else if (got > 0) prefix = head.copyOf(got)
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
        input?.close()
        conn?.disconnect()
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
                val count = minOf(want, head.size - prefixPos)
                head.copyInto(buffer, offset, prefixPos, prefixPos + count)
                prefixPos += count
                if (prefixPos == head.size) prefix = null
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
        runCatching { input?.close() }
        runCatching { conn?.disconnect() }
        input = null
        conn = null
        prefix = null
        prefixPos = 0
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

    fun isPngHeader(b: ByteArray, len: Int = b.size) =
        len >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4e.toByte() && b[3] == 0x47.toByte()

    fun unwrapPngTs(data: ByteArray): ByteArray {
        if (!isPngHeader(data)) return data
        for (i in 8 until minOf(data.size - 564, 65_536)) {
            if ((0..3).all { data[i + it * 188] == 0x47.toByte() }) return data.copyOfRange(i, data.size)
        }
        return data
    }

    fun isPlaylist(path: String?, contentType: String?) = path.orEmpty().let {
        it.endsWith(".m3u8", true) || it.endsWith(".m3u", true) || contentType.orEmpty().contains("mpegurl", true)
    }
}
