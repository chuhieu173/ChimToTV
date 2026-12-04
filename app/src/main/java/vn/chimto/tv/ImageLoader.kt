package vn.chimto.tv

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Process
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tải poster: bộ nhớ (LRU) → đĩa (cacheDir/img) → mạng.
 * - Tách riêng luồng đọc đĩa (diskPool) khỏi luồng mạng LIFO (netPool) để ảnh trên đĩa hiện ngay không bị nghẽn bởi CDN chậm.
 * - Gộp tải trùng (inFlight), ghi đĩa nguyên tử (.tmp → rename), huỷ sớm khi ViewHolder đổi URL, giải mã trực tiếp từ tệp.
 */
object ImageLoader {
    private const val DISK_LIMIT = 80L * 1024 * 1024
    private const val MAX_ORIGINAL_MISSES = 3
    private const val TOUCH_INTERVAL_MS = 3_600_000L
    private const val IMG_CONNECT_MS = 5_000
    private const val IMG_READ_MS = 8_000
    private const val MAX_PREFETCH_QUEUE = 24

    private val diskPool = AppPools.fifoPool(2, "img-disk", 4)
    private val netPool = AppPools.lifoPool(6, "img-net", 4)
    private val prefetchPool = AppPools.fifoPool(2, "img-pre", Process.THREAD_PRIORITY_BACKGROUND)

