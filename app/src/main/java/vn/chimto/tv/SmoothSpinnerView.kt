package vn.chimto.tv

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.AttributeSet
import android.view.TextureView
import android.view.View
import androidx.annotation.Keep
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.cos
import kotlin.math.min

/**
 * Vòng xoay chờ (loading spinner) 60fps chạy trên luồng hiển thị riêng (`HandlerThread` ưu tiên `DISPLAY`)
 * qua `TextureView.lockCanvas` / `unlockCanvasAndPost`.
 *
 * Khác với `ProgressBar` mặc định bị khựng mỗi khi luồng chính gắn `WebView`, giải mã JSON hoặc dựng nút,
 * `unlockCanvasAndPost` đẩy khung hình thẳng sang `SurfaceTexture` trên `RenderThread` mà không chờ `Choreographer`
 * của luồng giao diện chính. Khi ẩn hoặc gỡ khỏi cửa sổ, vòng lặp tự ngủ hoàn toàn (0% CPU).
 */
@Keep
class SmoothSpinnerView @Keep @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : TextureView(context, attrs, defStyleAttr), TextureView.SurfaceTextureListener {

    private val surfaceLock = Any()
    @Volatile private var surfaceReady = false

    private val arcBounds = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = TRACK_COLOR
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    init {
        isOpaque = false
        isFocusable = false
        isClickable = false
        val tint = if (attrs != null) {
            val a = context.obtainStyledAttributes(
                attrs,
                intArrayOf(android.R.attr.indeterminateTint),
                defStyleAttr,
                0,
            )
            try {
                a.getColor(0, DEFAULT_TINT)
            } finally {
                a.recycle()
            }
        } else {
            DEFAULT_TINT
        }
        arcPaint.color = tint
        surfaceTextureListener = this
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncRunning()
    }

    override fun onDetachedFromWindow() {
        RenderLoop.unregister(this)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncRunning()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncRunning()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        synchronized(surfaceLock) {
            surfaceReady = true
        }
        syncRunning()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        syncRunning()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        synchronized(surfaceLock) {
            surfaceReady = false
            RenderLoop.unregister(this)
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun shouldAnimate(): Boolean =
        surfaceReady && isAvailable && isAttachedToWindow && windowVisibility == VISIBLE && isShown && width > 0 && height > 0

    private fun syncRunning() {
        if (shouldAnimate()) {
            RenderLoop.register(this)
        } else {
            RenderLoop.unregister(this)
        }
    }

    private fun drawFrame(startDeg: Float, sweepDeg: Float) {
        if (!shouldAnimate()) {
            RenderLoop.unregister(this)
            return
        }
        synchronized(surfaceLock) {
            if (!surfaceReady || !isAvailable) return
            val w = width
            val h = height
            val size = min(w, h).toFloat()
            if (size <= 4f) return
            val canvas = try {
                lockCanvas()
            } catch (_: Throwable) {
                null
            } ?: return
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                val density = resources.displayMetrics.density
                val stroke = (size * 0.082f).coerceIn(2.6f * density, 4.8f * density)
                arcPaint.strokeWidth = stroke
                trackPaint.strokeWidth = stroke
                val inset = stroke * 0.5f + density * 1.5f
                val radius = (size * 0.5f - inset).coerceAtLeast(1f)
                val cx = w * 0.5f
                val cy = h * 0.5f
                arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
                canvas.drawOval(arcBounds, trackPaint)
                canvas.drawArc(arcBounds, startDeg, sweepDeg, false, arcPaint)
            } finally {
                runCatching { unlockCanvasAndPost(canvas) }
            }
        }
    }

    companion object {
        private const val DEFAULT_TINT = 0xFFEA202E.toInt()
        private const val TRACK_COLOR = 0x24FFFFFF
        private const val FRAME_DELAY_MS = 16L
        private const val CARRIER_WRAP_MS = 800_000L
        private const val BREATH_PERIOD_MS = 1_500L

        /**
         * Tính góc bắt đầu và độ mở cung tròn theo thời gian đơn điệu (`uptimeMillis`).
         * Cả đầu cung lẫn đuôi cung luôn tiến thuận chiều kim đồng hồ (>= 227°/giây) và liên tục trơn tại mọi điểm nối chu kỳ.
         */
        internal fun computeArcAngles(elapsedMs: Long): Pair<Float, Float> {
            val t = elapsedMs and Long.MAX_VALUE
            val carrierDeg = ((t % CARRIER_WRAP_MS).toDouble() * 0.45) % 360.0
            val phase = ((t % BREATH_PERIOD_MS).toDouble() / BREATH_PERIOD_MS.toDouble()) * (Math.PI * 2.0)
            val sweep = (48.0 + 184.0 * (0.5 - 0.5 * cos(phase))).toFloat()
            val rawStart = (carrierDeg - 90.0 - 0.42 * sweep.toDouble()) % 360.0
            val start = (if (rawStart < 0.0) rawStart + 360.0 else rawStart).toFloat()
            return start to sweep
        }

        private object RenderLoop {
            private val lock = Any()
            private val active = CopyOnWriteArraySet<SmoothSpinnerView>()
            private var thread: HandlerThread? = null
            private var handler: Handler? = null
            private var scheduled = false

            private val tick = object : Runnable {
                override fun run() {
                    if (active.isEmpty()) {
                        synchronized(lock) {
                            if (active.isEmpty()) {
                                scheduled = false
                                return
                            }
                        }
                    }
                    val (startDeg, sweepDeg) = computeArcAngles(SystemClock.uptimeMillis())
                    for (view in active) {
                        view.drawFrame(startDeg, sweepDeg)
                    }
                    synchronized(lock) {
                        if (active.isNotEmpty()) {
                            ensureHandlerLocked().postDelayed(this, FRAME_DELAY_MS)
                        } else {
                            scheduled = false
                        }
                    }
                }
            }

            private fun ensureHandlerLocked(): Handler {
                handler?.let { return it }
                val ht = HandlerThread("chimto-spinner", Process.THREAD_PRIORITY_DEFAULT).apply {
                    isDaemon = true
                    start()
                }
                thread = ht
                return Handler(ht.looper).also { handler = it }
            }

            fun register(view: SmoothSpinnerView) {
                val added = active.add(view)
                synchronized(lock) {
                    val h = ensureHandlerLocked()
                    if (!scheduled) {
                        scheduled = true
                        h.post(tick)
                    } else if (added) {
                        h.post {
                            val (startDeg, sweepDeg) = computeArcAngles(SystemClock.uptimeMillis())
                            view.drawFrame(startDeg, sweepDeg)
                        }
                    }
                }
            }

            fun unregister(view: SmoothSpinnerView) {
                active.remove(view)
                if (active.isEmpty()) {
                    synchronized(lock) {
                        if (active.isEmpty()) {
                            handler?.removeCallbacks(tick)
                            scheduled = false
                        }
                    }
                }
            }
        }
    }
}
