package vn.chimto.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Verifies Prefs in-memory write-through cache coherence, zero repeated JSON parsing, profile isolation, and migration gating. */
class PrefsCacheTest {
    private class CountingPrefs : android.content.SharedPreferences {
        val delegate = MemoryPrefs()
        var getStringCalls = 0
        var getAllCalls = 0

        override fun getAll(): Map<String, *> {
            getAllCalls++
            return delegate.all
        }

        override fun getString(key: String, defValue: String?): String? {
            getStringCalls++
            return delegate.getString(key, defValue)
        }

        override fun getStringSet(key: String, defValues: MutableSet<String>?) = delegate.getStringSet(key, defValues)
        override fun getInt(key: String, defValue: Int) = delegate.getInt(key, defValue)
        override fun getLong(key: String, defValue: Long) = delegate.getLong(key, defValue)
        override fun getFloat(key: String, defValue: Float) = delegate.getFloat(key, defValue)
        override fun getBoolean(key: String, defValue: Boolean) = delegate.getBoolean(key, defValue)
        override fun contains(key: String) = delegate.contains(key)
        override fun edit() = delegate.edit()
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    }

    private lateinit var sp: CountingPrefs

    @Before
    fun setUp() {
        sp = CountingPrefs()
        Prefs.init(sp)
    }

    @Test
    fun hotReadsAvoidRepeatedSharedPrefsAndJsonParsing() {
        for (i in 1..60) {
            val film = "https://yanhh3d.ee/phim-$i"
            val ep = "$film/tap-1"
            Prefs.addHistory(HistoryItem(film, "Phim $i", null, "Tập 1", ep, i.toLong() * 1000))
            Prefs.savePosition(ep, if (i % 5 == 0) 0 else i * 30, film)
            Prefs.setSeenEp("phim $i", i.toDouble())
        }
        Prefs.homeRows = listOf("continue", "-movies", "newest")
        Prefs.homeCustom = listOf(CustomRow("c1", topic = "cn"))
        Prefs.homeSrcOff = setOf("k20")
        Prefs.recordWatchLang("vs")
        Prefs.setSubDelay("https://yanhh3d.ee/phim-1/tap-1", 1.5)

        // Warm all caches once
        Prefs.history
        Prefs.follows
        Prefs.watchedEpisodes()
        Prefs.watchedCounts()
        Prefs.watchProgressMap()
        Prefs.sites
        Prefs.profiles
        Prefs.homeRows
        Prefs.homeCustom
        Prefs.homeSrcOff
        Prefs.watchLangs
        Prefs.seenEp("phim 1")
        Prefs.subDelay("https://yanhh3d.ee/phim-1/tap-1")

        sp.getStringCalls = 0
        val t0 = System.nanoTime()
        repeat(10_000) { idx ->
            val n = (idx % 60) + 1
            val film = "https://yanhh3d.ee/phim-$n"
            val ep = "$film/tap-1"
            assertEquals(60, Prefs.history.size)
            assertEquals("Phim $n", Prefs.historyFor(film)?.title)
            assertEquals(if (n % 5 == 0) 0 else n * 30, Prefs.position(ep))
            assertEquals(n % 5 == 0, Prefs.finished(ep))
            assertTrue(ep in Prefs.watchedEpisodes())
            assertEquals(1, Prefs.watchedCount(film))
            assertEquals(n.toDouble(), Prefs.seenEp("phim $n")!!, 0.0)
            assertTrue(Prefs.watchProgressMap().containsKey(film))
        }
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

        assertEquals("Expected zero SharedPreferences string reads on cached hot path", 0, sp.getStringCalls)
        assertTrue("10,000 cached read iterations should finish quickly (was ${elapsedMs}ms)", elapsedMs < 500L)
    }

    @Test
    fun watchProgressVersionAndCacheStayCoherent() {
        val v0 = Prefs.watchProgressVersion
        val film = "https://yanhh3d.ee/tien-nghich"
        val ep = "$film/tap-10"
        Prefs.addHistory(HistoryItem(film, "Tiên Nghịch", null, "Tập 10", ep, 100L))
        val v1 = Prefs.watchProgressVersion
        assertTrue(v1 > v0)
        val m1 = Prefs.watchProgressMap()
        assertEquals(30, m1[film])
        assertSame(m1, Prefs.watchProgressMap())

        Prefs.savePosition(ep, 1200, film)
        val v2 = Prefs.watchProgressVersion
        assertTrue(v2 > v1)
        assertEquals(50, Prefs.watchProgressMap()[film])

        Prefs.savePosition(ep, 0, film)
        assertEquals(100, Prefs.watchProgressMap()[film])

        Prefs.privateMode = true
        Prefs.savePosition(ep, 600, film)
        assertEquals(25, Prefs.watchProgressMap()[film])
        Prefs.privateMode = false

        Prefs.removeHistory(film)
        assertNull(Prefs.historyFor(film))
        assertFalse(ep in Prefs.watchedEpisodes())
        assertTrue(Prefs.watchProgressMap().isEmpty())
    }

    @Test
    fun profileSwitchAndSyncInvalidateCaches() {
        val film = "https://yanhh3d.ee/a"
        Prefs.addHistory(HistoryItem(film, "A", null, "Tập 1", "$film/e1", 10L))
        Prefs.savePosition("$film/e1", 300, film)

        val p2 = Prefs.addProfile("Bé")
        Prefs.switchProfile(p2.id)
        assertTrue(Prefs.history.isEmpty())
        assertEquals(0, Prefs.position("$film/e1"))
        assertTrue(Prefs.watchProgressMap().isEmpty())

        // Sync data into active profile p2 -> cache must reflect immediately
        val synced = SyncProfile(
            id = p2.id,
            name = p2.name,
            history = listOf(SyncHistory(film, "A", "", "Tập 2", "$film/e2", 500L)),
            pos = listOf(SyncPos("$film/e2", 1800, film, 500L)),
            follows = listOf(SyncFollow(film, "A", "", 10, "Tập 10", 8, 500L)),
        )
        assertTrue(Prefs.applySync(synced))
        assertEquals(1, Prefs.history.size)
        assertEquals("Tập 2", Prefs.historyFor(film)?.epTitle)
        assertEquals(1800, Prefs.position("$film/e2"))
        assertEquals(75, Prefs.watchProgressMap()[film])
        assertEquals(2, Prefs.followOf(film)?.newCount)

        // applySites updates cached sites & sitesVersion
        val svBefore = Prefs.sitesVersion
        assertTrue(Prefs.applySites(SyncSites(listOf("https://yanhh3d.ee", "https://example.org"), mapOf("https://example.org" to 10L), emptyMap())))
        assertNotEquals(svBefore, Prefs.sitesVersion)
        assertEquals(listOf("https://yanhh3d.ee", "https://example.org"), Prefs.sites)
    }

    @Test
    fun migrateMovedHostsRunsOnlyOnce() {
        val fresh = CountingPrefs()
        Prefs.init(fresh)
        assertEquals(1, fresh.getAllCalls)

        // Second cold start on same prefs skips full sp.all scan completely
        Prefs.init(fresh)
        assertEquals(1, fresh.getAllCalls)
    }
}