    private val memKb: Int = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(16 * 1024)
        (maxKb / 6).coerceIn(minOf(16 * 1024, maxKb / 4), 48 * 1024)
    }
    private val mem = object : LruCache<String, Bitmap>(memKb) {
        override fun sizeOf(key: String, value: Bitmap) = (value.byteCount / 1024).coerceAtLeast(1)
    }

    @Volatile private var dir: File? = null
    private val dirReady = AtomicBoolean(false)
    @Volatile private var callbacksRegistered = false
    private val callbacksLock = Any()

    // "-300x450.webp" hoặc "-300x450.jpg?w=300" (ảnh qua CDN có tham số)
    private val thumbSuffix = Regex("""-\d+x\d+\.\w+(\?.*)?$""")
    @Volatile private var hiRes = false

    // Trang không giữ ảnh gốc (thử mãi không thấy) → thôi không thử nữa trong phiên này
    private val originalMisses = ConcurrentHashMap<String, AtomicInteger>()
    private val inFlight = ConcurrentHashMap<String, FutureTask<File?>>()

    private val HEX = "0123456789abcdef".toCharArray()
    private val md5Local = object : ThreadLocal<MessageDigest>() {
        override fun initialValue(): MessageDigest = MessageDigest.getInstance("MD5")
    }

    fun init(context: Context) {
        dir = File(context.cacheDir, "img")
        dirReady.set(false)
        hiRes = context.resources.displayMetrics.density >= 3f
        val app = context.applicationContext ?: context
        if (!callbacksRegistered) {
            synchronized(callbacksLock) {
                if (!callbacksRegistered) {
                    callbacksRegistered = true
                    app.registerComponentCallbacks(object : ComponentCallbacks2 {
                        override fun onTrimMemory(level: Int) = trimMemory(level)
                        override fun onConfigurationChanged(newConfig: Configuration) = Unit
                        override fun onLowMemory() = mem.evictAll()
                    })
                }
            }
        }
        // Delay disk trim so cold-start poster loading has 100% I/O and CPU bandwidth.
        AppPools.maint.schedule({ trimDisk() }, 8, TimeUnit.SECONDS)
    }

    @Suppress("DEPRECATION")
    fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            mem.evictAll()
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            mem.trimToSize(mem.maxSize() / 4)
        }
    }

    fun clearMemory() {
        mem.evictAll()
    }

    private fun ensureDir(): File? {
        val d = dir ?: return null
        if (!dirReady.get()) {
            d.mkdirs()
            dirReady.set(true)
        }
        return d
    }

    fun load(view: ImageView, url: String?, maxWidth: Int = 320, keepAlpha: Boolean = false) {
        view.setTag(R.id.image_url, url)
        if (url.isNullOrBlank()) {
            view.setImageDrawable(null)
            return
        }
        val width = targetWidth(maxWidth)
        val alpha = keepAlpha || isPngUrl(url)
        val key = memKey(width, alpha, url)
        mem.get(key)?.let { bmp ->
            if ((view.drawable as? BitmapDrawable)?.bitmap !== bmp) view.setImageBitmap(bmp)
            return
        }
        view.setImageDrawable(null)
        val ref = WeakReference(view)
        val cacheKey = diskKey(url)
        diskPool.execute {
            if (!stillWanted(ref, url)) return@execute
            val f = cacheFile(cacheKey)
            if (f != null && f.exists() && f.length() > 0L) {
                touchIfStale(f)
                val bmp = decodeFile(f, width, alpha)
                if (bmp != null) {
                    mem.put(key, bmp)
                    deliver(ref, url, bmp)
                    return@execute
                }
                // Corrupt disk cache file: drop it and re-fetch cleanly.
                runCatching { f.delete() }
            }
            if (!stillWanted(ref, url)) return@execute
            netPool.execute {
                if (!stillWanted(ref, url)) return@execute
                val file = fetchToDisk(url, cacheKey) ?: return@execute
                if (!stillWanted(ref, url)) return@execute
                val bmp = decodeFile(file, width, alpha) ?: return@execute
                mem.put(key, bmp)
                deliver(ref, url, bmp)
            }
        }
    }

    /** Prefetch upcoming strip/grid posters into disk & memory cache at background priority. */
    fun prefetch(urls: List<String>, maxWidth: Int = 300) {
        if (dir == null || urls.isEmpty()) return
        val width = targetWidth(maxWidth)
        for (url in urls) {
            if (url.isBlank()) continue
            if (prefetchPool.queue.size >= MAX_PREFETCH_QUEUE) break
            val alpha = isPngUrl(url)
            val key = memKey(width, alpha, url)
            if (mem.get(key) != null) continue
            val cacheKey = diskKey(url)
            prefetchPool.execute {
                if (mem.get(key) != null) return@execute
                val file = existingFile(cacheKey) ?: fetchToDisk(url, cacheKey) ?: return@execute
                val bmp = decodeFile(file, width, alpha) ?: return@execute
                mem.put(key, bmp)
            }
        }
    }

    private fun targetWidth(maxWidth: Int) = if (hiRes) maxWidth * 2 else maxWidth

    private fun isPngUrl(url: String) = url.substringBefore('?').endsWith(".png", ignoreCase = true)

    private fun memKey(width: Int, alpha: Boolean, url: String) =
        if (alpha) "$width|a|$url" else "$width|$url"

    private fun diskKey(url: String) = if (hiRes) "hi|$url" else url

    private fun stillWanted(ref: WeakReference<ImageView>, url: String): Boolean {
        val v = ref.get() ?: return false
        return v.getTag(R.id.image_url) == url
    }

    private fun deliver(ref: WeakReference<ImageView>, url: String, bmp: Bitmap) {
        val v = ref.get() ?: return
        if (v.getTag(R.id.image_url) != url) return
        v.post {
            val cur = ref.get() ?: return@post
            if (cur.getTag(R.id.image_url) == url) cur.setImageBitmap(bmp)
        }
    }

    private fun cacheFile(cacheKey: String): File? = ensureDir()?.let { File(it, md5(cacheKey)) }

    private fun existingFile(cacheKey: String): File? {
        val f = cacheFile(cacheKey) ?: return null
        if (!f.exists() || f.length() <= 0L) return null
        touchIfStale(f)
        return f
    }

    private fun touchIfStale(f: File) {
        val now = System.currentTimeMillis()
        if (now - f.lastModified() > TOUCH_INTERVAL_MS) {
            runCatching { f.setLastModified(now) }
        }
    }

    /** Coalesce concurrent network fetches for the same URL and write atomically via temp file + rename. */
    private fun fetchToDisk(url: String, cacheKey: String): File? {
        val target = cacheFile(cacheKey) ?: return null
        if (target.exists() && target.length() > 0L) {
            touchIfStale(target)
            return target
        }
        val task = FutureTask<File?> {
            try {
                if (target.exists() && target.length() > 0L) return@FutureTask target
                val data = (if (hiRes) originalOf(url) else null) ?: fetch(url) ?: return@FutureTask null
                val d = ensureDir() ?: return@FutureTask null
                val tmp = File(d, "${target.name}.${Thread.currentThread().id}.tmp")
                try {
                    tmp.writeBytes(data)
                    if (!tmp.renameTo(target)) {
                        if (target.exists() && target.length() > 0L) {
                            tmp.delete()
                        } else {
                            target.writeBytes(data)
                            tmp.delete()
                        }
                    }
                } catch (e: Exception) {
                    tmp.delete()
                    return@FutureTask null
                }
                target
            } catch (_: Exception) {
                null
            } finally {
                inFlight.remove(cacheKey)
            }
        }
        val existing = inFlight.putIfAbsent(cacheKey, task)
        if (existing == null) {
            task.run()
            return runCatching { task.get() }.getOrNull()
        }
        return runCatching { existing.get() }.getOrNull()
    }

    /** Chỉ thử một đuôi ảnh gốc; nếu máy chủ liên tục trả lỗi thì dùng ảnh nhỏ. */
    private fun originalOf(url: String): ByteArray? {
        val m = thumbSuffix.find(url) ?: return null
        val host = Site.hostOf(url) ?: return null
        val misses = originalMisses.getOrPut(host) { AtomicInteger() }
        if (misses.get() >= MAX_ORIGINAL_MISSES) return null
        val ext = if (url.substringBefore('?').endsWith(".png", true)) ".png" else ".jpg"
        val result = fetch(url.substring(0, m.range.first) + ext)
        if (result != null) misses.set(0) else misses.incrementAndGet()
        return result
    }

    /** null nếu không phải ảnh (vd trang 404) — đọc ngắn lỗi để giữ kết nối keep-alive. */
    private fun fetch(url: String): ByteArray? {
        // Trang bật chống bot của Cloudflare (đã nhớ): ảnh cũng lấy qua Gecko
        if (WebFetch.needs(url)) return webImage(url)
        val c = try {
            Http.open(url, mapOf("Referer" to Prefs.baseUrl + "/"), connectMs = IMG_CONNECT_MS, readMs = IMG_READ_MS)
        } catch (_: Exception) {
            return null
        }
        try {
            val code = c.responseCode
            if ((code == 403 || code == 503) && c.getHeaderField("cf-mitigated")?.trim().equals("challenge", ignoreCase = true)) {
                Http.drainQuietly(c)
                WebFetch.remember(WebFetch.hostOf(url))
                return webImage(url)
            }
            if (code != 200 || c.contentType?.startsWith("image/") != true) {
                Http.drainQuietly(c)
                return null
            }
            return c.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
            return null
        } finally {
            c.disconnect()
        }
    }

    private fun webImage(url: String): ByteArray? = try {
        WebFetch.fetch(url, headers = mapOf("Accept" to "image/avif,image/webp,image/*,*/*;q=0.8", "Referer" to Prefs.baseUrl + "/"))
            .takeIf { it.code == 200 && it.type?.startsWith("image/") == true }?.data
    } catch (e: Exception) {
        null
    }

    /** Zero-copy file decode with exact downscaling via inSampleSize + inScaled/inDensity/inTargetDensity. */
    private fun decodeFile(file: File, maxWidth: Int, keepAlpha: Boolean): Bitmap? {
        return try {
            val path = file.path
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val outW = bounds.outWidth
            if (outW <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (outW / (sample * 2) >= maxWidth && maxWidth > 0) sample *= 2
            val sampledW = outW / sample
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = if (keepAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
                if (maxWidth > 0 && sampledW > maxWidth) {
                    inScaled = true
                    inDensity = sampledW
                    inTargetDensity = maxWidth
                }
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Throwable) {
            null
        }
    }

    fun clearDisk() {
        mem.evictAll()
        AppPools.maint.execute {
            dir?.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    private fun trimDisk() {
        val d = dir ?: return
        if (!d.exists()) return
        val files = d.listFiles() ?: return
        var total = 0L
        val entries = ArrayList<Pair<File, Long>>(files.size)
        for (f in files) {
            if (f.name.endsWith(".tmp")) {
                if (System.currentTimeMillis() - f.lastModified() > 60_000L) runCatching { f.delete() }
                continue
            }
            val len = f.length()
            total += len
            entries += f to f.lastModified()
        }
        if (total <= DISK_LIMIT) return
        entries.sortBy { it.second }
        for ((f, _) in entries) {
            if (total <= DISK_LIMIT) break
            total -= f.length()
            runCatching { f.delete() }
        }
    }

    private fun md5(s: String): String {
        val md = md5Local.get()!!
        md.reset()
        val digest = md.digest(s.toByteArray())
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }
}
