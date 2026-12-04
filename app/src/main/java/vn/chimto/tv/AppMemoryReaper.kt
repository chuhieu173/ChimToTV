package vn.chimto.tv

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import java.util.concurrent.Executor

/**
 * Tự động thu hồi tài nguyên ngầm hai chặng trên Android TV / Google TV để TV không bị lag khi rời ứng dụng:
 *
 * - Chặng 1 (15 giây trên máy ít RAM, 20 giây trên TV thường): giải phóng bộ giải mã phần cứng 4K (`ExoPlayer` / `MediaCodec`),
 *   huỷ `WebView` đang dừng ở nền (tắt `:sandboxed_process0` và nhả `AudioFocus`), thu dọn `PlayerWarmup`, `PlayPrefetch`,
 *   `FilmHlsCache` và cắt giảm nhẹ bộ nhớ đệm ngoài. Màn hình vẫn giữ vỏ nhẹ (<2 MB) để nếu quay lại sớm thì phát tiếp ngay.
 * - Chặng 2 (60 giây trên máy ít RAM, 90 giây trên TV thường) hoặc `1 giây` sau khi bấm đúp `Back` thoát hẳn:
 *   đóng toàn bộ các `Activity` đang dừng theo thứ tự ngược để `Activities = 0`, `Views = 0` (`oom_score_adj >= 900`,
 *   `CACHED_EMPTY`) và dọn sạch các bộ nhớ đệm tĩnh trong RAM; lần mở lại sau đó vào thẳng Trang chủ gọn nhẹ.
 * - Khi TV ngủ sâu (`uptimeMillis` dừng nên hẹn giờ chưa kịp nổ) quá thời gian Chặng 2 rồi bật lại: dọn bộ nhớ đệm cũ và
 *   đưa về `MainActivity` sạch sẽ thay vì kẹt ở màn hình cũ từ hôm trước.
 */
object AppMemoryReaper : Application.ActivityLifecycleCallbacks {
    const val STAGE1_MEDIA_STANDARD_MS = 20_000L
    const val STAGE1_MEDIA_LOW_RAM_MS = 15_000L
    const val STAGE2_FULL_STANDARD_MS = 90_000L
    const val STAGE2_FULL_LOW_RAM_MS = 60_000L
    const val EXPLICIT_EXIT_MS = 1_000L

    fun stage1DelayMs(isLowRam: Boolean): Long = if (isLowRam) STAGE1_MEDIA_LOW_RAM_MS else STAGE1_MEDIA_STANDARD_MS
    fun stage2DelayMs(isLowRam: Boolean): Long = if (isLowRam) STAGE2_FULL_LOW_RAM_MS else STAGE2_FULL_STANDARD_MS

    /** Hook để tầng tích hợp gắn thêm `ImageLoader`, `Doh`, `Iptv`, `WebFetch`… (`fullEvict = false` ở Chặng 1, `true` ở Chặng 2). */
    @Volatile
    var onTrimExternalCaches: ((fullEvict: Boolean) -> Unit)? = null

    private lateinit var app: Application
    private var initialized = false
    private lateinit var machine: ReaperStateMachine<Activity>

    private val stage1Runnable = Runnable {
        if (::machine.isInitialized) machine.fireStage1()
    }

    private val stage2Runnable = Runnable {
        if (::machine.isInitialized) machine.fireStage2()
    }

    private val exitRunnable = Runnable {
        if (::machine.isInitialized) machine.fireExplicitExit()
    }

    fun init(application: Application) {
        if (initialized) return
        initialized = true
        app = application
        if (onTrimExternalCaches == null) {
            onTrimExternalCaches = { fullEvict -> trimDefaultExternalCaches(fullEvict) }
        }
        val am = application.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val isLowRam = am?.isLowRamDevice == true
        machine = ReaperStateMachine(
            isLowRam = isLowRam,
            clockRealtimeMs = SystemClock::elapsedRealtime,
            isInSystemPip = { PlayerActivity.isInSystemPip },
            isMainScreen = { it is MainActivity || it is DisclaimerActivity },
            isActivityAlive = { !it.isFinishing && !it.isDestroyed },
            scheduleTask = { kind, delayMs ->
                val runnable = when (kind) {
                    ReaperStateMachine.TimerKind.STAGE1 -> stage1Runnable
                    ReaperStateMachine.TimerKind.STAGE2 -> stage2Runnable
                    ReaperStateMachine.TimerKind.EXPLICIT_EXIT -> exitRunnable
                }
                mainHandler.postDelayed(runnable, delayMs)
            },
            cancelAllTasks = ::cancelScheduledRunnables,
            onStage1Sweep = ::performStage1Sweep,
            onFullSweep = ::performFullSweep,
            onDeepSleepWake = ::performDeepSleepWake,
        )
        application.registerActivityLifecycleCallbacks(this)
    }

