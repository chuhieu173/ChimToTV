package vn.chimto.tv

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future

/**
 * Trang phim dựng bằng React (trang trắng + JS, vd mephim.ddns.net) có API JSON riêng ở /api/movies/… (nguồn KKPhim,
 * định dạng của phimapi.com). Không đọc HTML: danh sách, chi tiết, tập và link video (.m3u8 — app tự phát, bỏ quảng cáo;
 * hoặc trình phát nhúng của KKPhim) đều lấy từ API.
 *
 * Địa chỉ trong app theo đường dẫn của chính trang (mở web vẫn đúng chỗ): phim = /phim/<slug>, tập =
 * /phim/<slug>/<tập>?sv=<số thứ tự bản> (Vietsub / Thuyết Minh cùng tên tập nên phải ghi bản). Danh sách = địa chỉ API.
 */
object ApiSite {
    /**
     * Trang KKPhim (www.kkphim.com, từ 2.6): không có API /api/movies riêng — mọi dữ liệu gọi thẳng API công khai
     * phimapi.com (cùng định dạng, qua fallback). Địa chỉ phim / tập trong app vẫn theo tên miền kkphim.com.
     */
    const val KK_HOST = "kkphim.com"

    /**
     * VSMOV (vsmov.com, từ 2.7): API riêng cùng định dạng KKPhim nhưng khác đường dẫn (/api/danh-sach/…, /api/phim/…,
     * /api/tim-kiem). Tập chỉ có trình phát nhúng; app đọc luồng HLS trong trang trình phát (link có chữ ký) để tự phát.
     */
    const val VS_HOST = "vsmov.com"

    /** Trang đã biết là kiểu này (có sẵn + trang dò thấy lúc chạy, xem probe). NguonC / k-20 / dexter.pw có định dạng riêng. */
    private val known = ConcurrentHashMap.newKeySet<String>().apply {
        add("mephim.ddns.net"); add(KK_HOST); add(VS_HOST); add(NguonC.HOST); add(Stremio.HOST); add(Dexter.HOST)
    }
    private val notApi = ConcurrentHashMap.newKeySet<String>()
    private const val CDN = "https://phimimg.com"
    private const val DETAIL_TTL_MS = 5 * 60_000L
    private const val DETAIL_CACHE_MAX = 20

