package vn.chimto.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class FilmHlsFilterTest {
    @Test fun removesOnlyAdBlockAndKeepsEndList() {
        val keep = "#EXTM3U\n#EXT-X-DISCONTINUITY-SEQUENCE:1\n#EXTINF:5,\nfirst.ts\n" +
            "#EXT-X-DISCONTINUITY\n#EXTINF:5,\n/convertv1/${"a".repeat(32)}/segment_1.ts"
        val ads = "\n#EXT-X-DISCONTINUITY\n#EXTINF:5,\n/v1/${"a".repeat(32)}/segment_2.ts\n#EXT-X-ENDLIST\n"
        assertEquals("$keep\n#EXT-X-ENDLIST", FilmHlsFilter.stripAds(keep + ads))
        val ordinary = "#EXTM3U\n#EXTINF:5,\nfirst.ts\n#EXT-X-ENDLIST\n"
        assertEquals(ordinary, FilmHlsFilter.stripAds(ordinary))
    }

    @Test fun unwrapsOnlyRecognizedTransportStream() {
        val ts = ByteArray(188 * 4).apply { repeat(4) { this[it * 188] = 0x47 } }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 0, 0, 0)
        assertArrayEquals(ts, FilmHlsFilter.unwrapPngTs(png + ts))
        assertArrayEquals(ts, FilmHlsFilter.unwrapPngTs(ts))
        assertArrayEquals(png, FilmHlsFilter.unwrapPngTs(png))
    }

    @Test fun recognizesPlaylistsByPathOrContentType() {
        assertTrue(FilmHlsFilter.isPlaylist("/PLAY.M3U8", null))
        assertTrue(FilmHlsFilter.isPlaylist("/play.m3u", null))
        assertTrue(FilmHlsFilter.isPlaylist("/play", "application/vnd.apple.mpegurl"))
        assertFalse(FilmHlsFilter.isPlaylist("/video.mp4", "video/mp4"))
        assertFalse(FilmHlsFilter.isPlaylist("/part.ts", "video/mp2t"))
    }

    /** Chunked InputStream returning at most [chunk] bytes per read to stress probe/streaming boundaries. */
    private fun chunked(data: ByteArray, chunk: Int): InputStream {
        val raw = ByteArrayInputStream(data)
        return object : InputStream() {
            override fun read(): Int = raw.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = raw.read(b, off, minOf(len, chunk))
        }
    }

    @Test fun streamingUnwrapMatchesByteArrayUnwrapAcrossSizes() {
        // Large TS segment (> 200KB, far larger than 66KB probe buffer) with PNG prefix across 4KB fast-probe & 66KB full-probe boundaries
        val largeTs = ByteArray(188 * 1200) { idx -> if (idx % 188 == 0) 0x47 else (idx and 0x7F).toByte() }
        for (prefixLen in listOf(12, 1024, 3800, 40_000)) {
            val pngPrefix = ByteArray(prefixLen) { 0x11 }.apply {
                this[0] = 0x89.toByte()
                this[1] = 0x50
                this[2] = 0x4e
                this[3] = 0x47
            }
            val combined = pngPrefix + largeTs
            val expected = FilmHlsFilter.unwrapPngTs(combined)
            assertEquals(largeTs.size, expected.size)
            val streamed = FilmHlsFilter.unwrapPngTsStream(chunked(combined, 137)).readBytes()
            assertArrayEquals("Streaming mismatch at prefixLen=$prefixLen", expected, streamed)
        }

        // Plain TS (no PNG header) and pure PNG (no TS sync) > 100KB stay completely intact
        assertArrayEquals(largeTs, FilmHlsFilter.unwrapPngTsStream(chunked(largeTs, 251)).readBytes())
        val purePng = ByteArray(100_000) { 0x22 }.apply {
            this[0] = 0x89.toByte()
            this[1] = 0x50
            this[2] = 0x4e
            this[3] = 0x47
        }
        assertArrayEquals(purePng, FilmHlsFilter.unwrapPngTsStream(chunked(purePng, 509)).readBytes())
    }

    @Test fun incrementalPngProbeReadsAtMost4KbForTypicalHeader() {
        val largeTs = ByteArray(188 * 800) { idx -> if (idx % 188 == 0) 0x47 else 0x33 }
        val smallPng = ByteArray(120) { 0x11 }.apply {
            this[0] = 0x89.toByte(); this[1] = 0x50; this[2] = 0x4e; this[3] = 0x47
        }
        var bytesReadOnOpen = 0
        val countingPngTs = object : InputStream() {
            private val inner = ByteArrayInputStream(smallPng + largeTs)
            override fun read(): Int = inner.read().also { if (it >= 0) bytesReadOnOpen++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, minOf(len, 512)).also { if (it > 0) bytesReadOnOpen += it }
        }
        val unwrapped = FilmHlsFilter.unwrapPngTsStream(countingPngTs)
        // Must NOT block reading 66KB when TS sync appears right after a 120-byte PNG header
        assertTrue("Expected <= 4096 bytes read on open, got $bytesReadOnOpen", bytesReadOnOpen <= FilmHlsFilter.PNG_TS_FAST_PROBE_SIZE)
        assertArrayEquals(largeTs, unwrapped.readBytes())

        var plainReadOnOpen = 0
        val countingPlainTs = object : InputStream() {
            private val inner = ByteArrayInputStream(largeTs)
            override fun read(): Int = inner.read().also { if (it >= 0) plainReadOnOpen++ }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, len).also { if (it > 0) plainReadOnOpen += it }
        }
        val plainStream = FilmHlsFilter.unwrapPngTsStream(countingPlainTs)
        assertEquals(4, plainReadOnOpen)
        assertArrayEquals(largeTs, plainStream.readBytes())
    }

    @Test fun hlsCacheStoresReturnsAndSelectsVariantByQuality() {
        FilmHlsCache.clear()
        val sample = "#EXTM3U\n#EXTINF:6,\nseg0.ts\n#EXT-X-ENDLIST".toByteArray()
        FilmHlsCache.put("https://cdn.test/index.m3u8", sample)
        assertArrayEquals(sample, FilmHlsCache.get("https://cdn.test/index.m3u8"))

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=12500000,RESOLUTION=3840x1608
            4k/index.m3u8
        """.trimIndent()
        val base = "https://cdn.test/vod/master.m3u8"
        assertEquals("https://cdn.test/vod/4k/index.m3u8", FilmHlsCache.pickVariantUrl(master, base, 2160))
        assertEquals("https://cdn.test/vod/1080p/index.m3u8", FilmHlsCache.pickVariantUrl(master, base, 1080))
        assertEquals("https://cdn.test/vod/1080p/index.m3u8", FilmHlsCache.pickVariantUrl(master, base, 0))
        assertEquals("https://cdn.test/vod/720p/index.m3u8", FilmHlsCache.pickVariantUrl(master, base, 720))
        FilmHlsCache.clear()
    }

    @Test fun prefetchMasterAndVariantStripsAdsAndReusesKeepAliveSocket() {
        FilmHlsCache.clear()
        val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val masterBody = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160\n4k/index.m3u8\n"
        val variantBody = "#EXTM3U\n#EXT-X-DISCONTINUITY-SEQUENCE:1\n#EXTINF:6,\nseg0.ts\n" +
            "#EXT-X-DISCONTINUITY\n#EXTINF:5,\n/v1/${"b".repeat(32)}/segment_1.ts\n#EXT-X-ENDLIST\n"
        val accepted = java.util.concurrent.atomic.AtomicInteger(0)
        kotlin.concurrent.thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                accepted.incrementAndGet()
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        sock.soTimeout = 3000
                        val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val out = sock.getOutputStream()
                        while (true) {
                            val reqLine = reader.readLine() ?: break
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val payload = if ("/vod/master.m3u8" in reqLine) masterBody.toByteArray() else variantBody.toByteArray()
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${payload.size}\r\nConnection: keep-alive\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload)
                            out.flush()
                        }
                    }
                    runCatching { sock.close() }
                }
            }
        }
        try {
            val base = "http://127.0.0.1:${server.localPort}"
            FilmHlsCache.prefetchMasterAndVariant("$base/vod/master.m3u8", referer = "$base/watch/1", wantHeight = 2160)
            assertEquals(masterBody, FilmHlsCache.get("$base/vod/master.m3u8")?.toString(Charsets.UTF_8))
            val cachedVariant = FilmHlsCache.get("$base/vod/4k/index.m3u8")?.toString(Charsets.UTF_8)
            assertEquals("#EXTM3U\n#EXT-X-DISCONTINUITY-SEQUENCE:1\n#EXTINF:6,\nseg0.ts\n#EXT-X-ENDLIST", cachedVariant)
            assertEquals(1, accepted.get())
        } finally {
            runCatching { server.close() }
            FilmHlsCache.clear()
        }
    }
}
