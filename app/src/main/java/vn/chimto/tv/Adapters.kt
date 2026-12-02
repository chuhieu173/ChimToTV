package vn.chimto.tv

import android.graphics.Typeface
import android.os.Parcelable
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** Lớp phủ đang tải / lỗi (layout view_status). */
class StatusView(private val root: View) {
    private val progress = root.findViewById<ProgressBar>(R.id.statusProgress)
    private val text = root.findViewById<TextView>(R.id.statusText)
    private val retry = root.findViewById<TextView>(R.id.statusRetry)

    fun loading(message: String = root.context.getString(R.string.loading)) {
        root.visibility = View.VISIBLE
        progress.visibility = View.VISIBLE
        text.text = message
        retry.visibility = View.GONE
    }

    /** onRetry = null: chỉ hiện thông báo, không có nút. */
    fun message(message: String, onRetry: (() -> Unit)? = null) {
        root.visibility = View.VISIBLE
        progress.visibility = View.GONE
        text.text = message
        retry.visibility = if (onRetry != null) View.VISIBLE else View.GONE
        retry.setOnClickListener { onRetry?.invoke() }
        if (onRetry != null) retry.focusForRemote()
    }

    fun hide() {
        root.visibility = View.GONE
    }
}

/**
 * Menu dọc dùng cho ngăn kéo TV (có biểu tượng + tiêu đề nhóm) và danh sách nhóm Truyền hình (TvActivity).
 * Dùng DiffUtil + cập nhật đúng mục active thay vì notifyDataSetChanged().
 */
class MenuAdapter<T>(
    private val label: (T) -> String,
    private val onClick: (T) -> Unit,
    private val icon: ((T) -> Int)? = null,
    private val isHeader: ((T) -> Boolean)? = null,
    private val itemKey: ((T) -> Any?)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.menuIcon)
        val text: TextView = view.findViewById(R.id.menuText)
        var bound: T? = null
    }

    class SectionHolder(val text: TextView) : RecyclerView.ViewHolder(text)

    var items: List<T> = emptyList()
        private set

    var active: T? = null
        set(value) {
            if (field == value) return
            val prev = field
            field = value
            val oldIdx = if (prev != null) items.indexOf(prev) else -1
            val newIdx = if (value != null) items.indexOf(value) else -1
            if (oldIdx >= 0) notifyItemChanged(oldIdx, PAYLOAD_ACTIVE)
            if (newIdx >= 0 && newIdx != oldIdx) notifyItemChanged(newIdx, PAYLOAD_ACTIVE)
        }

    fun submit(list: List<T>) {
        val old = items
        if (old.isEmpty() && list.isEmpty()) return
        if (old.isEmpty()) {
            items = list
            notifyItemRangeInserted(0, list.size)
            return
        }
        if (list.isEmpty()) {
            items = emptyList()
            notifyItemRangeRemoved(0, old.size)
            return
        }
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = list.size
                override fun areItemsTheSame(o: Int, n: Int): Boolean {
                    val a = old[o]
                    val b = list[n]
                    return if (itemKey != null) itemKey.invoke(a) == itemKey.invoke(b) else a == b
                }

                override fun areContentsTheSame(o: Int, n: Int): Boolean {
                    val a = old[o]
                    val b = list[n]
                    return a == b && label(a) == label(b) && (icon?.invoke(a) ?: 0) == (icon?.invoke(b) ?: 0) &&
                        (isHeader?.invoke(a) == true) == (isHeader?.invoke(b) == true)
                }
            },
            false,
        )
        items = list
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemCount() = items.size

    override fun getItemViewType(position: Int) = if (isHeader?.invoke(items[position]) == true) TYPE_HEADER else TYPE_ITEM

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        if (viewType == TYPE_HEADER) {
            return SectionHolder(
                TextView(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = ctx.dp(10)
                    }
                    setPadding(ctx.dp(12), ctx.dp(6), ctx.dp(12), ctx.dp(4))
                    textSize = 11f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ctx.colorOf(R.color.text_muted))
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    isFocusable = false
                    isClickable = false
                },
            )
        }
        val view = LayoutInflater.from(ctx).inflate(R.layout.item_menu, parent, false)
        val holder = Holder(view)
        holder.icon.imageTintList = ctx.colorStateOf(R.color.text_on_focus)
        view.setOnClickListener { holder.bound?.let(onClick) }
        return holder
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = items[position]
        if (holder is SectionHolder) {
            holder.text.text = label(item)
            return
        }
        @Suppress("UNCHECKED_CAST")
        val h = holder as MenuAdapter<T>.Holder
        h.bound = item
        h.text.text = label(item)
        val res = icon?.invoke(item) ?: 0
        if (res != 0) {
            h.icon.setImageResource(res)
            h.icon.visibility = View.VISIBLE
        } else {
            h.icon.visibility = View.GONE
        }
        h.itemView.isActivated = item == active
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && holder is MenuAdapter<*>.Holder) {
            @Suppress("UNCHECKED_CAST")
            val h = holder as MenuAdapter<T>.Holder
            val item = items[position]
            h.bound = item
            h.itemView.isActivated = item == active
            return
        }
        onBindViewHolder(holder, position)
    }

    private companion object {
        const val TYPE_ITEM = 0
        const val TYPE_HEADER = 1
        val PAYLOAD_ACTIVE = Any()
    }
}

