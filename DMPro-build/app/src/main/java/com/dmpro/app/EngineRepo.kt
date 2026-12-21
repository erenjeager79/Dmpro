package com.dmpro.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.DownloadManagerEvents
import ir.amirab.downloader.DownloaderRegistry
import ir.amirab.downloader.NewDownloadItemProps
import ir.amirab.downloader.connection.OkHttpHttpDownloaderClient
import ir.amirab.downloader.connection.UserAgentProvider
import ir.amirab.downloader.connection.proxy.AutoConfigurableProxyProvider
import ir.amirab.downloader.connection.proxy.ProxyStrategy
import ir.amirab.downloader.connection.proxy.ProxyStrategyProvider
import ir.amirab.downloader.connection.proxy.SystemProxySelectorProvider
import ir.amirab.downloader.db.DownloadListFileStorage
import ir.amirab.downloader.db.PartListFileStorage
import ir.amirab.downloader.db.TransactionalFileSaver
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.EmptyContext
import ir.amirab.downloader.downloaditem.IDownloadCredentials
import ir.amirab.downloader.downloaditem.DownloadValidationHooks
import ir.amirab.downloader.downloaditem.IDownloadItem
import ir.amirab.downloader.downloaditem.http.HttpDownloadCredentials
import ir.amirab.downloader.downloaditem.hls.HLSDownloadItem
import ir.amirab.downloader.downloaditem.http.HttpDownloadItem
import ir.amirab.downloader.exception.MediaValidationException
import ir.amirab.downloader.downloaditem.http.HttpDownloader
import ir.amirab.downloader.part.RangedPart
import ir.amirab.downloader.part.RangedParts
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.downloader.utils.IDiskStat
import ir.amirab.downloader.utils.OnDuplicateStrategy
import ir.amirab.util.FileNameValidator
import ir.amirab.util.osfileutil.AndroidContextHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.modules.polymorphic
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.net.ProxySelector
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Wires the ABDM download engine (vendored into :engine) into DMPro.
 * Connection count policy lives ONLY in [AdaptiveScheduler] + user override.
 */
object EngineRepo {
    private var initialized = false
    private lateinit var appContext: Context

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var manager: DownloadManager
        private set
    lateinit var dlDb: DownloadListFileStorage
        private set
    lateinit var partDb: CachedPartDb
        private set

    lateinit var targetDir: File
        private set

    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    data class ErrInfo(val msg: String, val restartable: Boolean)

    private val errors = ConcurrentHashMap<Long, ErrInfo>()
    private val lastAutoRestart = ConcurrentHashMap<String, Long>()
    private val retryAttempts = ConcurrentHashMap<Long, Int>()
    private val retryStatuses = ConcurrentHashMap<Long, String>()
    private val nreLaunchers = ConcurrentHashMap<Long, () -> Unit>()
    private val refreshProviders =
        ConcurrentHashMap<Long, suspend () -> RefreshedDownload?>()
    private val refreshAttempts = ConcurrentHashMap<Long, Int>()
    private val restartBackups = ConcurrentHashMap<Long, RestartBackup>()
    private val restartInProgress = ConcurrentHashMap.newKeySet<Long>()

    private data class RestartBackup(
        val item: IDownloadItem,
        val parts: List<RangedPart>,
        val file: File?,
    )

    data class RefreshedDownload(
        val url: String,
        val headers: Map<String, String>? = null,
        val userAgent: String? = null,
        val downloadPage: String? = null,
    )

    data class RequestConfig(
        val headers: Map<String, String>?,
        val userAgent: String?,
        val downloadPage: String?,
    )

    val usingPublicDir: Boolean
        get() = initialized && targetDir == Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        AndroidContextHolder.appContext = appContext
        DashMerge.init(appContext)
        DownloadValidationHooks.validator = { id, file, item ->
            MediaIntegrity.validateOrThrow(appContext, id, file, item.name)
        }

        val metaDir = File(appContext.filesDir, "dlmeta").apply { mkdirs() }
        val workDir = File(appContext.filesDir, "dlwork").apply { mkdirs() }
        targetDir = resolveTargetDir()

        val registry = DownloaderRegistry()
        val json = Json {
            encodeDefaults = true
            prettyPrint = true
            ignoreUnknownKeys = true
            serializersModule = SerializersModule {
                polymorphic(IDownloadItem::class) {
                    subclass(HttpDownloadItem::class, HttpDownloadItem.serializer())
                    subclass(HLSDownloadItem::class, HLSDownloadItem.serializer())
                    defaultDeserializer { HttpDownloadItem.serializer() }
                }
                polymorphic(IDownloadCredentials::class) {
                    subclass(HttpDownloadCredentials::class, HttpDownloadCredentials.serializer())
                    subclass(HLSDownloadItem::class, HLSDownloadItem.serializer())
                    defaultDeserializer { HttpDownloadCredentials.serializer() }
                }
            }
        }
        val saver = TransactionalFileSaver(json)
        dlDb = DownloadListFileStorage(File(metaDir, "downloads").apply { mkdirs() }, saver)
        partDb = CachedPartDb(PartListFileStorage(File(metaDir, "parts").apply { mkdirs() }, saver))

