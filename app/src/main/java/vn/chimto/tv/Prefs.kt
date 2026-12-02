package vn.chimto.tv

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest

data class HistoryItem(
    val filmUrl: String, val title: String, val poster: String?,
    val epTitle: String, val epUrl: String, val time: Long,
)

/** Phim theo dõi: count = số tập lần kiểm gần nhất, seen = số tập lúc người xem mở phim lần cuối. */
data class Follow(
    val filmUrl: String, val title: String, val poster: String?,
    val count: Int, val latest: String, val seen: Int,
    /** Lúc bấm theo dõi (ms; 0 = bản cũ) — đồng bộ trong nhà. */
    val t: Long = 0,
) {
    val newCount get() = (count - seen).coerceAtLeast(0)
}

/**
 * Người xem (hồ sơ). id "" = người xem đầu tiên: dữ liệu nằm ở các khoá cũ (như trước khi có hồ sơ — cài đè / hạ bản
 * không mất gì); người thêm sau dùng khoá có hậu tố "#<id>". color = chỉ số trong Prefs.PROFILE_COLORS; pin = mã băm của
 * mã PIN (null = không khoá).
 */
data class Profile(val id: String, val name: String, val color: Int, val pin: String? = null) {
    val locked get() = pin != null

    /** Chữ cái đầu tên (trên vòng tròn màu). */
    val initial get() = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
}

/** Cài đặt + lịch sử xem, lưu trong SharedPreferences. */
object Prefs {
    const val DEFAULT_BASE = "https://yanhh3d.ee"

    /** Các trang mẫu có sẵn trong danh sách lần đầu cài. */
    val PRESET_SITES = listOf(
        DEFAULT_BASE, "https://hoathinh3d.pw", "https://hoathinh3d.ee", "https://hhkungfu.ee", "https://phimmois.fun",
        "https://mephim.ddns.net", KK_SITE, NC_SITE, VS_SITE, K20_SITE, DX_SITE,
    )

    /** Trang KKPhim (từ 2.6) — dữ liệu lấy thẳng từ API công khai phimapi.com (xem ApiSite). */
    const val KK_SITE = "https://www.kkphim.com"

    /** Từ 2.7: NguonC (API phim.nguonc.com), VSMOV (API vsmov.com), CLB Phim Xưa (add-on Stremio k-20). */
    const val NC_SITE = "https://phim.nguonc.com"
    const val VS_SITE = "https://vsmov.com"
    const val K20_SITE = "https://sc.k-20.xyz"

    /** Từ 2.19: dexter.pw — phim Âu Mỹ 4K, phụ đề OpenSubtitles / Subsource (xem Dexter.kt). */
    const val DX_SITE = "https://dexter.pw"

    /** Trang mẫu thêm ở bản sau: thêm một lần vào danh sách người xem đã lưu (xoá đi thì thôi, không thêm lại). */
    private val ADDED_SITES = listOf("https://phimmois.fun", "https://mephim.ddns.net", KK_SITE, NC_SITE, VS_SITE, K20_SITE, DX_SITE)

    /**
     * Trang đổi hẳn tên miền, đường dẫn giữ nguyên (tên cũ chuyển hướng 301 sang tên mới). Tên cũ hay bị nhà mạng chặn nên
     * app không tự thấy trang đã chuyển → đổi tên cũ → mới trong mọi dữ liệu đã lưu (xem migrateMovedHosts).
     * phimmoir.fun → phimmois.fun: 11/2026.
     */
    internal val MOVED_HOSTS = mapOf("phimmoir.fun" to "phimmois.fun")
    private const val MOVED_HOSTS_VERSION = 1
    private const val MAX_HISTORY = 60
    private const val MAX_POSITIONS = 400

    private lateinit var sp: SharedPreferences

    /** Guards lazy cache loads and write-through mutations; UI reads hit @Volatile immutable snapshots. */
    private val cacheLock = Any()

    private class ProfileCache(val id: String) {
        @Volatile var history: List<HistoryItem>? = null
        @Volatile var historyByFilm: Map<String, HistoryItem>? = null
        @Volatile var follows: List<Follow>? = null
        @Volatile var followByFilm: Map<String, Follow>? = null
        var positions: LinkedHashMap<String, Int>? = null
        @Volatile var positionsSnapshot: Map<String, Int>? = null
        @Volatile var watchedEpisodes: Set<String>? = null
        var posFilms: HashMap<String, String>? = null
        @Volatile var watchedCounts: Map<String, Int>? = null
        var posTimes: HashMap<String, Long>? = null
        var seenEps: LinkedHashMap<String, Double>? = null
        @Volatile var seenEpsSnapshot: Map<String, Double>? = null
        @Volatile var homeRows: List<String>? = null
        @Volatile var homeCustom: List<CustomRow>? = null
        @Volatile var homeSrcOff: Set<String>? = null
        @Volatile var watchLangs: List<String>? = null
        @Volatile var watchProgress: Pair<Long, Map<String, Int>>? = null
    }

    @Volatile private var profilesCache: List<Profile>? = null
    @Volatile private var profileByIdCache: Map<String, Profile>? = null
    @Volatile private var sitesCache: List<String>? = null
    @Volatile private var playStatsCache: JSONObject? = null
    @Volatile private var level2HostsCache: Map<String, Long>? = null
    private var subDelayMap: LinkedHashMap<String, Double>? = null
    @Volatile private var subDelaySnapshot: Map<String, Double>? = null
    @Volatile private var profileCache: ProfileCache? = null

    /** Monotonic version incremented whenever history / positions / privatePositions / active profile change. */
    @Volatile var watchProgressVersion: Long = 0L
        private set

    /** Monotonic version incremented whenever sites or baseUrl change (used by AppProxy.siteHosts cache). */
    @Volatile var sitesVersion: Long = 0L
        private set

    private fun clearAllCaches() {
        synchronized(cacheLock) {
            profilesCache = null
            profileByIdCache = null
            sitesCache = null
            playStatsCache = null
            level2HostsCache = null
            subDelayMap = null
            subDelaySnapshot = null
            profileCache = null
            privatePositions.clear()
            proxyPassCache = null
            ssKeyCache = null
            watchProgressVersion++
            sitesVersion++
        }
    }

    private fun currentProfileCache(): ProfileCache {
        val curPid = pid
        profileCache?.let { if (it.id == curPid) return it }
        return synchronized(cacheLock) {
            val nowPid = pid
            profileCache?.takeIf { it.id == nowPid } ?: ProfileCache(nowPid).also { profileCache = it }
        }
    }

    fun init(context: Context) = init(context.getSharedPreferences("chimto", Context.MODE_PRIVATE))

    /** Test JVM truyền SharedPreferences giả. */
    internal fun init(prefs: SharedPreferences) {
        sp = prefs
        clearAllCaches()
        migrateMovedHosts()
        pid = sp.getString("profile", "") ?: ""
        if (profiles.none { it.id == pid }) pid = profiles.first().id
        profileCache = ProfileCache(pid)
        for (url in ADDED_SITES) {
            val key = "preset_added@$url"
            if (sp.getBoolean(key, false)) continue
            if (sp.contains("sites") && url !in sites) sites = sites + url
            sp.edit().putBoolean(key, true).apply()
        }
    }

    /**
     * Đổi tên miền cũ → mới (MOVED_HOSTS) trong mọi khoá / giá trị đã lưu: danh sách trang, trang đang dùng của từng người
     * xem, lịch sử, Xem tiếp, phim theo dõi, chỗ đang xem, server ưu tiên, điểm server… Khoá mới đã có thì giữ khoá mới.
     */
    private fun migrateMovedHosts() {
        if (sp.getInt("moved_hosts_v", 0) >= MOVED_HOSTS_VERSION) return
        val all = sp.all
        fun moved(s: String) = MOVED_HOSTS.keys.any { it in s }
        val e = sp.edit()
        if (all.any { (k, v) -> moved(k) || (v is String && moved(v)) }) {
            fun rename(s: String) = MOVED_HOSTS.entries.fold(s) { acc, (old, new) -> acc.replace(old, new) }
            for ((k, v) in all) {
                if (!moved(k) && !(v is String && moved(v))) continue
                val nk = rename(k)
                if (nk != k) {
                    e.remove(k)
                    if (all.containsKey(nk)) continue
                }
                when (v) {
                    is String -> e.putString(nk, rename(v))
                    is Boolean -> e.putBoolean(nk, v)
                    is Int -> e.putInt(nk, v)
                    is Long -> e.putLong(nk, v)
                    is Float -> e.putFloat(nk, v)
                }
            }
        }
        e.putInt("moved_hosts_v", MOVED_HOSTS_VERSION).apply()
    }