sealed interface GridRow

/**
 * Tiêu đề nhóm; more ≠ null: có chữ «Xem thêm ›» ở bên phải (cảm ứng). row: id hàng của trang chủ (giữ tên hàng để sửa nhanh).
 */
data class HeaderRow(val title: String, val more: MoreRow? = null, val row: String? = null) : GridRow

/** Dòng ghi chú chữ mờ chiếm cả hàng (vd tìm mọi trang: trang đang tìm / không có phim / không trả lời). */
data class NoteRow(val text: String) : GridRow

/**
 * resume: bấm là xem tiếp luôn (hàng "Xem tiếp"); removable: giữ OK / nhấn Menu để xoá (khỏi lịch sử, hoặc bỏ theo dõi
 * nếu follow). Trang chủ tổng hợp: chip = nhãn góc trên ("3 nguồn", tên nguồn, "bản lưu"); links = các nguồn có phim này
 * (nguồn mở trước đứng đầu) — trang phim có nút đổi nguồn. row: id hàng của trang chủ (Menu / giữ OK → sửa nhanh hàng đó).
 */
data class FilmRow(
    val film: Film, val resume: Boolean = false, val removable: Boolean = false, val follow: Boolean = false,
    val chip: String? = null, val links: List<FeedItem> = emptyList(), val row: String? = null,
) : GridRow

/**
 * Ô cuối hàng của trang chủ tổng hợp: mở cả danh sách của hàng (key = id hàng; count = số phim, 0 = không ghi). tv: ô cuối dải
 * kênh (hàng Truyền hình) — cao bằng ô kênh, mở màn Truyền hình.
 */
data class MoreRow(val key: String, val title: String, val count: Int, val tv: Boolean = false) : GridRow

/** Ô kênh của hàng Truyền hình trên trang chủ (slot = id hàng, vd "tv-favs"): bấm là phát kênh; Menu / giữ OK: sửa nhanh hàng. */
data class ChannelCell(val slot: String, val ch: HomeChannel) : GridRow

/** Ô chọn chủ đề (người xem chưa có lịch sử); on = đã chọn. */
data class ChipRow(val id: String, val label: String, val on: Boolean) : GridRow

/**
 * Dải vuốt ngang chiếm cả hàng: cells = các ô phim / kênh, ô cuối có thể là «Xem thêm» (hẹp).
 * key = id hàng (giữ chỗ đã vuốt tới khi vẽ lại).
 */
data class StripRow(val key: String, val cells: List<GridRow>) : GridRow

/**
 * Dải vuốt ngang: ◄ / ► ở đầu / cuối dải không nhảy sang ô gần nhất của dải khác; riêng ◄ ở đầu dải gọi onLeftBoundary
 * (mở ngăn kéo menu TV) hoặc ra được view bên trái ngoài lưới. Không cần redrawFrame() vì khoảng đệm của dải bao trọn
 * phần phóng to 1.04× của ô đang chọn.
 */
class StripList(context: android.content.Context) : RecyclerView(context) {
    /** Gọi khi bấm ◄ ở mép trái (ô đầu tiên) của dải. */
    var onLeftBoundary: (() -> Unit)? = null

    private fun inside(v: View?, root: View): Boolean {
        var p: View? = v
        while (p != null && p !== root) p = p.parent as? View
        return p === root
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        val found = super.focusSearch(focused, direction)
        if (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT) return found
        if (found != null && inside(found, this)) return found
        if (direction == View.FOCUS_LEFT) {
            onLeftBoundary?.let { cb ->
                val pos = focused?.let { getChildAdapterPosition(it) } ?: -1
                if (pos <= 0 || found == null) {
                    cb()
                    return focused
                }
            }
            val grid = parent as? View
            return if (grid != null && found != null && !inside(found, grid)) found else focused
        }
        return focused
    }
}

/**
 * Lưới poster / dải ngang dùng DiffUtil + RecycledViewPool tinh chỉnh cho 60fps trên TV.
 * onFocus: báo ô đang nhận tiêu điểm (để cập nhật Hero Spotlight trên màn chính).
 */
