package ir.amirab.downloader.exception

class MediaValidationException(
    message: String,
    cause: Throwable? = null,
) : DownloadValidationException(message, cause) {
    override fun isCritical(): Boolean = false
}
