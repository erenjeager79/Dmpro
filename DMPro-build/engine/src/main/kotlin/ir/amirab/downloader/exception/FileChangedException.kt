package ir.amirab.downloader.exception


sealed class FileChangedException(msg: String) : DownloadValidationException(msg) {
    override fun isCritical(): Boolean {
        // download must stop immediately
        return true
    }

    class LengthChangedException(
        val lastContentLength: Long,
        val newContentLength: Long
    ) : FileChangedException(
        "File size changed since last download! last time was $lastContentLength now it's $newContentLength"
    )

    class ETagChangedException(
        val oldETag: String,
        val newETag: String
    ) : FileChangedException(
        "File content changed since last download! last time was $oldETag now it's $newETag"
    )

    class GotAWebPage : FileChangedException(
        "link is a webpage"
    )

    class IdentityUnverified : FileChangedException(
        "download identity could not be verified for safe resume"
    )

    class ResumeRejected(val statusCode: Int) : FileChangedException(
        "server rejected safe resume with HTTP $statusCode"
    )

    class EncodingChangedException(
        val oldEncoding: String,
        val newEncoding: String,
    ) : FileChangedException(
        "content encoding changed since last download: $oldEncoding -> $newEncoding"
    )
}
