package com.victor.stream.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.victor.stream.di.ServiceLocator
import com.victor.stream.domain.EpisodeRef
import com.victor.stream.domain.MediaItemModel
import com.victor.stream.domain.MediaKind
import com.victor.stream.domain.PlayOrigin
import com.victor.stream.domain.PlaybackSession
import com.victor.stream.domain.ResolvePlan
import com.victor.stream.domain.ResolvedStream
import com.victor.stream.domain.ResolverEvent
import com.victor.stream.download.DownloadItem
import com.victor.stream.download.DownloadManager
import com.victor.stream.download.DownloadStatus
import com.victor.stream.download.StreamQualityOption
import com.victor.stream.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Dialog shown when clicking Download inside a poster / details page / episode / full season.
 * Scans working servers, probes quality options + file sizes, and starts either a single
 * download or a full-season queue that automatically matches the selected quality.
 */
@Composable
fun DownloadServerPickerDialog(
    media: MediaItemModel,
    episode: EpisodeRef?,
    seasonEpisodes: List<EpisodeRef> = emptyList(),
    initialSeasonMode: Boolean = false,
    onDismiss: () -> Unit,
    onPlayOffline: (PlaybackSession) -> Unit
) {
    val t = AppTheme.c
    val dlContext = LocalContext.current
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val downloads by ServiceLocator.downloadManager.downloads.collectAsState()

    var loadedSeasonEpisodes by remember(media.id, episode?.seasonNumber, seasonEpisodes) {
        mutableStateOf(seasonEpisodes)
    }
    LaunchedEffect(media.id, media.isSeries, episode?.seasonNumber, seasonEpisodes) {
        if (media.isSeries && loadedSeasonEpisodes.isEmpty()) {
            val sNum = episode?.seasonNumber ?: 1
            val fetched = runCatching {
                ServiceLocator.catalogRepository.fetchSeasonEpisodes(media, sNum)
            }.getOrDefault(emptyList())
            if (fetched.isNotEmpty()) {
                loadedSeasonEpisodes = fetched
            }
        }
    }

    val hasSeasonOption = media.isSeries && loadedSeasonEpisodes.size > 1
    var isSeasonMode by remember(media.id, initialSeasonMode) {
        mutableStateOf(initialSeasonMode && media.isSeries)
    }
    LaunchedEffect(hasSeasonOption, initialSeasonMode) {
        if (initialSeasonMode && hasSeasonOption) isSeasonMode = true
    }

    val probeEpisode = remember(episode, loadedSeasonEpisodes, isSeasonMode, media.isSeries) {
        when {
            !media.isSeries -> null
            isSeasonMode -> loadedSeasonEpisodes.minByOrNull { it.episodeNumber }
                ?: episode
                ?: EpisodeRef(1, 1, "Episode 1")
            episode != null -> episode
            else -> loadedSeasonEpisodes.minByOrNull { it.episodeNumber } ?: EpisodeRef(1, 1, "Episode 1")
        }
    }

    val targetId = ServiceLocator.downloadManager.buildDownloadId(media.id, probeEpisode)
    val existingDownload = downloads.firstOrNull { it.id == targetId }
    val seasonCount = loadedSeasonEpisodes.size
    val seasonNumberDisplay = probeEpisode?.seasonNumber ?: 1

    var scanGeneration by remember { mutableIntStateOf(0) }
    var isScanning by remember { mutableStateOf(true) }
    var scanStatusText by remember { mutableStateOf("Scanning working servers...") }
    var currentPlan by remember { mutableStateOf<ResolvePlan?>(null) }
    val foundStreams = remember { mutableStateListOf<ResolvedStream>() }
    val failedLabels = remember { mutableStateListOf<String>() }
    val qualityMap = remember { mutableStateMapOf<String, List<StreamQualityOption>>() }
    val probingProviders = remember { mutableStateMapOf<String, Boolean>() }
    var queuedSeasonNotice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(media.id, probeEpisode?.seasonNumber, probeEpisode?.episodeNumber, scanGeneration) {
        foundStreams.clear()
        failedLabels.clear()
        qualityMap.clear()
        probingProviders.clear()
        isScanning = true
        scanStatusText = "Checking available servers..."

        try {
            val plan = ServiceLocator.resolveStreamUseCase.buildPlan(media = media, episode = probeEpisode)
            currentPlan = plan
            if (plan.candidates.isEmpty()) {
                scanStatusText = "No servers configured for this title."
                isScanning = false
                return@LaunchedEffect
            }

            ServiceLocator.resolveStreamUseCase.resolve(plan, harvestAll = true).collect { event ->
                when (event) {
                    is ResolverEvent.Progress -> {
                        scanStatusText = "Checking ${event.label} (${event.index}/${event.total})..."
                    }
                    is ResolverEvent.Captured -> {
                        val stream = event.stream
                        if (foundStreams.none { it.providerId == stream.providerId }) {
                            foundStreams.add(stream)
                            probingProviders[stream.providerId] = true
                            scope.launch {
                                val opts = runCatching {
                                    ServiceLocator.downloadManager.probeStreamQualities(stream)
                                }.getOrDefault(
                                    listOf(
                                        StreamQualityOption(
                                            id = "original",
                                            label = "Original",
                                            height = 0,
                                            bitrateBps = 0L,
                                            estimatedBytes = -1L,
                                            variantUrl = stream.streamUrl
                                        )
                                    )
                                )
                                qualityMap[stream.providerId] = opts
                                probingProviders[stream.providerId] = false
                            }
                        }
                    }
                    is ResolverEvent.CandidateFailed -> {
                        val label = plan.candidates.firstOrNull { it.providerId == event.providerId }?.label
                            ?: event.providerId
                        if (label !in failedLabels) failedLabels.add(label)
                    }
                    is ResolverEvent.AllExhausted -> {
                        isScanning = false
                    }
                }
            }
            isScanning = false
        } catch (_: CancellationException) {
            // Cancelled on close or re-scan
        } finally {
            isScanning = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (isScanning) {
                ServiceLocator.streamResolver.cancelActive()
            }
        }
    }

    Dialog(
        onDismissRequest = {
            if (isScanning) ServiceLocator.streamResolver.cancelActive()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .widthIn(max = 580.dp)
                .heightIn(max = 680.dp)
                .liquidGlass(RoundedCornerShape(28.dp), elevated = true)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val subtitle = when {
                        isSeasonMode && hasSeasonOption ->
                            "${media.title} · Season $seasonNumberDisplay ($seasonCount Episodes)"
                        probeEpisode != null ->
                            "${media.title} · S${probeEpisode.seasonNumber}:E${probeEpisode.episodeNumber}"
                        else -> media.title
                    }
                    Text(
                        text = if (isSeasonMode && hasSeasonOption) "Download Full Season" else "Download (${DownloadManager.DEFAULT_CONNECTIONS}× Fast Mode)",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = subtitle,
                        color = t.textSecondary,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = {
                        if (isScanning) ServiceLocator.streamResolver.cancelActive()
                        onDismiss()
                    },
                    modifier = Modifier
                        .size(36.dp)
                        .tvFocusHighlight(CircleShape)
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                }
            }

            // Single Episode vs Full Season toggle for series/anime
            if (hasSeasonOption) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val epLabel = probeEpisode?.let { "This Episode (E${it.episodeNumber})" } ?: "Episode 1"
                    DownloadSectionPill(
                        text = epLabel,
                        selected = !isSeasonMode,
                        onClick = { isSeasonMode = false }
                    )
                    DownloadSectionPill(
                        text = "Full Season $seasonNumberDisplay ($seasonCount Eps)",
                        selected = isSeasonMode,
                        onClick = { isSeasonMode = true }
                    )
                }
            }

            if (isSeasonMode && hasSeasonOption) {
                Text(
                    text = "Pick a server & quality once — all $seasonCount episodes will download automatically in matching quality.",
                    color = Color(0xFFB3B3B3),
                    fontSize = 11.sp
                )
            }

            if (queuedSeasonNotice != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x2A4CAF50))
                        .border(1.dp, Color(0xFF4CAF50), RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = queuedSeasonNotice!!,
                        color = Color(0xFFA5D6A7),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Done",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFF4CAF50))
                            .clickable { onDismiss() }
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }

            // Live card if single item already active / paused / completed
            if (!isSeasonMode && existingDownload != null) {
                DownloadProgressCard(
                    item = existingDownload,
                    compact = true,
                    onPause = { ServiceLocator.downloadManager.pauseDownload(existingDownload.id) },
                    onResume = { ServiceLocator.downloadManager.resumeDownload(existingDownload.id) },
                    onDelete = { ServiceLocator.downloadManager.deleteDownload(existingDownload.id) },
                    onPlayOffline = {
                        val offline = ServiceLocator.downloadManager.toOfflineStream(existingDownload)
                        if (offline != null) {
                            val plan = currentPlan ?: ResolvePlan(media, probeEpisode, emptyList())
                            val session = PlaybackSession(
                                id = UUID.randomUUID().toString(),
                                media = existingDownload.media,
                                episode = existingDownload.episode,
                                plan = plan,
                                stream = offline,
                                startAtMs = 0L,
                                origin = PlayOrigin.USER_PICK
                            )
                            ServiceLocator.sessionStore.put(session)
                            onDismiss()
                            onPlayOffline(session)
                        }
                    }
                )
            }

            // Scanning bar
            if (isScanning) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x14FFFFFF))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    CircularProgressIndicator(
                        color = t.accent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = scanStatusText,
                        color = Color(0xFFE0E0E0),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (foundStreams.isEmpty()) {
                            "No working servers found"
                        } else {
                            "Working Servers (${foundStreams.size})"
                        },
                        color = if (foundStreams.isEmpty()) Color(0xFFFF8A80) else Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .tvFocusHighlight(RoundedCornerShape(50))
                            .springPress()
                            .liquidGlass(RoundedCornerShape(50), elevation = 4.dp)
                            .clickable { scanGeneration++ }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Rescan",
                            tint = Color.White,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = "Rescan",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }

            // Working servers list with compact quality + estimated size pills
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(foundStreams, key = { it.providerId }) { stream ->
                    val qualities = qualityMap[stream.providerId].orEmpty()
                    val isProbingSize = probingProviders[stream.providerId] == true
                    val isActiveOnServer = existingDownload != null &&
                        existingDownload.providerId == stream.providerId &&
                        existingDownload.status == DownloadStatus.DOWNLOADING

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(if (isActiveOnServer) Color(0x28FFFFFF) else Color(0x14FFFFFF))
                            .border(
                                1.dp,
                                if (isActiveOnServer) t.accent else Color(0x26FFFFFF),
                                RoundedCornerShape(18.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stream.serverLabel,
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (isProbingSize) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    CircularProgressIndicator(
                                        color = t.accent,
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(12.dp)
                                    )
                                    Text("Sizing...", color = Color(0xFFB3B3B3), fontSize = 10.sp, maxLines = 1)
                                }
                            } else {
                                Text(
                                    text = "${stream.mimeType.name} · ${DownloadManager.DEFAULT_CONNECTIONS}×",
                                    color = Color(0xFF4CAF50),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .background(Color(0x1F4CAF50))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                )
                            }
                        }

                        // Quality + Size options row
                        val displayQualities = if (qualities.isNotEmpty()) {
                            qualities
                        } else if (!isProbingSize) {
                            listOf(
                                StreamQualityOption(
                                    id = "default",
                                    label = "Original",
                                    height = 0,
                                    bitrateBps = 0L,
                                    estimatedBytes = -1L,
                                    variantUrl = stream.streamUrl
                                )
                            )
                        } else {
                            emptyList()
                        }

                        if (displayQualities.isNotEmpty()) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                            ) {
                                displayQualities.forEach { qOpt ->
                                    val sizeLabel = if (qOpt.estimatedBytes > 0L) {
                                        if (isSeasonMode && seasonCount > 1) {
                                            "~${DownloadManager.formatBytes(qOpt.estimatedBytes)}/ep (~${DownloadManager.formatBytes(qOpt.estimatedBytes * seasonCount)})"
                                        } else {
                                            DownloadManager.formatBytes(qOpt.estimatedBytes)
                                        }
                                    } else {
                                        "Auto size"
                                    }

                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        modifier = Modifier
                                            .tvFocusHighlight(RoundedCornerShape(12.dp))
                                            .springPress()
                                            .accentGlassPill(RoundedCornerShape(12.dp), elevation = 6.dp)
                                            .clickable {
                                                if (Build.VERSION.SDK_INT >= 33 &&
                                                    ContextCompat.checkSelfPermission(dlContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                                ) {
                                                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                                }
                                                ServiceLocator.streamResolver.cancelActive()
                                                if (isSeasonMode && hasSeasonOption && probeEpisode != null) {
                                                    ServiceLocator.downloadManager.startSeasonDownload(
                                                        media = media,
                                                        episodes = loadedSeasonEpisodes,
                                                        firstEpisode = probeEpisode,
                                                        firstStream = stream,
                                                        preferredQuality = qOpt,
                                                        connections = DownloadManager.DEFAULT_CONNECTIONS
                                                    )
                                                    queuedSeasonNotice = "Queued $seasonCount episodes (${qOpt.label}). Check Downloads!"
                                                } else {
                                                    ServiceLocator.downloadManager.startDownload(
                                                        media = media,
                                                        episode = probeEpisode,
                                                        stream = stream,
                                                        connections = DownloadManager.DEFAULT_CONNECTIONS,
                                                        quality = qOpt
                                                    )
                                                }
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Download,
                                            contentDescription = "Download ${qOpt.label}",
                                            tint = t.onAccent,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Text(
                                            text = "${qOpt.label} · $sizeLabel",
                                            color = t.onAccent,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (failedLabels.isNotEmpty() && !isScanning) {
                    item {
                        Text(
                            text = "Unavailable: ${failedLabels.joinToString(", ")}",
                            color = Color(0xFF8C8C8C),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private data class DownloadMediaGroup(
    val media: MediaItemModel,
    val items: List<DownloadItem>
) {
    val completedCount: Int get() = items.count { it.status == DownloadStatus.COMPLETED }
    val downloadingCount: Int get() = items.count { it.status == DownloadStatus.DOWNLOADING || it.status == DownloadStatus.QUEUED }
    val pausedCount: Int get() = items.count { it.status == DownloadStatus.PAUSED }
    val failedCount: Int get() = items.count { it.status == DownloadStatus.FAILED }
    val totalDownloadedBytes: Long get() = items.sumOf { it.bytesDownloaded }
    val overallProgress: Float
        get() = if (items.isEmpty()) 0f else items.map { it.progressFraction }.average().toFloat()
    val qualityBadge: String?
        get() = items.firstOrNull { !it.qualityLabel.isNullOrBlank() }?.qualityLabel
}

/**
 * Downloads Hub:
 * - Just two sections: "Movies & TV" and "Anime"
 * - Shows poster tiles first; tapping any poster opens inside that Movie / Show / Anime
 *   with Play Offline, Pause/Resume/Retry, and Delete controls.
 */
@Composable
fun DownloadsScreen(
    isTv: Boolean,
    phoneTopInset: Dp,
    phoneBottomInset: Dp,
    onPlayOffline: (PlaybackSession) -> Unit
) {
    val t = AppTheme.c
    val dlContext = LocalContext.current
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val downloads by ServiceLocator.downloadManager.downloads.collectAsState()

    var selectedSection by rememberSaveable { mutableStateOf("Movies & TV") }
    var selectedMediaId by rememberSaveable { mutableStateOf<Int?>(null) }

    val animeDownloads = remember(downloads) {
        downloads.filter { it.media.isAnime || it.media.kind == MediaKind.ANIME }
    }
    val moviesTvDownloads = remember(downloads) {
        downloads.filterNot { it.media.isAnime || it.media.kind == MediaKind.ANIME }
    }

    val animeGroups = remember(animeDownloads) {
        animeDownloads.groupBy { it.media.id }.values.map { list ->
            DownloadMediaGroup(
                media = list.first().media,
                items = list.sortedWith(
                    compareBy<DownloadItem>({ it.episode?.seasonNumber ?: 0 }, { it.episode?.episodeNumber ?: 0 })
                )
            )
        }
    }
    val moviesTvGroups = remember(moviesTvDownloads) {
        moviesTvDownloads.groupBy { it.media.id }.values.map { list ->
            DownloadMediaGroup(
                media = list.first().media,
                items = list.sortedWith(
                    compareBy<DownloadItem>({ it.episode?.seasonNumber ?: 0 }, { it.episode?.episodeNumber ?: 0 })
                )
            )
        }
    }

    val selectedGroup = remember(downloads, selectedMediaId) {
        val targetId = selectedMediaId ?: return@remember null
        val matching = downloads.filter { it.media.id == targetId }
        if (matching.isEmpty()) null
        else DownloadMediaGroup(
            media = matching.first().media,
            items = matching.sortedWith(
                compareBy<DownloadItem>({ it.episode?.seasonNumber ?: 0 }, { it.episode?.episodeNumber ?: 0 })
            )
        )
    }

    LaunchedEffect(selectedMediaId, selectedGroup) {
        if (selectedMediaId != null && selectedGroup == null) {
            selectedMediaId = null
        }
    }

    BackHandler(enabled = selectedGroup != null) {
        selectedMediaId = null
    }

    if (selectedGroup != null) {
        DownloadTitleInsideView(
            group = selectedGroup,
            isTv = isTv,
            phoneTopInset = phoneTopInset,
            phoneBottomInset = phoneBottomInset,
            onBack = { selectedMediaId = null },
            onPlayOffline = onPlayOffline
        )
        return
    }

    val activeGroups = if (selectedSection == "Anime") animeGroups else moviesTvGroups

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                top = if (isTv) 16.dp else phoneTopInset,
                bottom = phoneBottomInset,
                start = 16.dp,
                end = 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isTv) {
            Text(
                text = "Downloads",
                color = t.textPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.statusBarsPadding()
            )
        }

        // Just two sections: Movies & TV and Anime
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            DownloadSectionPill(
                text = "Movies & TV (${moviesTvGroups.size})",
                selected = selectedSection == "Movies & TV",
                onClick = { selectedSection = "Movies & TV" }
            )
            DownloadSectionPill(
                text = "Anime (${animeGroups.size})",
                selected = selectedSection == "Anime",
                onClick = { selectedSection = "Anime" }
            )
        }

        if (activeGroups.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Download,
                        contentDescription = null,
                        tint = Color(0xFF6E6E6E),
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = if (selectedSection == "Anime") "No downloaded anime yet" else "No downloaded movies or shows yet",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = "Open any title or season and tap Download to choose quality and save offline.",
                        color = Color(0xFF9A9A9A),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (isTv) 136.dp else 112.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 20.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                gridItems(activeGroups, key = { it.media.id }) { group ->
                    DownloadPosterTile(
                        group = group,
                        onClick = { selectedMediaId = group.media.id }
                    )
                }
            }
        }
    }
}

@Composable
private fun DownloadPosterTile(
    group: DownloadMediaGroup,
    onClick: () -> Unit
) {
    val t = AppTheme.c
    val media = group.media
    val isSeries = media.isSeries || group.items.any { it.episode != null }
    val allCompleted = group.completedCount == group.items.size && group.items.isNotEmpty()
    val isActive = group.downloadingCount > 0

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusHighlight(RoundedCornerShape(10.dp), focusedScale = 1.05f)
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF181818))
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
        ) {
            AsyncImage(
                model = media.posterUrl,
                contentDescription = media.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF222222))
            )

            // Bottom readability gradient
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            1f to Color(0xEC000000)
                        )
                    )
            )

            // Top-left status / count badge
            val topBadgeText = when {
                isSeries && allCompleted -> "${group.items.size} EPS ✓"
                isSeries -> "${group.completedCount}/${group.items.size} EPS"
                allCompleted -> "SAVED"
                isActive -> "${(group.overallProgress * 100).toInt()}%"
                group.failedCount > 0 -> "RETRY"
                else -> "PAUSED"
            }
            val topBadgeColor = when {
                allCompleted -> Color(0xCC2E7D32)
                isActive -> t.accent
                group.failedCount > 0 -> Color(0xCC8E2424)
                else -> Color(0xB8000000)
            }
            Text(
                text = topBadgeText,
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(topBadgeColor)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            )

            // Top-right quality badge (e.g. 720p, 1080p)
            val qLabel = group.qualityBadge
            if (!qLabel.isNullOrBlank()) {
                Text(
                    text = qLabel,
                    color = Color.White,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0xB8000000))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }

            // Title + size at bottom of poster
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = media.title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val subLine = when {
                    isActive -> "Downloading ${(group.overallProgress * 100).toInt()}%"
                    group.totalDownloadedBytes > 0L -> DownloadManager.formatBytes(group.totalDownloadedBytes)
                    else -> "Queued"
                }
                Text(
                    text = subLine,
                    color = if (allCompleted) Color(0xFF81C784) else Color(0xFFD0D0D0),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (isActive) {
                LinearProgressIndicator(
                    progress = { group.overallProgress },
                    color = t.accent,
                    trackColor = Color(0x44FFFFFF),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .align(Alignment.BottomCenter)
                )
            }
        }
    }
}

