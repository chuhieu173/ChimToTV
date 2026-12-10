package vn.chimto.tv

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.util.Rational
import android.view.GestureDetector
import kotlin.math.hypot
import android.view.ScaleGestureDetector
import android.text.style.RelativeSizeSpan
import android.text.SpannableString
import android.media.AudioManager
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Phát một tập phim.
 *
 * Trình phát của trang chỉ chạy khi nằm trong iframe của chính trang phim, nên app dựng một trang bọc
 * (assets/player.html) với origin = địa chỉ tập phim, đặt trình phát vào iframe, rồi khi WebView tải
 * tài liệu của iframe thì app tự tải hộ và chèn assets/player-agent.js vào đầu. Agent nhận lệnh
 * (phát / dừng / tua) qua postMessage và báo trạng thái lên trang bọc; app đọc trạng thái mỗi giây.
 * Server cho link HLS trực tiếp (.m3u8, trang Next.js kiểu PhimMoi): app phát bằng trang riêng assets/hls.html
 * (hls.js đóng kèm, bỏ quảng cáo chèn giữa phim), agent nằm ngay trong trang đó.
 *
 * Hình trong hình (Android 7+ có tính năng này): nút trong menu ▼, hoặc bấm Home lúc đang phát (Cài đặt) → phim thu
 * nhỏ vào góc, màn trước đó của app (hoặc màn hình chính TV) hiện bên dưới. Chỉ có một trình phát (singleTask): chọn
 * phim khác lúc đang thu nhỏ thì phim đó mở ngay trong trình phát này (onNewIntent), phóng to lại toàn màn hình.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : BaseActivity() {
    // Có thanh điều khiển cảm ứng riêng (có nút Thoát), khỏi nút "‹ Quay lại" chung
    override val touchBackLabel: String? = null

    companion object {
        fun intent(context: Context, film: FilmDetail, ep: Episode): Intent =
            Intent(context, PlayerActivity::class.java).putExtra("film", film.url).putExtra("ep", ep.url)

        private const val ACTION_PIP = "vn.chimto.tv.PIP"

        private var currentRef: WeakReference<PlayerActivity>? = null
        private val current: PlayerActivity? get() = currentRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        /** Phim đang thu nhỏ trong hình trong hình của hệ thống (Android PiP) — bộ thu hồi nền không can thiệp. */
        val isInSystemPip: Boolean get() = current?.let { it.inPip || it.inPipNow() } == true

        /** Màn khác (màn chính) cập nhật khi phim vào / ra khỏi cửa sổ nhỏ. */
        val pipListeners = ArrayList<() -> Unit>()

        private var pipSupport: Boolean? = null

        /**
         * TV / máy dùng được hình trong hình. Nhiều TV bị hãng tắt hẳn (Skyworth); máy ít RAM (TX3: ro.config.low_ram)
         * hoặc không cho chia màn hình thì vẫn khai báo có, nhưng Android báo "Device doesn't support picture-in-picture
         * mode" khi dùng — xét giống Android (ActivityManager.supportsMultiWindow).
         */
        @SuppressLint("DiscouragedApi") // config_supportsMultiWindow chỉ đọc được bằng tên
        fun pipSupported(context: Context): Boolean = pipSupport ?: run {
            val sys = android.content.res.Resources.getSystem()
            val multiWindow = sys.getIdentifier("config_supportsMultiWindow", "bool", "android").let { it == 0 || sys.getBoolean(it) }
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            (Build.VERSION.SDK_INT >= 24 && context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
                !am.isLowRamDevice && multiWindow).also { pipSupport = it }
        }

        /** Phim đang thu nhỏ — hình trong hình hoặc cửa sổ nhỏ trong app (vd "Tiên Nghịch — Tập 165"); null = không có. */
        val pipTitle: String?
            get() = current?.takeIf { it.small }?.let { p -> p.osdTitle.text.toString().ifEmpty { "phim đang xem" } }

        /** Phóng phim đang thu nhỏ ra toàn màn hình (mở lại trình phát duy nhất — singleTask, task riêng). */
        fun expandPip(context: Context) {
            if (current?.small != true) return
            context.startActivity(Intent(context, PlayerActivity::class.java).putExtra("expand", true))
        }

        fun closePip() {
            current?.takeIf { it.small }?.finish()
        }

        /** Thoát app (Back ở màn chính) lúc phim đang ở cửa sổ nhỏ trong app: tắt phim (ra ngoài app không xem được). */
        fun closeMini() {
            current?.takeIf { it.mini }?.finish()
        }

        /** Đóng hẳn trình phát (khi người xem bấm đúp Back thoát app hoặc tới Chặng 2 thu hồi RAM ở nền): lưu chỗ xem rồi đóng. */
        fun closeAll() {
            val p = current ?: return
            p.savePosition()
            if (!p.saveDisabled) p.session?.save(System.currentTimeMillis())
            p.session = null
            p.finish()
        }

        /** Chặng 1 khi app ở nền: lưu chính xác giây đang xem rồi giải phóng ExoPlayer / WebView nhưng giữ vỏ màn trình phát. */
        fun suspendInBackground() {
            current?.suspendMediaIfStopped()
        }

        /** Rời hẳn app (Home, mở app khác) lúc phim ở cửa sổ nhỏ trong app: dừng phim, lưu chỗ xem, ngừng nhịp đọc 1 s. */
        fun appLeft() {
            val p = current?.takeIf { it.mini } ?: return
            p.cmd("pause")
            p.savePosition()
            mainHandler.removeCallbacks(p.poll)
            p.pauseWebViewDelayed()
        }

        /**
         * Quay lại app (bấm biểu tượng app) mà trình phát toàn màn hình đang nằm ở nền — trình phát chạy task riêng nên
         * Android mở màn chính: đưa trình phát ra lại như trước.
         */
        fun showHidden(context: Context) {
            val p = current ?: return
            if (p.small || !p.stopped) return
            context.startActivity(Intent(context, PlayerActivity::class.java).putExtra("expand", true))
        }

        /** Đổi người xem: lưu chỗ đang xem cho người cũ rồi đóng trình phát (đang thu nhỏ). */
        fun closeForProfileSwitch() {
            val p = current ?: return
            p.savePosition()
            p.session?.save(System.currentTimeMillis())
            p.session = null
            p.saveDisabled = true
            p.finish()
        }

        /** Phím phát / dừng / tua / chuyển tập (remote, bàn phím) bấm ở màn khác lúc phim đang thu nhỏ: điều khiển phim. */
        fun mediaKey(e: KeyEvent): Boolean {
            val p = current?.takeIf { it.small } ?: return false
            val what = when (e.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> "toggle"
                KeyEvent.KEYCODE_MEDIA_PLAY -> "play"
                KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> "pause"
                KeyEvent.KEYCODE_MEDIA_REWIND -> "back10"
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "fwd10"
                KeyEvent.KEYCODE_MEDIA_NEXT -> "next"
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "prev"
                else -> return false
            }
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) p.pipCommand(what)
            return true
        }

        /** Hàng "Xem tiếp": mở thẳng tập trong lịch sử; tập đó đã xem hết thì mở tập kế tiếp. */
        fun resume(context: Context, item: HistoryItem): Intent =
            Intent(context, PlayerActivity::class.java).putExtra("film", item.filmUrl).putExtra("ep", item.epUrl)
                .putExtra("continue", true)

        private val RATES = listOf(1.0, 1.25, 1.5, 2.0, 0.75)

        /** Hẹn giờ tắt (phút); -1 = hết tập đang xem. */
        private val SLEEP = listOf(0, 30, 60, 90, -1)

        private fun rateText(r: Double) = (if (r % 1.0 == 0.0) "${r.toInt()}" else r.toString().replace('.', ',')) + "×"

        /** hls.html tải hls.js từ đường dẫn này (cùng origin với trang tập), app trả tệp trong assets. */
        private const val HLS_JS = "/__chimto/hls.js"

        /** Bản hls.js đầy đủ (có luồng âm thanh tách rời) — chỉ trang dùng Video.hls (dexter.pw). */
        private const val HLS_FULL_JS = "/__chimto/hls-full.js"

        private val HEAD_OPEN_RE = Regex("<head(\\s[^>]*)?>", RegexOption.IGNORE_CASE)
        private val HTML_OPEN_RE = Regex("<html(\\s[^>]*)?>", RegexOption.IGNORE_CASE)

        private val DROP_HEADERS = setOf(
            "content-security-policy", "content-security-policy-report-only", "content-length",
            "content-encoding", "transfer-encoding", "set-cookie", "content-type",
        )
    }

    private data class PlayState(
        val t: Double, val d: Double, val paused: Boolean, val ended: Boolean, val waiting: Boolean, val ready: Boolean,
        val droppedFrames: Int, val totalFrames: Int, val videoWidth: Int = 0, val videoHeight: Int = 0,
    )

    // ---- Hình trong hình ----

    /** Đang thu nhỏ trong cửa sổ hình trong hình. */
    private var inPip = false

    /** Đang ở cửa sổ nhỏ trong app (MiniPlayer) — TV không có hình trong hình. */
    private var mini = false
    private val small get() = inPip || mini

    /** Chỗ của WebView trong màn trình phát (lấy lại từ cửa sổ nhỏ khi phóng to). */
    private lateinit var webHost: ViewGroup
    private lateinit var exoHost: ViewGroup

    /** Vừa ở cửa sổ nhỏ mà chưa quay lại toàn màn hình: dừng hẳn (onStop) lúc này = người xem đã đóng cửa sổ nhỏ. */
    private var leftPip = false
    private var stopped = false
    private var pipReceiverOn = false

    /** Nút trong cửa sổ nhỏ đang vẽ cho trạng thái này (đổi phát ↔ dừng / khung hình thì vẽ lại). */
    private var pipShownPaused: Boolean? = null
    private var pipShownWidth = -1

    /** Đã lưu chỗ xem cho người xem cũ rồi đóng (đổi người xem): không ghi gì nữa. */
    private var saveDisabled = false

    /** Số lần mở phim (mở phim khác trong lúc đang thu nhỏ thì bỏ kết quả tải của phim cũ). */
    private var loadToken = 0

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            i.getStringExtra("do")?.let { pipCommand(it) }
        }
    }

    private val pipClosedCheck = Runnable { if (stopped && !isFinishing) finish() }

    private var webView: WebView? = null
    private lateinit var fullscreen: FrameLayout
    private lateinit var loading: View
    private lateinit var loadingProgress: View
    private lateinit var loadingText: TextView
    private lateinit var loadingHint: TextView
    private var lastHintTouch: Boolean? = null
    private lateinit var osd: View
    private lateinit var osdTitle: TextView
    private lateinit var osdState: TextView
    private lateinit var osdTime: TextView
    private lateinit var osdProgress: ProgressBar
    private lateinit var panel: View
    private lateinit var panelTitle: TextView
    private lateinit var serverRow: LinearLayout
    private lateinit var serverLabel: TextView
    private var serverHint: CharSequence = ""
    private lateinit var groupRow: LinearLayout
    private lateinit var groupLabel: TextView
    private lateinit var notice: Notice
    private lateinit var introLabel: TextView
    private lateinit var btnIntroStart: TextView
    private lateinit var btnIntroEnd: TextView
    private lateinit var btnIntroClear: TextView
    private lateinit var btnSpeed: TextView
    private lateinit var touchLayer: View
    private lateinit var gestureHud: TextView
    private lateinit var touchBar: View
    private lateinit var touchTitle: TextView
    private lateinit var touchTime: TextView
    private lateinit var touchDuration: TextView
    private lateinit var touchSeek: SeekBar
    private lateinit var touchPlay: TextView
    private var touchDragging = false
    private val hideTouchBar = Runnable { touchBar.visibility = View.INVISIBLE }
    private lateinit var btnFit: TextView
    private lateinit var btnSleep: TextView
    private lateinit var btnSub: TextView
    private lateinit var btnSubEarly: TextView
    private lateinit var btnSubLate: TextView
    private lateinit var btnQuality: TextView

    private var agentJs = ""
    private var focusJs = ""
    private var wrapperHtml = ""
    private var hlsHtml = ""
    private lateinit var filmUrl: String

    private var detail: FilmDetail? = null
    private var group: EpisodeGroup? = null
    private val episodes get() = group?.episodes.orEmpty()
    private var index = 0

    // Chế độ mở thẳng trang tập (trang có trình phát tự xác thực, vd hoathinh3d.pw)
    private var pageMode = false
    private var source: EpisodeSource? = null
    private var server: Server? = null
    private var token = 0

    /**
     * Số thứ tự lần nạp trang phát (gắn vào trang: window.__chimtoLoad). Chuyển tập trên TV chậm, trang cũ còn trả lời
     * vài giây sau khi đã chuyển — trạng thái của nó (thời gian tập cũ) không được tính cho tập mới.
     */
    private var pageLoad = 0

    // Đọc từ luồng của shouldInterceptRequest
    @Volatile private var embedUrl: String? = null
    @Volatile private var episodeUrl: String = ""

    // Đang phát link HLS bằng hls.html (không qua iframe)
    private var hlsUrl: String? = null
    private lateinit var exoView: PlayerView
    private var exo: ExoPlayer? = null
    private var nativeMode = false
    private var nativeVideo: Video? = null
    private var nativeSrc: EpisodeSource? = null
    private var nativeFallbackTried = false
    private var webBlank = true
    private var nextPrefetched = false
    private var groupButtonsBuiltFor: FilmDetail? = null
    private var serverButtonsBuiltFor: EpisodeSource? = null
    private var preAttachToken = -1
    private var preAttachWeb = true
    private val preAttachPlayerRun = Runnable {
        if (isFinishing || isDestroyed || preAttachToken != token) return@Runnable
        if (preAttachWeb) {
            if (!nativeMode && webView == null) ensureWebView()
        } else if (exo == null) {
            ensureExo()
        }
    }
    private val postStartPanelWarmupRun = Runnable {
        if (!isFinishing && !isDestroyed && started) ensurePanelButtons()
    }

    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val w = PlayerWarmup.acquireWebView(this)
        (w.parent as? ViewGroup)?.removeView(w)
        webHost.addView(w, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        webView = w
        setupWebView(w)
        if (nativeMode) w.visibility = View.GONE
        return w
    }

    private fun activeVideoView(): View? = if (nativeMode) exoView else webView

    private fun refreshVideoViews() {
        webView?.visibility = if (nativeMode) View.GONE else View.VISIBLE
        exoView.visibility = if (nativeMode) View.VISIBLE else View.GONE
        if (mini) {
            if (nativeMode) webView?.let { MiniPlayer.release(it) } else MiniPlayer.release(exoView)
            restoreVideoViews()
            activeVideoView()?.let { v ->
                MiniPlayer.start(v, osdTitle.text.toString()) { a -> expandPip(a) }
                MiniPlayer.reattach()
            }
        }
    }

    private fun restoreVideoViews() {
        webView?.let { w ->
            if (w.parent == null) {
                webHost.addView(w, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }
        if (exoView.parent == null) {
            val idx = (exoHost.indexOfChild(webHost) + 1).coerceIn(0, exoHost.childCount)
            exoHost.addView(exoView, idx, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    /** Phụ đề rời của tập đang phát (dexter.pw): danh sách, tệp đang hiện (-1 = tắt), độ lệch (giây, + = chữ muộn hơn). */
    private var subs: List<SubTrack> = emptyList()
    private var subIdx = -1
    private var subDelay = 0.0
    private var errShown = false
    private var lastAdAt = 0L

    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    private var state: PlayState? = null
    private var started = false
    private var resumeAt = 0
    private var suspendedInBg = false
    private var suspendedResumeSec = 0
    private var exactResumeOnce = false

    /**
     * Đã ra lệnh tua tới chỗ xem dở (resumeAt) mà trình phát chưa tua xong — TV chậm có khi mất hàng chục giây. Trong
     * lúc đó thời gian trình phát báo là giây đầu tập: không được lưu đè / mang sang thay cho chỗ xem dở.
     */
    private var resumePending = false
    private var resumeIssuedAt = 0L
    private var endedHandled = false
    private var hintShown = false
    private var loadStartedAt = 0L
    private var lastSave = 0L
    private var seekTarget: Double? = null

    /** Tốc độ phát (cả lần xem này, mọi tập), mặc định 1×. */
    private var rate = 1.0

    /** Hẹn giờ tắt: lựa chọn (chỉ số trong SLEEP), giờ hết hẹn; hết giờ thì dừng phim, chờ 60 giây rồi thoát ra màn hình chính TV. */
    private var sleepChoice = 0
    private var sleepAt = 0L
    private var sleepGraceUntil = 0L

    /**
     * Chỗ bắt đầu báo trước cho trình phát của trang nạp tiếp theo (giây; 0 = đầu tập): chỗ xem dở, hoặc chỗ hết nhạc mở
     * đầu khi nhạc nằm ngay đầu tập. Đọc từ luồng của shouldInterceptRequest (chèn vào agent).
     */
    @Volatile private var startHint = 0

    /** Tập này đã qua đoạn nhạc mở đầu (đã tự tua qua, xem tiếp từ giữa, hoặc tự xem qua). */
    private var introDone = false

    // Chấm điểm server: lần phát hiện tại + gợi ý đổi server khi giật nhiều (OK để chuyển)
    private var session: PlaySession? = null
    private var suggested = false
    private var suggestion: Server? = null
    private var suggestionUntil = 0L

    @Volatile private var pushedLoadId = -1
    @Volatile private var pushedStateJson: String? = null
    @Volatile private var pushedSubNote: String? = null
    private val pushQueued = AtomicBoolean(false)
    private val flushPushedState = Runnable {
        pushQueued.set(false)
        if (isFinishing || isDestroyed || nativeMode) return@Runnable
        val id = pushedLoadId
        if (id != pageLoad) return@Runnable
        val rawJson = pushedStateJson
        val note = pushedSubNote
        val obj = rawJson?.takeIf { it.isNotEmpty() && it != "null" }?.let {
            try {
                JSONObject(it)
            } catch (_: Exception) {
                null
            }
        }
        processWebStateJson(obj, note, fromPush = true)
    }

    @androidx.annotation.Keep
    private inner class ChimToBridge {
        @androidx.annotation.Keep
        @JavascriptInterface
        fun onState(loadId: Int, stateJson: String?, subNote: String?) {
            pushedLoadId = loadId
            pushedStateJson = stateJson
            pushedSubNote = subNote
            if (pushQueued.compareAndSet(false, true)) {
                mainHandler.post(flushPushedState)
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (nativeMode) pollNative() else webView?.evaluateJavascript("[window.__chimtoLoad||0,window.__chimtoState||null,window.__chimtoSubNote||null]") { onState(it) }
            mainHandler.postDelayed(this, 1000)
        }
    }
    private val hideOsd = Runnable { osd.visibility = View.GONE }

    /**
     * Chromium (`MediaSessionImpl`) và Media3 giữ `AudioFocus = GAIN` ngay cả sau khi video đã `pause()` + `webView.onPause()`.
     * Xin tạm `AUDIOFOCUS_GAIN` dài hạn rồi nhả ngay lập tức để `MediaFocusControl` đẩy `AUDIOFOCUS_LOSS` xuống trình phát và
     * làm sạch ngăn xếp `AudioFocus` về `none` trong ~130 ms sau khi bấm Home / thoát.
     */
    private fun abandonPlayerAudioFocus() {
        if (inPipNow()) return
        val am = applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setOnAudioFocusChangeListener {}
                .build()
            am.requestAudioFocus(req)
            am.abandonAudioFocusRequest(req)
        } else {
            @Suppress("DEPRECATION")
            val l = AudioManager.OnAudioFocusChangeListener {}
            @Suppress("DEPRECATION")
            am.requestAudioFocus(l, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(l)
        }
    }

    private val pauseWebViewRun = Runnable {
        if (!isFinishing && !isDestroyed && !inPipNow()) {
            webView?.onPause()
            if (!webBlank || exo != null) abandonPlayerAudioFocus()
        }
    }

    private fun pauseWebViewDelayed() {
        mainHandler.removeCallbacks(pauseWebViewRun)
        if (webView == null) {
            if (exo != null) abandonPlayerAudioFocus()
            return
        }
        if (isFinishing) {
            webView?.onPause()
            if (!webBlank || exo != null) abandonPlayerAudioFocus()
        } else {
            // Chờ 120 ms để khung iframe chéo tên miền (streamfree…) kịp nhận postMessage('pause') trước khi đóng băng JS và nhả AudioFocus
            mainHandler.postDelayed(pauseWebViewRun, 120L)
        }
    }

    private val flushSeek = Runnable {
        val target = seekTarget ?: return@Runnable
        seekTarget = null
        resumePending = false // người xem tự tua: từ giờ lấy theo trình phát
        session?.seeked()
        cmd("seekTo", target)
        state = state?.copy(t = target)
        lastSave = System.currentTimeMillis()
        savePosition()
        updateOsd()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        webHost = findViewById(R.id.webHost)
        exoView = findViewById(R.id.exoView)
        exoHost = exoView.parent as ViewGroup
        fullscreen = findViewById(R.id.fullscreen)
        loading = findViewById(R.id.loading)
        loadingProgress = findViewById(R.id.loadingProgress)
        loadingText = findViewById(R.id.loadingText)
        loadingHint = findViewById(R.id.loadingHint)
        osd = findViewById(R.id.osd)
        osdTitle = findViewById(R.id.osdTitle)
        osdState = findViewById(R.id.osdState)
        osdTime = findViewById(R.id.osdTime)
        osdProgress = findViewById(R.id.osdProgress)
        panel = findViewById(R.id.panel)
        panelTitle = findViewById(R.id.panelTitle)
        serverRow = findViewById(R.id.serverRow)
        serverLabel = findViewById(R.id.serverLabel)
        serverHint = serverLabel.text
        groupRow = findViewById(R.id.groupRow)
        groupLabel = findViewById(R.id.groupLabel)
        notice = Notice(findViewById(R.id.notice))
        introLabel = findViewById(R.id.introLabel)
        btnIntroStart = findViewById(R.id.btnIntroStart)
        btnIntroEnd = findViewById(R.id.btnIntroEnd)
        btnIntroClear = findViewById(R.id.btnIntroClear)
        btnSpeed = findViewById(R.id.btnSpeed)
        touchLayer = findViewById(R.id.touchLayer)
        gestureHud = findViewById(R.id.gestureHud)
        touchBar = findViewById(R.id.touchBar)
        touchTitle = findViewById(R.id.touchTitle)
        touchTime = findViewById(R.id.touchTime)
        touchDuration = findViewById(R.id.touchDuration)
        touchSeek = findViewById(R.id.touchSeek)
        touchPlay = findViewById(R.id.touchPlay)
        btnFit = findViewById(R.id.btnFit)
        btnSleep = findViewById(R.id.btnSleep)
        btnSub = findViewById(R.id.btnSub)
        btnSubEarly = findViewById(R.id.btnSubEarly)
        btnSubLate = findViewById(R.id.btnSubLate)
        btnQuality = findViewById(R.id.btnQuality)

        val scripts = PlayerWarmup.assets(this)
        agentJs = scripts.agent
        focusJs = scripts.focus
        wrapperHtml = scripts.wrapper
        hlsHtml = scripts.hls
        setupPanel()
        setupTouch()
        setupPip()

        val film = intent.getStringExtra("film")
        val epUrl = intent.getStringExtra("ep")
        if (film == null || epUrl == null) {
            finish() // vd "Phóng to" mà phim thu nhỏ vừa bị đóng
            return
        }
        currentRef = WeakReference(this)
        load(film, epUrl)
    }

    private fun schedulePreAttach(epUrl: String, t: Int) {
        val cleanEpPath = epUrl.substringBefore('?')
        val directStream = cleanEpPath.endsWith(".m3u8", ignoreCase = true) || cleanEpPath.endsWith(".mp4", ignoreCase = true)
        val needsWebLikely = NguonC.isSite(epUrl) || Dexter.isSite(epUrl) || (!ApiSite.isKnown(epUrl) && !directStream)
        mainHandler.removeCallbacks(preAttachPlayerRun)
        if (needsWebLikely && webView == null) {
            if (PlayerWarmup.hasWarmWebView()) {
                ensureWebView()
            } else {
                preAttachToken = t
                preAttachWeb = true
                mainHandler.postDelayed(preAttachPlayerRun, 16L)
            }
        } else if (!needsWebLikely && exo == null) {
            preAttachToken = t
            preAttachWeb = false
            mainHandler.postDelayed(preAttachPlayerRun, 16L)
        }
    }

    private fun load(film: String, epUrl: String) {
        filmUrl = film
        val t = ++loadToken
        PlayPrefetch.prioritize(epUrl)
        val cached = Site.cachedDetail(film)
        if (cached != null) {
            start(cached, epUrl)
        } else {
            showLoading("Đang tải thông tin phim…")
            schedulePreAttach(epUrl, token)
            val canPreSrc = !(intent.getBooleanExtra("continue", false) && Prefs.finished(epUrl))
            val preSrc: Future<EpisodeSource?>? = if (canPreSrc) {
                playIo.submit(Callable {
                    runCatching {
                        PlayPrefetch.takeSource(epUrl)
                            ?: if (!WebFetch.needs(epUrl)) Site.source(epUrl) else null
                    }.getOrNull()
                })
            } else {
                null
            }
            playBackground({ Site.detail(film) }) { r ->
                if (t != loadToken) return@playBackground
                r.onSuccess { start(it, epUrl, preSrc, epUrl) }
                    .onFailure { showError("Không tải được phim.\n${it.friendly()}") }
            }
        }
    }

    /**
     * Trình phát đang mở (thường là đang thu nhỏ) mà người xem chọn phim / tập khác, hoặc bấm "Phóng to": hệ thống đưa
     * trình phát duy nhất này ra toàn màn hình; phim khác thì lưu chỗ xem phim cũ rồi mở phim mới.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        exitMini()
        if (intent.getBooleanExtra("expand", false)) return
        val film = intent.getStringExtra("film") ?: return
        val epUrl = intent.getStringExtra("ep") ?: return
        if (film == filmUrl && epUrl == episodes.getOrNull(index)?.url) return // đúng tập đang phát: phát tiếp
        setIntent(intent)
        suspendedInBg = false
        suspendedResumeSec = 0
        exactResumeOnce = false
        hidePanel()
        hideTouch()
        token++ // bỏ kết quả tải trang tập / server của phim cũ
        stopVideo()
        load(film, epUrl)
    }

    private fun start(
        d: FilmDetail,
        epUrl: String,
        preSrc: Future<EpisodeSource?>? = null,
        preEpUrl: String? = null,
    ) {
        detail = d
        // Phim đang theo dõi: đã vào xem thì không còn là "tập mới" (ghi ở luồng nền để không khựng khung đầu)
        d.latestEpisode?.let { latest ->
            AppPools.bg.execute { Prefs.updateFollow(d.url, d.episodeCount, latest.title, seen = true) }
        }
        val g = d.groupOf(epUrl) ?: d.groups.firstOrNull() ?: return showError("Phim này chưa có tập nào.")
        group = g
        groupButtonsBuiltFor = null
        if (panel.visibility == View.VISIBLE) ensurePanelButtons()
        val i = g.episodes.indexOfFirst { it.url == epUrl }.coerceAtLeast(0)
        val next = intent.getBooleanExtra("continue", false) && Prefs.finished(epUrl) && i + 1 < g.episodes.size
        openEpisode(if (next) i + 1 else i, preSrc = if (next) null else preSrc, preEpUrl = preEpUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(web: WebView) {
        web.isFocusable = false
        if (web.tag != PlayerWarmup.WARM_TAG) {
            web.setBackgroundColor(Color.BLACK)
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
            web.tag = PlayerWarmup.WARM_TAG
        }
        web.addJavascriptInterface(ChimToBridge(), "__chimtoNative")

        web.webViewClient = object : WebViewClient() {
            // Chặn mọi điều hướng cả trang do trang tự gây ra (quảng cáo); app tự nạp trang bằng code.
            // Chuyển hướng phía máy chủ (vd http → https của trang tập) thì cho qua.
            @TargetApi(Build.VERSION_CODES.N) // Android 5–6 gọi bản (WebView, String) bên dưới
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.isForMainFrame && !request.isRedirect

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String) = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                intercept(request)

            // Chế độ trang tập: phóng trình phát ra toàn màn hình + agent ở khung trên cùng
            override fun onPageCommitVisible(view: WebView, url: String) = injectPageScripts(url)

            override fun onPageFinished(view: WebView, url: String) = injectPageScripts(url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message) = false

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                customCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                fullscreen.visibility = View.VISIBLE
            }

            override fun onHideCustomView() = hideCustomView()

            // Bỏ biểu tượng "play" xám mặc định của WebView
            override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

            // Trình phát ghi log liên tục; chép ra logcat tốn CPU của TV box
            override fun onConsoleMessage(consoleMessage: ConsoleMessage) = true
        }
    }

    private fun hideCustomView() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
    }

    // ---- Chèn agent vào tài liệu iframe của trình phát (chạy ở luồng nền của WebView) ----

    private fun intercept(req: WebResourceRequest): WebResourceResponse? {
        val appAssets = applicationContext.assets
        if (req.url.path == HLS_JS) return WebResourceResponse("application/javascript", "utf-8", appAssets.open("hls.light.min.js"))
        if (req.url.path == HLS_FULL_JS) return WebResourceResponse("application/javascript", "utf-8", appAssets.open("hls.min.js"))
        if (AdBlock.isAd(req.url.host)) return AdBlock.empty()
        if (req.isForMainFrame || req.method != "GET") return null
        val url = req.url.toString()
        val accept = req.requestHeaders.entries.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty()
        if (url != embedUrl && !accept.startsWith("text/html")) return null
        return try {
            fetchWithAgent(url, req.requestHeaders)
        } catch (e: Exception) {
            null // để WebView tự tải: video vẫn phát, chỉ mất điều khiển bằng phím
        }
    }

    private fun fetchWithAgent(url: String, requestHeaders: Map<String, String>): WebResourceResponse {
        trace("bắt đầu tải khung trình phát")
        val headers = HashMap<String, String>()
        for ((k, v) in requestHeaders) {
            if (k.equals("Accept-Encoding", true)) continue
            // Header WebView chép sang có thể còn tên gói app — không gửi (xem Privacy); "XMLHttpRequest" thì giữ
            if (k.equals("X-Requested-With", true) && v == packageName) continue
            headers[k] = v
        }
        if (url == embedUrl || headers.keys.none { it.equals("Referer", true) }) {
            headers.keys.removeAll { it.equals("Referer", true) }
            headers["Referer"] = episodeUrl
        }
        // Trang bật chống bot của Cloudflare (đã nhớ): khung đọc qua WebView ẩn (WebFetch) — cookie trình duyệt tự gửi
        if (WebFetch.needs(url)) return webFrame(url, headers)
        val cookies = CookieManager.getInstance()
        PlayPrefetch.takeEmbedHtml(url)?.let { hit ->
            val targetUrl = hit.finalUrl.ifEmpty { url }
            hit.setCookies.forEach { cookies.setCookie(targetUrl, it) }
            val body = injectAgent(PlayPrefetch.injectPreconnects(hit.html, targetUrl)).toByteArray(Charsets.UTF_8)
            trace("khung trình phát tải sẵn")
            return WebResourceResponse(hit.mime, "utf-8", hit.status, hit.reason, hit.headers, ByteArrayInputStream(body))
        }
        cookies.getCookie(url)?.let { headers["Cookie"] = it }

        val c = Http.open(url, headers)
        var ok = false
        try {
            val finalUrl = c.url?.toString()?.takeIf { it.isNotBlank() } ?: url
            for ((k, values) in c.headerFields) {
                if (k != null && k.equals("Set-Cookie", true)) values.forEach { cookies.setCookie(finalUrl, it) }
            }
            val code = c.responseCode
            if ((code == 403 || code == 503) && c.getHeaderField("cf-mitigated")?.trim().equals("challenge", ignoreCase = true)) {
                WebFetch.remember(WebFetch.hostOf(finalUrl).ifEmpty { WebFetch.hostOf(url) })
                return webFrame(url, headers)
            }
            val type = c.contentType ?: "text/html"
            val mime = type.substringBefore(';').trim().ifEmpty { "text/html" }
            val charset = Http.charsetOf(type)
            val bytes = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
            val isHtml = mime.contains("html", ignoreCase = true)
            val body = if (isHtml) {
                injectAgent(PlayPrefetch.injectPreconnects(bytes.toString(charset), finalUrl)).toByteArray(Charsets.UTF_8)
            } else {
                bytes
            }

            val outHeaders = HashMap<String, String>()
            for ((k, v) in c.headerFields) {
                if (k == null || v.isNullOrEmpty() || k.lowercase() in DROP_HEADERS || k.startsWith("X-Android", true)) continue
                outHeaders[k] = v.joinToString(", ")
            }
            val status = if (code in 100..299 || code in 400..599) code else 200
            val reason = c.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
            val res = WebResourceResponse(
                mime, if (isHtml) "utf-8" else charset.name(), status, reason, outHeaders, ByteArrayInputStream(body),
            )
            ok = true
            return res
        } finally {
            if (!ok) c.disconnect()
        }
    }

    /** Khung trình phát của trang bật chống bot: tải qua WebView ẩn rồi chèn agent như thường. */
    private fun webFrame(url: String, headers: Map<String, String>): WebResourceResponse {
        val r = WebFetch.fetch(url, "GET", null, headers.filterKeys { !it.equals("Cookie", true) })
        val type = r.type ?: "text/html"
        val mime = type.substringBefore(';').trim().ifEmpty { "text/html" }
        val isHtml = mime.contains("html")
        val charset = Http.charsetOf(type)
        val body = if (isHtml) injectAgent(PlayPrefetch.injectPreconnects(r.data.toString(charset), url)).toByteArray(Charsets.UTF_8) else r.data
        val status = if (r.code in 100..299 || r.code in 400..599) r.code else 200
        return WebResourceResponse(mime, if (isHtml) "utf-8" else charset.name(), status, "OK", emptyMap(), ByteArrayInputStream(body))
    }

    private fun injectAgent(html: String): String {
        val tag = "<script>window.__chimtoStart=$startHint;\n$agentJs</script>"
        val at = (HEAD_OPEN_RE.find(html) ?: HTML_OPEN_RE.find(html))?.range?.last?.plus(1) ?: 0
        return html.substring(0, at) + tag + html.substring(at)
    }

    // ---- Mở tập / server ----

    /** Mốc thời gian lúc mở tập (chỉ bản debug, logcat ChimToOpen) — đo xem mở phim chậm ở bước nào. */
    private var openAt = 0L

    private fun trace(step: String) {
        if (BuildConfig.DEBUG) Log.d("ChimToOpen", "$step ${System.currentTimeMillis() - openAt} ms")
    }

    private data class InitialOpen(
        val src: EpisodeSource,
        val blocked: Boolean,
        val servers: List<Server>,
        val usual: Server?,
        val pick: Server?,
        val firstVideo: Result<Video>?,
    )

    private fun openEpisode(
        i: Int,
        preSrc: Future<EpisodeSource?>? = null,
        preEpUrl: String? = null,
        minResumeAt: Int = 0,
    ) {
        // Người đang xem đã hết giờ xem (WatchLimit): chưa mở tập, hỏi mã phụ huynh trước
        WatchLimit.block()?.let { b ->
            showLimit(b) { openEpisode(i, preSrc, preEpUrl, minResumeAt) }
            return
        }
        openAt = System.currentTimeMillis()
        val d = detail ?: return
        val ep = episodes.getOrNull(i) ?: return
        index = i
        val t = ++token
        stopVideo()
        episodeUrl = ep.url
        PlayPrefetch.prioritize(ep.url)
        source = null
        serverButtonsBuiltFor = null
        if (serverRow.childCount > 0) serverRow.removeAllViews()
        val groupName = group?.name?.takeIf { d.groups.size > 1 }?.let { " ($it)" } ?: ""
        osdTitle.text = "${d.title} — ${ep.title}$groupName"
        panelTitle.text = osdTitle.text
        miniCaption()
        syncActivePanelButtons()
        resumeAt = maxOf(Prefs.position(ep.url), minResumeAt)
        introDone = false
        val privateNow = Prefs.privateMode
        val openedMs = System.currentTimeMillis()
        val groupLang = group?.name?.let(PlayStats::lang)
        AppPools.bg.execute {
            if (!privateNow) {
                Prefs.addHistory(HistoryItem(d.url, d.title, d.poster, ep.title, ep.url, openedMs))
                groupLang?.let(Prefs::recordWatchLang)
            }
            HomeFeed.markSeen(d)
        }
        showLoading("Đang mở ${ep.title}…")
        val g = group
        schedulePreAttach(ep.url, t)
        // Trang tập + server dự phòng KKPhim / NguonC + link trình phát đầu tiên: giải quyết liền một mạch ở luồng nền
        // (khỏi vòng về mainHandler rồi gọi stopVideo() lần 2).
        playBackground({
            val lateHook: (List<Pair<Server, Video>>) -> Unit = { late ->
                mainHandler.post { appendBackups(ep.url, late) }
            }
            val pre = if (preSrc != null && preEpUrl == ep.url) {
                runCatching { preSrc.get(6_000, TimeUnit.MILLISECONDS) }.getOrNull()
            } else {
                null
            }
            val src = if (pre != null) {
                val backups = listOfNotNull(
                    if (KkPhim.appliesTo(d.url)) ({ KkPhim.servers(d, g, ep) }) else null,
                    if (NguonC.appliesTo(d.url)) ({ NguonC.servers(d, g, ep) }) else null,
                )
                if (backups.isNotEmpty() && pre.servers.none { KkPhim.isBackup(it.type) }) {
                    KkPhim.combineFast(
                        ep.url,
                        site = { pre },
                        backups = backups,
                        waitForBackups = PlayPrefetch.shouldWaitForBackups(ep.url),
                        onLateBackups = lateHook,
                    )
                } else {
                    pre
                }
            } else {
                PlayPrefetch.takeSource(ep.url) ?: KkPhim.sourceFast(
                    d, g, ep,
                    waitForBackups = PlayPrefetch.shouldWaitForBackups(ep.url),
                    onLateBackups = lateHook,
                )
            }
            val blocked = WebFetch.needs(src.epUrl)
            val servers = if (blocked) src.servers.filter { it.type != PAGE_SERVER } else src.servers
            if (src.pageOnly || servers.isEmpty()) {
                InitialOpen(src, blocked, servers, null, null, null)
            } else {
                val host = Site.hostOf(src.epUrl)
                val stats = AppProxy.statsHost(host)
                val usual = servers.firstOrNull { it.type == Prefs.serverType(host) } ?: PlayStats.defaultServer(servers)
                val pick = PlayStats.choose(stats, servers, usual)
                val cachedPickVideo = if (pick != null && pick.type != PAGE_SERVER) {
                    PlayPrefetch.takeVideo(src.epUrl, pick.type)
                } else {
                    null
                }
                // Không gọi prefetchForSource hay tải trùng embedHtml ngay lúc đang mở tập: dành trọn 100% CPU & băng thông
                // mạng TV cho server đang phát (chỉ tải sẵn các server phụ sau khi video đã chạy ổn định 5s hoặc khi bấm ▼).
                val firstVideo = if (pick != null && pick.type != PAGE_SERVER) {
                    if (cachedPickVideo != null) {
                        Result.success(cachedPickVideo)
                    } else {
                        runCatching { Site.video(src, pick) }
                    }
                } else {
                    null
                }
                InitialOpen(src, blocked, servers, usual, pick, firstVideo)
            }
        }) { r ->
            trace("trang tập")
            if (t != token) return@playBackground
            r.onSuccess { init ->
                val src = init.src
                source = src
                serverButtonsBuiltFor = null
                if (src.pageOnly || init.servers.isEmpty()) {
                    if (panel.visibility == View.VISIBLE) ensurePanelButtons()
                    if (init.blocked) notice.show("Trang ${Site.hostOf(src.epUrl)} chặn trình phát trong app — trang tập có thể không mở được.", 8000)
                    playPage(src, alreadyStopped = true)
                } else {
                    val host = Site.hostOf(src.epUrl)
                    val stats = AppProxy.statsHost(host)
                    val usual = init.usual
                    val pick = init.pick
                    if (init.blocked && Prefs.serverType(host) == PAGE_SERVER) {
                        notice.show("Trang $host chặn trình phát trong app — mở ${pick?.label} (▼ để đổi server).", 6000)
                    } else if (usual != null && pick != usual) {
                        val sc = PlayStats.score(stats, usual.type)
                        val v2Upgrade = PlayStats.isArm32Device() && PlayStats.v2Counterpart(init.servers, usual) == pick && sc.level < 2
                        val why = if (v2Upgrade) {
                            sc.startSec?.let { "mở chậm (~$it s) trên TV này" } ?: "mở chậm trên TV này"
                        } else {
                            (sc.label ?: "hay giật") + " gần đây"
                        }
                        notice.show("${usual.label} $why — mở ${pick?.label} (▼ để đổi server).", 6000)
                    }
                    server = pick
                    if (panel.visibility == View.VISIBLE) ensurePanelButtons()
                    if (pick?.type == PAGE_SERVER) {
                        playPage(src, alreadyStopped = true)
                    } else if (init.firstVideo != null) {
                        trace("link trình phát")
                        init.firstVideo.onSuccess { v ->
                            playResolvedVideo(src, pick, v, t)
                        }.onFailure {
                            showError("${it.friendly()}\nNhấn ▼ để chọn server khác.")
                            showPanel()
                        }
                    } else {
                        playServer(pick)
                    }
                }
            }.onFailure { showError("Không mở được ${ep.title}.\n${it.friendly()}") }
        }
    }

    /** Nguồn dự phòng (KKPhim / NguonC) trả lời sau khi đã bắt đầu phát → gắn thêm vào menu ▼ mà không ngắt video. */
    private fun appendBackups(epUrl: String, extra: List<Pair<Server, Video>>) {
        if (isFinishing || isDestroyed || extra.isEmpty() || episodeUrl != epUrl) return
        val cur = source ?: return
        val updated = KkPhim.attach(cur, extra)
        if (updated === cur) return
        source = updated
        serverButtonsBuiltFor = null
        if (panel.visibility == View.VISIBLE) ensurePanelButtons()
        if (started) schedulePostStartPrefetch(1_500L)
    }

    private val postStartPrefetchRun = Runnable {
        if (isFinishing || isDestroyed || !started) return@Runnable
        val src = source ?: return@Runnable
        val activeType = server?.type ?: if (pageMode) PAGE_SERVER else null
        PlayPrefetch.prefetchForSource(src, excludeType = activeType)
    }

    private fun schedulePostStartPrefetch(delayMs: Long = 5_000L) {
        mainHandler.removeCallbacks(postStartPrefetchRun)
        mainHandler.postDelayed(postStartPrefetchRun, delayMs)
    }

    /** Mở thẳng trang tập: trang tự nạp trình phát, injectPageScripts() phóng nó ra toàn màn hình. */
    private fun playPage(src: EpisodeSource, alreadyStopped: Boolean = false) {
        if (!alreadyStopped) stopVideo()
        pageMode = true
        loadStartedAt = System.currentTimeMillis()
        session = PlaySession(AppProxy.statsHost(Site.hostOf(src.epUrl)), "page", loadStartedAt)
        showLoading("Đang mở trang tập phim…")
        startHint = startFor()
        webBlank = false
        ensureWebView().loadUrl(src.epUrl)
    }

    private fun injectPageScripts(url: String) {
        if (!pageMode || !url.startsWith("http")) return
        webView?.evaluateJavascript("window.__chimtoLoad=$pageLoad;\n" + focusJs + "\n" + agentJs, null)
    }

    private fun playServer(s: Server?) {
        val src = source ?: return
        server = s
        syncActivePanelButtons()
        // "Trình phát của trang" (trang mở thẳng trang tập, có thêm server KKPhim)
        if (s?.type == PAGE_SERVER) {
            ++token
            playPage(src)
            return
        }
        val t = ++token
        stopVideo()
        showLoading("Đang tải ${s?.label ?: "trình phát"}…")
        playBackground({
            PlayPrefetch.takeVideo(src.epUrl, s?.type) ?: Site.video(src, s)
        }) { r ->
            trace("link trình phát")
            if (t != token) return@playBackground
            r.onSuccess { v ->
                playResolvedVideo(src, s, v, t)
            }.onFailure {
                showError("${it.friendly()}\nNhấn ▼ để chọn server khác.")
                showPanel()
            }
        }
    }

    private fun playResolvedVideo(src: EpisodeSource, s: Server?, v: Video, t: Int) {
        val url = v.url
        loadStartedAt = System.currentTimeMillis()
        session = PlaySession(AppProxy.statsHost(Site.hostOf(src.epUrl)), s?.type ?: "embed", loadStartedAt)
        val m3u8 = Uri.parse(url).path.orEmpty().endsWith(".m3u8", ignoreCase = true)
        if (v.file || v.hls || m3u8) {
            if (v.subs.isEmpty() && v.subsLater == null && v.subtitle == null) playNative(src, v, m3u8)
            else loadHlsInWebView(src, v, t)
        } else {
            embedUrl = url
            startHint = startFor()
            webBlank = false
            ensureWebView().loadDataWithBaseURL(src.epUrl, marked(wrapperHtml.replace("{{SRC}}", htmlAttr(url))), "text/html", "utf-8", null)
        }
    }

    private fun loadHlsInWebView(src: EpisodeSource, v: Video, t: Int) {
        val url = v.url
        val m3u8 = Uri.parse(url).path.orEmpty().endsWith(".m3u8", ignoreCase = true)
        hlsUrl = url
        startHint = startFor()
        val listed = v.subs.isNotEmpty() || v.subsLater != null
        setSubs(v.subs)
        subDelay = if (listed) Prefs.subDelay(src.epUrl) else 0.0
        showSubButtons()
        val page = hlsHtml.replace("{{SRC}}", JSONObject.quote(url)).replace("{{START}}", startHint.toString())
            .replace("{{SUB}}", v.subtitle?.let { JSONObject.quote(it) } ?: "null")
            .replace("{{SUBS}}", if (listed) subsJson(subs) else "null")
            .replace("{{SUBI}}", subIdx.toString()).replace("{{SUBD}}", subDelay.toString())
            .replace("{{FILE}}", (v.file || !(v.hls || m3u8)).toString())
            .replace("{{HLSJS}}", if (v.hls) HLS_FULL_JS else HLS_JS).replace("{{CAP}}", v.hls.toString())
            .replace("{{AGENT}}", agentJs)
        webBlank = false
        ensureWebView().loadDataWithBaseURL(src.epUrl, marked(page), "text/html", "utf-8", null)
        v.subsLater?.let { pollSubs(it, t) }
    }

    private fun ensureExo(): ExoPlayer = exo ?: ExoPlayer.Builder(this, DefaultRenderersFactory(this).setEnableDecoderFallback(true))
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(15_000, 60_000, 250, 1_200)
                .setBackBuffer(30_000, false)
                .build(),
        )
        .setBandwidthMeter(
            DefaultBandwidthMeter.Builder(this)
                .setInitialBitrateEstimate(if (Prefs.videoQuality >= 2160) 22_000_000L else 8_000_000L)
                .build(),
        )
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .build().also { p ->
            exo = p
            exoView.player = p
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (nativeMode && (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED)) pollNative()
                }

                override fun onRenderedFirstFrame() {
                    if (nativeMode) pollNative()
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!nativeMode) return
                    val src = nativeSrc
                    val video = nativeVideo
                    val incompatible = error.errorCode in 3000..5999 &&
                        generateSequence<Throwable>(error) { it.cause }.none { it is HttpDataSource.InvalidResponseCodeException }
                    if (!started && !nativeFallbackTried && incompatible && src != null && video != null) {
                        nativeFallbackTried = true
                        nativeMode = false
                        p.stop()
                        p.clearMediaItems()
                        refreshVideoViews()
                        loadHlsInWebView(src, video, token)
                    } else pollNative(error.errorCodeName)
                }
            })
        }

    private fun playNative(src: EpisodeSource, v: Video, m3u8: Boolean) {
        val p = ensureExo()
        nativeMode = true
        nativeSrc = src
        nativeVideo = v
        hlsUrl = v.url
        startHint = startFor()
        refreshVideoViews()
        cmd("fit", if (Prefs.videoFill) 1 else 0)
        p.setPlaybackSpeed(rate.toFloat())
        applyNativeQuality(p, Prefs.videoQuality)
        val headers = if (v.file) emptyMap() else mapOf("Referer" to src.epUrl)
        val item = MediaItem.Builder().setUri(v.url).apply {
            if (v.hls || m3u8) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        val dsFactory = FilmDataSource.Factory(headers)
        val mediaSource = if (v.hls || m3u8) {
            HlsMediaSource.Factory(dsFactory).setAllowChunklessPreparation(true).createMediaSource(item)
        } else {
            DefaultMediaSourceFactory(dsFactory).createMediaSource(item)
        }
        p.setMediaSource(mediaSource, if (startHint > 0) startHint * 1000L else C.TIME_UNSET)
        p.playWhenReady = !stopped || mini || inPip
        p.prepare()
    }

    private fun pollNative(err: String = "") {
        val p = exo ?: return
        val counters = p.videoDecoderCounters
        val ended = p.playbackState == Player.STATE_ENDED
        handlePlayState(PlayState(p.currentPosition / 1000.0, p.duration.coerceAtLeast(0) / 1000.0,
            !p.playWhenReady || p.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            ended, p.playbackState == Player.STATE_BUFFERING,
            ended || p.playbackState == Player.STATE_READY,
            counters?.droppedBufferCount ?: 0, counters?.renderedOutputBufferCount ?: 0,
            p.videoSize.width, p.videoSize.height), err)
    }

    private fun stopVideo() {
        savePosition()
        nextPrefetched = false
        nativeMode = false
        nativeVideo = null
        nativeSrc = null
        nativeFallbackTried = false
        exo?.let { it.stop(); it.clearMediaItems() }
        refreshVideoViews()
        session?.save(System.currentTimeMillis())
        session = null
        suggested = false
        dismissSuggestion()
        pageMode = false
        embedUrl = null
        hlsUrl = null
        subs = emptyList()
        subIdx = -1
        subDelay = 0.0
        subNoteShown = 0
        showSubButtons()
        levels = emptyList()
        btnQuality.visibility = View.GONE
        errShown = false
        lastAdAt = 0
        state = null
        started = false
        resumePending = false
        endedHandled = false
        hintShown = false
        seekTarget = null
        pushedLoadId = -1
        pushedStateJson = null
        pushedSubNote = null
        mainHandler.removeCallbacks(flushSeek)
        mainHandler.removeCallbacks(flushPushedState)
        mainHandler.removeCallbacks(postStartPrefetchRun)
        mainHandler.removeCallbacks(preAttachPlayerRun)
        mainHandler.removeCallbacks(postStartPanelWarmupRun)
        pageLoad++
        if (!webBlank) {
            webBlank = true
            webView?.loadUrl("about:blank")
        }
    }

    /** Đánh dấu lần nạp trang + chất lượng muốn xem (hls.html đọc window.__chimtoWantH lúc có danh sách bản). */
    private fun marked(html: String) =
        html.replaceFirst("<head>", "<head><script>window.__chimtoLoad=$pageLoad;window.__chimtoWantH=${Prefs.videoQuality}</script>")

    private fun ensurePanelButtons() {
        val d = detail
        if (d != null && groupButtonsBuiltFor !== d) {
            buildGroupButtons(d)
            groupButtonsBuiltFor = d
        }
        val src = source
        if (src != null && serverButtonsBuiltFor !== src) {
            buildServerButtons(src)
            serverButtonsBuiltFor = src
        } else if (src == null && serverRow.childCount > 0) {
            serverRow.removeAllViews()
            serverLabel.visibility = View.GONE
        }
        syncActivePanelButtons()
    }

    private fun syncActivePanelButtons() {
        val activeGroup = group?.name
        for (i in 0 until groupRow.childCount) {
            groupRow.getChildAt(i).let { it.isActivated = it.tag == activeGroup }
        }
        val activeType = server?.type ?: if (pageMode) PAGE_SERVER else null
        for (i in 0 until serverRow.childCount) {
            serverRow.getChildAt(i).let { it.isActivated = it.tag == activeType }
        }
    }

    private fun buildServerButtons(src: EpisodeSource) {
        serverRow.removeAllViews()
        val servers = if (src.pageOnly) emptyList() else src.servers
        serverLabel.visibility = if (servers.isEmpty()) View.GONE else View.VISIBLE
        val inflater = LayoutInflater.from(this)
        val host = AppProxy.statsHost(Site.hostOf(src.epUrl))
        for (s in servers) {
            val b = inflater.inflate(R.layout.item_button, serverRow, false) as TextView
            b.text = serverText(host, s, servers)
            b.tag = s.type
            b.setOnClickListener { switchServer(s) }
            serverRow.addView(b)
        }
    }

    /** Tên server kèm điểm các lần xem trước, vd "VIP  ·  mượt, mở 4 s" (ARM 32-bit: gắn «khuyên dùng» cho V2 khi chưa có điểm). */
    private fun serverText(host: String?, s: Server, all: List<Server> = source?.servers.orEmpty()): String {
        val summary = PlayStats.score(host, s.type).summary
        if (summary != null) return "${s.label}  ·  $summary"
        if (PlayStats.isArm32Device() && PlayStats.hasV1Sibling(all, s)) return "${s.label}  ·  khuyên dùng"
        return s.label
    }

    /** Người xem chọn server khác (nút trong menu ▼ hoặc bấm OK ở gợi ý): nhớ lựa chọn, xem tiếp từ chỗ đang xem. */
    private fun switchServer(s: Server) {
        val src = source ?: return
        Prefs.setServer(Site.hostOf(src.epUrl), s.type, s.label)
        if (!Prefs.privateMode) PlayStats.lang(s.label)?.let(Prefs::recordWatchLang)
        currentTime()?.let { resumeAt = it }
        hidePanel()
        playServer(s)
    }

    /** Server đang giật nhiều → gợi ý server khác (chấm tốt hơn hoặc chưa thử), người xem bấm OK mới chuyển. */
    private fun suggestServer(now: Long) {
        if (small) return // cửa sổ nhỏ không bấm OK được: phóng to ra rồi mới gợi ý
        suggested = true // mỗi lần phát chỉ gợi ý một lần (không có server khác thì thôi)
        val src = source?.takeIf { !it.pageOnly } ?: return
        val cur = server ?: return
        // Trang bật chống bot chặn WebView: «Trình phát của trang» không mở được → không gợi ý
        val candidates = if (WebFetch.needs(src.epUrl)) src.servers.filter { it.type != PAGE_SERVER } else src.servers
        val (alt, score) = PlayStats.alternative(AppProxy.statsHost(Site.hostOf(src.epUrl)), candidates, cur) ?: return
        suggestion = alt
        suggestionUntil = now + 15_000
        val why = score.summary?.let { " ($it)" } ?: ""
        notice.show("${cur.label} đang giật nhiều.\nNhấn OK để chuyển sang ${alt.label}$why  •  Back: bỏ qua", 15_000)
    }

    /** Trên TV ARM 32-bit, server V1 (/embed/vt/) mở chậm (≥ 5 s) → gợi ý bấm OK chuyển sang bản V2 cùng độ phân giải. */
    private fun suggestSlowV1ToV2(now: Long, startMs: Long) {
        if (small || suggested || !PlayStats.isArm32Device() || startMs < 5_000L) return
        val src = source?.takeIf { !it.pageOnly } ?: return
        val cur = server?.takeIf(PlayStats::isV1) ?: return
        val v2 = PlayStats.v2Counterpart(src.servers, cur) ?: return
        val host = AppProxy.statsHost(Site.hostOf(src.epUrl))
        val v2Score = PlayStats.score(host, v2.type)
        if (v2Score.level >= 2) return
        suggested = true
        suggestion = v2
        suggestionUntil = now + 15_000
        val sec = (startMs / 1000).coerceAtLeast(5)
        notice.show("${cur.label} mở chậm ($sec s trên TV này).\nNhấn OK để chuyển sang ${v2.label} (nhanh hơn)  •  Back: bỏ qua", 15_000)
    }

    private fun dismissSuggestion() {
        if (suggestion == null) return
        suggestion = null
        notice.hide()
    }

    /** Nút đổi bản (Việt Sub / Thuyết Minh…) khi trang chia tập theo nhóm. */
    private fun buildGroupButtons(d: FilmDetail) {
        groupRow.removeAllViews()
        groupLabel.visibility = if (d.groups.size > 1) View.VISIBLE else View.GONE
        groupLabel.text = if (d.seasons) "Mùa" else "Bản phim"
        if (d.groups.size < 2) return
        val inflater = LayoutInflater.from(this)
        for (g in d.groups) {
            val b = inflater.inflate(R.layout.item_button, groupRow, false) as TextView
            b.text = g.name
            b.tag = g.name
            b.setOnClickListener {
                hidePanel()
                if (g == group) return@setOnClickListener
                // Phim chia mùa: chọn mùa là mở tập đầu của mùa đó
                if (d.seasons) {
                    group = g
                    openEpisode(0)
                    return@setOnClickListener
                }
                // Sang bản khác: mở tập cùng tên (vd "Tập 165") và xem tiếp đúng chỗ đang xem. Bản đó chưa có tập này
                // (vd Thuyết Minh mới tới Tập 107) thì mở tập cùng vị trí / tập cuối của bản đó, không mang giờ sang
                val cur = episodes.getOrNull(index)
                val same = g.episodes.indexOfFirst { it.title == cur?.title }
                val target = same.takeIf { it >= 0 } ?: index.coerceAtMost(g.episodes.size - 1)
                if (same >= 0) {
                    currentTime()?.let { Prefs.savePosition(g.episodes[target].url, it, d.url) }
                } else {
                    notice.show("${g.name} chưa có ${cur?.title} — mở ${g.episodes[target].title}.", 6000)
                }
                group = g
                openEpisode(target)
            }
            groupRow.addView(b)
        }
    }

    private fun setupPanel() {
        findViewById<View>(R.id.btnPrev).setOnClickListener { hidePanel(); prev() }
        findViewById<View>(R.id.btnNext).setOnClickListener { hidePanel(); next() }
        findViewById<View>(R.id.btnReload).setOnClickListener {
            hidePanel()
            currentTime()?.let { resumeAt = it }
            val src = source
            when {
                src == null -> openEpisode(index)
                src.pageOnly -> playPage(src)
                else -> playServer(server)
            }
        }
        findViewById<View>(R.id.btnEpisodes).setOnClickListener { finish() }
        findViewById<View>(R.id.btnWebPage).setOnClickListener {
            hidePanel()
            // NO_USER_ACTION: không tính là người xem rời trình phát (khỏi tự thu nhỏ phim — xem onUserLeaveHint)
            startActivity(WebActivity.intent(this, episodeUrl).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
        }
        findViewById<View>(R.id.btnClose).setOnClickListener { hidePanel() }
        btnSpeed.setOnClickListener {
            rate = RATES[(RATES.indexOf(rate) + 1) % RATES.size]
            cmd("rate", rate)
            showViewButtons()
        }
        btnFit.setOnClickListener {
            Prefs.videoFill = !Prefs.videoFill
            cmd("fit", if (Prefs.videoFill) 1 else 0)
            showViewButtons()
        }
        btnSub.setOnClickListener {
            if (subs.isEmpty()) return@setOnClickListener
            subIdx = if (subIdx + 1 >= subs.size) -1 else subIdx + 1
            Prefs.subLang = subs.getOrNull(subIdx)?.lang ?: "off"
            webView?.evaluateJavascript("window.__chimtoSub&&__chimtoSub($subIdx)", null)
            showSubButtons()
        }
        btnSubEarly.setOnClickListener { nudgeSub(-0.5) }
        btnQuality.setOnClickListener { cycleQuality() }
        btnSubLate.setOnClickListener { nudgeSub(0.5) }
        btnSleep.setOnClickListener {
            sleepChoice = (sleepChoice + 1) % SLEEP.size
            val min = SLEEP[sleepChoice]
            sleepAt = if (min > 0) System.currentTimeMillis() + min * 60_000L else 0
            showViewButtons()
        }
    }

    /** Danh sách phụ đề mới → chọn sẵn theo ngôn ngữ người xem ưa dùng (không có tiếng Việt thì bản đầu tiên; "off" = tắt). */
    private fun setSubs(list: List<SubTrack>) {
        subs = list
        val want = Prefs.subLang
        subIdx = when {
            list.isEmpty() || want == "off" -> -1
            else -> list.indexOfFirst { it.lang == want }.let { if (it >= 0) it else 0 }
        }
    }

    private fun subsJson(list: List<SubTrack>) =
        JSONArray(list.map { JSONObject().put("u", it.url).put("l", it.label).put("g", it.lang) }).toString()

    /** Ba nút phụ đề chỉ hiện khi tập có phụ đề rời chọn được. */
    private fun showSubButtons() {
        val has = subs.isNotEmpty()
        for (b in listOf(btnSub, btnSubEarly, btnSubLate)) b.visibility = if (has) View.VISIBLE else View.GONE
        if (!has) return
        btnSub.text = "Phụ đề: " + (subs.getOrNull(subIdx)?.label ?: "Tắt") +
            if (subDelay != 0.0 && subIdx >= 0) " · ${delayText(subDelay)}" else ""
    }

    private fun delayText(d: Double) =
        (if (d > 0) "muộn " else "sớm ") + abs(d).toString().removeSuffix(".0").replace('.', ',') + " s"

    /** Chữ lệch với tiếng (bản phụ đề làm cho bản phim khác): dời 0,5 giây mỗi lần bấm, nhớ cho tập này. */
    private fun nudgeSub(d: Double) {
        if (subs.isEmpty()) return
        subDelay = Math.round((subDelay + d) * 10) / 10.0
        Prefs.setSubDelay(source?.epUrl ?: episodeUrl, subDelay)
        webView?.evaluateJavascript("window.__chimtoSubDelay&&__chimtoSubDelay($subDelay)", null)
        showSubButtons()
        showHud("Phụ đề: " + if (subDelay == 0.0) "đúng như bản gốc" else delayText(subDelay) + " so với bản gốc", ms = 1500)
    }

    /** Lời nhắn phụ đề mới nhất đã hiện (số thứ tự hls.html đánh; trang nạp lại thì đếm lại từ 1). */
    private var subNoteShown = 0

    /** hls.html báo "số|lời nhắn" (vd hết tệp tiếng Việt tải được → tạm dùng tiếng Anh; thử lại được) → hiện một lần. */
    private fun subNote(raw: String) {
        val n = raw.substringBefore('|').toIntOrNull() ?: return
        if (n <= subNoteShown) return
        subNoteShown = n
        notice.show(raw.substringAfter('|'), 7000)
        syncSubIdx()
    }

    /** Tệp phụ đề hỏng thì trang tự sang tệp sau — hỏi lại tệp đang hiện cho đúng chữ trên nút. */
    private fun syncSubIdx() {
        if (subs.isEmpty()) return
        webView?.evaluateJavascript("window.__chimtoSubNow?__chimtoSubNow():null") { r ->
            r?.trim()?.toIntOrNull()?.let { if (it != subIdx) { subIdx = it; showSubButtons() } }
        }
    }

    /**
     * Trang còn đang tìm phụ đề (phim bộ: tập ít người xem có khi vài phút mới có, trình duyệt cũng vậy): hỏi lại mỗi
     * 4 giây, tối đa 3 phút như trang; có thì gắn ngay vào trình phát (phụ đề riêng của nguồn, nếu có, vẫn đứng đầu).
     */
    private fun pollSubs(listUrl: String, t: Int, tries: Int = 0) {
        if (tries >= 45) return
        mainHandler.postDelayed({
            if (t != token || isFinishing || isDestroyed) return@postDelayed
            background({ Dexter.subtitlesFrom(listUrl) }) { r ->
                if (t != token) return@background
                val (list, pending) = r.getOrNull() ?: (emptyList<SubTrack>() to true)
                if (list.isEmpty()) {
                    if (pending) pollSubs(listUrl, t, tries + 1)
                    return@background
                }
                val keep = subIdx.takeIf { subs.isNotEmpty() && it >= 0 }
                setSubs(subs + list.filter { n -> subs.none { it.url == n.url } })
                keep?.let { subIdx = it }
                showSubButtons()
                webView?.evaluateJavascript("window.__chimtoSubs&&__chimtoSubs(${subsJson(subs)},$subIdx)", null)
                subs.getOrNull(subIdx)?.let { notice.show("Đã có phụ đề ${it.label.replaceFirstChar { c -> c.lowercase() }} — ▼ để chọn bản khác hoặc chỉnh chữ sớm / muộn.", 5000) }
            }
        }, if (tries == 0) 1_200L else 4_000L)
    }

    /** Các bản của luồng HLS đang phát (chiều cao, cao → thấp) — đọc từ hls.html khi mở bảng ▼. */
    private var levels: List<Int> = emptyList()

    private fun qualityName(h: Int) = when {
        h >= 2160 -> "4K"
        h >= 1440 -> "2K"
        else -> "${h}p"
    }

    /** {levels, want, now} từ hls.html (__chimtoLevels / __chimtoQuality trả chuỗi JSON) → nút «Chất lượng». */
    private fun showQuality(raw: String?) {
        val o = runCatching { JSONObject(JSONArray("[$raw]").getString(0)) }.getOrNull()
        levels = o?.optJSONArray("levels")?.let { a -> (0 until a.length()).map { a.optInt(it) }.filter { it > 0 } }.orEmpty()
        btnQuality.visibility = if (levels.size > 1) View.VISIBLE else View.GONE
        if (levels.size < 2) return
        val want = Prefs.videoQuality
        val now = o?.optInt("now") ?: 0
        btnQuality.text = "Chất lượng: " + if (want <= 0) {
            "Tự động" + if (now > 0) " (${qualityName(now)})" else ""
        } else {
            qualityName(want) + if (now > 0 && now != want) " (đang ${qualityName(now)})" else ""
        }
    }

    /** Luồng có nhiều bản (vd dexter.pw có 4K): hỏi hls.html danh sách bản để hiện nút. */
    private fun nativeHeight(w: Int, h: Int) = if (w >= 3200) 2160 else h

    private fun applyNativeQuality(p: ExoPlayer, want: Int) {
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().apply {
            if (want > 0) setMaxVideoSize(Int.MAX_VALUE, want) else setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        }.build()
    }

    private fun syncQuality() {
        if (nativeMode) {
            val p = exo ?: return
            val heights = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }.flatMap { g ->
                (0 until g.length).filter { g.isTrackSupported(it) }.map {
                    val f = g.getTrackFormat(it)
                    nativeHeight(f.width, f.height)
                }
            }.filter { it > 0 }.distinct().sortedDescending()
            val data = JSONObject().put("levels", JSONArray(heights)).put("now", nativeHeight(p.videoSize.width, p.videoSize.height))
            showQuality(JSONObject.quote(data.toString()))
            return
        }
        if (hlsUrl == null) {
            btnQuality.visibility = View.GONE
            return
        }
        webView?.evaluateJavascript("window.__chimtoLevels?__chimtoLevels():null") { showQuality(it) }
    }

    /** Tự động → bản cao nhất (4K) → … → bản thấp nhất → tự động; nhớ cho các phim sau (bản thiếu thì lấy bản thấp hơn gần nhất). */
    private fun cycleQuality() {
        if (levels.size < 2) return
        val options = listOf(0) + levels
        val cur = Prefs.videoQuality
        val i = options.indexOf(cur).takeIf { it >= 0 } ?: options.indexOfFirst { it in 1..cur }.takeIf { it >= 0 } ?: 0
        val next = options[(i + 1) % options.size]
        Prefs.videoQuality = next
        if (nativeMode) {
            exo?.let { applyNativeQuality(it, next) }
            syncQuality()
        } else webView?.evaluateJavascript("window.__chimtoQuality?__chimtoQuality($next):null") { showQuality(it) }
        showHud("Chất lượng: " + if (next == 0) "Tự động (vừa màn hình)" else qualityName(next), ms = 1500)
    }

    private fun showViewButtons() {
        btnSpeed.text = "Tốc độ: ${rateText(rate)}"
        btnFit.text = if (Prefs.videoFill) "Khung hình: Lấp đầy" else "Khung hình: Vừa màn hình"
        btnSleep.text = "Hẹn giờ tắt: " + when {
            sleepAt > 0 -> "còn ${((sleepAt - System.currentTimeMillis()) / 60_000 + 1).coerceAtLeast(1)} phút"
            SLEEP[sleepChoice] < 0 -> "hết tập này"
            else -> "Tắt"
        }
    }

    /** Hết giờ hẹn: dừng phim, cho 60 giây bấm phím bất kỳ để xem tiếp. */
    private fun sleepNow() {
        sleepAt = 0
        sleepChoice = 0
        cmd("pause")
        sleepGraceUntil = System.currentTimeMillis() + 60_000
        notice.show("Hết giờ hẹn tắt. Nhấn phím bất kỳ trong 60 giây để xem tiếp, không thì app tự thoát.", 60_000)
    }

    /** Không ai bấm: lưu chỗ xem, thoát ra màn hình chính của TV (TV tự tắt màn hình / bảo vệ màn hình như thường). */
    private fun exitForSleep() {
        finish()
        startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        )
    }

    private fun next() {
        when {
            index + 1 < episodes.size -> openEpisode(index + 1)
            nextSeason() != null -> openNextSeason()
            else -> notice.show("Đây là tập mới nhất.")
        }
    }

    /** Phim chia mùa (dexter.pw): mùa sau của mùa đang xem (không sang nhóm tập đặc biệt); phim khác: null. */
    private fun nextSeason(): EpisodeGroup? {
        val d = detail?.takeIf { it.seasons } ?: return null
        val i = d.groups.indexOf(group ?: return null)
        return d.groups.getOrNull(i + 1)?.takeIf { it.name != FilmDetail.SPECIALS && it.episodes.isNotEmpty() }
    }

    private fun openNextSeason() {
        val g = nextSeason() ?: return
        group = g
        syncActivePanelButtons()
        openEpisode(0)
    }

    private fun prev() {
        if (index > 0) openEpisode(index - 1) else notice.show("Đây là tập đầu tiên.")
    }

    // ---- Trạng thái phát ----

    private fun onState(raw: String?) {
        if (nativeMode) return
        // [lần nạp trang, trạng thái, lời nhắn phụ đề]: trạng thái của trang tập cũ (còn trả lời ngay sau khi chuyển tập) thì bỏ
        val arr = try {
            JSONArray(raw).takeIf { it.optInt(0) == pageLoad }
        } catch (e: Exception) {
            null
        }
        val stateObj = arr?.optJSONObject(1)
        val note = (arr?.opt(2) as? String)?.takeIf { it.isNotEmpty() }
        processWebStateJson(stateObj, note, fromPush = false)
    }

    private fun processWebStateJson(o: JSONObject?, subNoteRaw: String?, fromPush: Boolean) {
        if (nativeMode) return
        if (!subNoteRaw.isNullOrEmpty()) subNote(subNoteRaw)
        // Mở 25 giây mà video chưa chạy (chưa nạp, hoặc nạp rồi mà đứng yên). Không tính lúc trình phát chạy quảng
        // cáo (đếm lại từ khi hết quảng cáo), không đè lên thông báo lỗi server đang hiện.
        val inAd = o?.optBoolean("ad") == true
        if (inAd) lastAdAt = System.currentTimeMillis()
        val waited = System.currentTimeMillis() - maxOf(loadStartedAt, lastAdAt)
        if (!started && !errShown && !hintShown && !inAd && (embedUrl != null || hlsUrl != null || pageMode) && waited > 25_000) {
            hintShown = true
            hideLoading()
            val other = if (source?.pageOnly != false) "▼ → Tải lại / Mở trang Web" else "▼ để đổi server"
            notice.show("Video chưa chạy? Nhấn OK để thử phát, hoặc $other." + AppProxy.videoNote(), 10_000)
        }
        if (o == null) return
        if (inAd) {
            // Trình phát đang chạy quảng cáo (agent tự bỏ qua khi được phép) — chưa phải phim
            session?.ad()
            if (!started) showLoading("Trình phát đang chạy quảng cáo — tự bỏ qua khi được phép…")
            return
        }
        val s = PlayState(
            o.optDouble("t", 0.0), o.optDouble("d", 0.0), o.optBoolean("paused"),
            o.optBoolean("ended"), o.optBoolean("waiting"), o.optBoolean("ready"),
            o.optInt("df"), o.optInt("tf"), o.optInt("vw"), o.optInt("vh"),
        )
        if (fromPush && s.ready && state?.ready != true && !started) trace("trình phát báo state đầu")
        handlePlayState(s, o.optString("err"))
    }

    private fun handlePlayState(s: PlayState, err: String) {
        val wasPaused = state?.paused
        if (s.ready && state?.ready != true && !started) trace("trình phát sẵn sàng t=${s.t.toInt()}")
        state = s
        // Cửa sổ nhỏ: nút Phát ↔ Dừng và khung hình theo đúng phim
        if (inPip && (s.paused != pipShownPaused || s.videoWidth != pipShownWidth)) updatePipParams()
        if (mini && s.paused != wasPaused) miniCaption()
        val now = System.currentTimeMillis()
        if (err.isNotEmpty() && !errShown) {
            errShown = true
            session?.fail()
            if (started) {
                notice.show("Mất kết nối video ($err).\nNhấn ▼ → Tải lại, hoặc chọn server khác." + AppProxy.videoNote(), 10_000)
            } else {
                showError("${server?.label ?: "Server"} không phát được video ($err).\nNhấn ▼ để chọn server khác." + AppProxy.videoNote())
                showPanel()
            }
        }
        session?.let {
            it.update(now, s.paused, s.waiting, s.ready, s.droppedFrames, s.totalFrames)
            if (!suggested && it.struggling(now)) suggestServer(now)
        }
        WatchLimit.tick(started && !s.paused && !s.waiting, now)
        checkLimit()
        // Bắt đầu khi video thật sự chạy (không phải lúc mới nạp xong mà còn dừng: trình phát như NguonC còn chạy
        // quảng cáo rồi phát lại từ đầu, tua xem tiếp lúc đó sẽ mất). Khi đã báo trước startHint (xem tiếp / bỏ intro),
        // chờ video nhảy khỏi t=0 xong mới chốt started để tránh gửi lệnh seekTo thừa làm khựng giải mã.
        val waitingInitialStart = startHint > 10 && s.t < 2.0 && s.waiting && (now - loadStartedAt) < 12_000L
        if (!started && s.ready && !s.paused && !waitingInitialStart) {
            started = true
            val startElapsed = (now - loadStartedAt).coerceAtLeast(0L)
            trace("video chạy t=${s.t.toInt()}, báo trước $startHint")
            hideLoading()
            schedulePostStartPrefetch(5_000L)
            mainHandler.removeCallbacks(postStartPanelWarmupRun)
            mainHandler.postDelayed(postStartPanelWarmupRun, 1_200L)
            val forceExactResume = exactResumeOnce
            exactResumeOnce = false
            var showedStartNotice = false
            if ((resumeAt > 30 && (s.d <= 0 || resumeAt < s.d - 30)) || (forceExactResume && resumeAt > 0)) {
                introDone = true // xem tiếp đúng chỗ, không tua thêm qua nhạc mở đầu
                // Trình phát đã bắt đầu đúng chỗ (app báo trước) thì khỏi tua lại
                if (abs(s.t - resumeAt) > 10) {
                    resumePending = true
                    resumeIssuedAt = now
                    session?.seeked()
                    cmd("seekTo", resumeAt)
                }
                notice.show("Xem tiếp từ ${formatTime(resumeAt.toDouble())}")
                showedStartNotice = true
            } else if (startHint > 0 && s.t >= startHint - 10) {
                // Bắt đầu thẳng ở chỗ hết nhạc mở đầu (app báo trước)
                introDone = true
                notice.show("Đã bỏ qua nhạc mở đầu (tới ${formatTime(startHint.toDouble())}) — ◀ để xem lại.")
                showedStartNotice = true
            }
            if (PlayStats.isArm32Device() && startElapsed >= 5_000L && server?.let(PlayStats::isV1) == true) {
                if (showedStartNotice) {
                    val curTok = token
                    mainHandler.postDelayed({
                        if (!isFinishing && !isDestroyed && curTok == token) {
                            suggestSlowV1ToV2(System.currentTimeMillis(), startElapsed)
                        }
                    }, 3_200L)
                } else {
                    suggestSlowV1ToV2(now, startElapsed)
                }
            }
            // Tốc độ / khung hình đã chọn: trang tập mới chưa biết
            if (rate != 1.0) cmd("rate", rate)
            if (Prefs.videoFill) cmd("fit", 1)
            showOsd()
        }
        if (sleepAt in 1..now) sleepNow()
        if (sleepGraceUntil in 1..now) {
            sleepGraceUntil = 0
            exitForSleep()
        }
        if (resumePending && (s.t >= resumeAt - 5 || now - resumeIssuedAt > 30_000)) resumePending = false
        if (started && !introDone && !s.paused) skipIntro(s)
        if (osd.visibility == View.VISIBLE) updateOsd()
        if (touchBar.visibility == View.VISIBLE) updateTouchBar()
        if (wasPaused != null && wasPaused != s.paused) {
            showOsd()
            if (s.paused && started) {
                lastSave = now
                savePosition()
            }
        }

        if (started && now - lastSave > 15_000) {
            lastSave = now
            savePosition()
        }
        if (started && !s.paused && !s.waiting && !nextPrefetched && s.d > 60 &&
            (s.t >= s.d - 90 || s.t >= s.d * 0.8)) {
            nextPrefetched = true
            detail?.let { d ->
                val next = episodes.getOrNull(index + 1)
                if (next != null) PlayPrefetch.prefetch(d, group, next)
                else nextSeason()?.let { g -> PlayPrefetch.prefetch(d, g, g.episodes.first()) }
            }
        }
        if (s.ended && !endedHandled) {
            endedHandled = true
            if (SLEEP[sleepChoice] < 0) {
                sleepNow()
            } else if (Prefs.autoNext && index + 1 < episodes.size) {
                notice.show("Hết tập — chuyển sang ${episodes[index + 1].title}")
                openEpisode(index + 1)
            } else if (Prefs.autoNext) {
                nextSeason()?.let { g ->
                    notice.show("Hết mùa — chuyển sang ${g.name}, ${g.episodes.first().title}")
                    openNextSeason()
                }
            }
        }
    }

    private val introKey get() = detail?.url ?: filmUrl

    // ---- Giới hạn giờ xem (WatchLimit) ----

    /** Đang hiện màn hết giờ xem (hoặc đang nhập mã phụ huynh từ màn đó). */
    private var limitShowing = false

    /** Đã nhắc "còn 5 phút" trong lần xem này. */
    private var limitWarned = false

    /** Mỗi lần đọc trạng thái: sắp hết giờ thì nhắc, hết giờ thì dừng phim và hiện màn hết giờ xem. */
    private fun checkLimit() {
        if (limitShowing) return
        val b = WatchLimit.block()
        if (b == null) {
            val r = WatchLimit.remaining()
            if (started && !limitWarned && r != null && r in 1..300) {
                limitWarned = true
                notice.show("Còn ${WatchLimit.minutesText(r)} xem hôm nay (${Prefs.profile.name}).", 8000)
            }
            return
        }
        cmd("pause")
        // Đang thu nhỏ: chỉ dừng phim; phóng to lại thì lần đọc trạng thái sau hiện màn hết giờ
        if (inPipNow() || mini) return
        showLimit(b) { cmd("play") }
    }

    /** Màn hết giờ xem: người lớn nhập mã PIN phụ huynh để cho xem thêm (rồi chạy resume), hoặc thoát trình phát. */
    private fun showLimit(b: WatchLimit.Block, resume: () -> Unit) {
        if (isFinishing) return
        limitShowing = true
        hideLoading()
        val who = Prefs.profile.name
        val why = when (b) {
            WatchLimit.Block.BEDTIME -> "Đã tới giờ đi ngủ của $who (từ ${WatchLimit.bedtimeLabel(Prefs.bedtime())} tới 6 giờ sáng)."
            WatchLimit.Block.DAILY -> "$who đã xem hết ${WatchLimit.dailyLabel(Prefs.dailyLimit())} của hôm nay."
        }
        val d = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Hết giờ xem")
            .setMessage("$why\nNgười lớn nhập mã PIN phụ huynh để cho xem thêm.")
            .setPositiveButton("Cho xem thêm…") { _, _ ->
                ProfileUi.grant(this, cancelled = { showLimit(b, resume) }) {
                    limitShowing = false
                    limitWarned = false
                    resume()
                }
            }
            .setNegativeButton("Thoát") { _, _ ->
                limitShowing = false
                finish()
            }
            .setOnCancelListener {
                limitShowing = false
                finish()
            }
            .show()
        d.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
    }

    /**
     * Phim đã đánh dấu nhạc mở đầu: video vừa chạy tới mốc đầu (trễ tối đa 8 giây — mỗi tập lệch vài giây) thì tua tới
     * mốc hết, một lần mỗi tập. Qua mốc mà chưa tua (vd người xem tự tua) thì thôi, ◀ lùi lại xem được.
     */
    private fun skipIntro(s: PlayState) {
        val (start, end) = Prefs.intro(introKey) ?: return
        if (end <= start || seekTarget != null) return
        if (s.t >= start + 8 || s.t >= end - 3) {
            introDone = true
            return
        }
        if (s.t < start - 1 || (s.d > 0 && end > s.d - 30)) return
        introDone = true
        session?.seeked()
        cmd("seekTo", end)
        notice.show("Đã bỏ qua nhạc mở đầu (tới ${formatTime(end.toDouble())}) — ◀ để xem lại.")
    }

    /** Chỗ bắt đầu báo trước cho lần nạp trang này: chỗ xem dở; hoặc hết nhạc mở đầu nếu nhạc nằm ngay đầu tập. */
    private fun startFor(): Int {
        if (resumeAt > 30 || (exactResumeOnce && resumeAt > 0)) return resumeAt
        val (start, end) = Prefs.intro(introKey) ?: return 0
        return if (!introDone && start <= 1 && end > start) end else 0
    }

    /** Hàng "Nhạc mở đầu" trong menu ▼: đánh dấu ở thời điểm đang xem. */
    private fun showIntroRow() {
        val t = (state?.t ?: 0.0).toInt()
        val mark = Prefs.intro(introKey)
        introLabel.text = "Nhạc mở đầu (cả phim): " + when {
            mark == null -> "chưa đánh dấu — đang ở đầu / cuối nhạc thì bấm nút tương ứng"
            mark.second < 0 -> "bắt đầu ${formatTime(mark.first.toDouble())}, chưa đánh dấu chỗ hết"
            else -> "${formatTime(mark.first.toDouble())} → ${formatTime(mark.second.toDouble())}, tự bỏ qua ở các tập"
        }
        btnIntroStart.text = "Bắt đầu ở ${formatTime(t.toDouble())}"
        btnIntroEnd.text = "Hết nhạc ở ${formatTime(t.toDouble())}"
        btnIntroClear.visibility = if (mark != null) View.VISIBLE else View.GONE
        val enabled = started
        btnIntroStart.isEnabled = enabled
        btnIntroEnd.isEnabled = enabled
        btnIntroStart.setOnClickListener {
            hidePanel()
            val end = Prefs.intro(introKey)?.second?.takeIf { it > t } ?: -1
            Prefs.setIntro(introKey, t, end)
            notice.show(
                if (end > t) "Nhạc mở đầu: ${formatTime(t.toDouble())} → ${formatTime(end.toDouble())}, các tập sẽ tự bỏ qua."
                else "Đã đánh dấu đầu nhạc mở đầu. Hết nhạc thì nhấn ▼ → «Hết nhạc ở …».",
                6000,
            )
        }
        btnIntroEnd.setOnClickListener {
            hidePanel()
            val start = Prefs.intro(introKey)?.first?.takeIf { it < t } ?: 0
            Prefs.setIntro(introKey, start, t)
            introDone = true
            notice.show("Nhạc mở đầu: ${formatTime(start.toDouble())} → ${formatTime(t.toDouble())}, các tập sẽ tự bỏ qua.", 6000)
        }
        btnIntroClear.setOnClickListener {
            hidePanel()
            Prefs.clearIntro(introKey)
            notice.show("Đã bỏ mốc nhạc mở đầu của phim này.")
        }
    }

    /** Chỗ đang xem để mang sang (đổi server / tải lại / đổi bản): lệnh tua xem tiếp chưa xong thì vẫn là chỗ cũ. */
    private fun currentTime(): Int? = if (resumePending) resumeAt else state?.takeIf { started && it.t > 5 }?.t?.toInt()

    private fun savePosition() {
        val s = state ?: return
        if (!started || episodeUrl.isEmpty() || resumePending || saveDisabled) return
        // Xem gần hết thì coi như xong (lần sau mở lại từ đầu)
        val done = s.ended || (s.d > 0 && s.t > s.d - 90)
        Prefs.savePosition(episodeUrl, if (done) 0 else s.t.toInt(), detail?.url ?: filmUrl)
    }

    private fun cmd(name: String, arg: Number? = null) {
        if (nativeMode) {
            val p = exo ?: return
            when (name) {
                "toggle" -> p.playWhenReady = !p.playWhenReady
                "play" -> p.play()
                "pause" -> p.pause()
                "seekTo" -> arg?.let { p.seekTo((it.toDouble() * 1000).toLong().coerceAtLeast(0L)) }
                "rate" -> arg?.let { p.setPlaybackSpeed(it.toFloat()) }
                "fit" -> exoView.resizeMode = if (arg?.toInt() == 1) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            return
        }
        webView?.evaluateJavascript("window.chimtoCmd&&chimtoCmd('$name',${arg ?: "null"})", null)
    }

    // ---- Phím remote / bàn phím ----

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        // Bấm remote / bàn phím: thôi chế độ cảm ứng
        keyUsed(e)
        if (e.action == KeyEvent.ACTION_DOWN && touchBar.visibility == View.VISIBLE) hideTouch()
        // Đang đếm 60 giây sau khi hết giờ hẹn: có người bấm → thôi thoát (phím vẫn làm việc của nó, vd OK để phát)
        if (sleepGraceUntil > 0 && e.action == KeyEvent.ACTION_DOWN) {
            sleepGraceUntil = 0
            notice.show("Đã huỷ hẹn giờ tắt — xem tiếp.")
        }
        if (panel.visibility == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE || code == KeyEvent.KEYCODE_MENU) {
                if (e.action == KeyEvent.ACTION_UP) hidePanel()
                return true
            }
            return super.dispatchKeyEvent(e)
        }
        // Đang hiện gợi ý đổi server: OK = chuyển, Back = bỏ qua
        val alt = suggestion
        if (alt != null && System.currentTimeMillis() < suggestionUntil) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                        dismissSuggestion()
                        switchServer(alt)
                    }
                    return true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                    if (e.action == KeyEvent.ACTION_UP) dismissSuggestion()
                    return true
                }
            }
        }
        // ESC = Back (không để WebView chuyển ESC cho trang web / trình phát rồi mất)
        if (escapeAsBack(e)) return true
        // Phím "cửa sổ" (remote TV có phím hình trong hình): thu nhỏ phim
        if (code == KeyEvent.KEYCODE_WINDOW) {
            if (e.action == KeyEvent.ACTION_UP) shrink()
            return true
        }
        if (!isPlayerKey(code)) return super.dispatchKeyEvent(e)
        if (e.action != KeyEvent.ACTION_DOWN) return true
        val first = e.repeatCount == 0
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_K,
            -> if (first) {
                cmd(if (started) "toggle" else "play")
                showOsd()
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> if (first) cmd("play")
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> if (first) cmd("pause")
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_J -> seekBy(-step(e.repeatCount))
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_L -> seekBy(step(e.repeatCount))
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_I -> showOsd(6000)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> if (first) showPanel()
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_N,
            -> if (first) next()
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_P,
            -> if (first) prev()
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> if (first) {
                val s = state
                if (s != null && s.d > 0) {
                    seekTarget = s.d * (code - KeyEvent.KEYCODE_0) / 10.0
                    showOsd()
                    mainHandler.removeCallbacks(flushSeek)
                    mainHandler.post(flushSeek)
                }
            }
        }
        return true
    }

    private fun isPlayerKey(code: Int) = when (code) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_K,
        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_J,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_L,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_INFO, KeyEvent.KEYCODE_I,
        KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M,
        KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_N,
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_P,
        -> true
        else -> code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9
    }

    /** Giữ phím tua thì bước tua tăng dần (tối đa 4 lần). */
    private fun step(repeat: Int) = Prefs.seekStep * min(4.0, 1 + repeat / 8.0)

    /** Gộp các lần bấm tua liên tiếp thành một lệnh tua (đỡ giật khi giữ phím). */
    private fun seekBy(delta: Double) {
        val s = state ?: return
        if (!started) return
        val max = if (s.d > 0) s.d - 1 else Double.MAX_VALUE
        seekTarget = ((seekTarget ?: s.t) + delta).coerceIn(0.0, max)
        showOsd()
        mainHandler.removeCallbacks(flushSeek)
        mainHandler.postDelayed(flushSeek, 500)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        super.onBackPressed()
    }

    // ---- Giao diện phủ ----

    private fun showOsd(ms: Long = 4000) {
        if (small) return
        // Đang hiện thanh cảm ứng (có thời gian riêng): khỏi chồng thêm thanh thời gian của remote; tính lại giờ tự ẩn
        // (vd vừa chạm Dừng: trình phát báo đã dừng sau ~1 giây → thanh ở lại để chạm Phát)
        if (touchBar.visibility == View.VISIBLE) {
            showTouch()
            return
        }
        osd.visibility = View.VISIBLE
        updateOsd()
        osd.removeCallbacks(hideOsd)
        // Đang dừng thì giữ thanh thời gian trên màn hình
        if (state?.paused != true || seekTarget != null) osd.postDelayed(hideOsd, ms)
    }

    private fun updateOsd() {
        val s = state
        val target = seekTarget
        val t = target ?: s?.t ?: 0.0
        val d = s?.d ?: 0.0
        osdTime.text = if (d > 0) "${formatTime(t)} / ${formatTime(d)}" else formatTime(t)
        osdProgress.progress = if (d > 0) (t / d * 1000).toInt() else 0
        osdState.text = when {
            s == null -> "Đang tải"
            target != null -> if (target >= s.t) "Tua tới" else "Tua lùi"
            s.waiting -> "Đang tải"
            s.paused -> "Tạm dừng"
            else -> "Đang phát"
        }
    }

    private fun showPanel() {
        if (small) return
        osd.visibility = View.GONE
        hideTouch()
        ensurePanelButtons()
        source?.let { src ->
            val activeType = server?.type ?: if (pageMode) PAGE_SERVER else null
            PlayPrefetch.prefetchForSource(src, excludeType = activeType)
        }
        // Điểm server mới nhất + tình hình lần xem này
        val host = source?.let { AppProxy.statsHost(Site.hostOf(it.epUrl)) }
        val allServers = source?.servers.orEmpty()
        for (i in 0 until serverRow.childCount) {
            val b = serverRow.getChildAt(i) as TextView
            allServers.firstOrNull { it.type == b.tag }?.let { b.text = serverText(host, it, allServers) }
        }
        serverLabel.text = session?.describe()?.let { "Server — lần xem này: $it" } ?: serverHint
        showIntroRow()
        showViewButtons()
        showSubButtons()
        syncSubIdx()
        syncQuality()
        panel.visibility = View.VISIBLE
        val active = ((0 until serverRow.childCount).map { serverRow.getChildAt(it) } +
            (0 until groupRow.childCount).map { groupRow.getChildAt(it) }).firstOrNull { it.isActivated }
        (active ?: findViewById(R.id.btnNext)).requestFocus()
    }

    // ---- Màn hình cảm ứng ----

    // Lớp chạm chỉ cho màn cảm ứng: remote / bàn phím (và dịch vụ trợ năng) đã có đường phím riêng
    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            /** Thanh vừa hiện do lần chạm này (khỏi ẩn ngay khi xác nhận là chạm một lần). */
            private var shownByTap = false

            override fun onDown(e: MotionEvent) = true

            // Hiện thanh ngay khi nhấc tay, không chờ 0,3 giây xem có chạm đúp không: TV chậm mà người xem chạm tiếp
            // vào nút ngay thì nút đã có sẵn (chạm đúp để tua thì thanh hiện luôn cũng tiện xem giờ)
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (panel.visibility != View.VISIBLE && touchBar.visibility != View.VISIBLE) {
                    showTouch()
                    shownByTap = true
                }
                return true
            }

            // Chạm một lần khi thanh / menu đang hiện: ẩn đi
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (shownByTap) {
                    shownByTap = false
                    return true
                }
                if (panel.visibility == View.VISIBLE) hidePanel() else hideTouch()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                shownByTap = false
                val back = e.x < touchLayer.width / 2f
                seekBy(if (back) -10.0 else 10.0)
                notice.show(if (back) "◀◀ 10 giây" else "10 giây ▶▶", 1200)
                if (panel.visibility != View.VISIBLE) showTouch()
                return true
            }
        })
        val swipes = TouchGestures()
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private var total = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                total = 1f
                return gesturesAllowed
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                total *= d.scaleFactor
                return true
            }

            // Chụm / mở hai ngón: vừa màn hình / lấp đầy (như bản iPad)
            override fun onScaleEnd(d: ScaleGestureDetector) {
                if (total > 1.15f) setFill(true) else if (total < 0.87f) setFill(false)
            }
        })
        touchLayer.setOnTouchListener { _, ev ->
            pinch.onTouchEvent(ev)
            swipes.onTouchEvent(ev)
            gestures.onTouchEvent(ev)
            true
        }
        // Bấm nút nào cũng giữ thanh thêm 5 giây
        fun button(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener {
            action()
            showTouch()
        }
        button(R.id.touchPrev) { prev() }
        button(R.id.touchBack10) { seekBy(-10.0) }
        button(R.id.touchPlay) { cmd(if (started) "toggle" else "play") }
        button(R.id.touchFwd10) { seekBy(10.0) }
        button(R.id.touchNext) { next() }
        findViewById<View>(R.id.touchMenu).setOnClickListener { showPanel() }
        findViewById<View>(R.id.touchExit).setOnClickListener { finish() }
        touchSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, p: Int, fromUser: Boolean) {
                val d = state?.d ?: 0.0
                if (fromUser && d > 0) touchTime.text = formatTime(d * p / 1000)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                touchDragging = true
                touchBar.removeCallbacks(hideTouchBar)
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                touchDragging = false
                val d = state?.d ?: 0.0
                if (started && d > 0) {
                    val target = (d * bar.progress / 1000).coerceIn(0.0, d - 1)
                    resumePending = false // người xem tự tua
                    session?.seeked()
                    cmd("seekTo", target)
                    state = state?.copy(t = target)
                }
                showTouch()
            }
        })
    }

    // ---- Cử chỉ chạm như bản iPad / iPhone: giữ tay xem nhanh 2×, vuốt ngang tua, vuốt dọc nửa trái độ sáng / nửa phải
    // âm lượng, chụm hai ngón vừa / lấp đầy. Chạm / chạm đúp vẫn do GestureDetector (setupTouch) lo.

    /** Đang mở menu / phim thu nhỏ thì không nhận cử chỉ (chạm để đóng menu như cũ). */
    private val gesturesAllowed get() = !small && panel.visibility != View.VISIBLE

    private var scrubFrom: Double? = null
    private var holdRate: Double? = null
    private val hideHud = Runnable { gestureHud.visibility = View.GONE }

    private fun showHud(text: String, detail: String? = null, ms: Long = 0) {
        gestureHud.removeCallbacks(hideHud)
        gestureHud.text = if (detail == null) text else SpannableString("$text\n$detail").apply {
            setSpan(RelativeSizeSpan(0.65f), text.length + 1, length, 0)
        }
        gestureHud.visibility = View.VISIBLE
        if (ms > 0) gestureHud.postDelayed(hideHud, ms)
    }

    private fun hudOff(delay: Long = 0) {
        gestureHud.removeCallbacks(hideHud)
        if (delay > 0) gestureHud.postDelayed(hideHud, delay) else gestureHud.visibility = View.GONE
    }

    /** Bắt đầu vuốt ngang để tua; false = chưa tua được (phim chưa chạy / chưa biết độ dài). */
    private fun scrubBegan(): Boolean {
        val s = state ?: return false
        if (!gesturesAllowed || !started || s.d <= 0) return false
        mainHandler.removeCallbacks(flushSeek)
        scrubFrom = seekTarget ?: s.t
        return true
    }

    /** fraction = quãng ngón tay đã vuốt / bề ngang (−1…1). Cả bề ngang = 2 phút (phim ngắn hơn: cả phim). */
    private fun scrubChanged(fraction: Double) {
        val from = scrubFrom ?: return
        val d = state?.d ?: return
        if (d <= 0) return
        val target = (from + fraction * min(d, 120.0)).coerceIn(0.0, d - 1)
        seekTarget = target
        val delta = target - from
        showHud(
            (if (delta < 0) "◀◀  " else "▶▶  ") + "${formatTime(target)} / ${formatTime(d)}",
            (if (delta < 0) "−" else "+") + formatTime(abs(delta)),
        )
        showTouch()
    }

    /** Nhấc tay: tua tới chỗ đã chọn; bị huỷ thì về như cũ. */
    private fun scrubEnded(apply: Boolean) {
        if (scrubFrom == null) return
        scrubFrom = null
        hudOff()
        if (apply) flushSeek.run() else seekTarget = null
        showTouch()
    }

    /** Giữ tay: xem nhanh 2× tới khi nhấc tay (đang phát mới có tác dụng). */
    private fun holdFast(on: Boolean): Boolean {
        if (on) {
            if (!gesturesAllowed || !started || state?.paused != false || holdRate != null || rate >= 2.0) return false
            holdRate = rate
            cmd("rate", 2.0)
            showHud("▶▶  Xem nhanh 2×", "nhấc tay để xem tiếp như thường")
            return true
        }
        val r = holdRate ?: return false
        holdRate = null
        cmd("rate", r)
        hudOff()
        return true
    }

    /** Độ sáng của riêng màn trình phát (0…1) — rời trình phát là màn hình về độ sáng cũ. */
    private var brightness: Float
        get() {
            val w = window.attributes.screenBrightness
            if (w >= 0) return w
            return runCatching {
                android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f
            }.getOrDefault(0.5f).coerceIn(0f, 1f)
        }
        set(v) {
            window.attributes = window.attributes.apply { screenBrightness = v.coerceIn(0.01f, 1f) }
        }

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    /** Âm lượng nhạc / phim của máy (0…1), không hiện thanh âm lượng của hệ thống (che phim). */
    private var volume: Float
        get() = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() /
            audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        set(v) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (v * max).roundToInt().coerceIn(0, max), 0) }
        }

    private fun showLevel(isBrightness: Boolean, v: Float) {
        val pct = (v * 100).roundToInt()
        showHud(if (isBrightness) "☀  Độ sáng $pct%" else (if (pct == 0) "🔇  Âm lượng 0%" else "🔊  Âm lượng $pct%"))
    }

    /** Chụm / mở hai ngón: vừa màn hình / lấp đầy. */
    private fun setFill(fill: Boolean) {
        if (!gesturesAllowed) return
        if (Prefs.videoFill != fill) {
            Prefs.videoFill = fill
            cmd("fit", if (fill) 1 else 0)
            showViewButtons()
        }
        showHud(if (fill) "Khung hình: Lấp đầy" else "Khung hình: Vừa màn hình", ms = 1200)
    }

    /**
     * Vuốt / giữ tay trên lớp chạm (một ngón). Ngón đi quá ~24dp mới tính là vuốt: ngang → tua, dọc → độ sáng (nửa trái)
     * / âm lượng (nửa phải); vuốt dọc bắt đầu sát mép trên / dưới thì để cho điện thoại (kéo thanh thông báo, về màn hình
     * chính). Giữ yên 0,5 giây → xem nhanh 2×. Hai ngón: để cho chụm.
     */
    private inner class TouchGestures {
        private var mode = Mode.NONE
        private var downX = 0f
        private var downY = 0f
        private var nearEdge = false
        private var startLevel = 0f
        private val slop = dp(24).toFloat()
        private val hold = Runnable { if (mode == Mode.TAP && holdFast(true)) mode = Mode.HOLD }

        fun onTouchEvent(ev: MotionEvent) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    nearEdge = ev.y < dp(40) || ev.y > touchLayer.height - dp(40)
                    mode = Mode.TAP
                    touchLayer.removeCallbacks(hold)
                    touchLayer.postDelayed(hold, 500)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    finish(apply = false)
                    mode = Mode.IGNORED
                }
                MotionEvent.ACTION_MOVE -> move(ev.x - downX, ev.y - downY)
                MotionEvent.ACTION_UP -> finish(apply = true)
                MotionEvent.ACTION_CANCEL -> finish(apply = false)
            }
        }

        private fun move(dx: Float, dy: Float) {
            val w = touchLayer.width.coerceAtLeast(1)
            val h = touchLayer.height.coerceAtLeast(1)
            when (mode) {
                Mode.TAP -> {
                    if (hypot(dx, dy) < slop) return
                    touchLayer.removeCallbacks(hold)
                    mode = when {
                        !gesturesAllowed -> Mode.IGNORED
                        abs(dx) > abs(dy) -> if (scrubBegan()) Mode.SCRUB else Mode.IGNORED
                        nearEdge -> Mode.IGNORED
                        downX < w / 2f -> Mode.BRIGHTNESS.also { startLevel = brightness }
                        else -> Mode.VOLUME.also { startLevel = volume }
                    }
                    if (mode != Mode.IGNORED) move(dx, dy)
                }
                Mode.SCRUB -> scrubChanged((dx / w).toDouble())
                Mode.BRIGHTNESS, Mode.VOLUME -> {
                    // Vuốt hết ~70% chiều cao màn = từ 0 lên 100%
                    val v = (startLevel - dy / (h * 0.7f)).coerceIn(0f, 1f)
                    if (mode == Mode.BRIGHTNESS) brightness = v else volume = v
                    showLevel(mode == Mode.BRIGHTNESS, v)
                }
                Mode.HOLD, Mode.NONE, Mode.IGNORED -> Unit
            }
        }

        private fun finish(apply: Boolean) {
            touchLayer.removeCallbacks(hold)
            val was = mode
            mode = Mode.NONE
            when (was) {
                Mode.HOLD -> holdFast(false)
                Mode.SCRUB -> scrubEnded(apply)
                Mode.BRIGHTNESS, Mode.VOLUME -> hudOff(600)
                Mode.TAP, Mode.NONE, Mode.IGNORED -> Unit
            }
        }
    }

    private enum class Mode { NONE, TAP, HOLD, SCRUB, BRIGHTNESS, VOLUME, IGNORED }

    private fun showTouch() {
        if (small) return
        osd.visibility = View.GONE
        touchBar.visibility = View.VISIBLE
        updateTouchBar()
        touchBar.removeCallbacks(hideTouchBar)
        // Đang dừng thì giữ thanh trên màn hình (như thanh thời gian khi dùng remote)
        if (state?.paused != true || !started) touchBar.postDelayed(hideTouchBar, 5000)
    }

    private fun hideTouch() {
        touchBar.removeCallbacks(hideTouchBar)
        touchBar.visibility = View.INVISIBLE
    }

    private fun updateTouchBar() {
        val s = state
        touchTitle.text = osdTitle.text
        val d = s?.d ?: 0.0
        val t = seekTarget ?: s?.t ?: 0.0
        if (!touchDragging) {
            touchTime.text = formatTime(t)
            touchSeek.progress = if (d > 0) (t / d * 1000).toInt() else 0
        }
        touchDuration.text = if (d > 0) formatTime(d) else "--:--"
        touchSeek.isEnabled = started && d > 0
        touchPlay.text = if (!started || s?.paused == true) "▶ Phát" else "Dừng"
    }

    private fun hidePanel() {
        panel.visibility = View.GONE
    }

    private fun showLoading(text: String) {
        showLoadingHint()
        if (loadingText.text.toString() != text) loadingText.text = text
        if (loadingProgress.visibility != View.VISIBLE) loadingProgress.visibility = View.VISIBLE
        if (loading.visibility != View.VISIBLE) loading.visibility = View.VISIBLE
    }

    private fun showError(text: String) {
        showLoadingHint()
        if (loadingProgress.visibility != View.GONE) loadingProgress.visibility = View.GONE
        if (loadingText.text.toString() != text) loadingText.text = text
        if (loading.visibility != View.VISIBLE) loading.visibility = View.VISIBLE
        miniCaption(error = true)
    }

    /** Dòng hướng dẫn dưới màn chờ: phím remote, hoặc cách dùng khi đang dùng cảm ứng. */
    private fun showLoadingHint() {
        val touch = TouchUi.active
        if (lastHintTouch == touch) return
        lastHintTouch = touch
        loadingHint.text = if (touch) {
            "Chạm vào phim để hiện nút điều khiển (dừng / phát, tua, đổi tập, menu, thoát)  •  Chạm đúp trái / phải: lùi / tới 10 giây"
        } else {
            "OK: Dừng / Phát   •   ◀ ▶: Tua   •   ▼: Menu (đổi server, đổi tập)   •   Back: Thoát"
        }
    }

    private fun hideLoading() {
        loading.visibility = View.GONE
    }

    private fun htmlAttr(s: String) =
        s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    // ---- Hình trong hình ----

    // Dưới Android 13 chưa có cờ RECEIVER_NOT_EXPORTED; tin chỉ gửi trong app (Intent.setPackage)
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun setupPip() {
        val supported = pipSupported(this)
        findViewById<View>(R.id.btnPip).apply {
            visibility = View.VISIBLE
            setOnClickListener {
                hidePanel()
                shrink()
            }
        }
        if (!supported || Build.VERSION.SDK_INT < 26) return // Android 7 (TV): cửa sổ nhỏ không có nút riêng
        val filter = IntentFilter(ACTION_PIP)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(pipReceiver, filter)
        }
        pipReceiverOn = true
    }

    private fun inPipNow() = Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode

    /** "Thu nhỏ vào góc": hình trong hình của Android nếu TV có, không thì cửa sổ nhỏ trong app. */
    private fun shrink() {
        if (pipSupported(this)) enterPip() else enterMini()
    }

    /**
     * Cửa sổ nhỏ trong app: trình phát (task riêng) lùi ra sau, màn trước đó của app hiện lại; WebView chuyển sang nổi
     * ở góc màn đó (MiniPlayer, gắn vào ở BaseActivity.onResume). Phim chạy tiếp, trạng thái vẫn đọc mỗi giây.
     */
    private fun enterMini() {
        if (mini || inPipNow() || isFinishing) return
        if (customView != null) hideCustomView() // video đang xin toàn màn hình nằm ngoài WebView
        hidePanel()
        hideTouch()
        osd.visibility = View.GONE
        dismissSuggestion()
        val video = activeVideoView() ?: return
        mini = true
        notice.muted = true
        MiniPlayer.start(video, osdTitle.text.toString()) { a -> expandPip(a) }
        miniCaption()
        moveTaskToBack(true)
        pipListeners.toList().forEach { it() }
    }

    /** Ra khỏi cửa sổ nhỏ (phóng to / mở phim khác): lấy WebView về màn trình phát. */
    private fun exitMini() {
        if (!mini) return
        mini = false
        notice.muted = inPip
        webView?.let { MiniPlayer.release(it) }
        MiniPlayer.release(exoView)
        restoreVideoViews()
        pipListeners.toList().forEach { it() }
    }

    /** Dòng chữ của cửa sổ nhỏ trong app: ▶ / ⏸ + tên phim — tập; lỗi thì nhắc phóng to để đổi server. */
    private fun miniCaption(error: Boolean = false) {
        if (!mini) return
        val t = osdTitle.text.toString()
        MiniPlayer.caption(
            when {
                error -> "⚠ $t — phóng to để chọn server khác"
                state?.paused == true -> "⏸ $t"
                else -> "▶ $t"
            },
        )
    }

    /** Thu nhỏ phim vào góc màn hình (phim chạy tiếp, màn bên dưới vẫn dùng được). */
    private fun enterPip(): Boolean {
        if (!pipSupported(this) || inPipNow() || isFinishing) return false
        hidePanel()
        hideTouch()
        osd.visibility = View.GONE
        return try {
            val ok = when {
                Build.VERSION.SDK_INT >= 26 -> enterPictureInPictureMode(pipParams())
                Build.VERSION.SDK_INT >= 24 -> {
                    @Suppress("DEPRECATION")
                    enterPictureInPictureMode()
                    true
                }
                else -> false
            }
            if (BuildConfig.DEBUG) Log.d("ChimToPip", "thu nhỏ: $ok")
            ok
        } catch (e: Exception) {
            // vd người dùng tắt quyền hình trong hình của app trong Cài đặt Android
            Log.w("ChimToPip", "không thu nhỏ được: $e")
            notice.show("Không thu nhỏ được phim (TV không cho dùng hình trong hình).", 5000)
            false
        }
    }

    /** Bấm Home lúc đang phát: thu nhỏ phim thay vì dừng (Cài đặt → "Bấm Home khi đang xem"). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (BuildConfig.DEBUG) Log.d("ChimToPip", "rời trình phát: started=$started paused=${state?.paused} custom=${customView != null}")
        if (Prefs.pipOnHome && started && state?.paused == false && customView == null) enterPip()
    }

    /** Khung cửa sổ nhỏ theo đúng tỉ lệ phim (Android giới hạn 1:2,39 – 2,39:1) + nút lùi 10 giây / phát–dừng / tập sau. */
    @TargetApi(26)
    private fun pipParams(): PictureInPictureParams {
        val s = state
        val w = s?.videoWidth ?: 0
        val h = s?.videoHeight ?: 0
        val ratio = (if (w > 0 && h > 0) w.toDouble() / h else 16.0 / 9).coerceIn(1 / 2.38, 2.38)
        val playing = s?.paused == false
        pipShownPaused = s?.paused
        pipShownWidth = w
        return PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio * 1000).roundToInt(), 1000))
            .setActions(
                listOf(
                    pipAction("back10", R.drawable.ic_pip_rewind, "Lùi 10 giây", 1),
                    if (playing) pipAction("pause", R.drawable.ic_pip_pause, "Dừng", 2)
                    else pipAction("play", R.drawable.ic_pip_play, "Phát", 2),
                    pipAction("next", R.drawable.ic_pip_next, "Tập sau", 3),
                ),
            )
            .build()
    }

    @TargetApi(26)
    private fun pipAction(what: String, icon: Int, title: String, request: Int): RemoteAction {
        val i = Intent(ACTION_PIP).setPackage(packageName).putExtra("do", what)
        val pi = PendingIntent.getBroadcast(this, request, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return RemoteAction(Icon.createWithResource(this, icon), title, title, pi)
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            setPictureInPictureParams(pipParams())
        } catch (e: Exception) {
            Log.w("ChimToPip", "không cập nhật được cửa sổ nhỏ: $e")
        }
    }

    /** Nút của cửa sổ nhỏ / phím media bấm ở màn khác. */
    private fun pipCommand(what: String) {
        if (mini) {
            mainHandler.removeCallbacks(pauseWebViewRun)
            webView?.onResume()
            mainHandler.removeCallbacks(poll)
            mainHandler.post(poll)
        }
        when (what) {
            "toggle" -> cmd(if (started) "toggle" else "play")
            "play" -> cmd("play")
            "pause" -> cmd("pause")
            "back10" -> seekBy(-10.0)
            "fwd10" -> seekBy(10.0)
            "next" -> next()
            "prev" -> prev()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        @Suppress("DEPRECATION")
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        inPip = isInPictureInPictureMode
        notice.muted = inPip
        // Cửa sổ nhỏ: chỉ còn phim (vòng xoay khi đang tải tập kế); chữ / thanh điều khiển để lúc phóng to
        val text = if (inPip) View.GONE else View.VISIBLE
        loadingText.visibility = text
        findViewById<View>(R.id.loadingHint).visibility = text
        touchLayer.visibility = text
        if (inPip) {
            leftPip = false
            hidePanel()
            hideTouch()
            osd.visibility = View.GONE
            dismissSuggestion()
        } else {
            // Ra khỏi cửa sổ nhỏ: phóng to (onResume ngay sau) hay đóng cửa sổ (✕ / TV đóng khi app khác phát video)
            leftPip = true
            mainHandler.removeCallbacks(pipClosedCheck)
            mainHandler.postDelayed(pipClosedCheck, 800)
        }
        pipListeners.toList().forEach { it() }
    }

    /** Điện thoại: xem phim toàn màn hình — ẩn thanh điều hướng (vuốt từ mép để hiện lại một lúc). TV không có thanh này. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || Screen.isTv(this) || inPip) return
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun destroyPlayerWebView(w: WebView) {
        MiniPlayer.release(w)
        (w.parent as? ViewGroup)?.removeView(w)
        (w.context as? MutableContextWrapper)?.baseContext = applicationContext
        runCatching { w.removeJavascriptInterface("__chimtoNative") }
        w.webChromeClient = null
        w.webViewClient = WebViewClient()
        w.onPause()
        w.stopLoading()
        w.loadUrl("about:blank")
        w.destroy()
    }

    private fun suspendMediaIfStopped() {
        if (!stopped || inPipNow() || isFinishing || isDestroyed || (exo == null && webView == null)) return
        val sec = when {
            resumePending -> resumeAt
            seekTarget != null -> seekTarget!!.roundToInt()
            started && state != null -> state!!.t.roundToInt()
            currentTime() != null -> currentTime()!!
            episodeUrl.isNotEmpty() -> maxOf(resumeAt, Prefs.position(episodeUrl))
            else -> resumeAt
        }.coerceAtLeast(0)
        val fUrl = detail?.url ?: if (::filmUrl.isInitialized) filmUrl else ""
        if (!saveDisabled && !Prefs.privateMode && sec > 0 && episodeUrl.isNotEmpty() && fUrl.isNotEmpty()) {
            val s = state
            val done = s != null && started && (s.ended || (s.d > 0 && s.t > s.d - 90))
            if (!done) Prefs.savePosition(episodeUrl, sec, fUrl)
        }
        if (!saveDisabled) session?.save(System.currentTimeMillis())
        session = null

        if (mini) {
            finish()
            return
        }

        suspendedResumeSec = sec
        suspendedInBg = true

        mainHandler.removeCallbacks(poll)
        mainHandler.removeCallbacks(flushSeek)
        mainHandler.removeCallbacks(flushPushedState)
        mainHandler.removeCallbacks(postStartPrefetchRun)
        mainHandler.removeCallbacks(pauseWebViewRun)
        if (customView != null) hideCustomView()

        token++
        pageLoad++
        nextPrefetched = false
        nativeMode = false
        nativeVideo = null
        nativeSrc = null
        nativeFallbackTried = false
        embedUrl = null
        hlsUrl = null
        state = null
        started = false
        resumePending = false
        seekTarget = null
        pushedLoadId = -1
        pushedStateJson = null
        pushedSubNote = null

        exoView.player = null
        exo?.let {
            it.stop()
            it.clearMediaItems()
            it.release()
        }
        exo = null

        webView?.let(::destroyPlayerWebView)
        webView = null
        webBlank = true
    }

    override fun onStart() {
        super.onStart()
        stopped = false
        if (isFinishing || isDestroyed) return
        if (suspendedInBg) {
            suspendedInBg = false
            val sec = suspendedResumeSec
            suspendedResumeSec = 0
            if (sec > 0) {
                resumeAt = maxOf(resumeAt, sec)
                exactResumeOnce = true
            }
            if (AppUse.isIdleReturn(this) && ProfileUi.mustAsk()) return
            if (detail != null && episodes.isNotEmpty()) {
                openEpisode(index.coerceIn(0, episodes.lastIndex), minResumeAt = sec)
            } else if (::filmUrl.isInitialized && episodeUrl.isNotEmpty()) {
                load(filmUrl, episodeUrl)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        leftPip = false
        exitMini() // phóng to từ cửa sổ nhỏ trong app
        mainHandler.removeCallbacks(pauseWebViewRun)
        webView?.onResume()
        mainHandler.removeCallbacks(poll)
        mainHandler.post(poll)
    }

    override fun onPause() {
        WatchLimit.flush()
        savePosition()
        if (!saveDisabled) session?.save(System.currentTimeMillis())
        // Thu nhỏ (hình trong hình / cửa sổ nhỏ trong app): phim chạy tiếp, vẫn đọc trạng thái để lưu chỗ xem / tự sang
        // tập. Rời hẳn app lúc ở cửa sổ nhỏ trong app thì AppUse báo appLeft() → dừng phim.
        if (inPipNow() || mini) {
            super.onPause()
            return
        }
        cmd("pause")
        mainHandler.removeCallbacks(poll)
        pauseWebViewDelayed()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        stopped = true
        // Người xem đóng cửa sổ nhỏ: thoát hẳn trình phát (không để phim nằm dừng ở nền)
        if (leftPip && !isFinishing) finish()
    }

    override fun onDestroy() {
        WatchLimit.flush()
        mainHandler.removeCallbacks(poll)
        mainHandler.removeCallbacks(hideOsd)
        mainHandler.removeCallbacks(flushSeek)
        mainHandler.removeCallbacks(flushPushedState)
        mainHandler.removeCallbacks(postStartPrefetchRun)
        mainHandler.removeCallbacks(preAttachPlayerRun)
        mainHandler.removeCallbacks(postStartPanelWarmupRun)
        mainHandler.removeCallbacks(pipClosedCheck)
        mainHandler.removeCallbacks(pauseWebViewRun)
        if (pipReceiverOn) unregisterReceiver(pipReceiver)
        if (currentRef?.get() === this) currentRef = null
        val hadActiveMedia = !webBlank || exo != null
        MiniPlayer.release(exoView)
        nativeMode = false
        exoView.player = null
        exo?.release()
        exo = null
        mini = false
        inPip = false
        token++
        webView?.let(::destroyPlayerWebView)
        webView = null
        if (hadActiveMedia) abandonPlayerAudioFocus()
        super.onDestroy()
        findViewById<ViewGroup>(android.R.id.content)?.removeAllViews()
        (window?.decorView as? ViewGroup)?.removeAllViews()
        pipListeners.toList().forEach { it() }
    }
}
