package ir.amirab.downloader.destination

import ir.amirab.downloader.part.DownloadPart
import ir.amirab.downloader.part.ChecksummedPart
import ir.amirab.downloader.utils.FileChecksums
import ir.amirab.downloader.part.MediaSegment
import ir.amirab.downloader.utils.calcPercent
import okhttp3.internal.closeQuietly
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import ir.amirab.util.tryAtomicMove
import java.io.File

class SegmentedDownloadDestination(
    // a directory unique for this item!
    val tempDirectory: File,
    val getFileName: (DownloadPart) -> String,
    val getAllParts: () -> List<DownloadPart>,
    val appendMode: Boolean,
    outputFile: File,
) : DownloadDestination(outputFile) {
    private fun getFileOfPart(downloadPart: DownloadPart): File {
        val id = downloadPart.getID()
        return tempDirectory.resolve("$id")
    }

    override fun getWriterFor(part: DownloadPart): DestWriter {
        tempDirectory.mkdirs()
        val tFile = getFileOfPart(part)
        val writer = FileSystem.SYSTEM.openReadWrite(tFile.toOkioPath(), mustCreate = false, mustExist = false)
            .let { ABDMFileHandle(it, tFile) }
        val newSize = if (appendMode) {
            writer.size()
        } else {
            // part starts from the beginning
            0
        }
        writer.resize(newSize)
        val destWriter = DestWriter(
            id = part.getID(),
            file = tFile,
            seekPos = newSize,
            writer = writer,
        )
        synchronized(this) {
            fileParts.add(destWriter)
        }
        return destWriter
    }

    override fun onPartCancelled(part: DownloadPart) {
        super.onPartCancelled(part)
        val id = part.getID()
        synchronized(this) {
            fileParts
                .find { it.id == id }
                ?.writer
                ?.closeQuietly()
        }
    }


    override fun canGetFileWriter(): Boolean {
        return true
    }

    override suspend fun prepareFile(onProgressUpdate: (Int?) -> Unit) {

    }

    override suspend fun isDownloadedPartsIsValid(): Boolean {
        return tempDirectory.exists() && getAllParts().all { isDownloadPartValid(it) }
    }

    fun isDownloadPartValid(part: DownloadPart): Boolean {
        val file = getFileOfPart(part)
        if (!file.exists() || file.length() <= 0L) return false
        val expected = (part as? MediaSegment)?.length
        if (expected != null && file.length() != expected) return false
        val checksummed = part as? ChecksummedPart ?: return false
        val expectedLength = checksummed.checksumLength
        val expectedDigest = checksummed.sha256
        if (expectedLength == null || expectedDigest == null || expectedLength != file.length()) {
            return false
        }
        val digest = FileChecksums.sha256(file, 0L, file.length()) ?: return false
        return expectedDigest == digest
    }

    fun validatePartsForCompletion() {
        val parts = getAllParts()
        require(parts.isNotEmpty()) { "stream has no segments" }
        parts.sortedBy { it.getID() }.forEach { part ->
            require(part.isCompleted) { "segment ${part.getID()} is not complete" }
            require(isDownloadPartValid(part)) {
                "segment ${part.getID()} is missing or has the wrong byte length"
            }
        }
    }

    override fun cleanUpJunkFiles() {
        runCatching {
            FileSystem.SYSTEM.deleteRecursively(tempDirectory.toOkioPath())
        }
    }

    override fun onAllPartsCompleted(onProgressUpdate: (Int?) -> Unit) {
        assemble(
            getAllParts()
                .sortedBy { it.getID() }
                .map { tempDirectory.resolve(getFileName(it)) },
            outputFile,
            onProgressUpdate
        )
        super.onAllPartsCompleted(onProgressUpdate)
    }

    fun assemble(
        sources: List<File>,
        destination: File,
        onProgress: (Int) -> Unit
    ) {
        DownloadDestination.prepareDestinationFolder(outputFile)
        require(sources.isNotEmpty()) { "no stream segments to assemble" }
        sources.forEach { source ->
            require(source.exists() && source.length() > 0L) {
                "stream segment is missing or empty: ${source.name}"
            }
        }
        val totalLength = sources.sumOf { it.length() }
        var totalWritten = 0L
        val buffer = ByteArray(256 * 1024) // SpeedPass2 S8: was DEFAULT_BUFFER_SIZE (8KB)
        var percent = 0
        val staging = File(destination.parentFile, destination.name + ".dmpro-part")
        try {
            staging.outputStream().use { dst ->
                sources.forEach { sourceFile ->
                    sourceFile.inputStream().use { src ->
                        onProgress(percent)
                        while (true) {
                            val len = src.read(buffer)
                            if (len == -1) break
                            dst.write(buffer, 0, len)
                            totalWritten += len

                            val newPercent = calcPercent(totalWritten, totalLength)
                            if (newPercent != percent) {
                                onProgress(newPercent)
                                percent = newPercent
                            }
                        }
                    }
                }
            }
            require(totalWritten == totalLength) {
                "assembled $totalWritten bytes, expected $totalLength"
            }
            destination.delete()
            staging.tryAtomicMove(destination)
        } catch (t: Throwable) {
            staging.delete()
            throw t
        }
        onProgress(100)
    }

    override fun flush() {
        synchronized(this) {
            fileParts.forEach {
                it.writer.syncOrThrowIfRuined()
            }
        }
    }
}
