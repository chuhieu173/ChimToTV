package vn.chimto.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class PlayPrefetchTest {
    @Test
    fun combineFastReturnsImmediatelyWithoutWaitingForSlowBackups() {
        val ep = "https://yanhh3d.ee/xem-phim/a/tap-1"
        val site = EpisodeSource(ep, listOf(Server("VIP", "vip")), "", "", "", null, null, false)
        val kk = listOf(Server("KKPhim Vietsub", "kk-vs") to Video("https://kk.example/1.m3u8"))
        val lateRef = AtomicReference<List<Pair<Server, Video>>>()
        val latch = CountDownLatch(1)

        val t0 = System.currentTimeMillis()
        val res = KkPhim.combineFast(
            epUrl = ep,
            site = { site },
            backups = listOf({ Thread.sleep(300); kk }),
            waitForBackups = false,
            waitMs = 2_000,
        ) { late ->
            lateRef.set(late)
            latch.countDown()
        }
        val elapsed = System.currentTimeMillis() - t0

        assertTrue("Expected immediate return, took ${elapsed}ms", elapsed < 250)
        assertEquals(1, res.servers.size)
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        assertEquals(1, lateRef.get()?.size)

        val attached = KkPhim.attach(res, lateRef.get()!!)
        assertEquals(2, attached.servers.size)
        // Idempotent: attaching the same backup again does not duplicate
        assertEquals(2, KkPhim.attach(attached, lateRef.get()!!).servers.size)
    }

    @Test
    fun attachIsIdempotentForPageMode() {
        val ep = "https://hoathinh3d.ee/xem-phim/a/tap-1"
        val pageSrc = EpisodeSource(ep, emptyList(), "", "", "", null, null, pageMode = true)
        val kk = listOf(Server("KKPhim Vietsub", "kk-vs") to Video("https://kk.example/1.m3u8"))
        val nc = listOf(Server("NguonC Vietsub", "nc-vs") to Video("https://nc.example/embed"))

        val first = KkPhim.attach(pageSrc, kk)
        assertEquals(listOf(PAGE_SERVER, "kk-vs"), first.servers.map { it.type })

        val second = KkPhim.attach(first, nc)
        assertEquals(listOf(PAGE_SERVER, "kk-vs", "nc-vs"), second.servers.map { it.type })
    }

    @Test
    fun prefetchCacheTakesOnceAndExpires() {
        PlayPrefetch.clear()
        val ep = "https://yanhh3d.ee/xem-phim/b/tap-2"
        val src = EpisodeSource(ep, listOf(Server("VIP", "vip")), "", "", "", null, null, false)
        val vid = Video("https://cdn.example/v.m3u8")

        PlayPrefetch.putForTest(ep, src, "vip" to vid)
        assertNotNull(PlayPrefetch.takeSource(ep))
        assertNull(PlayPrefetch.takeSource(ep))
        assertEquals(vid, PlayPrefetch.takeVideo(ep, "vip"))
        assertNull(PlayPrefetch.takeVideo(ep, "vip"))

        // Expired entry is ignored
        PlayPrefetch.putForTest(ep, src, "vip" to vid, at = System.currentTimeMillis() - 180_000L)
        assertNull(PlayPrefetch.takeSource(ep))
        assertNull(PlayPrefetch.takeVideo(ep, "vip"))
    }

    @Test
    fun candidateServersSelectsPickMatchingVip4kAndBackupExcludingPage() {
        val ep = "https://yanhh3d.ee/tu-tien/tien-nghich/tap-169.html"
        val vsServers = listOf(
            Server("Trình phát của trang", PAGE_SERVER),
            Server("VIETSUB 1080 V1", "tiktik"),
            Server("VIETSUB 1080 V2", "pro"),
            Server("THUYẾT MINH 4K V1", "vip4ktm"),
            Server("VIETSUB 4K V1", "vip4k"),
            Server("VIETSUB 4K V2", "vip4k_v2"),
            Server("KKPhim Thuyết Minh", "kk-tm"),
            Server("KKPhim Vietsub", "kk-vs"),
        )
        // Default first server when PAGE_SERVER is skipped or after tiktik:
        val srcVs = EpisodeSource(
            ep,
            vsServers.drop(1) + Server("Trình phát của trang", PAGE_SERVER),
            "1010",
            "tap-169",
            "1",
            "https://yanhh3d.ee/player/player.php",
            null,
            false,
        )
        assertEquals(listOf("tiktik", "vip4k", "kk-vs"), PlayPrefetch.candidateServers(srcVs).map { it.type })

        // Thuyết minh pick prefers vip4ktm + kk-tm
        val tmServers = listOf(
            Server("THUYẾT MINH 1080 V1", "tiktm"),
            Server("VIETSUB 4K V1", "vip4k"),
            Server("THUYẾT MINH 4K V1", "vip4ktm"),
            Server("KKPhim Vietsub", "kk-vs"),
            Server("KKPhim Thuyết Minh", "kk-tm"),
        )
        val srcTm = srcVs.copy(servers = tmServers)
        assertEquals(listOf("tiktm", "vip4ktm", "kk-tm"), PlayPrefetch.candidateServers(srcTm).map { it.type })

        // Deduplicated when pick is already 4K
        val already4k = listOf(
            Server("VIETSUB 4K V1", "vip4k"),
            Server("VIETSUB 1080 V1", "tiktik"),
            Server("KKPhim Vietsub", "kk-vs"),
        )
        assertEquals(listOf("vip4k", "kk-vs"), PlayPrefetch.candidateServers(srcVs.copy(servers = already4k)).map { it.type })

        // pageOnly returns empty
        val pageOnly = EpisodeSource(ep, emptyList(), "", "", "", null, null, pageMode = true)
        assertTrue(PlayPrefetch.candidateServers(pageOnly).isEmpty())
    }

    @Test
    fun embedHtmlCacheEnforces20sTtlAndTakesOnce() {
        PlayPrefetch.clear()
        assertEquals(20_000L, PlayPrefetch.EMBED_TTL_MS)

        val embedUrl = "https://streamfree.vip/embed/vt/eK46JXVy"
        val sample = PrefetchedEmbed(
            url = embedUrl,
            finalUrl = embedUrl,
            mime = "text/html",
            charset = "UTF-8",
            status = 200,
            reason = "OK",
            headers = mapOf("X-Server" to "edge"),
            setCookies = listOf("uid=123; Path=/"),
            html = "<html><head></head><body>ok</body></html>",
        )

        val now = System.currentTimeMillis()
        PlayPrefetch.putEmbedForTest(embedUrl, sample, at = now - 10_000L)
        assertEquals(sample, PlayPrefetch.takeEmbedHtml(embedUrl))
        assertNull(PlayPrefetch.takeEmbedHtml(embedUrl))

        // 21s old (> EMBED_TTL_MS = 20_000L) must expire so streamfree data-time/data-nonce never go stale
        PlayPrefetch.putEmbedForTest(embedUrl, sample, at = now - 21_000L)
        assertNull(PlayPrefetch.takeEmbedHtml(embedUrl))
    }

    @Test
    fun injectPreconnectsAddsExternalOriginsAndStreamfreeCdnsIdempotently() {
        val embedUrl = "https://streamfree.vip/embed/vt/eK46JXVy"
        val rawHtml = """
            <!doctype html>
            <html>
            <head lang="vi">
            <script src="https://ssl.p.jwpcdn.com/player/v/8.30.1/jwplayer.js"></script>
            <script src="//cdn.jsdelivr.net/npm/hls.js@latest"></script>
            <script src="https://streamfree.vip/public/static/app.15de130c.js"></script>
            <script src="https://static.cloudflareinsights.com/beacon.min.js"></script>
            </head>
            <body><div id="player"></div></body>
            </html>
        """.trimIndent()

        val once = PlayPrefetch.injectPreconnects(rawHtml, embedUrl)
        assertTrue(once.contains("""<head lang="vi"><link rel="preconnect" href="https://ssl.p.jwpcdn.com" crossorigin>"""))
        assertTrue(once.contains("""<link rel="preconnect" href="https://cdn.jsdelivr.net" crossorigin>"""))
        assertTrue(once.contains("""<link rel="preconnect" href="https://p16-ad-sg.ibyteimg.com" crossorigin>"""))
        assertTrue(once.contains("""<link rel="preconnect" href="https://photos.donghuavip16.com" crossorigin>"""))
        // Same-origin and ad/tracker hosts are excluded
        assertFalse(once.contains("""href="https://streamfree.vip""""))
        assertFalse(once.contains("cloudflareinsights.com\" crossorigin"))

        // Second call does not duplicate preconnect tags
        val twice = PlayPrefetch.injectPreconnects(once, embedUrl)
        assertEquals(once, twice)

        // Non-streamfree embed omits streamfree-specific CDNs
        val other = PlayPrefetch.injectPreconnects(rawHtml, "https://player.example.org/embed/1")
        assertTrue(other.contains("""href="https://ssl.p.jwpcdn.com""""))
        assertFalse(other.contains("ibyteimg.com"))
        assertFalse(other.contains("donghuavip16.com"))
    }

    @Test
    fun prefetchEmbedHtmlFetchesFiltersHeadersAndCapturesSetCookie() {
        PlayPrefetch.clear()
        WebFetch.forgetAll()
        val bodyHtml = "<html><head><title>Embed</title></head><body>video</body></html>"
        val bodyBytes = bodyHtml.toByteArray(Charsets.UTF_8)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            runCatching {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val respHeaders = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/html; charset=utf-8\r\n")
                        append("Content-Length: ${bodyBytes.size}\r\n")
                        append("Set-Cookie: uid=tok1; Path=/\r\n")
                        append("Set-Cookie: sid=tok2; HttpOnly\r\n")
                        append("Content-Security-Policy: default-src 'self'\r\n")
                        append("X-Android-Received-Millis: 12345\r\n")
                        append("X-Embed-Node: vn-edge-1\r\n")
                        append("Connection: close\r\n")
                        append("\r\n")
                    }
                    val out = sock.getOutputStream()
                    out.write(respHeaders.toByteArray(Charsets.ISO_8859_1))
                    out.write(bodyBytes)
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val embedUrl = "http://127.0.0.1:${server.localPort}/embed/vt/test"
            PlayPrefetch.prefetchEmbedHtml(embedUrl, "https://yanhh3d.ee/tap-169.html")
            val got = PlayPrefetch.takeEmbedHtml(embedUrl, waitInFlightMs = 5_000)
            assertNotNull(got)
            got!!
            assertEquals(200, got.status)
            assertEquals("text/html", got.mime)
            assertEquals(bodyHtml, got.html)
            assertEquals(listOf("uid=tok1; Path=/", "sid=tok2; HttpOnly"), got.setCookies)
            assertEquals("vn-edge-1", got.headers["X-Embed-Node"] ?: got.headers["X-embed-node"])
            assertTrue(got.headers.keys.none { it.equals("Content-Security-Policy", ignoreCase = true) })
            assertTrue(got.headers.keys.none { it.equals("Set-Cookie", ignoreCase = true) })
            assertTrue(got.headers.keys.none { it.startsWith("X-Android", ignoreCase = true) })
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
            PlayPrefetch.clear()
        }
    }
}
