package vn.chimto.tv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import kotlin.math.max

/**
 * Tên trang ghi sau tên phim của trang khác (vd "Tiên Nghịch · yanhh3d"): tên ngắn, nhưng hai trang trong danh sách
 * trùng tên ngắn (hoathinh3d.ee / hoathinh3d.pw) thì ghi đủ tên miền cho khỏi lẫn.
 */
fun siteTag(host: String, sites: List<String>): String {
    if (host == Stremio.HOST) return Stremio.NAME
    // "phim.nguonc.com" → "nguonc" (nhãn đầu chỉ là chữ chung)
    val short = host.split('.').let { if (it.size > 2 && it[0] in setOf("phim", "www", "m")) it[1] else it[0] }
    val clash = sites.any { s -> Site.hostOf(s).let { it != null && it != host && it.substringBefore('.') == short } }
    return if (clash) host else short
}

class MainActivity : BaseActivity() {
    // Trang chủ: nút cảm ứng thoát app luôn (remote thì Back hai lần), gắn inline vào topBar để không che tiêu đề
    override val touchBackLabel = "Thoát"
    override val touchBackSlotId = R.id.touchBackSlot

    override fun onTouchBack() {
        PlayerActivity.closeMini()
        finish()
    }

    private enum class Kind {
        HEADER, PIP_EXPAND, PIP_CLOSE, PROFILE, HOME, SEARCH, HISTORY, FOLLOWS, IMDB, TV, CATEGORY, FILTER, SITE, WEB, CLEAR, INVITE, SETTINGS,
    }

    private data class Entry(val title: String, val kind: Kind, val url: String? = null)

    private lateinit var bodyView: ViewGroup
    private lateinit var topBar: View
    private lateinit var menu: RecyclerView
    private lateinit var grid: RecyclerView
    private lateinit var titleView: TextView
    private lateinit var topSpacer: View
    private lateinit var siteLabel: TextView
    private lateinit var search: EditText
    private lateinit var status: StatusView
    private lateinit var side: View
    private lateinit var scrim: View
    private lateinit var drawerHint: View
    private lateinit var menuTrigger: View
    private lateinit var menuTriggerIcon: ImageView
    private lateinit var menuBrandDot: View
    private lateinit var menuTriggerLabel: TextView
    private lateinit var siteTag: TextView
    private lateinit var profilePill: View
    private lateinit var profileDot: View
    private lateinit var profileName: TextView
    private lateinit var heroBackdropGroup: View
    private lateinit var heroBackdrop: ImageView
    private lateinit var heroStage: View
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroMetaRow: View
    private lateinit var heroImdb: TextView
    private lateinit var heroBadge: TextView
    private lateinit var heroChip: TextView
    private lateinit var heroExtra: TextView
    private lateinit var heroSub: TextView
    private lateinit var bottomDock: View
    private lateinit var dockHome: View
    private lateinit var dockSearch: View
    private lateinit var dockHistory: View
    private lateinit var dockSettings: View
    private var dockHidden = false

    /** Ngăn kéo điều hướng đang mở (ẩn mặc định trên cả TV lẫn điện thoại). */
    private var navOpen = false

    /** View & khoá nội dung trước khi mở ngăn kéo — đóng ngăn kéo thì khôi phục tiêu điểm chính xác. */
    private var lastContentFocus: WeakReference<View>? = null
    private var lastContentKey: String? = null

    /** Hero Spotlight đang hiển thị (debounce 110ms khi bấm remote liên tục để giữ 60fps). */
    private var heroRow: GridRow? = null
    private var heroBackdropUrl: String? = null
    private val heroUpdate = Runnable { heroRow?.let(::renderHero) }
    private var userInteracted = false
    private var focusedResumeFilmUrl: String? = null
    private val resumePrefetch = Runnable {
        val filmUrl = focusedResumeFilmUrl ?: return@Runnable
        if (isFinishing || isDestroyed) return@Runnable
        val item = Prefs.historyFor(filmUrl) ?: return@Runnable
        if (userInteracted) PlayerWarmup.warmFromResumeFocus(this)
        PlayPrefetch.prefetchResume(item.filmUrl, item.epUrl)
    }
    private val navInterpolator = DecelerateInterpolator()

    private val menuAdapter = MenuAdapter<Entry>(
        label = { it.title },
        onClick = ::onMenu,
        icon = ::entryIcon,
        isHeader = { it.kind == Kind.HEADER },
        itemKey = { e -> if (e.kind == Kind.HEADER) "hdr:${e.title}" else "${e.kind.name}:${e.url.orEmpty()}" },
    )
    private val gridAdapter = FilmGridAdapter(
        onClick = ::openFilm,
        onNearEnd = ::loadMore,
        onRemove = ::confirmRemove,
        onMore = ::openMore,
        onChip = ::toggleTopic,
        onRowMenu = ::rowMenu,
        onChannel = ::openChannel,
        onFocus = ::onCellFocused,
    )
    private lateinit var homeNote: TextView

    /**
     * Trang chủ tổng hợp: lần dựng gần nhất (feedAt = lúc tải xong); autoFresh = phim đang xem dở vừa có tập mới;
     * moreFrom = đang xem cả một hàng («Xem thêm») — Back quay lại trang chủ đúng ô đó; pendingFocus = ô cần chọn lại sau
     * khi dựng lại (vd chủ đề vừa bấm).
     */
    private var feedSnap: HomeFeed.Snapshot? = null

    /**
     * Hàng Truyền hình của trang chủ (HomeFeed.TV_ROWS: kênh vừa xem / yêu thích / trận / radio), đọc ở luồng nền (loadTv) —
     * id hàng → các kênh; hàng không có kênh thì không có trong map.
     */
    private var tvRows: Map<String, List<HomeChannel>> = emptyMap()
    private var tvToken = 0
    private var tvVersion = -1

    /** Danh sách kênh / lịch / yêu thích vừa đổi (Iptv.version) lúc đang ở trang chủ: đọc lại hàng Truyền hình. */
    private val tvChanged: () -> Unit = { if (Iptv.version != tvVersion && onHome()) loadTv() }
    private var feedAt = 0L
    private var autoFresh: List<FreshCard> = emptyList()
    private var moreFrom: String? = null
    private var pendingFocus: String? = null
    private var loadedMix: Boolean? = null
    private var loadedKids: Boolean? = null

    /** Các hàng trang chủ lúc tải (Cài đặt → Trang chủ → Các hàng): đổi thì tải lại trang chủ (hàng vừa bật cần tải). */
    private var loadedRows: String? = null

    /** Cài đặt các hàng của người xem (thứ tự / bật tắt + hàng tự thêm + nguồn tắt) — đổi thì tải lại trang chủ. */
    private fun rowsSignature() = Prefs.homeRows.joinToString(",") + "|" + Prefs.homeCustom.joinToString(",") { it.json().toString() } +
        "|" + Prefs.homeSrcOff.sorted().joinToString(",")

    /** Bố cục lần trước là cầm dọc (đổi thì trang chủ tổng hợp xếp lại). */
    private var layoutNarrow: Boolean? = null

    /**
     * Trang chủ tổng hợp: mỗi hàng là một dải vuốt ngang (◄ ► cuộn trong hàng, tới STRIP_MAX phim; ô «Xem thêm» hẹp ở cuối
     * dải) — mọi màn (TV, điện thoại cầm dọc / ngang). Trang chủ theo trang: lưới như cũ.
     */
    private val strips get() = Prefs.homeMixOn

    private var categories: List<Category> = emptyList()
    private var token = 0
    private var nextUrl: String? = null
    private var loadingMore = false
    private var loadedBase: String? = null
    private var loadedProxy: SocksConfig? = null
    private var lastBack = 0L

    /** Hàng "Xem tiếp" đang nằm đầu trang chủ (để cập nhật khi xem xong quay lại); homeToken: trang chủ đang hiện. */
    private var head: List<GridRow> = emptyList()
    private var homeToken = -1

    /** Màn "Ai đang xem?"; mainStarted: đã chọn xong người xem và tải màn chính lần đầu. */
    private lateinit var picker: ProfilePicker

    /** Màn «Ai đang xem?» đang phủ màn chính (nhắc giờ phát chờ tới khi chọn xong). */
    val pickerShown get() = ::picker.isInitialized && picker.shown
    private var mainStarted = false
    private var loadedProfile: String? = null

    /** Phim vào / ra khỏi cửa sổ nhỏ (hình trong hình): thêm / bỏ mục "Phóng to", "Tắt phim thu nhỏ" ở đầu menu. */
    private val pipChanged: () -> Unit = { if (!isFinishing && !isDestroyed) refreshMenu() }

