package vn.chimto.tv

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Outline
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.max

class DetailActivity : BaseActivity() {
    override val touchBackSlotId = R.id.touchBackSlot

    companion object {
        private const val BACKDROP_IMAGE_ALPHA = 105
        private const val BACKDROP_MAX_WIDTH = 480

        /** links: các nguồn có cùng phim (trang chủ tổng hợp) — có từ 2 nguồn thì hiện nút «Nguồn: … ▾» để đổi. */
        fun intent(context: Context, film: Film, links: List<FeedItem> = emptyList()): Intent = Intent(context, DetailActivity::class.java)
            .putExtra("url", film.url).putExtra("title", film.title).putExtra("poster", film.poster)
            .putStringArrayListExtra("alt_urls", ArrayList(links.map { it.url }))
            .putStringArrayListExtra("alt_titles", ArrayList(links.map { it.title }))
            .putStringArrayListExtra("alt_labels", ArrayList(links.map { it.badge.orEmpty() }))
            .putStringArrayListExtra("alt_posters", ArrayList(links.map { it.poster.orEmpty() }))

        private fun roundOutline(radiusPx: Float) = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
    }

    private lateinit var url: String
    private lateinit var episodes: RecyclerView
    private lateinit var status: StatusView
    private lateinit var backdropView: ImageView
    private lateinit var btnPlay: TextView
    private lateinit var btnLatest: TextView
    private lateinit var btnFirst: TextView
    private lateinit var btnOrder: TextView
    private lateinit var btnJump: TextView
    private lateinit var btnFollow: TextView
    private lateinit var btnRelated: TextView
    private lateinit var btnMore: TextView
    private lateinit var epLabel: TextView
    private lateinit var epToolbar: LinearLayout
    private lateinit var epTools: LinearLayout
    private lateinit var groupScroll: View
    private lateinit var groupRow: LinearLayout
    private lateinit var rangeScroll: View
    private lateinit var rangeRow: LinearLayout
    private lateinit var descView: TextView
    private lateinit var descMore: TextView
    private var fullEpisodes: List<Episode> = emptyList()
    private var rangeIndex = 0
    private var descTruncated = false
    private val chunkSize = 50

    private val adapter = EpisodeAdapter(::play, ::scheduleFocusPrefetch)

    /** Các hàng «Phim liên quan» (Related): nối sau danh sách tập trong cùng lưới — phim lẻ thấy ngay dưới nút Xem. */
    private val related = FilmGridAdapter(onClick = { openRelated(it.film) }, onNearEnd = {}, onRemove = {})
    private var relatedRows: List<Related.Row> = emptyList()
    private var relatedLoaded = false
    private var detail: FilmDetail? = null
    private var group: EpisodeGroup? = null
    private var ascending = true
    private var playTarget: Episode? = null
    private var latestTarget: Episode? = null
    private var firstTarget: Episode? = null
    private var focusedEpisode: Episode? = null

    /** Số tập đang gõ bằng phím số trên remote (nhảy tới sau khi ngừng gõ). */
    private var typed = ""
    private val handler = Handler(Looper.getMainLooper())
    private val focusPrefetch = Runnable {
        val d = detail ?: return@Runnable
        val ep = focusedEpisode ?: return@Runnable
        PlayPrefetch.prefetch(d, d.groupOf(ep.url) ?: group, ep)
    }
    private val jumpTyped = Runnable {
        val n = typed.toIntOrNull()
        typed = ""
        showEpisodeLabel()
        n?.let(::jumpTo)
    }

    private fun scheduleFocusPrefetch(ep: Episode) {
        focusedEpisode = ep
        handler.removeCallbacks(focusPrefetch)
        handler.postDelayed(focusPrefetch, 150L)
    }

