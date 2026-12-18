package com.victor.stream.download

import android.content.Context
import android.os.Environment
import androidx.core.net.toUri
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.victor.stream.core.Logger
import com.victor.stream.domain.EpisodeRef
import com.victor.stream.domain.MediaItemModel
import com.victor.stream.domain.ResolvedStream
import com.victor.stream.domain.StreamMimeType
import com.victor.stream.domain.SubtitleTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class DownloadStatus {
    QUEUED,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class StreamQualityOption(
    val id: String,
    val label: String,
    val height: Int,
    val bitrateBps: Long,
    val estimatedBytes: Long,
    val variantUrl: String
)

data class DownloadItem(
    val id: String,
    val media: MediaItemModel,
    val episode: EpisodeRef? = null,
    val serverLabel: String,
    val providerId: String,
    val streamUrl: String,
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val mimeType: StreamMimeType = StreamMimeType.UNKNOWN,
    val qualityLabel: String? = null,
    val targetQualityHeight: Int = 0,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val segmentsDone: Int = 0,
    val segmentsTotal: Int = 0,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val activeConnections: Int = 12,
    val filePath: String = "",
    val fileName: String = "",
    val subtitlePath: String? = null,
    val errorMessage: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val progressFraction: Float
        get() = when {
            status == DownloadStatus.COMPLETED -> 1f
            segmentsTotal > 0 -> (segmentsDone.toFloat() / segmentsTotal.toFloat()).coerceIn(0f, 1f)
            totalBytes > 0L -> (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

private data class ChunkRange(
    val index: Int,
    val start: Long,
    var current: Long,
    val end: Long
)

private data class HlsKeyInfo(
    val keyBytes: ByteArray,
    val explicitIv: ByteArray?
)

private data class HlsSegment(
    val index: Int,
    val url: String,
    val sequenceNumber: Long,
    val keyInfo: HlsKeyInfo?,
    val durationSec: Double = 6.0,
    val hasDiscontinuityBefore: Boolean = false
)

private data class ParsedHlsPlaylist(
    val initSegmentUrl: String?,
    val segments: List<HlsSegment>,
    val isFmp4: Boolean
)

/**
 * Pure-Kotlin IDM-style multi-connection downloader supporting both ranged MP4s
 * and parallel HLS (.m3u8) segment pipelines with pause/resume and PNG-shield stripping.
 */
class DownloadManager(context: Context) {
    private val tag = "DownloadManager"
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val stateLock = Any()

    private val baseDir: File by lazy {
        val root = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: appContext.filesDir
        File(root, "StreamDownloads").apply { mkdirs() }
    }
    private val indexFile: File by lazy { File(baseDir, "downloads_index.json") }

    private val dnsCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val now = System.currentTimeMillis()
            val cached = dnsCache[hostname]
            if (cached != null && now - cached.first < 120_000L) {
                return cached.second
            }
            return try {
                val all = InetAddress.getAllByName(hostname).toList()
                val v4 = all.filterIsInstance<Inet4Address>()
                val ordered = v4.ifEmpty { all }
                if (ordered.isNotEmpty()) {
                    dnsCache[hostname] = now to ordered
                }
                ordered
            } catch (e: Exception) {
                cached?.second ?: throw e
            }
        }
    }

    @Volatile
    private var throttleUntilMs = 0L

    private class HttpRetryException(val code: Int, val retryAfterMs: Long, message: String) : IllegalStateException(message)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .protocols(listOf(Protocol.HTTP_1_1))
        .dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = 24
        })
        .connectionPool(ConnectionPool(32, 3, TimeUnit.MINUTES))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val _downloads = MutableStateFlow<List<DownloadItem>>(emptyList())
    val downloads: StateFlow<List<DownloadItem>> = _downloads.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pauseFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val seasonQueueMutex = Mutex()
    @Volatile
    private var seasonQueueJob: Job? = null

    /** Wired in ServiceLocator so full-season downloads can auto-resolve Episodes 2..N. */
    @Volatile
    var episodeStreamResolver: (suspend (MediaItemModel, EpisodeRef, String) -> ResolvedStream?)? = null

    init {
        loadPersistedDownloads()
    }

    fun isHlsStream(url: String, mimeType: StreamMimeType): Boolean =
        mimeType == StreamMimeType.HLS ||
            url.contains(".m3u8", true) ||
            url.contains("/hls/", true) ||
            url.contains("/hls2/", true) ||
            url.contains("/_stream?id=", true) ||
            url.contains("master.txt", true) ||
            url.contains("index.txt", true)

    /**
     * Probes available quality variants (1080p, 720p, 480p...) and estimates file sizes
     * from Content-Length (MP4) or HLS duration × bitrate / sample segment size.
     */
    suspend fun probeStreamQualities(stream: ResolvedStream): List<StreamQualityOption> = withContext(Dispatchers.IO) {
        if (!isHlsStream(stream.streamUrl, stream.mimeType)) {
            val (totalBytes, _) = runCatching {
                probeDirectLength(stream.streamUrl, stream.headers)
            }.getOrDefault(-1L to false)
            return@withContext listOf(
                StreamQualityOption(
                    id = "original",
                    label = "Original (MP4)",
                    height = 0,
                    bitrateBps = 0L,
                    estimatedBytes = totalBytes,
                    variantUrl = stream.streamUrl
                )
            )
        }

        val masterText = runCatching { fetchTextWithRetry(stream.streamUrl, stream.headers) }.getOrNull().orEmpty()
        val lines = masterText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val rawVariants = parseMasterVariants(stream.streamUrl, lines)

        if (rawVariants.isNotEmpty()) {
            // Compute total duration once from the top or middle variant's media playlist
            val probeTarget = rawVariants.first()
            val (durSec, segUrls) = runCatching {
                inspectMediaPlaylistDurationAndSegments(probeTarget.variantUrl, stream.headers)
            }.getOrDefault(0.0 to emptyList())

            var fallbackSampleSize = -1L
            if (durSec <= 5.0 && segUrls.isNotEmpty()) {
                val sampleUrl = segUrls[segUrls.size / 2]
                val segLen = runCatching { probeDirectLength(sampleUrl, stream.headers).first }.getOrDefault(-1L)
                if (segLen > 0L) fallbackSampleSize = segLen * segUrls.size
            }

            return@withContext rawVariants.map { v ->
                val estBytes = when {
                    v.bitrateBps > 0L && durSec > 5.0 -> ((v.bitrateBps.toDouble() / 8.0) * durSec).toLong()
                    rawVariants.size == 1 && fallbackSampleSize > 0L -> fallbackSampleSize
                    else -> -1L
                }
                v.copy(estimatedBytes = estBytes)
            }
        }

        // Single-variant media playlist
        val (durSec, segUrls) = runCatching {
            inspectMediaPlaylistDurationAndSegments(stream.streamUrl, stream.headers)
        }.getOrDefault(0.0 to emptyList())
        var estBytes = -1L
        if (segUrls.isNotEmpty()) {
            val sampleUrl = segUrls[segUrls.size / 2]
            val segLen = runCatching { probeDirectLength(sampleUrl, stream.headers).first }.getOrDefault(-1L)
            if (segLen > 0L) estBytes = segLen * segUrls.size
        }
        val label = if (durSec > 60.0) "Original (${(durSec / 60.0).toInt()}m)" else "Original (HLS)"
        listOf(
            StreamQualityOption(
                id = "original",
                label = label,
                height = 0,
                bitrateBps = 0L,
                estimatedBytes = estBytes,
                variantUrl = stream.streamUrl
            )
        )
    }

    private fun parseMasterVariants(playlistUrl: String, lines: List<String>): List<StreamQualityOption> {
        if (lines.none { it.startsWith("#EXT-X-STREAM-INF", true) }) return emptyList()
        val parsed = mutableListOf<StreamQualityOption>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF", true)) {
                val bw = Regex("(?:^|[,\\s:])BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val resMatch = Regex("RESOLUTION=(\\d+)x(\\d+)", RegexOption.IGNORE_CASE).find(line)
                val height = resMatch?.groupValues?.get(2)?.toIntOrNull() ?: 0
                var j = i + 1
                while (j < lines.size && lines[j].startsWith("#")) j++
                if (j < lines.size) {
                    val uri = resolveUri(playlistUrl, lines[j])
                    val label = when {
                        height > 0 -> "${height}p"
                        bw > 0L -> "${(bw / 1000L)} kbps"
                        else -> "Auto"
                    }
                    parsed.add(
                        StreamQualityOption(
                            id = "${height}_${bw}_${parsed.size}",
                            label = label,
                            height = height,
                            bitrateBps = bw,
                            estimatedBytes = -1L,
                            variantUrl = uri
                        )
                    )
                }
                i = j + 1
            } else {
                i++
            }
        }
        // Deduplicate by height/label, keeping highest bitrate for each quality tier
        return parsed
            .groupBy { if (it.height > 0) "h_${it.height}" else "l_${it.label}" }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.bitrateBps } }
            .sortedWith(compareByDescending<StreamQualityOption> { it.height }.thenByDescending { it.bitrateBps })
    }

    private fun inspectMediaPlaylistDurationAndSegments(
        playlistUrl: String,
        headers: Map<String, String>
    ): Pair<Double, List<String>> {
        val text = fetchTextWithRetry(playlistUrl, headers)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        var totalDur = 0.0
        val segs = mutableListOf<String>()
        lines.forEach { line ->
            when {
                line.startsWith("#EXTINF:", true) -> {
                    val sec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    totalDur += sec
                }
                !line.startsWith("#") -> {
                    segs.add(resolveUri(playlistUrl, line))
                }
            }
        }
        return totalDur to segs
    }

    private fun pickMatchingQualityVariant(stream: ResolvedStream, targetHeight: Int): StreamQualityOption {
        if (!isHlsStream(stream.streamUrl, stream.mimeType)) {
            return StreamQualityOption("original", "Original (MP4)", 0, 0L, -1L, stream.streamUrl)
        }
        val text = runCatching { fetchTextWithRetry(stream.streamUrl, stream.headers) }.getOrNull().orEmpty()
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val variants = parseMasterVariants(stream.streamUrl, lines)
        if (variants.isEmpty()) {
            return StreamQualityOption(
                id = "original",
                label = if (targetHeight > 0) "${targetHeight}p" else "Original",
                height = targetHeight,
                bitrateBps = 0L,
                estimatedBytes = -1L,
                variantUrl = stream.streamUrl
            )
        }
        if (targetHeight <= 0) return variants.first()
        variants.firstOrNull { it.height == targetHeight }?.let { return it }
        variants.filter { it.height in 1..targetHeight }.maxByOrNull { it.height }?.let { return it }
        return variants.minByOrNull { kotlin.math.abs(it.height - targetHeight) } ?: variants.first()
    }

    fun buildDownloadId(mediaId: Int, episode: EpisodeRef?): String {
        val s = episode?.seasonNumber ?: 0
        val e = episode?.episodeNumber ?: 0
        return "${mediaId}_${s}_${e}"
    }

    fun getDownload(mediaId: Int, episode: EpisodeRef?): DownloadItem? {
        val id = buildDownloadId(mediaId, episode)
        return _downloads.value.firstOrNull { it.id == id }
    }

    private fun makeSafeEpisodeFilename(media: MediaItemModel, episode: EpisodeRef?): String =
        sanitizeFilename(
            if (episode != null) {
                "${media.title} S${episode.seasonNumber.toString().padStart(2, '0')}E${episode.episodeNumber.toString().padStart(2, '0')}"
            } else {
                media.title
            }
        )

    fun startDownload(
        media: MediaItemModel,
        episode: EpisodeRef?,
        stream: ResolvedStream,
        connections: Int = DEFAULT_CONNECTIONS,
        quality: StreamQualityOption? = null
    ): DownloadItem {
        val id = buildDownloadId(media.id, episode)
        cancelInternalJobOnly(id)

        val safeBase = makeSafeEpisodeFilename(media, episode)
        val tmpDir = tempDirFor(id)
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        val targetUrl = quality?.variantUrl?.takeIf { it.isNotBlank() } ?: stream.streamUrl
        val estTotal = (quality?.estimatedBytes ?: 0L).coerceAtLeast(0L)

        val initial = DownloadItem(
            id = id,
            media = media,
            episode = episode,
            serverLabel = stream.serverLabel,
            providerId = stream.providerId,
            streamUrl = targetUrl,
            headers = stream.headers,
            subtitles = stream.subtitles,
            mimeType = stream.mimeType,
            qualityLabel = quality?.label,
            targetQualityHeight = quality?.height ?: 0,
            status = DownloadStatus.QUEUED,
            totalBytes = estTotal,
            activeConnections = connections.coerceIn(2, 16),
            fileName = safeBase,
            updatedAtMs = System.currentTimeMillis()
        )
        upsertItem(initial)
        launchDownloadJob(initial)
        return initial
    }

    /**
     * Enqueues a full season (or episode list) starting with [firstEpisode] which is already resolved,
     * then automatically resolves & downloads the rest of the episodes using the same preferred server
     * and [preferredQuality] height.
     */
    fun startSeasonDownload(
        media: MediaItemModel,
        episodes: List<EpisodeRef>,
        firstEpisode: EpisodeRef,
        firstStream: ResolvedStream,
        preferredQuality: StreamQualityOption,
        connections: Int = DEFAULT_CONNECTIONS
    ) {
        val sortedEps = episodes.sortedBy { it.episodeNumber }
        if (sortedEps.isEmpty()) return

        val existingMap = _downloads.value.associateBy { it.id }
        val newItems = mutableListOf<DownloadItem>()

        sortedEps.forEach { ep ->
            val id = buildDownloadId(media.id, ep)
            val prev = existingMap[id]
            if (prev != null && (prev.status == DownloadStatus.COMPLETED || prev.status == DownloadStatus.DOWNLOADING)) {
                return@forEach
            }
            cancelInternalJobOnly(id)
            val tmpDir = tempDirFor(id)
            if (tmpDir.exists()) tmpDir.deleteRecursively()
            tmpDir.mkdirs()

            val isFirstResolved = ep.seasonNumber == firstEpisode.seasonNumber && ep.episodeNumber == firstEpisode.episodeNumber
            val safeBase = makeSafeEpisodeFilename(media, ep)
            newItems.add(
                DownloadItem(
                    id = id,
                    media = media,
                    episode = ep,
                    serverLabel = firstStream.serverLabel,
                    providerId = firstStream.providerId,
                    streamUrl = if (isFirstResolved) preferredQuality.variantUrl.ifBlank { firstStream.streamUrl } else "",
                    headers = if (isFirstResolved) firstStream.headers else emptyMap(),
                    subtitles = if (isFirstResolved) firstStream.subtitles else emptyList(),
                    mimeType = firstStream.mimeType,
                    qualityLabel = preferredQuality.label,
                    targetQualityHeight = preferredQuality.height,
                    status = DownloadStatus.QUEUED,
                    totalBytes = preferredQuality.estimatedBytes.coerceAtLeast(0L),
                    activeConnections = connections.coerceIn(2, 16),
                    fileName = safeBase,
                    errorMessage = if (isFirstResolved) null else "Queued in season",
                    updatedAtMs = System.currentTimeMillis()
                )
            )
        }

        if (newItems.isEmpty()) return
        synchronized(stateLock) {
            val newIds = newItems.map { it.id }.toSet()
            val rest = _downloads.value.filterNot { it.id in newIds }
            _downloads.value = newItems + rest
            saveIndexLocked()
        }
        syncForegroundService()
        ensureSeasonQueueRunning()
    }

    fun pauseDownload(id: String) {
        pauseFlags[id]?.set(true)
        activeJobs.remove(id)?.cancel()
        updateItem(id) { item ->
            if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.QUEUED) {
                item.copy(
                    status = DownloadStatus.PAUSED,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
            } else item
        }
        syncForegroundService()
    }

    fun resumeDownload(id: String) {
        val existing = _downloads.value.firstOrNull { it.id == id } ?: return
        if (existing.status == DownloadStatus.COMPLETED || existing.status == DownloadStatus.DOWNLOADING) return
        val resumed = existing.copy(
            status = DownloadStatus.QUEUED,
            errorMessage = null,
            updatedAtMs = System.currentTimeMillis()
        )
        upsertItem(resumed)
        syncForegroundService()
        if (resumed.streamUrl.isBlank()) {
            ensureSeasonQueueRunning()
        } else {
            launchDownloadJob(resumed)
        }
    }

    fun pauseMediaDownloads(mediaId: Int) {
        val ids = _downloads.value.filter {
            it.media.id == mediaId && (it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED)
        }.map { it.id }
        ids.forEach { pauseDownload(it) }
    }

    fun resumeMediaDownloads(mediaId: Int) {
        val toResume = _downloads.value.filter {
            it.media.id == mediaId && (it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED)
        }
        if (toResume.isEmpty()) return
        synchronized(stateLock) {
            val resumeIds = toResume.map { it.id }.toSet()
            _downloads.value = _downloads.value.map { item ->
                if (item.id in resumeIds) {
                    item.copy(status = DownloadStatus.QUEUED, errorMessage = null, updatedAtMs = System.currentTimeMillis())
                } else item
            }
            saveIndexLocked()
        }
        syncForegroundService()
        ensureSeasonQueueRunning()
    }

    fun deleteMediaDownloads(mediaId: Int) {
        val ids = _downloads.value.filter { it.media.id == mediaId }.map { it.id }
        ids.forEach { deleteDownload(it) }
    }

    fun deleteDownload(id: String) {
        pauseFlags[id]?.set(true)
        cancelInternalJobOnly(id)
        val existing = _downloads.value.firstOrNull { it.id == id }
        if (existing != null) {
            if (existing.filePath.isNotBlank()) {
                val target = File(existing.filePath)
                if (target.extension.equals("m3u8", true) && target.parentFile?.name?.endsWith("_hls") == true) {
                    runCatching { target.parentFile?.deleteRecursively() }
                } else {
                    runCatching { target.delete() }
                }
            }
            if (!existing.subtitlePath.isNullOrBlank()) {
                runCatching { File(existing.subtitlePath).delete() }
            }
        }
        runCatching { tempDirFor(id).deleteRecursively() }
        synchronized(stateLock) {
            _downloads.value = _downloads.value.filterNot { it.id == id }
            saveIndexLocked()
        }
        syncForegroundService()
    }

    fun toOfflineStream(item: DownloadItem): ResolvedStream? {
        val f = File(item.filePath)
        if (!f.exists() || f.length() <= 0L) return null
        val subs = buildList {
            if (!item.subtitlePath.isNullOrBlank()) {
                val sf = File(item.subtitlePath)
                if (sf.exists() && sf.length() > 0L) {
                    val fmt = if (sf.extension.equals("vtt", true)) "vtt" else "srt"
                    add(SubtitleTrack(sf.toUri().toString(), "English (Offline)", "en", fmt))
                }
            }
        }
        val offlineMime = when (f.extension.lowercase()) {
            "m3u8" -> StreamMimeType.HLS
            "mp4" -> StreamMimeType.MP4
            else -> StreamMimeType.UNKNOWN
        }
        return ResolvedStream(
            streamUrl = f.toUri().toString(),
            mimeType = offlineMime,
            headers = emptyMap(),
            subtitles = subs,
            providerId = "offline_${item.providerId}",
            serverLabel = "${item.serverLabel} · Offline",
            episode = item.episode
        )
    }

    private fun cancelInternalJobOnly(id: String) {
        pauseFlags[id]?.set(true)
        activeJobs.remove(id)?.cancel()
    }

    private fun ensureSeasonQueueRunning() {
        val existing = seasonQueueJob
        if (existing != null && existing.isActive) return
        seasonQueueJob = scope.launch {
            seasonQueueMutex.withLock {
                // Brief settle delay so dialog onDispose's cancelActive doesn't race the first resolve
                delay(450L)
                while (isActive) {
                    val nextItem = _downloads.value
                        .filter { it.status == DownloadStatus.QUEUED && !activeJobs.containsKey(it.id) }
                        .sortedWith(
                            compareBy<DownloadItem>(
                                { it.media.id },
                                { it.episode?.seasonNumber ?: 0 },
                                { it.episode?.episodeNumber ?: 0 }
                            )
                        )
                        .firstOrNull() ?: break

                    val paused = AtomicBoolean(false)
                    pauseFlags[nextItem.id] = paused

                    var itemToDownload = nextItem
                    if (itemToDownload.streamUrl.isBlank() && itemToDownload.episode != null) {
                        updateItem(itemToDownload.id) {
                            it.copy(
                                status = DownloadStatus.DOWNLOADING,
                                errorMessage = "Resolving server (${it.qualityLabel ?: "auto"})...",
                                updatedAtMs = System.currentTimeMillis()
                            )
                        }
                        val resolver = episodeStreamResolver
                        val resolved = if (resolver != null) {
                            runCatching {
                                resolver(itemToDownload.media, itemToDownload.episode!!, itemToDownload.providerId)
                            }.getOrNull()
                        } else null

                        // Re-check if user paused or deleted while resolving
                        val latest = _downloads.value.firstOrNull { it.id == itemToDownload.id }
                        if (paused.get() || latest == null || latest.status == DownloadStatus.PAUSED) {
                            continue
                        }
                        if (resolved == null) {
                            updateItem(itemToDownload.id) {
                                it.copy(
                                    status = DownloadStatus.FAILED,
                                    errorMessage = "No working stream found for episode",
                                    speedBytesPerSec = 0L,
                                    etaSeconds = -1L,
                                    updatedAtMs = System.currentTimeMillis()
                                )
                            }
                            continue
                        }

                        val chosenOpt = pickMatchingQualityVariant(resolved, itemToDownload.targetQualityHeight)
                        itemToDownload = itemToDownload.copy(
                            serverLabel = resolved.serverLabel,
                            providerId = resolved.providerId,
                            streamUrl = chosenOpt.variantUrl.ifBlank { resolved.streamUrl },
                            headers = resolved.headers,
                            subtitles = resolved.subtitles,
                            mimeType = resolved.mimeType,
                            qualityLabel = chosenOpt.label.ifBlank { itemToDownload.qualityLabel },
                            errorMessage = null,
                            updatedAtMs = System.currentTimeMillis()
                        )
                        updateItem(itemToDownload.id) { itemToDownload }
                    }

                    executeDownloadInternal(itemToDownload, paused)
                }
            }
        }
    }

    private fun launchDownloadJob(item: DownloadItem) {
        val paused = AtomicBoolean(false)
        pauseFlags[item.id] = paused

        val job = scope.launch {
            executeDownloadInternal(item, paused)
        }
        activeJobs[item.id] = job
    }

    private suspend fun executeDownloadInternal(item: DownloadItem, paused: AtomicBoolean) {
        updateItem(item.id) {
            it.copy(status = DownloadStatus.DOWNLOADING, errorMessage = null, updatedAtMs = System.currentTimeMillis())
        }
        syncForegroundService()
        try {
            val outFile = if (isHlsStream(item.streamUrl, item.mimeType)) {
                downloadHls(item, paused)
            } else {
                downloadDirectFile(item, paused)
            }

            if (paused.get()) return

            val actualBytes = if (outFile.extension.equals("m3u8", true)) {
                outFile.parentFile?.listFiles()?.sumOf { it.length() } ?: outFile.length()
            } else {
                outFile.length()
            }
            val subPath = downloadBestSubtitle(item)
            updateItem(item.id) { cur ->
                cur.copy(
                    status = DownloadStatus.COMPLETED,
                    bytesDownloaded = actualBytes,
                    totalBytes = actualBytes,
                    speedBytesPerSec = 0L,
                    etaSeconds = 0L,
                    filePath = outFile.absolutePath,
                    fileName = item.fileName,
                    subtitlePath = subPath,
                    errorMessage = null,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
            Logger.i(tag, "Download complete: ${item.fileName} (${formatBytes(actualBytes)})")
        } catch (_: CancellationException) {
            // Pause/cancel handled by caller
        } catch (e: Exception) {
            if (paused.get()) return
            Logger.e(tag, "Download failed for ${item.fileName}: ${e.message}", e)
            updateItem(item.id) { cur ->
                cur.copy(
                    status = DownloadStatus.FAILED,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    errorMessage = e.message?.take(120) ?: "Download failed",
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        } finally {
            activeJobs.remove(item.id)
            syncForegroundService()
        }
    }

    // ==========================================
    // DIRECT FILE MULTI-CONNECTION (IDM RANGE)
    // ==========================================

    private suspend fun downloadDirectFile(item: DownloadItem, paused: AtomicBoolean): File = coroutineScope {
        val tmpDir = tempDirFor(item.id).apply { mkdirs() }
        val partFile = File(tmpDir, "video.part")
        val rangesFile = File(tmpDir, "ranges.json")

        val (totalSize, acceptsRanges) = probeDirectLength(item.streamUrl, item.headers)
        val workerCount = if (acceptsRanges && totalSize > 2_000_000L) item.activeConnections else 1

        val ranges: MutableList<ChunkRange> = loadOrCreateRanges(rangesFile, totalSize, workerCount)
        val completedAtomic = AtomicLong(ranges.sumOf { (it.current - it.start).coerceAtLeast(0L) })

        val speedJob = startSpeedReporter(
            itemId = item.id,
            paused = paused,
            totalBytesProvider = { totalSize },
            bytesDoneProvider = { completedAtomic.get() },
            segmentsDoneProvider = { 0 },
            segmentsTotalProvider = { 0 }
        )

        try {
            if (workerCount > 1 && ranges.isNotEmpty()) {
                val workers = ranges.map { range ->
                    async(Dispatchers.IO) {
                        downloadChunkRange(
                            url = item.streamUrl,
                            headers = item.headers,
                            partFile = partFile,
                            range = range,
                            paused = paused,
                            onBytes = { delta -> completedAtomic.addAndGet(delta) },
                            onPersist = { saveRanges(rangesFile, ranges) }
                        )
                    }
                }
                workers.awaitAll()
            } else {
                // Single-stream fallback (overwrites or resumes if totalSize known)
                downloadSingleStream(
                    url = item.streamUrl,
                    headers = item.headers,
                    targetFile = partFile,
                    paused = paused,
                    onProgress = { totalWritten -> completedAtomic.set(totalWritten) }
                )
            }
        } finally {
            speedJob.cancel()
            saveRanges(rangesFile, ranges)
        }

        if (paused.get()) throw CancellationException("Paused")

        val outFile = File(baseDir, "${item.fileName}.mp4")
        if (outFile.exists()) outFile.delete()
        if (!partFile.renameTo(outFile)) {
            partFile.copyTo(outFile, overwrite = true)
            partFile.delete()
        }
        tmpDir.deleteRecursively()
        outFile
    }

    private fun probeDirectLength(url: String, headers: Map<String, String>): Pair<Long, Boolean> {
        // First try HEAD
        try {
            val headReq = buildRequest(url, headers).head().build()
            client.newCall(headReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val acceptRanges = resp.header("Accept-Ranges")?.contains("bytes", true) == true
                    if (len > 0L) return len to acceptRanges
                }
            }
        } catch (_: Exception) {}

        // Fallback: GET with Range: bytes=0-0
        return try {
            val rangeReq = buildRequest(url, headers)
                .header("Range", "bytes=0-0")
                .get()
                .build()
            client.newCall(rangeReq).execute().use { resp ->
                if (resp.code == 206) {
                    val cr = resp.header("Content-Range") ?: ""
                    val total = cr.substringAfter('/').toLongOrNull() ?: -1L
                    (total) to (total > 0L)
                } else {
                    val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    len to false
                }
            }
        } catch (_: Exception) {
            -1L to false
        }
    }

    private fun loadOrCreateRanges(file: File, totalBytes: Long, count: Int): MutableList<ChunkRange> {
        if (file.exists()) {
            val loaded = runCatching {
                val type = object : TypeToken<List<ChunkRange>>() {}.type
                gson.fromJson<List<ChunkRange>>(file.readText(), type)
            }.getOrNull()
            if (!loaded.isNullOrEmpty()) return loaded.toMutableList()
        }
        if (totalBytes <= 0L || count <= 1) return mutableListOf()
        val chunkSize = totalBytes / count
        return (0 until count).map { idx ->
            val s = idx * chunkSize
            val e = if (idx == count - 1) totalBytes - 1 else (s + chunkSize - 1)
            ChunkRange(index = idx, start = s, current = s, end = e)
        }.toMutableList()
    }

    @Synchronized
    private fun saveRanges(file: File, ranges: List<ChunkRange>) {
        if (ranges.isEmpty()) return
        runCatching { file.writeText(gson.toJson(ranges)) }
    }

    private fun downloadChunkRange(
        url: String,
        headers: Map<String, String>,
        partFile: File,
        range: ChunkRange,
        paused: AtomicBoolean,
        onBytes: (Long) -> Unit,
        onPersist: () -> Unit
    ) {
        if (range.current > range.end) return
        var attempt = 0
        val maxAttempts = 8
        while (attempt < maxAttempts && !paused.get() && range.current <= range.end) {
            try {
                awaitThrottleWindow(paused)
                val req = buildRequest(url, headers)
                    .header("Range", "bytes=${range.current}-${range.end}")
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 429 || resp.code == 503) {
                        val waitMs = parseRetryAfterMs(resp.header("Retry-After"))
                        signalGlobalThrottle(waitMs)
                        throw HttpRetryException(resp.code, waitMs, "HTTP ${resp.code}")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    if (range.current > 0L && resp.code != 206) {
                        throw IllegalStateException("Server ignored byte range (HTTP ${resp.code})")
                    }
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                    RandomAccessFile(partFile, "rw").use { raf ->
                        val buf = ByteArray(128 * 1024)
                        var sincePersist = 0L
                        stream.use { input ->
                            while (!paused.get() && range.current <= range.end) {
                                val remaining = (range.end - range.current + 1).toInt().coerceAtMost(buf.size)
                                val read = input.read(buf, 0, remaining)
                                if (read <= 0) break
                                raf.seek(range.current)
                                raf.write(buf, 0, read)
                                range.current += read
                                onBytes(read.toLong())
                                sincePersist += read
                                if (sincePersist >= 512 * 1024L) {
                                    sincePersist = 0L
                                    onPersist()
                                }
                            }
                        }
                    }
                    onPersist()
                    return
                }
            } catch (e: Exception) {
                if (paused.get()) return
                attempt++
                if (attempt >= maxAttempts) throw e
                val waitMs = if (e is HttpRetryException) {
                    e.retryAfterMs.coerceAtLeast(attempt * 1000L)
                } else {
                    (attempt * 900L).coerceAtMost(5000L)
                }
                sleepRespectingPause(waitMs, paused)
            }
        }
    }

    private fun downloadSingleStream(
        url: String,
        headers: Map<String, String>,
        targetFile: File,
        paused: AtomicBoolean,
        onProgress: (Long) -> Unit
    ) {
        val req = buildRequest(url, headers).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            val body = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
            BufferedOutputStream(FileOutputStream(targetFile), 256 * 1024).use { out ->
                val buf = ByteArray(128 * 1024)
                var written = 0L
                body.use { input ->
                    while (!paused.get()) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        written += read
                        onProgress(written)
                    }
                }
            }
        }
    }

    // ==========================================
    // HLS (.M3U8) 8-CONNECTION SEGMENT PIPELINE
    // ==========================================

    private suspend fun downloadHls(item: DownloadItem, paused: AtomicBoolean): File = coroutineScope {
        val tmpDir = tempDirFor(item.id).apply { mkdirs() }
        val parsed = resolveMediaPlaylist(item.streamUrl, item.headers)
        if (parsed.segments.isEmpty()) {
            throw IllegalStateException("Playlist contains no media segments")
        }

        val totalSegments = parsed.segments.size
        val initFile = File(tmpDir, "init.bin")
        if (parsed.initSegmentUrl != null && !initFile.exists()) {
            val initBytes = fetchBytesWithRetry(parsed.initSegmentUrl, item.headers, paused)
            initFile.writeBytes(initBytes)
        }

        // Count segments already completed (supports instant Resume)
        var initialBytes = if (initFile.exists()) initFile.length() else 0L
        var initialDone = 0
        parsed.segments.forEach { seg ->
            val okFile = File(tmpDir, segFilename(seg.index))
            if (okFile.exists() && okFile.length() > 0L) {
                initialDone++
                initialBytes += okFile.length()
            }
        }

        val bytesAtomic = AtomicLong(initialBytes)
        val segsDoneAtomic = AtomicInteger(initialDone)
        val nextSegIdx = AtomicInteger(0)

        val speedJob = startSpeedReporter(
            itemId = item.id,
            paused = paused,
            totalBytesProvider = {
                val done = segsDoneAtomic.get()
                val cur = bytesAtomic.get()
                if (done >= 3 && cur > 0L) (cur / done) * totalSegments else 0L
            },
            bytesDoneProvider = { bytesAtomic.get() },
            segmentsDoneProvider = { segsDoneAtomic.get() },
            segmentsTotalProvider = { totalSegments }
        )

        try {
            val workers = (0 until item.activeConnections).map {
                async(Dispatchers.IO) {
                    while (isActive && !paused.get()) {
                        val idx = nextSegIdx.getAndIncrement()
                        if (idx >= totalSegments) break
                        val seg = parsed.segments[idx]
                        val okFile = File(tmpDir, segFilename(seg.index))
                        if (okFile.exists() && okFile.length() > 0L) continue

                        var bytes = fetchBytesWithRetry(seg.url, item.headers, paused)
                        if (paused.get()) break

                        if (seg.keyInfo != null) {
                            bytes = decryptAes128(bytes, seg.keyInfo, seg.sequenceNumber)
                        }
                        if (!parsed.isFmp4) {
                            bytes = stripFakeImageHeader(bytes)
                        }

                        val partSeg = File(tmpDir, "${segFilename(seg.index)}.tmp")
                        partSeg.writeBytes(bytes)
                        if (okFile.exists()) okFile.delete()
                        if (!partSeg.renameTo(okFile)) {
                            partSeg.copyTo(okFile, overwrite = true)
                            partSeg.delete()
                        }

                        segsDoneAtomic.incrementAndGet()
                        bytesAtomic.addAndGet(bytes.size.toLong())
                    }
                }
            }
            workers.awaitAll()
        } finally {
            speedJob.cancel()
        }

        if (paused.get()) throw CancellationException("Paused")

        // Save as a local VOD HLS playlist + segments so ExoPlayer gets exact duration,
        // working seekbar scrubbing, and -10s / +10s controls cleanly without timestamp breaks.
        val segExt = if (parsed.isFmp4 || initFile.exists()) "m4s" else "ts"
        val hlsDir = File(baseDir, "${item.fileName}_hls")
        if (hlsDir.exists()) hlsDir.deleteRecursively()
        hlsDir.mkdirs()

        var hasInit = false
        if (initFile.exists() && initFile.length() > 0L) {
            val destInit = File(hlsDir, "init.mp4")
            if (!initFile.renameTo(destInit)) {
                initFile.copyTo(destInit, overwrite = true)
            }
            hasInit = true
        }

        val maxDurCeil = parsed.segments.maxOfOrNull { it.durationSec }
            ?.let { kotlin.math.ceil(it).toInt() }
            ?.coerceAtLeast(1) ?: 10

        val sb = StringBuilder()
        sb.appendLine("#EXTM3U")
        sb.appendLine("#EXT-X-VERSION:${if (hasInit) 6 else 3}")
        sb.appendLine("#EXT-X-TARGETDURATION:$maxDurCeil")
        sb.appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        sb.appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        if (hasInit) {
            sb.appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
        }

        parsed.segments.forEach { seg ->
            val srcSeg = File(tmpDir, segFilename(seg.index))
            if (!srcSeg.exists()) {
                throw IllegalStateException("Missing segment ${seg.index}")
            }
            val destSegName = "seg_${seg.index.toString().padStart(5, '0')}.$segExt"
            val destSeg = File(hlsDir, destSegName)
            if (!srcSeg.renameTo(destSeg)) {
                srcSeg.copyTo(destSeg, overwrite = true)
            }
            if (seg.hasDiscontinuityBefore) {
                sb.appendLine("#EXT-X-DISCONTINUITY")
            }
            val durStr = String.format(java.util.Locale.US, "%.3f", seg.durationSec.coerceAtLeast(0.1))
            sb.appendLine("#EXTINF:$durStr,")
            sb.appendLine(destSegName)
        }
        sb.appendLine("#EXT-X-ENDLIST")

        val playlistFile = File(hlsDir, "playlist.m3u8")
        playlistFile.writeText(sb.toString())

        tmpDir.deleteRecursively()
        playlistFile
    }

    private fun resolveMediaPlaylist(playlistUrl: String, headers: Map<String, String>): ParsedHlsPlaylist {
        val text = fetchTextWithRetry(playlistUrl, headers)
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

        // Master playlist? Pick highest bandwidth variant
        if (lines.any { it.startsWith("#EXT-X-STREAM-INF", true) }) {
            var bestBw = -1L
            var bestUri: String? = null
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF", true)) {
                    val bw = Regex("(?:^|[,\\s:])BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    var j = i + 1
                    while (j < lines.size && lines[j].startsWith("#")) j++
                    if (j < lines.size && bw >= bestBw) {
                        bestBw = bw
                        bestUri = resolveUri(playlistUrl, lines[j])
                    }
                    i = j + 1
                } else {
                    i++
                }
            }
            if (bestUri != null) {
                return resolveMediaPlaylist(bestUri, headers)
            }
        }

        var mediaSeq = 0L
        var initUri: String? = null
        var activeKey: HlsKeyInfo? = null
        var pendingDurationSec = 6.0
        var pendingDiscontinuity = false
        val segments = mutableListOf<HlsSegment>()
        val keyCache = HashMap<String, ByteArray>()

        lines.forEach { line ->
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", true) -> {
                    mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-DISCONTINUITY", true) && !line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE", true) -> {
                    pendingDiscontinuity = true
                }
                line.startsWith("#EXTINF:", true) -> {
                    pendingDurationSec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                        ?.takeIf { it > 0.0 } ?: 6.0
                }
                line.startsWith("#EXT-X-MAP:", true) -> {
                    val raw = extractAttr(line, "URI")
                    if (!raw.isNullOrBlank()) initUri = resolveUri(playlistUrl, raw)
                }
                line.startsWith("#EXT-X-KEY:", true) -> {
                    val method = extractAttr(line, "METHOD").orEmpty()
                    if (method.equals("NONE", true)) {
                        activeKey = null
                    } else if (method.equals("AES-128", true)) {
                        val keyUriRaw = extractAttr(line, "URI")
                        if (!keyUriRaw.isNullOrBlank()) {
                            val absKeyUri = resolveUri(playlistUrl, keyUriRaw)
                            val keyBytes = keyCache.getOrPut(absKeyUri) {
                                fetchBytesSync(absKeyUri, headers)
                            }
                            val ivRaw = extractAttr(line, "IV")
                            val ivBytes = parseHexIv(ivRaw)
                            activeKey = HlsKeyInfo(keyBytes, ivBytes)
                        }
                    }
                }
                !line.startsWith("#") -> {
                    val idx = segments.size
                    val absUrl = resolveUri(playlistUrl, line)
                    segments.add(
                        HlsSegment(
                            index = idx,
                            url = absUrl,
                            sequenceNumber = mediaSeq + idx,
                            keyInfo = activeKey,
                            durationSec = pendingDurationSec,
                            hasDiscontinuityBefore = pendingDiscontinuity
                        )
                    )
                    pendingDiscontinuity = false
                }
            }
        }

        return ParsedHlsPlaylist(
            initSegmentUrl = initUri,
            segments = segments,
            isFmp4 = initUri != null
        )
    }

    private fun extractAttr(tagLine: String, attrName: String): String? {
        val quoted = Regex("$attrName=\"([^\"]+)\"").find(tagLine)?.groupValues?.get(1)
        if (quoted != null) return quoted
        return Regex("$attrName=([^,\\s]+)").find(tagLine)?.groupValues?.get(1)
    }

    private fun parseHexIv(raw: String?): ByteArray? {
        if (raw.isNullOrBlank()) return null
        val hex = raw.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        if (hex.length != 32) return null
        return ByteArray(16) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }

    private fun decryptAes128(data: ByteArray, keyInfo: HlsKeyInfo, sequenceNumber: Long): ByteArray {
        val iv = keyInfo.explicitIv ?: ByteArray(16).also { buf ->
            var seq = sequenceNumber
            for (i in 15 downTo 8) {
                buf[i] = (seq and 0xff).toByte()
                seq = seq ushr 8
            }
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyInfo.keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    /** Strips fake PNG wrappers used by several embed CDNs while preserving MPEG-TS frames. */
    private fun stripFakeImageHeader(bytes: ByteArray): ByteArray {
        if (bytes.size > 400 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            val limit = minOf(bytes.size - 377, 65536)
            for (k in 8 until limit) {
                if (bytes[k] == 0x47.toByte() &&
                    bytes[k + 188] == 0x47.toByte() &&
                    bytes[k + 376] == 0x47.toByte()
                ) {
                    return bytes.copyOfRange(k, bytes.size)
                }
            }
        }
        return bytes
    }

    private fun fetchTextWithRetry(url: String, headers: Map<String, String>): String {
        val neverPaused = AtomicBoolean(false)
        val bytes = fetchBytesWithRetry(url, headers, neverPaused, maxAttempts = 5)
        return String(bytes, Charsets.UTF_8)
    }

    private fun fetchBytesWithRetry(
        url: String,
        headers: Map<String, String>,
        paused: AtomicBoolean,
        maxAttempts: Int = 8
    ): ByteArray {
        var attempt = 0
        while (true) {
            if (paused.get()) throw CancellationException("Paused")
            awaitThrottleWindow(paused)
            try {
                return fetchBytesSync(url, headers)
            } catch (e: Exception) {
                if (paused.get()) throw CancellationException("Paused")
                attempt++
                if (attempt >= maxAttempts) throw e
                val waitMs = if (e is HttpRetryException) {
                    e.retryAfterMs.coerceAtLeast(attempt * 1000L)
                } else {
                    (attempt * 800L).coerceAtMost(5000L)
                }
                sleepRespectingPause(waitMs, paused)
            }
        }
    }

    private fun awaitThrottleWindow(paused: AtomicBoolean) {
        val wait = throttleUntilMs - System.currentTimeMillis()
        if (wait > 0L && !paused.get()) {
            sleepRespectingPause(wait.coerceAtMost(6000L), paused)
        }
    }

    private fun signalGlobalThrottle(durationMs: Long) {
        val target = System.currentTimeMillis() + durationMs.coerceIn(500L, 6000L)
        if (target > throttleUntilMs) throttleUntilMs = target
    }

    private fun parseRetryAfterMs(headerVal: String?): Long {
        val sec = headerVal?.trim()?.toLongOrNull() ?: return 1500L
        return (sec * 1000L).coerceIn(800L, 8000L)
    }

    private fun sleepRespectingPause(durationMs: Long, paused: AtomicBoolean) {
        var remaining = durationMs
        while (remaining > 0L && !paused.get()) {
            val step = remaining.coerceAtMost(200L)
            Thread.sleep(step)
            remaining -= step
        }
    }

    private fun fetchBytesSync(url: String, headers: Map<String, String>): ByteArray {
        val req = buildRequest(url, headers).get().build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 429 || resp.code == 503) {
                val waitMs = parseRetryAfterMs(resp.header("Retry-After"))
                signalGlobalThrottle(waitMs)
                throw HttpRetryException(resp.code, waitMs, "HTTP ${resp.code} on ${url.take(80)}")
            }
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} on ${url.take(80)}")
            return resp.body?.bytes() ?: throw IllegalStateException("Empty response body")
        }
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request.Builder {
        val builder = Request.Builder().url(url)
        var hasUa = false
        headers.forEach { (k, v) ->
            if (k.equals("User-Agent", true)) hasUa = true
            builder.header(k, v)
        }
        if (!hasUa) {
            builder.header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; SM-S911B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
        }
        return builder
    }

    private fun downloadBestSubtitle(item: DownloadItem): String? {
        val best = item.subtitles.firstOrNull {
            it.language.startsWith("en", true) || it.label.contains("english", true)
        } ?: item.subtitles.firstOrNull() ?: return null
        return runCatching {
            val bytes = fetchBytesSync(best.url, emptyMap())
            if (bytes.size < 20) return null
            val ext = if (best.format.equals("vtt", true) || best.url.contains(".vtt", true)) "vtt" else "srt"
            val subFile = File(baseDir, "${item.fileName}.$ext")
            subFile.writeBytes(bytes)
            subFile.absolutePath
        }.getOrNull()
    }

    private fun startSpeedReporter(
        itemId: String,
        paused: AtomicBoolean,
        totalBytesProvider: () -> Long,
        bytesDoneProvider: () -> Long,
        segmentsDoneProvider: () -> Int,
        segmentsTotalProvider: () -> Int
    ): Job = scope.launch {
        var lastBytes = bytesDoneProvider()
        var lastAt = System.currentTimeMillis()
        var emaSpeed = 0L

        while (isActive && !paused.get()) {
            delay(350L)
            if (paused.get()) break
            val now = System.currentTimeMillis()
            val curBytes = bytesDoneProvider()
            val dtMs = (now - lastAt).coerceAtLeast(1L)
            val instSpeed = ((curBytes - lastBytes).coerceAtLeast(0L) * 1000L) / dtMs
            emaSpeed = if (emaSpeed <= 0L) instSpeed else (emaSpeed * 6 + instSpeed * 4) / 10
            lastBytes = curBytes
            lastAt = now

            val estTotal = totalBytesProvider().coerceAtLeast(0L)
            val eta = if (emaSpeed > 1024L && estTotal > curBytes) {
                (estTotal - curBytes) / emaSpeed
            } else -1L

            updateItem(itemId) { cur ->
                if (cur.status != DownloadStatus.DOWNLOADING) cur
                else cur.copy(
                    bytesDownloaded = curBytes,
                    totalBytes = if (estTotal > 0L) estTotal else cur.totalBytes,
                    segmentsDone = segmentsDoneProvider(),
                    segmentsTotal = segmentsTotalProvider(),
                    speedBytesPerSec = emaSpeed,
                    etaSeconds = eta,
                    updatedAtMs = now
                )
            }
        }
    }

    private fun resolveUri(baseUrl: String, ref: String): String {
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        return URI(baseUrl).resolve(ref).toString()
    }

    private fun tempDirFor(id: String): File = File(baseDir, ".tmp_$id")
    private fun segFilename(index: Int): String = "seg_${index.toString().padStart(5, '0')}.ok"

    private fun sanitizeFilename(raw: String): String =
        raw.replace(Regex("[\\\\/*?:\"<>|\\r\\n\\t]+"), " ")
            .trim()
            .replace(Regex("\\s+"), " ")
            .take(80)
            .ifBlank { "stream_video" }

    private fun syncForegroundService() {
        val hasActive = _downloads.value.any {
            it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED
        }
        DownloadForegroundService.sync(appContext, hasActive)
    }

    private fun upsertItem(item: DownloadItem) {
        synchronized(stateLock) {
            val list = _downloads.value.filterNot { it.id == item.id }.toMutableList()
            list.add(0, item)
            _downloads.value = list
            saveIndexLocked()
        }
        syncForegroundService()
    }

    private fun updateItem(id: String, transform: (DownloadItem) -> DownloadItem) {
        synchronized(stateLock) {
            var changed = false
            val updated = _downloads.value.map {
                if (it.id == id) {
                    changed = true
                    transform(it)
                } else it
            }
            if (changed) {
                _downloads.value = updated
                saveIndexLocked()
            }
        }
    }

    private fun loadPersistedDownloads() {
        synchronized(stateLock) {
            if (!indexFile.exists()) return
            val loaded = runCatching {
                val type = object : TypeToken<List<DownloadItem>>() {}.type
                gson.fromJson<List<DownloadItem>>(indexFile.readText(), type)
            }.getOrNull().orEmpty()

            _downloads.value = loaded.map { item ->
                when (item.status) {
                    DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED ->
                        item.copy(status = DownloadStatus.PAUSED, speedBytesPerSec = 0L, etaSeconds = -1L)
                    DownloadStatus.COMPLETED -> {
                        if (item.filePath.isNotBlank() && File(item.filePath).exists()) item
                        else item.copy(status = DownloadStatus.FAILED, errorMessage = "File missing")
                    }
                    else -> item
                }
            }
            saveIndexLocked()
        }
    }

    private fun saveIndexLocked() {
        runCatching {
            val tmp = File(baseDir, "downloads_index.json.tmp")
            tmp.writeText(gson.toJson(_downloads.value))
            if (indexFile.exists()) indexFile.delete()
            tmp.renameTo(indexFile)
        }
    }

    companion object {
        const val DEFAULT_CONNECTIONS = 12

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            val gb = mb / 1024.0
            return when {
                gb >= 1.0 -> String.format("%.2f GB", gb)
                mb >= 1.0 -> String.format("%.1f MB", mb)
                else -> String.format("%.0f KB", kb)
            }
        }

        fun formatSpeed(bytesPerSec: Long): String {
            if (bytesPerSec <= 0L) return "0 KB/s"
            val mb = bytesPerSec / (1024.0 * 1024.0)
            return if (mb >= 1.0) String.format("%.1f MB/s", mb)
            else String.format("%.0f KB/s", bytesPerSec / 1024.0)
        }

        fun formatEta(seconds: Long): String {
            if (seconds < 0L) return ""
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            val s = seconds % 60
            return when {
                h > 0 -> "${h}h ${m}m left"
                m > 0 -> "${m}m ${s}s left"
                else -> "${s}s left"
            }
        }
    }
}
