package vn.chimto.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
}