    /** Trang tự chuyển sang tên miền mới: thay tên cũ trong danh sách (giữ chỗ), rồi dùng tên mới. */
    fun replaceSite(old: String, new: String) {
        sites = sites.map { if (it == old) new else it }
        baseUrl = new
    }

    /** Vượt chặn nhà mạng: chia nhỏ gói bắt tay HTTPS để nhà mạng không đọc được tên trang (Socks5Bridge.writeHello). Từ 2.10.1 bật sẵn. */
    var unblock: Boolean
        get() = sp.getBoolean("unblock", true)
        set(value) = sp.edit().putBoolean("unblock", value).apply()

    /**
     * Mặc định mới về mạng (2.10.1): máy đang dùng khi cập nhật cũng bật Vượt chặn mức 1 (đang mức 2 thì giữ) và DNS mã hoá —
     * làm một lần; sau đó người xem tắt thì giữ theo lựa chọn đó. Gọi lúc mở app, trước AppProxy.apply.
     */
    fun applyNetDefaults() {
        if (sp.getBoolean("net_defaults_v1", false)) return
        val level = if (sp.getBoolean("unblock", false) && sp.getInt("unblock_level", 1) >= 2) 2 else 1
        sp.edit().putBoolean("unblock", true).putInt("unblock_level", level).putString("doh", "AUTO")
            .putBoolean("net_defaults_v1", true).apply()
    }

    /** Mức vượt chặn khi bật: 1 = chia nhỏ gói bắt tay, 2 = chia nhỏ + đảo thứ tự (byte đầu gửi với TTL 1). */
    var unblockLevel: Int
        get() = sp.getInt("unblock_level", 1).coerceIn(1, 2)
        set(value) = sp.edit().putInt("unblock_level", value).apply()

    /** Trang (tên miền gốc) đã tự lên Vượt chặn Mức 2 → lúc ghi nhận (Level2Memo); dùng chung cả nhà. */
    var level2Hosts: Map<String, Long>
        get() {
            level2HostsCache?.let { return it }
            return synchronized(cacheLock) {
                level2HostsCache ?: runCatching {
                    val o = JSONObject(sp.getString("unblock_l2", null) ?: "{}")
                    o.keys().asSequence().associateWith { o.getLong(it) }
                }.getOrDefault(emptyMap()).also { level2HostsCache = it }
            }
        }
        set(value) {
            val copy = HashMap(value)
            synchronized(cacheLock) { level2HostsCache = copy }
            sp.edit().putString("unblock_l2", JSONObject(copy as Map<*, *>).toString()).apply()
        }

    // ---- Người xem (hồ sơ) ----

    const val MAX_PROFILES = 8
    const val PIN_LENGTH = 4
    private const val FIRST_PROFILE_NAME = "Cả nhà"

    /** Màu vòng tròn của người xem (người thêm sau lấy màu chưa ai dùng). */
    val PROFILE_COLORS = intArrayOf(
        0xFF2BAF85.toInt(), 0xFFE5533D.toInt(), 0xFF3B82F6.toInt(), 0xFFF59E0B.toInt(),
        0xFF8B5CF6.toInt(), 0xFF06B6D4.toInt(), 0xFFEC4899.toInt(), 0xFF84CC16.toInt(),
    )
    val PROFILE_COLOR_NAMES = listOf("Xanh lá", "Đỏ cam", "Xanh dương", "Vàng", "Tím", "Xanh ngọc", "Hồng", "Xanh nõn chuối")

    /**
     * Khoá riêng từng người xem: lịch sử, chỗ đang xem, phim theo dõi, Xem riêng, trang phim đang dùng, cách xem (bước
     * tua, tự chuyển tập, khung hình) + server ưu tiên theo trang ("server_type@<trang>"). Còn lại (danh sách trang,
     * proxy, DNS, điểm server, mốc nhạc mở đầu, cập nhật…) dùng chung cả nhà.
     */
    private val PROFILE_KEYS = setOf(
        "history", "positions", "pos_film", "follows", "last_follow_check", "private_mode",
        // Đồng bộ trong nhà: lúc lưu chỗ xem, lúc xoá phim khỏi lịch sử / bỏ theo dõi
        "pos_time", "hist_del", "follow_del",
        // Chất lượng video, ngôn ngữ phụ đề hay chọn (k("video_quality") / k("sub_lang")): xoá người xem thì xoá theo — người thêm
        // sau dùng lại mã đó không nhận lựa chọn của người cũ (như bản Windows / Linux)
        "base_url", "seek_step", "auto_next", "video_fill", "video_quality", "sub_lang",
        // Giới hạn giờ xem (WatchLimit)
        "limit_min", "bedtime", "watch_day", "watch_sec", "watch_extra", "unblock_until",
        // Trang chủ tổng hợp (HomeFeed): kiểu trang chủ, chủ đề đã chọn, tập mới nhất đã thấy của từng phim, hồ sơ trẻ em,
        // ngôn ngữ bản hay xem (Vietsub / Thuyết minh / Lồng tiếng)
        "home_mix", "home_topics", "seen_eps", "kids", "watch_langs",
        // Các hàng trang chủ người xem bật / tắt, sắp thứ tự (HomeFeed.rowPrefs); hàng tự thêm (HomeFeed.CustomRow); nguồn tắt
        "home_rows", "home_custom", "home_src_off",
        // Truyền hình (Iptv.kt): kênh yêu thích, kênh vừa xem
        "iptv_favs", "iptv_recent",
    )
    private val PROFILE_PREFIXES = listOf("server_type@", "server_label@")

    /** Người thêm sau bắt đầu với cài đặt của người đang dùng (lịch sử, theo dõi, Xem riêng thì trống). */
    private val COPIED_KEYS = setOf("base_url", "seek_step", "auto_next", "video_fill", "home_mix")

    @Volatile private var pid = ""

    /** Khoá của người xem đang dùng. */
    private fun k(key: String) = if (pid.isEmpty()) key else "$key#$pid"

    private fun isProfileKey(base: String) = base in PROFILE_KEYS || PROFILE_PREFIXES.any { base.startsWith(it) }

    /** Các khoá riêng đang có của một người xem: (khoá thật, khoá gốc không hậu tố). */
    private fun ownKeys(id: String): List<Pair<String, String>> = sp.all.keys.mapNotNull { key ->
        val base = if (id.isEmpty()) key.takeIf { '#' !in it } else key.takeIf { it.endsWith("#$id") }?.removeSuffix("#$id")
        base?.takeIf { isProfileKey(it) }?.let { key to it }
    }