@Composable
private fun DownloadTitleInsideView(
    group: DownloadMediaGroup,
    isTv: Boolean,
    phoneTopInset: Dp,
    phoneBottomInset: Dp,
    onBack: () -> Unit,
    onPlayOffline: (PlaybackSession) -> Unit
) {
    val t = AppTheme.c
    val media = group.media
    val isSingleMovie = !media.isSeries && group.items.size == 1 && group.items.first().episode == null

    fun playItemOffline(item: DownloadItem) {
        val offline = ServiceLocator.downloadManager.toOfflineStream(item) ?: return
        val session = PlaybackSession(
            id = UUID.randomUUID().toString(),
            media = item.media,
            episode = item.episode,
            plan = ResolvePlan(item.media, item.episode, emptyList()),
            stream = offline,
            startAtMs = 0L,
            origin = PlayOrigin.USER_PICK
        )
        ServiceLocator.sessionStore.put(session)
        onPlayOffline(session)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                top = if (isTv) 16.dp else phoneTopInset,
                bottom = phoneBottomInset,
                start = 16.dp,
                end = 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Back bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .then(if (isTv) Modifier.statusBarsPadding() else Modifier)
                .fillMaxWidth()
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .tvFocusHighlight(RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .background(Color(0x1FFFFFFF))
                    .clickable(onClick = onBack)
                    .padding(horizontal = 12.dp, vertical = 7.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(16.dp)
                )
                Text("Downloads", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(
                text = media.title,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }

        // Poster + metadata summary banner
        Row(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0x18FFFFFF))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(14.dp))
                .padding(12.dp)
        ) {
            AsyncImage(
                model = media.posterUrl,
                contentDescription = media.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .width(82.dp)
                    .height(122.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF202020))
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = media.title,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val typeText = when {
                    media.isAnime && media.isSeries -> "Anime Series"
                    media.isAnime -> "Anime Movie"
                    media.isSeries -> "TV Series"
                    else -> "Movie"
                }
                val qText = group.qualityBadge?.let { " · $it" }.orEmpty()
                Text(
                    text = "${media.releaseYear.take(4)} · $typeText$qText",
                    color = Color(0xFFB3B3B3),
                    fontSize = 12.sp
                )
                val summaryText = if (isSingleMovie) {
                    val only = group.items.first()
                    if (only.status == DownloadStatus.COMPLETED) {
                        "Ready to watch offline · ${DownloadManager.formatBytes(only.bytesDownloaded)}"
                    } else {
                        "${(only.progressFraction * 100).toInt()}% · ${DownloadManager.formatBytes(only.bytesDownloaded)}"
                    }
                } else {
                    "${group.completedCount}/${group.items.size} episodes saved · ${DownloadManager.formatBytes(group.totalDownloadedBytes)}"
                }
                Text(
                    text = summaryText,
                    color = if (group.completedCount == group.items.size) Color(0xFF4CAF50) else t.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )

                // Single Movie large Play Offline button right inside the card header
                if (isSingleMovie && group.items.first().status == DownloadStatus.COMPLETED) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier
                            .padding(top = 4.dp)
                            .fillMaxWidth()
                            .tvFocusHighlight(RoundedCornerShape(50))
                            .clip(RoundedCornerShape(50))
                            .background(t.accentGradient)
                            .clickable { playItemOffline(group.items.first()) }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Play Offline",
                            tint = t.onAccent,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Play Offline",
                            color = t.onAccent,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                }
            }
        }

        // Bulk controls for Shows / Anime
        if (!isSingleMovie) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState())
            ) {
                if (group.downloadingCount > 0) {
                    DownloadActionChip(
                        icon = Icons.Filled.Pause,
                        label = "Pause All",
                        highlighted = false,
                        onClick = { ServiceLocator.downloadManager.pauseMediaDownloads(media.id) }
                    )
                }
                if (group.pausedCount > 0 || group.failedCount > 0) {
                    DownloadActionChip(
                        icon = Icons.Filled.PlayArrow,
                        label = "Resume All",
                        highlighted = true,
                        onClick = { ServiceLocator.downloadManager.resumeMediaDownloads(media.id) }
                    )
                }
                DownloadActionChip(
                    icon = Icons.Filled.Delete,
                    label = "Delete All",
                    highlighted = false,
                    onClick = {
                        ServiceLocator.downloadManager.deleteMediaDownloads(media.id)
                        onBack()
                    }
                )
            }
        }

        // List of Movie file or Episode files
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(bottom = 20.dp)
        ) {
            items(group.items, key = { it.id }) { item ->
                DownloadProgressCard(
                    item = item,
                    compact = true,
                    onPause = { ServiceLocator.downloadManager.pauseDownload(item.id) },
                    onResume = { ServiceLocator.downloadManager.resumeDownload(item.id) },
                    onDelete = { ServiceLocator.downloadManager.deleteDownload(item.id) },
                    onPlayOffline = { playItemOffline(item) }
                )
            }
        }
    }
}

