package vn.chimto.tv

import android.app.Application
import android.content.ComponentCallbacks2
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMemoryReaperTest {
    private class FakeScreen(
        val name: String,
        val isMain: Boolean = false,
        var alive: Boolean = true,
    ) {
        override fun toString(): String = name
    }

    private data class WakeEvent(
        val staleOthers: List<FakeScreen>,
        val relaunchFrom: FakeScreen?,
    )

    private inner class Harness(isLowRam: Boolean = false) {
        var nowMs = 10_000L
        var inPip = false
        val scheduled = LinkedHashMap<ReaperStateMachine.TimerKind, Long>()
        var cancelCount = 0
        var stage1Runs = 0
        val fullSweeps = ArrayList<List<FakeScreen>>()
        val wakeEvents = ArrayList<WakeEvent>()

        val machine = ReaperStateMachine<FakeScreen>(
            isLowRam = isLowRam,
            clockRealtimeMs = { nowMs },
            isInSystemPip = { inPip },
            isMainScreen = { it.isMain },
            isActivityAlive = { it.alive },
            scheduleTask = { kind, delayMs -> scheduled[kind] = delayMs },
            cancelAllTasks = {
                cancelCount++
                scheduled.clear()
            },
            onStage1Sweep = { stage1Runs++ },
            onFullSweep = { toFinish -> fullSweeps.add(toFinish) },
            onDeepSleepWake = { others, relaunch -> wakeEvents.add(WakeEvent(others, relaunch)) },
        )
    }

    @After
    fun tearDown() {
        AppMemoryReaper.onTrimExternalCaches = null
        PlayPrefetch.clear()
        FilmHlsCache.clear()
        Site.clearDetailCache()
    }

    @Test
    fun delayConstantsFollowStandardAndLowRamProfiles() {
        assertEquals(20_000L, AppMemoryReaper.stage1DelayMs(isLowRam = false))
        assertEquals(90_000L, AppMemoryReaper.stage2DelayMs(isLowRam = false))
        assertEquals(15_000L, AppMemoryReaper.stage1DelayMs(isLowRam = true))
        assertEquals(60_000L, AppMemoryReaper.stage2DelayMs(isLowRam = true))
        assertEquals(1_000L, AppMemoryReaper.EXPLICIT_EXIT_MS)
    }

    @Test
    fun standardTwoStageBackgroundFlowReleasesMediaAt20sAndFinishesReverseAt90s() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)
        val detail = FakeScreen("Detail")
        val player = FakeScreen("Player")

        h.machine.onActivityCreated(main)
        h.machine.onActivityStarted(main)
        h.machine.onActivityCreated(detail)
        h.machine.onActivityStarted(detail)
        h.machine.onActivityStopped() // main stops, detail still visible
        assertEquals(1, h.machine.startedCount)
        assertTrue(h.scheduled.isEmpty())

        h.machine.onActivityCreated(player)
        h.machine.onActivityStarted(player)
        h.machine.onActivityStopped() // detail stops, player visible
        assertEquals(1, h.machine.startedCount)
        assertTrue(h.scheduled.isEmpty())

        // User presses Home while watching in Player (non-PiP TV)
        h.nowMs = 50_000L
        h.machine.onActivityStopped()
        assertEquals(0, h.machine.startedCount)
        assertEquals(50_000L, h.machine.backgroundedAtRealtime)
        assertEquals(20_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE1])
        assertEquals(90_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE2])

        // Stage 1 (+20s): suspends heavy media/codecs without finishing screens
        h.nowMs = 70_000L
        h.machine.fireStage1()
        assertEquals(1, h.stage1Runs)
        assertTrue(h.fullSweeps.isEmpty())

        // Stage 2 (+90s): finishes all alive activities in reverse creation order
        h.nowMs = 140_000L
        h.machine.fireStage2()
        assertEquals(1, h.fullSweeps.size)
        assertEquals(listOf(player, detail, main), h.fullSweeps.single())
        assertEquals(-1L, h.machine.backgroundedAtRealtime)
    }

    @Test
    fun lowRamProfileUses15sAnd60sAndSkipsAlreadyDeadActivities() {
        val h = Harness(isLowRam = true)
        val main = FakeScreen("Main", isMain = true)
        val detail = FakeScreen("Detail", alive = false)
        val live = FakeScreen("Live")

        h.machine.onActivityCreated(main)
        h.machine.onActivityCreated(detail)
        h.machine.onActivityCreated(live)
        h.machine.onActivityStarted(live)

        h.nowMs = 1_000L
        h.machine.onActivityStopped()
        assertEquals(15_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE1])
        assertEquals(60_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE2])

        h.machine.fireStage2()
        assertEquals(listOf(live, main), h.fullSweeps.single())
    }

    @Test
    fun returningBetweenStage1AndStage2CancelsStage2WithoutDeepSleepReset() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)
        val player = FakeScreen("Player")

        h.machine.onActivityCreated(main)
        h.machine.onActivityCreated(player)
        h.machine.onActivityStarted(player)

        h.nowMs = 10_000L
        h.machine.onActivityStopped()
        h.nowMs = 30_000L
        h.machine.fireStage1()
        assertEquals(1, h.stage1Runs)

        // User returns at +45s (before 90s Stage 2)
        h.nowMs = 55_000L
        h.machine.onActivityStarted(player)
        assertTrue(h.scheduled.isEmpty())
        assertTrue(h.wakeEvents.isEmpty())
        assertTrue(h.fullSweeps.isEmpty())

        // Even if a queued Stage 2 message ran late on Looper, foreground guard blocks it
        h.machine.fireStage2()
        assertTrue(h.fullSweeps.isEmpty())
    }

    @Test
    fun systemPipExemptsAppFromBackgroundReaperUntilPipCloses() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)
        val player = FakeScreen("Player")

        h.machine.onActivityCreated(main)
        h.machine.onActivityCreated(player)
        h.machine.onActivityStarted(player)

        // Enter PiP and stop background stack
        h.inPip = true
        h.machine.onActivityStopped()
        assertTrue(h.scheduled.isEmpty())
        assertEquals(-1L, h.machine.backgroundedAtRealtime)

        // Even if Stage 1 / Stage 2 were invoked while in PiP, nothing is reaped
        h.machine.fireStage1()
        h.machine.fireStage2()
        assertEquals(0, h.stage1Runs)
        assertTrue(h.fullSweeps.isEmpty())

        // Later user closes PiP window (inPip -> false) and Player stops
        h.machine.onActivityStarted(player)
        h.inPip = false
        h.nowMs = 200_000L
        h.machine.onActivityStopped()
        assertEquals(20_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE1])
        assertEquals(90_000L, h.scheduled[ReaperStateMachine.TimerKind.STAGE2])
    }

    @Test
    fun explicitDoubleBackExitSchedules1sFullSweepAndCancelsIfReopenedImmediately() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)

        h.machine.onActivityCreated(main)
        h.machine.onActivityStarted(main)

        h.machine.onExplicitExit()
        assertTrue(h.machine.explicitExitPending)
        h.machine.onActivityStopped()

        assertFalse(h.machine.explicitExitPending)
        assertEquals(mapOf(ReaperStateMachine.TimerKind.EXPLICIT_EXIT to 1_000L), h.scheduled)

        h.machine.fireExplicitExit()
        assertEquals(1, h.fullSweeps.size)
        assertEquals(listOf(main), h.fullSweeps.single())

        // Second cycle: user exits via double-Back, then immediately reopens within 300ms
        val main2 = FakeScreen("Main2", isMain = true)
        h.machine.onActivityCreated(main2)
        h.machine.onActivityStarted(main2)
        h.machine.onExplicitExit()
        h.machine.onActivityStopped()
        assertEquals(1_000L, h.scheduled[ReaperStateMachine.TimerKind.EXPLICIT_EXIT])

        h.nowMs += 300L
        h.machine.onActivityStarted(main2)
        assertTrue(h.scheduled.isEmpty())
        h.machine.fireExplicitExit()
        assertEquals(1, h.fullSweeps.size) // still 1 — not swept while foregrounded
    }

    @Test
    fun deepSleepWakeAfterStage2ThresholdReclaimsStaleStackAndRelaunchesMain() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)
        val detail = FakeScreen("Detail")
        val tv = FakeScreen("Tv")

        h.machine.onActivityCreated(main)
        h.machine.onActivityCreated(detail)
        h.machine.onActivityCreated(tv)
        h.machine.onActivityStarted(tv)

        // TV enters STR deep sleep at t = 10s (uptimeMillis freezes so Stage 2 runnable never ran)
        h.nowMs = 10_000L
        h.machine.onActivityStopped()

        // 2 hours later in elapsedRealtime, TV wakes into stale Tv screen
        h.nowMs = 10_000L + 2 * 60 * 60_000L
        h.machine.onActivityStarted(tv)

        assertEquals(1, h.wakeEvents.size)
        val wake = h.wakeEvents.single()
        assertEquals(listOf(detail, main), wake.staleOthers)
        assertSame(tv, wake.relaunchFrom)
    }

    @Test
    fun deepSleepWakeDirectlyOntoMainKeepsMainAliveWhileFinishingStaleOthers() {
        val h = Harness(isLowRam = false)
        val main = FakeScreen("Main", isMain = true)
        val staleDetail = FakeScreen("Detail")

        h.machine.onActivityCreated(main)
        h.machine.onActivityCreated(staleDetail)
        h.machine.onActivityStarted(main)

        h.nowMs = 0L // also verifies t = 0L realtime edge case!
        h.machine.onActivityStopped()
        assertEquals(0L, h.machine.backgroundedAtRealtime)

        h.nowMs = 90_000L
        h.machine.onActivityStarted(main)

        assertEquals(1, h.wakeEvents.size)
        val wake = h.wakeEvents.single()
        assertEquals(listOf(staleDetail), wake.staleOthers)
        assertNull(wake.relaunchFrom)
    }

    @Test
    fun trimMemoryAndLowMemoryEvictCachesOnlyAtOrAboveBackgroundLevel() {
        val app = Application()
        val trimCalls = ArrayList<Boolean>()
        AppMemoryReaper.onTrimExternalCaches = { full -> trimCalls.add(full) }

        val src = EpisodeSource("https://example.com/ep-1", listOf(Server("VIP", "vip")), "", "", "", null, null, false)
        PlayPrefetch.putForTest("https://example.com/ep-1", src)
        FilmHlsCache.put("https://example.com/master.m3u8", "#EXTM3U".toByteArray())

        // UI_HIDDEN (20) < TRIM_MEMORY_BACKGROUND (40) -> AppMemoryReaper leaves caches intact
        AppMemoryReaper.onTrimMemory(app, ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertTrue(trimCalls.isEmpty())
        assertNotNull(FilmHlsCache.get("https://example.com/master.m3u8"))

        // TRIM_MEMORY_BACKGROUND (40) -> full cache eviction
        AppMemoryReaper.onTrimMemory(app, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(listOf(true), trimCalls)
        assertNull(FilmHlsCache.get("https://example.com/master.m3u8"))
        assertNull(PlayPrefetch.takeSource("https://example.com/ep-1", waitInFlightMs = 0))

        // onLowMemory -> full cache eviction
        FilmHlsCache.put("https://example.com/master2.m3u8", "#EXTM3U".toByteArray())
        AppMemoryReaper.onLowMemory(app)
        assertEquals(listOf(true, true), trimCalls)
        assertNull(FilmHlsCache.get("https://example.com/master2.m3u8"))
    }

    @Test
    fun defaultExternalCacheHookRunsStage1AndFullEvictCleanly() {
        val prevFetcher = ApiSite.fetcher
        try {
            var networkHits = 0
            ApiSite.fetcher = {
                networkHits++
                """{"status":true,"movie":{"name":"Test","slug":"test","origin_name":"Test","poster_url":"https://img/p.jpg","content":"Desc"},"episodes":[{"server_name":"VIP","server_data":[{"name":"1","slug":"tap-1","link_embed":"https://embed/1","link_m3u8":"https://hls/1.m3u8"}]}]}"""
            }
            val filmUrl = "https://phimapi.com/phim/test"
            val epUrl = "$filmUrl/tap-1?sv=0"
            ApiSite.detail(filmUrl)
            ApiSite.source(epUrl)
            assertEquals(1, networkHits) // source() served from detailJsonCache

            var bgIoRuns = 0
            // Stage 1 (fullEvict = false): keeps detailJsonCache warm for quick return, runs Doh.closeIdle() on ioExecutor
            AppMemoryReaper.trimDefaultExternalCaches(fullEvict = false, ioExecutor = { r -> bgIoRuns++; r.run() })
            assertEquals(1, bgIoRuns)
            ApiSite.source(epUrl)
            assertEquals(1, networkHits)

            // Stage 2 / Explicit Exit / TRIM_MEMORY_BACKGROUND (fullEvict = true): evicts detailJsonCache + runs DB/socket close
            AppMemoryReaper.trimDefaultExternalCaches(fullEvict = true, ioExecutor = { r -> bgIoRuns++; r.run() })
            assertEquals(2, bgIoRuns)
            ApiSite.source(epUrl)
            assertEquals(2, networkHits)
        } finally {
            ApiSite.fetcher = prevFetcher
            ApiSite.clearMemoryCache()
        }
    }
}
