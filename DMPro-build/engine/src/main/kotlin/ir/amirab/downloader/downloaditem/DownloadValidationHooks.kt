package ir.amirab.downloader.downloaditem

import java.io.File

object DownloadValidationHooks {
    @Volatile
    var validator: (suspend (Long, File, IDownloadItem) -> Unit)? = null
}