    val profiles: List<Profile>
        get() {
            profilesCache?.let { return it }
            return synchronized(cacheLock) {
                profilesCache ?: run {
                    val list = try {
                        val a = JSONArray(sp.getString("profiles", null) ?: "[]")
                        List(a.length()) { i ->
                            val o = a.getJSONObject(i)
                            Profile(o.getString("id"), o.getString("name"), o.optInt("color"), o.optString("pin").ifEmpty { null })
                        }
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val resolved = list.ifEmpty { listOf(Profile("", FIRST_PROFILE_NAME, 0)) }
                    profilesCache = resolved
                    profileByIdCache = resolved.associateBy { it.id }
                    resolved
                }
            }
        }

    private fun saveProfiles(list: List<Profile>) {
        val copy = list.toList()
        synchronized(cacheLock) {
            val resolved = copy.ifEmpty { listOf(Profile("", FIRST_PROFILE_NAME, 0)) }
            profilesCache = resolved
            profileByIdCache = resolved.associateBy { it.id }
        }
        val a = JSONArray()
        copy.forEach {
            a.put(JSONObject().put("id", it.id).put("name", it.name).put("color", it.color).put("pin", it.pin ?: ""))
        }
        sp.edit().putString("profiles", a.toString()).apply()
    }

    /** Người xem đang dùng. */
    val profile: Profile
        get() {
            val list = profiles
            return profileByIdCache?.get(pid) ?: list.firstOrNull { it.id == pid } ?: list.first()
        }

    val profileId: String get() = pid

    fun switchProfile(id: String) {
        if (profiles.none { it.id == id }) return
        synchronized(cacheLock) {
            pid = id
            privatePositions.clear()
            profileCache = ProfileCache(id)
            watchProgressVersion++
            sitesVersion++
        }
        sp.edit().putString("profile", id).apply()
    }

    /** Thêm người xem (chưa chuyển sang): lịch sử trống, trang phim / server ưu tiên / cách xem chép từ người đang dùng. */
    fun addProfile(name: String): Profile {
        val list = profiles
        var n = 1
        while (list.any { it.id == "p$n" }) n++
        val id = "p$n"
        val used = list.map { it.color }.toSet()
        val color = PROFILE_COLORS.indices.firstOrNull { it !in used } ?: (list.size % PROFILE_COLORS.size)
        val all = sp.all
        val e = sp.edit()
        for ((key, base) in ownKeys(pid)) {
            if (base !in COPIED_KEYS && PROFILE_PREFIXES.none { base.startsWith(it) }) continue
            when (val v = all[key]) {
                is String -> e.putString("$base#$id", v)
                is Int -> e.putInt("$base#$id", v)
                is Boolean -> e.putBoolean("$base#$id", v)
                is Long -> e.putLong("$base#$id", v)
            }
        }
        e.putString("base_url#$id", baseUrl).apply()
        val p = Profile(id, name.trim(), color)
        saveProfiles(list + p)
        return p
    }

    fun renameProfile(id: String, name: String) = saveProfiles(profiles.map { if (it.id == id) it.copy(name = name.trim()) else it })

    fun setProfileColor(id: String, color: Int) = saveProfiles(profiles.map { if (it.id == id) it.copy(color = color) else it })

    /** Đặt mã PIN (4 số); null = tắt khoá. */
    fun setProfilePin(id: String, pin: String?) =
        saveProfiles(profiles.map { if (it.id == id) it.copy(pin = pin?.let { p -> pinHash(id, p) }) else it })

    fun checkPin(p: Profile, pin: String): Boolean = p.pin == null || p.pin == pinHash(p.id, pin)

    /** Không lưu mã PIN thật, chỉ lưu mã băm (khoá cho trẻ em khỏi vào nhầm, không phải mật khẩu bảo mật). */
    private fun pinHash(id: String, pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("chimto-pin:$id:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    /** Xoá người xem cùng toàn bộ dữ liệu riêng (lịch sử, theo dõi…); còn một người thì không xoá được. */
    fun deleteProfile(id: String) {
        val list = profiles
        if (list.size < 2 || list.none { it.id == id }) return
        val e = sp.edit()
        ownKeys(id).forEach { e.remove(it.first) }
        e.apply()
        val rest = list.filter { it.id != id }
        saveProfiles(rest)
        if (pid == id) switchProfile(rest.first().id)
    }

    // ---- Giới hạn giờ xem (xem WatchLimit) ----

    /** Khoá của người xem id (người đầu tiên — id "" — giữ khoá cũ không hậu tố). */
    private fun pk(id: String, key: String) = if (id.isEmpty()) key else "$key#$id"

    /** Số phút xem mỗi ngày của người xem id (0 = không giới hạn). */
    fun dailyLimit(id: String = pid): Int = sp.getInt(pk(id, "limit_min"), 0)

    fun setDailyLimit(id: String, minutes: Int) = sp.edit().putInt(pk(id, "limit_min"), minutes).apply()

    /** Giờ đi ngủ của người xem id (phút trong ngày, vd 21:00 = 1260; -1 = không): từ giờ đó tới 6 giờ sáng không xem. */
    fun bedtime(id: String = pid): Int = sp.getInt(pk(id, "bedtime"), -1)

    fun setBedtime(id: String, minute: Int) = sp.edit().putInt(pk(id, "bedtime"), minute).apply()

    /** Người đang xem: ngày đang đếm ("yyyy-MM-dd"), số giây đã xem, số phút được cho thêm trong ngày đó. */
    var watchDay: String
        get() = sp.getString(k("watch_day"), "") ?: ""
        set(value) = sp.edit().putString(k("watch_day"), value).apply()

    var watchSeconds: Int
        get() = sp.getInt(k("watch_sec"), 0)
        set(value) = sp.edit().putInt(k("watch_sec"), value).apply()

    var watchExtra: Int
        get() = sp.getInt(k("watch_extra"), 0)
        set(value) = sp.edit().putInt(k("watch_extra"), value).apply()

    /** Người đang xem được xem không giới hạn tới thời điểm này (ms) — phụ huynh cho thêm lúc giờ đi ngủ. */
    var unblockUntil: Long
        get() = sp.getLong(k("unblock_until"), 0L)
        set(value) = sp.edit().putLong(k("unblock_until"), value).apply()

    /** Có ai đang bị giới hạn giờ xem (khi đó thêm / xoá người xem cũng cần mã PIN phụ huynh). */
    val anyLimits: Boolean get() = profiles.any { dailyLimit(it.id) > 0 || bedtime(it.id) >= 0 }

    /** Mã PIN phụ huynh (cả nhà): đặt / đổi giới hạn giờ xem, cho xem thêm khi hết giờ. */
    val hasParentPin: Boolean get() = sp.contains("parent_pin")

    /** Đặt / đổi mã PIN phụ huynh; null = xoá. */
    fun setParentPin(pin: String?) {
        if (pin == null) sp.edit().remove("parent_pin").apply() else sp.edit().putString("parent_pin", pinHash("parent", pin)).apply()
    }

    fun checkParentPin(pin: String): Boolean = sp.getString("parent_pin", null) == pinHash("parent", pin)

    /** Hỏi "Ai đang xem?" khi mở app (nhà có từ 2 người xem). */
    var askProfile: Boolean
        get() = sp.getBoolean("ask_profile", true)
        set(value) = sp.edit().putBoolean("ask_profile", value).apply()

    /** Thêm server dự phòng KKPhim cho các trang tự có trình phát (xem KkPhim). Dùng chung cả máy. */
    var kkBackup: Boolean
        get() = sp.getBoolean("kk_backup", true)
        set(value) = sp.edit().putBoolean("kk_backup", value).apply()

    /** Server dự phòng NguonC (từ 2.7) cho yanhh3d / hoathinh3d / hhkungfu / hoathinh3d.pw. */
    var ncBackup: Boolean
        get() = sp.getBoolean("nc_backup", true)
        set(value) = sp.edit().putBoolean("nc_backup", value).apply()

    /** Bấm Home khi đang xem: thu nhỏ phim vào góc màn hình (hình trong hình) thay vì dừng. */
    var pipOnHome: Boolean
        get() = sp.getBoolean("pip_on_home", true)
        set(value) = sp.edit().putBoolean("pip_on_home", value).apply()

    /** Trang phim đang dùng (địa chỉ gốc, không có dấu / ở cuối). Đặt trang mới thì tự thêm vào danh sách. */
    var baseUrl: String
        get() = sp.getString(k("base_url"), null) ?: sp.getString("base_url", null) ?: DEFAULT_BASE
        set(value) {
            sp.edit().putString(k("base_url"), value).apply()
            sitesVersion++
            if (value !in sites) sites = sites + value
        }

    /** Danh sách trang phim để chọn nhanh (mặc định: các trang mẫu; bản 1.x cũ lưu ở "recent_urls"). */
    var sites: List<String>
        get() {
            sitesCache?.let { return it }
            return synchronized(cacheLock) {
                sitesCache ?: run {
                    val s = sp.getString("sites", null) ?: sp.getString("recent_urls", null)
                    val saved = s?.let { j -> JSONArray(j).let { a -> List(a.length()) { a.getString(it) } } }.orEmpty()
                    (if (sp.contains("sites")) saved.distinct() else (PRESET_SITES + saved).distinct()).also { sitesCache = it }
                }
            }
        }
        set(value) {
            // Đồng bộ trong nhà: ghi lúc thêm / bỏ từng trang
            val old = sites.toSet()
            val list = value.distinct()
            val now = System.currentTimeMillis()
            val add = stamps("sites_add")
            val del = stamps("sites_del")
            list.filter { it !in old }.forEach { add[it] = now }
            old.filter { it !in list }.forEach { del[it] = now }
            synchronized(cacheLock) {
                sitesCache = list
                sitesVersion++
            }
            sp.edit().putString("sites", JSONArray(list).toString())
                .putString("sites_add", stampsJson(add)).putString("sites_del", stampsJson(del)).apply()
        }

    /** Thêm trang vào danh sách (không đổi trang đang dùng); đã có thì thôi. */
    fun addSite(url: String) {
        if (url !in sites) sites = sites + url
    }

    /** Tách nhiều trang dán một lần (xem [SitePaste.split]). */
    fun splitSites(text: String): SitePaste.Split = SitePaste.split(text)

    /**
     * Thêm một lần nhiều trang (mỗi dòng / mỗi chữ một tên miền): trang đã có (cùng tên máy chủ, không tính www. / http / https)
     * thì bỏ qua; thêm qua [sites] (đồng bộ trong nhà ghi dấu thêm); KHÔNG đổi trang đang dùng.
     */
    fun addSites(text: String): SitePaste.Added {
        val split = SitePaste.split(text)
        val cur = sites
        val keys = cur.map(SitePaste::key).toSet()
        var existing = 0
        val added = split.sites.filter { s ->
            val fresh = SitePaste.key(s) !in keys
            if (!fresh) existing++
            fresh
        }
        if (added.isNotEmpty()) sites = cur + added
        return SitePaste.Added(added, existing, split.invalid)
    }

    /** Trang mẫu không còn trong danh sách (người xem đã xoá) — để thêm lại nhanh. */
    val missingPresets: List<String> get() = sites.let { list -> PRESET_SITES.filter { it !in list } }

    /** data-type của server người xem chọn lần gần nhất trên từng trang (vd "tiktik"). Bản rất cũ lưu chung một khoá. */
    fun serverType(host: String?): String? =
        sp.getString(k("server_type@$host"), null) ?: sp.getString("server_type", null)?.takeIf { pid.isEmpty() }

    fun serverLabel(host: String?): String? =
        sp.getString(k("server_label@$host"), null) ?: sp.getString("server_label", null)?.takeIf { pid.isEmpty() }

    fun setServer(host: String?, type: String?, label: String?) {
        val e = sp.edit().putString(k("server_type@$host"), type).putString(k("server_label@$host"), label)
        if (pid.isEmpty()) e.remove("server_type").remove("server_label")
        e.apply()
    }

    var seekStep: Int
        get() = sp.getInt(k("seek_step"), 10)
        set(value) = sp.edit().putInt(k("seek_step"), value).apply()

    var autoNext: Boolean
        get() = sp.getBoolean(k("auto_next"), true)
        set(value) = sp.edit().putBoolean(k("auto_next"), value).apply()

    /** Điểm các lần xem theo trang + server (xem PlayStats). */
    var playStats: JSONObject
        get() {
            playStatsCache?.let { return it }
            return synchronized(cacheLock) {
                playStatsCache ?: try {
                    JSONObject(sp.getString("play_stats", "{}") ?: "{}")
                } catch (e: Exception) {
                    JSONObject()
                }.also { playStatsCache = it }
            }
        }
        set(value) {
            synchronized(cacheLock) { playStatsCache = value }
            sp.edit().putString("play_stats", value.toString()).apply()
        }

    /** User-Agent rút gọn dựng từ WebView của máy (xem Privacy), để Http.kt có ngay lúc mở app. */
    var userAgent: String?
        get() = sp.getString("ua_reduced", null)
        set(value) = sp.edit().putString("ua_reduced", value).apply()

    // ---- Proxy SOCKS5 (xem AppProxy) ----

    var proxyOn: Boolean
        get() = sp.getBoolean("proxy_on", false)
        set(value) = sp.edit().putBoolean("proxy_on", value).apply()

    var proxyHost: String
        get() = sp.getString("proxy_host", "") ?: ""
        set(value) = sp.edit().putString("proxy_host", value).apply()

    var proxyPort: Int
        get() = sp.getInt("proxy_port", 1080)
        set(value) = sp.edit().putInt("proxy_port", value).apply()

    var proxyUser: String
        get() = sp.getString("proxy_user", "") ?: ""
        set(value) = sp.edit().putString("proxy_user", value).apply()

    /** Mật khẩu proxy đã giải mã (đọc Keystore chậm, proxyConfig() được gọi nhiều lần). */
    @Volatile private var proxyPassCache: String? = null

    /**
     * Lưu mã hoá bằng khoá trong Android Keystore (Secret) từ 1.9.1; bản cũ lưu chữ thường ở "proxy_pass" → đọc lần
     * đầu thì mã hoá lại và xoá bản chữ thường. Android 5 (không có Keystore AES) vẫn lưu như cũ.
     */
    var proxyPass: String
        get() {
            proxyPassCache?.let { return it }
            val enc = sp.getString("proxy_pass_enc", null)
            val plain = sp.getString("proxy_pass", null)
            val v = when {
                enc != null -> Secret.decrypt(enc).orEmpty()
                plain != null -> plain.also { if (it.isNotEmpty() && Secret.supported) proxyPass = it }
                else -> ""
            }
            proxyPassCache = v
            return v
        }
        set(value) {
            proxyPassCache = value
            val enc = if (Secret.supported && value.isNotEmpty()) Secret.encrypt(value) else null
            val e = sp.edit()
            if (enc != null) e.putString("proxy_pass_enc", enc).remove("proxy_pass") else e.putString("proxy_pass", value).remove("proxy_pass_enc")
            e.apply()
        }

    /**
     * DNS mã hoá cho tên miền thiết bị tự phân giải (Doh: DoH rồi DoT, NextDNS → Cloudflare → Google, lỗi hết thì DNS của
     * thiết bị). Từ 2.10.1 bật sẵn: khoá "doh" = "AUTO" / "OFF" (bản cũ ghi "CLOUDFLARE" / "GOOGLE" = bật).
     */
    var secureDns: Boolean
        get() = sp.getString("doh", "AUTO") != "OFF"
        set(value) = sp.edit().putString("doh", if (value) "AUTO" else "OFF").apply()

    /** true: DNS của proxy; false: DNS của thiết bị. */
    var proxyRemoteDns: Boolean
        get() = sp.getBoolean("proxy_remote_dns", true)
        set(value) = sp.edit().putBoolean("proxy_remote_dns", value).apply()

    /** true: chỉ trang phim đi qua proxy; false: toàn bộ app. */
    var proxySitesOnly: Boolean
        get() = sp.getBoolean("proxy_sites_only", false)
        set(value) = sp.edit().putBoolean("proxy_sites_only", value).apply()

    /** Bản miễn trừ trách nhiệm đã bấm «Đồng ý» (Disclaimer.VERSION); 0 = chưa. Theo từng máy, không đồng bộ. */
    var disclaimerVersion: Int
        get() = sp.getInt("disclaimer_v", 0)
        set(value) = sp.edit().putInt("disclaimer_v", value).apply()

    /** Kiểu proxy: "socks5" hoặc "ss" (Shadowsocks). Mỗi kiểu giữ máy chủ / khoá riêng; bật / DNS / phạm vi dùng chung. */
    var proxyKind: String
        get() = if (sp.getString("proxy_kind", "socks5") == "ss") "ss" else "socks5"
        set(value) = sp.edit().putString("proxy_kind", value).apply()

    var ssHost: String
        get() = sp.getString("ss_host", "") ?: ""
        set(value) = sp.edit().putString("ss_host", value).apply()

    var ssPort: Int
        get() = sp.getInt("ss_port", 0)
        set(value) = sp.edit().putInt("ss_port", value).apply()

    /** Kiểu mã hoá (SsMethod.id). */
    var ssMethod: String
        get() = sp.getString("ss_method", SsMethod.DEFAULT.id) ?: SsMethod.DEFAULT.id
        set(value) = sp.edit().putString("ss_method", value).apply()

    @Volatile private var ssKeyCache: String? = null

    /** Khoá / mật khẩu Shadowsocks — mã hoá bằng Android Keystore như mật khẩu proxy. */
    var ssKey: String
        get() {
            ssKeyCache?.let { return it }
            val enc = sp.getString("ss_key_enc", null)
            val v = if (enc != null) Secret.decrypt(enc).orEmpty() else sp.getString("ss_key", "") ?: ""
            ssKeyCache = v
            return v
        }
        set(value) {
            ssKeyCache = value
            val enc = if (Secret.supported && value.isNotEmpty()) Secret.encrypt(value) else null
            val e = sp.edit()
            if (enc != null) e.putString("ss_key_enc", enc).remove("ss_key") else e.putString("ss_key", value).remove("ss_key_enc")
            e.apply()
        }

    /** Máy chủ Shadowsocks đang dùng; null = proxy tắt / đang chọn SOCKS5 / chưa nhập đủ. */
    fun ssConfig(): SsConfig? {
        if (!proxyOn || proxyKind != "ss") return null
        val host = ssHost.trim()
        if (host.isEmpty() || ssPort !in 1..65535 || ssKey.isEmpty()) return null
        return SsConfig(host, ssPort, ssMethod, ssKey, proxyRemoteDns, proxySitesOnly)
    }

    /** Proxy SOCKS5 đang dùng; null = tắt / đang chọn Shadowsocks (hoặc chưa nhập máy chủ / cổng hợp lệ). */
    fun proxyConfig(): SocksConfig? {
        if (!proxyOn || proxyKind != "socks5") return null
        val host = proxyHost.trim()
        if (host.isEmpty() || proxyPort !in 1..65535) return null
        return SocksConfig(host, proxyPort, proxyUser, proxyPass, proxyRemoteDns, proxySitesOnly)
    }

    // ---- Cập nhật OTA ----

    var autoUpdate: Boolean
        get() = sp.getBoolean("auto_update", true)
        set(value) = sp.edit().putBoolean("auto_update", value).apply()

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0)
        set(value) = sp.edit().putLong("last_update_check", value).apply()

    /** Người xem chọn "Để sau" cho bản này → không hỏi lại tới thời điểm này. */
    fun snoozeUpdate(version: String, until: Long) {
        sp.edit().putString("snooze_version", version).putLong("snooze_until", until).apply()
    }

    fun isUpdateSnoozed(version: String): Boolean =
        sp.getString("snooze_version", null) == version && System.currentTimeMillis() < sp.getLong("snooze_until", 0)

    /** Chuẩn hoá chuỗi người dùng gõ ("yanhh3d.ee", "https://yanhh3d.ee/") → "https://yanhh3d.ee"; sai thì null. */
    fun normalizeUrl(input: String): String? {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty() || s.contains(' ')) return null
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "https://$s"
        return try {
            val u = URL(s)
            when {
                u.host.isNullOrBlank() || !u.host.contains('.') -> null
                // Nhà mạng chặn tên miền trần kkphim.com: gõ «kkphim.com» là trang KKPhim mẫu (www)
                u.host.equals(ApiSite.KK_HOST, true) -> KK_SITE
                else -> s
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---- Lịch sử xem ----

    private fun loadHistory(pc: ProfileCache): List<HistoryItem> {
        pc.history?.let { return it }
        return synchronized(cacheLock) {
            pc.history ?: run {
                val a = JSONArray(sp.getString(pk(pc.id, "history"), "[]"))
                val list = List(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    HistoryItem(
                        o.getString("film"), o.getString("title"), o.optString("poster").ifEmpty { null },
                        o.getString("ep"), o.getString("epUrl"), o.getLong("time"),
                    )
                }
                pc.historyByFilm = list.associateBy { it.filmUrl }
                pc.history = list
                list
            }
        }
    }

    val history: List<HistoryItem>
        get() = loadHistory(currentProfileCache())

    fun historyFor(filmUrl: String): HistoryItem? {
        val pc = currentProfileCache()
        loadHistory(pc)
        return pc.historyByFilm?.get(filmUrl)
    }

    fun addHistory(item: HistoryItem) {
        val pc = currentProfileCache()
        val list = synchronized(cacheLock) {
            val cur = loadHistory(pc)
            val updated = (listOf(item) + cur.filter { it.filmUrl != item.filmUrl }).take(MAX_HISTORY)
            pc.history = updated
            pc.historyByFilm = updated.associateBy { it.filmUrl }
            watchProgressVersion++
            updated
        }
        sp.edit().putString(pk(pc.id, "history"), historyJson(list)).apply()
    }

    private fun historyJson(list: List<HistoryItem>): String {
        val a = JSONArray()
        list.forEach {
            a.put(
                JSONObject().put("film", it.filmUrl).put("title", it.title).put("poster", it.poster ?: "")
                    .put("ep", it.epTitle).put("epUrl", it.epUrl).put("time", it.time)
            )
        }
        return a.toString()
    }

    /** Xoá lịch sử xem + chỗ đang xem của người xem đang dùng. */
    fun clearHistory() {
        val pc = currentProfileCache()
        val del = stamps(pk(pc.id, "hist_del"))
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val hist = loadHistory(pc)
            val films = loadPosFilms(pc)
            (hist.map { it.filmUrl } + films.values).filter { it.isNotEmpty() }.forEach { del[it] = now }
            privatePositions.clear()
            pc.history = emptyList()
            pc.historyByFilm = emptyMap()
            pc.positions = LinkedHashMap()
            pc.positionsSnapshot = emptyMap()
            pc.watchedEpisodes = emptySet()
            pc.posFilms = HashMap()
            pc.watchedCounts = emptyMap()
            pc.posTimes = HashMap()
            watchProgressVersion++
        }
        sp.edit().remove(pk(pc.id, "history")).remove(pk(pc.id, "positions")).remove(pk(pc.id, "pos_film")).remove(pk(pc.id, "pos_time"))
            .putString(pk(pc.id, "hist_del"), stampsJson(del)).apply()
    }

    /** Xoá một phim khỏi lịch sử, kèm chỗ đang xem / đánh dấu đã xem của các tập phim đó. */
    fun removeHistory(filmUrl: String) {
        val pc = currentProfileCache()
        val del = stamps(pk(pc.id, "hist_del"))
        del[filmUrl] = System.currentTimeMillis()
        val (newHist, posJson, filmsJson, timesJson) = synchronized(cacheLock) {
            val cur = loadHistory(pc)
            val item = pc.historyByFilm?.get(filmUrl)
            val pos = loadPositions(pc)
            val films = loadPosFilms(pc)
            val times = loadPosTimes(pc)
            // Vị trí lưu trước 1.8.2 không ghi phim → chỉ biết tập cuối trong lịch sử
            val eps = films.entries.filter { it.value == filmUrl }.map { it.key } + listOfNotNull(item?.epUrl)
            eps.forEach {
                pos.remove(it)
                films.remove(it)
                times.remove(it)
                privatePositions.remove(it)
            }
            val updatedHist = cur.filter { it.filmUrl != filmUrl }
            pc.history = updatedHist
            pc.historyByFilm = updatedHist.associateBy { it.filmUrl }
            pc.positionsSnapshot = HashMap(pos)
            pc.watchedEpisodes = HashSet(pos.keys)
            pc.watchedCounts = buildWatchedCounts(films)
            watchProgressVersion++
            Quad(updatedHist, mapToJson(pos), mapToJson(films), mapToJson(times))
        }
        sp.edit().putString(pk(pc.id, "history"), historyJson(newHist))
            .putString(pk(pc.id, "positions"), posJson)
            .putString(pk(pc.id, "pos_film"), filmsJson)
            .putString(pk(pc.id, "pos_time"), timesJson)
            .putString(pk(pc.id, "hist_del"), stampsJson(del)).apply()
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun mapToJson(m: Map<String, *>): String {
        val o = JSONObject()
        for ((k, v) in m) o.put(k, v)
        return o.toString()
    }

    // ---- Phim theo dõi ----

    private fun loadFollows(pc: ProfileCache): List<Follow> {
        pc.follows?.let { return it }
        return synchronized(cacheLock) {
            pc.follows ?: run {
                val a = JSONArray(sp.getString(pk(pc.id, "follows"), "[]"))
                val list = List(a.length()) { i ->
                    val o = a.getJSONObject(i)
                    Follow(
                        o.getString("film"), o.getString("title"), o.optString("poster").ifEmpty { null },
                        o.optInt("count"), o.optString("latest"), o.optInt("seen"), o.optLong("t"),
                    )
                }
                pc.followByFilm = list.associateBy { it.filmUrl }
                pc.follows = list
                list
            }
        }
    }

    val follows: List<Follow>
        get() = loadFollows(currentProfileCache())

    private fun saveFollows(list: List<Follow>) {
        val pc = currentProfileCache()
        val copy = list.toList()
        synchronized(cacheLock) {
            pc.follows = copy
            pc.followByFilm = copy.associateBy { it.filmUrl }
        }
        val a = JSONArray()
        copy.forEach {
            a.put(
                JSONObject().put("film", it.filmUrl).put("title", it.title).put("poster", it.poster ?: "")
                    .put("count", it.count).put("latest", it.latest).put("seen", it.seen).put("t", it.t)
            )
        }
        sp.edit().putString(pk(pc.id, "follows"), a.toString()).apply()
    }

    fun followOf(filmUrl: String): Follow? {
        val pc = currentProfileCache()
        loadFollows(pc)
        return pc.followByFilm?.get(filmUrl)
    }

    fun follow(d: FilmDetail) {
        val n = d.episodeCount
        saveFollows(listOf(Follow(d.url, d.title, d.poster, n, d.latestEpisode?.title.orEmpty(), n, System.currentTimeMillis())) +
            follows.filter { it.filmUrl != d.url })
    }

    fun unfollow(filmUrl: String) {
        val del = stamps(k("follow_del"))
        del[filmUrl] = System.currentTimeMillis()
        sp.edit().putString(k("follow_del"), stampsJson(del)).apply()
        saveFollows(follows.filter { it.filmUrl != filmUrl })
    }

    /** Cập nhật số tập mới nhất; seen = true: người xem vừa mở phim (hết "tập mới"). */
    fun updateFollow(filmUrl: String, count: Int, latest: String, seen: Boolean) {
        val list = follows
        if (list.none { it.filmUrl == filmUrl }) return
        saveFollows(
            list.map {
                if (it.filmUrl != filmUrl) it
                // Trang bớt tập (gộp / sửa danh sách) thì không để "tập mới" kẹt mãi
                else it.copy(count = count, latest = latest, seen = if (seen || count < it.seen) count else it.seen)
            }
        )
    }

    var lastFollowCheck: Long
        get() = sp.getLong(k("last_follow_check"), 0)
        set(value) = sp.edit().putLong(k("last_follow_check"), value).apply()

    // ---- Trang chủ tổng hợp (HomeFeed, từ 2.8) ----

    /** true: trang chủ gộp phim từ mọi nguồn, xếp theo lịch sử xem; false: trang chủ của trang đang dùng (như trước 2.8). */
    var homeMix: Boolean
        get() = sp.getBoolean(k("home_mix"), true)
        set(value) = sp.edit().putBoolean(k("home_mix"), value).apply()

    /**
     * Hồ sơ trẻ em: trang chủ (luôn kiểu tổng hợp) chỉ có phim hoạt hình hợp trẻ em. Tắt phải nhập mã PIN phụ huynh (nếu đã
     * đặt). Chỉ lọc trang chủ — tìm kiếm / mục của trang vẫn như cũ.
     */
    var kids: Boolean
        get() = sp.getBoolean(k("kids"), false)
        set(value) = sp.edit().putBoolean(k("kids"), value).apply()

    /** Trang chủ tổng hợp đang dùng (người xem chọn, hoặc hồ sơ trẻ em). */
    val homeMixOn: Boolean get() = homeMix || kids

    /** Ghi ngôn ngữ của bản vừa mở ("vs" / "tm" / "lt" — PlayStats.lang), giữ 40 lần gần nhất. */
    fun recordWatchLang(lang: String) {
        val pc = currentProfileCache()
        val updated = synchronized(cacheLock) {
            val cur = watchLangs
            (cur + lang).takeLast(40).also { pc.watchLangs = it }
        }
        sp.edit().putString(pk(pc.id, "watch_langs"), JSONArray(updated).toString()).apply()
    }

    /** Ngôn ngữ các bản đã mở gần đây (cũ trước). */
    val watchLangs: List<String>
        get() {
            val pc = currentProfileCache()
            pc.watchLangs?.let { return it }
            return synchronized(cacheLock) {
                pc.watchLangs ?: runCatching { JSONArray(sp.getString(pk(pc.id, "watch_langs"), "[]")) }
                    .getOrDefault(JSONArray())
                    .let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }
                    .also { pc.watchLangs = it }
            }
        }

    /**
     * Các hàng trang chủ theo thứ tự người xem chọn (Cài đặt → Trang chủ → Các hàng): "id" = bật, "-id" = tắt; rỗng = mặc
     * định. Đọc qua HomeFeed.rowPrefs (ghép với các hàng mặc định — hàng mới ở bản sau tự có).
     */
    var homeRows: List<String>
        get() {
            val pc = currentProfileCache()
            pc.homeRows?.let { return it }
            return synchronized(cacheLock) {
                pc.homeRows ?: runCatching { JSONArray(sp.getString(pk(pc.id, "home_rows"), "[]")) }
                    .getOrDefault(JSONArray())
                    .let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }
                    .also { pc.homeRows = it }
            }
        }
        set(value) {
            val pc = currentProfileCache()
            val copy = value.filter { it.isNotEmpty() }
            synchronized(cacheLock) { pc.homeRows = copy }
            sp.edit().putString(pk(pc.id, "home_rows"), JSONArray(copy).toString()).apply()
        }

    /**
     * Hàng tự thêm của người xem (Cài đặt → Trang chủ → Các hàng → «＋ Thêm hàng»): chủ đề có sẵn (HomeFeed.TOPICS) hoặc loại
     * phim + nước + thể loại + ngôn ngữ. Trước 2.9 chủ đề người mới chọn lưu ở "home_topics" — đọc lại thành hàng chủ đề.
     */
    var homeCustom: List<CustomRow>
        get() {
            val pc = currentProfileCache()
            pc.homeCustom?.let { return it }
            return synchronized(cacheLock) {
                pc.homeCustom ?: run {
                    val raw = sp.getString(pk(pc.id, "home_custom"), null)
                    val list = if (raw == null) {
                        legacyTopics(pc.id).map { CustomRow("t-$it", topic = it) }
                    } else {
                        val a = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
                        (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(CustomRow::of) }
                    }
                    pc.homeCustom = list
                    list
                }
            }
        }
        set(value) {
            val pc = currentProfileCache()
            val copy = value.toList()
            synchronized(cacheLock) { pc.homeCustom = copy }
            sp.edit().putString(pk(pc.id, "home_custom"), JSONArray(copy.map { it.json() }).toString()).apply()
        }

    /** Nguồn trang chủ tổng hợp người xem đã tắt (id trong HomeFeed.SOURCES: kk, nc, vs, k20, web); rỗng = dùng mọi nguồn. */
    var homeSrcOff: Set<String>
        get() {
            val pc = currentProfileCache()
            pc.homeSrcOff?.let { return it }
            return synchronized(cacheLock) {
                pc.homeSrcOff ?: runCatching { JSONArray(sp.getString(pk(pc.id, "home_src_off"), "[]")) }
                    .getOrDefault(JSONArray())
                    .let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() }.toSet() }
                    .also { pc.homeSrcOff = it }
            }
        }
        set(value) {
            val pc = currentProfileCache()
            val copy = value.filter { it.isNotEmpty() }.toSet()
            synchronized(cacheLock) { pc.homeSrcOff = copy }
            sp.edit().putString(pk(pc.id, "home_src_off"), JSONArray(copy.sorted()).toString()).apply()
        }

