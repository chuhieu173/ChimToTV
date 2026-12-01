package vn.chimto.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
