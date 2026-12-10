package vn.chimto.tv

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import javax.net.ssl.SSLException
import kotlin.math.roundToInt

/** Context.getColorStateList chỉ có từ Android 6. */
fun Context.colorStateOf(id: Int): ColorStateList =
    if (Build.VERSION.SDK_INT >= 23) getColorStateList(id) else @Suppress("DEPRECATION") resources.getColorStateList(id)

/** Context.getColor chỉ có từ Android 6; app chạy từ Android 5. */
fun Context.colorOf(id: Int): Int =
    if (Build.VERSION.SDK_INT >= 23) getColor(id) else @Suppress("DEPRECATION") resources.getColor(id)

val mainHandler = Handler(Looper.getMainLooper())
private val io: ExecutorService = AppPools.fifoPool(6, "chimto-io")
internal val playIo: ExecutorService = AppPools.fifoPool(4, "chimto-play")

/** Chạy work ở luồng nền rồi trả kết quả về luồng chính (bỏ qua nếu màn hình đã đóng). */
/** Như background nhưng luôn gọi done (việc nền không gắn với một màn hình, vd kiểm phim theo dõi). */
fun <T> inBackground(work: () -> T, done: (Result<T>) -> Unit) {
    io.execute {
        val r = runCatching(work)
        mainHandler.post { done(r) }
    }
}

fun <T> Activity.background(work: () -> T, done: (Result<T>) -> Unit) {
    io.execute {
        val r = runCatching(work)
        mainHandler.post { if (!isFinishing && !isDestroyed) done(r) }
    }
}

/** Tách việc mở phim khỏi hàng đợi tải trang chủ và phim liên quan. */
fun <T> Activity.playBackground(work: () -> T, done: (Result<T>) -> Unit) {
    playIo.execute {
        val result = runCatching(work)
        mainHandler.post { if (!isFinishing && !isDestroyed) done(result) }
    }
}

/**
 * Phím ESC của bàn phím rời (điện thoại / TV box cắm bàn phím) = Back. Android chỉ tự đổi ESC thành Back khi không ai
 * nhận ESC trước — WebView chuyển ESC cho trang web / trình phát, bàn phím ảo cũng có thể nhận — nên app tự làm. Gọi ở
 * đầu dispatchKeyEvent; true = đã xử lý.
 */
fun Activity.escapeAsBack(e: KeyEvent): Boolean {
    if (e.keyCode != KeyEvent.KEYCODE_ESCAPE) return false
    @Suppress("DEPRECATION")
    if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) onBackPressed()
    return true
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

fun Throwable.friendly(): String {
    // Đang bật proxy mà proxy vừa báo lỗi (sai mật khẩu, proxy chết…): nói rõ là do proxy
    if (AppProxy.active && this !is Http.HttpError) {
        AppProxy.recentError()?.let { return "Proxy: $it.\nKiểm tra Cài đặt → Proxy SOCKS5, hoặc tắt proxy." }
    }
    // Bắt tay HTTPS hỏng / treo: hay là nhà mạng chặn theo tên trang → gợi ý bật Vượt chặn nhà mạng
    val hint = if (!Prefs.unblock && (this is SocketTimeoutException || this is SSLException))
        "\nNếu nhà mạng chặn trang này: bật Cài đặt → Vượt chặn nhà mạng." else ""
    return when (this) {
        is UnknownHostException -> "Không tìm thấy trang. Kiểm tra mạng hoặc đổi link trong Cài đặt."
        is SocketTimeoutException -> "Trang phản hồi quá chậm, thử lại sau."
        is SSLException -> "Lỗi kết nối bảo mật (SSL) tới trang."
        else -> message ?: javaClass.simpleName
    } + AppProxy.note() + hint
}

private val FOCUS_INTERPOLATOR = DecelerateInterpolator()

/**
 * Phóng to nhẹ khi được chọn bằng remote (mặc định 1.04 để luôn nằm gọn trong khoảng đệm an toàn của khung cha).
 * Không có bóng đổ (outlineProvider = null) vì GPU của TV yếu vẽ bóng rất tốn; translationZ nhỏ chỉ để ô được chọn
 * vẽ đè lên ô bên cạnh khi phóng to.
 */