    private fun legacyTopics(id: String = pid): List<String> =
        runCatching { JSONArray(sp.getString(pk(id, "home_topics"), "[]")) }.getOrDefault(JSONArray())
            .let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotEmpty() } }

    /** Chủ đề người xem đã chọn (id trong HomeFeed.TOPICS) — các hàng tự thêm loại «chủ đề». */
    var homeTopics: Set<String>
        get() = homeCustom.mapNotNull { it.topic }.toSet()
        set(value) {
            val cur = homeCustom
            val kept = cur.filter { it.topic == null || it.topic in value }
            val added = value.filter { t -> cur.none { it.topic == t } }.map { CustomRow("t-$it", topic = it) }
            homeCustom = kept + added
        }

    /**
     * Tập mới nhất người xem đã thấy của từng phim (khoá = tên đã chuẩn hoá — chung mọi nguồn), ghi khi mở trang phim /
     * mở tập: trang chủ chỉ báo «tập mới» khi có tập sau số này.
     */
    private fun loadSeenEps(pc: ProfileCache): LinkedHashMap<String, Double> {
        pc.seenEps?.let { return it }
        val o = runCatching { JSONObject(sp.getString(pk(pc.id, "seen_eps"), "{}") ?: "{}") }.getOrDefault(JSONObject())
        val map = LinkedHashMap<String, Double>(o.length() * 2 + 4)
        for (k in o.keys()) {
            val v = o.optDouble(k)
            if (!v.isNaN()) map[k] = v
        }
        pc.seenEps = map
        pc.seenEpsSnapshot = HashMap(map)
        return map
    }

    fun seenEp(key: String): Double? {
        val pc = currentProfileCache()
        val snap = pc.seenEpsSnapshot ?: synchronized(cacheLock) {
            loadSeenEps(pc)
            pc.seenEpsSnapshot!!
        }
        return snap[key]
    }

    fun setSeenEp(key: String, ep: Double) {
        if (key.isEmpty()) return
        val pc = currentProfileCache()
        val json = synchronized(cacheLock) {
            val map = loadSeenEps(pc)
            if ((map[key] ?: -1.0) >= ep) return
            map.remove(key)
            map[key] = ep
            // Giữ 300 phim gần nhất (khoá chèn sau cùng là mới nhất)
            if (map.size > 300) {
                val it = map.keys.iterator()
                var drop = map.size - 300
                while (drop > 0 && it.hasNext()) {
                    it.next()
                    it.remove()
                    drop--
                }
            }
            pc.seenEpsSnapshot = HashMap(map)
            mapToJson(map)
        }
        sp.edit().putString(pk(pc.id, "seen_eps"), json).apply()
    }

    /** Số tập đã xem của một phim (theo chỗ đang xem đã lưu) — dùng tính sở thích. */
    fun watchedCount(filmUrl: String): Int = watchedCounts()[filmUrl] ?: 0

    /** Số tập đã xem của mọi phim (O(1) từ bộ nhớ đệm). */
    fun watchedCounts(): Map<String, Int> {
        val pc = currentProfileCache()
        pc.watchedCounts?.let { return it }
        return synchronized(cacheLock) {
            pc.watchedCounts ?: buildWatchedCounts(loadPosFilms(pc)).also { pc.watchedCounts = it }
        }
    }

    private fun buildWatchedCounts(films: Map<String, String>): Map<String, Int> {
        if (films.isEmpty()) return emptyMap()
        val out = HashMap<String, Int>()
        for (film in films.values) {
            if (film.isNotEmpty()) out[film] = (out[film] ?: 0) + 1
        }
        return out
    }

    /** Tình trạng nguồn của trang chủ tổng hợp (Feed): lỗi liên tiếp, tạm nghỉ — chung cả nhà. */
    internal var feedHealth: String
        get() = sp.getString("feed_health", "{}") ?: "{}"
        set(value) = sp.edit().putString("feed_health", value).apply()

    /** Thể loại / quốc gia của phim đã xem (FilmTags) — chung cả nhà. */
    internal var filmTags: String
        get() = sp.getString("film_tags", "{}") ?: "{}"
        set(value) = sp.edit().putString("film_tags", value).apply()

    // ---- Nhạc mở đầu (mốc riêng từng phim, giây) ----

    /** (đầu, hết) nhạc mở đầu; hết = -1 là mới đánh dấu đầu. */
    fun intro(filmUrl: String): Pair<Int, Int>? {
        val p = sp.getString("intro@$filmUrl", null)?.split(',') ?: return null
        return (p.getOrNull(0)?.toIntOrNull() ?: return null) to (p.getOrNull(1)?.toIntOrNull() ?: -1)
    }

    fun setIntro(filmUrl: String, start: Int, end: Int) = sp.edit().putString("intro@$filmUrl", "$start,$end").apply()

    fun clearIntro(filmUrl: String) = sp.edit().remove("intro@$filmUrl").apply()

    /** Lấp đầy màn hình: video rộng (21:9) phóng cho hết viền đen, cắt bớt hai bên. */
    var videoFill: Boolean
        get() = sp.getBoolean(k("video_fill"), false)
        set(value) = sp.edit().putBoolean(k("video_fill"), value).apply()

    /**
     * Chất lượng muốn xem cho luồng có nhiều bản (dexter.pw: 4K / 1080p / 720p…), riêng từng người xem: chiều cao (2160 = 4K),
     * 0 = tự động (hls.js tự chọn, không vượt độ phân giải màn hình). Phim không có đúng bản đó thì lấy bản cao nhất thấp hơn.
     */
    var videoQuality: Int
        get() = sp.getInt(k("video_quality"), 0)
        set(value) = sp.edit().putInt(k("video_quality"), value).apply()

    /** Phụ đề rời ưa dùng (dexter.pw), riêng từng người xem: "vi" (mặc định), "en" hoặc "off" (tắt). */
    var subLang: String
        get() = sp.getString(k("sub_lang"), "vi") ?: "vi"
        set(value) = sp.edit().putString(k("sub_lang"), value).apply()

    /** Độ lệch phụ đề (giây, + = chữ hiện muộn hơn) đã chỉnh cho từng tập; giữ 100 tập chỉnh gần nhất. */
    private fun loadSubDelay(): LinkedHashMap<String, Double> {
        subDelayMap?.let { return it }
        val o = runCatching { JSONObject(sp.getString("sub_delay", "{}") ?: "{}") }.getOrDefault(JSONObject())
        val map = LinkedHashMap<String, Double>(o.length() * 2 + 4)
        for (k in o.keys()) {
            val v = o.optDouble(k, 0.0)
            if (!v.isNaN()) map[k] = v
        }
        subDelayMap = map
        subDelaySnapshot = HashMap(map)
        return map
    }

    fun subDelay(epUrl: String): Double {
        val snap = subDelaySnapshot ?: synchronized(cacheLock) {
            loadSubDelay()
            subDelaySnapshot!!
        }
        return snap[epUrl] ?: 0.0
    }

    fun setSubDelay(epUrl: String, seconds: Double) {
        val json = synchronized(cacheLock) {
            val map = loadSubDelay()
            map.remove(epUrl)
            if (seconds != 0.0) map[epUrl] = seconds
            if (map.size > 100) {
                val it = map.keys.iterator()
                var drop = map.size - 100
                while (drop > 0 && it.hasNext()) {
                    it.next()
                    it.remove()
                    drop--
                }
            }
            subDelaySnapshot = HashMap(map)
            mapToJson(map)
        }
        sp.edit().putString("sub_delay", json).apply()
    }

    // ---- Riêng tư ----

    /** Xem riêng: không ghi lịch sử xem và chỗ đang xem (vẫn đọc được chỗ đã lưu từ trước). Riêng từng người xem. */
    var privateMode: Boolean
        get() = sp.getBoolean(k("private_mode"), false)
        set(value) = sp.edit().putBoolean(k("private_mode"), value).apply()

    /** Tự xoá dữ liệu duyệt web khi rời app (xem AutoClear). */
    var autoClearWeb: Boolean
        get() = sp.getBoolean("auto_clear_web", false)
        set(value) = sp.edit().putBoolean("auto_clear_web", value).apply()

    /** WebView đã chạy từ lần xoá dữ liệu duyệt web gần nhất (mặc định true: chưa xoá lần nào). */
    var webDirty: Boolean
        get() = sp.getBoolean("web_dirty", true)
        set(value) = sp.edit().putBoolean("web_dirty", value).apply()

    // ---- Vị trí đang xem từng tập (giây) ----

    private fun loadPositions(pc: ProfileCache): LinkedHashMap<String, Int> {
        pc.positions?.let { return it }
        val o = runCatching { JSONObject(sp.getString(pk(pc.id, "positions"), "{}") ?: "{}") }.getOrDefault(JSONObject())
        val map = LinkedHashMap<String, Int>(o.length() * 2 + 4)
        for (k in o.keys()) map[k] = o.optInt(k, 0)
        pc.positions = map
        pc.positionsSnapshot = HashMap(map)
        pc.watchedEpisodes = HashSet(map.keys)
        return map
    }

    private fun positionsSnapshot(pc: ProfileCache = currentProfileCache()): Map<String, Int> {
        pc.positionsSnapshot?.let { return it }
        return synchronized(cacheLock) {
            loadPositions(pc)
            pc.positionsSnapshot!!
        }
    }

    /** Xem riêng: chỗ đang xem chỉ giữ trong bộ nhớ tới khi tắt app (đổi bản / lỡ thoát vẫn xem tiếp được). */
    private val privatePositions = HashMap<String, Int>()

    fun position(epUrl: String): Int {
        synchronized(cacheLock) { privatePositions[epUrl] }?.let { return it }
        return positionsSnapshot()[epUrl] ?: 0
    }

    /** Tập đã xem hết (lưu vị trí 0 khi xem tới ~90 giây cuối). */
    fun finished(epUrl: String): Boolean {
        synchronized(cacheLock) { privatePositions[epUrl] }?.let { return it == 0 }
        val snap = positionsSnapshot()
        return snap.containsKey(epUrl) && snap[epUrl] == 0
    }

    fun watchedEpisodes(): Set<String> {
        val pc = currentProfileCache()
        pc.watchedEpisodes?.let { return it }
        return synchronized(cacheLock) {
            loadPositions(pc)
            pc.watchedEpisodes!!
        }
    }

    /** Tiến độ xem (0..100%) cho từng phim trong lịch sử, tính một lần theo [watchProgressVersion] (O(1) cho UI). */
    fun watchProgressMap(): Map<String, Int> {
        val ver = watchProgressVersion
        val pc = currentProfileCache()
        pc.watchProgress?.let { (v, map) -> if (v == ver) return map }
        val hist = loadHistory(pc)
        if (hist.isEmpty()) {
            val empty = emptyMap<String, Int>()
            pc.watchProgress = ver to empty
            return empty
        }
        val pos = positionsSnapshot(pc)
        val priv = synchronized(cacheLock) { if (privatePositions.isEmpty()) emptyMap() else HashMap(privatePositions) }
        val out = HashMap<String, Int>(hist.size * 2)
        for (item in hist) {
            val privSec = priv[item.epUrl]
            val sec = privSec ?: pos[item.epUrl] ?: 0
            val fin = if (privSec != null) privSec == 0 else (pos.containsKey(item.epUrl) && pos[item.epUrl] == 0)
            val pct = when {
                fin -> 100
                sec > 0 -> ((sec / 2400f) * 100).toInt().coerceIn(15, 92)
                else -> 30
            }
            out[item.filmUrl] = pct
        }
        pc.watchProgress = ver to out
        return out
    }

    /** Tập → phim (để xoá một phim khỏi lịch sử thì xoá được cả chỗ đang xem các tập của nó). */
    private fun loadPosFilms(pc: ProfileCache): HashMap<String, String> {
        pc.posFilms?.let { return it }
        val o = runCatching { JSONObject(sp.getString(pk(pc.id, "pos_film"), "{}") ?: "{}") }.getOrDefault(JSONObject())
        val map = HashMap<String, String>(o.length() * 2 + 4)
        for (k in o.keys()) map[k] = o.optString(k)
        pc.posFilms = map
        return map
    }

    /** Tập → lúc lưu chỗ xem (ms) — đồng bộ trong nhà lấy lần lưu mới hơn. Chỗ xem lưu từ bản cũ không có. */
    private fun loadPosTimes(pc: ProfileCache): HashMap<String, Long> {
        pc.posTimes?.let { return it }
        val o = runCatching { JSONObject(sp.getString(pk(pc.id, "pos_time"), "{}") ?: "{}") }.getOrDefault(JSONObject())
        val map = HashMap<String, Long>(o.length() * 2 + 4)
        for (k in o.keys()) map[k] = o.optLong(k)
        pc.posTimes = map
        return map
    }

    fun savePosition(epUrl: String, seconds: Int, filmUrl: String) {
        if (privateMode) {
            synchronized(cacheLock) {
                privatePositions[epUrl] = seconds
                watchProgressVersion++
            }
            return
        }
        val pc = currentProfileCache()
        val (posJson, filmsJson, timesJson) = synchronized(cacheLock) {
            privatePositions.remove(epUrl)
            val pos = loadPositions(pc)
            val films = loadPosFilms(pc)
            val times = loadPosTimes(pc)
            val prevFilm = films[epUrl]
            pos.remove(epUrl)
            pos[epUrl] = seconds // LinkedHashMap giữ thứ tự chèn → khoá đầu là cũ nhất
            films[epUrl] = filmUrl
            times[epUrl] = System.currentTimeMillis()
            var evicted = false
            if (pos.size > MAX_POSITIONS) {
                val it = pos.keys.iterator()
                var drop = pos.size - MAX_POSITIONS
                while (drop > 0 && it.hasNext()) {
                    val old = it.next()
                    it.remove()
                    films.remove(old)
                    times.remove(old)
                    evicted = true
                    drop--
                }
            }
            pc.positionsSnapshot = HashMap(pos)
            pc.watchedEpisodes = HashSet(pos.keys)
            if (evicted || prevFilm != filmUrl || pc.watchedCounts == null) {
                pc.watchedCounts = buildWatchedCounts(films)
            }
            watchProgressVersion++
            Triple(mapToJson(pos), mapToJson(films), mapToJson(times))
        }
        sp.edit().putString(pk(pc.id, "positions"), posJson)
            .putString(pk(pc.id, "pos_film"), filmsJson)
            .putString(pk(pc.id, "pos_time"), timesJson).apply()
    }

    // ---- Đồng bộ trong nhà (Sync.kt) ----

    /** Máy đã ghép (JSON, xem SyncNet.peers). */
    internal var syncPeersJson: String
        get() = sp.getString("sync_peers", "[]") ?: "[]"
        set(value) = sp.edit().putString("sync_peers", value).apply()

    /** Tự đồng bộ khi mở app / xem xong (mặc định bật). */
    var syncAuto: Boolean
        get() = sp.getBoolean("sync_auto", true)
        set(value) = sp.edit().putBoolean("sync_auto", value).apply()

    /** Mốc thời gian theo khoá (lúc xoá / lúc thêm), lưu JSON {"khoá": ms}. */
    internal fun stamps(key: String): MutableMap<String, Long> {
        val o = JSONObject(sp.getString(key, "{}") ?: "{}")
        return o.keys().asSequence().associateWithTo(LinkedHashMap()) { o.optLong(it) }
    }

    internal fun stampsJson(m: Map<String, Long>): String = JSONObject(SyncMerge.tombstones(m, emptyMap()) as Map<*, *>).toString()

    /** Mã máy (ngẫu nhiên, tạo lần đầu) — máy kia nhận ra TV này qua mã này. */
    val deviceId: String
        @Synchronized get() = sp.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().lowercase().also {
            sp.edit().putString("device_id", it).apply()
        }

    /** Dữ liệu đồng bộ của người xem p. */
    fun syncProfile(p: Profile): SyncProfile {
        fun key(base: String) = pk(p.id, base)
        val hist = JSONArray(sp.getString(key("history"), "[]"))
        val pos = JSONObject(sp.getString(key("positions"), "{}") ?: "{}")
        val films = JSONObject(sp.getString(key("pos_film"), "{}") ?: "{}")
        val times = JSONObject(sp.getString(key("pos_time"), "{}") ?: "{}")
        val fol = JSONArray(sp.getString(key("follows"), "[]"))
        return SyncProfile(
            id = p.id, name = p.name,
            history = List(hist.length()) { i ->
                val o = hist.getJSONObject(i)
                SyncHistory(o.getString("film"), o.optString("title"), o.optString("poster"), o.optString("ep"),
                    o.optString("epUrl"), o.optLong("time"))
            },
            histDel = stamps(key("hist_del")),
            pos = pos.keys().asSequence().map { SyncPos(it, pos.optInt(it), films.optString(it), times.optLong(it)) }.toList(),
            follows = List(fol.length()) { i ->
                val o = fol.getJSONObject(i)
                SyncFollow(o.getString("film"), o.optString("title"), o.optString("poster"), o.optInt("count"),
                    o.optString("latest"), o.optInt("seen"), o.optLong("t"))
            },
            followDel = stamps(key("follow_del")),
        )
    }

    /** Ghi dữ liệu đã gộp cho người xem s.id. true = có thay đổi. */
    @Synchronized
    fun applySync(s: SyncProfile): Boolean {
        val p = profiles.firstOrNull { it.id == s.id } ?: return false
        // Thứ tự chỗ xem không tính (JSONObject của một số bản org.json không giữ thứ tự khoá)
        fun same(a: SyncProfile, b: SyncProfile) = a.copy(pos = a.pos.sortedBy { it.ep }) == b.copy(pos = b.pos.sortedBy { it.ep })
        if (same(syncProfile(p), s)) return false
        fun key(base: String) = pk(s.id, base)
        val hist = JSONArray()
        s.history.forEach {
            hist.put(JSONObject().put("film", it.film).put("title", it.title).put("poster", it.poster)
                .put("ep", it.ep).put("epUrl", it.epUrl).put("time", it.time))
        }
        val pos = JSONObject()
        val films = JSONObject()
        val times = JSONObject()
        s.pos.forEach {
            pos.put(it.ep, it.sec)
            films.put(it.ep, it.film)
            if (it.t > 0) times.put(it.ep, it.t)
        }
        val fol = JSONArray()
        s.follows.forEach {
            fol.put(JSONObject().put("film", it.film).put("title", it.title).put("poster", it.poster)
                .put("count", it.count).put("latest", it.latest).put("seen", it.seen).put("t", it.t))
        }
        sp.edit().putString(key("history"), hist.toString())
            .putString(key("positions"), pos.toString()).putString(key("pos_film"), films.toString())
            .putString(key("pos_time"), times.toString())
            .putString(key("follows"), fol.toString())
            .putString(key("hist_del"), stampsJson(s.histDel))
            .putString(key("follow_del"), stampsJson(s.followDel))
            .commit()
        synchronized(cacheLock) {
            if (profileCache?.id == s.id) profileCache = ProfileCache(s.id)
            watchProgressVersion++
        }
        return true
    }

    val syncSites: SyncSites get() = SyncSites(sites, stamps("sites_add"), stamps("sites_del"))

    /** Ghi danh sách trang đã gộp (không ghi lại mốc thêm / bỏ như khi người xem tự sửa). true = có thay đổi. */
    @Synchronized
    fun applySites(s: SyncSites): Boolean {
        if (s == syncSites || s.list.isEmpty()) return false
        val list = s.list.distinct()
        sp.edit().putString("sites", JSONArray(list).toString())
            .putString("sites_add", stampsJson(s.add)).putString("sites_del", stampsJson(s.del)).commit()
        synchronized(cacheLock) {
            sitesCache = list
            sitesVersion++
        }
        return true
    }

    // ---- Truyền hình (IPTV, Iptv.kt) — cùng tên khoá với bản Legacy ----

    /** Giá trị chuỗi của khoá IPTV; [own] = khoá riêng của người xem đang dùng (iptv_favs, iptv_recent). */
    fun iptvGet(key: String, own: Boolean = false): String? = sp.getString(if (own) k(key) else key, null)

    fun iptvSet(key: String, value: String?, own: Boolean = false) {
        val kk = if (own) k(key) else key
        sp.edit().apply { if (value == null) remove(kk) else putString(kk, value) }.apply()
    }

    fun iptvFlag(key: String, default: Boolean): Boolean = sp.getBoolean(key, default)

    fun setIptvFlag(key: String, on: Boolean) = sp.edit().putBoolean(key, on).apply()
}
