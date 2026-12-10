package vn.chimto.tv

import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

data class PrefetchedEmbed(
    val url: String,
    val finalUrl: String,
    val mime: String,
    val charset: String,
    val status: Int,
    val reason: String,
    val headers: Map<String, String>,
    val setCookies: List<String>,
    val html: String,
)

/**
 * Tải sẵn nguồn tập (EpisodeSource), link trình phát (Video cho cả server quen + 4K + dự phòng) và khung HTML nhúng
 * (PrefetchedEmbed TTL ngắn 20 giây) ngay khi người xem mở màn chi tiết phim hoặc di chuyển tiêu điểm trên remote.
 */
object PlayPrefetch {
    private const val TTL_MS = 120_000L
    const val EMBED_TTL_MS = 20_000L
    private const val MAX_ENTRIES = 18
    private const val MAX_EXTERNAL_HOSTS = 6

    private val EMBED_DROP_HEADERS = setOf(
        "content-security-policy",
        "content-security-policy-report-only",
        "content-length",
        "content-encoding",
        "transfer-encoding",
        "set-cookie",
        "content-type",
    )

    private val HEAD_OPEN_RE = Regex("<head(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val HTML_OPEN_RE = Regex("<html(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
    private val SCRIPT_SRC_RE = Regex("""<script\b[^>]*?\bsrc\s*=\s*['"]((?:https?:)?//[^'"\s>]+)['"]""", RegexOption.IGNORE_CASE)
    private val LINK_HREF_RE = Regex("""<link\b[^>]*?\bhref\s*=\s*['"]((?:https?:)?//[^'"\s>]+)['"]""", RegexOption.IGNORE_CASE)
    private val EXISTING_PRECONNECT_RE = Regex(
        """<link\b[^>]*?\brel\s*=\s*['"][^'"]*\bpreconnect\b[^'"]*['"][^>]*?\bhref\s*=\s*['"]([^'"]+)['"]|<link\b[^>]*?\bhref\s*=\s*['"]([^'"]+)['"][^>]*?\brel\s*=\s*['"][^'"]*\bpreconnect\b[^'"]*['"]""",
        RegexOption.IGNORE_CASE,
    )

    private const val STREAMFREE_CDN_1 = "p16-ad-sg.ibyteimg.com"
    private const val STREAMFREE_CDN_1B = "p21-ad-sg.ibyteimg.com"
    private const val STREAMFREE_CDN_2 = "photos.donghuavip16.com"
    private const val STREAMFREE_CDN_2B = "photos.donghuavip9.com"
    private const val STREAMFREE_TIKTOK_1 = "p16-ad-site-sign-sg.tiktokcdn.com"
    private const val STREAMFREE_TIKTOK_2 = "p19-ad-site-sign-sg.tiktokcdn.com"

    /** Hook để nhánh HLS (FilmHlsCache) tải sẵn playlist master + variant mà không tạo phụ thuộc trực tiếp lúc tách nhánh. */
    @Volatile var onHlsVideoPrefetched: ((Video, String) -> Unit)? = null
    @Volatile private var latestEpUrl: String? = null

    private data class Entry<T>(val value: T, val at: Long)

    private val sources = ConcurrentHashMap<String, Entry<EpisodeSource>>()
    private val videos = ConcurrentHashMap<String, Entry<Video>>()
    private val embeds = ConcurrentHashMap<String, Entry<PrefetchedEmbed>>()
    private val inFlightSource = ConcurrentHashMap<String, FutureTask<EpisodeSource?>>()
    private val inFlightVideo = ConcurrentHashMap<String, FutureTask<Video?>>()
    private val inFlightEmbed = ConcurrentHashMap<String, FutureTask<PrefetchedEmbed?>>()
    private val inFlightResume = ConcurrentHashMap.newKeySet<String>()

    /** Đánh dấu tập đang ưu tiên mở/trỏ tới để các tập cũ (vd tập mới nhất khi vừa mở Chi tiết) thôi đẻ thêm job tải nền. */
    fun prioritize(epUrl: String) {
        if (epUrl.isNotBlank()) latestEpUrl = epUrl
    }

    private fun isStaleEpisode(epUrl: String): Boolean {
        val active = latestEpUrl
        return active != null && active != epUrl
    }

    private fun videoKey(epUrl: String, serverType: String?) = "$epUrl|${serverType.orEmpty()}"

    private fun <T> prune(map: ConcurrentHashMap<String, Entry<T>>, now: Long, ttlMs: Long = TTL_MS) {
        map.entries.removeIf { now - it.value.at > ttlMs }
        if (map.size > MAX_ENTRIES) {
            map.entries.sortedBy { it.value.at }.take(map.size - MAX_ENTRIES).forEach { map.remove(it.key) }
        }
    }

    /** Có cần chờ server dự phòng (KKPhim / NguonC) trước khi phát không. */
    fun shouldWaitForBackups(epUrl: String): Boolean {
        if (WebFetch.needs(epUrl)) return true
        val host = Site.hostOf(epUrl) ?: return false
        val saved = runCatching { Prefs.serverType(host) }.getOrNull() ?: return false
        return KkPhim.isBackup(saved)
    }

    /** Tải sẵn tập ở nền khi đang đứng ở màn chi tiết phim hoặc hàng Xem tiếp. */
    fun prefetch(d: FilmDetail, group: EpisodeGroup?, ep: Episode) {
        val url = ep.url
        if (url.isBlank() || WebFetch.needs(url)) return
        latestEpUrl = url
        val now = System.currentTimeMillis()
        sources[url]?.let { cached ->
            if (now - cached.at <= TTL_MS) {
                prefetchForSource(cached.value)
                return
            }
        }
        if (inFlightSource.containsKey(url)) return

        val task = FutureTask<EpisodeSource?> {
            try {
                if (isStaleEpisode(url)) return@FutureTask null
                val src = KkPhim.sourceFast(d, group, ep, waitForBackups = shouldWaitForBackups(url)) { late ->
                    var updatedSrc: EpisodeSource? = null
                    sources.computeIfPresent(url) { _, cur ->
                        val attached = KkPhim.attach(cur.value, late)
                        updatedSrc = attached
                        cur.copy(value = attached)
                    }
                    if (!isStaleEpisode(url)) updatedSrc?.let(::prefetchForSource)
                }
                val t = System.currentTimeMillis()
                prune(sources, t, TTL_MS)
                sources[url] = Entry(src, t)
                if (!isStaleEpisode(url)) prefetchForSource(src)
                src
            } catch (_: Throwable) {
                null
            } finally {
                inFlightSource.remove(url)
            }
        }
        if (inFlightSource.putIfAbsent(url, task) == null) {
            AppPools.prefetch.execute(task)
        }
    }

    /**
     * Chọn tối đa 4 server ưu tiên để tải sẵn song song ở màn Chi tiết:
     * 1) `pick` theo `PlayStats.choose(stats, servers, usual)` như trình phát thật,
     * 2) tối đa 2 server 4K/2160p (cả V1 và V2, ưu tiên cùng bản Vietsub / Thuyết minh với `pick` hoặc ngôn ngữ xem gần nhất),
     * 3) server dự phòng đầu tiên (`KkPhim.isBackup`), khử trùng theo `type`, loại trừ `PAGE_SERVER`.
     */
    fun candidateServers(src: EpisodeSource): List<Server> {
        if (src.pageOnly) return emptyList()
        val blocked = WebFetch.needs(src.epUrl)
        val servers = if (blocked) src.servers.filter { it.type != PAGE_SERVER } else src.servers
        if (servers.isEmpty()) return emptyList()

        val host = Site.hostOf(src.epUrl)
        val stats = runCatching { AppProxy.statsHost(host) }.getOrDefault(host)
        val savedType = runCatching { Prefs.serverType(host) }.getOrNull()
        val usual = servers.firstOrNull { it.type == savedType } ?: PlayStats.defaultServer(servers)
        val pick = runCatching { PlayStats.choose(stats, servers, usual) }.getOrDefault(usual)

        val candidates = ArrayList<Server>(4)
        if (pick != null && pick.type != PAGE_SERVER) {
            candidates += pick
        }

        val pickFlavour = pick?.let(::flavourOf) ?: runCatching { Prefs.watchLangs.lastOrNull() }.getOrNull()
        val fourK = servers.filter { it.type != PAGE_SERVER && isFourK(it) }
        val matched4k = if (pickFlavour != null) fourK.filter { flavourOf(it) == pickFlavour } else emptyList()
        val ordered4k = (if (matched4k.isNotEmpty()) matched4k else fourK).let { list ->
            if (PlayStats.isArm32Device()) list.sortedBy { if (PlayStats.isV2(it)) 0 else 1 } else list
        }
        ordered4k.take(2).forEach { candidates += it }

        val backups = servers.filter { it.type != PAGE_SERVER && KkPhim.isBackup(it.type) }
        pickBestFlavour(backups, pickFlavour)?.let { candidates += it }

        return candidates.distinctBy { it.type }.take(4)
    }

    private fun isFourK(s: Server): Boolean =
        s.type.contains("4k", ignoreCase = true) ||
            s.label.contains("4k", ignoreCase = true) ||
            s.label.contains("2160", ignoreCase = true)

    private fun flavourOf(s: Server): String? {
        PlayStats.lang(s.label)?.let { return it }
        val t = s.type.lowercase()
        return when {
            t.endsWith("tm") || "_tm" in t || "-tm" in t || "thuyetminh" in t -> "tm"
            t.endsWith("lt") || "_lt" in t || "-lt" in t || "longtieng" in t -> "lt"
            t.endsWith("vs") || "_vs" in t || "-vs" in t || "vietsub" in t -> "vs"
            else -> null
        }
    }

    private fun pickBestFlavour(list: List<Server>, targetFlavour: String?): Server? {
        if (list.isEmpty()) return null
        if (targetFlavour != null) {
            list.firstOrNull { flavourOf(it) == targetFlavour }?.let { return it }
        }
        return list.firstOrNull()
    }

    /** Tải sẵn song song `Site.video` cho các server ứng viên rồi đi tiếp 1 bước (HLS hoặc HTML iframe nhúng). */
    fun prefetchForSource(src: EpisodeSource, excludeType: String? = null) {
        val targets = candidateServers(src)
        if (targets.isEmpty()) return
        val now = System.currentTimeMillis()
        // AppPools.prefetch dùng LifoQueue: đẩy các server phụ trước, server chính (targets[0]) đẩy sau cùng để đứng đầu hàng đợi.
        for (server in targets.asReversed()) {
            if (excludeType != null && server.type == excludeType) continue
            val key = videoKey(src.epUrl, server.type)
            val cached = videos[key]
            if (cached != null && now - cached.at <= TTL_MS) {
                // Nếu Video còn hạn nhưng HTML nhúng 20s đã hết hạn thì làm ấm lại HTML nhúng ở nền
                val v = cached.value
                if (!v.file && !isHlsVideo(v)) {
                    prefetchEmbedHtml(v.url, src.epUrl)
                }
                continue
            }
            if (inFlightVideo.containsKey(key)) continue

            val task = FutureTask<Video?> {
                try {
                    if (isStaleEpisode(src.epUrl)) return@FutureTask null
                    val v = Site.video(src, server)
                    val t = System.currentTimeMillis()
                    prune(videos, t, TTL_MS)
                    videos[key] = Entry(v, t)
                    if (!isStaleEpisode(src.epUrl)) prefetchDownstream(v, src.epUrl)
                    v
                } catch (_: Throwable) {
                    null
                } finally {
                    inFlightVideo.remove(key)
                }
            }
            if (inFlightVideo.putIfAbsent(key, task) == null) {
                AppPools.prefetch.execute(task)
            }
        }
    }

    private fun isHlsVideo(v: Video): Boolean =
        v.hls || v.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    private fun prefetchDownstream(v: Video, epUrl: String) {
        if (v.url.isBlank() || v.file) return
        if (isHlsVideo(v)) {
            onHlsVideoPrefetched?.let { hook ->
                AppPools.prefetch.execute { runCatching { hook(v, epUrl) } }
            }
            if (AppProxy.dohActive) {
                Site.hostOf(v.url)?.let { host ->
                    AppPools.warm.execute { runCatching { Doh.resolveAll(host) } }
                }
            }
        } else {
            prefetchEmbedHtml(v.url, epUrl)
        }
    }

    /**
     * Tải trước tài liệu HTML của iframe trình phát (TTL tối đa 20 giây cho `data-time`/`data-nonce` của `streamfree.vip`).
     * Tuyệt đối KHÔNG chạm `CookieManager.getInstance()` ở luồng nền để tránh ép nạp Chromium sớm.
     */
    fun prefetchEmbedHtml(embedUrl: String, epUrl: String) {
        if (embedUrl.isBlank() || !embedUrl.startsWith("http", ignoreCase = true) || WebFetch.needs(embedUrl)) return
        val now = System.currentTimeMillis()
        embeds[embedUrl]?.let { if (now - it.at <= EMBED_TTL_MS) return }
        if (inFlightEmbed.containsKey(embedUrl)) return

        val task = FutureTask<PrefetchedEmbed?> {
            try {
                if (isStaleEpisode(epUrl)) return@FutureTask null
                fetchEmbedHtml(embedUrl, epUrl)
            } catch (_: Throwable) {
                null
            } finally {
                inFlightEmbed.remove(embedUrl)
            }
        }
        if (inFlightEmbed.putIfAbsent(embedUrl, task) == null) {
            // Luôn đẩy sang luồng nền riêng (không chạy đồng bộ bên trong inFlightVideo) để takeVideo() trả ngay embedUrl
            // cho WebView dựng khung song song trong lúc HTML nhúng đang tải.
            AppPools.prefetch.execute(task)
        }
    }

    private fun fetchEmbedHtml(embedUrl: String, epUrl: String): PrefetchedEmbed? {
        if (WebFetch.needs(embedUrl)) return null
        val c = Http.open(
            embedUrl,
            mapOf(
                "Referer" to epUrl,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            ),
        )
        var cleanRead = false
        try {
            val code = c.responseCode
            val cfMitigated = c.getHeaderField("cf-mitigated")
            if ((code == 403 || code == 503) && cfMitigated?.trim().equals("challenge", ignoreCase = true)) {
                Http.drainQuietly(c)
                cleanRead = true
                WebFetch.remember(WebFetch.hostOf(c.url.toString()).ifEmpty { WebFetch.hostOf(embedUrl) })
                return null
            }
            val type = c.contentType ?: "text/html"
            val mime = type.substringBefore(';').trim().ifEmpty { "text/html" }
            val charset = Http.charsetOf(type)
            val bytes = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
            cleanRead = true
            if (!mime.contains("html", ignoreCase = true)) return null

            val setCookies = ArrayList<String>()
            var idx = 0
            while (true) {
                val k = c.getHeaderFieldKey(idx)
                val v = c.getHeaderField(idx)
                if (k == null && v == null) break
                if (k != null && v != null && k.equals("Set-Cookie", ignoreCase = true)) {
                    setCookies.add(v)
                }
                idx++
            }
            val outHeaders = HashMap<String, String>()
            for ((k, values) in c.headerFields) {
                if (k == null || values.isNullOrEmpty()) continue
                if (k.equals("Set-Cookie", ignoreCase = true)) {
                    if (setCookies.isEmpty()) setCookies.addAll(values.filterNotNull())
                    continue
                }
                if (k.lowercase() in EMBED_DROP_HEADERS || k.startsWith("X-Android", ignoreCase = true)) continue
                outHeaders[k] = values.joinToString(", ")
            }

            val html = bytes.toString(charset)
            val status = if (code in 100..299 || code in 400..599) code else 200
            val reason = c.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
            val finalUrl = c.url.toString().ifEmpty { embedUrl }
            val prefetched = PrefetchedEmbed(
                url = embedUrl,
                finalUrl = finalUrl,
                mime = mime,
                charset = charset.name(),
                status = status,
                reason = reason,
                headers = outHeaders,
                setCookies = setCookies,
                html = html,
            )
            val t = System.currentTimeMillis()
            prune(embeds, t, EMBED_TTL_MS)
            embeds[embedUrl] = Entry(prefetched, t)
            prewarmEmbedHosts(html, finalUrl.ifEmpty { embedUrl })
            return prefetched
        } finally {
            if (!cleanRead) runCatching { c.disconnect() }
        }
    }

    private fun prewarmEmbedHosts(html: String, embedUrl: String) {
        if (!AppProxy.dohActive) return
        val embedHost = rawHostOf(embedUrl)
        val hosts = LinkedHashSet<String>()
        fun collect(regex: Regex) {
            for (m in regex.findAll(html)) {
                if (hosts.size >= MAX_EXTERNAL_HOSTS) break
                val full = normalizeRefUrl(m.groupValues[1], embedUrl) ?: continue
                val h = rawHostOf(full)
                if (h.isEmpty() || h == embedHost || AdBlock.isAd(h)) continue
                hosts += h
            }
        }
        collect(SCRIPT_SRC_RE)
        if (hosts.size < MAX_EXTERNAL_HOSTS) collect(LINK_HREF_RE)
        if (embedUrl.contains("streamfree", ignoreCase = true)) {
            for (h in streamfreeCdnHosts(embedUrl)) hosts += h
        }
        for (h in hosts) {
            AppPools.warm.execute { runCatching { Doh.resolveAll(h) } }
        }
    }

    private fun streamfreeCdnHosts(embedUrl: String): List<String> = when {
        "/embed/v/" in embedUrl.lowercase() -> listOf(
            STREAMFREE_CDN_2B,
            STREAMFREE_CDN_2,
            STREAMFREE_CDN_1,
            STREAMFREE_CDN_1B,
        )
        else -> listOf(
            STREAMFREE_TIKTOK_1,
            STREAMFREE_TIKTOK_2,
            STREAMFREE_CDN_1,
            STREAMFREE_CDN_1B,
            STREAMFREE_CDN_2,
        )
    }

    /** Chèn `<link rel="preconnect" href="..." crossorigin>` ngay sau `<head...>` cho các script CDN ngoài & CDN streamfree. */
    fun injectPreconnects(html: String, embedUrl: String): String {
        val embedHost = rawHostOf(embedUrl)
        val existing = HashSet<String>()
        for (m in EXISTING_PRECONNECT_RE.findAll(html)) {
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val full = normalizeRefUrl(raw, embedUrl) ?: raw
            Site.originOf(full)?.lowercase()?.let { existing += it }
            existing += raw.trim().trimEnd('/').lowercase()
        }

        val origins = LinkedHashSet<String>()
        for (m in SCRIPT_SRC_RE.findAll(html)) {
            if (origins.size >= MAX_EXTERNAL_HOSTS) break
            val full = normalizeRefUrl(m.groupValues[1], embedUrl) ?: continue
            val h = rawHostOf(full)
            if (h.isEmpty() || h == embedHost || AdBlock.isAd(h)) continue
            val origin = Site.originOf(full) ?: continue
            if (origin.lowercase() !in existing) origins += origin
        }
        if (embedUrl.contains("streamfree", ignoreCase = true)) {
            for (h in streamfreeCdnHosts(embedUrl)) {
                val origin = "https://$h"
                if (origin.lowercase() !in existing) origins += origin
            }
        }
        if (origins.isEmpty()) return html

        val tags = origins.joinToString("") { """<link rel="preconnect" href="$it" crossorigin>""" }
        val at = (HEAD_OPEN_RE.find(html) ?: HTML_OPEN_RE.find(html))?.range?.last?.plus(1) ?: 0
        return html.substring(0, at) + tags + html.substring(at)
    }

    private fun normalizeRefUrl(raw: String, baseUrl: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            val scheme = runCatching { URL(baseUrl).protocol }.getOrDefault("https").ifEmpty { "https" }
            return "$scheme:$trimmed"
        }
        return null
    }

    private fun rawHostOf(url: String): String = try {
        URL(url).host?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }

    /** Tải sẵn tập tiếp tục xem khi người xem trỏ vào thẻ «Xem tiếp» trên màn chính. */
    fun prefetchResume(filmUrl: String, epUrl: String) {
        if (filmUrl.isBlank() || epUrl.isBlank()) return
        val resumeKey = "$filmUrl|$epUrl"
        if (!inFlightResume.add(resumeKey)) return
        AppPools.prefetch.execute {
            try {
                val d = Site.cachedDetail(filmUrl) ?: Site.detail(filmUrl)
                val g = d.groupOf(epUrl) ?: d.groups.firstOrNull() ?: return@execute
                val i = g.episodes.indexOfFirst { it.url == epUrl }.coerceAtLeast(0)
                val finished = runCatching { Prefs.finished(epUrl) }.getOrDefault(false)
                val targetIdx = if (finished && i + 1 < g.episodes.size) i + 1 else i
                val ep = g.episodes.getOrNull(targetIdx) ?: return@execute
                prefetch(d, g, ep)
            } catch (_: Throwable) {
                // Bỏ qua lỗi mạng ngầm khi prefetch
            } finally {
                inFlightResume.remove(resumeKey)
            }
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

    /** Lấy HTML nhúng đã tải sẵn trong vòng 20 giây (hoặc chờ lượt prefetch đang chạy dở); quá hạn trả null. */
    fun takeEmbedHtml(embedUrl: String, waitInFlightMs: Long = 1_200): PrefetchedEmbed? {
        if (embedUrl.isBlank()) return null
        val now = System.currentTimeMillis()
        embeds.remove(embedUrl)?.takeIf { now - it.at <= EMBED_TTL_MS }?.let { return it.value }
        val pending = inFlightEmbed[embedUrl] ?: return null
        val got = runCatching { pending.get(waitInFlightMs, TimeUnit.MILLISECONDS) }.getOrNull()
        val entry = embeds.remove(embedUrl)
        if (entry != null) {
            return entry.takeIf { System.currentTimeMillis() - it.at <= EMBED_TTL_MS }?.value
        }
        return got
    }

    /** Lưu thủ công vào cache (dùng cho unit test). */
    internal fun putForTest(epUrl: String, src: EpisodeSource, video: Pair<String?, Video>? = null, at: Long = System.currentTimeMillis()) {
        sources[epUrl] = Entry(src, at)
        video?.let { (type, v) -> videos[videoKey(epUrl, type)] = Entry(v, at) }
    }

    internal fun putEmbedForTest(embedUrl: String, embed: PrefetchedEmbed, at: Long = System.currentTimeMillis()) {
        embeds[embedUrl] = Entry(embed, at)
    }

    fun clear() {
        latestEpUrl = null
        sources.clear()
        videos.clear()
        embeds.clear()
        inFlightSource.clear()
        inFlightVideo.clear()
        inFlightEmbed.clear()
        inFlightResume.clear()
    }
}