class FilmGridAdapter(
    private val onClick: (FilmRow) -> Unit,
    private val onNearEnd: () -> Unit,
    private val onRemove: (FilmRow) -> Unit,
    private val onMore: (MoreRow) -> Unit = {},
    private val onChip: (ChipRow) -> Unit = {},
    private val onRowMenu: (String) -> Unit = {},
    private val onChannel: (ChannelCell) -> Unit = {},
    private val onFocus: ((GridRow) -> Unit)? = null,
    private val isInner: Boolean = false,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val rows = ArrayList<GridRow>()
    private var focusPosition = -1
    private var attachedRv: RecyclerView? = null
    var spanCount = 5

    /** > 0: ô của một dải vuốt ngang — bề ngang cố định (px), ô «Xem thêm» hẹp hơn, cao bằng poster. */
    var cellWidth = 0

    /** Bề ngang ô phim (px) của các dải vuốt ngang trong lưới này. */
    var stripCellWidth = 0

    /** Khoảng đệm hai bên an toàn TV overscan (px) cho tiêu đề nhóm và dải vuốt ngang (0 ở DetailActivity). */
    var edgePadding = 0

    /** Callback khi bấm ◄ ở ô đầu dải vuốt ngang (mở ngăn kéo menu TV). */
    var onStripLeftBoundary: (() -> Unit)? = null

    /** Dải cần chọn một ô khi được gắn vào lưới (key dải → vị trí ô): quay về từ «Xem thêm» bằng remote, xoay máy. */
    var stripFocus: Pair<String, Int>? = null

    /** Chỗ đã vuốt tới của từng dải (theo key) — vẽ lại / cuộn đi rồi quay lại không về đầu dải. */
    private val stripStates = HashMap<String, Parcelable?>()

    /** Pool dùng chung giữa các dải ngang (chỉ cấp phát ở adapter ngoài). */
    private val stripPool: RecyclerView.RecycledViewPool? = if (isInner) null else RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(TYPE_FILM, 32)
        setMaxRecycledViews(TYPE_MORE_TILE, 8)
        setMaxRecycledViews(TYPE_CHANNEL, 12)
    }

    private var watchProgress: Map<String, Int> = emptyMap()
    private var progressStamp = -1L
    private var prefetchedTo = -1
    private val prefetchedStrips = HashSet<String>()

    class HeaderHolder(val text: TextView) : RecyclerView.ViewHolder(text) {
        var boundRowId: String? = null
    }

    class HeaderMoreHolder(view: LinearLayout, val text: TextView, val link: TextView) : RecyclerView.ViewHolder(view) {
        var boundMore: MoreRow? = null
        var boundRowId: String? = null
    }

    class StripHolder(val list: StripList, val inner: FilmGridAdapter) : RecyclerView.ViewHolder(list) {
        var key: String? = null
    }

    class TileHolder(val text: TextView) : RecyclerView.ViewHolder(text) {
        var boundRow: MoreRow? = null
    }

    class CardHolder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.poster)
        val badge: TextView = view.findViewById(R.id.badge)
        val name: TextView = view.findViewById(R.id.name)
        val chip: TextView = view.findViewById(R.id.chip)
        val more: TextView = view.findViewById(R.id.more)
        val imdb: TextView = view.findViewById(R.id.imdb)
        val watchBar: ProgressBar = view.findViewById(R.id.watchBar)
        val posterScrim: View = view.findViewById(R.id.posterScrim)
        var boundRow: GridRow? = null
    }

    class ChipHolder(val text: TextView) : RecyclerView.ViewHolder(text) {
        var boundRow: ChipRow? = null
    }

    class ChannelHolder(view: View) : RecyclerView.ViewHolder(view) {
        val logo: ImageView = view.findViewById(R.id.logo)
        val abbr: TextView = view.findViewById(R.id.abbr)
        val name: TextView = view.findViewById(R.id.name)
        val star: TextView = view.findViewById(R.id.star)
        val prog: TextView = view.findViewById(R.id.prog)
        val track: ProgressBar = view.findViewById(R.id.track)
        val time: TextView = view.findViewById(R.id.time)
        val next: TextView = view.findViewById(R.id.next)
        var boundRow: ChannelCell? = null
    }

    private fun isCell(r: GridRow?) = r is FilmRow || r is MoreRow || r is ChipRow || r is ChannelCell

    /** Ô đầu tiên chọn được (dải vuốt ngang: chính dải). */
    private fun isFocusRow(r: GridRow?) = isCell(r) || r is StripRow

    val spanLookup = object : GridLayoutManager.SpanSizeLookup() {
        override fun getSpanSize(position: Int) = if (isCell(rows.getOrNull(position))) 1 else spanCount
    }

    val isEmpty get() = rows.isEmpty()

    /** Các hàng đang hiện (trang chủ tổng hợp: tìm lại ô đang chọn sau khi làm mới). */
    val items: List<GridRow> get() = rows

    /** Đọc tiến độ xem của một phim từ bản đồ tiến độ đã nạp sẵn (dùng cho Hero Spotlight). */
    fun progressOf(filmUrl: String): Int = watchProgress[filmUrl] ?: 0

    /** Cập nhật lại thanh tiến độ xem khi quay về từ trình phát mà danh sách hàng không đổi. */
    fun refreshProgress() {
        if (isInner) return
        val before = progressStamp
        refreshWatchProgress()
        if (progressStamp != before && rows.isNotEmpty()) {
            for (i in rows.indices) {
                when (rows[i]) {
                    is StripRow -> notifyItemChanged(i, PAYLOAD_STRIP)
                    is FilmRow -> notifyItemChanged(i, PAYLOAD_PROGRESS)
                    else -> Unit
                }
            }
        }
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        attachedRv = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (attachedRv === recyclerView) attachedRv = null
    }

    private fun refreshWatchProgress() {
        if (isInner) return
        val ver = Prefs.watchProgressVersion
        if (ver == progressStamp) return
        watchProgress = runCatching { Prefs.watchProgressMap() }.getOrDefault(emptyMap())
        progressStamp = ver
    }

    /** Cập nhật kích thước ô dải ngang sau khi đổi hướng / bề rộng mà không gọi notifyDataSetChanged() trên cả lưới. */
    fun updateStripMetrics(newCellWidth: Int, newEdgePadding: Int) {
        val changed = stripCellWidth != newCellWidth || edgePadding != newEdgePadding
        stripCellWidth = newCellWidth
        edgePadding = newEdgePadding
        if (changed && rows.isNotEmpty()) {
            notifyItemRangeChanged(0, rows.size, PAYLOAD_LAYOUT)
        }
    }

    /** Cập nhật danh sách hàng bằng DiffUtil (giữ nguyên tiêu điểm và vị trí cuộn của dải ngang). */
    fun submit(list: List<GridRow>, focusFirst: Boolean) {
        val oldProgress = watchProgress
        val oldStamp = progressStamp
        refreshWatchProgress()
        val wasEmpty = rows.isEmpty()
        val targetFocus = if (focusFirst) list.indexOfFirst(::isFocusRow) else -1
        focusPosition = targetFocus
        applyDiff(list, oldProgress, oldStamp)
        if (targetFocus >= 0 && !wasEmpty) {
            attachedRv?.post { focusAdapterPosition(targetFocus) }
        }
    }

    /** Cập nhật nhanh các ô trong dải ngang, dùng chung bản đồ watchProgress của adapter ngoài. */
    private fun submitInner(list: List<GridRow>, sharedProgress: Map<String, Int>, sharedStamp: Long) {
        val oldProgress = watchProgress
        val oldStamp = progressStamp
        watchProgress = sharedProgress
        progressStamp = sharedStamp
        applyDiff(list, oldProgress, oldStamp)
    }

    private fun applyDiff(list: List<GridRow>, oldProgress: Map<String, Int>, oldStamp: Long) {
        if (rows.isEmpty() && list.isEmpty()) return
        if (rows.isEmpty()) {
            prefetchedTo = -1
            prefetchedStrips.clear()
            rows.addAll(list)
            notifyItemRangeInserted(0, list.size)
            return
        }
        if (list.isEmpty()) {
            prefetchedTo = -1
            prefetchedStrips.clear()
            val n = rows.size
            rows.clear()
            notifyItemRangeRemoved(0, n)
            return
        }
        if (rowId(rows[0]) != rowId(list[0])) prefetchedTo = -1
        val old = ArrayList(rows)
        val newProgress = watchProgress
        val newStamp = progressStamp
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize() = old.size
                override fun getNewListSize() = list.size

                override fun areItemsTheSame(o: Int, n: Int): Boolean = rowId(old[o]) == rowId(list[n])

                override fun areContentsTheSame(o: Int, n: Int): Boolean {
                    val a = old[o]
                    val b = list[n]
                    if (a != b) return false
                    return when (a) {
                        is StripRow -> oldStamp == newStamp
                        is FilmRow -> oldProgress[a.film.url] == newProgress[a.film.url]
                        else -> true
                    }
                }

                override fun getChangePayload(o: Int, n: Int): Any? {
                    val a = old[o]
                    val b = list[n]
                    if (a is StripRow && b is StripRow) return PAYLOAD_STRIP
                    if (a is FilmRow && b is FilmRow && a == b) return PAYLOAD_PROGRESS
                    return null
                }
            },
            false,
        )
        rows.clear()
        rows.addAll(list)
        diff.dispatchUpdatesTo(this)
    }

    private fun focusAdapterPosition(pos: Int) {
        val rv = attachedRv ?: return
        val holder = rv.findViewHolderForAdapterPosition(pos) ?: return
        focusPosition = -1
        if (holder is StripHolder) {
            val cell = holder.list.findViewHolderForAdapterPosition(0)?.itemView
            if (cell != null) cell.focusForRemote() else holder.list.focusForRemote()
        } else {
            holder.itemView.focusForRemote()
        }
    }

    fun append(list: List<GridRow>) {
        if (list.isEmpty()) return
        val start = rows.size
        rows.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    /** Thay các hàng từ vị trí from tới cuối bằng list (hàng phía trên giữ nguyên — tiêu điểm đang đứng không nhảy). */
    fun replaceTail(from: Int, list: List<GridRow>) {
        val safeFrom = from.coerceIn(0, rows.size)
        prefetchedTo = minOf(prefetchedTo, safeFrom - 1)
        val removed = rows.size - safeFrom
        if (removed > 0) {
            rows.subList(safeFrom, rows.size).clear()
            notifyItemRangeRemoved(safeFrom, removed)
        }
        if (list.isNotEmpty()) {
            rows.addAll(list)
            notifyItemRangeInserted(safeFrom, list.size)
        }
    }

    fun clear() = submit(emptyList(), false)

    /** Thay count hàng đầu (hàng "Xem tiếp") bằng list, giữ phần còn lại và tiêu điểm đang đứng. */
    fun replaceHead(count: Int, list: List<GridRow>) {
        val safeCount = count.coerceIn(0, rows.size)
        val next = ArrayList<GridRow>(list.size + (rows.size - safeCount))
        next.addAll(list)
        if (safeCount < rows.size) next.addAll(rows.subList(safeCount, rows.size))
        submit(next, focusFirst = false)
    }

    fun positionOf(row: GridRow) = rows.indexOf(row)

    fun firstFilmPosition() = rows.indexOfFirst(::isFocusRow)

    /** Ghi lại chỗ đã vuốt tới của một dải đang hiện (trước khi vẽ lại cả lưới). */
    fun saveStrip(holder: RecyclerView.ViewHolder?) {
        val h = holder as? StripHolder ?: return
        h.key?.let { stripStates[it] = h.list.layoutManager?.onSaveInstanceState() }
    }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = when (val r = rows[position]) {
        is HeaderRow -> if (r.more != null) TYPE_HEADER_MORE else TYPE_HEADER
        is FilmRow -> TYPE_FILM
        is NoteRow -> TYPE_NOTE
        is MoreRow -> if (cellWidth > 0) TYPE_MORE_TILE else TYPE_MORE_CARD
        is ChipRow -> TYPE_CHIP
        is StripRow -> TYPE_STRIP
        is ChannelCell -> TYPE_CHANNEL
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        saveStrip(holder)
        val v = holder.itemView
        if (!v.hasFocus() && (v.scaleX != 1f || v.scaleY != 1f || v.translationZ != 0f)) {
            v.animate().cancel()
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationZ = 0f
        }
    }

    /** Kiểm tra xem ô có menu ngữ cảnh (xoá lịch sử / bỏ theo dõi / sửa hàng) không. */
    private fun menuActionOf(row: GridRow?): (() -> Unit)? = when (row) {
        is FilmRow -> when {
            row.removable -> ({ onRemove(row) })
            row.row != null -> ({ onRowMenu(row.row) })
            else -> null
        }
        is MoreRow -> ({ onRowMenu(row.key) })
        is ChannelCell -> ({ onRowMenu(row.slot) })
        else -> null
    }

    private fun bindContextListeners(v: View, rowProvider: () -> GridRow?) {
        v.setOnLongClickListener {
            val action = menuActionOf(rowProvider()) ?: return@setOnLongClickListener false
            action()
            true
        }
        v.setOnKeyListener { _, code, e ->
            if (code != KeyEvent.KEYCODE_MENU) return@setOnKeyListener false
            val action = menuActionOf(rowProvider()) ?: return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_UP) action()
            true
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val inflater = LayoutInflater.from(ctx)
        return when (viewType) {
            TYPE_HEADER -> HeaderHolder(inflater.inflate(R.layout.item_header, parent, false) as TextView).also { h ->
                h.text.setOnLongClickListener {
                    val id = h.boundRowId ?: return@setOnLongClickListener false
                    onRowMenu(id)
                    true
                }
            }
            TYPE_NOTE -> HeaderHolder(
                TextView(ctx).apply {
                    textSize = 14f
                    setTextColor(ctx.colorOf(R.color.text_dim))
                    setPadding(ctx.dp(6), ctx.dp(10), ctx.dp(6), ctx.dp(8))
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                },
            )
            TYPE_CHIP -> ChipHolder(
                (inflater.inflate(R.layout.item_button, parent, false) as TextView).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        val m = ctx.dp(5)
                        setMargins(m, m, m, m)
                    }
                    gravity = Gravity.CENTER
                    isSingleLine = false
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    textSize = 14.5f
                    minHeight = ctx.dp(54)
                    setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
                },
            ).also { h ->
                h.text.setOnClickListener { h.boundRow?.let(onChip) }
            }
            TYPE_STRIP -> {
                val inner = FilmGridAdapter(
                    onClick = onClick,
                    onNearEnd = {},
                    onRemove = onRemove,
                    onMore = onMore,
                    onChip = onChip,
                    onRowMenu = onRowMenu,
                    onChannel = onChannel,
                    onFocus = onFocus,
                    isInner = true,
                )
                val lm = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false).apply {
                    initialPrefetchItemCount = 6
                }
                val list = StripList(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    layoutManager = lm
                    adapter = inner
                    itemAnimator = null
                    setHasFixedSize(true)
                    setItemViewCacheSize(4)
                    stripPool?.let { setRecycledViewPool(it) }
                    // Khoảng đệm 8dp trên / 10dp dưới + edgePadding hai bên chứa trọn hiệu ứng phóng to 1.04×
                    clipToPadding = false
                    clipChildren = false
                    setPadding(edgePadding, ctx.dp(8), edgePadding, ctx.dp(10))
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isFocusable = false
                    descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
                }
                StripHolder(list, inner)
            }
            TYPE_HEADER_MORE -> {
                val title = (inflater.inflate(R.layout.item_header, parent, false) as TextView).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                val link = TextView(ctx).apply {
                    text = "Xem thêm ›"
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ctx.colorOf(R.color.text_dim))
                    setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(6), ctx.dp(4))
                    isFocusable = false
                    isClickable = true
                }
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.BOTTOM
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    addView(title)
                    addView(link, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
                HeaderMoreHolder(row, title, link).also { h ->
                    h.link.setOnClickListener { h.boundMore?.let(onMore) }
                    h.text.setOnLongClickListener {
                        val id = h.boundRowId ?: return@setOnLongClickListener false
                        onRowMenu(id)
                        true
                    }
                }
            }
            TYPE_MORE_TILE -> TileHolder(
                TextView(ctx).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    background = ctx.getDrawable(R.drawable.bg_card)
                    gravity = Gravity.CENTER
                    textSize = 13.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(ctx.colorOf(R.color.text))
                    isFocusable = true
                    isClickable = true
                    setPadding(ctx.dp(6), 0, ctx.dp(6), 0)
                },
            ).also { h ->
                h.text.focusZoom(1.04f) { has -> if (has) h.boundRow?.let { onFocus?.invoke(it) } }
                h.text.setOnClickListener { h.boundRow?.let(onMore) }
                bindContextListeners(h.text) { h.boundRow }
            }
            TYPE_CHANNEL -> ChannelHolder(
                inflater.inflate(R.layout.item_channel, parent, false).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(128))
                },
            ).also { h ->
                h.itemView.focusZoom(1.03f) { has -> if (has) h.boundRow?.let { onFocus?.invoke(it) } }
                h.itemView.setOnClickListener { h.boundRow?.let(onChannel) }
                bindContextListeners(h.itemView) { h.boundRow }
            }
            else -> CardHolder(inflater.inflate(R.layout.item_card, parent, false)).also { h ->
                h.itemView.focusZoom(1.04f) { has -> if (has) h.boundRow?.let { onFocus?.invoke(it) } }
                h.itemView.setOnClickListener {
                    when (val r = h.boundRow) {
                        is FilmRow -> onClick(r)
                        is MoreRow -> onMore(r)
                        else -> Unit
                    }
                }
                bindContextListeners(h.itemView) { h.boundRow }
            }
        }
    }

    /**
     * Ô của dải vuốt ngang: bề ngang cố định; chỉ gọi setLayoutParams khi kích thước/lề thật sự đổi (tránh requestLayout thừa).
     */
    private fun sizeCell(v: View, row: GridRow) {
        if (cellWidth <= 0) return
        val lp = v.layoutParams as? RecyclerView.LayoutParams ?: return
        val m = v.context.dp(5)
        val targetW: Int
        val targetH: Int
        if (row is ChannelCell) {
            targetW = maxOf(cellWidth * 2, v.context.dp(264)) - 2 * m
            targetH = v.context.dp(128)
        } else if (row is MoreRow && row.tv) {
            targetW = maxOf((cellWidth * 0.62f).toInt(), v.context.dp(96)) - 2 * m
            targetH = v.context.dp(128)
        } else if (row is MoreRow) {
            val pad = v.context.dp(2)
            val poster = (cellWidth - 2 * m - 2 * pad) * 3 / 2
            targetW = maxOf((cellWidth * 0.62f).toInt(), v.context.dp(96)) - 2 * m
            targetH = poster + 2 * pad
        } else {
            targetW = cellWidth - 2 * m
            targetH = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        if (lp.width != targetW || lp.height != targetH ||
            lp.leftMargin != m || lp.topMargin != m || lp.rightMargin != m || lp.bottomMargin != m
        ) {
            lp.width = targetW
            lp.height = targetH
            lp.setMargins(m, m, m, m)
            v.layoutParams = lp
        }
    }

    private fun applyEdgePadding(v: View, top: Int, bottom: Int) {
        val start = edgePadding + v.context.dp(5)
        if (v.paddingLeft != start || v.paddingRight != start || v.paddingTop != top || v.paddingBottom != bottom) {
            v.setPadding(start, top, start, bottom)
        }
    }

    /** Ô kênh (hàng Truyền hình): như ô kênh của màn Truyền hình — chương trình đang phát / trạng thái trận tính lúc vẽ. */
    private fun bindChannel(h: ChannelHolder, row: ChannelCell) {
        h.boundRow = row
        sizeCell(h.itemView, row)
        val c = row.ch
        val ctx = h.itemView.context
        val now = nowSec()
        h.abbr.text = c.name
        h.abbr.visibility = if (c.logo == null) View.VISIBLE else View.INVISIBLE
        ImageLoader.load(h.logo, c.logo, 160, keepAlpha = true)
        h.name.text = if (c.num.isEmpty()) c.name else SpannableString("${c.num}  ${c.name}").apply {
            setSpan(ForegroundColorSpan(0xFF8D959E.toInt()), 0, c.num.length, 0)
        }
        h.star.visibility = if (c.fav) View.VISIBLE else View.INVISIBLE
        val ms = IptvParse.matchState(c.kick, c.dur, now)
        val line = IptvParse.matchLine(c.kick, c.dur, c.nolink, now)
        var frac = -1.0
        h.prog.setTextColor(ctx.colorOf(R.color.text))
        if (line != null) {
            h.prog.text = line
            h.prog.setTextColor(
                when (ms) {
                    IptvParse.Match.LIVE -> 0xFFFF6166.toInt()
                    IptvParse.Match.SOON -> ctx.colorOf(R.color.editorial_gold)
                    IptvParse.Match.OVER -> ctx.colorOf(R.color.text_dim)
                    else -> ctx.colorOf(R.color.text)
                },
            )
            h.time.text = ""
            h.next.text = c.group
            if (ms == IptvParse.Match.LIVE) frac = (now - c.kick) / (c.dur * 60)
        } else {
            val p = c.progs.nowAt(now)
            val n = c.progs.nextAt(now)
            val g = when {
                c.radio -> "📻 Radio · ${c.group}"
                c.vod -> "🎬 ${c.group}"
                else -> c.group
            }
            h.prog.text = p?.t ?: g
            h.time.text = p?.let { "${IptvParse.clock(it.s)}–${IptvParse.clock(it.e)}" } ?: ""
            h.next.text = n?.let { "Tiếp: ${IptvParse.clock(it.s)} ${it.t}" } ?: if (p != null) g else ""
            if (p != null) frac = (now - p.s) / (p.e - p.s)
        }
        h.track.visibility = if (frac >= 0) View.VISIBLE else View.INVISIBLE
        if (frac >= 0) h.track.progress = (frac.coerceIn(0.0, 1.0) * 1000).toInt()
    }

    private fun bindProgress(h: CardHolder, filmUrl: String) {
        val prog = watchProgress[filmUrl] ?: 0
        if (prog > 0) {
            h.watchBar.visibility = View.VISIBLE
            h.watchBar.progress = prog
        } else {
            h.watchBar.visibility = View.GONE
        }
    }

    private fun bindStrip(h: StripHolder, row: StripRow, position: Int) {
        val ctx = h.list.context
        val padTop = ctx.dp(8)
        val padBot = ctx.dp(10)
        if (h.list.paddingLeft != edgePadding || h.list.paddingRight != edgePadding ||
            h.list.paddingTop != padTop || h.list.paddingBottom != padBot
        ) {
            h.list.setPadding(edgePadding, padTop, edgePadding, padBot)
        }
        h.list.onLeftBoundary = onStripLeftBoundary
        val switchedKey = h.key != null && h.key != row.key
        if (switchedKey) saveStrip(h)
        if (h.key != row.key) h.inner.prefetchedTo = -1
        val widthChanged = h.inner.cellWidth != stripCellWidth
        h.inner.cellWidth = stripCellWidth
        h.inner.submitInner(row.cells, watchProgress, progressStamp)
        if (widthChanged && row.cells.isNotEmpty()) {
            h.inner.notifyItemRangeChanged(0, row.cells.size, PAYLOAD_LAYOUT)
        }
        if (h.key != row.key) {
            val state = stripStates[row.key]
            if (state != null) h.list.layoutManager?.onRestoreInstanceState(state) else h.list.scrollToPosition(0)
        }
        h.key = row.key
        prefetchNextStrip(position)
        val requested = stripFocus?.takeIf { it.first == row.key }
        if (requested != null) {
            stripFocus = null
            val at = requested.second.coerceIn(0, (row.cells.size - 1).coerceAtLeast(0))
            h.inner.focusPosition = at
            h.list.scrollToPosition(at)
            h.list.post { h.list.findViewHolderForAdapterPosition(at)?.itemView?.focusForRemote() }
        } else if (position == focusPosition) {
            focusPosition = -1
            h.inner.focusPosition = 0
            h.list.post { h.list.findViewHolderForAdapterPosition(0)?.itemView?.focusForRemote() }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val row = rows[position]
        when {
            PAYLOAD_STRIP in payloads && holder is StripHolder && row is StripRow -> {
                bindStrip(holder, row, position)
            }
            PAYLOAD_PROGRESS in payloads && holder is CardHolder && row is FilmRow -> {
                holder.boundRow = row
                bindProgress(holder, row.film.url)
            }
            PAYLOAD_LAYOUT in payloads -> when (holder) {
                is StripHolder -> if (row is StripRow) bindStrip(holder, row, position)
                is HeaderMoreHolder -> applyEdgePadding(holder.itemView, holder.itemView.paddingTop, holder.itemView.paddingBottom)
                is HeaderHolder -> applyEdgePadding(holder.text, holder.text.paddingTop, holder.text.paddingBottom)
                is CardHolder -> sizeCell(holder.itemView, row)
                is TileHolder -> sizeCell(holder.text, row)
                is ChannelHolder -> sizeCell(holder.itemView, row)
            }
            else -> onBindViewHolder(holder, position)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is HeaderRow -> {
                if (holder is HeaderMoreHolder) {
                    holder.boundMore = row.more
                    holder.boundRowId = row.row
                    holder.text.text = row.title
                    holder.link.visibility = if (Screen.isTv(holder.link.context)) View.GONE else View.VISIBLE
                    holder.text.isLongClickable = row.row != null
                    val ctx = holder.itemView.context
                    val start = edgePadding + ctx.dp(5)
                    val end = edgePadding + ctx.dp(5)
                    if (holder.itemView.paddingLeft != start || holder.itemView.paddingRight != end) {
                        holder.itemView.setPadding(start, 0, end, 0)
                    }
                    holder.text.setPadding(0, ctx.dp(12), ctx.dp(6), ctx.dp(4))
                } else {
                    val h = holder as HeaderHolder
                    h.boundRowId = row.row
                    h.text.text = row.title
                    h.text.isLongClickable = row.row != null
                    val ctx = h.text.context
                    applyEdgePadding(h.text, ctx.dp(12), ctx.dp(4))
                }
            }
            is StripRow -> {
                bindStrip(holder as StripHolder, row, position)
                return
            }
            is NoteRow -> {
                val h = holder as HeaderHolder
                h.boundRowId = null
                h.text.text = row.text
                val ctx = h.text.context
                applyEdgePadding(h.text, ctx.dp(10), ctx.dp(8))
            }
            is ChipRow -> {
                val h = holder as ChipHolder
                h.boundRow = row
                h.text.text = if (row.on) "✓ ${row.label}" else row.label
                h.text.isActivated = row.on
            }
            is ChannelCell -> bindChannel(holder as ChannelHolder, row)
            is MoreRow -> if (holder is TileHolder) {
                holder.boundRow = row
                sizeCell(holder.text, row)
                val label = when {
                    row.tv -> "›\nXem thêm\nkênh"
                    row.count > 0 -> "›\nXem thêm\n${row.count} phim"
                    else -> "›\nXem thêm"
                }
                holder.text.text = SpannableString(label).apply {
                    setSpan(RelativeSizeSpan(2.2f), 0, 1, 0)
                }
            } else {
                val h = holder as CardHolder
                h.boundRow = row
                h.name.text = row.title
                h.badge.visibility = View.GONE
                h.chip.visibility = View.GONE
                h.imdb.visibility = View.GONE
                h.watchBar.visibility = View.GONE
                h.posterScrim.visibility = View.GONE
                h.more.visibility = View.VISIBLE
                h.more.text = if (row.count > 0) "Xem thêm ›\n${row.count} phim" else "Xem thêm ›"
                ImageLoader.load(h.poster, null)
            }
            is FilmRow -> {
                val h = holder as CardHolder
                h.boundRow = row
                sizeCell(h.itemView, row)
                val f = row.film
                h.name.text = f.title
                h.badge.text = f.badge
                h.badge.visibility = if (f.badge.isNullOrEmpty()) View.GONE else View.VISIBLE
                h.chip.text = row.chip
                h.chip.visibility = if (row.chip.isNullOrEmpty()) View.GONE else View.VISIBLE
                h.imdb.text = f.imdb?.label
                h.imdb.visibility = if (f.imdb == null) View.GONE else View.VISIBLE
                bindProgress(h, f.url)
                val hasBottomOverlay = h.badge.visibility == View.VISIBLE || h.imdb.visibility == View.VISIBLE || h.watchBar.visibility == View.VISIBLE
                h.posterScrim.visibility = if (hasBottomOverlay) View.VISIBLE else View.GONE
                h.more.visibility = View.GONE
                val imgW = if (cellWidth > 0) cellWidth.coerceIn(180, 400) else 320
                ImageLoader.load(h.poster, f.poster, imgW)
                prefetchUpcomingFilms(position, imgW)
            }
        }
        if (position == focusPosition) {
            focusPosition = -1
            holder.itemView.post { holder.itemView.focusForRemote() }
        }
        if (!isInner && position >= rows.size - spanCount * 2) holder.itemView.post(onNearEnd)
    }

    private fun prefetchUpcomingFilms(position: Int, imgW: Int) {
        val end = minOf(rows.lastIndex, position + PREFETCH_AHEAD)
        val start = maxOf(position + 1, prefetchedTo + 1)
        if (start > end) return
        prefetchedTo = end
        var urls: ArrayList<String>? = null
        for (i in start..end) {
            val poster = (rows[i] as? FilmRow)?.film?.poster
            if (!poster.isNullOrBlank()) {
                if (urls == null) urls = ArrayList(end - start + 1)
                urls.add(poster)
            }
        }
        if (urls != null) ImageLoader.prefetch(urls, imgW)
    }

    private fun prefetchNextStrip(position: Int) {
        if (isInner) return
        val limit = minOf(rows.lastIndex, position + 4)
        for (i in (position + 1)..limit) {
            val next = rows[i] as? StripRow ?: continue
            var urls: ArrayList<String>? = null
            for (cell in next.cells) {
                val poster = (cell as? FilmRow)?.film?.poster
                if (!poster.isNullOrBlank()) {
                    if (urls == null) urls = ArrayList(PREFETCH_AHEAD)
                    urls.add(poster)
                    if (urls.size >= PREFETCH_AHEAD) break
                }
            }
            if (urls != null) {
                val tag = "${next.key}|${urls[0]}"
                if (prefetchedStrips.size >= 64) prefetchedStrips.clear()
                if (prefetchedStrips.add(tag)) {
                    val imgW = if (stripCellWidth > 0) stripCellWidth.coerceIn(180, 400) else 320
                    ImageLoader.prefetch(urls, imgW)
                }
            }
            break
        }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_FILM = 1
        const val TYPE_NOTE = 2
        const val TYPE_MORE_CARD = 3
        const val TYPE_CHIP = 4
        const val TYPE_STRIP = 5
        const val TYPE_HEADER_MORE = 6
        const val TYPE_MORE_TILE = 7
        const val TYPE_CHANNEL = 8
        const val PREFETCH_AHEAD = 4

        val PAYLOAD_STRIP = Any()
        val PAYLOAD_PROGRESS = Any()
        val PAYLOAD_LAYOUT = Any()

        fun rowId(r: GridRow): String = when (r) {
            is HeaderRow -> "h:${r.row ?: r.title}"
            is NoteRow -> "n:${r.text}"
            is FilmRow -> "f:${r.film.url}"
            is MoreRow -> "m:${r.key}"
            is ChipRow -> "c:${r.id}"
            is StripRow -> "s:${r.key}"
            is ChannelCell -> "ch:${r.slot}:${r.ch.key}"
        }
    }
}
