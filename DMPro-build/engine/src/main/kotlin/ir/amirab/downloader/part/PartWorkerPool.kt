package ir.amirab.downloader.part

import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object PartWorkerPool {
    private val workerNumber = AtomicInteger()
    private val executor = ThreadPoolExecutor(
        4,
        32,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(128),
        ThreadFactory { runnable ->
            Thread(runnable, "dmpro-part-worker-" + workerNumber.incrementAndGet()).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
        ThreadPoolExecutor.CallerRunsPolicy(),
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    fun submit(block: () -> Unit): Future<*> = executor.submit(block)

    fun <T> submitCallable(block: Callable<T>): Future<T> = executor.submit(block)
}
