package ir.amirab.downloader.part

import ir.amirab.downloader.anntation.HeavyCall
import ir.amirab.downloader.connection.Connection
import ir.amirab.downloader.destination.DestWriter
import ir.amirab.downloader.exception.DownloadValidationException
import ir.amirab.downloader.exception.PartTooManyErrorException
import ir.amirab.downloader.utils.ExceptionUtils
import ir.amirab.downloader.utils.FileChecksums
import ir.amirab.downloader.utils.RetryPolicy
import ir.amirab.downloader.utils.printStackIfNOtUsual
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.Source
import okio.use
import java.util.concurrent.Future
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

const val PART_MAX_TRIES = RetryPolicy.MAX_PART_RETRIES
const val RetryDelay = RetryPolicy.PART_RETRY_DELAY_MS

abstract class PartDownloader<
        TPart : DownloadPart
        >(
    val part: TPart,
    val getDestWriter: () -> DestWriter
) {
    private var worker: Future<*>? = null
    private var scope: CoroutineScope? = null
    private val _statusFlow = part.statusFlow
    val statusFlow = _statusFlow.asStateFlow()

    @Volatile
    internal var active = false
    @Volatile
    private var activeDestFile: java.io.File? = null

    abstract fun howMuchCanRead(maxAllowed: Long): Long

    @Volatile
    internal var tries = 0

    // make sure to not lake resource in this exception
    @Volatile
    private var lastCriticalException: Throwable? = null

    // make sure to not lake resource in this exception
    @Volatile
    private var lastException: Throwable? = null

    //just turn on (fast)
    fun start() {
        synchronized(this) {
            if (active) {
                return
            }
            stop = false
            active = true
        }
        val scope = CoroutineScope(SupervisorJob()).also {
            this.scope = it
        }
        scope.launch {
            tries = 0
            lastCriticalException = null
            lastException = null
            val result = runCatching {
                while (coroutineContext.isActive || !stop) {
                    if (tries > 0) {
                        delay(RetryDelay.milliseconds)
//                        println("#${part.from}retrying $tries")
                    }
                    if (haveToManyErrors()) {
//                        println("tell them we have error!")
                        iCantRetryAnymore(
                            PartTooManyErrorException(
                                part,
                                lastException
                                    ?: Exception("BUG : if you see me please report it to the developer! when we encounter error so it have to be a least one last exception"),
                            )
                        )
                    }
                    if (part.isCompleted) {
                        println("WARNING $part is completed")
                    }
                    try {
                        download()
                    } catch (e: Exception) {
                        tries++
                        onCanceled(e)
                        when (canRetry(e)) {
                            CanRetryResult.Yes -> continue
                            CanRetryResult.No -> {}
                            CanRetryResult.NoAndStopDownloadJob -> iCantRetryAnymore(e)
                        }
                        break
                    }
                    //download progress started, but maybe we have errors
                    //wait for a finish/error event...
                    //await for cancel status to be emitted!
                    val status = withContext(NonCancellable) {
                        awaitFinishOrError()
                    }
                    when (status) {
                        is PartDownloadStatus.Canceled -> {
                            tries++
                            when (canRetry(status.e)) {
                                CanRetryResult.Yes -> continue
                                CanRetryResult.No -> {}
                                CanRetryResult.NoAndStopDownloadJob -> iCantRetryAnymore(status.e)
                            }
                            break
                        }

                        PartDownloadStatus.Completed -> break
                        else -> throw ShouldNotHappened("should not happened!")
                    }
                }
            }

            active = false
            if (!part.isCompleted) {
                part.statusFlow.value = PartDownloadStatus.IDLE
            }

            result.onFailure {
                if (it is ShouldNotHappened) {
                    throw it
                }
            }
        }
    }

    @Volatile
    var stop = false
    fun stop() {
        stop = true
        worker?.cancel(true)
        scope?.coroutineContext?.job?.cancel()
    }

    suspend fun join() {
        withContext(Dispatchers.IO) {
            scope?.coroutineContext?.job?.join()
            runCatching { worker?.get() }
        }
    }


    private fun canRetry(e: Throwable): CanRetryResult {
        return when {
            ExceptionUtils.isNormalCancellation(e) -> {
                CanRetryResult.No
            }

            e is DownloadValidationException -> if (e.isCritical()) {
                //download validation occurs, and also it is critical,
                //so we can't proceed any further
                CanRetryResult.NoAndStopDownloadJob
            } else {
                CanRetryResult.Yes
            }

            else -> {
                CanRetryResult.Yes
            }
        }
    }

    lateinit var onTooManyErrors: ((Throwable) -> Unit)
    private fun iCantRetryAnymore(throwable: Throwable) {
        lastCriticalException = throwable
        GlobalScope.launch {
            onTooManyErrors(throwable)
        }
    }

    private fun haveToManyErrors(): Boolean {
        return tries >= PART_MAX_TRIES
    }

    private fun haveCriticalError(): Boolean {
        return lastCriticalException != null
    }

    internal fun injured(): Boolean {
        return haveToManyErrors() || haveCriticalError()
    }

    abstract suspend fun connectAndVerify(): Connection<*>

    private suspend fun download() {
        onNewStatus(PartDownloadStatus.Connecting)
        val conn = connectAndVerify()
        worker = PartWorkerPool.submit {
            if (stop || Thread.currentThread().isInterrupted) {
                conn.close()
                onCanceled(kotlinx.coroutines.CancellationException())
                return@submit
            }
//            thisLogger().info("going to copy data to destination $conn")
            try {
                conn.use {
                    // connection automatically closes the source
                    val connectionStream = it.source
                    getDestWriter().use { writer ->
                        activeDestFile = writer.file
                        copyDataSync(connectionStream, writer)
                    }
                }
            } catch (e: Exception) {
                onCanceled(e)
            } finally {
                activeDestFile = null
                worker = null
            }
        }
    }

    protected open fun onCanceled(e: Throwable) {
        lastException = e
        val canceled = PartDownloadStatus.Canceled(e)
        onNewStatus(canceled)
        e.printStackIfNOtUsual()
//        if (!canceled.isNormalCancellation()) {
//            e.printStackTrace()
//        } else {
//            println("part cancelled because of ${e.localizedMessage ?: e::class.simpleName}")
//            e.printStackTrace()
//        }
    }

    protected open fun onFinish() {
        val checksummed = part as? ChecksummedPart
        if (checksummed != null) {
            val file = activeDestFile
                ?: throw IllegalStateException("downloaded part has no output file")
            val start = when (part) {
                is RangedPart -> part.from
                else -> 0L
            }
            val length = part.current - start
            val digest = FileChecksums.sha256(file, start, length)
                ?: throw IllegalStateException("cannot verify downloaded bytes")
            val previousLength = checksummed.checksumLength
            val previousDigest = checksummed.sha256
            if (previousLength != null) {
                require(previousLength in 0L..length) {
                    "part byte length changed during download"
                }
                if (previousLength > 0L) {
                    val previousActual = FileChecksums.sha256(file, start, previousLength)
                    require(previousDigest != null && previousActual == previousDigest) {
                        "part bytes changed during download"
                    }
                }
            }
            checksummed.checksumLength = length
            checksummed.sha256 = digest
        }
        onNewStatus(PartDownloadStatus.Completed)
    }

    fun onNewStatus(partDownloadStatus: PartDownloadStatus) {
        _statusFlow.value = partDownloadStatus
    }

    @HeavyCall
    private fun copyDataSync(source: Source, destWriter: DestWriter) {
//        println("copying range to file --- ${part.current}-${part.to}")
        var totalReadCount = 0L
        var firstLoop = true
        val bufferSize = 256L * 1024L
        // DMPro speedpass v1.2 (Maglev/1DM gap fix): okio delivers ~8 KiB socket
        // segments per read() — the old loop wrote EVERY segment to the file =
        // thousands of 8 KiB FUSE writes/sec, capping single-stream at
        // ~15-25 MB/s. Now bytes accumulate in a 1 MiB staging buffer and hit
        // the file once per MiB (native downloaders write 256 KiB-1 MiB chunks).
        // Limit accounting + part.current still advance per read, and the stage
        // is flushed on EVERY exit path so resume offsets stay exact.
        val stage = Buffer()
        val stageTarget = 1024L * 1024L
        fun flushStage() {
            if (stage.size > 0) {
                val n = stage.size
                destWriter.write(stage, n)
                destWriter.writer.flushOrThrowIfRuined()
                part.current += n
            }
        }
        while (true) {
            if (stop || Thread.currentThread().isInterrupted) {
                flushStage()
                onCanceled(kotlinx.coroutines.CancellationException())
                break
            }
            if (stage.size >= stageTarget) {
                flushStage()
            }
            // Include bytes already staged but not yet persisted when checking
            // the part boundary. Otherwise a retry can read past the requested
            // range before the staged bytes have reached the file.
            val howMuchICanReadAllowed = howMuchCanRead(bufferSize + stage.size)
            val homMuchReadFromBuffer = min(
                bufferSize,
                (howMuchICanReadAllowed - stage.size).coerceAtLeast(0L)
            )
//            require(part.current + homMuchReadFromBuffer <= part.maxAllowedCurrent) {
//                """$partSplitSupport
//                canRead:${homMuchReadFromBuffer}"""
//            }
//            require(part.current + homMuchReadFromBuffer <= partSplitSupport.safeZone + 1) {
//                """a
//                    part=${part} isCompleted =${part.isCompleted}
//                    split part $partSplitSupport
//                    howMuch:${homMuchReadFromBuffer}
//                    actual:${part.current + homMuchReadFromBuffer}
//                    expected:${partSplitSupport.safeZone}
//                """.trimIndent()
//            }
            if (howMuchICanReadAllowed <= 0) {
                flushStage()
                if (part.isCompleted) {
                    onFinish()
                } else {
                    onCanceled(kotlinx.coroutines.CancellationException("it seems our part was split so we are canceled $part"))
                }
                break
            }
            val readCount = source.read(stage, homMuchReadFromBuffer)
//            require(readCount <= homMuchReadFromBuffer) {
//                "read count $readCount is bigger than homMuchReadFromBuffer $homMuchReadFromBuffer"
//            }
            if (readCount == -1L) {
                flushStage()
                if (part is RangedPart && part.to != null && !part.isCompleted) {
                    onCanceled(
                        IllegalStateException(
                            "server ended part early at ${part.current} of ${part.to?.plus(1)}"
                        )
                    )
                } else {
                    onFinish()
                }
                break
            }
            totalReadCount += readCount
//                require (part.current-part.from == totalReadCount)
            if (firstLoop) {
                tries = 0
                onNewStatus(PartDownloadStatus.ReceivingData)
                firstLoop = false
            }
            if (stage.size >= stageTarget) {
                flushStage()
            }
        }
    }

    suspend fun awaitFinishOrError(): PartDownloadStatus {
        return statusFlow.filter {
            when (it) {
                PartDownloadStatus.Completed,
                is PartDownloadStatus.Canceled,
                    -> true

                PartDownloadStatus.ReceivingData,
                PartDownloadStatus.Connecting,
                PartDownloadStatus.IDLE,
                    -> false
            }
        }.first()
    }

    suspend fun awaitToEnsureDataBeingTransferred(): Boolean {
        return withTimeoutOrNull(5.seconds) {
            val isThatOk = statusFlow.filter {
                when (it) {
                    PartDownloadStatus.Completed,
                    PartDownloadStatus.ReceivingData,
                        -> true

                    is PartDownloadStatus.Canceled,
                    PartDownloadStatus.Connecting,
                    PartDownloadStatus.IDLE,
                        -> false
                }
            }.first().let {
                when (it) {
                    is PartDownloadStatus.Canceled -> false
                    PartDownloadStatus.Completed -> true
                    PartDownloadStatus.ReceivingData -> true
                    PartDownloadStatus.Connecting,
                    PartDownloadStatus.IDLE,
                        -> error("should not happen")
                }
            }
            isThatOk
        } ?: false
    }

    suspend fun awaitIdle() {
        statusFlow.filter {
            when (it) {
                is PartDownloadStatus.Canceled,
                PartDownloadStatus.Completed,
                PartDownloadStatus.IDLE,
                    -> true

                PartDownloadStatus.Connecting,
                PartDownloadStatus.ReceivingData,
                    -> false
            }
        }.first()
    }

    class ShouldNotHappened(msg: String?) : RuntimeException(msg)
    private sealed interface CanRetryResult {
        data object Yes : CanRetryResult
        data object No : CanRetryResult
        data object NoAndStopDownloadJob : CanRetryResult
    }
}
