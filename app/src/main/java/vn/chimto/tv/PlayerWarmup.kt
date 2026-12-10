package vn.chimto.tv

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import java.util.concurrent.atomic.AtomicBoolean

data class PlayerAssets(
    val agent: String,
    val focus: String,
    val wrapper: String,
    val hls: String,
)

/**
 * Khởi động sẵn tài nguyên trình phát (assets + Chromium + 1 WebView rỗi dùng [MutableContextWrapper])
 * trong thời gian nhàn rỗi ở màn chi tiết phim hoặc khi trỏ vào hàng «Xem tiếp», hoàn toàn không chạm tới
 * lúc mở lạnh [MainActivity] (`WebViews: 0`).
 */
object PlayerWarmup {
    internal const val WARM_TAG = "chimto_warm_wv"

    private val assetsLock = Any()
    @Volatile private var cachedAssets: PlayerAssets? = null

    private val trimRegistered = AtomicBoolean(false)
    private val warming = AtomicBoolean(false)
    @Volatile private var homeWarmScheduled = false
    @Volatile private var detailWarmScheduled = false
    @Volatile private var pooledWebView: WebView? = null

    /** Đọc và giữ trong RAM các tệp JS/HTML của trình phát (an toàn đa luồng). */
    fun assets(context: Context): PlayerAssets {
        cachedAssets?.let { return it }
        val app = context.applicationContext
        return synchronized(assetsLock) {
            cachedAssets ?: run {
                fun read(name: String) = app.assets.open(name).bufferedReader().use { it.readText() }
                PlayerAssets(
                    agent = read("player-agent.js"),
                    focus = read("page-focus.js"),
                    wrapper = read("player.html"),
                    hls = read("hls.html"),
                ).also { cachedAssets = it }
            }
        }
    }

    /** Đã có sẵn 1 WebView rỗi được làm ấm sẵn trong pool (gắn vào `PlayerActivity` chỉ mất vài ms). */
    fun hasWarmWebView(): Boolean = pooledWebView != null

    /**
     * Gọi ở `MainActivity.startMain()` và khi quay lại màn chính sau khi thoát trình phát: giữ nguyên khung hình mở lạnh
     * đầu tiên không chạm Chromium (`WebViews: 0`), sau 0,9 giây dựng sẵn 1 `WebView` rỗi để trên TV yếu bấm phim không
     * phải chờ 2–3 giây nạp `libwebviewchromium.so` hay khởi tạo lại tiến trình renderer.
     */
    fun warmAfterHomeSettled(context: Context) {
        val app = context.applicationContext
        registerTrimCallbacksIfNeeded(app)
        if (pooledWebView != null && cachedAssets != null) return
        if (homeWarmScheduled) return
        homeWarmScheduled = true
        mainHandler.postDelayed({
            homeWarmScheduled = false
            scheduleBackgroundWarmup(app)
        }, 900L)
    }

    /**
     * Gọi ở cuối `DetailActivity.onCreate` và `onResume`: chờ hiệu ứng chuyển màn (~240ms) kết thúc rồi nạp assets +
     * tạo sẵn 1 `WebView` rỗi (có trần chờ 250ms để việc tải poster liên tục không trì hoãn làm ấm WebView).
     */
    fun warmFromDetail(context: Context) {
        val app = context.applicationContext
        registerTrimCallbacksIfNeeded(app)
        if (pooledWebView != null && cachedAssets != null) return
        if (detailWarmScheduled) return
        detailWarmScheduled = true
        mainHandler.postDelayed({
            detailWarmScheduled = false
            scheduleBackgroundWarmup(app)
        }, 240L)
    }

    /**
     * Gọi khi người xem di chuyển tiêu điểm vào thẻ «Xem tiếp» trên màn chính (không bao giờ gọi ở `MainActivity.onCreate`).
     */
    fun warmFromResumeFocus(context: Context) {
        val app = context.applicationContext
        registerTrimCallbacksIfNeeded(app)
        if (pooledWebView != null && cachedAssets != null) return
        scheduleBackgroundWarmup(app)
    }