    private fun bindButtonFocusPrefetch(btn: View, target: () -> Episode?) {
        val prev = btn.onFocusChangeListener
        btn.setOnFocusChangeListener { v, has ->
            prev?.onFocusChange(v, has)
            if (has) target()?.let(::scheduleFocusPrefetch)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)
        url = intent.getStringExtra("url")!!
        episodes = findViewById(R.id.episodes)
        status = StatusView(findViewById(R.id.status))
        backdropView = findViewById(R.id.backdrop)
        backdropView.imageAlpha = BACKDROP_IMAGE_ALPHA
        btnPlay = findViewById(R.id.btnPlay)
        btnLatest = findViewById(R.id.btnLatest)
        btnFirst = findViewById(R.id.btnFirst)
        btnOrder = findViewById(R.id.btnOrder)
        btnJump = findViewById(R.id.btnJump)
        btnFollow = findViewById(R.id.btnFollow)
        btnRelated = findViewById(R.id.btnRelated)
        btnMore = findViewById(R.id.btnMore)
        epLabel = findViewById(R.id.epLabel)
        epToolbar = findViewById(R.id.epToolbar)
        epTools = findViewById(R.id.epTools)
        groupScroll = findViewById(R.id.groupScroll)
        groupRow = findViewById(R.id.groupRow)
        rangeScroll = findViewById(R.id.rangeScroll)
        rangeRow = findViewById(R.id.rangeRow)
        descView = findViewById(R.id.desc)
        descMore = findViewById(R.id.descMore)

        val openSynopsis = { showSynopsisDialog() }
        descView.setOnClickListener { if (!descView.text.isNullOrBlank()) openSynopsis() }
        descMore.setOnClickListener { openSynopsis() }

        findViewById<View>(R.id.poster).apply {
            clipToOutline = true
            outlineProvider = roundOutline(dp(10).toFloat())
        }

        findViewById<TextView>(R.id.title).text = intent.getStringExtra("title")
        intent.getStringExtra("poster")?.let {
            ImageLoader.load(findViewById(R.id.poster), it)
            ImageLoader.load(backdropView, it, maxWidth = BACKDROP_MAX_WIDTH)
        }

        episodes.layoutManager = GridLayoutManager(this, 8).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val n = adapter.itemCount
                    return if (position < n) 1 else related.spanLookup.getSpanSize(position - n)
                }
            }
        }
        applyLayout()
        episodes.adapter = ConcatAdapter(adapter, related)
        episodes.itemAnimator = null
        btnRelated.setOnClickListener { jumpToRelated() }
        bindButtonFocusPrefetch(btnPlay) { playTarget }
        bindButtonFocusPrefetch(btnLatest) { latestTarget }
        bindButtonFocusPrefetch(btnFirst) { firstTarget }
        // Màn TV thấp: chọn phim trong hàng liên quan thì tiêu đề hàng (trong lưới) bị cuộn khuất → dòng nhãn trên lưới ghi tên hàng
        episodes.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            showSection(now)
            if (now !== btnPlay && now !== btnLatest && now !== btnFirst &&
                (now == null || episodes.findContainingViewHolder(now) !is EpisodeAdapter.Holder)
            ) {
                focusedEpisode = null
                handler.removeCallbacks(focusPrefetch)
            }
        }

        btnOrder.setOnClickListener {
            ascending = !ascending
            showEpisodes()
        }
        btnJump.setOnClickListener { askEpisode() }
        btnMore.setOnClickListener { showMoreActions() }
        findViewById<View>(R.id.btnWeb).setOnClickListener { startActivity(WebActivity.intent(this, url)) }
        showSources()
        load()
        PlayerWarmup.warmFromDetail(this)
    }

    /** Hộp thoại đọc toàn bộ nội dung phim — không làm phình phần đầu che mất danh sách tập. */
    private fun showSynopsisDialog() {
        val text = detail?.description?.trim().orEmpty().ifEmpty { descView.text?.toString()?.trim().orEmpty() }
        if (text.isEmpty()) return
        val title = detail?.title ?: intent.getStringExtra("title") ?: "Nội dung phim"
        val body = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(colorOf(R.color.text))
            setLineSpacing(dp(4).toFloat(), 1.15f)
            setPadding(dp(24), dp(14), dp(24), dp(10))
        }
        val scroll = ScrollView(this).apply {
            isFocusable = true
            addView(body)
        }
        val d = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Đóng", null)
            .show()
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.focusForRemote()
    }

    /** Hộp «⋮ Khác»: các tác vụ phụ (Mở Web, nội dung đầy đủ, nhảy tập / thứ tự / liên quan) giữ thanh chính gọn gàng. */
    private fun showMoreActions() {
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (descTruncated || !detail?.description.isNullOrBlank()) {
            items += "Xem toàn bộ nội dung" to { showSynopsisDialog() }
        }
        val eps = group?.episodes.orEmpty()
        if (eps.size > 1 && !isMovie) {
            val orderLabel = if (ascending) "Đổi thứ tự tập: mới → cũ" else "Đổi thứ tự tập: cũ → mới"
            items += orderLabel to {
                ascending = !ascending
                showEpisodes()
            }
        }
        if (eps.size > 20 && !isMovie) {
            items += "Đến tập số…" to { askEpisode() }
        }
        if (relatedRows.isNotEmpty() && !isMovie) {
            items += "Phim liên quan ▼" to { jumpToRelated() }
        }
        items += "Mở trang Web" to { startActivity(WebActivity.intent(this, url)) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tuỳ chọn")
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Đóng", null)
            .show()
    }

    /** Phim có ở nhiều nguồn (mở từ trang chủ tổng hợp): nút «Nguồn: <trang> ▾» → chọn nguồn khác (mở lại trang phim). */
    private fun showSources() {
        val urls = intent.getStringArrayListExtra("alt_urls").orEmpty()
        if (urls.size < 2) return
        val titles = intent.getStringArrayListExtra("alt_titles").orEmpty()
        val labels = intent.getStringArrayListExtra("alt_labels").orEmpty()
        val posters = intent.getStringArrayListExtra("alt_posters").orEmpty()
        val sites = Prefs.sites
        fun name(u: String) = Site.hostOf(u)?.let { siteTag(it, sites) } ?: u
        val btn = findViewById<TextView>(R.id.btnSource)
        btn.visibility = View.VISIBLE
        btn.text = "Nguồn: ${name(url)} ▾"
        btn.setOnClickListener {
            val items = urls.indices.map { i ->
                name(urls[i]) + (labels.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { " — $it" } ?: "") +
                    if (urls[i] == url) "  ✓" else ""
            }
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Mở phim ở nguồn khác")
                .setItems(items.toTypedArray()) { _, i ->
                    if (urls[i] == url) return@setItems
                    val links = urls.indices.map { j ->
                        FeedItem(urls[j], titles.getOrElse(j) { "" }, posters.getOrNull(j)?.ifEmpty { null },
                            labels.getOrNull(j)?.ifEmpty { null }, emptySet(), null, 0, null, null)
                    }
                    val film = Film(urls[i], titles.getOrElse(i) { intent.getStringExtra("title").orEmpty() },
                        posters.getOrNull(i)?.ifEmpty { null } ?: intent.getStringExtra("poster"), null)
                    startActivity(intent(this, film, links))
                    finish()
                }
                .show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout() // điện thoại xoay ngang / dọc
    }

    /**
     * Ngang (TV 960×540dp, điện thoại xoay ngang): lề overscan 44dp/24dp, poster gọn 112×168dp, hàng nút gọn bên phải,
     * thanh tập + công cụ cùng 1 hàng. Điện thoại cầm dọc: poster nhỏ, hàng nút và công cụ tập xếp dòng riêng rộng cả màn.
     */
    private fun applyLayout() {
        val narrow = Screen.narrow(this)
        val body = findViewById<LinearLayout>(R.id.body)
        val head = findViewById<View>(R.id.headRow)
        val info = findViewById<LinearLayout>(R.id.infoCol)
        val buttons = findViewById<View>(R.id.btnScroll)
        val titleView = findViewById<TextView>(R.id.title)
        body.padH(dp(if (narrow) 14 else 44), top = dp(if (narrow) 10 else 24))
        findViewById<View>(R.id.poster).layoutParams.apply {
            width = dp(if (narrow) 90 else 112)
            height = dp(if (narrow) 135 else 168)
        }
        (info.layoutParams as LinearLayout.LayoutParams).marginStart = dp(if (narrow) 14 else 22)
        titleView.textSize = if (narrow) 20f else 24f
        titleView.maxLines = if (narrow) 2 else 1
        descView.maxLines = if (narrow) 3 else 2

        val inInfo = buttons.parent === info
        if (narrow && inInfo) {
            info.removeView(buttons)
            body.addView(buttons, body.indexOfChild(head) + 1)
        } else if (!narrow && !inInfo) {
            body.removeView(buttons)
            info.addView(buttons)
        }
        (buttons.layoutParams as LinearLayout.LayoutParams).apply {
            width = LinearLayout.LayoutParams.MATCH_PARENT
            topMargin = dp(if (narrow) 8 else 10)
        }

        // Thanh công cụ tập (Sắp xếp / Đến tập / Liên quan): TV nằm gọn bên phải epToolbar; màn dọc chuyển xuống hàng riêng
        val toolsInBar = epTools.parent === epToolbar
        if (narrow && toolsInBar) {
            epToolbar.removeView(epTools)
            body.addView(epTools, body.indexOfChild(epToolbar) + 1)
            (epTools.layoutParams as LinearLayout.LayoutParams).apply {
                width = LinearLayout.LayoutParams.MATCH_PARENT
                marginStart = 0
                topMargin = dp(6)
            }
        } else if (!narrow && !toolsInBar) {
            body.removeView(epTools)
            epToolbar.addView(epTools)
            (epTools.layoutParams as LinearLayout.LayoutParams).apply {
                width = LinearLayout.LayoutParams.WRAP_CONTENT
                marginStart = dp(8)
                topMargin = 0
            }
        }
        head.requestLayout()

        // Số cột tập: TV 960dp (~860dp lưới) → 8–9 cột; điện thoại dọc ~ 4 cột
        val widthDp = resources.configuration.screenWidthDp.takeIf { it > 0 }
            ?: (resources.displayMetrics.widthPixels / resources.displayMetrics.density).toInt()
        val padH = if (narrow) 40 else 100
        val span = if (narrow) max(4, (widthDp - padH) / 82) else max(4, (widthDp - padH) / 96)
        (episodes.layoutManager as GridLayoutManager).spanCount = span
        // Phim liên quan: dải vuốt ngang chiếm cả hàng, thấy ~5-6 phim (điện thoại dọc ~3) và một phần phim kế
        related.spanCount = span
        val visible = if (narrow) 3 else max(5, (widthDp - padH) / 150)
        related.stripCellWidth = (dp(widthDp - padH) / (visible + 0.35f)).toInt()
        related.notifyDataSetChanged()
    }

    override fun onResume() {
        super.onResume()
        SyncNet.syncSoon() // xem xong quay ra: đồng bộ chỗ xem với iPad / iPhone (đã ghép)
        // Quay lại từ trình phát: cập nhật "Xem tiếp" và đánh dấu tập đã xem
        if (detail != null) {
            updateButtons()
            val activeUrl = Prefs.historyFor(detail!!.url)?.epUrl
            adapter.refreshWatched(activeUrl)
            scrollToResume()
            PlayerWarmup.warmFromDetail(this)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(jumpTyped)
        handler.removeCallbacks(focusPrefetch)
        super.onDestroy()
    }

    private fun load() {
        status.loading()
        background({ Site.detail(url) }) { r ->
            r.onSuccess { bind(it) }.onFailure { status.message("Không tải được thông tin phim.\n${it.friendly()}", ::load) }
        }
    }

    private fun bind(d: FilmDetail) {
        detail = d
        findViewById<TextView>(R.id.title).text = d.title
        findViewById<TextView>(R.id.other).apply {
            text = d.otherTitle
            visibility = if (d.otherTitle == null) View.GONE else View.VISIBLE
        }
        findViewById<TextView>(R.id.info).text = d.info
        descView.text = d.description
        descView.visibility = if (d.description.isNullOrBlank()) View.GONE else View.VISIBLE
        descTruncated = false
        descMore.visibility = View.GONE
        if (!d.description.isNullOrBlank()) {
            descView.post {
                val truncated = descView.layout?.let { l ->
                    l.lineCount > 0 && l.getEllipsisCount(l.lineCount - 1) > 0
                } ?: (d.description.length > 120)
                descTruncated = truncated
                descMore.visibility = if (truncated) View.VISIBLE else View.GONE
            }
        }
        d.poster?.let {
            ImageLoader.load(findViewById(R.id.poster), it)
            ImageLoader.load(backdropView, it, maxWidth = BACKDROP_MAX_WIDTH)
        }
        if (d.groups.isEmpty()) {
            status.message("Phim này chưa có tập nào.")
        } else {
            status.hide()
        }
        // Mở sẵn bản (Việt Sub / Thuyết Minh…) đang xem dở
        group = Prefs.historyFor(d.url)?.let { d.groupOf(it.epUrl) } ?: d.groups.firstOrNull()
        buildGroupButtons(d)
        showEpisodes()
        updateButtons()
        // Đang theo dõi: mở phim là đã thấy các tập mới
        d.latestEpisode?.let { Prefs.updateFollow(d.url, d.episodeCount, it.title, seen = true) }
        AppPools.bg.execute { HomeFeed.markSeen(d) }
        showFollow(d)
        btnPlay.focusForRemote()
        if (!relatedLoaded) loadRelated(d)
    }

    /** Phim lẻ (một bản, một tập): không cần ô tập — nút Xem là đủ, hàng phim liên quan lên ngay dưới. */
    private val isMovie get() = detail?.let { it.groups.size == 1 && it.episodeCount == 1 } == true

    /** Tải các hàng phim liên quan sau khi trang phim đã hiện (không làm chậm danh sách tập). */
    private fun loadRelated(d: FilmDetail) {
        relatedLoaded = true
        background({ Related.load(d.title, d.url) }) { r ->
            val rows = r.getOrNull().orEmpty()
            if (isFinishing || isDestroyed || rows.isEmpty()) return@background
            relatedRows = rows
            val host = Site.hostOf(d.url)
            val sites = Prefs.sites
            related.submit(rows.flatMap { row ->
                listOf(
                    HeaderRow(row.title),
                    StripRow("rel-${row.id}", row.films.map { f ->
                        // Phim ở trang khác: ghi tên trang ở góc (như trang chủ tổng hợp)
                        FilmRow(f, chip = Site.hostOf(f.url)?.takeIf { it != host }?.let { siteTag(it, sites) })
                    }),
                )
            }, focusFirst = false)
            btnRelated.visibility = if (isMovie) View.GONE else View.VISIBLE
            updateToolsVisibility()
        }
    }

    /** Hàng liên quan đang có tiêu điểm (null = danh sách tập / nút) → dòng nhãn trên lưới ghi tên hàng đó. */
    private var section: Related.Row? = null

    private fun showSection(focused: View?) {
        val h = focused?.let { v -> if (v === episodes) null else episodes.findContainingViewHolder(v) }
        val row = h?.takeIf { it.bindingAdapter === related }?.bindingAdapterPosition?.takeIf { it >= 0 }
            ?.let { relatedRows.getOrNull(it / 2) }
        if (row == section) return
        section = row
        groupScroll.visibility = if (row != null) View.GONE else View.VISIBLE
        epToolbar.visibility = if (row == null && isMovie) View.GONE else View.VISIBLE
        updateToolsVisibility()
        rangeScroll.visibility = if (row != null || isMovie || fullEpisodes.size <= chunkSize) View.GONE else View.VISIBLE
        showEpisodeLabel()
    }

    private fun updateToolsVisibility() {
        val any = section == null && !isMovie &&
            (btnOrder.visibility == View.VISIBLE || btnJump.visibility == View.VISIBLE || btnRelated.visibility == View.VISIBLE)
        epTools.visibility = if (any) View.VISIBLE else View.GONE
    }

    /** Nút «Liên quan ▼» (phim bộ): cuộn xuống hàng phim liên quan đầu tiên, chọn phim đầu. */
    private fun jumpToRelated() {
        val first = relatedRows.firstOrNull() ?: return
        related.stripFocus = "rel-${first.id}" to 0
        related.notifyItemChanged(1)
        (episodes.layoutManager as GridLayoutManager).scrollToPositionWithOffset(adapter.itemCount, 0)
    }

    private fun openRelated(film: Film) {
        startActivity(intent(this, film))
    }

    private fun showFollow(d: FilmDetail) {
        if (d.groups.isEmpty()) return
        btnFollow.visibility = View.VISIBLE
        btnFollow.text = if (Prefs.followOf(d.url) != null) "✓ Đang theo dõi" else "＋ Theo dõi"
        btnFollow.setOnClickListener {
            if (Prefs.followOf(d.url) != null) {
                Prefs.unfollow(d.url)
                Toast.makeText(this, "Đã bỏ theo dõi.", Toast.LENGTH_SHORT).show()
            } else {
                Prefs.follow(d)
                Toast.makeText(this, "Đã theo dõi — trang chủ sẽ báo khi phim có tập mới.", Toast.LENGTH_LONG).show()
            }
            SyncNet.syncSoon()
            showFollow(d)
        }
    }

    private fun buildGroupButtons(d: FilmDetail) {
        groupRow.removeAllViews()
        if (d.groups.size < 2) return
        val inflater = LayoutInflater.from(this)
        for (g in d.groups) {
            val b = inflater.inflate(R.layout.item_pill, groupRow, false) as TextView
            b.text = "${g.name} (${g.episodes.size})"
            val active = g == group
            b.isActivated = active
            b.isSelected = active
            b.setOnClickListener {
                group = g
                for (i in 0 until groupRow.childCount) {
                    val sel = groupRow.getChildAt(i) == b
                    groupRow.getChildAt(i).apply {
                        isActivated = sel
                        isSelected = sel
                    }
                }
                showEpisodes()
                updateButtons()
            }
            groupRow.addView(b)
        }
    }

    private fun showEpisodes() {
        val eps = group?.episodes.orEmpty()
        val movie = isMovie
        fullEpisodes = if (movie) emptyList() else if (ascending) eps else eps.reversed()
        val activeUrl = detail?.let { Prefs.historyFor(it.url)?.epUrl }
        val activeIdx = if (activeUrl != null) fullEpisodes.indexOfFirst { it.url == activeUrl } else -1
        rangeIndex = if (activeIdx >= 0) activeIdx / chunkSize else 0
        buildRangeChips()
        applyEpisodeChunk()
        epToolbar.visibility = if (movie) View.GONE else View.VISIBLE
        showEpisodeLabel()
        btnOrder.text = if (ascending) "↑ Cũ→Mới" else "↓ Mới→Cũ"
        btnOrder.visibility = if (eps.size > 1 && !movie) View.VISIBLE else View.GONE
        btnJump.visibility = if (eps.size > 20 && !movie) View.VISIBLE else View.GONE
        updateToolsVisibility()
        scrollToResume()
    }

    private fun buildRangeChips() {
        rangeRow.removeAllViews()
        if (isMovie || section != null || fullEpisodes.size <= chunkSize) {
            rangeScroll.visibility = View.GONE
            return
        }
        rangeScroll.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)
        val chunkCount = (fullEpisodes.size + chunkSize - 1) / chunkSize
        if (rangeIndex !in 0 until chunkCount) rangeIndex = 0
        for (i in 0 until chunkCount) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, fullEpisodes.size)
            val firstNum = EpisodeAdapter.numberOf(fullEpisodes[start].title) ?: (start + 1)
            val lastNum = EpisodeAdapter.numberOf(fullEpisodes[end - 1].title) ?: end
            val chip = inflater.inflate(R.layout.item_pill, rangeRow, false) as TextView
            chip.text = "$firstNum - $lastNum"
            val selected = i == rangeIndex
            chip.isSelected = selected
            chip.isActivated = selected
            chip.setOnClickListener {
                if (rangeIndex == i) return@setOnClickListener
                rangeIndex = i
                updateRangeSelection()
                applyEpisodeChunk()
            }
            rangeRow.addView(chip)
        }
    }

    private fun updateRangeSelection() {
        for (k in 0 until rangeRow.childCount) {
            val sel = k == rangeIndex
            rangeRow.getChildAt(k).apply {
                isSelected = sel
                isActivated = sel
            }
        }
    }

    private fun applyEpisodeChunk() {
        val activeUrl = detail?.let { Prefs.historyFor(it.url)?.epUrl }
        if (fullEpisodes.isEmpty()) {
            adapter.submit(emptyList(), activeUrl)
            return
        }
        val start = (rangeIndex * chunkSize).coerceIn(0, fullEpisodes.size - 1)
        val end = minOf(start + chunkSize, fullEpisodes.size)
        adapter.submit(fullEpisodes.subList(start, end), activeUrl)
    }

    private fun showEpisodeLabel() {
        section?.let {
            epLabel.text = it.title
            return
        }
        val n = group?.episodes?.size ?: 0
        epLabel.text = if (typed.isEmpty()) "Danh sách tập ($n)" else "Danh sách tập ($n) — đến tập $typed…"
    }

    /** Phím số trên remote / bàn phím: gõ số tập, ngừng 1,2 giây là nhảy tới tập đó (không cần bấm nút "Đến tập…"). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val digit = when (keyCode) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> keyCode - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - KeyEvent.KEYCODE_NUMPAD_0
            else -> return super.onKeyDown(keyCode, event)
        }
        if (group?.episodes.isNullOrEmpty() || typed.length >= 5) return true
        typed += digit
        showEpisodeLabel()
        handler.removeCallbacks(jumpTyped)
        handler.postDelayed(jumpTyped, 1200)
        return true
    }

    private fun askEpisode() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isSingleLine = true
            hint = "Số tập, vd 120"
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        fun go() = input.text.toString().trim().toIntOrNull()?.let(::jumpTo)
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Đến tập số")
            .setView(box)
            .setPositiveButton("Đến") { _, _ -> go() }
            .setNegativeButton("Huỷ", null)
            .show()
        // Phím ✓ / Enter trên bàn phím số: nhảy luôn
        input.setOnEditorActionListener { _, _, _ ->
            dialog.dismiss()
            go()
            true
        }
        input.requestFocus()
    }

    /** Đưa tiêu điểm tới tập có số n (số đầu tiên trong tên tập: "Tập 120", "Tập 01", "120 - Vietsub"). */
    private fun jumpTo(n: Int) {
        val fullIdx = EpisodeAdapter.indexOfNumberIn(fullEpisodes, n)
        if (fullIdx < 0) {
            Toast.makeText(this, "Không có tập $n trong danh sách này.", Toast.LENGTH_SHORT).show()
            return
        }
        val targetRange = fullIdx / chunkSize
        if (targetRange != rangeIndex) {
            rangeIndex = targetRange
            updateRangeSelection()
            applyEpisodeChunk()
        }
        val localIdx = fullIdx - rangeIndex * chunkSize
        (episodes.layoutManager as GridLayoutManager).scrollToPositionWithOffset(localIdx, 0)
        episodes.post { episodes.findViewHolderForAdapterPosition(localIdx)?.itemView?.focusForRemote() }
    }

    /** Cuộn lưới tới tập đang xem dở để bấm ▼ là vào đúng chỗ. */
    private fun scrollToResume() {
        val d = detail ?: return
        val h = Prefs.historyFor(d.url) ?: return
        val fullIdx = fullEpisodes.indexOfFirst { it.url == h.epUrl }
        if (fullIdx < 0) return
        val targetRange = fullIdx / chunkSize
        if (targetRange != rangeIndex) {
            rangeIndex = targetRange
            updateRangeSelection()
            applyEpisodeChunk()
        }
        val localIdx = fullIdx - rangeIndex * chunkSize
        (episodes.layoutManager as GridLayoutManager).scrollToPositionWithOffset(localIdx, 0)
    }

    private fun updateButtons() {
        val d = detail ?: return
        if (d.seasons) return updateSeasonButtons(d)
        val eps = group?.episodes.orEmpty()
        if (eps.isEmpty()) return
        val latest = eps.last()
        // Tập xem dở có thể thuộc bản khác với bản đang hiển thị
        val resume = Prefs.historyFor(d.url)?.let { h -> d.groups.firstNotNullOfOrNull { g -> g.episodes.firstOrNull { it.url == h.epUrl } } }

        btnPlay.visibility = View.VISIBLE
        btnPlay.text = when {
            resume != null -> "▶  Xem tiếp ${resume.title}"
            eps.size == 1 -> "▶  Xem phim"
            else -> "▶  Xem ${latest.title} (mới)"
        }
        btnPlay.setOnClickListener { play(resume ?: latest) }

        btnLatest.visibility = if (resume != null && resume != latest) View.VISIBLE else View.GONE
        btnLatest.text = "Mới nhất: ${latest.title}"
        btnLatest.setOnClickListener { play(latest) }

        btnFirst.visibility = if (eps.size > 1) View.VISIBLE else View.GONE
        btnFirst.text = "Từ ${eps.first().title}"
        btnFirst.setOnClickListener { play(eps.first()) }

        val primary = resume ?: latest
        playTarget = primary
        latestTarget = latest.takeIf { btnLatest.visibility == View.VISIBLE }
        firstTarget = eps.first().takeIf { btnFirst.visibility == View.VISIBLE }
        PlayPrefetch.prefetch(d, d.groupOf(primary.url) ?: group, primary)
    }

    /**
     * Phim chia mùa (phim bộ Âu Mỹ của dexter.pw): chưa xem thì xem từ tập đầu mùa 1; «Mới nhất» = tập cuối của mùa cuối.
     * Tên tập trên nút kèm tên mùa (mùa nào cũng có «Tập 1»).
     */
    private fun updateSeasonButtons(d: FilmDetail) {
        val first = d.groups.firstOrNull()?.episodes?.firstOrNull() ?: return
        val latest = d.latestEpisode ?: first
        val name = { e: Episode -> d.groupOf(e.url)?.let { "${it.name}, ${e.title}" } ?: e.title }
        val resume = Prefs.historyFor(d.url)?.let { h -> d.groups.firstNotNullOfOrNull { g -> g.episodes.firstOrNull { it.url == h.epUrl } } }

        btnPlay.visibility = View.VISIBLE
        btnPlay.text = if (resume != null) "▶  Xem tiếp ${name(resume)}" else "▶  Xem ${name(first)}"
        btnPlay.setOnClickListener { play(resume ?: first) }

        btnLatest.visibility = if (latest != first && latest != resume) View.VISIBLE else View.GONE
        btnLatest.text = "Mới nhất: ${name(latest)}"
        btnLatest.setOnClickListener { play(latest) }

        btnFirst.visibility = if (resume != null && resume != first) View.VISIBLE else View.GONE
        btnFirst.text = "Từ ${name(first)}"
        btnFirst.setOnClickListener { play(first) }

        val primary = resume ?: first
        playTarget = primary
        latestTarget = latest.takeIf { btnLatest.visibility == View.VISIBLE }
        firstTarget = first.takeIf { btnFirst.visibility == View.VISIBLE }
        PlayPrefetch.prefetch(d, d.groupOf(primary.url) ?: group, primary)
    }

    private fun play(ep: Episode) {
        val d = detail ?: return
        startActivity(PlayerActivity.intent(this, d, ep))
    }
}

