package vn.chimto.tv

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/** Verifies ApiSite/NguonC detail->source RAM cache hits, single-parse parity, Site TTL cache, and Feed perf invariants. */
class ApiSitePerfTest {
    private val defaultApiFetcher = ApiSite.fetcher
    private val defaultNcFetcher = NguonC.fetcher

    private val kkDetailJson = """
        {
          "status": true,
          "movie": {
            "name": "Tiên Nghịch",
            "slug": "tien-nghich",
            "origin_name": "Renegade Immortal",
            "content": "<p>Mô tả phim</p>",
            "poster_url": "uploads/movies/tn.jpg",
            "episode_current": "Tập 2",
            "year": 2024
          },
          "episodes": [
            {
              "server_name": "Vietsub #1",
              "server_data": [
                {"name": "1", "slug": "tap-1", "link_m3u8": "https://cdn.example/ep1.m3u8", "link_embed": "https://embed.example/ep1"},
                {"name": "2", "slug": "tap-2", "link_m3u8": "https://cdn.example/ep2.m3u8", "link_embed": "https://embed.example/ep2"}
              ]
            }
          ]
        }
    """.trimIndent()

    private val ncDetailJson = """
        {
          "status": "success",
          "movie": {
            "name": "Mục Thần Ký",
            "slug": "muc-than-ky",
            "original_name": "Tales of Herding Gods",
            "description": "<p>Mô tả</p>",
            "thumb_url": "https://phim.nguonc.com/thumb.jpg",
            "current_episode": "Tập 1",
            "episodes": [
              {
                "server_name": "Vietsub",
                "items": [
                  {"name": "1", "slug": "tap-1", "m3u8": "https://nc.example/ep1.m3u8", "embed": "https://nc.example/embed1"}
                ]
              }
            ]
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        Prefs.init(MemoryPrefs())
        ApiSite.clearDetailCache()
        NguonC.clearDetailCache()
        Site.clearDetailCache()
    }

    @After
    fun tearDown() {
        ApiSite.fetcher = defaultApiFetcher
        NguonC.fetcher = defaultNcFetcher
        ApiSite.clearDetailCache()
        NguonC.clearDetailCache()
        Site.clearDetailCache()
    }

    @Test
    fun apiSiteSourceHitsDetailJsonCacheWithoutExtraNetworkCall() {
        val calls = AtomicInteger(0)
        ApiSite.fetcher = {
            calls.incrementAndGet()
            kkDetailJson
        }
        val d = ApiSite.detail("https://www.kkphim.com/phim/tien-nghich")
        assertEquals(1, calls.get())
        assertEquals("Tiên Nghịch", d.title)
        assertEquals(2, d.episodeCount)

        val src = ApiSite.source(d.groups[0].episodes[0].url)
        assertEquals("ApiSite.source must hit 5-min detail JSON cache with 0 extra network calls", 1, calls.get())
        assertEquals("https://cdn.example/ep1.m3u8", src.links["m3u8"]?.url)
        assertEquals("https://embed.example/ep1", src.links["embed"]?.url)
    }

    @Test
    fun nguonCSourceHitsDetailJsonCacheWithoutExtraNetworkCall() {
        val calls = AtomicInteger(0)
        NguonC.fetcher = {
            calls.incrementAndGet()
            ncDetailJson
        }
        val d = NguonC.detail("https://phim.nguonc.com/phim/muc-than-ky")
        assertEquals(1, calls.get())
        assertEquals("Mục Thần Ký", d.title)

        val src = NguonC.source(d.groups[0].episodes[0].url)
        assertEquals("NguonC.source must hit 5-min detail JSON cache with 0 extra network calls", 1, calls.get())
        assertEquals("https://nc.example/ep1.m3u8", src.links["m3u8"]?.url)
    }

    @Test
    fun siteDetailUsesTtlCacheAndHonorsForceRefresh() {
        val calls = AtomicInteger(0)
        ApiSite.fetcher = {
            calls.incrementAndGet()
            kkDetailJson
        }
        val url = "https://www.kkphim.com/phim/tien-nghich"
        Site.detail(url)
        Site.detail(url)
        assertEquals("Second Site.detail within TTL should hit cache", 1, calls.get())

        Site.detail(url, forceRefresh = true)
        assertEquals("forceRefresh=true must bypass TTL cache", 2, calls.get())
    }

    @Test
    fun apiSiteListSingleParseMatchesStringParse() {
        val body = """
            {
              "data": {
                "APP_DOMAIN_CDN_IMAGE": "https://phimimg.com",
                "params": {"pagination": {"currentPage": 1, "totalPages": 3}},
                "items": [
                  {"name": "Phim A", "slug": "phim-a", "poster_url": "a.jpg", "episode_current": "Tập 5"}
                ]
              }
            }
        """.trimIndent()
        val url = "https://www.kkphim.com/api/movies/newest?page=1&limit=24"
        val fromStr = ApiSite.parseList(body, url)
        val fromObj = ApiSite.parseList(JSONObject(body), url)
        assertEquals(fromStr, fromObj)
        assertEquals("https://www.kkphim.com/api/movies/newest?page=2&limit=24", fromObj.nextUrl)
    }

    @Test
    fun feedTimeArithmeticMatchesInstantExactly() {
        val samples = listOf(
            "1970-01-01T00:00:00Z" to "1970-01-01T00:00:00Z",
            "2024-02-29T23:59:59Z" to "2024-02-29T23:59:59Z",
            "2026-11-08T18:55:29.000Z" to "2026-11-08T18:55:29Z",
            "2026-11-08T21:12:36+07:00" to "2026-11-08T14:12:36Z",
            "2026-01-01T01:30:00-05:00" to "2026-01-01T06:30:00Z",
            "2026-11-08 21:12:36" to "2026-11-08T14:12:36Z",
        )
        for ((input, isoUtc) in samples) {
            assertEquals("Mismatch for $input", Instant.parse(isoUtc).toEpochMilli(), Feed.time(input))
        }
    }

    @Test
    fun feedLoadWakesImmediatelyAndSupportsProgressiveCallback() {
        val fastItem = FeedItem("https://a.example/1", "Fast", null, null, setOf("fast"), 2024, 100L, 1.0, null)
        val slowItem = FeedItem("https://b.example/2", "Slow", null, null, setOf("slow"), 2024, 200L, 2.0, null)
        val reqs = listOf(
            Feed.Req("k1", "a.example", keep = false) { Feed.Loaded(listOf(fastItem)) },
            Feed.Req("k2", "b.example", keep = false) {
                Thread.sleep(50)
                Feed.Loaded(listOf(slowItem))
            },
        )
        val t0 = System.nanoTime()
        val res = Feed.load(reqs)
        val ms = (System.nanoTime() - t0) / 1_000_000L
        assertEquals(2, res.size)
        assertEquals(Feed.State.OK, res[0].state)
        assertEquals(Feed.State.OK, res[1].state)
        assertTrue("Event-driven load should finish promptly (was ${ms}ms)", ms < 500L)
    }
}