        val settings = ir.amirab.downloader.DownloadSettings().apply {
            defaultThreadCount = 8 // SpeedPass2 S1: fallback when no preferred count is set (was 4)
        }

        // OkHttp default maxRequestsPerHost is 5 — it would silently cap parallel
        // connections. Raise it deliberately. Allow HTTP/2 negotiation first and
        // fall back to HTTP/1.1 for servers that do not support it; the response
        // metadata records the negotiated protocol for diagnostics.
        val okHttp = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, TimeUnit.SECONDS) // SpeedPass2 S4: fail dead connections fast (was 30)
            .readTimeout(30, TimeUnit.SECONDS) // SpeedPass2 S4: was 60 — a stalled part held its slot for a minute
            .writeTimeout(30, TimeUnit.SECONDS) // SpeedPass2 S4: was 60
            .retryOnConnectionFailure(true)
            .dispatcher(Dispatcher().apply {
                maxRequests = 256
                maxRequestsPerHost = 256
            })
            .connectionPool(okhttp3.ConnectionPool(128, 5, TimeUnit.MINUTES)) // SpeedPass2 S4: was 64
            .build()

        val client = OkHttpHttpDownloaderClient(
            okHttp,
            object : UserAgentProvider {
                // Browser-like UA: several CDNs (Google video delivery, WeTransfer
                // among them) reject unknown user agents with 403/HTML pages.
                override fun getUserAgent(): String? = BROWSER_UA
            },
            object : ProxyStrategyProvider {
                override fun getProxyStrategyFor(url: String): ProxyStrategy = ProxyStrategy.Direct
            },
            object : SystemProxySelectorProvider {
                override fun getSystemProxySelector(): ProxySelector? = null
            },
            AutoConfigurableProxyProvider.NoOp(),
        )

        val emptyFileCreator = EmptyFileCreator(
            diskStat = object : IDiskStat {
                override fun getRemainingSpace(path: File): Long = runCatching {
                    StatFs(path.absolutePath).availableBytes
                }.getOrDefault(Long.MAX_VALUE)
            },
            useSparseFile = { settings.useSparseFileAllocation },
        )

        registry.add(HttpDownloader(lazy { client }))
        registry.add(ir.amirab.downloader.downloaditem.hls.HLSDownloader(lazy { client }))

        manager = DownloadManager(
            dlListDb = dlDb,
            partListDb = partDb,
            settings = settings,
            emptyFileCreator = emptyFileCreator,
            downloaderRegistry = registry,
            downloadDataFolder = workDir,
        )
        scope.launch { manager.boot() }
        AdaptiveScheduler.init(appContext)
        StreamJobRegistry.install(appContext)
        DownloadQueue.install(scope, appContext)
        // Honest diagnostics + self-healing: surface the engine's real failure
        // reason, and when a server refuses resume mid-download, restart the
        // download from zero instead of leaving a dead row.
        scope.launch {
            manager.listOfJobsEvents.collect { ev ->
                when (ev) {
                    is DownloadManagerEvents.OnJobCanceled -> {
                        if (ev.downloadItem.status == DownloadStatus.Error) {
                            var msg = (ev.e.message ?: ev.e.javaClass.simpleName)
                                .replace('\n', ' ').take(140)
                            // friendly message for the "you pasted a webpage" class
                            var e0: Throwable? = ev.e
                            while (e0 != null) {
                                if (e0 is ir.amirab.downloader.exception.FileChangedException.GotAWebPage) {
                                    msg = "this link is a webpage, not a file (need the direct download link)"
                                    break
                                }
                                e0 = e0.cause
                            }
                            val id = ev.downloadItem.id
                            val restartable = isRestartableError(ev.e)
                            errors[id] = ErrInfo(msg, restartable)
                            if (isExpiredError(ev.e) && refreshProviders.containsKey(id)) {
                                launch {
                                    if (!refreshExpired(id)) {
                                        errors[id] = ErrInfo(
                                            "stream link expired and refresh failed - reopen the page and tap Media again",
                                            true,
                                        )
                                    }
                                }
                            } else if (restartable) {
                                val link = ev.downloadItem.link
                                launch {
                                    val bytes = downloadedBytes(id)
                                    if (bytes > 0 && tryMarkAutoRestart(link)) {
                                        runCatching {
                                            restartFromZero(id)
                                            notifyUser("Server refused resume — restarting from zero")
                                        }
                                    }
                                }
                            } else if (isAutoRetryable(ev.e)) {
                                // item 11: transient failure → shared RetryPolicy backoff
                                val id = ev.downloadItem.id
                                val n = (retryAttempts[id] ?: 0) + 1
                                if (n <= ir.amirab.downloader.utils.RetryPolicy.MAX_JOB_RETRIES) {
                                    retryAttempts[id] = n
                                    val retryDelay = ir.amirab.downloader.utils.RetryPolicy.jobDelay(n)
                                    retryStatuses[id] = "Retry $n/${ir.amirab.downloader.utils.RetryPolicy.MAX_JOB_RETRIES} in ${retryDelay / 1000}s"
                                    retryNotice(n, ev.downloadItem.name, errors[id]?.msg ?: ev.e.message ?: ev.e.javaClass.simpleName)
                                    launch {
                                        delay(retryDelay)
                                        val item = dlDb.getById(id)
                                        if (item != null && item.status == DownloadStatus.Error) {
                                            val cause = errors[id]?.msg
                                                ?: ev.e.message ?: ev.e.javaClass.simpleName
                                            errors.remove(id)
                                            retryStatuses.remove(id)
                                            startNow(id)
                                        }
                                    }
                                }
                            }
                        } else {
                            errors.remove(ev.downloadItem.id)
                        }
                    }
                    is DownloadManagerEvents.OnJobCompleted -> {
                        errors.remove(ev.downloadItem.id)
                        retryAttempts.remove(ev.downloadItem.id)
                        retryStatuses.remove(ev.downloadItem.id)
                        refreshAttempts.remove(ev.downloadItem.id)
                        discardRestartBackup(ev.downloadItem.id)
                        AdaptiveScheduler.drop(ev.downloadItem.id)
                        // REFINED v3.1: hand finished parts to the DASH merge pair tracker
                        runCatching {
                            DashMerge.onPartDone(
                                ev.downloadItem.id,
                                java.io.File(ev.downloadItem.folder, ev.downloadItem.name)
                            )
                        }
                    }
                    is DownloadManagerEvents.OnJobStarting,
                    is DownloadManagerEvents.OnJobStarted,
                    is DownloadManagerEvents.OnJobAdded,
                    -> {
                        errors.remove(ev.downloadItem.id)
                        retryAttempts.remove(ev.downloadItem.id)
                        retryStatuses.remove(ev.downloadItem.id)
                        if (ev is DownloadManagerEvents.OnJobStarted) {
                            refreshAttempts.remove(ev.downloadItem.id)
                        }
                    }
                    else -> {}
                }
            }
        }
    }

    fun errorText(id: Long): String? = errors[id]?.msg

    fun retryStatus(id: Long): String? = retryStatuses[id]

    fun rangeVerified(id: Long): Boolean {
        return when (val job = manager.downloadJobs.firstOrNull { it.id == id }) {
            is ir.amirab.downloader.downloaditem.http.HttpDownloadJob ->
                job.supportsConcurrent == true || job.getParts().size > 1
            is ir.amirab.downloader.downloaditem.hls.HLSDownloadJob ->
                job.getParts().size > 1
            else -> false
        }
    }

    fun isRestartable(id: Long): Boolean = errors[id]?.restartable == true

    fun installRefreshProvider(
        id: Long,
        provider: suspend () -> RefreshedDownload?,
    ) {
        if (id >= 0) refreshProviders[id] = provider
    }

    private fun isExpiredError(e0: Throwable): Boolean {
        var e: Throwable? = e0
        while (e != null) {
            if (e is ir.amirab.downloader.exception.UnSuccessfulResponseException &&
                e.code in setOf(401, 403, 410)
            ) return true
            e = e.cause
        }
        return false
    }

    private suspend fun refreshExpired(id: Long): Boolean {
        val provider = refreshProviders[id] ?: return false
        if ((refreshAttempts[id] ?: 0) >= 3) return false
        val item = dlDb.getById(id) ?: return false
        val fresh = runCatching { provider() }.getOrNull() ?: return false
        if (fresh.url.isBlank()) return false
        refreshAttempts.merge(id, 1) { old, new -> old + new }

        manager.updateDownloadItem(id, null) { current ->
            when (current) {
                is HttpDownloadItem -> {
                    current.link = fresh.url
                    current.headers = fresh.headers ?: current.headers
                    current.userAgent = fresh.userAgent ?: current.userAgent
                    current.downloadPage = fresh.downloadPage ?: current.downloadPage
                }
                is HLSDownloadItem -> {
                    current.link = fresh.url
                    current.headers = fresh.headers ?: current.headers
                    current.userAgent = fresh.userAgent ?: current.userAgent
                    current.downloadPage = fresh.downloadPage ?: current.downloadPage
                }
                else -> {}
            }
        }
        startNow(id)
        notifyUser("Expired stream link refreshed")
        return true
    }

    private fun isRestartableError(e0: Throwable): Boolean {
        var e: Throwable? = e0
        while (e != null) {
            when (e) {
                is MediaValidationException -> return true
                is ir.amirab.downloader.exception.FileChangedException.ResumeRejected -> return true
                is ir.amirab.downloader.exception.ServerPartIsNotTheSameAsWeExpectException -> return true
                is ir.amirab.downloader.exception.ServerResumeSupportChangeException -> return true
                is ir.amirab.downloader.exception.UnSuccessfulResponseException ->
                    return e.code in setOf(401, 403, 410, 416)
                else -> {}
            }
            e = e.cause
        }
        return false
    }

    /** Item 11: retryable = transient-ish and not a local-storage problem. */
    private fun isAutoRetryable(e0: Throwable): Boolean {
        var e: Throwable? = e0
        while (e != null) {
            when (e) {
                is ir.amirab.downloader.exception.NoSpaceInStorageException -> return false
                is ir.amirab.downloader.exception.PrepareDestinationFailedException -> return false
                else -> {}
            }
            e = e.cause
        }
        return true
    }

    private fun tryMarkAutoRestart(link: String): Boolean {
        val now = System.currentTimeMillis()
        val last = lastAutoRestart[link] ?: 0L
        if (now - last < 120_000) return false
        lastAutoRestart[link] = now
        return true
    }

    private fun notifyUser(msg: String) {
        runCatching {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Copy-paste hygiene: pasted links often carry spaces/newlines that kill URL parsing. */
    fun sanitizeUrl(url: String): String = url.trim().replace(Regex("\\s+"), "")

    /**
     * Site-specific link resolution. Three jobs:
     * 1) unwrap wrapper/gate links (dl.php?link=<real-url> and friends),
     * 2) Google Drive share pages → the real file endpoint,
     * 3) pixeldrain file PAGES (/u/ID) → the API download endpoint.
     */
    fun transformUrl(urlIn: String): String {
        var url = urlIn
        // 1) wrapper unwrap — up to 2 hops (e.g. cryptonewz.online/dl.php?link=https://…)
        repeat(2) {
            val inner = Regex("[?&](?:link|url|file|redirect|target)=(https?://[^&]+)")
                .find(url)?.groupValues?.get(1)
                ?: Regex("[?&](?:link|url|file|redirect|target)=(https?%3A%2F%2F[^&]+)")
                    .find(url)?.groupValues?.get(1)?.let { v ->
                        runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
                    }
            if (inner == null || !inner.startsWith("http")) return@repeat
            url = inner
        }
        // 2) Google Drive share link → direct file endpoint
        if (url.contains("drive.usercontent.google.com")) return url
        val driveId = Regex(
            "drive\\.google\\.com/(?:file/d/|open\\?id=|uc\\?export=download&(?:amp;)?id=)([\\w-]{10,})"
        ).find(url)?.groupValues?.get(1)
        if (driveId != null) {
            return "https://drive.usercontent.google.com/download?id=$driveId&export=download&confirm=t"
        }
        // 3) pixeldrain file page → API download URL
        val pdId = Regex("pixeldrain\\.(?:dev|com)/u/(\\w+)").find(url)?.groupValues?.get(1)
        if (pdId != null) {
            return "https://pixeldrain.dev/api/file/$pdId?download"
        }
        return url
    }

    /** Always returns a name the engine's FileNameValidator accepts. */
    private fun sanitizeName(raw: String?, url: String): String {
        var n = (raw ?: deriveName(url))
            .replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_").trim()
        if (n.isEmpty() || n == "." || n == "..") n = "download.bin"
        if (n.toByteArray().size > 100) {
            val ext = n.substringAfterLast('.', "").take(10).let { if (it.length in 1..10) ".$it" else "" }
            n = n.take(80) + ext
        }
        if (!FileNameValidator.isValidFileName(n)) {
            n = "download_" + System.currentTimeMillis()
        }
        return n
    }

    fun deriveName(url: String): String {
        return runCatching {
            val path = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            URLDecoder.decode(path, "UTF-8")
        }.getOrDefault("").ifBlank { "download.bin" }
    }

    /** Extracts every http(s) URL from pasted text (batch paste support). */
    fun extractUrls(text: String): List<String> {
        return Regex("https?://\\S+").findAll(text)
            .map { it.value.trimEnd(',', ';', '.', '!', '?', ')', ']', '}', '\'', '"') }
            .filter { it.length > 12 }
            .distinct()
            .toList()
    }

    /** v0.23: stream URLs (HLS/DASH/ISM) go to the proven N_m3u8DL-RE core. */
    private fun isStreamUrl(u: String): Boolean {
        val l = u.lowercase()
        return l.contains(".m3u8") || l.contains(".mpd") || l.contains(".ism")
    }

    private fun runNre(
        url: String,
        preferredName: String?,
        headers: Map<String, String>?,
        onFinished: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val nname = sanitizeName(
            preferredName ?: url.substringAfterLast('/').substringBefore('?'), url
        )
        val h = headers ?: webHeaders(url)
        val jobId = StreamJobRegistry.create(nname, url)
        nreLaunchers[jobId] = {
            scope.launch {
                var lastMessage = "Starting stream engine"
                NreRunner.run(appContext, url, nname, h) { message ->
                    lastMessage = message
                    val progress = Regex("([0-9]{1,3})%").find(message)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    val status = when {
                        message.startsWith("Completed", ignoreCase = true) -> DownloadStatus.Completed
                        message.contains("fail", ignoreCase = true) ||
                            message.contains("error", ignoreCase = true) -> DownloadStatus.Error
                        else -> DownloadStatus.Downloading
                    }
                    StreamJobRegistry.update(jobId, status, message, progress)
                }
                val finalStatus = if (lastMessage.startsWith("Completed", ignoreCase = true)) {
                    DownloadStatus.Completed
                } else {
                    DownloadStatus.Error
                }
                StreamJobRegistry.update(jobId, finalStatus, lastMessage)
                nreLaunchers.remove(jobId)
                DownloadQueue.kick()
                onFinished(finalStatus == DownloadStatus.Completed, lastMessage)
            }
        }
        DownloadQueue.submitStream(jobId)
    }

    fun startStreamJob(id: Long) {
        val launcher = nreLaunchers.remove(id) ?: return
        StreamJobRegistry.update(id, DownloadStatus.Downloading, "Starting stream engine")
        launcher()
    }

    suspend fun addAndStart(
        url: String,
        preferredName: String? = null,
        forceStart: Boolean = false,
        streamMode: Boolean = false,
        headers: Map<String, String>? = null,
        userAgent: String? = null,
        downloadPage: String? = null,
        onDuplicateStrategy: ir.amirab.downloader.utils.OnDuplicateStrategy =
            ir.amirab.downloader.utils.OnDuplicateStrategy.AddNumbered,
    ): Long {
        val realUrl = transformUrl(sanitizeUrl(url))
        if ((streamMode || isStreamUrl(realUrl)) && NreRunner.available(appContext)) {
            runNre(realUrl, preferredName, headers)
            return -1L
        }
        // Never issue an extra ranged GET just to guess a filename. Signed URLs
        // can be one-use tokens; use the requested label or URL path instead.
        val name = sanitizeName(preferredName ?: deriveName(realUrl), realUrl)
        // item 16: auto-sort into type folders (Videos/Music/Compressed/…)
        val sub = folderFor(name)
        val folder = if (sub.isEmpty()) targetDir else File(targetDir, sub).apply { mkdirs() }
        val item = HttpDownloadItem(
            link = realUrl,
            id = 0,
            folder = folder.absolutePath,
            name = name,
            // host memory: start at the count this host proved it likes
            preferredConnectionCount = AdaptiveScheduler.hostN(realUrl)
                ?: AdaptiveScheduler.initialN(),
            forceSingleStream = streamMode,
            headers = headers,
            userAgent = userAgent,
            downloadPage = downloadPage,
        )
        val id = manager.addDownload(
            NewDownloadItemProps(
                downloadItem = item,
                extraConfig = null,
                onDuplicateStrategy = onDuplicateStrategy,
                context = EmptyContext,
            )
        )
        DownloadQueue.submit(id, forceStart = forceStart)
        return id
    }

    /** v0.23.3: retry status lives in the downloads notification, never a
     *  floating system toast (toast pollution over other apps = the glitch). */
    private fun retryNotice(n: Int, name: String, cause: String) {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            nm.notify(
                3,
                androidx.core.app.NotificationCompat.Builder(appContext, "dmpro-dl")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle("Retry $n/${ir.amirab.downloader.utils.RetryPolicy.MAX_JOB_RETRIES} — $name")
                    .setContentText("cause: $cause")
                    .setOngoing(false)
                    .build()
            )
        }
    }

    /** Phase B: hand an HLS media-playlist URL to the engine (segments merged). */
    suspend fun addHlsAndStart(
        url: String,
        preferredName: String?,
        headers: Map<String, String>?,
        downloadPage: String? = null,
    ) {
        if (NreRunner.available(appContext)) {
            runNre(url, preferredName, headers) { ok, message ->
                if (!ok) {
                    scope.launch {
                        runCatching {
                            addHlsEngine(url, preferredName, headers, downloadPage)
                            notifyUser("Stream engine failed; retrying with normal HLS downloader")
                        }.onFailure {
                            notifyUser("Stream failed: " + (it.message ?: message))
                        }
                    }
                }
            }
            return
        }
        addHlsEngine(url, preferredName, headers, downloadPage)
    }

    private suspend fun addHlsEngine(
        url: String,
        preferredName: String?,
        headers: Map<String, String>?,
        downloadPage: String? = null,
    ) {
        val (target, ext) = MediaCapture.resolveHlsForEngine(url, headers ?: webHeaders(url))
        val name = sanitizeName(
            preferredName?.let { MediaIdentity.stripMediaExt(it) + ext } ?: preferredName,
            target,
        )
        val sub = folderFor(name)
        val folder = if (sub.isEmpty()) targetDir else File(targetDir, sub).apply { mkdirs() }
        val item = HLSDownloadItem(
            link = target,
            id = 0,
            folder = folder.absolutePath,
            name = name,
            dateAdded = System.currentTimeMillis(),
            preferredConnectionCount = AdaptiveScheduler.hostN(target)
                ?: AdaptiveScheduler.initialN(),
            headers = headers,
            userAgent = headers?.get("User-Agent") ?: BROWSER_UA,
            downloadPage = downloadPage,
        )
        val id = manager.addDownload(
            NewDownloadItemProps(
                downloadItem = item,
                extraConfig = null,
                onDuplicateStrategy = OnDuplicateStrategy.AddNumbered,
                context = EmptyContext,
            )
        )
        DownloadQueue.submit(id, forceStart = true)
    }

    /** Phase B session handoff: cookies + referer so gated hosts accept us. */
    fun webHeaders(
        pageUrl: String,
        targetUrl: String = pageUrl,
    ): Map<String, String> {
        val h = mutableMapOf<String, String>()
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            val c = cm.getCookie(targetUrl) ?: cm.getCookie(pageUrl)
            if (!c.isNullOrBlank()) h["Cookie"] = c
        }
        if (pageUrl.startsWith("http")) h["Referer"] = pageUrl
        runCatching {
            val ua = android.webkit.WebSettings.getDefaultUserAgent(appContext)
            if (!ua.isNullOrBlank()) h["User-Agent"] = ua
        }
        return h
    }

    /** Start immediately (bypasses the queue limit — used by queue/user paths). */
    suspend fun startNow(id: Long) {
        manager.startJob(id, EmptyContext)
        startService()
    }

    /** Restart from byte zero while retaining a recoverable backup of the old state. */
    suspend fun restartFromZero(id: Long) {
        if (!restartInProgress.add(id)) return
        try {
            val item = dlDb.getById(id) ?: return
            manager.pause(id)
            val parts = (partDb.getParts(id) as? RangedParts)
                ?.list
                ?.map { it.copy() }
                .orEmpty()
            val originalFile = File(item.folder, item.name)
            val backupFile = if (originalFile.isFile) {
                File(
                    item.folder,
                    ".dmpro-restart-$id-${System.currentTimeMillis()}.bak",
                ).also { backup ->
                    if (!originalFile.renameTo(backup)) {
                        originalFile.copyTo(backup, overwrite = false)
                        java.io.FileOutputStream(backup, true).use { it.fd.sync() }
                    }
                }
            } else {
                null
            }
            val backupItem = when (item) {
                is HttpDownloadItem -> item.copy()
                is HLSDownloadItem -> item.copy()
                else -> item
            }
            restartBackups[id] = RestartBackup(backupItem, parts, backupFile)
            manager.reset(id)
            startNow(id)
        } catch (e: Throwable) {
            restoreRestartBackup(id)
            throw e
        } finally {
            restartInProgress.remove(id)
        }
    }

    private suspend fun restoreRestartBackup(id: Long) {
        val backup = restartBackups[id] ?: return
        val original = File(backup.item.folder, backup.item.name)
        backup.file?.let { saved ->
            if (original.exists()) {
                original.renameTo(
                    File(
                        original.parentFile,
                        ".dmpro-failed-$id-${System.currentTimeMillis()}",
                    )
                )
            }
            saved.renameTo(original)
        }
        dlDb.update(backup.item)
        partDb.setParts(id, RangedParts(backup.parts))
    }

    private fun discardRestartBackup(id: Long) {
        restartBackups.remove(id)?.file?.delete()
    }

    suspend fun requestConfig(id: Long): RequestConfig {
        val item = runCatching { dlDb.getById(id) }.getOrNull()
        return when (item) {
            is HttpDownloadItem -> RequestConfig(item.headers, item.userAgent, item.downloadPage)
            is HLSDownloadItem -> RequestConfig(item.headers, item.userAgent, item.downloadPage)
            else -> RequestConfig(null, null, null)
        }
    }

    /** Update the request identity used by one download. */
    suspend fun updateRequestConfig(
        id: Long,
        headers: Map<String, String>?,
        userAgent: String?,
        downloadPage: String?,
    ) {
        manager.updateDownloadItem(id, null) { item ->
            when (item) {
                is HttpDownloadItem -> {
                    item.headers = headers
                    item.userAgent = userAgent
                    item.downloadPage = downloadPage
                }
                is HLSDownloadItem -> {
                    item.headers = headers
                    item.userAgent = userAgent
                    item.downloadPage = downloadPage
                }
                else -> {}
            }
        }
    }

    /**
     * Switches a download between normal (parallel, fastest) and stream mode
     * (single in-order stream, playable while downloading). Parts must be
     * rebuilt, so the download restarts from zero — stated honestly in the UI.
     */
    suspend fun setStreamMode(id: Long, enabled: Boolean) {
        val item = dlDb.getById(id) as? HttpDownloadItem ?: return
        val link = item.link
        val name = item.name
        val config = requestConfig(id)
        manager.deleteDownload(id, { true }, EmptyContext)
        addAndStart(
            url = link, preferredName = name, forceStart = true, streamMode = enabled,
            headers = config.headers, userAgent = config.userAgent,
            downloadPage = config.downloadPage,
            onDuplicateStrategy = ir.amirab.downloader.utils.OnDuplicateStrategy.OverrideDownload,
        )
    }

    /**
     * Opens the (possibly still growing) file in an external player/viewer.
     * Returns null on success, or an honest error message naming the real cause.
     */
    suspend fun play(id: Long): String? {
        val item = dlDb.getById(id) ?: return "Download not found"
        val f = File(item.folder, item.name)
        if (!f.exists()) return "Not on disk yet: ${f.absolutePath}"
        return runCatching {
            val ok = ir.amirab.util.osfileutil.getPlatformFileUtil().openFile(f)
            if (ok) null else "No app on this device can open ${f.name}"
        }.getOrElse {
            "Open failed: ${it.javaClass.simpleName}: ${it.message}"
        }
    }

    suspend fun togglePause(id: Long) {
        val item = dlDb.getAll().firstOrNull { it.id == id } ?: return
        when (item.status) {
            DownloadStatus.Downloading -> manager.stopJob(id, EmptyContext)
            DownloadStatus.Added -> {
                // queued: "Start now" jumps the queue (user intent beats the limit)
                DownloadQueue.manualStart(id)
            }
            DownloadStatus.Paused -> {
                // manual resume beats the queue limit
                DownloadQueue.manualStart(id)
            }
            DownloadStatus.Error -> {
                if (isRestartable(id)) {
                    // the server refused to resume this file — a plain Resume can
                    // never work; restart honestly from zero
                    restartFromZero(id)
                } else {
                    DownloadQueue.manualStart(id)
                }
            }
            DownloadStatus.Completed -> {}
        }
    }

    /**
     * REFINED v3.0: two distinct removals, like 1DM+.
     * deleteFile=false -> "Remove from app": entry leaves the list, the finished
     * file stays on disk (engine only honours keep-file for Completed items;
     * partial files of unfinished downloads are always cleaned up).
     * deleteFile=true  -> "Delete from storage": entry AND file are deleted.
     */
    suspend fun remove(id: Long, deleteFile: Boolean = true) {
        DownloadQueue.remove(id)
        AdaptiveScheduler.drop(id)
        manager.deleteDownload(id, { deleteFile }, EmptyContext)
    }

    /** Sets per-download connection override; null = Auto. Applied live by the engine. */
    suspend fun applyConnections(id: Long, n: Int?) {
        AdaptiveScheduler.onManualChoice(id, dlDb.getById(id)?.link.orEmpty(), n)
        dlDb.getById(id)?.let { item ->
            if (n != null) AdaptiveScheduler.onManualChoice(item.link, n)
        }
        manager.updateDownloadItem(id, null) { item ->
            (item as? HttpDownloadItem)?.preferredConnectionCount = n
        }
    }

    /**
     * Honest progress: prefer LIVE per-write bytes from the running job's part
     * objects (updated as bytes stream, not at checkpoints); fall back to the
     * persisted part checkpoints. max() keeps the number monotonic and immune
     * to transient null reads (which caused the old speed spikes).
     */
    private fun liveParts(id: Long): List<ir.amirab.downloader.part.DownloadPart> {
        val job = manager.downloadJobs.firstOrNull { it.id == id } ?: return emptyList()
        return when (job) {
            is ir.amirab.downloader.downloaditem.http.HttpDownloadJob -> job.getParts()
            is ir.amirab.downloader.downloaditem.hls.HLSDownloadJob -> job.getParts()
            else -> emptyList()
        }
    }

    suspend fun downloadedBytes(id: Long): Long {
        val liveSum = liveParts(id).sumOf { p -> p.howMuchProceed() }
        val cachedSum = runCatching {
            when (val parts = partDb.getParts(id)) {
                is RangedParts -> parts.list.sumOf { it.howMuchProceed() }
                else -> 0L
            }
        }.getOrNull() ?: 0L
        return maxOf(liveSum, cachedSum)
    }

    data class PartStats(val total: Int, val active: Int)

    /**
     * Live part activity straight from the running job: `active` counts parts
     * with a live transfer (Connecting/ReceivingData). Makes the tail effect
     * visible ("3/64 parts active" near the end) instead of a mystery speed drop.
     */
    suspend fun partStats(id: Long): PartStats {
        val parts = liveParts(id)
        if (parts.isNotEmpty()) {
            val active = parts.count {
                it.statusFlow.value is ir.amirab.downloader.part.PartDownloadStatus.IsActive
            }
            return PartStats(parts.size, active)
        }
        return when (val p = partDb.getParts(id)) {
            is RangedParts -> PartStats(p.list.size, 0)
            else -> PartStats(0, 0)
        }
    }

    /** REFINED Phase 3: real per-part progress (0-100 each) for the parts bar. */
    suspend fun partPercents(id: Long): List<Int> {
        val live = liveParts(id)
        if (live.isNotEmpty()) {
            return live.sortedBy { it.getID() }.take(96).map { part ->
                part.percent ?: if (part.isCompleted) 100 else 0
            }
        }
        return when (val p = partDb.getParts(id)) {
            is RangedParts -> p.list.sortedBy { it.from }.take(96).map { part ->
                part.percent ?: if (part.isCompleted) 100 else 0
            }
            else -> emptyList()
        }
    }

    suspend fun snapshot(): List<IDownloadItem> = dlDb.getAll().sortedByDescending { it.dateAdded }

    /** Item 16: auto-sort folders by file type. */
    fun folderFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mkv", "mp4", "avi", "webm", "mov", "m4v", "flv", "wmv", "ts" -> "Videos"
            "mp3", "flac", "wav", "m4a", "aac", "ogg", "opus", "weba" -> "Music"
            "jpg", "jpeg", "png", "webp", "gif", "bmp" -> "Pictures"
            "zip", "rar", "7z", "tar", "gz", "xz", "bz2" -> "Compressed"
            "pdf", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv" -> "Docs"
            else -> ""
        }
    }

    /** Item 12: find an existing non-completed download for the same link. */
    suspend fun findByLink(link: String): IDownloadItem? {
        val clean = transformUrl(sanitizeUrl(link))
        return dlDb.getAll().firstOrNull {
            it.status != DownloadStatus.Completed && transformUrl(it.link) == clean
        }
    }

    /** Item 12b: same FILE NAME already downloading/queued → likely the same file. */
    suspend fun findByName(name: String): IDownloadItem? {
        return dlDb.getAll().firstOrNull {
            it.status != DownloadStatus.Completed && it.name == name
        }
    }

    /** Resolve a safe URL-derived file name without an extra network request. */
    suspend fun resolveName(url: String): String {
        val realUrl = transformUrl(sanitizeUrl(url))
        return sanitizeName(deriveName(realUrl), realUrl)
    }

    /** Item 17: MD5 + SHA-256 of a completed file (streaming, background). */
    suspend fun checksums(id: Long): Pair<String, String>? = withContext(Dispatchers.IO) {
        val item = dlDb.getById(id) ?: return@withContext null
        val f = File(item.folder, item.name)
        if (!f.exists()) return@withContext null
        runCatching {
            val md = java.security.MessageDigest.getInstance("MD5")
            val sha = java.security.MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    md.update(buf, 0, r)
                    sha.update(buf, 0, r)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) } to
                sha.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    /** Item 14: notification quick-actions. */
    suspend fun pauseAll() {
        DownloadQueue.setGloballyPaused(true)
        dlDb.getAll()
            .filter { it.status == DownloadStatus.Downloading }
            .forEach { manager.stopJob(it.id, EmptyContext) }
    }

    suspend fun resumeAll() {
        DownloadQueue.setGloballyPaused(false)
        dlDb.getAll()
            .filter { it.status == DownloadStatus.Paused }
            .forEach { DownloadQueue.submit(it.id) }
    }

    /** Item 21: ask once to exclude DMPro from battery optimization. */
    fun askBatteryOptimization(activity: android.app.Activity) {
        val prefs = appContext.getSharedPreferences("dmpro_app", Context.MODE_PRIVATE)
        if (prefs.getBoolean("battery_asked", false)) return
        val pm = activity.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(activity.packageName)) return
        runCatching {
            android.app.AlertDialog.Builder(activity)
                .setTitle("Keep downloads alive")
                .setMessage("Android may kill background downloads to save battery. Exclude DMPro from battery optimization? (recommended)")
                .setPositiveButton("Allow") { _, _ ->
                    prefs.edit().putBoolean("battery_asked", true).apply()
                    runCatching {
                        activity.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                android.net.Uri.parse("package:${activity.packageName}")
                            )
                        )
                    }
                }
                .setNegativeButton("Not now") { _, _ ->
                    prefs.edit().putBoolean("battery_asked", true).apply()
                }
                .show()
        }
    }

    fun refreshTargetDir() {
        if (!initialized) return
        targetDir = resolveTargetDir()
    }

    private fun resolveTargetDir(): File {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val canUsePublic = if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            @Suppress("DEPRECATION")
            pub.canWrite()
        }
        if (canUsePublic) return pub.apply { mkdirs() }
        // SpeedPass3: getExternalFilesDir can legitimately return null
        // (storage unavailable) — the old !! was a startup NPE kill path.
        return appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(appContext.filesDir, "downloads").apply { mkdirs() }
    }

    private fun startService() {
        runCatching {
            val intent = Intent(appContext, DownloadService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
        }
    }
}




