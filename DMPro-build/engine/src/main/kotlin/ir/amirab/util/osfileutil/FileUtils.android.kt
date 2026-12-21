package ir.amirab.util.osfileutil

fun getPlatformFileUtil(): FileUtils {
    return AndroidFileUtil()
}
