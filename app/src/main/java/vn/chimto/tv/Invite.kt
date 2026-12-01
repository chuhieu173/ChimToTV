package vn.chimto.tv

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Đường tải bản Android của fork, không dùng mã Downloader cũ. */
object Invite {
    const val TITLE = "Mời bạn bè cài app"
    const val GUIDE_URL = "https://github.com/chuhieu173/ChimToTV/releases/latest"
    const val APK_URL = "$GUIDE_URL/download/ConBangTV-lite.apk"
    const val FULL_APK_URL = "$GUIDE_URL/download/ConBangTV.apk"
    val MESSAGE = """
        Cài Côn Bằng TV trên tivi Android:
        1. Trên tivi mở CH Play, cài app Downloader (của AFTVnews).
        2. Mở Downloader, nhập $APK_URL rồi bấm Go.
        3. Tải xong chọn Install và làm theo hướng dẫn của TV.
        Xem các bản Lite và Full: $GUIDE_URL
    """.trimIndent()

    /**
     * Mã QR của GUIDE_URL, vẽ sẵn (mức sửa lỗi M; mỗi chuỗi một hàng, '1' = ô đen) — app không cần thư viện QR. Đổi GUIDE_URL
     * thì chạy InviteTest: test dựng lại bằng ZXing, báo lệch và in ra các hàng mới để dán vào đây; test thứ hai đọc lại mã
     * như điện thoại.
     */
    val QR: List<String> = listOf(
        "111111101011001100000001001111111",
        "100000100011100011111100001000001",
        "101110100100110011100101101011101",
        "101110101010101100111001101011101",
        "101110101010101000000001001011101",
        "100000101010000010010100001000001",
        "111111101010101010101010101111111",
        "000000001001001111101111000000000",
        "100010111000110011011100011111001",
        "101010000110011100100001010001110",
        "101010101001100101101101011001010",
        "011011011001001001010101011000010",
        "000011111010111000111111101011010",
        "010001010110100011100111000001000",
        "011111100010011011000001111100010",
        "010100000110011001001111111010000",
        "001001101101100111011110101011110",
        "101100010100000101100001010001110",
        "011000100010100100101011000101010",
        "101111011100001110011101101100000",
        "101110110001010010000100101101010",
        "110111000000110001100001010101110",
        "001111110011110101001011010111010",
        "000010011110110111100101111010001",
        "111001101010010011011111111110001",
        "000000001000110100101101100010110",
        "111111101110001101001000101011010",
        "100000100111010101101100100010011",
        "101110101100010000101110111111011",
        "101110100010101010000101101111000",
        "101110100110011011100001101110100",
        "100000100101010001101101110000000",
        "111111101001111111001111101001101",
    )
}

/** Vẽ Invite.QR: nền trắng, lề trắng 4 ô quanh mã (máy đọc cần), mỗi ô một số nguyên điểm ảnh cho nét. */
class QrView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val dark = Paint().apply { color = Color.BLACK; isAntiAlias = false }
    private val rows = Invite.QR

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        val side = minOf(measuredWidth, measuredHeight)
        setMeasuredDimension(side, side)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        if (rows.isEmpty()) return
        val cells = rows.size + 2 * QUIET
        val cell = minOf(width, height) / cells
        if (cell <= 0) return
        val left = (width - cell * rows.size) / 2f
        val top = (height - cell * rows.size) / 2f
        for ((y, row) in rows.withIndex()) {
            for ((x, c) in row.withIndex()) {
                if (c == '1') canvas.drawRect(left + x * cell, top + y * cell, left + (x + 1) * cell, top + (y + 1) * cell, dark)
            }
        }
    }

    private companion object {
        const val QUIET = 4
    }
}

/**
 * Màn «Mời bạn bè cài app» (menu bên trái và Cài đặt → Liên hệ): link Downloader, ba bước cài, mã QR mở trang hướng
 * dẫn để khách chụp bằng điện thoại. Chỉ có nút «Đóng»; Back cũng đóng.
 */
class InviteActivity : BaseActivity() {
    companion object {
        fun open(ctx: Context) {
            ctx.startActivity(Intent(ctx, InviteActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_invite)
        findViewById<TextView>(R.id.inviteCode).text = Invite.APK_URL.removePrefix("https://")
        findViewById<TextView>(R.id.inviteLinks).text =
            "Lite: ${Invite.APK_URL}\nFull: ${Invite.FULL_APK_URL}"
        findViewById<TextView>(R.id.btnInviteShare).apply {
            visibility = if (Screen.isTv(this@InviteActivity)) View.GONE else View.VISIBLE
            setOnClickListener { share() }
        }
        findViewById<TextView>(R.id.btnInviteClose).apply {
            setOnClickListener { finish() }
            requestFocus()
        }
        arrange()
    }

    /** Điện thoại / máy tính bảng: gửi cách cài (Invite.MESSAGE) qua app nhắn tin người xem chọn. */
    private fun share() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Invite.MESSAGE)
        try {
            startActivity(Intent.createChooser(send, "Gửi hướng dẫn cài app"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Máy không có app nào để gửi — quét mã QR để mở trang tải.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    /** Màn ngang (TV, máy tính bảng): các bước bên trái, mã QR bên phải. Điện thoại cầm dọc: xếp dọc, lề và chữ nhỏ hơn. */
    private fun arrange() {
        val narrow = Screen.narrow(this)
        val d = resources.displayMetrics.density
        val pad = ((if (narrow) 16 else 48) * d).toInt()
        findViewById<View>(R.id.inviteRoot).setPadding(pad, ((if (narrow) 16 else 28) * d).toInt(), pad, ((if (narrow) 16 else 20) * d).toInt())
        findViewById<LinearLayout>(R.id.inviteContent).orientation = if (narrow) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        findViewById<TextView>(R.id.inviteCode).setTextSize(TypedValue.COMPLEX_UNIT_SP, if (narrow) 16f else 20f)
        // Màn hẹp: dòng link dài chiếm hết đáy màn — bỏ (tin nhắn «Gửi hướng dẫn…» đã có link); nút «Đóng» co lại cho nút
        // «Gửi hướng dẫn…» đủ chỗ hiện hết chữ
        findViewById<View>(R.id.inviteLinks).visibility = if (narrow) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.btnInviteClose).apply {
            // android:minWidth trong layout đặt cả hai mức tối thiểu (của TextView và của View) — phải hạ cả hai
            val w = ((if (narrow) 0 else 140) * d).toInt()
            minWidth = w
            minimumWidth = w
        }
        findViewById<View>(R.id.inviteSteps).layoutParams = LinearLayout.LayoutParams(
            if (narrow) LinearLayout.LayoutParams.MATCH_PARENT else 0, LinearLayout.LayoutParams.WRAP_CONTENT, if (narrow) 0f else 1f,
        )
        findViewById<View>(R.id.inviteQrBox).layoutParams = LinearLayout.LayoutParams(
            if (narrow) LinearLayout.LayoutParams.MATCH_PARENT else (290 * d).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (narrow) topMargin = (20 * d).toInt() else marginStart = (40 * d).toInt()
        }
    }
}
