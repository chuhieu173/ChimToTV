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
        // Large TS segment (> 200KB, far larger than 66KB probe buffer) with PNG prefix at offset 1024 and 40_000
        val largeTs = ByteArray(188 * 1200) { idx -> if (idx % 188 == 0) 0x47 else (idx and 0x7F).toByte() }
        for (prefixLen in listOf(12, 1024, 40_000)) {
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
}