@Composable
fun DownloadProgressCard(
    item: DownloadItem,
    compact: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onPlayOffline: () -> Unit
) {
    val t = AppTheme.c
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlass(RoundedCornerShape(22.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!compact) {
                AsyncImage(
                    model = item.media.posterUrl,
                    contentDescription = item.media.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(52.dp)
                        .height(74.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF202020))
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val titleLine = if (item.episode != null) {
                    "S${item.episode.seasonNumber}:E${item.episode.episodeNumber} · ${item.episode.title}"
                } else {
                    item.media.title
                }
                Text(
                    text = titleLine,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val qTag = item.qualityLabel?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
                Text(
                    text = "$qTag${item.serverLabel} · ${item.activeConnections} connections",
                    color = Color(0xFFB3B3B3),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val statusLine = when (item.status) {
                    DownloadStatus.QUEUED -> item.errorMessage?.takeIf { it.isNotBlank() } ?: "Queued..."
                    DownloadStatus.DOWNLOADING -> {
                        if (item.errorMessage?.startsWith("Resolving") == true) {
                            item.errorMessage
                        } else {
                            val pct = (item.progressFraction * 100).toInt()
                            val segPart = if (item.segmentsTotal > 0) " (${item.segmentsDone}/${item.segmentsTotal})" else ""
                            val sizePart = if (item.totalBytes > 0L) {
                                "${DownloadManager.formatBytes(item.bytesDownloaded)} / ${DownloadManager.formatBytes(item.totalBytes)}"
                            } else {
                                DownloadManager.formatBytes(item.bytesDownloaded)
                            }
                            val eta = DownloadManager.formatEta(item.etaSeconds)
                            val etaPart = if (eta.isNotBlank()) " · $eta" else ""
                            "$pct%$segPart · $sizePart · ${DownloadManager.formatSpeed(item.speedBytesPerSec)}$etaPart"
                        }
                    }
                    DownloadStatus.PAUSED -> {
                        val pct = (item.progressFraction * 100).toInt()
                        "Paused at $pct% (${DownloadManager.formatBytes(item.bytesDownloaded)})"
                    }
                    DownloadStatus.COMPLETED -> "Saved offline · ${DownloadManager.formatBytes(item.bytesDownloaded)}"
                    DownloadStatus.FAILED -> "Failed: ${item.errorMessage ?: "Network error"}"
                    DownloadStatus.CANCELLED -> "Cancelled"
                }
                Text(
                    text = statusLine,
                    color = when (item.status) {
                        DownloadStatus.COMPLETED -> Color(0xFF4CAF50)
                        DownloadStatus.FAILED -> Color(0xFFFF8A80)
                        DownloadStatus.DOWNLOADING -> t.accent
                        else -> Color(0xFFD0D0D0)
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (item.status == DownloadStatus.DOWNLOADING || item.status == DownloadStatus.PAUSED || item.status == DownloadStatus.QUEUED) {
            LinearProgressIndicator(
                progress = { item.progressFraction },
                color = t.accent,
                trackColor = Color(0x28FFFFFF),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(50))
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (item.status) {
                DownloadStatus.DOWNLOADING, DownloadStatus.QUEUED -> {
                    DownloadActionChip(
                        icon = Icons.Filled.Pause,
                        label = "Pause",
                        highlighted = false,
                        onClick = onPause
                    )
                }
                DownloadStatus.PAUSED, DownloadStatus.FAILED -> {
                    DownloadActionChip(
                        icon = Icons.Filled.PlayArrow,
                        label = if (item.status == DownloadStatus.FAILED) "Retry" else "Resume",
                        highlighted = true,
                        onClick = onResume
                    )
                }
                DownloadStatus.COMPLETED -> {
                    DownloadActionChip(
                        icon = Icons.Filled.PlayArrow,
                        label = "Play Offline",
                        highlighted = true,
                        onClick = onPlayOffline
                    )
                }
                DownloadStatus.CANCELLED -> {}
            }
            DownloadActionChip(
                icon = Icons.Filled.Delete,
                label = if (item.status == DownloadStatus.COMPLETED) "Delete" else "Cancel",
                highlighted = false,
                onClick = onDelete
            )
            if (item.status == DownloadStatus.COMPLETED) {
                Spacer(Modifier.weight(1f))
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Offline ready",
                    tint = Color(0xFF4CAF50),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun DownloadActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit
) {
    val t = AppTheme.c
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .tvFocusHighlight(RoundedCornerShape(50))
            .springPress()
            .then(
                if (highlighted) Modifier.accentGlassPill(RoundedCornerShape(50), elevation = 8.dp)
                else Modifier.liquidGlass(RoundedCornerShape(50), elevation = 4.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun DownloadSectionPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val t = AppTheme.c
    Text(
        text = text,
        color = if (selected) Color(0xFF09090D) else Color(0xFFE6E8EE),
        fontSize = 13.sp,
        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
        modifier = Modifier
            .tvFocusHighlight(RoundedCornerShape(50))
            .springPress()
            .then(
                if (selected) Modifier.whiteGlossPill(RoundedCornerShape(50), elevation = 8.dp)
                else Modifier.liquidGlass(RoundedCornerShape(50), elevation = 4.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    )
}