fun View.focusZoom(scale: Float = 1.04f, onFocus: ((Boolean) -> Unit)? = null) {
    outlineProvider = null
    setOnFocusChangeListener { v, has ->
        v.animate().cancel()
        val target = if (has) scale else 1f
        v.animate().scaleX(target).scaleY(target).setDuration(90L).setInterpolator(FOCUS_INTERPOLATOR).start()
        v.translationZ = if (has) 1f else 0f
        onFocus?.invoke(has)
    }
}

private val roundOutlines = ConcurrentHashMap<Int, ViewOutlineProvider>()

/** Dùng chung một ViewOutlineProvider cho cùng bán kính bo góc (tránh cấp phát mỗi ViewHolder). */
fun roundOutline(radiusPx: Int): ViewOutlineProvider = roundOutlines.getOrPut(radiusPx) {
    val r = radiusPx.toFloat()
    object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, r)
        }
    }
}

/** Khung bo góc cắt sạch toàn bộ lớp con (ảnh, dải tiến độ, lớp phủ) — không bị góc vuông thò ra ngoài viền bo. */
class RoundedFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {
    init {
        outlineProvider = roundOutline(context.dp(10))
        clipToOutline = true
    }

    fun setCornerRadiusDp(dp: Int) {
        outlineProvider = roundOutline(context.dp(dp))
    }
}

/**
 * Ô nhập một dòng: ▲/▼ của bàn phím vật lý luôn chuyển sang mục khác
 * (Android mặc định giữ phím mũi tên của bàn phím trong ô chữ, remote thì không).
 */
/**
 * Mở bàn phím ảo cho ô nhập vừa nhận tiêu điểm bằng mã (vd chọn «Tìm kiếm» trong menu). Lỗi gặp trên tivi Skyworth
 * (Android 11) và TX3 (Android 9), 11/2026: tiêu điểm vào ô ngay trong lúc xử lý phím OK của menu thì Android không báo cho
 * bàn phím (bàn phím vẫn gắn với mục menu: showSoftInput trả false, bấm OK vào ô cũng không mở) — di tiêu điểm bằng
 * phím lên / xuống thì được. Cách làm: thử mở; bàn phím chưa nhận ô (imm.isActive = false) thì trả tiêu điểm khỏi ô rồi
 * đặt lại để Android báo lại cho bàn phím; thử lại mỗi 150 ms, tối đa khoảng 1,5 giây, thôi ngay khi người xem đã rời ô.
 * Android 11+ gọi thêm cách mới (WindowInsetsController).
 */
fun View.openKeyboard(tries: Int = 0) {
    postDelayed({
        if (!isAttachedToWindow || !hasFocus()) return@postDelayed
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (!imm.isActive(this) && tries > 0 && hasWindowFocus()) {
            // Báo lại cho bàn phím: bỏ tiêu điểm rồi lấy lại (cùng ô, người xem không thấy khác)
            isFocusable = false
            isFocusable = true
            requestFocus()
        }
        if (Build.VERSION.SDK_INT >= 30) windowInsetsController?.show(android.view.WindowInsets.Type.ime())
        val sent = imm.showSoftInput(this, 0)
        if ((!sent || !imm.isActive(this)) && tries < 10) openKeyboard(tries + 1)
    }, if (tries == 0) 0L else 150L)
}

fun EditText.leaveWithUpDown() {
    setOnKeyListener { v, keyCode, e ->
        val dir = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            else -> return@setOnKeyListener false
        }
        if (e.action == KeyEvent.ACTION_DOWN) v.focusSearch(dir)?.requestFocus(dir)
        true
    }
}

/** Báo lỗi ngay dưới ô nhập và đưa con trỏ về ô: Android chỉ hiện chữ báo khi ô đang có con trỏ (đứng ở nút thì chỉ thấy dấu !). */
fun EditText.showError(msg: String) {
    requestFocus()
    error = msg
}