    /** Đánh dấu người xem chủ động bấm đúp `Back` ở `MainActivity` để thoát hẳn ứng dụng. */
    fun onExplicitExit() {
        if (::machine.isInitialized) machine.onExplicitExit()
    }

    fun onTrimMemory(context: Context, level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            evictAllCaches(context.applicationContext ?: context)
        }
    }

    fun onLowMemory(context: Context) {
        evictAllCaches(context.applicationContext ?: context)
    }

    private fun cancelScheduledRunnables() {
        mainHandler.removeCallbacks(stage1Runnable)
        mainHandler.removeCallbacks(stage2Runnable)
        mainHandler.removeCallbacks(exitRunnable)
    }

    private fun performStage1Sweep() {
        PlayerActivity.suspendInBackground()
        LiveActivity.releaseCodecInBackground()
        PlayerWarmup.trimBackground(app)
        PlayPrefetch.clear()
        FilmHlsCache.clear()
        onTrimExternalCaches?.invoke(false)
    }

    private fun performFullSweep(activitiesToFinishReverse: List<Activity>) {
        PlayerActivity.closeAll()
        for (a in activitiesToFinishReverse) {
            if (!a.isFinishing && !a.isDestroyed) {
                a.finish()
            }
        }
        evictAllCaches(app)
    }

    private fun performDeepSleepWake(staleOthersReverse: List<Activity>, relaunchMainFromNonMain: Activity?) {
        PlayPrefetch.clear()
        FilmHlsCache.clear()
        Site.clearDetailCache()
        PlayerWarmup.trimBackground(app)
        onTrimExternalCaches?.invoke(true)

        if (relaunchMainFromNonMain !is PlayerActivity) {
            PlayerActivity.closeAll()
        }
        for (a in staleOthersReverse) {
            if (!a.isFinishing && !a.isDestroyed) {
                a.finish()
            }
        }
        if (relaunchMainFromNonMain != null && !relaunchMainFromNonMain.isFinishing && !relaunchMainFromNonMain.isDestroyed) {
            if (relaunchMainFromNonMain is PlayerActivity) {
                PlayerActivity.closeAll()
            } else {
                relaunchMainFromNonMain.finish()
            }
            app.startActivity(
                Intent(app, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }

    private fun evictAllCaches(context: Context) {
        PlayPrefetch.clear()
        FilmHlsCache.clear()
        Site.clearDetailCache()
        PlayerWarmup.trimBackground(context)
        onTrimExternalCaches?.invoke(true)
    }

    /**
     * Thu dọn bộ nhớ đệm ngoài theo hai mức:
     * - `fullEvict = false` (Chặng 1): cắt giảm bộ nhớ ảnh `ImageLoader` về 1/4, bỏ bản dựng sẵn `HomeFeed`, tắt `GeckoEngine`
     *   nếu đang rỗi, và đóng các socket TLS DoH/DoT đang nghỉ trên luồng nền `AppPools.bg`.
     * - `fullEvict = true` (Chặng 2 / bấm đúp Back thoát / `TRIM_MEMORY_BACKGROUND`+ / `onLowMemory`): xoá sạch ảnh trong RAM,
     *   xoá bộ nhớ đệm DNS + chi tiết phim (`ApiSite`, `NguonC`, `KkPhim`, `ImdbTop`, `HomeFeed`, `FilmTags`), tắt `GeckoEngine`
     *   nếu rỗi, và đóng socket DoH cùng kết nối SQLite `Iptv` đang nghỉ trên `AppPools.bg`.
     */
    internal fun trimDefaultExternalCaches(
        fullEvict: Boolean,
        ioExecutor: Executor = AppPools.bg,
    ) {
        if (!fullEvict) {
            ImageLoader.trimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            HomeFeed.clearPreloaded()
            WebFetch.trimBackground()
            ioExecutor.execute {
                Doh.closeIdle()
            }
        } else {
            ImageLoader.clearMemory()
            Doh.clearCache()
            WebFetch.trimBackground()
            HomeFeed.clearPreloaded()
            FilmTags.clearMemoryCache()
            ApiSite.clearMemoryCache()
            NguonC.clearMemoryCache()
            KkPhim.clearMemoryCache()
            ImdbTop.clearMemoryCache()
            ioExecutor.execute {
                Doh.closeIdle()
                Iptv.closeIdleStores()
            }
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (::machine.isInitialized) machine.onActivityCreated(activity)
    }

    override fun onActivityStarted(activity: Activity) {
        if (::machine.isInitialized) machine.onActivityStarted(activity)
    }

    override fun onActivityStopped(activity: Activity) {
        if (::machine.isInitialized) machine.onActivityStopped()
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (::machine.isInitialized) machine.onActivityDestroyed(activity)
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/**
 * Máy trạng thái thuần (không phụ thuộc Android Handler / SystemClock) điều phối bộ thu hồi tài nguyên hai chặng,
 * miễn trừ PiP, thoát chủ động bằng đúp Back, và phát hiện TV thức dậy sau giấc ngủ sâu (`elapsedRealtime`).
 */
internal class ReaperStateMachine<A : Any>(
    isLowRam: Boolean = false,
    private val clockRealtimeMs: () -> Long,
    private val isInSystemPip: () -> Boolean,
    private val isMainScreen: (A) -> Boolean,
    private val isActivityAlive: (A) -> Boolean,
    private val scheduleTask: (kind: TimerKind, delayMs: Long) -> Unit,
    private val cancelAllTasks: () -> Unit,
    private val onStage1Sweep: () -> Unit,
    private val onFullSweep: (activitiesToFinishReverse: List<A>) -> Unit,
    private val onDeepSleepWake: (staleOthersReverse: List<A>, relaunchMainFromNonMain: A?) -> Unit,
) {
    enum class TimerKind { STAGE1, STAGE2, EXPLICIT_EXIT }

    val stage1Ms: Long = AppMemoryReaper.stage1DelayMs(isLowRam)
    val stage2Ms: Long = AppMemoryReaper.stage2DelayMs(isLowRam)
    val explicitExitMs: Long = AppMemoryReaper.EXPLICIT_EXIT_MS

    var startedCount: Int = 0
        private set

    var backgroundedAtRealtime: Long = -1L
        private set

    var explicitExitPending: Boolean = false
        private set

    private val openActivities = ArrayList<A>()

    val trackedActivities: List<A>
        get() = openActivities.toList()

    fun onExplicitExit() {
        explicitExitPending = true
    }

    fun onActivityCreated(activity: A) {
        if (openActivities.none { it === activity }) {
            openActivities.add(activity)
        }
    }

    fun onActivityDestroyed(activity: A) {
        openActivities.removeAll { it === activity }
    }

    fun onActivityStarted(activity: A) {
        if (openActivities.none { it === activity }) {
            openActivities.add(activity)
        }
        cancelAllTasks()
        val wasBackgrounded = startedCount == 0
        val bgAt = backgroundedAtRealtime
        explicitExitPending = false
        backgroundedAtRealtime = -1L
        startedCount++

        if (wasBackgrounded && bgAt >= 0L && clockRealtimeMs() - bgAt >= stage2Ms) {
            val staleOthers = openActivities.asReversed().filter { it !== activity && isActivityAlive(it) }
            val relaunchFrom = if (!isMainScreen(activity) && isActivityAlive(activity)) activity else null
            onDeepSleepWake(staleOthers, relaunchFrom)
        }
    }

    fun onActivityStopped() {
        if (startedCount > 0) startedCount--
        if (startedCount > 0) return

        cancelAllTasks()
        if (isInSystemPip()) {
            explicitExitPending = false
            backgroundedAtRealtime = -1L
            return
        }
        if (explicitExitPending) {
            explicitExitPending = false
            backgroundedAtRealtime = -1L
            scheduleTask(TimerKind.EXPLICIT_EXIT, explicitExitMs)
            return
        }
        backgroundedAtRealtime = clockRealtimeMs()
        scheduleTask(TimerKind.STAGE1, stage1Ms)
        scheduleTask(TimerKind.STAGE2, stage2Ms)
    }

    fun fireStage1() {
        if (startedCount != 0 || isInSystemPip()) return
        onStage1Sweep()
    }

    fun fireStage2() {
        if (startedCount != 0 || isInSystemPip()) return
        runFullSweep()
    }

    fun fireExplicitExit() {
        if (startedCount != 0 || isInSystemPip()) return
        runFullSweep()
    }

    private fun runFullSweep() {
        backgroundedAtRealtime = -1L
        val toFinish = openActivities.asReversed().filter { isActivityAlive(it) }
        onFullSweep(toFinish)
    }
}