    private val WS_RE = Regex("\\s+")
    private val NUM_RE = Regex("""\d+(\.\d+)?""")
    private val TAP_ZERO_RE = Regex("""^(Tập\s*)0+(\d)""", RegexOption.IGNORE_CASE)
    private val SV_RE = Regex("""[?&]sv=(\d+)""")
    private val PAGE_RE = Regex("""([?&]page=)\d+""")
    private val SIGNED_MASTER_RE = Regex("""signedMasterUrl\s*:\s*"(https?://[^"]+)"""")
    private val BASE_URL_RE = Regex("""baseUrl\s*=\s*"(https?://[^"]+)"""")
    private val VIDEO_HASH_RE = Regex("""videoHash\s*=\s*"([0-9a-zA-Z-]+)"""")

    /** 5-min LRU cache of raw film detail JSON so [source] hits RAM in 0ms right after [detail]. */
    private val detailJsonCache = object : LinkedHashMap<String, Pair<Long, JSONObject>>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?) = size > DETAIL_CACHE_MAX
    }

    /** Overridable in unit tests to verify single-parse / zero-network-call cache hits. */
    internal var fetcher: (String) -> String = { u -> Http.get(u, mapOf("Accept" to "application/json")).body }

    internal fun clearDetailCache() {
        synchronized(detailJsonCache) { detailJsonCache.clear() }
    }

    internal fun clearMemoryCache() {
        clearDetailCache()
    }

    /** Menu cố định (API không có danh sách mục): hoạt hình Trung Quốc lên đầu như các trang khác của app. */
    private val MENU = listOf(
        "Hoạt hình Trung Quốc" to "category/hoat-hinh?country=trung-quoc",
        "Hoạt hình" to "category/hoat-hinh",
        "Phim bộ" to "category/phim-bo",
        "Phim lẻ" to "category/phim-le",
        "TV Shows" to "category/tv-shows",
        "Phim thuyết minh" to "category/phim-thuyet-minh",
        "Phim lồng tiếng" to "category/phim-long-tieng",
        "Phim Trung Quốc" to "quoc-gia/trung-quoc",
        "Phim Hàn Quốc" to "quoc-gia/han-quoc",
        "Phim Âu Mỹ" to "quoc-gia/au-my",
        "Phim Nhật Bản" to "quoc-gia/nhat-ban",
        "Phim Thái Lan" to "quoc-gia/thai-lan",
    )

    /** Thể loại / quốc gia cho mục "Thể loại…" / "Quốc gia…" (slug theo KKPhim). */
    private val GENRES = listOf(
        "Hành Động" to "hanh-dong", "Cổ Trang" to "co-trang", "Viễn Tưởng" to "vien-tuong", "Kinh Dị" to "kinh-di",
        "Tình Cảm" to "tinh-cam", "Hài Hước" to "hai-huoc", "Võ Thuật" to "vo-thuat", "Tâm Lý" to "tam-ly",
        "Phiêu Lưu" to "phieu-luu", "Hình Sự" to "hinh-su", "Chiến Tranh" to "chien-tranh", "Thần Thoại" to "than-thoai",
        "Bí Ẩn" to "bi-an", "Học Đường" to "hoc-duong", "Gia Đình" to "gia-dinh", "Thể Thao" to "the-thao",
        "Âm Nhạc" to "am-nhac", "Chính Kịch" to "chinh-kich", "Khoa Học" to "khoa-hoc", "Tài Liệu" to "tai-lieu",
        "Lịch Sử" to "lich-su", "Kinh Điển" to "kinh-dien", "Phim 18+" to "phim-18",
    )
    private val COUNTRIES = listOf(
        "Trung Quốc" to "trung-quoc", "Hàn Quốc" to "han-quoc", "Nhật Bản" to "nhat-ban", "Âu Mỹ" to "au-my",
        "Thái Lan" to "thai-lan", "Đài Loan" to "dai-loan", "Hồng Kông" to "hong-kong", "Ấn Độ" to "an-do",
        "Việt Nam" to "viet-nam", "Anh" to "anh", "Pháp" to "phap", "Canada" to "canada", "Philippines" to "philippines",
        "Indonesia" to "indonesia", "Malaysia" to "malaysia", "Nga" to "nga", "Đức" to "duc", "Tây Ban Nha" to "tay-ban-nha",
        "Thổ Nhĩ Kỳ" to "tho-nhi-ky", "Úc" to "uc", "Quốc Gia Khác" to "quoc-gia-khac",
    )
    private const val LIMIT = 24

    /** Thể loại / quốc gia (tên, slug KKPhim) — chọn cho hàng tự thêm của trang chủ tổng hợp. */
    val genreList: List<Pair<String, String>> get() = GENRES.filter { it.second != "phim-18" }
    val countryList: List<Pair<String, String>> get() = COUNTRIES

    /** Trang KKPhim (gọi thẳng phimapi.com) thêm vài mục theo các danh sách riêng của KKPhim. */
    private val KK_MENU = MENU.take(1) + listOf(
        "Hoạt hình Trung Quốc thuyết minh" to "category/hoat-hinh?country=trung-quoc&sort_lang=thuyet-minh",
    ) + MENU.drop(1) + listOf("Phim chiếu rạp" to "category/phim-chieu-rap")

    fun isKnown(url: String) = Site.hostOf(url)?.let { it in known } == true

    fun isKk(url: String) = Site.hostOf(url) == KK_HOST

    fun isVs(url: String) = Site.hostOf(url) == VS_HOST

    /** Menu VSMOV: lọc hoạt hình theo nước có trên /api/the-loai/…?country=. */
    private val VS_MENU = listOf(
        "Hoạt hình Trung Quốc" to "the-loai/hoat-hinh?country=trung-quoc",
        "Hoạt hình" to "the-loai/hoat-hinh",
        "Phim bộ" to "danh-sach/phim-bo",
        "Phim lẻ" to "danh-sach/phim-le",
        "Phim nhóm sub VSMOV" to "danh-sach/subteam",
        "Phim Trung Quốc" to "quoc-gia/trung-quoc",
        "Phim Hàn Quốc" to "quoc-gia/han-quoc",
        "Phim Âu Mỹ" to "quoc-gia/au-my",
        "Phim Nhật Bản" to "quoc-gia/nhat-ban",
        "Phim Thái Lan" to "quoc-gia/thai-lan",
    )
    private val VS_GENRES = listOf(
        "Hành Động" to "hanh-dong", "Cổ Trang" to "co-trang", "Kiếm Hiệp" to "kiem-hiep", "Tiên Hiệp" to "tien-hiep",
        "Võ Thuật" to "vo-thuat", "Viễn Tưởng" to "vien-tuong", "Giả Tưởng" to "gia-tuong", "Kinh Dị" to "kinh-di",
        "Lãng Mạn" to "lang-man", "Hài" to "hai", "Chính Kịch" to "chinh-kich", "Phiêu Lưu" to "phieu-luu",
        "Hình Sự" to "hinh-su", "Tội Phạm" to "toi-pham", "Chiến Tranh" to "chien-tranh", "Bí Ẩn" to "bi-an",
        "Học Đường" to "hoc-duong", "Gia Đình" to "gia-dinh", "Thiếu Nhi" to "thieu-nhi", "Thanh Xuân" to "thanh-xuan",
        "Thương Trường" to "thuong-truong", "Xã Hội Đen" to "xa-hoi-den", "Truyền Hình Thực Tế" to "truyen-hinh-thuc-te",
        "Phim Nhạc" to "phim-nhac",
    )
    private val VS_COUNTRIES = listOf(
        "Trung Quốc" to "trung-quoc", "Hàn Quốc" to "han-quoc", "Nhật Bản" to "nhat-ban", "Âu Mỹ" to "au-my", "Mỹ" to "my",
        "Thái Lan" to "thai-lan", "Đài Loan" to "dai-loan", "Hồng Kông" to "hong-kong", "Ấn Độ" to "an-do",
        "Việt Nam" to "viet-nam", "Anh" to "anh", "Pháp" to "phap", "Canada" to "canada", "Úc" to "uc", "Đức" to "duc",
        "Tây Ban Nha" to "tay-ban-nha", "Thổ Nhĩ Kỳ" to "tho-nhi-ky", "Philippines" to "philippines", "Indonesia" to "indonesia",
    )

    /** Địa chỉ API của VSMOV: "danh-sach/phim-bo" → https://vsmov.com/api/danh-sach/phim-bo?page=1. */
    private fun vsApi(origin: String, path: String, page: Int): String {
        val (p, q) = path.split('?', limit = 2).let { it[0] to it.getOrNull(1) }
        return "$origin/api/$p?" + (q?.let { "$it&" } ?: "") + "page=$page"
    }

    /**
     * Trang chưa biết (người dùng vừa thêm) mà HTML là trang trắng của ứng dụng JS: thử API (một lần mỗi trang) —
     * trả về true nếu là kiểu trang này.
     */
    fun probe(base: String): Boolean {
        val host = Site.hostOf(base) ?: return false
        if (host in known) return true
        if (host in notApi) return false
        val ok = runCatching { getJson("${origin(base)}/api/movies/newest?page=1&limit=1").optJSONArray("items") != null }
            .getOrDefault(false)
        (if (ok) known else notApi) += host
        return ok
    }

    // ---- Trang chủ / danh sách ----

    /** Trang chủ: các khối tải song song (TV mạng chậm đỡ chờ); khối nào lỗi thì bỏ. */
    fun home(base: String): Home {
        if (NguonC.isSite(base)) return NguonC.home(base)
        if (Stremio.isSite(base)) return Stremio.home(base)
        if (Dexter.isSite(base)) return Dexter.home(base)
        val o = origin(base)
        val kk = isKk(base)
        val vs = isVs(base)
        val blocks = if (vs) {
            listOf(
                "Hoạt hình Trung Quốc" to vsApi(o, "the-loai/hoat-hinh?country=trung-quoc", 1),
                "Phim mới cập nhật" to newestUrl(o),
                "Phim bộ mới" to vsApi(o, "danh-sach/phim-bo", 1),
                "Phim lẻ mới" to vsApi(o, "danh-sach/phim-le", 1),
                "Phim nhóm sub VSMOV" to vsApi(o, "danh-sach/subteam", 1),
            )
        } else if (kk) {
            // KKPhim không có khối thịnh hành / song ngữ: thêm hoạt hình thuyết minh, phim bộ, phim lẻ mới
            listOf(
                "Hoạt hình Trung Quốc mới cập nhật" to api(o, "category/hoat-hinh?country=trung-quoc", 1),
                "Hoạt hình Trung Quốc thuyết minh" to api(o, "category/hoat-hinh?country=trung-quoc&sort_lang=thuyet-minh", 1),
                "Phim mới cập nhật" to newestUrl(o),
                "Phim bộ mới" to api(o, "category/phim-bo", 1),
                "Phim lẻ mới" to api(o, "category/phim-le", 1),
            )
        } else {
            listOf(
                "Hoạt hình Trung Quốc mới cập nhật" to api(o, "category/hoat-hinh?country=trung-quoc", 1),
                "Phim mới cập nhật" to newestUrl(o),
                "Thịnh hành" to "$o/api/movies/trending",
                "Song ngữ / Thuyết minh" to "$o/api/movies/song-ngu",
            )
        }
        val sections = sections(blocks) { parseItems(getJson(it), o) }
        return Home(sections, menu(base), null)
    }

    /** Mục menu của trang (cố định — không cần tải trang chủ; trang chủ tổng hợp dùng). */
    fun menu(base: String): List<Category> {
        if (NguonC.isSite(base)) return NguonC.menu(base)
        if (Stremio.isSite(base)) return Stremio.menu(base)
        if (Dexter.isSite(base)) return Dexter.menu(base)
        val o = origin(base)
        return if (isVs(base)) {
            VS_MENU.map { (t, p) -> Category(t, vsApi(o, p, 1)) }
        } else {
            (if (isKk(base)) KK_MENU else MENU).map { (t, p) -> Category(t, api(o, p, 1)) }
        }
    }

    /** Tên thể loại theo slug ("vo-thuat" → "võ thuật") — tiêu đề hàng gợi ý của trang chủ tổng hợp. */
    fun genreName(slug: String): String =
        (GENRES + VS_GENRES).firstOrNull { it.second == slug }?.first?.lowercase() ?: slug.replace('-', ' ')

    /** Tên nước theo slug ("trung-quoc" → "Trung Quốc"). */
    fun countryName(slug: String): String =
        (COUNTRIES + VS_COUNTRIES).firstOrNull { it.second == slug }?.first ?: slug.replace('-', ' ')

    /** Nội dung JSON của một API (KKPhim: gọi thẳng phimapi.com; trang lỗi thì phimapi.com) — trang chủ tổng hợp dùng. */
    fun json(url: String): String = get(url)

    /** Các khối trang chủ tải song song trên AppPools.net; khối nào lỗi / rỗng thì bỏ, lỗi hết thì báo lỗi. */
    fun sections(blocks: List<Pair<String, String>>, load: (String) -> List<Film>): List<Section> {
        val found = arrayOfNulls<Section>(blocks.size)
        val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val futures: List<Future<*>> = blocks.mapIndexed { i, (title, url) ->
            AppPools.net.submit(Callable {
                runCatching { load(url) }
                    .onSuccess { if (it.isNotEmpty()) found[i] = Section(title, it) }
                    .onFailure { error.compareAndSet(null, it) }
            })
        }
        futures.forEach { runCatching { it.get() } }
        val sections = found.filterNotNull()
        val err = error.get()
        if (sections.isEmpty()) throw (err as? IOException ?: IOException("Không tải được danh sách phim", err))
        return sections
    }

    fun list(url: String): FilmPage = when {
        NguonC.isSite(url) -> NguonC.list(url)
        Stremio.isSite(url) -> Stremio.list(url)
        Dexter.isSite(url) -> Dexter.list(url)
        else -> parseList(getJson(url), url)
    }

    /** Danh sách có phân trang (data.params.pagination; VSMOV: pagination ở gốc) → trang sau = page + 1. */
    fun parseList(body: String, url: String): FilmPage = parseList(JSONObject(body), url)

    fun parseList(root: JSONObject, url: String): FilmPage {
        val o = origin(url)
        val films = parseItems(root, o)
        val p = (root.optJSONObject("data") ?: root).optJSONObject("params")?.optJSONObject("pagination")
            ?: root.optJSONObject("pagination")
        val page = p?.optInt("currentPage") ?: 0
        val pages = p?.optInt("totalPages") ?: 0
        val next = if (films.isNotEmpty() && page in 1 until pages) withPage(url, page + 1) else null
        return FilmPage(films, next)
    }

    /** Phim mới cập nhật (đo nhanh trang trong Cài đặt). */
    fun newestUrl(base: String) = when {
        NguonC.isSite(base) -> NguonC.newestUrl(base)
        Stremio.isSite(base) -> Stremio.newestUrl(base)
        Dexter.isSite(base) -> Dexter.newestUrl(base)
        isVs(base) -> "${origin(base)}/api/danh-sach/phim-moi-cap-nhat?page=1"
        else -> "${origin(base)}/api/movies/newest?page=1&limit=$LIMIT"
    }

    fun searchUrl(base: String, query: String): String {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return when {
            NguonC.isSite(base) -> NguonC.searchUrl(base, query)
            Stremio.isSite(base) -> Stremio.searchUrl(base, query)
            Dexter.isSite(base) -> Dexter.searchUrl(base, query)
            isVs(base) -> "${origin(base)}/api/tim-kiem?keyword=$q&page=1&limit=$LIMIT"
            else -> "${origin(base)}/api/movies/search?keyword=$q&page=1&limit=$LIMIT"
        }
    }

    fun filters(base: String): Pair<List<Category>, List<Category>> {
        if (NguonC.isSite(base)) return NguonC.filters(base)
        if (Stremio.isSite(base)) return Stremio.filters(base)
        if (Dexter.isSite(base)) return Dexter.filters(base)
        val o = origin(base)
        if (isVs(base)) {
            return VS_GENRES.map { (n, s) -> Category(n, vsApi(o, "the-loai/$s", 1)) } to
                VS_COUNTRIES.map { (n, s) -> Category(n, vsApi(o, "quoc-gia/$s", 1)) }
        }
        return GENRES.map { (n, s) -> Category(n, api(o, "the-loai/$s", 1)) } to
            COUNTRIES.map { (n, s) -> Category(n, api(o, "quoc-gia/$s", 1)) }
    }

    /** Phim trong một phản hồi danh sách (items ở gốc hoặc trong data). */
    fun parseItems(body: String, origin: String): List<Film> = parseItems(JSONObject(body), origin)

    fun parseItems(root: JSONObject, origin: String): List<Film> {
        val data = root.optJSONObject("data") ?: root
        val cdn = str(data, "APP_DOMAIN_CDN_IMAGE").ifEmpty { str(root, "cdnDomain") }.ifEmpty { CDN }
        val items = data.optJSONArray("items") ?: return emptyList()
        return objects(items).mapNotNull { film(it, origin, cdn) }.distinctBy { it.url }
    }

    private fun film(o: JSONObject, origin: String, cdn: String): Film? {
        val slug = str(o, "slug").ifEmpty { return null }
        val name = str(o, "name").ifEmpty { return null }
        val poster = image(str(o, "poster_url").ifEmpty { str(o, "thumb_url") }, str(o, "cdnDomain").ifEmpty { cdn })
        return Film("$origin/phim/$slug", name, poster, NextSite.badge(str(o, "episode_current")), Imdb.of(o.optJSONObject("imdb")))
    }

    // ---- Chi tiết phim ----

    private fun cachedDetailJson(film: String): JSONObject? {
        val now = System.currentTimeMillis()
        return synchronized(detailJsonCache) {
            detailJsonCache[film]?.takeIf { now - it.first < DETAIL_TTL_MS }?.second
        }
    }

    private fun fetchDetailJson(film: String): JSONObject {
        val root = getJson(detailApi(film))
        synchronized(detailJsonCache) { detailJsonCache[film] = System.currentTimeMillis() to root }
        return root
    }

    fun detail(url: String): FilmDetail = when {
        NguonC.isSite(url) -> NguonC.detail(url)
        Stremio.isSite(url) -> Stremio.detail(url)
        Dexter.isSite(url) -> Dexter.detail(url)
        else -> {
            val film = filmUrl(url)
            parseDetail(fetchDetailJson(film), film)
        }
    }

    fun parseDetail(body: String, url: String): FilmDetail = parseDetail(JSONObject(body), url)

    fun parseDetail(root: JSONObject, url: String): FilmDetail {
        val m = root.optJSONObject("movie") ?: throw IOException("Không đọc được thông tin phim")
        val desc = str(m, "content").takeIf { it.isNotEmpty() }?.let { Jsoup.parse(it).text().trim() }?.ifEmpty { null }
        val info = listOf(
            str(m, "episode_current"),
            str(m, "time"),
            str(m, "lang"),
            names(m.optJSONArray("country")),
            m.opt("year")?.toString()?.takeIf { it.isNotEmpty() && it != "0" && it != "null" }.orEmpty(),
            Imdb.of(m.optJSONObject("imdb"))?.detail.orEmpty(),
            names(m.optJSONArray("category")),
        ).filter { it.isNotEmpty() }.joinToString("  •  ").ifEmpty { null }
        val groups = objects(root.optJSONArray("episodes")).mapIndexedNotNull { i, s ->
            val eps = objects(s.optJSONArray("server_data")).mapNotNull { e ->
                val slug = str(e, "slug").ifEmpty { return@mapNotNull null }
                if (str(e, "link_m3u8").isEmpty() && str(e, "link_embed").isEmpty()) return@mapNotNull null
                Episode(title(str(e, "name").ifEmpty { slug }), "$url/$slug?sv=$i")
            }.distinctBy { it.url }
            val name = str(s, "server_name").replace(WS_RE, " ") // VSMOV: "Vietsub\r\n      #1"
            if (eps.isEmpty()) null else EpisodeGroup(name.ifEmpty { "Bản ${i + 1}" }, eps)
        }
        return FilmDetail(
            url, str(m, "name").ifEmpty { url }, str(m, "origin_name").ifEmpty { null },
            image(str(m, "poster_url").ifEmpty { str(m, "thumb_url") }, CDN), desc, info, groups,
        )
    }

    /** "Tập 01" → "Tập 1", "164" → "Tập 164" (VSMOV ghi số trần); "Full" giữ nguyên. */
    fun title(name: String): String {
        val n = name.trim()
        if (NUM_RE.matches(n)) return "Tập " + n.trimStart('0').ifEmpty { "0" }
        return TAP_ZERO_RE.replace(n) { it.groupValues[1] + it.groupValues[2] }
    }

    // ---- Tập phim ----

    /**
     * Hai server cho mỗi tập: luồng HLS (app tự phát, bỏ quảng cáo chèn giữa phim) và trình phát nhúng của KKPhim (dự
     * phòng). Đọc thẳng từ detailJsonCache (0ms) nếu vừa mở chi tiết phim.
     */
    fun source(epUrl: String): EpisodeSource {
        if (NguonC.isSite(epUrl)) return NguonC.source(epUrl)
        if (Stremio.isSite(epUrl)) return Stremio.source(epUrl)
        if (Dexter.isSite(epUrl)) return Dexter.source(epUrl)
        val film = filmUrl(epUrl)
        val root = cachedDetailJson(film) ?: fetchDetailJson(film)
        val sv = SV_RE.find(epUrl)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val tap = URI(epUrl).path.trimEnd('/').substringAfterLast('/')
        val servers = objects(root.optJSONArray("episodes"))
        val e = (listOfNotNull(servers.getOrNull(sv)) + servers).firstNotNullOfOrNull { s ->
            objects(s.optJSONArray("server_data")).firstOrNull { str(it, "slug") == tap }
        } ?: throw IOException("Không tìm thấy tập này trên trang")
        val links = LinkedHashMap<String, Video>()
        val embed = str(e, "link_embed").takeIf { it.startsWith("http") }
        val vs = isVs(epUrl)
        (str(e, "link_m3u8").takeIf { it.startsWith("http") } ?: embed?.takeIf { vs }?.let(::vsHls))
            ?.let { links["m3u8"] = Video(it) }
        embed?.let { links["embed"] = Video(it) }
        if (links.isEmpty()) throw IOException("Tập này chưa có video")
        val list = links.keys.map {
            when {
                it == "embed" -> Server(if (vs) "Trình phát VSMOV" else "Trình phát KKPhim", it)
                vs -> Server("HLS", it)
                else -> Server("HLS (bỏ quảng cáo)", it)
            }
        }
        return EpisodeSource(epUrl, list, "", tap, sv.toString(), null, null, false, links, next = true)
    }

    /**
     * Luồng HLS trong trang trình phát VSMOV (vN.streamvsmov.com/video/<mã>): link có chữ ký (signedMasterUrl, hết hạn sau
     * khoảng một giờ) hoặc /stream/<mã>/master.m3u8 khi máy chủ đó không ký. Đoạn video ngụy trang ảnh PNG — hls.html cắt
     * phần ảnh. Không đọc được thì null (vẫn còn trình phát nhúng).
     */
    private fun vsHls(embed: String): String? {
        val body = runCatching { Http.get(embed, mapOf("Referer" to "https://vsmov.com/")).body }.getOrNull() ?: return null
        return vsHlsFrom(body)
    }

    fun vsHlsFrom(page: String): String? {
        SIGNED_MASTER_RE.find(page)?.let { return it.groupValues[1] }
        val base = BASE_URL_RE.find(page)?.groupValues?.get(1) ?: return null
        val hash = VIDEO_HASH_RE.find(page)?.groupValues?.get(1) ?: return null
        return "$base/stream/$hash/master.m3u8"
    }

    // ---- Tiện ích ----

    /** Địa chỉ phim từ địa chỉ phim / tập: ".../phim/tien-nghich/tap-01?sv=1" → ".../phim/tien-nghich". */
    fun filmUrl(url: String): String {
        val u = URI(url)
        val parts = u.path.trim('/').split('/')
        val i = parts.indexOf("phim")
        val slug = parts.getOrNull(i + 1)?.takeIf { i >= 0 } ?: throw IOException("Địa chỉ phim lạ: $url")
        return "${origin(url)}/phim/$slug"
    }

    private fun detailApi(url: String) = filmUrl(url).substringAfterLast('/').let {
        if (isVs(url)) "${origin(url)}/api/phim/$it" else "${origin(url)}/api/movies/detail/$it"
    }

    private fun api(origin: String, path: String, page: Int): String {
        val (p, q) = path.split('?', limit = 2).let { it[0] to it.getOrNull(1) }
        return "$origin/api/movies/$p?" + (q?.let { "$it&" } ?: "") + "page=$page&limit=$LIMIT"
    }

    fun withPage(url: String, page: Int): String {
        return if (PAGE_RE.containsMatchIn(url)) url.replace(PAGE_RE, "\$1$page") else url + (if ('?' in url) "&" else "?") + "page=$page"
    }

    /**
     * Single-parse JSON fetch: parses [JSONObject] once, validates error responses on that same object,
     * and falls back to phimapi.com when a mirror returns 5xx / error JSON.
     */
    fun getJson(url: String): JSONObject {
        if (isKk(url)) return parseChecked(fetcher(fallback(url) ?: url))
        val first = runCatching { parseChecked(fetcher(url)) }
        val alt = first.exceptionOrNull()?.let { fallback(url) } ?: return first.getOrThrow()
        return runCatching { parseChecked(fetcher(alt)) }.getOrElse { throw first.exceptionOrNull()!! }
    }

    private fun parseChecked(body: String): JSONObject {
        val o = JSONObject(body)
        if (o.has("error") && !o.has("items") && !o.has("data") && !o.has("movie")) throw IOException(o.optString("error"))
        return o
    }

    /**
     * Gọi API của trang; trả chuỗi JSON thô (dùng cho Feed.parseKk). Chỉ parse kiểm lỗi khi phản hồi chứa `"error"`
     * để tránh giải mã JSON hai lần trên đường nóng.
     */
    private fun get(url: String): String {
        if (isKk(url)) return fetcher(fallback(url) ?: url).also(::checkJson)
        val first = runCatching { fetcher(url).also(::checkJson) }
        val alt = first.exceptionOrNull()?.let { fallback(url) } ?: return first.getOrThrow()
        return runCatching { fetcher(alt).also(::checkJson) }.getOrElse { throw first.exceptionOrNull()!! }
    }

    /** Phản hồi lỗi dạng {"error": "…"} hoặc không phải JSON (HTML lỗi) → ngoại lệ để thử dự phòng. */
    private fun checkJson(body: String) {
        if (!body.trimStart().startsWith("{") || "\"error\"" in body) parseChecked(body)
    }

    /** Địa chỉ tương ứng trên phimapi.com của một API của trang (không có thì null, vd thịnh hành / song ngữ). */
    fun fallback(url: String): String? {
        val u = URI(url)
        val path = u.path.substringAfter("/api/movies/", "").ifEmpty { return null }
        val q = u.rawQuery?.let { "?$it" }.orEmpty()
        val kk = "https://phimapi.com"
        return when {
            path == "newest" -> "$kk/v1/api/danh-sach/phim-moi-cap-nhat$q"
            path.startsWith("category/") -> "$kk/v1/api/danh-sach/${path.removePrefix("category/")}$q"
            path.startsWith("the-loai/") || path.startsWith("quoc-gia/") -> "$kk/v1/api/$path$q"
            path == "search" -> "$kk/v1/api/tim-kiem$q"
            path.startsWith("detail/") -> "$kk/phim/${path.removePrefix("detail/")}"
            else -> null
        }
    }

    fun origin(url: String) = Site.originOf(url) ?: url.trimEnd('/')

    /** Ảnh: đường dẫn đầy đủ giữ nguyên; "uploads/movies/…" → nối vào máy chủ ảnh (cdn có thể đã có /uploads/movies). */
    fun image(ref: String, cdn: String): String? {
        if (ref.isEmpty()) return null
        if (ref.startsWith("http")) return ref
        val host = Site.originOf(cdn) ?: CDN
        return runCatching { URL(URL("$host/"), ref.trimStart('/')).toString() }.getOrNull()
    }

    private fun names(a: JSONArray?) = objects(a).map { str(it, "name") }.filter { it.isNotEmpty() }.joinToString(", ")

    private fun objects(a: JSONArray?): List<JSONObject> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    private fun str(o: JSONObject, key: String): String = (o.opt(key) as? String)?.trim().orEmpty()
}
