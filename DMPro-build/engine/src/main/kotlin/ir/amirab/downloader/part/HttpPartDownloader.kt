package ir.amirab.downloader.part

import ir.amirab.downloader.connection.HttpDownloaderClient
import ir.amirab.downloader.connection.Connection
import ir.amirab.downloader.connection.response.HttpResponseInfo
import ir.amirab.downloader.exception.FileChangedException
import ir.amirab.downloader.exception.ServerThrottledException
import ir.amirab.downloader.exception.UnSuccessfulResponseException
import ir.amirab.downloader.utils.ResumeResponsePolicy
import ir.amirab.downloader.destination.DestWriter
import ir.amirab.downloader.downloaditem.http.IHttpDownloadCredentials
import ir.amirab.downloader.exception.ServerPartIsNotTheSameAsWeExpectException
import ir.amirab.downloader.utils.speedlimiter.SpeedLimiter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import okio.*


/**
 * @param strictMode
 *  `false` - this is not the purpose of its app, so we don't strict here
 *
 *  download part without checking for length validation
 *  this is where we want to only copy data arrived from server
 *  for example, a web page link that maybe get us different response length
 *  we only need to download it no matter what is inside
 *
 *  `true` - main purpose of this class
 *
 *  validate download size before trying to write to the filesystem
 */
class HttpPartDownloader(
    val credentials: IHttpDownloadCredentials,
    getDestWriter: () -> DestWriter,
    part: RangedPart,
    val client: HttpDownloaderClient,
    val speedLimiters: List<SpeedLimiter>,
    val strictMode: Boolean,
    partSplitLock: Any,
    minPartProvider: MinPartSizeProvider,
) : PartDownloader<RangedPart>(
    part = part,
    getDestWriter = getDestWriter
) {


    private suspend fun establishConnection(
        from: Long,
        to: Long?,
    ): Connection<HttpResponseInfo> {
        val connect = client.connect(credentials, from, to)
        val source = speedLimiters.fold<SpeedLimiter, Source>(connect.source) { acc, speedLimiter ->
            speedLimiter.source(acc)
        }
        return connect.copy(
            source = source
        )
    }

    override fun onFinish() {
        synchronized(partSplitSupport) {
            if (part.isBlind) {
                part.setBlindAsCompleted()
            }
        }
        super.onFinish()
    }

    var onThrottled: ((Long) -> Unit)? = null

    private val partSplitSupport = PartSplitSupport(
        part = part,
        partEndLock = partSplitLock,
        minPartSizeProvider = minPartProvider,
    )

    //this method is invoked only in one thread for every instance
    override fun howMuchCanRead(maxAllowed: Long): Long {
        return partSplitSupport.howMuchCanRead(
            expandToBufferSize = maxAllowed,
            tryToExtendSafeZone = true
        )
    }

    fun canBeSplit(): Boolean {
        return partSplitSupport.canSplit()
    }

    override suspend fun connectAndVerify(): Connection<HttpResponseInfo> {
        val partCopy = part.copy()
        val requestedStart = partCopy.current
        val conn = establishConnection(requestedStart, partCopy.to)
        if (stop || !currentCoroutineContext().isActive) {
            conn.close()
            throw CancellationException()
        }

        val response = conn.responseInfo
        val contentLength = conn.contentLength.let {
            if (it == -1L) null else it
        }
        val freshFullResponse = response.statusCode == 200 &&
            requestedStart == partCopy.from &&
            partCopy.current == partCopy.from &&
            (partCopy.to == null || contentLength == partCopy.remainingLength)

        if (!freshFullResponse) {
            when (ResumeResponsePolicy.evaluate(response.statusCode)) {
                ResumeResponsePolicy.Action.VALIDATE_RANGE -> Unit
                ResumeResponsePolicy.Action.REVALIDATE_RESOURCE -> {
                    conn.close()
                    throw FileChangedException.ResumeRejected(response.statusCode)
                }
                ResumeResponsePolicy.Action.REFRESH_AUTHORIZED_URL -> {
                    conn.close()
                    throw UnSuccessfulResponseException(
                        response.statusCode,
                        "authorized download link expired; refresh required",
                    )
                }
                ResumeResponsePolicy.Action.RESOURCE_UNAVAILABLE -> {
                    conn.close()
                    throw UnSuccessfulResponseException(
                        response.statusCode,
                        "download resource is no longer available",
                    )
                }
                ResumeResponsePolicy.Action.WAIT_AND_RETRY -> {
                    val retryAfterMs = parseRetryAfterMs(
                        response.responseHeaders["retry-after"]
                    )
                    conn.close()
                    throw ServerThrottledException(
                        statusCode = response.statusCode,
                        retryAfterMs = retryAfterMs,
                        message = "server throttled the download; retry after ${retryAfterMs}ms",
                    )
                }
                ResumeResponsePolicy.Action.RETRY_WITH_BACKOFF,
                ResumeResponsePolicy.Action.STOP_WITH_ERROR,
                -> {
                    val message = response.message
                    conn.close()
                    throw UnSuccessfulResponseException(response.statusCode, message)
                }
            }
        }

        if (response.statusCode == 200 && requestedStart > 0L && !freshFullResponse) {
            conn.close()
            throw FileChangedException.ResumeRejected(response.statusCode)
        }
        if (response.statusCode == 206) {
            val responseStart = response.contentRange?.range?.first
            if (responseStart != requestedStart) {
                conn.close()
                throw ServerPartIsNotTheSameAsWeExpectException(
                    start = requestedStart,
                    end = partCopy.to,
                    expectedLength = partCopy.remainingLength,
                    actualLength = contentLength,
                )
            }
        }

        if (partCopy.to == null) {
            if (partCopy.current != partCopy.from) {
                val honorsRange = response.isPartial &&
                    response.contentRange?.range?.first == partCopy.current
                if (!honorsRange) {
                    conn.close()
                    throw ServerPartIsNotTheSameAsWeExpectException(
                        start = partCopy.current,
                        end = partCopy.to,
                        expectedLength = null,
                        actualLength = contentLength,
                    )
                }
            }
        } else if (contentLength != null && contentLength > partCopy.remainingLength!!) {
            conn.close()
            throw ServerPartIsNotTheSameAsWeExpectException(
                start = partCopy.current,
                end = partCopy.to,
                expectedLength = partCopy.remainingLength,
                actualLength = contentLength,
            )
        }
        return conn
    }

    private fun parseRetryAfterMs(value: String?): Long {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return 30_000L
        raw.toLongOrNull()?.let { return (it * 1000L).coerceAtLeast(1_000L) }
        return runCatching {
            val date = java.time.ZonedDateTime.parse(raw)
            val delta = java.time.Duration.between(java.time.ZonedDateTime.now(), date).toMillis()
            delta.coerceIn(1_000L, 300_000L)
        }.getOrDefault(30_000L)
    }

    //should be sync with part split lock
    fun splitPart(): RangedPart? {
        return partSplitSupport.splitPart()
    }

}
