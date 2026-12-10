package vn.chimto.tv

import android.app.Application
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Engine Gecko (WebFetch — trang bật chống bot) chạy thêm tiến trình con (vn.chimto.tv:tab0, :gpu, :crashhelper…) và Android
        // tạo lại App trong từng tiến trình đó: chỉ khởi tạo app ở tiến trình chính (WebView không cho hai tiến trình dùng chung
        // thư mục dữ liệu — tiến trình con chạm vào WebView là văng).
        if (!isMainProcess()) return
        System.setProperty("http.maxConnections", "20")
        Prefs.init(this)
        Prefs.applyNetDefaults()
        Privacy.init(this)
        WebFetch.init(this) // trang bật chống bot của Cloudflare → engine Gecko
        AppProxy.apply()
        PlayPrefetch.onHlsVideoPrefetched = { v, epUrl -> FilmHlsCache.prefetchMasterAndVariant(v.url, epUrl) }
        ImageLoader.init(this)
        ImdbTop.cacheDir = cacheDir
        Feed.init(this)
        // Pre-warm cached Home snapshot and primary DoH/TLS connections immediately off the main thread.
        HomeFeed.preloadLast(Prefs.profileId)
        prewarmDns()
        AutoClear.init(this)
        AppUse.init(this)
        AppMemoryReaper.onTrimExternalCaches = { fullEvict -> AppMemoryReaper.trimDefaultExternalCaches(fullEvict) }
        AppMemoryReaper.init(this)
        IptvReminders.attach(this) // nhắc giờ phát / bóng lăn
        // Keep IPTV & SyncNet crash-safe while moving non-critical cold-start work off the main thread when idle.
        if (Prefs.iptvGet("iptv_lists").isNullOrBlank()) {
            AppPools.maint.schedule({ Iptv.init(this) }, 1500, TimeUnit.MILLISECONDS)
        } else {
            Iptv.init(this)
        }
        val syncRaw = Prefs.syncPeersJson.trim()
        if (syncRaw.isEmpty() || syncRaw == "[]") {
            SyncNet.init(this) // unpaired: zero I/O, only stores applicationContext
        } else {
            // Paired: bind ServerSocket + NSD off the cold-start critical path (still well before syncSoon(1500)).
            AppPools.bg.execute { SyncNet.init(this) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (isMainProcess()) {
            AppMemoryReaper.onTrimMemory(this, level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (isMainProcess()) {
            AppMemoryReaper.onLowMemory(this)
        }
    }

    private fun prewarmDns() {
        if (!AppProxy.dohActive) return
        val resumeHosts = Prefs.history.take(3).flatMap { listOf(it.filmUrl, it.epUrl) }.mapNotNull(Site::hostOf)
        val siteHosts = Prefs.sites.take(6).mapNotNull(Site::hostOf)
        val hosts = (listOfNotNull(
            Site.hostOf(Prefs.baseUrl),
            resumeHosts.firstOrNull(),
            "streamfree.vip",
            "phimapi.com",
            "phimimg.com",
            "phim.nguonc.com",
        ) + resumeHosts + siteHosts).distinct()
        if (hosts.isEmpty()) return
        // Hỏi tuần tự host đầu tiên trước để mở sẵn 1 kết nối TLS keep-alive + session ticket vào Doh.idle (~120 ms),
        // chạy trên AppPools.warm riêng để không bao giờ tranh hàng đợi với PlayPrefetch hay AppPools.net.
        AppPools.warm.execute {
            runCatching { Doh.resolveAll(hosts.first()) }
            for (h in hosts.drop(1)) {
                AppPools.warm.execute { runCatching { Doh.resolveAll(h) } }
            }
        }
    }

    private fun isMainProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) {
            getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault(packageName)
        }
        return name == packageName
    }
}
