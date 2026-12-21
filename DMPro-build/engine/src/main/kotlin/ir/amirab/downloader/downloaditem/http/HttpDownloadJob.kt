package ir.amirab.downloader.downloaditem.http

import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.connection.HttpDownloaderClient
import ir.amirab.downloader.connection.response.expectSuccess
import ir.amirab.downloader.destination.DownloadDestination
import ir.amirab.downloader.destination.SimpleDownloadDestination
import ir.amirab.downloader.downloaditem.DownloadJob
import ir.amirab.downloader.downloaditem.DownloadJobExtraConfig
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.IDownloadItem
import ir.amirab.downloader.exception.DownloadValidationException
import ir.amirab.downloader.exception.PrepareDestinationFailedException
import ir.amirab.downloader.exception.FileChangedException
import ir.amirab.downloader.exception.ServerResumeSupportChangeException
import ir.amirab.downloader.exception.TooManyErrorException
import ir.amirab.downloader.part.*
import ir.amirab.downloader.utils.*
import ir.amirab.downloader.utils.speedlimiter.SpeedLimiter
import ir.amirab.util.tryLocked
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds


/**
 * alive object that responsible for download a file
 */

class HttpDownloadJob(
    override val downloadItem: HttpDownloadItem,
    downloadManager: DownloadManager,
    val client: HttpDownloaderClient,
) : DownloadJob(
    downloadManager = downloadManager,
) {
    val listDb by downloadManager::dlListDb
    val partListDb by downloadManager::partListDb
    private val parts: MutableList<RangedPart> = mutableListOf()
    private lateinit var destination: SimpleDownloadDestination
    override fun getDestination(): DownloadDestination {
        return destination
    }

    var supportsConcurrent: Boolean? = null
        private set

    var serverLastModified: Long? = null
        private set

    override suspend fun actualBoot() {
        initializeDestination()
        loadPartState()
        supportsConcurrent = when (getParts().size) {
            in 2..Int.MAX_VALUE -> true
            else -> null
        }
        applySpeedLimit()
        downloadedSizeBeforeRetry = getDownloadedSize()
    }

    override fun initializeDestination() {
        val outFile = downloadManager.calculateOutputFile(downloadItem)
        destination = SimpleDownloadDestination(
            file = outFile,
            emptyFileCreator = downloadManager.emptyFileCreator,
            appendExtensionToIncompleteDownloads = downloadManager.settings.appendExtensionToIncompleteDownloads,
            downloadId = id
        )
    }

    private fun setParts(list: List<RangedPart>) {
        this.parts.clear()
        list.forEach {
            if (it.isCompleted) {
                it.statusFlow.update { PartDownloadStatus.Completed }
            }
        }
        this.parts.addAll(list)
    }

    val itemSaveLock = Mutex()
    val partLock = Mutex()
    private suspend fun loadPartState() {
        val rangedParts = partLock.withLock {
            partListDb.getParts(id)
        } as? RangedParts
        setParts(rangedParts?.list.orEmpty())
    }


    // if strict mode is false part downloader going to download data without any validation of content length
    // this is only acceptable when resume is not supported and multiple get requests results multiple result
    @Volatile
    private var strictDownload = true

    fun expectValid(size: Long, parts: List<LongRange>) {
        val parts = parts.sortedBy { it.first }
        require(parts.first().first == 0L)
        require(parts.last().last == size - 1)
        for (i in 1..<parts.size) {
            val a = parts[i - 1]
            val b = parts[i]
            require(a.last + 1 == b.first)
        }
    }

    override suspend fun reset() {
        pause()
        clearPartDownloaderList()
        setParts(emptyList())
        downloadItem.contentLength = IDownloadItem.LENGTH_UNKNOWN
        downloadItem.serverETag = null
        downloadItem.serverLastModifiedHeader = null
        downloadItem.contentEncoding = null
        downloadItem.identityUrl = null
        downloadItem.status = DownloadStatus.Added
        downloadItem.startTime = null
        downloadItem.completeTime = null
        strictDownload = true
        downloadedSizeBeforeRetry = 0 // nothing
        saveState()
        downloadManager.onDownloadItemChange(downloadItem)
    }


    override suspend fun resume() {
        if (isDownloadActive.value) {
            return
        }
        _isDownloadActive.update { true }
        resumeWithNewScope(
            newActiveScope = createAndInitializeDownloadScope(),
            isInFirstResume = true
        )
    }

    fun createAndInitializeDownloadScope(): CoroutineScope {
        val newActiveScope = newScopeBasedOn(scope)
            .also {
                activeDownloadScope = it
            }
        return newActiveScope
    }

    private suspend fun resumeWithNewScope(
        newActiveScope: CoroutineScope,
        isInFirstResume: Boolean,
    ) {

//        println(parts.filter { !it.isCompleted })
        return newActiveScope.launch {
            //boot download item from storage!
            boot()
            // if download item is booted and parts is not empty it means that we resumed that file in some point
            // but we should check if all parts are already downloaded to finish the job before hitting the server unnecessarily!
            if (parts.isNotEmpty() && parts.all { it.isCompleted }) {
                onDownloadFinished()
                return@launch
            }
            onDownloadResuming(isInFirstResume)
            try {
                fetchDownloadInfoAndValidate()
                createPartsIfNotCreated()
                prepareDestination {
                    _status.value = DownloadJobStatus.PreparingFile(it)
                }
                createPartDownloaderList()
//                println("part downloaders created")
                beginDownloadParts()
                startAutoSaver()
                downloadItem.status = DownloadStatus.Downloading
                if (downloadItem.startTime == null) {
                    downloadItem.startTime = System.currentTimeMillis()
                }
                saveState()
                onDownloadResumed()
            } catch (e: Exception) {
                e.printStackIfNOtUsual()
                val shouldStop = when {
                    ExceptionUtils.isNormalCancellation(e) -> true
                    e is DownloadValidationException -> e.isCritical()
                    else -> false
                }
                if (shouldStop) {
                    // this function called from activeDownloadScope
                    // so we change the scope here to prevent cancel this suspend function
                    scope.launch {
                        pause(e)
                    }
                } else {
                    downloadFailedRetryOrPause(
                        e = e,
                        isInFirstResume = isInFirstResume,
                    )
                }
            }
        }.join()
    }


    private suspend fun prepareDestination(
        onProgressUpdate: (Int?) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            destination.outputSize = downloadItem.contentLength
                .takeIf {
                    // reset size if we have a non-strict download (webpage etc.
                    strictDownload
                }
                ?.takeIf {
                    // reset output file if we can't support the file
                    supportsConcurrent != false
                }
                ?: IDownloadItem.LENGTH_UNKNOWN
            // first we try to create the folder
            // maybe the storage wasn't mounted yet, in that case we get an exception here
            // it should be here to prevent resetting the download
            try {
                destination.prepareDestinationFolder()
            } catch (e: Exception) {
                e.throwIfCancelled()
                throw PrepareDestinationFailedException(e)
            }
            if (!destination.isDownloadedPartsIsValid()) {
                //file deleted or something!
                parts.forEach { it.resetCurrent() }
                saveState()
            }
//          thisLogger().info("preparing file")
            try {
                destination.prepareFile(onProgressUpdate)
            } catch (e: Exception) {
                e.throwIfCancelled()
                throw PrepareDestinationFailedException(e)
            }
            val lastModified = serverLastModified.takeIf { downloadManager.settings.useServerLastModifiedTime }
            destination.setLastModified(lastModified)
//            thisLogger().info("file prepared")
        }
    }

    override fun getDownloadedSize(): Long {
        return getParts().sumOf {
            it.howMuchProceed()
        }
//        return partDownloaderList.values.sumOf {
//            it.progressFlow.value.value
//        }
    }


    fun onPreferredConnectionCountChanged() {
        activeDownloadScope?.launch {
            beginDownloadParts()
        }
    }

    override suspend fun changeConfig(
        updater: (IDownloadItem) -> Unit,
        extraConfig: DownloadJobExtraConfig?
    ): IDownloadItem {
        boot()
        val previousItem = downloadItem.copy()
        val newItem = previousItem.copy().apply(updater)
        val previousDestination = downloadManager.calculateOutputFile(previousItem)
        val newDestination = downloadManager.calculateOutputFile(newItem)
        val shouldUpdateDestination = previousDestination != newDestination
        if (shouldUpdateDestination) {
            if (isDownloadActive.value) {
                pause()
            }
            destination.moveOutput(newDestination)
        }
        // if there is no error update the actual download item
        downloadItem.applyFrom(newItem)
        if (shouldUpdateDestination) {
            // destination should be closed for now!
            initializeDestination()
        }
        if (previousItem.preferredConnectionCount != downloadItem.preferredConnectionCount) {
            onPreferredConnectionCountChanged()
        }
        if (previousItem.link != downloadItem.link) {
            onLinkChanged()
        }
        applySpeedLimit()
        extraConfig?.let {
            extraConfigsReceived(it)
        }
        saveDownloadItem()
        return downloadItem
    }

    private fun applySpeedLimit() {
        jobThrottler.bytesPerSecond(bytesPerSecond = downloadItem.speedLimit)
    }

    fun onLinkChanged() {
        scope.launch {
            if (activeDownloadScope?.isActive == true) {
                pause()
                resume()
            }

        }
    }

    fun getRequestedPartitionCount(): Int {
        return downloadItem.preferredConnectionCount
            ?: downloadManager.settings.defaultThreadCount
    }

    private suspend fun createPartsIfNotCreated() {
        if (parts.isNotEmpty()) {
            return
        }
        if (downloadItem.contentLength == IDownloadItem.LENGTH_UNKNOWN) {
            setParts(
                listOf(RangedPart(0, null, 0))
            )
        } else {
            if (supportsConcurrent == true) {
                //split parts
                setParts(
                    splitToRange(
                        minPartSize = downloadManager.settings.minPartSize,
                        maxPartCount = getRequestedPartitionCount().toLong(),
                        size = downloadItem.contentLength,
                    ).map {
                        RangedPart(it.first, it.last)
                    })
            } else {
                setParts(
                    listOf(RangedPart(0, (downloadItem.contentLength - 1).takeIf { it >= 0 }, 0))
                )
            }

        }

//        thisLogger().info("dl_$id parts created $parts")

        saveState()
    }

    private val partSplitLock = Any()
    private val partLoopLock = Mutex()

    //    private val c = AtomicInteger(0)
    private fun beginDownloadParts() {
        if (partLoopLock.isLocked) {
            return
        }
        activeDownloadScope?.launch {
            if (!partLoopLock.tryLock()) {
                return@launch
            }
//            c.incrementAndGet()
            try {
                val activeCount = getPartDownloaderList()
                    .count { it.active }
                val howMuchCreate = getRequestedPartitionCount() - activeCount
                if (howMuchCreate > 0) {
                    val mutableInactivePartDownloaderList = getPartDownloaderList()
                        .filter { !it.active && !it.part.isCompleted }
                        .sortedBy { it.part.from }
                        .toMutableList()
//                    println(mutableInactivePartDownloaderList)

                    fun getPartDownloader(): HttpPartDownloader? {
                        val inactivePart =
                            runCatching { mutableInactivePartDownloaderList.removeAt(0) }.getOrNull()
                        if (inactivePart != null) return inactivePart
                        if (supportsConcurrent == true && downloadManager.settings.dynamicPartCreationMode) {
                            synchronized(partSplitLock) {
                                val candidates = getPartDownloaderList()
                                    .toList()
                                    .filter { it.canBeSplit() }
                                    .sortedByDescending {
                                        it.part.remainingLength
                                    }
                                for (i in candidates) {
                                    val newPart = i.splitPart()
                                    if (newPart != null) {
//                                        println("a part split")
                                        parts.add(newPart)
                                        parts.sortBy { it.from }
                                        return getOrCreatePartDownloader(newPart)
                                    }
                                }
                            }
                        }
                        return null
                    }
                    for (i in 1..howMuchCreate) {
                        val partDownloader = getPartDownloader()
                        if (partDownloader == null) {
//                            println("part downloader is null")
                            break
                        }
                        if (partDownloader.part.isCompleted) {
//                            println("it seems part is downloaded!")
                            continue
                        }
//                        println("got new part downloader ${partDownloader.part}")
                        partDownloader.start()
                    }
                }
                if (howMuchCreate < 0) {
                    partDownloaderList.values
                        .toList()
                        .filter { it.active }
                        .sortedByDescending { it.part.from }
                        .take(-howMuchCreate)
                        .onEach {
                            it.stop()
                        }.onEach {
                            it.join()
                            it.awaitIdle()
                        }
                }
            } catch (e: Exception) {
                throw e
            } finally {
//                println("C:" + c)
                partLoopLock.unlock()
//                c.decrementAndGet()
            }
        }
    }

    private fun onPartHaveToManyError(throwable: Throwable) {
        var paused = false
        if (throwable is DownloadValidationException) {
            if (throwable.isCritical()) {
                //stop the whole job! as we have big problem here
                paused = true
                scope.launch {
                    pause(throwable)
                }
            }
        }
        val allHaveError = partDownloaderList.values
            .filter { it.active }
            .all {
                it.injured()
            }
        if (allHaveError && !paused) {
//            println("all have error!")
            downloadFailedRetryOrPause(
                e = throwable,
                isInFirstResume = false,
            )
        }
    }

    // for this download job only, it has higher priority than download manager settings
    var _maxAllowedRetries: Int? = null
    fun getMaxAllowedRetries(): Int {
        return _maxAllowedRetries ?: downloadManager.settings.maxDownloadRetryCount
    }

    var failedDownloadTries = 0
    val delayForEachRetry = 3_000L
    private var downloadedSizeBeforeRetry = 0L

    private var retryJob: Job? = null

    private val retryLock = Mutex()

    // I have to improve this function to not allow accessing it concurrently
    private fun downloadFailedRetryOrPause(
        e: Throwable,
        isInFirstResume: Boolean,
    ) {
        //moving to the main scope and request to cancel activeDownload scope!
        scope.launch {
            if (isInFirstResume && failedDownloadTries == 0 && shouldRetryIfInitialFailed()) {
                if (ExceptionUtils.isNetworkError(e) || ExceptionUtils.isResponseError(e)) {
                    pause(e)
                    return@launch
                }
            }
            // can't proceed
            if (e is DownloadValidationException && e.isCritical()) {
                pause(e)
                return@launch
            }
            val downloadedSize = getDownloadedSize()
            if (downloadedSize > downloadedSizeBeforeRetry) {
                // download had progress! so we reset it
                failedDownloadTries = 0
            } else {
                failedDownloadTries++
            }
            downloadedSizeBeforeRetry = downloadedSize

            // we always have one try (the initial resume action), after that others are retries!
            val retriedCount = (failedDownloadTries - 1).coerceAtLeast(0)
            if (retriedCount < getMaxAllowedRetries()) {
                retry(isInFirstResume, retryDelayFor(e))
            } else {
                pause(TooManyErrorException(e))
            }
        }
    }

    private fun retryDelayFor(e: Throwable): Long {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is ir.amirab.downloader.exception.ServerThrottledException) {
                return maxOf(delayForEachRetry, cause.retryAfterMs)
            }
            cause = cause.cause
        }
        return delayForEachRetry
    }

    fun retry(isInFirstResume: Boolean, retryAfterMs: Long = 0L) {
        scope.launch {
            val newScopeResult = retryLock.tryLocked {
                val job = async {
                    saveState()
                    cancelDownloadScope()
                    stopAllParts()
                    val waitMs = maxOf(delayForEachRetry, retryAfterMs)
                    _status.update { DownloadJobStatus.Retrying(waitMs) }
                    delay(waitMs.milliseconds)
                    createAndInitializeDownloadScope()
                }
                retryJob = job
                job.await()
            }
            newScopeResult.getOrNull()?.let {
                resumeWithNewScope(it, isInFirstResume)
            }
        }
    }

    fun shouldRetryIfInitialFailed(): Boolean {
        return true
    }


    private fun onPartStatusChanged(
        partDownloader: HttpPartDownloader,
        partStatus: PartDownloadStatus,
    ) {
        when (partStatus) {
            is PartDownloadStatus.Canceled -> {
                destination.onPartCancelled(partDownloader.part)
            }

            PartDownloadStatus.Completed -> {
                destination.onPartCancelled(partDownloader.part)
                if (getParts().all { it.isCompleted }) {
                    onDownloadFinished()
                } else {
                    scope.launch {
                        beginDownloadParts()
                    }
                }
            }

            PartDownloadStatus.ReceivingData -> {}
            PartDownloadStatus.Connecting -> {}
            PartDownloadStatus.IDLE -> {}
        }
    }


    private fun createPartDownloaderList() {
        synchronized(partDownloaderList) {
            parts.forEach {
                getOrCreatePartDownloader(it)
            }
        }
    }

    private fun clearPartDownloaderList() {
        synchronized(partDownloaderList) {
            parts.forEach {
                destroyPartDownloader(it)
            }
        }
    }

    private val jobThrottler = SpeedLimiter()

    private val partDownloaderList = ConcurrentHashMap<Long, HttpPartDownloader>()
    private val listenerJobs: MutableMap<Long, Job> = ConcurrentHashMap<Long, Job>()
    private fun getPartDownloaderList(): List<HttpPartDownloader> {
        synchronized(partDownloaderList) {
            return partDownloaderList.map { it.value }
        }
    }

    private fun getOrCreatePartDownloader(part: RangedPart): HttpPartDownloader {
        synchronized(partDownloaderList) {
            return partDownloaderList.getOrPut(part.from) {
                HttpPartDownloader(
                    credentials = downloadItem,
                    part = part,
                    getDestWriter = {
                        destination.getWriterFor(part)
                    },
                    client = client,
                    speedLimiters = listOf(
                        downloadManager.speedLimiter,
                        jobThrottler,
                    ),
                    strictMode = strictDownload,
                    partSplitLock = partSplitLock,
                    minPartProvider = { downloadManager.settings.minPartSize }
                ).also { partDownloader: HttpPartDownloader ->
                    partDownloader.onTooManyErrors = {
                        onPartHaveToManyError(it)
                    }
                    partDownloader.onThrottled = {
                        val reduced = (getRequestedPartitionCount() / 2).coerceAtLeast(1)
                        if (downloadItem.preferredConnectionCount != reduced) {
                            downloadItem.preferredConnectionCount = reduced
                            onPreferredConnectionCountChanged()
                        }
                    }
                    //we should close that scope after we don't need it anymore!
                    listenerJobs[part.from] = partDownloader.statusFlow.onEach { status ->
                        //TODO probably bug here
                        onPartStatusChanged(partDownloader, status)
                    }.launchIn(scope)
                }
            }
        }
    }

    private fun destroyPartDownloader(part: RangedPart) {
        listenerJobs.remove(part.from)?.cancel()
        partDownloaderList.remove(part.from)
    }

    private fun isDownloadItemIsAWebpage(): Boolean {
        return downloadItem.name.endsWith(".html", true)
    }

    private suspend fun fetchDownloadInfoAndValidate(
    ) {
        val response = client.test(downloadItem).expectSuccess()

        supportsConcurrent?.let { previouslyConcurrentWasSupported ->
            if (previouslyConcurrentWasSupported && !response.resumeSupport) {
                throw ServerResumeSupportChangeException()
            }
        }

        supportsConcurrent = response.resumeSupport
        if (downloadItem.forceSingleStream) {
            supportsConcurrent = false
        }

        if (response.isWebPage) {
            if (isDownloadItemIsAWebpage()) {
                strictDownload = false
                supportsConcurrent = false
                downloadItem.contentLength = IDownloadItem.LENGTH_UNKNOWN
                downloadItem.serverETag = null
                downloadItem.serverLastModifiedHeader = null
                downloadItem.contentEncoding = null
                downloadItem.identityUrl = null
            } else {
                throw FileChangedException.GotAWebPage()
            }
        }

        val remoteSize = response.totalLength?.takeIf { it >= 0L }
        val remoteIdentity = DownloadIdentityValidator.Identity(
            size = remoteSize,
            etag = response.etag,
            lastModified = response.lastModified,
            encoding = response.contentEncoding,
        )
        val savedIdentity = DownloadIdentityValidator.Identity(
            size = downloadItem.contentLength.takeIf { it >= 0L },
            etag = downloadItem.serverETag,
            lastModified = downloadItem.serverLastModifiedHeader,
            encoding = downloadItem.contentEncoding,
        )
        val hasExistingData = getParts().any { it.current > it.from }
        val hasEstablishedIdentity = hasExistingData ||
            downloadItem.contentLength >= 0L ||
            downloadItem.serverETag != null ||
            downloadItem.identityUrl != null

        val identityDecision = if (!hasEstablishedIdentity) {
            DownloadIdentityValidator.Decision.SAFE_RESUME
        } else {
            DownloadIdentityValidator.compare(savedIdentity, remoteIdentity).let { decision ->
                if (decision == DownloadIdentityValidator.Decision.SAFE_RESUME &&
                    !DownloadIdentityValidator.sameResourceLocation(
                        downloadItem.identityUrl,
                        response.requestUrl,
                    )
                ) {
                    DownloadIdentityValidator.Decision.IDENTITY_UNVERIFIED
                } else {
                    decision
                }
            }
        }

        if (hasExistingData && identityDecision != DownloadIdentityValidator.Decision.SAFE_RESUME) {
            when (identityDecision) {
                DownloadIdentityValidator.Decision.SIZE_CHANGED ->
                    throw FileChangedException.LengthChangedException(
                        savedIdentity.size ?: IDownloadItem.LENGTH_UNKNOWN,
                        remoteIdentity.size ?: IDownloadItem.LENGTH_UNKNOWN,
                    )
                DownloadIdentityValidator.Decision.ETAG_CHANGED ->
                    throw FileChangedException.ETagChangedException(
                        savedIdentity.etag.orEmpty(),
                        remoteIdentity.etag.orEmpty(),
                    )
                DownloadIdentityValidator.Decision.ENCODING_CHANGED ->
                    throw FileChangedException.EncodingChangedException(
                        savedIdentity.encoding ?: "identity",
                        remoteIdentity.encoding ?: "identity",
                    )
                else -> throw FileChangedException.IdentityUnverified()
            }
        }

        serverLastModified = runCatching {
            response.lastModified?.let(TimeUtils::convertLastModifiedHeaderToTimestamp)
        }.getOrNull()

        if (identityDecision == DownloadIdentityValidator.Decision.SAFE_RESUME ||
            !hasExistingData
        ) {
            downloadItem.contentLength = remoteSize ?: IDownloadItem.LENGTH_UNKNOWN
            downloadItem.serverETag = remoteIdentity.etag
            downloadItem.serverLastModifiedHeader = remoteIdentity.lastModified
            downloadItem.contentEncoding = remoteIdentity.encoding
            downloadItem.identityUrl =
                DownloadIdentityValidator.resourceLocation(response.requestUrl)
        }

        val expectedTotal = downloadItem.contentLength.takeIf { it >= 0L }
        getParts().forEach { part ->
            when (val result = destination.validateDownloadedPrefix(part, expectedTotal)) {
                ResumeCheckpointValidator.Result.VALID_COMPLETE,
                ResumeCheckpointValidator.Result.VALID_PARTIAL,
                -> Unit
                ResumeCheckpointValidator.Result.EMPTY -> {
                    part.resetCurrent()
                    part.sha256 = null
                    part.checksumLength = null
                }
                ResumeCheckpointValidator.Result.CHECKSUM_FAILED -> {
                    part.resetCurrent()
                    part.sha256 = null
                    part.checksumLength = null
                }
                ResumeCheckpointValidator.Result.VERIFICATION_REQUIRED -> {
                    val verifiedLength = part.checksumLength
                        ?.coerceIn(0L, part.current - part.from)
                        ?: 0L
                    part.current = part.from + verifiedLength
                    if (verifiedLength == 0L) {
                        part.sha256 = null
                        part.checksumLength = null
                    }
                }
                ResumeCheckpointValidator.Result.INVALID_STORAGE,
                ResumeCheckpointValidator.Result.INVALID_BOUNDARY,
                ResumeCheckpointValidator.Result.INVALID_POSITION,
                -> throw ir.amirab.downloader.exception.DownloadIsInUnstableStateException(
                    IllegalStateException(
                        "resume checkpoint rejected for range ${part.from}-${part.to}: $result"
                    )
                )
            }
        }
        saveState()
    }

    suspend fun cancelDownloadScope() {
        activeDownloadScope?.coroutineContext?.job?.cancelAndJoin()
        activeDownloadScope = null
    }

    suspend fun cancelRetry() {
        retryJob?.cancel()
        retryJob = null
    }

    suspend fun stopAllParts() {
        withContext(Dispatchers.IO) {
            partDownloaderList.values.onEach {
                it.stop()
            }.onEach {
                it.join()
                it.awaitIdle()
            }
        }
    }

    override suspend fun pause(throwable: Throwable) {
        boot()
        failedDownloadTries = 0
        cancelRetry()
        cancelDownloadScope()
        stopAllParts()
        onDownloadCanceled(throwable)
    }

    override fun onDownloadFinishedBeforeSave() {
        if (downloadItem.contentLength == IDownloadItem.LENGTH_UNKNOWN) {
            //in case of blind part, update download item length
            if (parts.size == 1) {
                downloadItem.contentLength = parts[0].howMuchProceed()
            }
        }
    }

    override fun validateBeforePublish() {
        val ordered = getParts().sortedBy { it.from }
        require(ordered.isNotEmpty()) { "download has no parts" }
        require(ordered.first().from == 0L) { "download does not start at byte zero" }
        ordered.forEach { part ->
            require(part.from >= 0L) { "part starts before byte zero" }
            require(part.to != null) { "part ${part.from} has no final boundary" }
            val emptyRange = part.from == 0L && part.to == -1L && part.current == 0L
            if (!emptyRange) {
                require(part.to!! >= part.from) { "part ${part.from} has an invalid boundary" }
                require(part.current == part.to!! + 1L) {
                    "part ${part.from} is incomplete at ${part.current}"
                }
            }
        }
        ordered.zipWithNext().forEach { (left, right) ->
            require(left.to!! + 1L == right.from) {
                "download ranges are not continuous at byte ${right.from}"
            }
        }
        ordered.forEach { part ->
            require(destination.isRangeValid(part)) {
                "part ${part.from} failed byte-integrity validation"
            }
        }
        val expected = downloadItem.contentLength.takeIf { it >= 0L }
        if (expected != null) {
            require(ordered.last().to == expected - 1L) {
                "download ranges do not cover the requested file"
            }
        }
        require(ordered.last().to!! + 1L == ordered.sumOf { it.partLength ?: 0L }) {
            "download byte accounting does not match its ranges"
        }
        destination.validateForCompletion(expected)
    }

    @Volatile
    private var lastSavedDownloadItem: HttpDownloadItem? = null

    @Volatile
    private var lastSavedParts: List<RangedPart> = emptyList()

    private suspend fun saveDownloadItem() {
        itemSaveLock.withLock {
            val copy = downloadItem.copy()
            if (lastSavedDownloadItem != downloadItem) {
                listDb.update(downloadItem)
                lastSavedDownloadItem = copy
            }
        }
    }

    private val checkpointLock = Mutex()

    private suspend fun saveParts() {
        val snapshot = partLock.withLock {
            getParts().map { it.copy() }
        }
        checkpointLock.withLock {
            withContext(Dispatchers.IO) {
                destination.flush()
                val verified = snapshot.map { part ->
                    val downloaded = part.current - part.from
                    val shouldVerify = downloaded > 0L && (
                        part.isCompleted ||
                            part.checksumLength == null ||
                            part.checksumLength != downloaded ||
                            downloaded <= 8L * 1024L * 1024L
                        )
                    if (!shouldVerify) {
                        return@map part
                    }
                    val digest = destination.checksumForRange(part.from, downloaded)
                        ?: return@map part
                    part.copy().also {
                        it.sha256 = digest
                        it.checksumLength = downloaded
                    }
                }
                if (lastSavedParts != verified) {
                    partListDb.setParts(id, RangedParts(verified))
                    lastSavedParts = verified
                }
            }
        }
    }

    override suspend fun actualSaveState() {
        saveDownloadItem()
        saveParts()
    }

    override suspend fun actualRestoreState() {
        clearPartDownloaderList()
        val restored = if (lastSavedParts.isNotEmpty()) {
            lastSavedParts
        } else {
            (partListDb.getParts(id) as? RangedParts)?.list.orEmpty()
        }
        setParts(restored.map { it.copy() })
    }

    fun getParts(): List<RangedPart> {
        //Make a copy because of CMException
        return parts.toList()
    }

    override fun reloadSettings() {
        onPreferredConnectionCountChanged()
    }

    override suspend fun extraConfigsReceived(config: DownloadJobExtraConfig) {
        // we don't have extra configs
    }
}