    /**
     * Lấy `WebView` đã khởi tạo sẵn (nếu còn khoẻ) hoặc tạo mới tại chỗ, luôn giữ `MutableContextWrapper(applicationContext)`
     * để Chromium không bao giờ ghim `DecorView` / `Activity` vào bảng gốc tĩnh sau khi trình phát đã huỷ.
     * Bắt buộc gọi trên luồng giao diện chính.
     */
    fun acquireWebView(activity: Activity): WebView {
        val app = activity.applicationContext ?: activity
        AppProxy.ensureWebViewProxy()
        val pooled = pooledWebView
        pooledWebView = null
        if (pooled != null) {
            try {
                (pooled.parent as? ViewGroup)?.removeView(pooled)
                (pooled.context as? MutableContextWrapper)?.baseContext = app
                // Kiểm tra settings còn sống mà không gọi lại setter Mojo IPC dư thừa
                checkNotNull(pooled.settings)
                return pooled
            } catch (_: Throwable) {
                runCatching {
                    (pooled.context as? MutableContextWrapper)?.baseContext = app
                    pooled.destroy()
                }
            }
        }
        return WebView(MutableContextWrapper(app))
    }

    private fun scheduleBackgroundWarmup(app: Context) {
        if (pooledWebView != null && cachedAssets != null) return
        if (!warming.compareAndSet(false, true)) return
        if (cachedAssets != null) {
            if (pooledWebView == null) {
                runOnMainIdleBounded(250L) {
                    try {
                        createPooledIfNeeded(app)
                    } finally {
                        warming.set(false)
                    }
                }
            } else {
                warming.set(false)
            }
            return
        }
        AppPools.bg.execute {
            try {
                runCatching { assets(app) }
                // Không gọi WebSettings.getDefaultUserAgent(app) ở luồng nền vì nó giữ khoá toàn cục WebViewFactory.sProviderLock
                // trên luồng ưu tiên thấp, làm nghẽn luồng chính nếu người xem trên TV bấm phát ngay lập tức.
                if (pooledWebView == null) {
                    runOnMainIdleBounded(250L) {
                        try {
                            createPooledIfNeeded(app)
                        } finally {
                            warming.set(false)
                        }
                    }
                } else {
                    warming.set(false)
                }
            } catch (_: Throwable) {
                warming.set(false)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createPooledIfNeeded(app: Context) {
        if (pooledWebView != null) return
        runCatching {
            AppProxy.ensureWebViewProxy()
            val web = WebView(MutableContextWrapper(app))
            web.setBackgroundColor(Color.BLACK)
            web.isFocusable = false
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                setSupportMultipleWindows(true)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            Privacy.apply(web)
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(web, true)
            }
            web.tag = WARM_TAG
            pooledWebView = web
        }
    }

    /** Giải phóng WebView dựng sẵn và các chuỗi JS/HTML trong RAM khi ứng dụng lùi vào nền. */
    fun trimBackground(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(assetsLock) {
            cachedAssets = null
        }
        discardPooledWebView(app)
    }

    private fun discardPooledWebView(app: Context) {
        if (pooledWebView == null) return
        val run = {
            val web = pooledWebView
            pooledWebView = null
            if (web != null) {
                runCatching {
                    (web.parent as? ViewGroup)?.removeView(web)
                    (web.context as? MutableContextWrapper)?.baseContext = app
                    web.stopLoading()
                    web.destroy()
                }
            }
        }
        val main = Looper.getMainLooper()
        if (main != null && Looper.myLooper() == main) run() else mainHandler.post(run)
    }

    private fun registerTrimCallbacksIfNeeded(app: Context) {
        if (!trimRegistered.compareAndSet(false, true)) return
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                    trimBackground(app)
                } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                ) {
                    discardPooledWebView(app)
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            override fun onLowMemory() {
                trimBackground(app)
            }
        })
    }

    private fun runOnMainIdleBounded(timeoutMs: Long, block: () -> Unit) {
        val ran = AtomicBoolean(false)
        val invoke = Runnable {
            if (ran.compareAndSet(false, true)) block()
        }
        val schedule = Runnable {
            Looper.myQueue().addIdleHandler {
                mainHandler.removeCallbacks(invoke)
                invoke.run()
                false
            }
            mainHandler.postDelayed(invoke, timeoutMs)
        }
        val main = Looper.getMainLooper()
        if (main != null && Looper.myLooper() == main) {
            schedule.run()
        } else {
            mainHandler.post(schedule)
        }
    }
}
