package vn.chimto.tv

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset

object Http {
    /** Cùng User-Agent rút gọn với WebView của app (xem Privacy). */
    val UA: String get() = Privacy.userAgent

    class Response(val url: String, val code: Int, val body: String)

    /** Trang trả lời bằng mã lỗi (4xx / 5xx): thử lại cũng vậy. */
    class HttpError(val code: Int) : IOException("Trang trả về lỗi HTTP $code")

    /**
     * Mở kết nối, tự đi theo chuyển hướng (kể cả http → https, đổi tên miền).
     * headers ghi đè header mặc định (vd User-Agent của WebView).
     */
    fun open(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectMs: Int = 15_000,
        readMs: Int = 20_000,
    ): HttpURLConnection {
        var current = url
        repeat(8) {
            val c = connection(current)
            var keepOpen = false
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = connectMs
                c.readTimeout = readMs
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Accept-Language", "vi-VN,vi;q=0.9,en;q=0.8")
                for ((k, v) in headers) c.setRequestProperty(k, v)
                val code = c.responseCode
                if (code !in 300..399) {
                    keepOpen = true
                    return c
                }
                val location = c.getHeaderField("Location")
                keepOpen = drainQuietly(c)
                if (location.isNullOrBlank()) throw IOException("HTTP $code không có Location")
                current = URL(URL(current), location).toString()
            } finally {
                if (!keepOpen) c.disconnect()
            }
        }
        throw IOException("Chuyển hướng quá nhiều lần: $url")
    }

    /**
     * Như [open] nhưng đi thẳng bằng mạng của máy (DNS của máy, không qua cổng nội bộ) — chỉ để thử lại khi mạng của app hỏng
     * với một máy chủ (Truyền hình: danh sách kênh / lịch / luồng), không dùng khi đang bật proxy.
     */
    fun openDirect(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectMs: Int = 15_000,
        readMs: Int = 20_000,
    ): HttpURLConnection {
        var current = url
        repeat(8) {
            val c = URL(current).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
            var keepOpen = false
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = connectMs
                c.readTimeout = readMs
                c.setRequestProperty("User-Agent", UA)
                for ((k, v) in headers) c.setRequestProperty(k, v)
                val code = c.responseCode
                if (code !in 300..399) {
                    keepOpen = true
                    return c
                }
                val location = c.getHeaderField("Location")
                keepOpen = drainQuietly(c)
                if (location.isNullOrBlank()) throw IOException("HTTP $code không có Location")
                current = URL(URL(current), location).toString()
            } finally {
                if (!keepOpen) c.disconnect()
            }
        }
        throw IOException("Chuyển hướng quá nhiều lần: $url")
    }

    /**
     * Drain small redirect/error bodies to EOF so HttpURLConnection can return the socket to its keep-alive pool.
     * Returns true if the body reached EOF cleanly (socket reusable), false if truncated or failed (caller should disconnect).
     */
    internal fun drainQuietly(c: HttpURLConnection, maxBytes: Int = 8192): Boolean {
        val stream = try {
            if (c.responseCode >= 400) c.errorStream else c.inputStream
        } catch (_: IOException) {
            return false
        } ?: return true
        return try {
            stream.use { s ->
                val buf = ByteArray(1024)
                var total = 0
                while (total < maxBytes) {
                    val n = s.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n < 0) return@use true
                    total += n
                }
                s.read() < 0
            }
        } catch (_: IOException) {
            false
        }
    }

    /** Bật proxy thì đi qua cổng SOCKS5 nội bộ của AppProxy, không thì theo mạng mặc định của máy. */
    private fun connection(url: String): HttpURLConnection {
        val proxy = AppProxy.javaProxy()
        return (if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()) as HttpURLConnection
    }

    /**
     * Kết nối giữ lại từ lần tải trước có thể đã bị mạng / máy chủ ngắt ngầm (TX3 gặp với phimmoir.fun:
     * "unexpected end of stream") → thử lại một lần bằng kết nối mới. Lỗi chắc chắn lặp lại (mã lỗi HTTP, tên miền
     * không phân giải, chứng chỉ, chuyển hướng vòng…) hay quá thời gian chờ thì thôi (trang chết hẳn không bắt chờ gấp đôi).
     */
    fun get(url: String, headers: Map<String, String> = emptyMap()): Response {
        // Trang bật chống bot của Cloudflare (đã nhớ / vừa gặp): đọc qua WebView ẩn (WebFetch)
        if (WebFetch.needs(url)) return WebFetch.response(url, "GET", null, headers)
        return try {
            try {
                getOnce(url, headers)
            } catch (e: IOException) {
                if (e is WebFetch.ChallengeError || !dropped(e)) throw e
                getOnce(url, headers + ("Connection" to "close"))
            }
        } catch (e: WebFetch.ChallengeError) {
            WebFetch.remember(e.host)
            WebFetch.response(url, "GET", null, headers)
        }
    }

    /** Mã lỗi 403 / 503: lớp chặn của Cloudflare thì báo riêng (ChallengeError) để bên gọi nhờ WebView đọc hộ. */
    private fun failure(c: HttpURLConnection, code: Int): IOException {
        if (code == 403 || code == 503) {
            val head = try {
                WebFetch.head(c.errorStream)
            } catch (e: IOException) {
                null
            }
            if (WebFetch.isChallenge(code, c.getHeaderField("cf-mitigated"), head)) return WebFetch.ChallengeError(c.url.host.lowercase())
        }
        return HttpError(code)
    }

    /** Lỗi do proxy (cổng nội bộ báo "SOCKS: …") thì không thử lại — proxy hỏng, thử lại cũng vậy. */
    private fun dropped(e: IOException) = !e.message.orEmpty().contains("SOCKS") &&
        (e is EOFException || (e is SocketException && e !is ConnectException) ||
            e.message.orEmpty().let { it.contains("unexpected end of stream") || it.contains("connection reset", true) })

    private fun getOnce(url: String, headers: Map<String, String>): Response {
        val c = open(url, headers)
        var reusable = false
        try {
            val code = c.responseCode
            if (code >= 400) {
                val err = failure(c, code)
                reusable = drainQuietly(c)
                throw err
            }
            val body = c.inputStream.use { readText(it, c.contentType) }
            reusable = true
            return Response(c.url.toString(), code, body)
        } finally {
            if (!reusable) c.disconnect()
        }
    }

    /** POST dạng form (dùng cho admin-ajax.php của WordPress). */
    fun post(url: String, form: Map<String, String>, headers: Map<String, String> = emptyMap()): Response {
        val body = form.entries.joinToString("&") { (k, v) ->
            URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
        }
        val webHeaders = headers + ("Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8")
        if (WebFetch.needs(url)) return WebFetch.response(url, "POST", body, webHeaders)
        val c = connection(url)
        var reusable = false
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            if (code >= 400) {
                val e = failure(c, code)
                reusable = drainQuietly(c)
                if (e !is WebFetch.ChallengeError) throw IOException("Trang trả về lỗi HTTP $code")
                WebFetch.remember(e.host)
                return WebFetch.response(url, "POST", body, webHeaders)
            }
            val respBody = c.inputStream.use { readText(it, c.contentType) }
            reusable = true
            return Response(c.url.toString(), code, respBody)
        } finally {
            if (!reusable) c.disconnect()
        }
    }

    fun charsetOf(contentType: String?): Charset {
        val name = contentType?.substringAfter("charset=", "")?.trim()?.trim('"', '\'')?.substringBefore(';')
        return try {
            if (name.isNullOrEmpty()) Charsets.UTF_8 else Charset.forName(name)
        } catch (e: Exception) {
            Charsets.UTF_8
        }
    }

    fun readText(input: InputStream, contentType: String?): String =
        input.readBytes().toString(charsetOf(contentType))
}