class EpisodeAdapter(
    private val onClick: (Episode) -> Unit,
    private val onFocus: ((Episode) -> Unit)? = null,
) : RecyclerView.Adapter<EpisodeAdapter.Holder>() {
    companion object {
        private val NUMBER = Regex("""\d+""")
        fun numberOf(title: String): Int? = NUMBER.find(title)?.value?.toIntOrNull()
        fun indexOfNumberIn(list: List<Episode>, n: Int) = list.indexOfFirst { numberOf(it.title) == n }
    }

    class Holder(val text: TextView) : RecyclerView.ViewHolder(text) {
        var bound: Episode? = null
    }

    private var items: List<Episode> = emptyList()
    private var watched: Set<String> = emptySet()
    private var activeEpUrl: String? = null

    fun submit(list: List<Episode>, activeUrl: String? = activeEpUrl) {
        val oldItems = items
        val oldWatched = watched
        val oldActive = activeEpUrl
        val newList = list.toList()
        val newWatched = Prefs.watchedEpisodes()
        items = newList
        watched = newWatched
        activeEpUrl = activeUrl
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = oldItems.size
            override fun getNewListSize() = newList.size
            override fun areItemsTheSame(o: Int, n: Int) = oldItems[o].url == newList[n].url
            override fun areContentsTheSame(o: Int, n: Int): Boolean {
                val oe = oldItems[o]
                val ne = newList[n]
                return oe == ne &&
                    (oe.url == oldActive) == (ne.url == activeUrl) &&
                    (oe.url in oldWatched) == (ne.url in newWatched)
            }
        })
        diff.dispatchUpdatesTo(this)
    }

    fun refreshWatched(activeUrl: String? = activeEpUrl) {
        val oldWatched = watched
        val oldActive = activeEpUrl
        val newWatched = Prefs.watchedEpisodes()
        watched = newWatched
        activeEpUrl = activeUrl
        for (i in items.indices) {
            val u = items[i].url
            if ((u == oldActive) != (u == activeUrl) || (u in oldWatched) != (u in newWatched)) {
                notifyItemChanged(i)
            }
        }
    }

    fun indexOf(url: String) = items.indexOfFirst { it.url == url }

    fun indexOfNumber(n: Int) = indexOfNumberIn(items, n)

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val tv = LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false) as TextView
        val holder = Holder(tv)
        tv.focusZoom(1.04f) { has -> if (has) holder.bound?.let { onFocus?.invoke(it) } }
        tv.setOnClickListener { holder.bound?.let(onClick) }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val ep = items[position]
        holder.bound = ep
        holder.text.text = ep.title
        holder.text.isSelected = ep.url == activeEpUrl
        holder.text.isActivated = ep.url in watched
    }
}