fun formatTime(seconds: Double): String {
    val s = seconds.coerceAtLeast(0.0).toLong()
    val h = s / 3600
    val m = s % 3600 / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** Thông báo nhỏ tự ẩn (Toast hệ thống trên một số TV box bị ẩn sau WebView toàn màn hình). */
class Notice(private val view: TextView) {
    private val hide = Runnable { view.visibility = View.GONE }

    /** Không hiện gì (phim đang thu nhỏ — hình trong hình: cửa sổ quá nhỏ cho chữ). */
    var muted = false
        set(value) {
            field = value
            if (value) hide()
        }

    fun show(text: String, ms: Long = 3000) {
        if (muted) return
        view.text = text
        view.visibility = View.VISIBLE
        view.removeCallbacks(hide)
        view.postDelayed(hide, ms)
    }

    fun hide() {
        view.removeCallbacks(hide)
        view.visibility = View.GONE
    }
}

/**
 * Poster tỉ lệ 2:3, cao theo chiều rộng ô lưới.
 * Kích thước không phụ thuộc ảnh, nên khi ảnh tải xong không cần đo lại cả lưới
 * (mặc định ImageView gọi requestLayout → RecyclerView bố cục lại toàn bộ, gây khựng trên TV yếu).
 */
class PosterView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ImageView(context, attrs) {
    private var settingImage = false
    private val placeholderColor = context.colorOf(R.color.surface2)
    private var showingImage = false

    init {
        clipToOutline = true
        outlineProvider = roundOutline(context.dp(10))
        setBackgroundColor(placeholderColor)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, w * 3 / 2)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        settingImage = true
        super.setImageDrawable(drawable)
        // Chỉ đổi nền khi chuyển giữa trạng thái giữ chỗ ↔ đã có ảnh (tránh overdraw & invalidate thừa khi tái sử dụng ô)
        val hasImage = drawable != null
        if (hasImage != showingImage) {
            showingImage = hasImage
            if (hasImage) background = null else setBackgroundColor(placeholderColor)
        }
        settingImage = false
    }

    override fun requestLayout() {
        if (!settingImage) super.requestLayout()
    }
}

/**
 * Hai nhãn ở đáy ảnh bìa: nhãn tập (con thứ nhất, sát mép trái) và điểm IMDb (con thứ hai, sát mép phải). Đủ chỗ thì nằm
 * chung một hàng; thẻ hẹp hoặc nhãn tập dài («Hoàn Tất (16/16)», điện thoại cầm dọc) thì nhãn IMDb lên hàng trên, vẫn sát
 * mép phải. Trước 2.16.1 hai nhãn là hai lớp riêng trong FrameLayout nên đè lên nhau.
 */
class BadgeRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private val gap = (4 * resources.displayMetrics.density).roundToInt()
    private var stacked = false

    private fun shown(i: Int): View? = getChildAt(i)?.takeIf { it.visibility != GONE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        // Mỗi nhãn tối đa rộng bằng thẻ (nhãn dài hơn thì chữ bị cắt bằng dấu …), cao tuỳ chữ
        val atMost = MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val left = shown(0)
        val right = shown(1)
        left?.measure(atMost, free)
        right?.measure(atMost, free)
        val lh = left?.measuredHeight ?: 0
        val rh = right?.measuredHeight ?: 0
        stacked = needsTwoRows(w, left?.measuredWidth ?: 0, right?.measuredWidth ?: 0, gap)
        setMeasuredDimension(w, if (stacked) lh + gap + rh else maxOf(lh, rh))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        shown(0)?.let { it.layout(0, h - it.measuredHeight, it.measuredWidth, h) }
        shown(1)?.let {
            val top = if (stacked) 0 else h - it.measuredHeight
            it.layout(w - it.measuredWidth, top, w, top + it.measuredHeight)
        }
    }

    companion object {
        /** Hai nhãn rộng [left] và [right] (0 = không có nhãn đó) có phải xếp hai hàng trong bề ngang [width] không. */
        fun needsTwoRows(width: Int, left: Int, right: Int, gap: Int): Boolean =
            left > 0 && right > 0 && left + gap + right > width
    }
}
