package ir.amirab.downloader.exception

import java.io.IOException

class ServerThrottledException(
    val statusCode: Int,
    val retryAfterMs: Long,
    message: String,
) : IOException(message)
