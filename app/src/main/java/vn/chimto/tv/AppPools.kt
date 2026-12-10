package vn.chimto.tv

import android.os.Process
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared bounded daemon thread pools so background tasks do not spawn unbounded raw OS threads
 * or create/destroy throwaway ExecutorServices on low-RAM Android TV boxes.
 */
object AppPools {
    private fun factory(prefix: String, androidPriority: Int): ThreadFactory {
        val id = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread({
                runCatching { Process.setThreadPriority(androidPriority) }
                r.run()
            }, "$prefix-${id.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    /** General background work (disk/prefs/SQLite/startup warmups). */
    val bg: ExecutorService = ThreadPoolExecutor(
        4, 4, 30L, TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        factory("chimto-bg", 4),
    ).apply { allowCoreThreadTimeOut(true) }

    /** Network fetches (feeds, detail/source APIs, related, IMDb, Dexter seasons). */
    val net: ExecutorService = ThreadPoolExecutor(
        10, 10, 30L, TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        factory("chimto-net", 4),
    ).apply { allowCoreThreadTimeOut(true) }

    /**
     * Dedicated LIFO pool for episode/video/embed prefetching.
     * Uses normal-low foreground priority (4, never THREAD_PRIORITY_BACKGROUND/+10) so Android TV does not
     * cgroup-throttle tasks that PlayerActivity joins via takeSource/takeVideo/takeEmbedHtml, and LIFO so
     * the most recently focused episode & active server's embed HTML jump ahead of stale prefetches.
     */
    val prefetch: ExecutorService = ThreadPoolExecutor(
        4, 4, 30L, TimeUnit.SECONDS,
        LifoQueue(),
        factory("chimto-prefetch", 4),
    ).apply { allowCoreThreadTimeOut(true) }

    /** Non-critical background warmups (startup DoH prewarm) isolated from PlayPrefetch and AppPools.net. */
    val warm: ExecutorService = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        factory("chimto-warm", Process.THREAD_PRIORITY_BACKGROUND),
    ).apply { allowCoreThreadTimeOut(true) }

    /** Delayed maintenance tasks (cache trims, deferred housekeeping). */
    val maint: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(
        factory("chimto-maint", Process.THREAD_PRIORITY_BACKGROUND),
    )

    /**
     * LIFO deque adapter for ThreadPoolExecutor: newest tasks (currently visible cards)
     * run ahead of scrolled-past requests.
     */
    class LifoQueue<E> : LinkedBlockingDeque<E>() {
        override fun offer(e: E): Boolean = offerFirst(e)
        override fun offer(e: E, timeout: Long, unit: TimeUnit): Boolean = offerFirst(e, timeout, unit)
        override fun put(e: E) = putFirst(e)
        override fun add(e: E): Boolean {
            addFirst(e)
            return true
        }
    }

    /** Create a bounded daemon executor with custom LIFO or FIFO queue. */
    fun lifoPool(threads: Int, prefix: String, androidPriority: Int = 4): ThreadPoolExecutor =
        ThreadPoolExecutor(
            threads, threads, 30L, TimeUnit.SECONDS,
            LifoQueue(),
            factory(prefix, androidPriority),
        ).apply { allowCoreThreadTimeOut(true) }

    /** Create a bounded FIFO daemon executor. */
    fun fifoPool(threads: Int, prefix: String, androidPriority: Int = 4): ThreadPoolExecutor =
        ThreadPoolExecutor(
            threads, threads, 30L, TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            factory(prefix, androidPriority),
        ).apply { allowCoreThreadTimeOut(true) }

    /** Submit tasks in parallel on [pool] and collect results up to [timeoutMs]. */
    fun <T> parallel(pool: ExecutorService, tasks: List<() -> T>, timeoutMs: Long): List<T?> {
        if (tasks.isEmpty()) return emptyList()
        val futures: List<Future<T?>> = tasks.map { task ->
            pool.submit(Callable { runCatching(task).getOrNull() })
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        return futures.map { f ->
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
            runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
        }
    }
}
