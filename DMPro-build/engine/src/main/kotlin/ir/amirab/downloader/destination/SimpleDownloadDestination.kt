package ir.amirab.downloader.destination

import ir.amirab.downloader.anntation.HeavyCall
import ir.amirab.downloader.part.DownloadPart
import ir.amirab.downloader.part.RangedPart
import ir.amirab.downloader.part.ChecksummedPart
import ir.amirab.downloader.utils.FileChecksums
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.util.tryAtomicMove
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import ir.amirab.downloader.utils.ResumeCheckpointValidator

class SimpleDownloadDestination(
    file: File,
    val appendExtensionToIncompleteDownloads: Boolean,
    val downloadId: Long,
    private val emptyFileCreator: EmptyFileCreator,
) : DownloadDestination(
    outputFile = file,
) {
    // this is only used when appendExtensionToIncompleteDownloads is true
    val incompleteFile by lazy {
        IncompleteFileUtil.addIncompleteIndicator(outputFile, downloadId)
    }

    private val fileToWrite: File = if (appendExtensionToIncompleteDownloads) {
        incompleteFile
    } else {
        outputFile
    }

    private var _fileHandle: ABDMFileHandle? = null
    private val fileHandle: ABDMFileHandle
        get() {
            synchronized(this) {
                if (_fileHandle == null) {
                    return initFileHandle()
                }
            }
            return _fileHandle!!
        }

    private fun initFileHandle(): ABDMFileHandle {
        // let's open a file for writing to it!
        // it will be removed when all parts are cancelled so this method
        // maybe called multiple times
        val handle = FileSystem.SYSTEM.openReadWrite(fileToWrite.toOkioPath())
            .let { ABDMFileHandle(it, fileToWrite) }
        _fileHandle = handle
        return handle
    }

    private fun removeFileHandle() {
        //close and release handle to unlock the file
        synchronized(this) {
            _fileHandle?.close()
            _fileHandle = null
        }
    }

    override fun onAllFilePartsRemoved() {
        super.onAllFilePartsRemoved()
//        println("release handle")
        removeFileHandle()
    }

    override fun onAllPartsCompleted(onProgressUpdate: (Int?) -> Unit) {
        if (appendExtensionToIncompleteDownloads) {
            // this function maybe called at some point that we may not even start download yet.
            // for example when the download has already completed, the DownloadJob will call this function! so we should do nothing.
            val incompleteFile = incompleteFile
            if (!incompleteFile.exists()) {
                return
            }
            val completeFile = outputFile
            // delete old file if exists to override with new one!
            if (completeFile.exists()) {
                completeFile.delete()
            }
            try {
                incompleteFile.tryAtomicMove(completeFile)
            } catch (e: Exception) {
                // prevent remove the part file if it can't be moved by us!
                throw IllegalStateException(
                    "failed to move .part file to the actual output file! ${e.localizedMessage}",
                    e
                )
            }
        }
        // clean up junk files called in the super class
        super.onAllPartsCompleted(onProgressUpdate)
    }

    var outputSize: Long = -1
    override fun getWriterFor(
        part: DownloadPart,
    ): DestWriter {
        if (!canGetFileWriter()) {
            throw IllegalStateException("First check then ask for...")
        }
        val outFile = fileToWrite
        val returned = returnIfAlreadyHaveWriter(part.getID())
        returned?.let { return it }
        val writer = DestWriter(
            part.getID(),
            outFile,
            part.current,
            fileHandle,
        )
        synchronized(this) {
            fileParts.add(writer)
        }
        return writer
    }

    override fun flush() {
        _fileHandle?.syncOrThrowIfRuined()
    }

    fun checksumForRange(start: Long, length: Long): String? {
        return FileChecksums.sha256(fileToWrite, start, length)
    }

    fun prepareDestinationFolder() {
        DownloadDestination.prepareDestinationFolder(fileToWrite)
    }

    @HeavyCall
    override suspend fun prepareFile(onProgressUpdate: (Int?) -> Unit) {
//        println("preparing file ")
//        println("file info path=$outputFile size=${outputFile.runCatching { length() }.getOrNull()}")
        val incompleteFile = fileToWrite
        prepareDestinationFolder()
        emptyFileCreator
            .prepareFile(incompleteFile, outputSize, onProgressUpdate)
    }

    /**
     * restart download if file was deleted by user!
     * this function will be called when the download is resumed, and it's not completed yet.
     */
    override suspend fun isDownloadedPartsIsValid(): Boolean {
        // File length is only a storage sanity check. Sparse/preallocated files
        // can have the expected length while containing missing byte ranges.
        return fileToWrite.isFile
    }

    fun validateDownloadedPrefix(
        part: RangedPart,
        expectedTotal: Long? = null,
    ): ResumeCheckpointValidator.Result {
        val downloaded = part.current - part.from
        if (downloaded < 0L) {
            return ResumeCheckpointValidator.Result.INVALID_POSITION
        }
        if (part.to != null && part.current > part.to!! + 1L) {
            return ResumeCheckpointValidator.Result.INVALID_POSITION
        }
        val checkpoint = ResumeCheckpointValidator.Checkpoint(
            start = part.from,
            endInclusive = part.to,
            nextByte = part.current,
        )
        if (downloaded == 0L && part.to == part.from - 1L) {
            val target = fileToWrite
            if (!target.isFile) {
                return ResumeCheckpointValidator.Result.INVALID_STORAGE
            }
            val digest = FileChecksums.sha256(target, part.from, 0L)
                ?: return ResumeCheckpointValidator.Result.INVALID_STORAGE
            val checksummed = part as? ChecksummedPart
            return if (checksummed?.sha256 == digest && checksummed.checksumLength == 0L) {
                ResumeCheckpointValidator.Result.VALID_COMPLETE
            } else {
                ResumeCheckpointValidator.Result.VERIFICATION_REQUIRED
            }
        }
        if (downloaded == 0L) {
            return ResumeCheckpointValidator.validate(
                checkpoint = checkpoint,
                durableRangeVerified = false,
                checksumValid = null,
                expectedTotal = expectedTotal,
            )
        }
        val target = fileToWrite
        if (!target.isFile || target.length() < part.current) {
            return ResumeCheckpointValidator.Result.INVALID_STORAGE
        }
        val checksummed = part as? ChecksummedPart
            ?: return ResumeCheckpointValidator.Result.VERIFICATION_REQUIRED
        val expectedLength = checksummed.checksumLength
        val expectedDigest = checksummed.sha256
        if (expectedLength == null || expectedDigest == null || expectedLength != downloaded) {
            return ResumeCheckpointValidator.Result.VERIFICATION_REQUIRED
        }
        val digest = FileChecksums.sha256(target, part.from, downloaded)
            ?: return ResumeCheckpointValidator.Result.INVALID_STORAGE
        return ResumeCheckpointValidator.validate(
            checkpoint = checkpoint,
            durableRangeVerified = true,
            checksumValid = digest == expectedDigest,
            expectedTotal = expectedTotal,
        )
    }

    fun isRangeValid(part: RangedPart): Boolean {
        return part.to != null &&
            validateDownloadedPrefix(part, outputSize.takeIf { it >= 0L }) ==
            ResumeCheckpointValidator.Result.VALID_COMPLETE
    }

    fun validateForCompletion(expectedSize: Long?) {
        val targetFile = fileToWrite
        require(targetFile.exists()) { "output file is missing" }
        require(expectedSize == 0L || targetFile.length() > 0L) { "output file is empty" }
        if (expectedSize != null && expectedSize >= 0L) {
            require(targetFile.length() == expectedSize) {
                "output has ${targetFile.length()} bytes, expected $expectedSize"
            }
        }
    }

    override fun canGetFileWriter(): Boolean {
        return true
    }

    override fun updateLastModified() {
        runCatching {
            requestedToChangeLastModified?.let {
                fileToWrite.setLastModified(it)
            }
        }
    }

    override fun moveOutput(to: File) {
        if (appendExtensionToIncompleteDownloads) {
            val incompleteFile = incompleteFile
            if (incompleteFile.exists()) {
                try {
                    incompleteFile.tryAtomicMove(IncompleteFileUtil.addIncompleteIndicator(to, downloadId))
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "Failed to move .part file to the new destination: ${e.localizedMessage}",
                        e,
                    )
                }
            }
        }
        super.moveOutput(to)
    }

    override fun cleanUpJunkFiles() {
        // remove incomplete file if exists
        val incompleteFile = incompleteFile
        if (incompleteFile.exists()) {
            incompleteFile.delete()
        }
    }
}
