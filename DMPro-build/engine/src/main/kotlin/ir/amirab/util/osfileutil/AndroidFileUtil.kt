package ir.amirab.util.osfileutil

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/** App context holder — set once from the app (replaces Koin injection). */
object AndroidContextHolder {
    @Volatile
    lateinit var appContext: Context
}

class AndroidFileUtil : FileUtilsBase() {
    val context: Context get() = AndroidContextHolder.appContext

    override fun openFileInternal(file: File): Boolean {
        val mimeType = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.onFailure {
            it.printStackTrace()
        }.getOrElse { false }
    }

    override fun openWithFileInternal(file: File): Boolean {
        val mimeType = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooserIntent = Intent.createChooser(viewIntent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooserIntent)
            true
        }.onFailure {
            it.printStackTrace()
        }.getOrElse { false }
    }

    override fun openFolderOfFileInternal(file: File): Boolean =
        file.parentFile?.let { openFolderInternal(it) } ?: false

    override fun openFolderInternal(folder: File): Boolean =
        throw UnsupportedOperationException("Android doesn't support open folder")

    override fun isRemovableStorage(path: String): Boolean = false
}