    private fun entryIcon(e: Entry): Int = when (e.kind) {
        Kind.HOME -> R.drawable.ic_nav_home
        Kind.SEARCH -> R.drawable.ic_nav_search
        Kind.HISTORY -> R.drawable.ic_nav_history
        Kind.SETTINGS -> R.drawable.ic_nav_settings
        else -> 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bodyView = findViewById(R.id.body)
        topBar = findViewById(R.id.topBar)
        menu = findViewById(R.id.menu)
        grid = findViewById(R.id.grid)
        titleView = findViewById(R.id.title)
        topSpacer = findViewById(R.id.topSpacer)
        siteLabel = findViewById(R.id.siteLabel)
        search = findViewById(R.id.search)
        status = StatusView(findViewById(R.id.status))
        side = findViewById(R.id.side)
        scrim = findViewById(R.id.scrim)
        drawerHint = findViewById(R.id.drawerHint)
        menuTrigger = findViewById(R.id.menuTrigger)
        menuTriggerIcon = findViewById(R.id.menuTriggerIcon)
        menuBrandDot = findViewById(R.id.menuBrandDot)
        menuTriggerLabel = findViewById(R.id.menuTriggerLabel)
        siteTag = findViewById(R.id.siteTag)
        homeNote = findViewById(R.id.homeNote)
        profilePill = findViewById(R.id.profilePill)
        profileDot = findViewById(R.id.profileDot)
        profileName = findViewById(R.id.profileName)
        heroBackdropGroup = findViewById(R.id.heroBackdropGroup)
        heroBackdrop = findViewById(R.id.heroBackdrop)
        heroStage = findViewById(R.id.heroStage)
        heroKicker = findViewById(R.id.heroKicker)
        heroTitle = findViewById(R.id.heroTitle)
        heroMetaRow = findViewById(R.id.heroMetaRow)
        heroImdb = findViewById(R.id.heroImdb)
        heroBadge = findViewById(R.id.heroBadge)
        heroChip = findViewById(R.id.heroChip)
        heroExtra = findViewById(R.id.heroExtra)
        heroSub = findViewById(R.id.heroSub)

        heroBackdrop.imageAlpha = 148
        heroKicker.text = getString(R.string.app_name).uppercase()
        heroTitle.text = "Trang chủ"
        heroSub.text = "◀: Mở Menu  ·  OK: Chọn phim"
        menuTriggerIcon.imageTintList = colorStateOf(R.color.text_on_focus)
        menuTrigger.setOnClickListener { if (navOpen) closeNav(restoreFocus = true) else openNav(rememberFocus = true) }
        profilePill.setOnClickListener { picker.show(gate = false) }
        scrim.setOnClickListener { closeNav(restoreFocus = true) }

        bottomDock = findViewById(R.id.bottomDock)
        dockHome = findViewById(R.id.dockHome)
        dockSearch = findViewById(R.id.dockSearch)
        dockHistory = findViewById(R.id.dockHistory)
        dockSettings = findViewById(R.id.dockSettings)
        dockHome.setOnClickListener { openDockKind(Kind.HOME) }
        dockSearch.setOnClickListener { openDockKind(Kind.SEARCH) }
        dockHistory.setOnClickListener { openDockKind(Kind.HISTORY) }
        dockSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }

        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!Screen.narrow(this@MainActivity) || navOpen) return
                if (dy > 10 && !dockHidden) {
                    dockHidden = true
                    bottomDock.animate().translationY(dp(96).toFloat()).alpha(0f).setDuration(180).start()
                } else if ((dy < -10 || !rv.canScrollVertically(-1)) && dockHidden) {
                    dockHidden = false
                    bottomDock.animate().translationY(0f).alpha(1f).setDuration(180).start()
                }
            }
        })

        menu.layoutManager = LinearLayoutManager(this)
        menu.adapter = menuAdapter
        menu.itemAnimator = null
        menu.setHasFixedSize(true)

        grid.layoutManager = GridLayoutManager(this, gridAdapter.spanCount).apply { spanSizeLookup = gridAdapter.spanLookup }
        grid.adapter = gridAdapter
        grid.itemAnimator = null
        grid.setHasFixedSize(true)
        gridAdapter.onStripLeftBoundary = {
            if (!Screen.narrow(this) && !navOpen && !picker.shown) openNav(rememberFocus = true)
        }
        applyLayout()

        search.leaveWithUpDown()
        search.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                doSearch()
                true
            } else {
                false
            }
        }

        picker = ProfilePicker(this, ::onProfilePicked) {
            // Màn chặn cửa, người đang dùng có mã PIN: chỉ quản lý người xem (không đụng cài đặt / dữ liệu của người đó)
            startActivity(
                Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_SECTION, "profiles")
                    .putExtra(SettingsActivity.EXTRA_PROFILES_ONLY, picker.gate && Prefs.profile.locked),
            )
        }
        PlayerActivity.pipListeners += pipChanged
        takePlayKey(intent)
        // Lần đầu mở app (hoặc vừa cập nhật lên bản có màn này): miễn trừ trách nhiệm — «Đồng ý» mới vào app
        if (Disclaimer.needed()) {
            waitingDisclaimer = true
            DisclaimerActivity.open(this, gate = true)
        } else {
            begin()
        }
    }

    /** Màn miễn trừ trách nhiệm đang chặn cửa (mở app lần đầu): đồng ý xong (onResume) mới vào. */
    private var waitingDisclaimer = false

    /**
     * Kênh mở từ thông báo nhắc giờ phát (app ở nền): thông báo mở màn chính, qua màn miễn trừ trách nhiệm / «Ai đang xem?»
     * rồi mới mở kênh — mở thẳng màn Truyền hình thì qua mặt được mã PIN của người xem.
     */
    private var pendingPlayKey: String? = null

    private fun takePlayKey(i: Intent?) {
        val k = i?.getStringExtra("play_key") ?: return
        i.removeExtra("play_key")
        pendingPlayKey = k
    }

    private fun runPendingPlay() {
        val k = pendingPlayKey ?: return
        if (waitingDisclaimer || picker.shown || !mainStarted) return
        pendingPlayKey = null
        mainHandler.postDelayed({ if (!isFinishing) LiveActivity.playKey(this, k) }, 300)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        takePlayKey(intent)
    }

    private fun begin() {
        // Nhà nhiều người xem: hỏi "Ai đang xem?" trước khi tải (mỗi người một trang phim, lịch sử riêng)
        if (ProfileUi.mustAsk()) picker.show(gate = true) else startMain()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout() // điện thoại xoay ngang / dọc
    }

    private fun safeHorizontalDp(narrow: Boolean) = if (narrow) 12 else 44

    /**
     * Bố cục toàn chiều rộng (100% bề ngang trên TV — ngăn kéo menu nổi trượt đè lên khi mở, không co giãn lưới).
     * Điện thoại cầm dọc giữ thanh nút ☰ nhỏ gọn + bottom dock nổi; TV ngang dùng vùng an toàn overscan 44dp / 20dp +
     * Dynamic Cinema Hero Spotlight trên trang chủ.
     */
    private fun applyLayout() {
        val narrow = Screen.narrow(this)
        val widthDp = resources.configuration.screenWidthDp.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()

        side.animate().cancel()
        scrim.animate().cancel()
        val drawerW = if (narrow) minOf(dp(300), dp(widthDp.coerceAtLeast(320) - 56)) else dp(272)
        side.layoutParams = FrameLayout.LayoutParams(drawerW, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.START).apply {
            if (narrow) setMargins(0, 0, 0, 0) else setMargins(dp(24), dp(20), 0, dp(20))
        }
        if (narrow) side.setBackgroundColor(colorOf(R.color.surface)) else side.setBackgroundResource(R.drawable.bg_nav_drawer)
        side.translationX = if (navOpen) 0f else -drawerW.toFloat()
        side.visibility = if (navOpen) View.VISIBLE else View.GONE
        scrim.alpha = if (navOpen) 1f else 0f
        scrim.visibility = if (navOpen) View.VISIBLE else View.GONE
        drawerHint.visibility = if (narrow) View.GONE else View.VISIBLE

        if (narrow) {
            bottomDock.visibility = View.VISIBLE
            bottomDock.animate().cancel()
            bottomDock.translationY = 0f
            bottomDock.alpha = 1f
            dockHidden = false
            menuTriggerLabel.visibility = View.GONE
            menuBrandDot.visibility = View.GONE
            topBar.setPaddingRelative(dp(12), dp(10), dp(12), dp(8))
            titleView.textSize = 20f
            (search.layoutParams as LinearLayout.LayoutParams).setMargins(dp(12), dp(2), dp(12), dp(10))
        } else {
            bottomDock.visibility = View.GONE
            dockHidden = false
            menuTriggerLabel.visibility = View.VISIBLE
            menuBrandDot.visibility = View.VISIBLE
            topBar.setPaddingRelative(dp(44), dp(20), dp(44), dp(6))
            titleView.textSize = 22f
            (search.layoutParams as LinearLayout.LayoutParams).setMargins(dp(44), dp(4), dp(44), dp(10))
            // Hero Stage giữ vùng chữ ~65% bên trái để ảnh nền điện ảnh toả sáng bên phải
            val heroEndPad = dp((widthDp * 0.30f).toInt().coerceIn(140, 320))
            heroStage.setPaddingRelative(dp(44), dp(4), heroEndPad, dp(8))
        }
        syncDock()

        // Toàn bề ngang: TV 960dp trừ 88dp overscan còn 872dp → 6 cột lưới / 6.35 thẻ trên dải ngang; điện thoại dọc → 3 cột
        val safeHDp = safeHorizontalDp(narrow)
        val usableDp = (widthDp - safeHDp * 2).coerceAtLeast(300)
        val span = if (narrow) max(3, usableDp / 120) else max(4, usableDp / 140)
        val stripW = (dp(usableDp) / (span + 0.35f)).toInt()
        val changed = span != gridAdapter.spanCount || (grid.layoutManager as GridLayoutManager).spanCount != span ||
            narrow != layoutNarrow || stripW != gridAdapter.stripCellWidth
        layoutNarrow = narrow
        gridAdapter.spanCount = span
        (grid.layoutManager as GridLayoutManager).spanCount = span
        syncChromeAndGridPadding(stripW)
        if (changed && mainStarted && homeToken == token) {
            if (Prefs.homeMixOn && moreFrom == null && feedSnap != null) relayoutFeed() else refreshHead()
        }
        grid.setItemViewCacheSize(gridAdapter.spanCount * 3)
    }

    /** Đồng bộ Hero Spotlight, thanh trên cùng và khoảng đệm lưới (dải ngang tràn viền ↔ lưới nhiều cột có lề overscan). */
    private fun syncChromeAndGridPadding(stripW: Int = gridAdapter.stripCellWidth) {
        val narrow = Screen.narrow(this)
        val showHero = !narrow && onHome()
        val isStripLayout = onHome() && strips
        val safeH = dp(safeHorizontalDp(narrow))

        heroBackdropGroup.visibility = if (showHero) View.VISIBLE else View.GONE
        heroStage.visibility = if (showHero) View.VISIBLE else View.GONE
        titleView.visibility = if (showHero) View.GONE else View.VISIBLE
        topSpacer.visibility = if (showHero) View.VISIBLE else View.GONE
        homeNote.visibility = if (showHero && Prefs.homeMixOn) View.VISIBLE else View.GONE
        siteTag.visibility = if (narrow || !showHero) View.VISIBLE else View.GONE
        profilePill.visibility = if (narrow) View.GONE else View.VISIBLE
        menuTriggerLabel.text = if (showHero) getString(R.string.app_name) else "${getString(R.string.app_name)} · Menu"

        val padBottom = dp(if (narrow) 92 else 22)
        if (isStripLayout) {
            grid.setPadding(0, dp(2), 0, padBottom)
            gridAdapter.updateStripMetrics(stripW, safeH)
        } else {
            val sidePad = (safeH - dp(5)).coerceAtLeast(0)
            grid.setPadding(sidePad, dp(8), sidePad, padBottom)
            gridAdapter.updateStripMetrics(stripW, 0)
        }
    }

    // Màn chính trên điện thoại cầm dọc: không hiện nút "Thoát" (đã có ☰ và nút Back)
    override val touchBackHidden get() = Screen.narrow(this)

    // ---- Ngăn kéo điều hướng ẩn / trượt (TV & điện thoại) ----

    private fun drawerWidthPx(): Int {
        val lpW = side.layoutParams?.width ?: 0
        return if (lpW > 0) lpW else side.width.takeIf { it > 0 } ?: dp(272)
    }

    private fun openNav(rememberFocus: Boolean = true) {
        if (navOpen || picker.shown) return
        if (rememberFocus) {
            val cur = currentFocus
            lastContentFocus = if (cur != null && isDescendantOf(cur, bodyView)) WeakReference(cur) else null
            lastContentKey = focusedKey()
        } else {
            lastContentFocus = null
            lastContentKey = null
        }
        navOpen = true
        bodyView.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        val offX = -(drawerWidthPx() + dp(32)).toFloat()
        scrim.animate().cancel()
        scrim.alpha = 0f
        scrim.visibility = View.VISIBLE
        scrim.animate().alpha(1f).setDuration(160L).setInterpolator(navInterpolator).start()

        side.animate().cancel()
        side.visibility = View.VISIBLE
        side.translationX = offX
        side.animate().translationX(0f).setDuration(180L).setInterpolator(navInterpolator).start()

        val activeIdx = menuAdapter.items.indexOf(menuAdapter.active)
            .takeIf { it >= 0 }
            ?: menuAdapter.items.indexOfFirst { it.kind != Kind.HEADER }.coerceAtLeast(0)
        (menu.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(max(0, activeIdx - 3), 0)
        menu.post {
            if (!navOpen) return@post
            val target = menu.findViewHolderForAdapterPosition(activeIdx)?.itemView
                ?: (0 until menu.childCount).map { menu.getChildAt(it) }.firstOrNull { it.isFocusable }
            target?.focusForRemote()
        }
    }

    private fun closeNav(restoreFocus: Boolean = true) {
        if (!navOpen) return
        navOpen = false
        bodyView.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        val offX = -(drawerWidthPx() + dp(32)).toFloat()
        scrim.animate().cancel()
        scrim.animate().alpha(0f).setDuration(150L).withEndAction {
            if (!navOpen) scrim.visibility = View.GONE
        }.start()

        side.animate().cancel()
        side.animate().translationX(offX).setDuration(150L).setInterpolator(navInterpolator).withEndAction {
            if (!navOpen) side.visibility = View.GONE
        }.start()

        val savedView = lastContentFocus?.get()
        val savedKey = lastContentKey
        lastContentFocus = null
        lastContentKey = null
        if (!restoreFocus) return

        bodyView.post {
            if (navOpen || picker.shown) return@post
            when {
                savedView != null && savedView.isAttachedToWindow && savedView.isShown && savedView.isFocusable -> {
                    savedView.focusForRemote()
                }
                savedKey != null -> focusKeyAfterSubmit(savedKey)
                else -> focusContentFallback()
            }
        }
    }

    private fun focusContentFallback() {
        if (search.visibility == View.VISIBLE) {
            search.focusForRemote()
            return
        }
        val first = gridAdapter.firstFilmPosition()
        if (first >= 0) {
            val h = grid.findViewHolderForAdapterPosition(first)
            if (h is FilmGridAdapter.StripHolder) {
                val cell = h.list.findViewHolderForAdapterPosition(0)?.itemView
                if (cell != null) {
                    cell.focusForRemote()
                    return
                }
            } else if (h != null) {
                h.itemView.focusForRemote()
                return
            }
        }
        if (!TouchUi.active) menuTrigger.focusForRemote()
    }

    private fun isDescendantOf(child: View, parent: View): Boolean {
        var p: View? = child
        while (p != null) {
            if (p === parent) return true
            p = p.parent as? View
        }
        return false
    }

    /** Kiểm tra xem view đang có tiêu điểm có nằm sát mép trái nội dung không (nhấn ◀ để mở ngăn kéo TV). */
    private fun isAtLeftBoundary(v: View?): Boolean {
        if (v == null) return false
        if (v === menuTrigger || v.id == R.id.statusRetry) return true
        if (v === search) return search.selectionStart <= 0 && search.selectionEnd <= 0
        // Đang trong dải ngang (StripList)?
        var cur: View? = v
        var strip: StripList? = null
        var stripChild: View? = null
        while (cur != null && cur !== bodyView) {
            val p = cur.parent as? View
            if (p is StripList) {
                strip = p
                stripChild = cur
                break
            }
            cur = p
        }
        if (strip != null && stripChild != null) {
            return strip.getChildAdapterPosition(stripChild) == 0
        }
        // Đang là ô trực tiếp trong lưới (GridLayoutManager)?
        cur = v
        var gridChild: View? = null
        while (cur != null && cur !== bodyView) {
            val p = cur.parent as? View
            if (p === grid) {
                gridChild = cur
                break
            }
            cur = p
        }
        if (gridChild != null) {
            val pos = grid.getChildAdapterPosition(gridChild)
            if (pos >= 0) return gridAdapter.spanLookup.getSpanIndex(pos, gridAdapter.spanCount) == 0
        }
        return false
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && !userInteracted) {
            userInteracted = true
            if (focusedResumeFilmUrl != null) {
                mainHandler.removeCallbacks(resumePrefetch)
                mainHandler.postDelayed(resumePrefetch, RESUME_PREFETCH_DEBOUNCE_MS)
            }
        }
        keyUsed(e)
        if (PlayerActivity.mediaKey(e)) return true
        if (escapeAsBack(e)) return true
        if (!picker.shown && !Screen.narrow(this)) {
            if (navOpen) {
                if (e.action == KeyEvent.ACTION_DOWN) {
                    when (e.keyCode) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            closeNav(restoreFocus = true)
                            return true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> return true // khóa mép trái ngăn kéo
                    }
                }
            } else if (e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && isAtLeftBoundary(currentFocus)) {
                openNav(rememberFocus = true)
                return true
            }
        }
        if (super.dispatchKeyEvent(e)) return true
        // Phím MENU không bị thẻ phim (sửa hàng / xoá) chặn → bật / tắt ngăn kéo điều hướng
        if (!picker.shown && e.keyCode == KeyEvent.KEYCODE_MENU) {
            if (e.action == KeyEvent.ACTION_UP) {
                if (navOpen) closeNav(restoreFocus = true) else openNav(rememberFocus = true)
            }
            return true
        }
        return false
    }

    // ---- Dynamic Cinema Hero Spotlight (TV Home) ----

    private fun onCellFocused(row: GridRow) {
        if (row is FilmRow && row.resume) {
            if (row.film.url != focusedResumeFilmUrl) {
                focusedResumeFilmUrl = row.film.url
                mainHandler.removeCallbacks(resumePrefetch)
                mainHandler.postDelayed(resumePrefetch, RESUME_PREFETCH_DEBOUNCE_MS)
            }
        } else if (focusedResumeFilmUrl != null) {
            focusedResumeFilmUrl = null
            mainHandler.removeCallbacks(resumePrefetch)
        }
        if (Screen.narrow(this) || !onHome()) return
        if (row == heroRow) return
        heroRow = row
        mainHandler.removeCallbacks(heroUpdate)
        mainHandler.postDelayed(heroUpdate, HERO_DEBOUNCE_MS)
    }

    private fun seedHero(rows: List<GridRow>) {
        if (Screen.narrow(this) || !onHome()) return
        val first = findFirstHeroCandidate(rows) ?: return
        val cur = heroRow
        if (cur == null || !containsRow(rows, cur)) {
            heroRow = first
            mainHandler.removeCallbacks(heroUpdate)
            renderHero(first)
        }
    }

    private fun findFirstHeroCandidate(rows: List<GridRow>): GridRow? {
        for (r in rows) {
            when (r) {
                is FilmRow, is ChannelCell -> return r
                is StripRow -> r.cells.firstOrNull { it is FilmRow || it is ChannelCell }?.let { return it }
                else -> Unit
            }
        }
        return null
    }

    private fun containsRow(rows: List<GridRow>, target: GridRow): Boolean {
        val tk = keyOf(target) ?: return false
        for (r in rows) {
            if (keyOf(r) == tk) return true
            if (r is StripRow && r.cells.any { keyOf(it) == tk }) return true
        }
        return false
    }

    private fun rowTitleFor(rowId: String?): String? {
        if (rowId == null) return null
        val match = gridAdapter.items.firstOrNull { (it as? HeaderRow)?.row == rowId } as? HeaderRow
        if (match != null) return match.title
        return when (rowId) {
            "new-eps" -> "Có tập mới"
            "continue" -> "Xem tiếp"
            else -> HomeFeed.TV_ROWS.firstOrNull { it.first == rowId }?.second
        }
    }

    private fun renderHero(row: GridRow) {
        if (isFinishing || isDestroyed || Screen.narrow(this) || !onHome()) return
        when (row) {
            is FilmRow -> {
                val f = row.film
                val kicker = when {
                    row.resume -> "XEM TIẾP"
                    row.follow -> "PHIM THEO DÕI"
                    else -> rowTitleFor(row.row)?.uppercase() ?: "NỔI BẬT"
                }
                heroKicker.text = kicker
                heroTitle.text = f.title

                val imdbText = f.imdb?.label
                heroImdb.text = imdbText
                heroImdb.visibility = if (imdbText.isNullOrEmpty()) View.GONE else View.VISIBLE

                heroBadge.text = f.badge
                heroBadge.visibility = if (f.badge.isNullOrEmpty()) View.GONE else View.VISIBLE

                heroChip.text = row.chip
                heroChip.visibility = if (row.chip.isNullOrEmpty()) View.GONE else View.VISIBLE

                val extra = buildFilmExtra(row)
                heroExtra.text = extra
                heroExtra.visibility = if (extra.isEmpty()) View.GONE else View.VISIBLE
                heroMetaRow.visibility = if (
                    heroImdb.visibility == View.VISIBLE || heroBadge.visibility == View.VISIBLE ||
                    heroChip.visibility == View.VISIBLE || heroExtra.visibility == View.VISIBLE
                ) View.VISIBLE else View.GONE

                val prog = gridAdapter.progressOf(f.url)
                val cachedDesc = Site.cachedDetail(f.url)?.description?.trim()?.takeIf { it.isNotEmpty() }
                heroSub.text = when {
                    row.resume && prog > 0 -> "Đang xem dở $prog%  ·  OK: Xem tiếp ngay  ·  ◀: Mở Menu"
                    cachedDesc != null -> cachedDesc
                    else -> "OK: Xem chi tiết  ·  ◀: Mở Menu  ·  Giữ OK / Menu: Tuỳ chọn hàng"
                }
                loadHeroBackdrop(f.poster)
            }
            is ChannelCell -> {
                val c = row.ch
                val now = nowSec()
                heroKicker.text = "TRUYỀN HÌNH  ·  ${c.group.uppercase()}"
                heroTitle.text = if (c.num.isEmpty()) c.name else "${c.num}  ${c.name}"
                heroImdb.visibility = View.GONE
                val matchLine = IptvParse.matchLine(c.kick, c.dur, c.nolink, now)
                val prog = c.progs.nowAt(now)
                val next = c.progs.nextAt(now)
                val pill = when {
                    matchLine != null -> matchLine
                    c.radio -> "Radio"
                    c.vod -> "VOD"
                    else -> "Trực tiếp"
                }
                heroBadge.text = pill
                heroBadge.visibility = View.VISIBLE
                heroChip.visibility = View.GONE
                heroExtra.text = prog?.let { "${IptvParse.clock(it.s)}–${IptvParse.clock(it.e)}  ·  ${it.t}" }.orEmpty()
                heroExtra.visibility = if (heroExtra.text.isNotEmpty()) View.VISIBLE else View.GONE
                heroMetaRow.visibility = View.VISIBLE
                heroSub.text = next?.let { "Tiếp theo: ${IptvParse.clock(it.s)} ${it.t}" }
                    ?: "OK: Phát kênh ngay  ·  ◀: Mở Menu"
            }
            is MoreRow -> {
                heroKicker.text = "DANH SÁCH ĐẦY ĐỦ"
                heroTitle.text = row.title
                heroImdb.visibility = View.GONE
                heroBadge.text = when {
                    row.tv -> "Truyền hình"
                    row.count > 0 -> "${row.count} phim"
                    else -> "Xem tất cả"
                }
                heroBadge.visibility = View.VISIBLE
                heroChip.visibility = View.GONE
                heroExtra.visibility = View.GONE
                heroMetaRow.visibility = View.VISIBLE
                heroSub.text = "OK: Mở toàn bộ danh sách  ·  ◀: Mở Menu"
            }
            else -> Unit
        }
    }

    private fun buildFilmExtra(row: FilmRow): String {
        val parts = ArrayList<String>(4)
        val year = row.links.firstNotNullOfOrNull { it.year }
        if (year != null) parts += year.toString()
        val tags = row.links.firstNotNullOfOrNull { it.tags }
        if (tags != null) {
            tags.countries.take(1).forEach { parts += ApiSite.countryName(it) }
            tags.genres.take(3).forEach { parts += ApiSite.genreName(it) }
        }
        return parts.joinToString(" · ")
    }

    private fun loadHeroBackdrop(url: String?) {
        if (url.isNullOrBlank() || url == heroBackdropUrl) return
        heroBackdropUrl = url
        ImageLoader.load(heroBackdrop, url, maxWidth = 480)
    }

    private fun startMain() {
        mainStarted = true
        loadedProfile = Prefs.profileId
        showSiteLabel()
        rebuildMenu()
        onMenu(homeEntry())
        PlayerWarmup.warmAfterHomeSettled(this)
    }

    private fun homeEntry() = menuAdapter.items.first { it.kind == Kind.HOME }

    override fun onDestroy() {
        mainHandler.removeCallbacks(heroUpdate)
        mainHandler.removeCallbacks(resumePrefetch)
        PlayerActivity.pipListeners -= pipChanged
        searchRun = null
        super.onDestroy()
    }

    override fun onPause() {
        SyncNet.onApplied = null
        Iptv.unlisten(tvChanged)
        super.onPause()
    }

    /** Đồng bộ trong nhà vừa nhận dữ liệu mới từ iPad / iPhone: vẽ lại hàng Xem tiếp / lịch sử / theo dõi. */
    private fun syncApplied() {
        if (!mainStarted || picker.shown) return
        when {
            menuAdapter.active?.kind == Kind.HISTORY -> showHistory(focusFirst = false)
            menuAdapter.active?.kind == Kind.FOLLOWS -> showFollows(focusFirst = false)
            homeToken == token -> refreshHead()
        }
        refreshMenu()
    }

    override fun onResume() {
        super.onResume()
        if (waitingDisclaimer) {
            if (Disclaimer.needed()) return
            waitingDisclaimer = false
            begin()
        }
        Updater.autoCheck(this)
        SyncNet.onApplied = ::syncApplied
        SyncNet.syncSoon(1500)
        // Quay lại app sau ≥ 30 phút không dùng: hỏi lại người xem (TV dùng chung cả nhà)
        if (ProfileUi.mustPick || (AppUse.idleReturn(this) && ProfileUi.mustAsk())) {
            ProfileUi.mustPick = false
            picker.show(gate = true)
        }
        if (picker.shown) {
            picker.refresh()
            return
        }
        if (!mainStarted) {
            startMain()
            runPendingPlay()
            return
        }
        runPendingPlay()
        showSiteLabel()
        val active = menuAdapter.active
        if (loadedProfile != Prefs.profileId ||
            (loadedBase != null && (loadedBase != Prefs.baseUrl || loadedProxy != Prefs.proxyConfig())) ||
            (loadedMix != null && loadedMix != Prefs.homeMixOn) || (loadedKids != null && loadedKids != Prefs.kids)
        ) {
            reloadSite()
        } else if (homeToken == token && moreFrom == null && loadedRows != null && loadedRows != rowsSignature()) {
            showHome()
        } else if (homeToken == token && moreFrom == null && Prefs.homeMixOn && System.currentTimeMillis() - feedAt > FEED_REFRESH) {
            showHome()
        } else if (active?.kind == Kind.HISTORY) {
            showHistory(focusFirst = false)
        } else if (active?.kind == Kind.FOLLOWS) {
            showFollows(focusFirst = false)
        } else if (homeToken == token) {
            refreshHead()
        }
        refreshMenu()
        if (homeToken == token || active?.kind == Kind.FOLLOWS) Follows.check(this, done = ::onFollowsChecked)
        Iptv.listen(tvChanged)
        if (onHome()) loadTv()
        if (!PlayerWarmup.hasWarmWebView()) PlayerWarmup.warmAfterHomeSettled(this)
    }

    /** Chọn xong người xem ở màn "Ai đang xem?" (đã nhập đúng mã PIN nếu có). */
    private fun onProfilePicked(p: Profile) {
        val changed = p.id != Prefs.profileId
        ProfileUi.switchTo(p)
        picker.hide()
        when {
            !mainStarted -> startMain()
            changed -> reloadSite()
            else -> focusContentFallback()
        }
        if (changed) toast("Người xem: ${p.name}")
        runPendingPlay()
    }

    /** Back ở màn "Ai đang xem?": xem tiếp bằng người đang dùng — trừ khi người đó có mã PIN và màn này đang chặn cửa. */
    private fun closePicker() {
        if (picker.gate && Prefs.profile.locked) {
            PlayerActivity.closeMini()
            finish()
            return
        }
        picker.hide()
        if (!mainStarted) startMain() else focusContentFallback()
        runPendingPlay()
    }

    /** Tên trang đang dùng + thông tin người xem trên thanh trên cùng. */
    private fun showSiteLabel() {
        val siteText = (Site.hostOf(Prefs.baseUrl)?.let(Site::displayName) ?: "") +
            (if (AppProxy.active) "  ·  proxy" else "") +
            if (Prefs.privateMode) "  ·  xem riêng" else ""
        siteLabel.text = siteText
        siteTag.text = siteText
        val p = Prefs.profile
        profileName.text = p.name
        profileDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ProfileUi.color(p))
            setStroke(dp(1), Color.WHITE)
        }
    }

    private fun reloadSite() {
        loadedProfile = Prefs.profileId
        heroRow = null
        heroBackdropUrl = null
        heroBackdrop.setImageDrawable(null)
        showSiteLabel()
        categories = emptyList()
        rebuildMenu()
        onMenu(homeEntry())
    }

    /**
     * Chọn trang phim trong danh sách (sửa danh sách trong Cài đặt). Mở ra là đo cùng lúc mọi trang: tải trang chủ
     * mất bao lâu, đọc được bao nhiêu phim, kèm điểm video của các lần xem trước.
     */
    private fun pickSite() {
        val sites = Prefs.sites
        val missing = Prefs.missingPresets
        val names = sites.map { Site.hostOf(it) ?: it }
        val checks = arrayOfNulls<Result<SiteCheck>>(sites.size)
        val labels = (
            names.indices.map { siteLabel(names[it], null, false) } +
                missing.map { "＋ Thêm lại: ${Site.hostOf(it) ?: it}" } + "＋ Thêm trang khác…"
            ).toMutableList()
        val adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_single_choice, labels) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as android.widget.CheckedTextView
                if (v.tag == null) v.tag = v.checkMarkDrawable ?: return v
                v.checkMarkDrawable = if (position < sites.size) v.tag as android.graphics.drawable.Drawable else null
                return v
            }
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Chọn trang phim")
            .setSingleChoiceItems(adapter, sites.indexOf(Prefs.baseUrl)) { d, which ->
                d.dismiss()
                when {
                    which < sites.size -> if (sites[which] != Prefs.baseUrl) {
                        Prefs.baseUrl = sites[which]
                        reloadSite()
                    }
                    which < sites.size + missing.size -> useNewSite(missing[which - sites.size])
                    else -> addSiteDialog()
                }
            }
            .setNeutralButton("Sửa tên miền…") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
            .show()
        for (i in sites.indices) {
            background({ Site.check(sites[i]) }) { r ->
                if (!dialog.isShowing) return@background
                checks[i] = r
                val ok = checks.withIndex().filter { (it.value?.getOrNull()?.films ?: 0) > 0 }
                val fastest = ok.minByOrNull { it.value!!.getOrThrow().ms }?.index.takeIf { ok.size >= 2 }
                for (j in sites.indices) labels[j] = siteLabel(names[j], checks[j], j == fastest)
                adapter.notifyDataSetChanged()
            }
        }
    }

    /** Thêm trang vào danh sách rồi chuyển sang trang đó. */
    private fun useNewSite(url: String) {
        val had = Prefs.sites.firstOrNull { SitePaste.key(it) == SitePaste.key(url) }
        val site = had ?: url
        Prefs.addSite(site)
        Prefs.baseUrl = site
        reloadSite()
        toast(
            if (had != null) "Đã chuyển sang ${Site.hostOf(site)} (đã có trong danh sách trang phim)."
            else "Đã thêm ${Site.hostOf(site)} vào danh sách trang phim.",
        )
    }

    /**
     * Gõ / dán tên miền trang mới (trang kiểu yanhh3d / HaLim / PhimMoi…): một trang → thêm rồi chuyển sang trang đó như trước;
     * dán nhiều trang (mỗi dòng một trang) → chỉ thêm vào danh sách, không đổi trang đang dùng.
     */
    private fun addSiteDialog() {
        val input = EditText(this).apply {
            hint = SitePaste.HINT
            isSingleLine = false
            minLines = 2
            maxLines = 6
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_VARIATION_URI or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            leaveWithUpDown()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val d = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Thêm trang phim")
            .setView(box)
            .setPositiveButton("Thêm", null)
            .setNegativeButton("Huỷ") { _, _ -> hideKeyboard(input) }
            .create()
        d.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        fun submit() {
            val text = input.text.toString()
            val split = Prefs.splitSites(text)
            when {
                split.sites.isEmpty() -> input.showError(SitePaste.noneText(0))
                split.sites.size == 1 -> {
                    hideKeyboard(input)
                    d.dismiss()
                    useNewSite(split.sites[0])
                }
                else -> {
                    val r = Prefs.addSites(text)
                    if (r.added.isEmpty()) {
                        input.showError(SitePaste.noneText(r.existing))
                        return
                    }
                    hideKeyboard(input)
                    d.dismiss()
                    toast(SitePaste.addedText(r).removeSuffix(".") + " — chọn trong «Đổi trang phim».")
                }
            }
        }
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
            input.requestFocus()
        }
        d.show()
    }

    /** Thể loại / quốc gia đã tải của trang đang dùng (đổi trang thì tải lại). */
    private var filters: Pair<String, Pair<List<Category>, List<Category>>>? = null

    private fun pickFilter(entry: Entry) {
        val base = Prefs.baseUrl
        val cached = filters?.takeIf { it.first == base }?.second
        if (cached == null) toast("Đang tải danh sách…")
        background({ cached ?: if (ApiSite.isKnown(base)) ApiSite.filters(base) else NextSite.filters(base) }) { r ->
            r.onSuccess { f ->
                filters = base to f
                val list = if (entry.url == "genre") f.first else f.second
                if (list.isEmpty()) {
                    toast("Trang không có danh sách này.")
                    return@onSuccess
                }
                AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(entry.title.trimEnd('…'))
                    .setItems(list.map { it.title }.toTypedArray()) { _, which ->
                        val c = list[which]
                        menuAdapter.active = entry
                        syncDock()
                        titleView.text = c.title
                        search.visibility = View.GONE
                        moreFrom = null
                        showList(c.url)
                    }
                    .show()
            }.onFailure { toast("Không tải được danh sách: ${it.friendly()}") }
        }
    }

    /** Xoá nhanh cookie + dữ liệu duyệt web ngay từ menu (Cài đặt có nút tương tự, kèm xoá ảnh đã lưu). */
    private fun confirmClearBrowsingData() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Xoá dữ liệu duyệt web?")
            .setMessage(
                "Xoá cookie, dữ liệu các trang đã lưu và bộ nhớ đệm của trình duyệt trong app.\n" +
                    "Lịch sử xem, chỗ đang xem dở, cài đặt và proxy giữ nguyên.",
            )
            .setPositiveButton("Xoá") { _, _ -> BrowsingData.clear(this) { toast("Đã xoá cookie và dữ liệu duyệt web.") } }
            .setNegativeButton("Huỷ", null)
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    /** vd "yanhh3d.ee  —  0,4 s · 36 phim · video mượt  ★ nhanh nhất" */
    private fun siteLabel(host: String, check: Result<SiteCheck>?, fastest: Boolean): String {
        val parts = ArrayList<String>()
        when {
            check == null -> parts += "đang đo…"
            check.isFailure -> parts += "✗ không vào được"
            else -> check.getOrThrow().let {
                parts += "%.1f s".format(it.ms / 1000.0).replace('.', ',')
                parts += if (it.films > 0) "${it.films} phim" else "không đọc được phim"
            }
        }
        PlayStats.siteSummary(host)?.let { parts += it }
        return Site.displayName(host) + "  —  " + parts.joinToString(" · ") + if (fastest) "  ★ nhanh nhất" else ""
    }

    /** Dựng lại menu nếu có mục đổi tên (số phim có tập mới, người xem, phim đang thu nhỏ). */
    private fun refreshMenu() {
        if (menuAdapter.items.map { it.title } != menuEntries().map { it.title }) rebuildMenu()
    }

    private fun menuEntries(): List<Entry> {
        val items = mutableListOf<Entry>()
        PlayerActivity.pipTitle?.let {
            items += Entry("▶ Phóng to: $it", Kind.PIP_EXPAND)
            items += Entry("✕ Tắt phim thu nhỏ", Kind.PIP_CLOSE)
        }
        items += Entry("Người xem: ${Prefs.profile.name}", Kind.PROFILE)
        items += Entry("Trang chủ", Kind.HOME)
        items += Entry("Tìm kiếm", Kind.SEARCH)
        items += Entry("Lịch sử xem", Kind.HISTORY)
        items += Entry(followsTitle(), Kind.FOLLOWS)
        items += Entry("Điểm IMDb cao", Kind.IMDB)
        items += Entry("Truyền hình · Radio", Kind.TV)

        val hasFilter = NextSite.isKnown(Prefs.baseUrl) || ApiSite.isKnown(Prefs.baseUrl)
        if (categories.isNotEmpty() || hasFilter) {
            val hostLabel = Site.hostOf(Prefs.baseUrl)?.let(Site::displayName)?.uppercase() ?: "DANH MỤC"
            items += Entry("DANH MỤC · $hostLabel", Kind.HEADER)
            categories.forEach { items += Entry(it.title, Kind.CATEGORY, it.url) }
            if (hasFilter) {
                items += Entry("Thể loại…", Kind.FILTER, "genre")
                items += Entry(if (Dexter.isSite(Prefs.baseUrl)) "Thập niên…" else "Quốc gia…", Kind.FILTER, "country")
            }
        }
        items += Entry("TIỆN ÍCH", Kind.HEADER)
        items += Entry("Đổi trang phim", Kind.SITE)
        items += Entry("Duyệt web", Kind.WEB)
        items += Entry("Xoá dữ liệu web", Kind.CLEAR)
        items += Entry(Invite.TITLE, Kind.INVITE)
        items += Entry("Cài đặt", Kind.SETTINGS)
        return items
    }

    private fun rebuildMenu() {
        val items = menuEntries()
        val active = menuAdapter.active
        menuAdapter.submit(items)
        menuAdapter.active = items.firstOrNull { it.kind == active?.kind && it.url == active?.url }
        syncDock()
    }

    private fun openDockKind(kind: Kind) {
        val entry = menuAdapter.items.firstOrNull { it.kind == kind } ?: when (kind) {
            Kind.HOME -> Entry("Trang chủ", Kind.HOME)
            Kind.SEARCH -> Entry("Tìm kiếm", Kind.SEARCH)
            Kind.HISTORY -> Entry("Đang xem", Kind.HISTORY)
            else -> return
        }
        onMenu(entry)
    }

    private fun syncDock() {
        if (dockHidden && Screen.narrow(this)) {
            dockHidden = false
            bottomDock.animate().cancel()
            bottomDock.translationY = 0f
            bottomDock.alpha = 1f
        }
        val activeKind = menuAdapter.active?.kind
        val activeTint = android.content.res.ColorStateList.valueOf(colorOf(R.color.brand))
        val dimTint = android.content.res.ColorStateList.valueOf(colorOf(R.color.text_dim))
        val activeText = colorOf(R.color.text)
        val dimText = colorOf(R.color.text_dim)
        fun bindTab(tab: View, iconId: Int, labelId: Int, selected: Boolean) {
            tab.isSelected = selected
            findViewById<ImageView>(iconId).imageTintList = if (selected) activeTint else dimTint
            findViewById<TextView>(labelId).apply {
                setTextColor(if (selected) activeText else dimText)
                setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
            }
        }
        bindTab(dockHome, R.id.dockHomeIcon, R.id.dockHomeLabel, activeKind == Kind.HOME || activeKind == null)
        bindTab(dockSearch, R.id.dockSearchIcon, R.id.dockSearchLabel, activeKind == Kind.SEARCH)
        bindTab(dockHistory, R.id.dockHistoryIcon, R.id.dockHistoryLabel, activeKind == Kind.HISTORY)
        bindTab(dockSettings, R.id.dockSettingsIcon, R.id.dockSettingsLabel, false)
    }

    private fun followsTitle(): String {
        val n = Prefs.follows.count { it.newCount > 0 }
        return if (n > 0) "Theo dõi ($n mới)" else "Phim theo dõi"
    }

    /** Vừa kiểm xong phim theo dõi: phim nào có tập mới thì báo, cập nhật menu / hàng "Có tập mới". */
    private fun onFollowsChecked(fresh: List<Follow>) {
        rebuildMenu()
        when {
            menuAdapter.active?.kind == Kind.FOLLOWS -> showFollows(focusFirst = false)
            homeToken == token -> refreshHead()
        }
        if (fresh.isNotEmpty()) {
            toast(
                "Có tập mới: " + fresh.take(3).joinToString(", ") { "${it.title} (${it.latest})" } +
                    if (fresh.size > 3) "…" else "",
            )
        }
    }

    private fun onMenu(entry: Entry) {
        if (entry.kind == Kind.HEADER) return
        val closesOnly = entry.kind in setOf(
            Kind.PIP_EXPAND, Kind.PIP_CLOSE, Kind.PROFILE, Kind.WEB, Kind.SETTINGS,
            Kind.INVITE, Kind.TV, Kind.SITE, Kind.CLEAR, Kind.FILTER,
        )
        closeNav(restoreFocus = closesOnly)
        when (entry.kind) {
            Kind.PIP_EXPAND -> {
                PlayerActivity.expandPip(this)
                return
            }
            Kind.PIP_CLOSE -> {
                PlayerActivity.closePip()
                return
            }
            Kind.PROFILE -> {
                picker.show(gate = false)
                return
            }
            Kind.WEB -> {
                startActivity(Intent(this, WebActivity::class.java))
                return
            }
            Kind.SETTINGS -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                return
            }
            Kind.INVITE -> {
                InviteActivity.open(this)
                return
            }
            Kind.TV -> {
                TvActivity.open(this)
                return
            }
            Kind.SITE -> {
                pickSite()
                return
            }
            Kind.CLEAR -> {
                confirmClearBrowsingData()
                return
            }
            Kind.FILTER -> {
                pickFilter(entry)
                return
            }
            else -> Unit
        }
        menuAdapter.active = entry
        syncDock()
        titleView.text = entry.title
        search.visibility = if (entry.kind == Kind.SEARCH) View.VISIBLE else View.GONE
        moreFrom = null
        when (entry.kind) {
            Kind.HOME -> showHome()
            Kind.SEARCH -> {
                token++
                syncChromeAndGridPadding()
                gridAdapter.clear()
                status.message("Gõ tên phim cần tìm rồi nhấn OK / Enter — app tìm cùng lúc trên mọi trang trong danh sách.")
                search.focusForRemote()
                showKeyboard(search)
            }
            Kind.HISTORY -> {
                showHistory(focusFirst = true)
            }
            Kind.FOLLOWS -> {
                showFollows(focusFirst = true)
                Follows.check(this, done = ::onFollowsChecked)
            }
            Kind.IMDB -> showList("imdb:top") { ImdbTop.page(Prefs.kids) }
            Kind.CATEGORY -> showList(entry.url!!)
            else -> Unit
        }
    }

    /** Danh mục KKPhim đang xếp theo điểm IMDb (nút «Điểm IMDb cao» ở đầu danh mục). */
    private var imdbSorted = false

    /** Hai nút đầu danh mục KKPhim: «Mới cập nhật» / «Điểm IMDb cao» (xếp vài trang đầu của mục theo IMDb). */
    private fun sortChips(): List<GridRow> = listOf(
        ChipRow("sort:new", "Mới cập nhật", !imdbSorted),
        ChipRow("sort:imdb", "Điểm IMDb cao", imdbSorted),
        NoteRow(
            if (imdbSorted) "Xếp theo điểm IMDb (có tính số lượt chấm) trong khoảng 320 phim mới cập nhật của mục này."
            else "Phim mới cập nhật — chọn «Điểm IMDb cao» để xếp theo điểm IMDb.",
        ),
    )

    private fun sortList(imdb: Boolean) {
        val url = menuAdapter.active?.url ?: return
        imdbSorted = imdb
        pendingFocus = "chip:" + if (imdb) "sort:imdb" else "sort:new"
        if (imdb) showList(url) { ImdbTop.forList(url) } else showList(url)
    }

    private fun showHome() {
        loadedMix = Prefs.homeMixOn
        loadedKids = Prefs.kids
        loadedRows = rowsSignature()
        loadTv()
        if (Prefs.homeMixOn) {
            showMixHome()
            return
        }
        autoFresh = emptyList()
        val t = ++token
        homeToken = t
        syncChromeAndGridPadding()
        val base = Prefs.baseUrl
        loadedProxy = Prefs.proxyConfig()
        nextUrl = null
        gridAdapter.clear()
        status.loading("Đang tải trang chủ ${Site.hostOf(base)}…")
        background({ Site.home(base) }) { r ->
            if (t != token) return@background
            r.onSuccess { home ->
                home.movedTo?.let {
                    Prefs.replaceSite(base, it)
                    showSiteLabel()
                    toast("Trang đã chuyển sang ${Site.hostOf(it)} — đã tự cập nhật link.")
                }
                loadedBase = Prefs.baseUrl
                if (home.categories.isNotEmpty() && home.categories != categories) {
                    categories = home.categories
                    rebuildMenu()
                }
                val rows = home.sections.flatMap { s -> listOf(HeaderRow(s.title)) + s.films.map { FilmRow(it) } }
                if (rows.isEmpty()) {
                    status.message(
                        "Không đọc được danh sách phim. Có thể trang đã đổi giao diện — thử mục «Duyệt web».",
                        ::showHome,
                    )
                } else {
                    status.hide()
                    head = headRows()
                    homeToken = t
                    val all = head + rows
                    syncChromeAndGridPadding()
                    gridAdapter.submit(all, focusFirst = true)
                    seedHero(all)
                    Follows.check(this, done = ::onFollowsChecked)
                }
            }.onFailure {
                loadedBase = base
                status.message("Không tải được trang chủ.\n${it.friendly()}", ::showHome)
            }
        }
    }

    /** Một lượt tải trang chủ tổng hợp: t = token; shown = đã hiện gì đó (trang lần trước / bản lưu); fresh = đã có bản mới. */
    private class FeedRun(val t: Int, val refreshing: Boolean) {
        val startedAt = System.currentTimeMillis()
        var shown = refreshing
        var fresh = false
    }

    private fun debugFeed(run: FeedRun, step: String) {
        if (BuildConfig.DEBUG) android.util.Log.d("ChimToFeed", "$step sau ${System.currentTimeMillis() - run.startedAt} ms")
    }

    /**
     * Trang chủ tổng hợp: 1) hiện ngay trang chủ lần trước của người xem (một tệp nhỏ), 2) lập kế hoạch ở luồng nền,
     * 3) chưa có trang lần trước thì dựng từ bản lưu từng nguồn, 4) tải mới mọi nguồn rồi cập nhật mượt bằng DiffUtil.
     */
    private fun showMixHome() {
        val refreshing = homeToken == token && feedSnap != null && !gridAdapter.isEmpty
        val run = FeedRun(++token, refreshing)
        homeToken = run.t
        nextUrl = null
        loadedBase = Prefs.baseUrl
        loadedProxy = Prefs.proxyConfig()
        syncChromeAndGridPadding()
        homeNote.text = "Đang làm mới…"
        if (!run.refreshing) {
            gridAdapter.clear()
            status.loading("Đang tải trang chủ…")
        }
        val pid = Prefs.profileId
        background({ if (run.refreshing) null else HomeFeed.last(pid) }) { lr ->
            if (run.t != token) return@background
            lr.getOrNull()?.let {
                run.shown = showSnapshot(run.t, it, first = true)
                debugFeed(run, "trang chủ lần trước")
            }
            planFeed(run)
        }
    }

    private fun planFeed(run: FeedRun) {
        background({ HomeFeed.plan() }) { pr ->
            if (run.t != token) return@background
            val plan = pr.getOrElse {
                if (!run.shown) status.message("Không tải được trang chủ.\n${it.friendly()}", ::showHome)
                return@background
            }
            homeNote.text = "Đang làm mới ${plan.src.count} nguồn…"
            if (!run.shown) {
                status.loading("Đang tải trang chủ từ ${plan.src.count} nguồn…")
                background({ HomeFeed.cached(plan) }) { r ->
                    debugFeed(run, "bản lưu từng nguồn")
                    if (run.t != token || run.fresh) return@background
                    r.getOrNull()?.let { run.shown = showSnapshot(run.t, it, first = true) }
                }
            }
            background({
                HomeFeed.loadProgressive(plan) { partial ->
                    mainHandler.post {
                        if (run.t != token || run.fresh || isFinishing || isDestroyed) return@post
                        if (showSnapshot(run.t, partial, first = !run.shown, progressive = true)) {
                            run.shown = true
                            debugFeed(run, "cập nhật dần")
                        }
                    }
                }
            }) { r ->
                if (run.t != token) return@background
                run.fresh = true
                debugFeed(run, "tải xong")
                r.onSuccess {
                    feedAt = System.currentTimeMillis()
                    showSnapshot(run.t, it, first = !run.shown)
                    followLate(run.t, it, 0)
                }.onFailure {
                    if (!run.shown) status.message("Không tải được trang chủ.\n${it.friendly()}", ::showHome)
                }
            }
        }
    }

    /**
     * Nguồn chậm (TV yếu đọc trang web mất 10–15 giây) về muộn: cứ 4 giây xem bản lưu của chúng đã mới chưa, có thì dựng lại
     * trang (DiffUtil giữ nguyên ô đang chọn). Thôi sau 5 lần — dòng trạng thái ghi «chậm, dùng bản lưu».
     */
    private fun followLate(t: Int, snap: HomeFeed.Snapshot, tries: Int) {
        if (!snap.pending) return
        if (tries >= LATE_TRIES) {
            if (t == token) homeNote.text = kidsNote(snap.noteGaveUp)
            return
        }
        mainHandler.postDelayed({
            if (t != token || isFinishing || isDestroyed) return@postDelayed
            background({ HomeFeed.late(snap) }) { r ->
                if (t != token) return@background
                val next = r.getOrNull()
                if (next != null) showSnapshot(t, next, first = false)
                followLate(t, next ?: snap, tries + 1)
            }
        }, LATE_STEP)
    }

    /** Hiện một lần dựng trang chủ tổng hợp; first = chọn ô đầu / pendingFocus. false nếu không có gì. */
    private fun showSnapshot(t: Int, snap: HomeFeed.Snapshot, first: Boolean, progressive: Boolean = false): Boolean {
        feedSnap = snap
        nextUrl = null
        autoFresh = snap.fresh
        homeNote.text = kidsNote(snap.note)
        snap.movedTo?.let { (old, new) ->
            if (old == Prefs.baseUrl) {
                Prefs.replaceSite(old, new)
                loadedBase = new
                showSiteLabel()
                toast("Trang đã chuyển sang ${Site.hostOf(new)} — đã tự cập nhật link.")
            }
        }
        snap.categories?.let {
            if (it.isNotEmpty() && it != categories) {
                categories = it
                rebuildMenu()
            }
        }
        val body = feedRows(snap)
        val headNow = headRows()
        if (body.isEmpty() && headNow.isEmpty()) {
            if (!snap.fromCache && !progressive) status.message("Không tải được phim từ nguồn nào.\n${snap.note}", ::showHome)
            return false
        }
        status.hide()
        head = headNow
        homeToken = t
        syncChromeAndGridPadding()
        val rows = head + body
        val explicitFocus = pendingFocus
        pendingFocus = null
        gridAdapter.submit(rows, focusFirst = first && explicitFocus == null && !navOpen)
        if (explicitFocus != null) focusKeyAfterSubmit(explicitFocus)
        seedHero(rows)
        if (!snap.fromCache && !progressive) Follows.check(this, done = ::onFollowsChecked)
        return true
    }

    /** Dòng trạng thái trang chủ; hồ sơ trẻ em ghi thêm ở đầu cho người lớn biết đang ở chế độ này. */
    private fun kidsNote(note: String) = if (Prefs.kids) "Hồ sơ trẻ em · $note" else note

    /** Khoá của ô đang chọn trong lưới (địa chỉ phim / id hàng «Xem thêm» / id chủ đề). */
    private fun focusedKey(): String? {
        val child = grid.focusedChild ?: return null
        val row = gridAdapter.items.getOrNull(grid.getChildAdapterPosition(child))
        if (row is StripRow) {
            val list = child as? RecyclerView ?: return null
            val i = list.focusedChild?.let { list.getChildAdapterPosition(it) } ?: return null
            return keyOf(row.cells.getOrNull(i))
        }
        return keyOf(row)
    }

    private fun keyOf(r: GridRow?): String? = when (r) {
        is FilmRow -> r.film.url
        is MoreRow -> "more:" + r.key
        is ChipRow -> "chip:" + r.id
        is ChannelCell -> "tv:${r.slot}:${r.ch.key}"
        else -> null
    }

    private fun focusKeyAfterSubmit(key: String) {
        val rows = gridAdapter.items
        var i = rows.indexOfFirst { keyOf(it) == key }
        var j = -1
        if (i < 0) {
            i = rows.indexOfFirst { r -> r is StripRow && r.cells.any { keyOf(it) == key } }
            if (i >= 0) j = (rows[i] as StripRow).cells.indexOfFirst { keyOf(it) == key }
        }
        if (i < 0) i = gridAdapter.firstFilmPosition()
        if (i < 0) return
        if (j >= 0) {
            val stripKey = (rows[i] as StripRow).key
            if (!TouchUi.active) gridAdapter.stripFocus = stripKey to j
            grid.post {
                (grid.layoutManager as GridLayoutManager).scrollToPositionWithOffset(max(0, i - 1), 0)
                grid.post {
                    val h = grid.findViewHolderForAdapterPosition(i) as? FilmGridAdapter.StripHolder ?: return@post
                    h.list.scrollToPosition(j)
                    h.list.post { h.list.findViewHolderForAdapterPosition(j)?.itemView?.focusForRemote() }
                }
            }
            return
        }
        grid.post {
            grid.scrollToPosition(i)
            grid.post { grid.findViewHolderForAdapterPosition(i)?.itemView?.focusForRemote() }
        }
    }

    /**
     * Xoay máy (cầm dọc ↔ ngang), sửa nhanh các hàng: xếp lại trang chủ tổng hợp từ lần tải gần nhất (trang chủ theo trang:
     * chỉ đầu trang), giữ ô đang chọn (focusKey).
     */
    private fun relayoutFeed(focusKey: String? = focusedKey()) {
        val snap = feedSnap
        if (snap == null || !Prefs.homeMixOn) {
            val inStrip = grid.focusedChild?.let { gridAdapter.items.getOrNull(grid.getChildAdapterPosition(it)) } is StripRow
            refreshHead()
            if (inStrip) focusKeyAfterSubmit(focusKey ?: "")
            return
        }
        head = headRows()
        val all = head + feedRows(snap)
        gridAdapter.submit(all, focusFirst = false)
        if (focusKey != null) focusKeyAfterSubmit(focusKey)
        seedHero(all)
    }

    /** Đang ở trang chủ (không phải «Xem thêm», mục khác, kết quả tìm). */
    private fun onHome() = homeToken == token && moreFrom == null

    /**
     * Sửa nhanh một hàng trang chủ (Menu / giữ OK trên phim của hàng hoặc ô «Xem thêm»; cảm ứng: giữ tên hàng): ẩn, chuyển
     * lên / xuống, mở «Các hàng…» / «Nguồn…». Hồ sơ trẻ em: hỏi mã PIN phụ huynh trước (nếu đã đặt).
     */
    private fun rowMenu(rowId: String) {
        if (!onHome()) return
        if (Prefs.kids) ProfileUi.parentUnlock(this, "Mã PIN phụ huynh để sửa trang chủ") { showRowMenu(rowId) } else showRowMenu(rowId)
    }

    private fun showRowMenu(rowId: String) {
        val arranged = feedSnap?.takeIf { Prefs.homeMixOn }?.let { HomeFeed.arrangeSlots(it.rows) } ?: emptyList()
        val (title, slot) = when (rowId) {
            "new-eps" -> "Có tập mới" to rowId
            "continue" -> "Xem tiếp" to rowId
            in HomeFeed.TV_IDS -> HomeFeed.TV_ROWS.first { it.first == rowId }.second to rowId
            else -> arranged.firstOrNull { it.first.id == rowId }?.let { it.first.title to it.second } ?: return
        }
        if (slot == "topics") return
        val shown = gridAdapter.items.mapNotNull { r ->
            val id = (r as? HeaderRow)?.row ?: return@mapNotNull null
            if (id in HomeFeed.TV_IDS || id in HomeFeed.HEAD_ROWS) id else arranged.firstOrNull { it.first.id == id }?.second
        }
        val next = nextRowKey(rowId)
        HomeRowsUi.rowMenu(
            this, title, slot, shown,
            changed = { hidden ->
                loadedRows = rowsSignature()
                if (hidden) relayoutFeed(next ?: "") else relayoutFeed()
            },
            closed = ::afterHomeSettings,
        )
    }

    /** Ô cần chọn sau khi ẩn hàng [rowId]: ô đầu của hàng kế (hàng cuối: hàng trên). */
    private fun nextRowKey(rowId: String): String? {
        val items = gridAdapter.items
        val heads = items.indices.filter { (items[it] as? HeaderRow)?.row != null }
        val k = heads.indexOfFirst { (items[it] as HeaderRow).row == rowId }
        if (k < 0) return null
        val target = heads.getOrNull(k + 1) ?: heads.getOrNull(k - 1) ?: return null
        return items.drop(target + 1).firstNotNullOfOrNull { r -> if (r is StripRow) keyOf(r.cells.firstOrNull()) else keyOf(r) }
    }

    // ---- Hàng Truyền hình ----

    /** Các hàng Truyền hình đang bật của người xem (hồ sơ trẻ em: không có trận / radio). */
    private fun tvIds(): Set<String> = HomeFeed.rowPrefs()
        .filter { (id, on) -> on && id in HomeFeed.TV_IDS && !(Prefs.kids && id in HomeFeed.ADULT_ROWS) }
        .map { it.first }.toSet()

    /**
     * Đọc các hàng Truyền hình ở luồng nền; khác lần trước thì xếp lại trang chủ (giữ ô đang chọn).
     */
    private fun loadTv() {
        val ids = tvIds()
        val t = ++tvToken
        tvVersion = Iptv.version
        background({ if (ids.isEmpty()) emptyMap() else Iptv.homeRows(ids, STRIP_MAX) }) { r ->
            if (t != tvToken) return@background
            val m = r.getOrDefault(emptyMap())
            if (m == tvRows) return@background
            val focus = focusedKey()
            tvRows = m
            if (!onHome()) return@background
            if (Prefs.homeMixOn && feedSnap != null) {
                relayoutFeed(focus)
            } else {
                refreshHead()
                if (focus != null && focus.startsWith("tv:")) focusKeyAfterSubmit(focus)
            }
        }
    }

    /** Một hàng Truyền hình: tiêu đề + dải ô kênh, ô cuối «Xem thêm» mở màn Truyền hình. Không có kênh → không có hàng. */
    private fun tvRow(id: String): List<GridRow> {
        val chans = tvRows[id].orEmpty()
        if (chans.isEmpty() || id !in tvIds()) return emptyList()
        val title = HomeFeed.TV_ROWS.first { it.first == id }.second
        val more = MoreRow(id, title, 0, tv = true)
        val key = "tv:$id:${chans.first().key}"
        return listOf(HeaderRow(title, more, row = id), StripRow(key, chans.map { ChannelCell(id, it) } + more))
    }

    private fun openChannel(cell: ChannelCell) {
        val c = cell.ch
        val active = Iptv.activeList?.id
        when {
            c.id >= 0 && c.listId == active && cell.slot == "tv-favs" -> LiveActivity.open(this, ChannelFilter(favs = true), -1, c.id)
            c.id >= 0 && c.listId == active -> LiveActivity.open(this, ChannelFilter(), -1, c.id)
            else -> LiveActivity.playKey(this, c.key, c.listId)
        }
    }

    /** Đóng hộp «Các hàng…» / «Nguồn…» mở từ trang chủ: cài đặt đổi thì xếp lại / tải hàng mới (giữ ô đang chọn). */
    private fun afterHomeSettings() {
        if (onHome() && loadedRows != rowsSignature()) showHome()
    }

    /** Hộp xoá phim / bỏ theo dõi mở từ đầu trang chủ: thêm nút «Ẩn hàng này» (hồ sơ trẻ em: cần mã PIN phụ huynh). */
    private fun hideHeadButton(b: AlertDialog.Builder, slot: String, title: String): AlertDialog.Builder {
        if (!onHome()) return b
        return b.setNeutralButton("Ẩn hàng này") { _, _ ->
            val hide = {
                HomeFeed.saveRows(HomeFeed.hide(HomeFeed.rowPrefs(), slot))
                loadedRows = rowsSignature()
                relayoutFeed("")
                toast("Đã ẩn hàng «$title» — bật lại trong Cài đặt → Trang chủ → Các hàng trên trang chủ.")
            }
            if (Prefs.kids) ProfileUi.parentUnlock(this, "Mã PIN phụ huynh để sửa trang chủ") { hide() } else hide()
        }
    }

    /** Các hàng phim của trang chủ tổng hợp (dưới «Có tập mới» / «Xem tiếp»): mỗi hàng một dải ngang, ô cuối «Xem thêm». */
    private fun feedRows(snap: HomeFeed.Snapshot): List<GridRow> {
        val out = ArrayList<GridRow>()
        val span = gridAdapter.spanCount
        if (Prefs.history.isEmpty() && !Prefs.kids) {
            out += HeaderRow("Chọn vài chủ đề bạn thích — trang chủ sẽ gợi ý theo đó (OK để chọn / bỏ)")
            val on = Prefs.homeTopics
            HomeFeed.TOPICS.forEach { (id, label) -> out += ChipRow(id, label, id in on) }
        }
        val arranged = HomeFeed.arrangeSlots(snap.rows)
        for (p in HomeFeed.placeTv(arranged.map { it.second }, tvRows.keys)) {
            if (p is HomeFeed.Placed.Tv) {
                out += tvRow(p.id)
                continue
            }
            val row = arranged[(p as HomeFeed.Placed.Film).i].first
            val n = row.cards.size
            if (strips) {
                val more = if (n > STRIP_MAX || row.more != null) MoreRow(row.id, row.title, if (row.more != null) 0 else n) else null
                out += HeaderRow(row.title, more, row = row.id)
                out += StripRow(row.id, row.cards.take(STRIP_MAX).map { FilmRow(it.film, chip = it.chip, links = it.links, row = row.id) } + listOfNotNull(more))
                continue
            }
            out += HeaderRow(row.title, row = row.id)
            val show = if (n > span) row.cards.take(span - 1) else row.cards
            show.forEach { c -> out += FilmRow(c.film, chip = c.chip, links = c.links, row = row.id) }
            if (n > span) out += MoreRow(row.id, row.title, if (row.more != null) 0 else n)
        }
        return out
    }

    /** «Xem thêm»: cả hàng (danh sách có phân trang của nguồn nếu có, không thì mọi phim đã gộp). Back quay lại trang chủ. */
    private fun openMore(m: MoreRow) {
        if (m.key in HomeFeed.TV_IDS) {
            TvActivity.open(this, favs = m.key == "tv-favs")
            return
        }
        val row = feedSnap?.rows?.firstOrNull { it.id == m.key } ?: return
        moreFrom = m.key
        titleView.text = row.title
        syncChromeAndGridPadding()
        if (row.more != null) {
            showList(row.more)
        } else {
            token++
            nextUrl = null
            status.hide()
            gridAdapter.submit(row.cards.map { FilmRow(it.film, chip = it.chip, links = it.links) }, focusFirst = true)
        }
    }

    /** Back từ «Xem thêm»: dựng lại trang chủ từ lần tải gần nhất (không tải lại), chọn đúng ô «Xem thêm» vừa bấm. */
    private fun backFromMore(): Boolean {
        val key = moreFrom ?: return false
        moreFrom = null
        val snap = feedSnap ?: return false
        titleView.text = homeEntry().title
        pendingFocus = "more:$key"
        showSnapshot(++token, snap, first = true)
        return true
    }

    /** Chọn / bỏ một chủ đề (người xem chưa có lịch sử) rồi tải lại trang chủ, giữ ô chủ đề đang chọn. */
    private fun toggleTopic(c: ChipRow) {
        if (c.id.startsWith("sort:")) return sortList(c.id == "sort:imdb")
        val set = Prefs.homeTopics.toMutableSet()
        if (!set.add(c.id)) set.remove(c.id)
        Prefs.homeTopics = set
        pendingFocus = "chip:" + c.id
        feedSnap?.let { showSnapshot(token, it, first = true) }
        showHome()
    }

    private fun showList(url: String, loader: () -> FilmPage = { Site.list(url) }) {
        val t = ++token
        nextUrl = null
        syncChromeAndGridPadding()
        val sortable = ImdbTop.canRank(url) && menuAdapter.active?.kind == Kind.CATEGORY
        if (!sortable || menuAdapter.active?.url != url) imdbSorted = false
        gridAdapter.clear()
        status.loading()
        background(loader) { r ->
            if (t != token) return@background
            r.onSuccess { page ->
                nextUrl = page.nextUrl
                val films = if (page.sections.isNotEmpty()) {
                    page.sections.flatMap { s -> listOf(HeaderRow(s.title)) + s.films.map { FilmRow(it) } }
                } else {
                    page.films.map { FilmRow(it) }
                }
                val head = (if (sortable) sortChips() else emptyList()) + listOfNotNull(page.note?.let { NoteRow(it) })
                if (films.isEmpty() && !sortable) {
                    status.message(if (url == "imdb:top") "Chưa có phim nào đủ lượt chấm IMDb." else "Không có phim nào.")
                } else {
                    status.hide()
                    val focus = pendingFocus
                    pendingFocus = null
                    gridAdapter.submit(
                        head + films.ifEmpty { listOf(NoteRow("Không có phim nào đủ lượt chấm IMDb trong mục này.")) },
                        focusFirst = focus == null,
                    )
                    if (focus != null) focusKeyAfterSubmit(focus)
                }
            }.onFailure { status.message("Không tải được danh sách.\n${it.friendly()}") { showList(url, loader) } }
        }
    }

    private fun loadMore() {
        val url = nextUrl ?: return
        if (loadingMore) return
        loadingMore = true
        val t = token
        background({ Site.list(url) }) { r ->
            loadingMore = false
            if (t != token) return@background
            r.onSuccess {
                nextUrl = it.nextUrl
                gridAdapter.append(it.films.map { f -> FilmRow(f) })
            }.onFailure {
                nextUrl = null
                toast("Không tải thêm được: ${it.friendly()}")
            }
        }
    }

    /**
     * Một lần tìm mọi trang. queue: trang chưa hỏi (theo thứ tự danh sách, trang đang dùng trước); running: trang đang hỏi
     * (tối đa SEARCH_AT_ONCE); rows = các hàng kết quả đã hiện (không kể dòng ghi chú).
     */
    private class SearchRun(val token: Int, val query: String, sites: List<String>) {
        val queue = ArrayDeque(sites)
        val running = ArrayList<String>()
        val empty = ArrayList<String>()
        val failed = ArrayList<String>()
        val rows = ArrayList<GridRow>()
    }

    private var searchRun: SearchRun? = null

    private companion object {
        /** Hỏi cùng lúc tối đa 3 trang (TV box yếu: mỗi trang một kết nối HTTPS + đọc HTML). */
        const val SEARCH_AT_ONCE = 3

        /** Mỗi trang chờ tối đa 12 giây kể từ lúc bắt đầu hỏi trang đó (không vào được thì thôi, nhường chỗ trang khác). */
        const val SEARCH_TIMEOUT = 12_000L

        /** Trang chủ tổng hợp: quay lại app sau 20 phút thì tải mới. */
        const val FEED_REFRESH = 20 * 60_000L

        /** Chờ nguồn chậm về muộn: 5 lần, mỗi lần 4 giây. */
        const val LATE_TRIES = 5
        const val LATE_STEP = 4_000L

        /** Số phim tối đa một dải vuốt ngang (còn lại xem ở «Xem thêm»). */
        const val STRIP_MAX = 12

        /** Chờ remote dừng di chuyển 110ms mới tải ảnh nền Hero Spotlight (giữ 60fps khi lướt nhanh). */
        const val HERO_DEBOUNCE_MS = 110L

        /** Chờ remote dừng trên thẻ «Xem tiếp» 200ms rồi làm ấm WebView + tải sẵn tập đang xem dở. */
        const val RESUME_PREFETCH_DEBOUNCE_MS = 200L
    }

    /**
     * Tìm trên mọi trang trong danh sách, cùng lúc tối đa 3 trang: kết quả trang nào về trước hiện trước (không chờ trang
     * chậm / không vào được), dòng cuối ghi trang đang tìm / không có phim / không trả lời.
     */
    private fun doSearch() {
        val q = search.text.toString().trim()
        if (q.isEmpty()) return
        hideKeyboard(search)
        titleView.text = "Tìm: $q (mọi trang)"
        val t = ++token
        nextUrl = null
        syncChromeAndGridPadding()
        gridAdapter.clear()
        val sites = (listOf(Prefs.baseUrl) + Prefs.sites).distinct()
        val run = SearchRun(t, q, sites)
        searchRun = run
        status.loading("Đang tìm «$q» trên ${sites.size} trang…")
        startSearches(run)
    }

    private fun searchLive(run: SearchRun) = searchRun === run && token == run.token && !isFinishing && !isDestroyed

    /** Hỏi tiếp các trang đang chờ cho tới khi đủ SEARCH_AT_ONCE trang đang hỏi. */
    private fun startSearches(run: SearchRun) {
        while (run.running.size < SEARCH_AT_ONCE && run.queue.isNotEmpty()) {
            val base = run.queue.removeFirst()
            val host = Site.hostOf(base) ?: base
            run.running += host
            Thread {
                val r = runCatching { Site.search(run.query, base) }
                mainHandler.post { siteSearched(run, host, r) }
            }.apply { isDaemon = true }.start()
            mainHandler.postDelayed({ siteSearched(run, host, null) }, SEARCH_TIMEOUT)
        }
    }

    /** Một trang trả lời (r) hoặc quá giờ (r = null). Về muộn sau khi đã quá giờ / lần tìm khác thì bỏ. */
    private fun siteSearched(run: SearchRun, host: String, r: Result<FilmPage>?) {
        if (!searchLive(run) || !run.running.remove(host)) return
        val films = r?.getOrNull()?.let { p -> (p.films + p.sections.flatMap { it.films }).distinctBy { it.url } }
        when {
            films == null -> run.failed += host
            films.isEmpty() -> run.empty += host
        }
        startSearches(run)
        showSearch(run, if (films.isNullOrEmpty()) emptyList() else listOf(HeaderRow("$host — ${films.size} phim")) + films.map { FilmRow(it) })
    }

    private fun showSearch(run: SearchRun, added: List<GridRow>) {
        val notes = ArrayList<String>()
        val waiting = run.running + run.queue.map { Site.hostOf(it) ?: it }
        if (waiting.isNotEmpty()) notes += "Đang tìm: ${waiting.joinToString(", ")}…"
        if (run.empty.isNotEmpty()) notes += "Không có phim: ${run.empty.joinToString(", ")}"
        if (run.failed.isNotEmpty()) notes += "Không trả lời: ${run.failed.joinToString(", ")}"
        val note = notes.takeIf { it.isNotEmpty() }?.let { NoteRow(it.joinToString("   ·   ")) }
        val before = run.rows.size
        run.rows += added
        if (run.rows.isEmpty()) {
            val text = notes.joinToString("\n")
            when {
                waiting.isNotEmpty() -> status.loading("Đang tìm «${run.query}»…\n$text")
                run.empty.isEmpty() -> status.message("Không tìm được — các trang không trả lời.\n${notes.joinToString("\n")}", ::doSearch)
                else -> status.message("Không tìm thấy phim nào tên «${run.query}».\n$text")
            }
            return
        }
        status.hide()
        if (before == 0) gridAdapter.submit(run.rows + listOfNotNull(note), focusFirst = true)
        else gridAdapter.replaceTail(before, added + listOfNotNull(note))
    }

    /**
     * Đầu trang chủ: "Có tập mới" (phim theo dõi vừa ra tập; trang chủ tổng hợp: cả phim đang xem dở vừa có tập mới ở bất
     * kỳ nguồn nào) rồi "Xem tiếp" (phim xem gần nhất, mọi trang).
     */
    private fun headRows(): List<GridRow> {
        val rows = ArrayList<GridRow>()
        val fresh = Prefs.follows.filter { it.newCount > 0 }
        val followed = Prefs.follows.map { KkPhim.norm(it.title) }.toSet()
        val auto = if (!Prefs.homeMixOn) emptyList() else autoFresh.filter { (Prefs.seenEp(it.key) ?: -1.0) < it.ep && it.key !in followed }
        val strips = strips
        val on = HomeFeed.rowPrefs().filter { it.second }.map { it.first }.toSet()
        if ((fresh.isNotEmpty() || auto.isNotEmpty()) && "new-eps" in on) {
            rows += HeaderRow("Có tập mới", row = "new-eps")
            val cells = fresh.map { FilmRow(followFilm(it), removable = true, follow = true) } +
                auto.map { FilmRow(it.card.film, chip = it.card.chip, links = it.card.links, row = "new-eps") }
            if (strips) rows += StripRow("head-new", cells) else rows += cells
        }
        val items = if ("continue" in on) Prefs.history.take(if (strips) STRIP_MAX else gridAdapter.spanCount) else emptyList()
        if (items.isNotEmpty()) {
            rows += HeaderRow("Xem tiếp", row = "continue")
            val cells = items.map { FilmRow(historyFilm(it), resume = true, removable = true) }
            if (strips) rows += StripRow("head-continue", cells) else rows += cells
        }
        if (!(Prefs.homeMixOn && feedSnap != null)) {
            for (p in HomeFeed.placeTv(emptyList(), tvRows.keys)) if (p is HomeFeed.Placed.Tv) rows += tvRow(p.id)
        }
        return rows
    }

    /** vd badge "Tập 166 mới", "+3 · Tập 168", hoặc tập mới nhất khi đã xem hết. */
    private fun followFilm(f: Follow): Film {
        val badge = when (f.newCount) {
            0 -> f.latest
            1 -> "${f.latest} mới"
            else -> "+${f.newCount} · ${f.latest}"
        }
        return Film(f.filmUrl, f.title, f.poster, badge.ifEmpty { null })
    }

    private fun showFollows(focusFirst: Boolean) {
        token++
        nextUrl = null
        syncChromeAndGridPadding()
        val items = Prefs.follows.sortedByDescending { it.newCount > 0 }
        if (items.isEmpty()) {
            gridAdapter.clear()
            status.message("Chưa theo dõi phim nào.\nMở một phim rồi chọn «＋ Theo dõi» — trang chủ sẽ báo khi phim có tập mới.")
            return
        }
        status.hide()
        gridAdapter.submit(items.map { FilmRow(followFilm(it), removable = true, follow = true) }, focusFirst)
    }

    /** Phim trong lịch sử; phim của trang khác ghi thêm tên trang (vd hai bản "Tiên Nghịch" ở hai trang). */
    private fun historyFilm(h: HistoryItem): Film {
        val host = Site.hostOf(h.filmUrl)
        if (host == null || host == Site.hostOf(Prefs.baseUrl)) return Film(h.filmUrl, h.title, h.poster, h.epTitle)
        return Film(h.filmUrl, "${h.title} · ${siteTag(host, Prefs.sites)}", h.poster, h.epTitle)
    }

    private fun refreshHead() {
        val rows = headRows()
        if (rows == head) {
            gridAdapter.refreshProgress()
            heroRow?.let(::renderHero)
            return
        }
        val focused = grid.focusedChild?.let { grid.getChildAdapterPosition(it) } ?: -1
        val focusedFilm = (head.getOrNull(focused) as? FilmRow)?.film?.url
        val target = when {
            focusedFilm == null -> -1
            else -> rows.indexOfFirst { (it as? FilmRow)?.film?.url == focusedFilm }.takeIf { it >= 0 }
                ?: focused.coerceAtMost(rows.size - 1).takeIf { it >= 1 }
        }
        val nearTop = focused < head.size + gridAdapter.spanCount + 1
        gridAdapter.replaceHead(head.size, rows)
        head = rows
        seedHero(gridAdapter.items)
        grid.post {
            if (nearTop) grid.scrollToPosition(0)
            grid.post {
                val pos = target ?: gridAdapter.firstFilmPosition().takeIf { focusedFilm != null } ?: return@post
                if (pos >= 0) grid.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
            }
        }
    }

    private fun confirmRemove(row: FilmRow) {
        if (row.follow) confirmUnfollow(row) else confirmRemoveHistory(row)
    }

    private fun confirmUnfollow(row: FilmRow) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .let { hideHeadButton(it, "new-eps", "Có tập mới") }
            .setTitle("Bỏ theo dõi?")
            .setMessage("«${row.film.title}» — app sẽ không báo tập mới của phim này nữa.")
            .setPositiveButton("Bỏ theo dõi") { _, _ ->
                val pos = gridAdapter.positionOf(row)
                Prefs.unfollow(row.film.url)
                SyncNet.syncSoon()
                rebuildMenu()
                if (menuAdapter.active?.kind == Kind.FOLLOWS) {
                    showFollows(focusFirst = false)
                    val i = minOf(pos, Prefs.follows.size - 1)
                    if (i >= 0) grid.post { grid.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
                } else if (homeToken == token) {
                    refreshHead()
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    private fun confirmRemoveHistory(row: FilmRow) {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .let { hideHeadButton(it, "continue", "Xem tiếp") }
            .setTitle("Xoá khỏi lịch sử xem?")
            .setMessage("«${row.film.title}» và chỗ đang xem dở các tập của phim này sẽ bị xoá.")
            .setPositiveButton("Xoá") { _, _ ->
                val pos = gridAdapter.positionOf(row)
                Prefs.removeHistory(row.film.url)
                SyncNet.syncSoon()
                if (menuAdapter.active?.kind == Kind.HISTORY) {
                    showHistory(focusFirst = false)
                    val i = minOf(pos, Prefs.history.size - 1)
                    if (i >= 0) grid.post { grid.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
                } else if (homeToken == token) {
                    refreshHead()
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
            .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
    }

    private fun showHistory(focusFirst: Boolean) {
        token++
        nextUrl = null
        syncChromeAndGridPadding()
        val items = Prefs.history
        if (items.isEmpty()) {
            gridAdapter.clear()
            status.message("Chưa có phim nào trong lịch sử xem.")
            return
        }
        status.hide()
        gridAdapter.submit(items.map { FilmRow(historyFilm(it), removable = true) }, focusFirst)
    }

    private fun openFilm(row: FilmRow) {
        val item = if (row.resume) Prefs.historyFor(row.film.url) else null
        startActivity(if (item != null) PlayerActivity.resume(this, item) else DetailActivity.intent(this, row.film, row.links))
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (picker.shown) {
            closePicker()
            return
        }
        if (navOpen) {
            closeNav(restoreFocus = true)
            return
        }
        if (backFromMore()) return
        // Đang ở mục phụ (Tìm kiếm, Lịch sử, Danh mục…) → quay về Trang chủ gọn gàng
        if (mainStarted && menuAdapter.active?.kind != Kind.HOME) {
            menuAdapter.items.firstOrNull { it.kind == Kind.HOME }?.let(::onMenu)
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBack < 2000) {
            PlayerActivity.closeAll()
            AppMemoryReaper.onExplicitExit()
            finish()
        } else {
            lastBack = now
            toast("Nhấn Back lần nữa để thoát")
        }
    }

    /** Mở bàn phím ảo (thử lại tới khi hệ thống nhận — Android 11+ hay lờ lần gọi đầu, xem openKeyboard). */
    private fun showKeyboard(v: View) = v.openKeyboard()

    private fun hideKeyboard(v: View) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
