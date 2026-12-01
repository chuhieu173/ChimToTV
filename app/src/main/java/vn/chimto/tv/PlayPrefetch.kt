package vn.chimto.tv

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Tải sẵn nguồn tập (EpisodeSource) và link trình phát (Video) ngay khi người xem mở màn chi tiết phim,
 * để lúc bấm «Xem» / «Xem tiếp» bỏ qua 1–2 lượt gọi mạng. Kết quả giữ trong RAM tối đa 2 phút.
 */
object PlayPrefetch {
    private const val TTL_MS = 120_000L
    private const val MAX_ENTRIES = 6

    private data class Entry<T>(val value: T, val at: Long)

    private val sources = ConcurrentHashMap<String, Entry<EpisodeSource>>()
    private val videos = ConcurrentHashMap<String, Entry<Video>>()
    private val inFlightSource = ConcurrentHashMap<String, FutureTask<EpisodeSource?>>()
    private val inFlightVideo = ConcurrentHashMap<String, FutureTask<Video?>>()

    private fun videoKey(epUrl: String, serverType: String?) = "$epUrl|${serverType.orEmpty()}"

    private fun <T> prune(map: ConcurrentHashMap<String, Entry<T>>, now: Long) {
        map.entries.removeIf { now - it.value.at > TTL_MS }
        if (map.size > MAX_ENTRIES) {
            map.entries.sortedBy { it.value.at }.take(map.size - MAX_ENTRIES).forEach { map.remove(it.key) }
        }
    }

    /** Có cần chờ server dự phòng (KKPhim / NguonC) trước khi phát không. */
    fun shouldWaitForBackups(epUrl: String): Boolean {
        if (WebFetch.needs(epUrl)) return true
        val host = Site.hostOf(epUrl) ?: return false
        val saved = Prefs.serverType(host) ?: return false
        return KkPhim.isBackup(saved)
    }

    /** Tải sẵn tập mặc định ở nền khi đang đứng ở màn chi tiết phim. */
    fun prefetch(d: FilmDetail, group: EpisodeGroup?, ep: Episode) {
        val url = ep.url
        if (url.isBlank() || WebFetch.needs(url)) return
        val now = System.currentTimeMillis()
        sources[url]?.let { if (now - it.at <= TTL_MS) return }
        if (inFlightSource.containsKey(url)) return

        val task = FutureTask<EpisodeSource?> {
            try {
                val src = KkPhim.sourceFast(d, group, ep, waitForBackups = shouldWaitForBackups(url)) { late ->
                    sources.computeIfPresent(url) { _, cur -> cur.copy(value = KkPhim.attach(cur.value, late)) }
                }
                val t = System.currentTimeMillis()
                prune(sources, t)
                sources[url] = Entry(src, t)
                prefetchVideo(src)
                src
            } catch (_: Throwable) {
                null
            } finally {
                inFlightSource.remove(url)
            }
        }
        if (inFlightSource.putIfAbsent(url, task) == null) {
            thread(isDaemon = true, name = "prefetch-ep") { task.run() }
        }
    }

    private fun prefetchVideo(src: EpisodeSource) {
        if (src.pageOnly) return
        val blocked = WebFetch.needs(src.epUrl)
        val servers = if (blocked) src.servers.filter { it.type != PAGE_SERVER } else src.servers
        if (servers.isEmpty()) return
        val host = Site.hostOf(src.epUrl)
        val stats = AppProxy.statsHost(host)
        val usual = servers.firstOrNull { it.type == Prefs.serverType(host) } ?: servers.firstOrNull()
        val pick = PlayStats.choose(stats, servers, usual) ?: return
        if (pick.type == PAGE_SERVER) return

        val key = videoKey(src.epUrl, pick.type)
        val now = System.currentTimeMillis()
        videos[key]?.let { if (now - it.at <= TTL_MS) return }
        if (inFlightVideo.containsKey(key)) return

        val task = FutureTask<Video?> {
            try {
                val v = Site.video(src, pick)
                val t = System.currentTimeMillis()
                prune(videos, t)
                videos[key] = Entry(v, t)
                v
            } catch (_: Throwable) {
                null
            } finally {
                inFlightVideo.remove(key)
            }
        }
        if (inFlightVideo.putIfAbsent(key, task) == null) {
            thread(isDaemon = true, name = "prefetch-vid") { task.run() }
        }
    }

    /** Lấy EpisodeSource đã tải sẵn (hoặc chờ lượt prefetch đang chạy dở); không có thì trả null. */
    fun takeSource(epUrl: String, waitInFlightMs: Long = 12_000): EpisodeSource? {
        val now = System.currentTimeMillis()
        sources.remove(epUrl)?.takeIf { now - it.at <= TTL_MS }?.let { return it.value }
        val pending = inFlightSource[epUrl] ?: return null
        val got = runCatching { pending.get(waitInFlightMs, TimeUnit.MILLISECONDS) }.getOrNull()
        sources.remove(epUrl)
        return got
    }

    /** Lấy Video đã tải sẵn (hoặc chờ lượt prefetch đang chạy dở); không có thì trả null. */
    fun takeVideo(epUrl: String, serverType: String?, waitInFlightMs: Long = 10_000): Video? {
        val key = videoKey(epUrl, serverType)
        val now = System.currentTimeMillis()
        videos.remove(key)?.takeIf { now - it.at <= TTL_MS }?.let { return it.value }
        val pending = inFlightVideo[key] ?: return null
        val got = runCatching { pending.get(waitInFlightMs, TimeUnit.MILLISECONDS) }.getOrNull()
        videos.remove(key)
        return got
    }

    /** Lưu thủ công vào cache (dùng cho unit test). */
    internal fun putForTest(epUrl: String, src: EpisodeSource, video: Pair<String?, Video>? = null, at: Long = System.currentTimeMillis()) {
        sources[epUrl] = Entry(src, at)
        video?.let { (type, v) -> videos[videoKey(epUrl, type)] = Entry(v, at) }
    }

    fun clear() {
        sources.clear()
        videos.clear()
        inFlightSource.clear()
        inFlightVideo.clear()
    }
}
