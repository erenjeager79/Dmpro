package ir.amirab.downloader.part

interface ChecksummedPart {
    var sha256: String?
    var checksumLength: Long?
}
