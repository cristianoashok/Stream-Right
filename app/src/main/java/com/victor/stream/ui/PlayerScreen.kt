package com.victor.stream.ui

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.victor.stream.cast.CastController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlin.math.abs
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import com.victor.stream.di.ServiceLocator
import com.victor.stream.domain.EpisodeRef
import com.victor.stream.domain.PlayOrigin
import com.victor.stream.domain.PlaybackSession
import com.victor.stream.domain.ResolvePlan
import com.victor.stream.domain.ResolvedStream
import com.victor.stream.domain.ResolverEvent
import com.victor.stream.domain.ServerCandidate
import com.victor.stream.player.PlaybackController
import com.victor.stream.player.VIDEO_QUALITY_OPTIONS
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private fun Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

private fun formatPlayerTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val sec = totalSec % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
}

@Composable
private fun KeepScreenAwake(enabled: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current
    DisposableEffect(enabled, context, view) {
        val window = context.findActivity()?.window
        if (enabled) {
            view.keepScreenOn = true
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            view.keepScreenOn = false
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { view.keepScreenOn = false }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    sessionId: String,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val isTv = remember(context) { isTvDevice(context) }
    val scope = rememberCoroutineScope()

    val initialSession = remember(sessionId) { ServiceLocator.sessionStore.get(sessionId) }
    if (initialSession == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }

    var activeSession by remember(sessionId) { mutableStateOf(initialSession) }
    val media = activeSession.media
    val activeEpisode = activeSession.episode

    val seasonEpisodes = remember(media.id, activeEpisode?.seasonNumber) {
        ServiceLocator.sessionStore.getSeasonEpisodes(media.id, activeEpisode?.seasonNumber ?: 1)
    }

    val nextEpisodeObj = remember(media.isSeries, activeEpisode, seasonEpisodes) {
        if (!media.isSeries || activeEpisode == null) null
        else seasonEpisodes.sortedBy { it.episodeNumber }.firstOrNull { it.episodeNumber > activeEpisode.episodeNumber }
    }

    val prevEpisodeObj = remember(media.isSeries, activeEpisode, seasonEpisodes) {
        if (!media.isSeries || activeEpisode == null) null
        else seasonEpisodes.sortedByDescending { it.episodeNumber }.firstOrNull { it.episodeNumber < activeEpisode.episodeNumber }
    }

    var controllerVisible by remember { mutableStateOf(true) }
    var controllerInteractionTick by remember { mutableIntStateOf(0) }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubPositionMs by remember { mutableLongStateOf(0L) }
    val playPauseFocusRequester = remember { FocusRequester() }
    val sheetFirstFocus = remember { FocusRequester() }
    var controlsHaveFocus by remember { mutableStateOf(false) }
    var showRightSettingsSheet by remember { mutableStateOf(false) }
    var settingsTab by remember { mutableStateOf("Main") }
    var statusToastLabel by remember { mutableStateOf<String?>(null) }
    var autoSkipEnabled by remember { mutableStateOf(ServiceLocator.streamCache.autoSkipEnabled) }
    // Caption text size (1 = default). Cycles Small / Medium / Large / Extra Large.
    var captionScale by remember { mutableFloatStateOf(1.0f) }
    val captionScaleLabel = when (captionScale) {
        0.8f -> "Small"
        1.3f -> "Large"
        1.6f -> "Extra Large"
        else -> "Medium"
    }

    var isResolvingOverlay by remember { mutableStateOf(false) }
    var resolveOverlayText by remember { mutableStateOf("Switching server...") }
    var activeResolverJob by remember { mutableStateOf<Job?>(null) }
    var backgroundHarvestJob by remember { mutableStateOf<Job?>(null) }

    var preloadedNextStream by remember(activeEpisode) { mutableStateOf<ResolvedStream?>(null) }
    var preloadAttempted by remember(activeEpisode) { mutableStateOf(false) }

    var verifiedServersVersion by remember { mutableIntStateOf(0) }

    val candidateServersList = remember(activeSession, verifiedServersVersion) {
        activeSession.plan.candidates
    }

    LaunchedEffect(statusToastLabel) {
        if (statusToastLabel != null) {
            delay(1800L)
            statusToastLabel = null
        }
    }


    DisposableEffect(activity) {
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val window = activity?.window
        val insetsController = if (window != null) WindowCompat.getInsetsController(window, window.decorView) else null
        insetsController?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insetsController?.hide(WindowInsetsCompat.Type.systemBars())

        onDispose {
            activity?.requestedOrientation = prevOrientation
            insetsController?.show(WindowInsetsCompat.Type.systemBars())
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    lateinit var playbackController: PlaybackController

    fun resolveSingleCandidateOrPlan(
        planToRun: ResolvePlan,
        targetEpisode: EpisodeRef?,
        startAtMs: Long,
        origin: PlayOrigin
    ) {
        backgroundHarvestJob?.cancel()
        activeResolverJob?.cancel()
        ServiceLocator.streamResolver.cancelActive()
        isResolvingOverlay = true

        activeResolverJob = scope.launch {
            ServiceLocator.resolveStreamUseCase.resolve(planToRun, harvestAll = false).collect { event ->
                when (event) {
                    is ResolverEvent.Progress -> {
                        resolveOverlayText = "Loading ${event.label} (${event.index}/${event.total})…"
                    }
                    is ResolverEvent.Captured -> {
                        isResolvingOverlay = false
                        val updatedSession = activeSession.copy(
                            episode = targetEpisode,
                            stream = event.stream,
                            startAtMs = startAtMs,
                            origin = origin
                        )
                        ServiceLocator.sessionStore.put(updatedSession)
                        activeSession = updatedSession
                        verifiedServersVersion++
                        playbackController.prepare(
                            media = media,
                            stream = event.stream,
                            startAtMs = startAtMs,
                            episodeTitle = targetEpisode?.title
                        )
                    }
                    is ResolverEvent.CandidateFailed -> {}
                    is ResolverEvent.AllExhausted -> {
                        isResolvingOverlay = false
                        playbackController.setErrorMessage(
                            "Stream unavailable on selected server. Open Settings (⚙) to pick another server."
                        )
                    }
                }
            }
        }
    }

    fun triggerEpisodeTransition(targetEp: EpisodeRef, preloaded: ResolvedStream?) {
        ServiceLocator.prefsStore.clearEpisodePosition(
            media.id,
            activeEpisode?.seasonNumber,
            activeEpisode?.episodeNumber
        )
        ServiceLocator.prefsStore.clearEpisodePosition(
            media.id,
            targetEp.seasonNumber,
            targetEp.episodeNumber
        )
        playbackController.saveCurrentProgressNow()

        if (preloaded != null) {
            scope.launch {
                val nextPlan = ServiceLocator.resolveStreamUseCase.buildPlan(media, targetEp)
                val nextSession = activeSession.copy(
                    episode = targetEp,
                    plan = nextPlan,
                    stream = preloaded,
                    startAtMs = 0L,
                    origin = PlayOrigin.AUTO_NEXT,
                    failedProviderIds = emptySet()
                )
                ServiceLocator.sessionStore.put(nextSession)
                activeSession = nextSession
                playbackController.prepare(
                    media = media,
                    stream = preloaded,
                    startAtMs = 0L,
                    episodeTitle = targetEp.title
                )
            }
        } else {
            scope.launch {
                val nextPlan = ServiceLocator.resolveStreamUseCase.buildPlan(media, targetEp)
                activeSession = activeSession.copy(
                    episode = targetEp,
                    plan = nextPlan,
                    startAtMs = 0L,
                    failedProviderIds = emptySet()
                )
                resolveOverlayText = "Loading S${targetEp.seasonNumber}:E${targetEp.episodeNumber}..."
                resolveSingleCandidateOrPlan(
                    planToRun = nextPlan,
                    targetEpisode = targetEp,
                    startAtMs = 0L,
                    origin = PlayOrigin.AUTO_NEXT
                )
            }
        }
    }

    playbackController = remember {
        PlaybackController(
            context = context,
            prefsStore = ServiceLocator.prefsStore,
            catalogRepository = ServiceLocator.catalogRepository,
            onPlaybackError = { failedProviderId, _ ->
                if (!isResolvingOverlay) {
                    val (backupSession, nextCandidateToSniff) = ServiceLocator.serverFailoverUseCase(
                        currentSession = activeSession,
                        failedProviderId = failedProviderId
                    )
                    if (backupSession != null && nextCandidateToSniff == null) {
                        val resumePos = playbackController.exoPlayer.currentPosition.coerceAtLeast(activeSession.startAtMs)
                        activeSession = backupSession.copy(startAtMs = resumePos)
                        ServiceLocator.sessionStore.put(activeSession)
                        statusToastLabel = "Switched to ${backupSession.stream.serverLabel}"
                        playbackController.prepare(
                            media = media,
                            stream = backupSession.stream,
                            startAtMs = resumePos,
                            episodeTitle = activeEpisode?.title
                        )
                    } else if (backupSession != null && nextCandidateToSniff != null) {
                        val resumePos = playbackController.exoPlayer.currentPosition.coerceAtLeast(activeSession.startAtMs)
                        activeSession = backupSession
                        val remainingCandidates = activeSession.plan.candidates.filter {
                            it.providerId !in backupSession.failedProviderIds
                        }
                        val failoverPlan = activeSession.plan.copy(candidates = remainingCandidates)
                        resolveOverlayText = "Switching to ${nextCandidateToSniff.label}..."
                        resolveSingleCandidateOrPlan(
                            planToRun = failoverPlan,
                            targetEpisode = activeEpisode,
                            startAtMs = resumePos,
                            origin = PlayOrigin.FAILOVER
                        )
                    } else {
                        playbackController.setErrorMessage(
                            "All automatic servers failed. Open Settings (⚙) to select a server manually."
                        )
                    }
                }
            },
            onEpisodeEnded = {
                if (media.isSeries && nextEpisodeObj != null) {
                    triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
                }
            },
            onEnterCreditsWindow = {
                if (media.isSeries && nextEpisodeObj != null && !preloadAttempted && preloadedNextStream == null && !isResolvingOverlay) {
                    preloadAttempted = true
                    backgroundHarvestJob?.cancel()
                    scope.launch {
                        val nextPlan = ServiceLocator.resolveStreamUseCase.buildPlan(media, nextEpisodeObj)
                        ServiceLocator.resolveStreamUseCase.resolve(nextPlan, harvestAll = false).collect { ev ->
                            if (ev is ResolverEvent.Captured) {
                                preloadedNextStream = ev.stream
                            }
                        }
                    }
                }
            },
            onPlaybackReady = {
                // Once main playback is ready, harvest remaining servers in the background for 0ms instant switching
                if (backgroundHarvestJob == null && !isResolvingOverlay && !activeSession.stream.streamUrl.startsWith("file://")) {
                    val remaining = activeSession.plan.candidates.filter {
                        it.providerId != activeSession.stream.providerId &&
                                it.providerId !in activeSession.failedProviderIds
                    }.take(4) // Only pre-check the few best backups; most servers are dead, so don't churn through all of them.
                    if (remaining.isNotEmpty()) {
                        backgroundHarvestJob = scope.launch {
                            val bgPlan = activeSession.plan.copy(candidates = remaining)
                            // Cap the whole background harvest so it can't keep hammering dead servers while watching.
                            withTimeoutOrNull(30_000L) {
                                ServiceLocator.resolveStreamUseCase.resolve(bgPlan, harvestAll = true).collect { ev ->
                                    if (ev is ResolverEvent.Captured) {
                                        verifiedServersVersion++
                                        playbackController.updateSubtitlesList(ev.stream.subtitles)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        )
    }

    val playerState by playbackController.state.collectAsState()

    // ---- Subtitle check: look inside each subtitle file (real subtitle? which language?) ----
    val subtitleUrls = playerState.availableSubtitles.map { it.url }
    LaunchedEffect(subtitleUrls) {
        val pending = playerState.availableSubtitles
            .filter { !com.victor.stream.player.SubtitleVerifier.isVerified(it.url) }
            // Wyzie files are already labelled by a subtitle database; checking them would
            // only use up the free daily request allowance
            .filter { !it.url.contains("wyzie", ignoreCase = true) && !it.url.startsWith("file:") }
            .take(15)
        if (pending.isEmpty()) return@LaunchedEffect
        val headers = activeSession.stream.headers
        withContext(Dispatchers.IO) {
            pending.map { track ->
                async { com.victor.stream.player.SubtitleVerifier.verify(track, headers) }
            }.awaitAll()
        }
        playbackController.refreshSubtitles()
    }

    // ---- Backup subtitles (SubDL): used when nothing else has English ----
    var subdlSearching by remember { mutableStateOf(false) }
    fun hasUsableEnglish(): Boolean = playbackController.state.value.availableSubtitles.any {
        com.victor.stream.player.SubtitleVerifier.isConfirmedEnglish(it.url) ||
            (it.url.contains("wyzie", ignoreCase = true) && (it.language.startsWith("en", true) || it.label.contains("English", true)))
    }
    fun searchSubDl(manual: Boolean) {
        if (subdlSearching) return
        subdlSearching = true
        scope.launch {
            val found = com.victor.stream.player.SubDlSubtitles.fetch(
                context = context,
                media = media,
                episode = activeEpisode,
                maxFiles = if (manual) 5 else 3
            )
            subdlSearching = false
            if (found.isNotEmpty()) {
                playbackController.updateSubtitlesList(found)
                if (manual) statusToastLabel = "Added ${found.size} subtitle(s) from SubDL"
            } else if (manual) {
                statusToastLabel = "No English subtitles on SubDL for this one"
            }
        }
    }
    LaunchedEffect(media.id, activeEpisode?.seasonNumber, activeEpisode?.episodeNumber) {
        if (!com.victor.stream.player.SubDlSubtitles.isConfigured || media.isAnime) return@LaunchedEffect
        // Give Wyzie and the page subtitles a few seconds first
        delay(6000L)
        if (!hasUsableEnglish()) searchSubDl(manual = false)
    }

    // ---- Casting (Chromecast / Google TV through the phone relay) ----
    val castAvailable = remember(context) { !isTv && CastController.isAvailable(context) }
    var showCastPicker by remember { mutableStateOf(false) }
    val castState = CastController.state
    val isCasting = castState !is CastController.State.Idle
    // Android 17+: talking to devices on the Wi-Fi needs the "local network" permission
    val localNetworkPermission = "android.permission.ACCESS_LOCAL_NETWORK"
    val localNetworkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) showCastPicker = true
        else statusToastLabel = "Allow local network access to cast"
    }
    val openCastPicker: () -> Unit = {
        if (android.os.Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(context, localNetworkPermission) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            localNetworkLauncher.launch(localNetworkPermission)
        } else {
            showCastPicker = true
        }
    }
    // Once connected, hand the current video (and position) to the TV and pause the phone
    LaunchedEffect(castState, activeSession.id) {
        if (castState is CastController.State.Connected && CastController.loadedSessionId != activeSession.id) {
            val player = playbackController.exoPlayer
            val pos = player.currentPosition.coerceAtLeast(0L)
            player.pause()
            if (!CastController.load(activeSession, pos)) {
                statusToastLabel = CastController.lastError ?: "Couldn't cast this video"
                CastController.stop()
            }
        }
    }
    // Keep the phone silent while the TV plays
    LaunchedEffect(isCasting) {
        while (isCasting) {
            if (playbackController.exoPlayer.isPlaying) playbackController.exoPlayer.pause()
            delay(1000L)
        }
    }
    // Leaving the player ends casting (the relay lives with this screen)
    DisposableEffect(Unit) {
        onDispose {
            if (CastController.state !is CastController.State.Idle) CastController.stop()
        }
    }

    // Stay awake while casting too: the phone relays the video to the TV
    KeepScreenAwake(enabled = isTv || isCasting || playerState.isPlaying || playerState.isBuffering || isResolvingOverlay)

    // Prepare initial stream and load metadata subtitles + skip segments
    LaunchedEffect(activeSession.id, activeSession.stream.streamUrl) {
        playbackController.prepare(
            media = media,
            stream = activeSession.stream,
            startAtMs = activeSession.startAtMs,
            episodeTitle = activeEpisode?.title
        )
        controllerVisible = true
        controllerInteractionTick++
    }

    LaunchedEffect(media.id, activeEpisode?.seasonNumber, activeEpisode?.episodeNumber) {
        val fetchedSubs = ServiceLocator.catalogRepository.fetchSubtitlesForMedia(media, activeEpisode)
        if (fetchedSubs.isNotEmpty()) {
            ServiceLocator.streamCache.putSubtitles(
                media.id,
                activeEpisode?.seasonNumber,
                activeEpisode?.episodeNumber,
                fetchedSubs
            )
            playbackController.updateSubtitlesList(fetchedSubs)
        }
        // AniSkip validates intro/outro times against the episode's real length, so if we
        // ask before ExoPlayer knows the duration it returns times for the wrong length and
        // the skip lands in the middle of the theme song. Wait (up to ~8s) for a real
        // duration before fetching.
        var dur = 0L
        var waited = 0
        while (dur <= 0L && waited < 16) {
            dur = playbackController.exoPlayer.duration
            if (dur > 0L) break
            delay(500L)
            waited++
        }
        dur = dur.coerceAtLeast(0L)
        val segs = ServiceLocator.catalogRepository.fetchSkipSegments(media, activeEpisode, dur)
        playbackController.setSkipSegments(segs)
    }

    // Handle auto-skip when entering Intro / Credits segment.
    // Only acts on REAL data (from the skip databases). Estimated/guessed windows get a
    // manual Skip button instead, so we never jump the viewer somewhere on a bad guess.
    LaunchedEffect(playerState.activeSkipSegment, autoSkipEnabled) {
        val seg = playerState.activeSkipSegment ?: return@LaunchedEffect
        if (autoSkipEnabled && !seg.isGuessed && !playbackController.hasAlreadyAutoSkipped(seg.label)) {
            playbackController.markAutoSkipped(seg.label)
            if (seg.label == "Intro") {
                playbackController.seekTo(seg.endMs)
                statusToastLabel = "⏭ Auto-Skipped Intro"
            } else if (seg.label == "Credits" && nextEpisodeObj != null && preloadedNextStream != null) {
                statusToastLabel = "⏭ Auto-Skipping Credits to Next Episode"
                triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeResolverJob?.cancel()
            backgroundHarvestJob?.cancel()
            ServiceLocator.streamResolver.cancelActive()
            playbackController.release()
        }
    }

    // ==========================================
    // TV REMOTE CONTROL
    // ==========================================
    val skipOverlayVisible = playerState.activeSkipSegment != null && !isResolvingOverlay && !showRightSettingsSheet
    val upNextOverlayVisible = media.isSeries &&
            nextEpisodeObj != null &&
            preloadedNextStream != null &&
            playerState.secondsRemaining in 1..75 &&
            !isResolvingOverlay &&
            !showRightSettingsSheet

    fun bumpControlsTimer() {
        controllerVisible = true
        controllerInteractionTick++
    }

    fun performSeekTo(targetMs: Long) {
        val player = playbackController.exoPlayer
        val duration = player.duration.takeIf { it > 0L }
            ?: playerState.durationMs.takeIf { it > 0L }
            ?: Long.MAX_VALUE
        val clamped = targetMs.coerceIn(0L, duration)
        if (!player.isCurrentMediaItemSeekable &&
            playerState.activeProviderId.startsWith("offline_") &&
            activeSession.stream.streamUrl.endsWith(".ts", ignoreCase = true)
        ) {
            statusToastLabel = "Re-download older .ts file to enable seeking"
            bumpControlsTimer()
            return
        }
        playbackController.seekTo(clamped)
        bumpControlsTimer()
    }

    fun performSkipSegment() {
        val seg = playerState.activeSkipSegment ?: return
        if (seg.label == "Credits" && nextEpisodeObj != null && preloadedNextStream != null) {
            triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
        } else {
            performSeekTo(seg.endMs)
        }
    }

    fun seekByFromRemote(deltaMs: Long) {
        val player = playbackController.exoPlayer
        val duration = player.duration.takeIf { it > 0L }
            ?: playerState.durationMs.takeIf { it > 0L }
            ?: Long.MAX_VALUE
        val basePos = if (isScrubbing) scrubPositionMs else player.currentPosition.coerceAtLeast(0L)
        val target = (basePos + deltaMs).coerceIn(0L, duration)
        if (!player.isCurrentMediaItemSeekable &&
            playerState.activeProviderId.startsWith("offline_") &&
            activeSession.stream.streamUrl.endsWith(".ts", ignoreCase = true)
        ) {
            statusToastLabel = "Re-download older .ts file to enable seeking"
            bumpControlsTimer()
            return
        }
        playbackController.seekTo(target)
        val arrow = if (deltaMs >= 0) "⏩ +" else "⏪ -"
        val total = if (duration == Long.MAX_VALUE) "" else " / ${formatPlayerTime(duration)}"
        statusToastLabel = "$arrow${abs(deltaMs) / 1000}s   ${formatPlayerTime(target)}$total"
        bumpControlsTimer()
    }

    fun togglePlayPause() {
        val player = playbackController.exoPlayer
        if (player.isPlaying) player.pause() else player.play()
        bumpControlsTimer()
    }

    fun openSettingsSheet(tab: String) {
        settingsTab = tab
        showRightSettingsSheet = true
    }

    val remoteKeyHandler: (KeyEvent) -> Boolean = handler@{ ev ->
        // The Back/Escape button is owned entirely by the BackHandler composables above, so
        // never consume it here (consuming it was what sometimes closed the whole player).
        if (ev.keyCode == KeyEvent.KEYCODE_BACK || ev.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            return@handler false
        }
        val isDown = ev.action == KeyEvent.ACTION_DOWN
        val isFirstPress = isDown && ev.repeatCount == 0
        // Holding left/right seeks faster the longer you hold
        val seekStep = when {
            ev.repeatCount >= 20 -> 60_000L
            ev.repeatCount >= 6 -> 30_000L
            else -> 10_000L
        }

        // ---- Media buttons work no matter what is on screen ----
        when (ev.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (isFirstPress) {
                    togglePlayPause()
                }
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isFirstPress) {
                    playbackController.exoPlayer.play()
                    bumpControlsTimer()
                }
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isFirstPress) {
                    playbackController.exoPlayer.pause()
                    bumpControlsTimer()
                }
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isDown) seekByFromRemote(seekStep)
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isDown) seekByFromRemote(-seekStep)
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (isFirstPress && media.isSeries && nextEpisodeObj != null) {
                    triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
                }
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (isFirstPress && media.isSeries && prevEpisodeObj != null) {
                    triggerEpisodeTransition(prevEpisodeObj, null)
                }
                return@handler true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (isFirstPress) onBack()
                return@handler true
            }
            KeyEvent.KEYCODE_CAPTIONS -> {
                if (isFirstPress) openSettingsSheet("Captions")
                return@handler true
            }
        }

        // ---- "Connecting servers..." overlay: let other keys pass through ----
        if (isResolvingOverlay) {
            return@handler false
        }

        // ---- Settings panel open: arrows move inside it ----
        if (showRightSettingsSheet) {
            return@handler false
        }

        // ---- Control bar visible: arrows move between buttons; any key keeps timer alive ----
        if (controllerVisible) {
            if (isDown) bumpControlsTimer()
            if (isTv && !controlsHaveFocus) {
                return@handler when (ev.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (isFirstPress) {
                            togglePlayPause()
                            runCatching { playPauseFocusRequester.requestFocus() }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT,
                    KeyEvent.KEYCODE_DPAD_RIGHT,
                    KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (isDown) {
                            runCatching { playPauseFocusRequester.requestFocus() }
                        }
                        true
                    }
                    else -> false
                }
            }
            return@handler false
        }

        // ---- Watching with nothing on screen ----
        when (ev.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isDown) seekByFromRemote(-seekStep)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown) seekByFromRemote(seekStep)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (isFirstPress) {
                    when {
                        skipOverlayVisible -> performSkipSegment()
                        upNextOverlayVisible && nextEpisodeObj != null ->
                            triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
                        else -> togglePlayPause()
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                if (isFirstPress) bumpControlsTimer()
                true
            }
            KeyEvent.KEYCODE_INFO -> {
                if (isFirstPress) openSettingsSheet("Main")
                true
            }
            else -> false // Back exits the player as normal
        }
    }

    val latestRemoteKeyHandler by rememberUpdatedState(remoteKeyHandler)
    DisposableEffect(Unit) {
        val handler: (KeyEvent) -> Boolean = { ev -> latestRemoteKeyHandler(ev) }
        RemoteKeyRouter.playerHandler = handler
        onDispose {
            if (RemoteKeyRouter.playerHandler === handler) RemoteKeyRouter.playerHandler = null
        }
    }

    // Back button handling
    BackHandler(enabled = showRightSettingsSheet) {
        if (settingsTab != "Main") settingsTab = "Main" else showRightSettingsSheet = false
    }
    BackHandler(enabled = !showRightSettingsSheet && isResolvingOverlay) {
        activeResolverJob?.cancel()
        ServiceLocator.streamResolver.cancelActive()
        isResolvingOverlay = false
    }
    BackHandler(enabled = !showRightSettingsSheet && !isResolvingOverlay && controllerVisible) {
        controllerVisible = false
    }

    // Clear focus & scrubbing flags when overlay hides; request Play/Pause focus whenever TV overlay appears
    LaunchedEffect(controllerVisible) {
        if (!controllerVisible) {
            controlsHaveFocus = false
            isScrubbing = false
        }
    }
    LaunchedEffect(controllerVisible, showRightSettingsSheet, isResolvingOverlay, isCasting, isTv) {
        if (isTv && controllerVisible && !showRightSettingsSheet && !isResolvingOverlay && !isCasting) {
            var attempts = 0
            while (attempts < 12 && controllerVisible && !showRightSettingsSheet && !isResolvingOverlay && !isCasting && !controlsHaveFocus) {
                runCatching { playPauseFocusRequester.requestFocus() }
                delay(50)
                attempts++
            }
        }
    }

    // Settings panel: put the remote on its first option whenever it opens / changes page
    var sheetWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showRightSettingsSheet, settingsTab) {
        if (showRightSettingsSheet) {
            sheetWasOpen = true
            var attempts = 0
            while (attempts < 10 && showRightSettingsSheet) {
                if (runCatching { sheetFirstFocus.requestFocus() }.isSuccess) break
                delay(50)
                attempts++
            }
        } else if (sheetWasOpen) {
            sheetWasOpen = false
            delay(150)
            bumpControlsTimer()
            if (isTv) runCatching { playPauseFocusRequester.requestFocus() }
        }
    }

    // Auto-hide controls after 4.5s of playback inactivity
    LaunchedEffect(controllerVisible, controllerInteractionTick, playerState.isPlaying, isScrubbing, showRightSettingsSheet, isResolvingOverlay) {
        if (controllerVisible && playerState.isPlaying && !isScrubbing && !showRightSettingsSheet && !isResolvingOverlay) {
            delay(4500L)
            controllerVisible = false
        }
    }

    val lastBound = remember {
        object {
            var resizeMode = -1
        }
    }
    var activeCues by remember { mutableStateOf(playbackController.exoPlayer.currentCues.cues) }
    DisposableEffect(playbackController.exoPlayer) {
        val player = playbackController.exoPlayer
        val cueListener = object : Player.Listener {
            override fun onCues(cueGroup: CueGroup) {
                activeCues = cueGroup.cues
            }
        }
        player.addListener(cueListener)
        onDispose { player.removeListener(cueListener) }
    }

    var surfaceWidthPx by remember { mutableIntStateOf(1) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = playbackController.exoPlayer
                    useController = false
                    resizeMode = playerState.resizeMode
                    keepScreenOn = true
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    // Hide internal SubtitleView because AspectRatioFrameLayout clips/pushes it off-screen on Zoom/Fill
                    subtitleView?.visibility = android.view.View.GONE
                }
            },
            update = { playerView ->
                if (lastBound.resizeMode != playerState.resizeMode) {
                    lastBound.resizeMode = playerState.resizeMode
                    playerView.resizeMode = playerState.resizeMode
                }
                playerView.subtitleView?.visibility = android.view.View.GONE
            },
            modifier = Modifier.fillMaxSize()
        )

        // Screen-pinned SubtitleView independent of video zoom/stretch/fill
        val subBottomFraction = if (controllerVisible && !showRightSettingsSheet && !isResolvingOverlay && !isCasting) 0.22f else 0.06f
        AndroidView(
            factory = { ctx ->
                SubtitleView(ctx).apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    setApplyEmbeddedStyles(false)
                    setStyle(
                        CaptionStyleCompat(
                            android.graphics.Color.WHITE,
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                            CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                            android.graphics.Color.BLACK,
                            null
                        )
                    )
                    setFractionalTextSize(0.0533f * captionScale)
                    setBottomPaddingFraction(subBottomFraction)
                    setCues(activeCues)
                }
            },
            update = { subView ->
                subView.setFractionalTextSize(0.0533f * captionScale)
                subView.setBottomPaddingFraction(subBottomFraction)
                subView.setCues(activeCues)
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        )

        // Full-screen tap / double-tap surface for toggling controls & quick +/-10s seek
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { surfaceWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (!showRightSettingsSheet && !isResolvingOverlay && !isCasting) {
                                if (controllerVisible) {
                                    controllerVisible = false
                                } else {
                                    bumpControlsTimer()
                                }
                            }
                        },
                        onDoubleTap = { offset ->
                            if (!showRightSettingsSheet && !isResolvingOverlay && !isCasting) {
                                val relX = offset.x / surfaceWidthPx.toFloat()
                                when {
                                    relX < 0.35f -> seekByFromRemote(-10_000L)
                                    relX > 0.65f -> seekByFromRemote(10_000L)
                                    else -> togglePlayPause()
                                }
                            }
                        }
                    )
                }
        )

        // Center buffering spinner when stream is loading
        if (playerState.isBuffering && !isResolvingOverlay && !isCasting) {
            CircularProgressIndicator(
                color = Color(0xFFE50914),
                strokeWidth = 3.dp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(44.dp)
            )
        }

        // Native Compose Player Control Overlay (scrim + top bar + center transport + bottom seekbar)
        AnimatedVisibility(
            visible = controllerVisible && !showRightSettingsSheet && !isResolvingOverlay && !isCasting,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onFocusChanged { controlsHaveFocus = it.hasFocus }
                    .background(
                        Brush.verticalGradient(
                            0f to Color(0xB8000000),
                            0.25f to Color(0x33000000),
                            0.72f to Color(0x33000000),
                            1f to Color(0xCC000000)
                        )
                    )
            ) {
                // Top Bar: Floating Liquid Glass Pill (Back + Title) + Cast
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .liquidGlass(RoundedCornerShape(50))
                            .padding(start = 6.dp, end = 16.dp, top = 6.dp, bottom = 6.dp)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                .springPress()
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(Color(0x22FFFFFF))
                        ) {
                            Text("←", color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        }
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = media.title,
                                color = Color.White,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.ExtraBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (media.isSeries && activeEpisode != null) {
                                Text(
                                    text = "S${activeEpisode.seasonNumber} E${activeEpisode.episodeNumber} • ${activeEpisode.title}",
                                    color = Color(0xFFB8BCC8),
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (castAvailable) {
                        Spacer(modifier = Modifier.width(10.dp))
                        CastButton(connected = isCasting, onClick = openCastPicker)
                    }
                }

                // Center Transport Row: Floating Liquid Glass Pills
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    if (media.isSeries) {
                        val hasPrev = prevEpisodeObj != null
                        IconButton(
                            onClick = {
                                if (prevEpisodeObj != null) triggerEpisodeTransition(prevEpisodeObj, null)
                            },
                            enabled = hasPrev,
                            modifier = Modifier
                                .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                .springPress(enabled = hasPrev)
                                .size(48.dp)
                                .liquidGlass(CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SkipPrevious,
                                contentDescription = "Previous Episode",
                                tint = if (hasPrev) Color.White else Color(0x55FFFFFF),
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = { seekByFromRemote(-10_000L) },
                        modifier = Modifier
                            .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                            .springPress()
                            .size(54.dp)
                            .liquidGlass(CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Replay10,
                            contentDescription = "Rewind 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    IconButton(
                        onClick = { togglePlayPause() },
                        modifier = Modifier
                            .focusRequester(playPauseFocusRequester)
                            .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                            .springPress()
                            .size(68.dp)
                            .whiteGlossPill(CircleShape, elevation = 16.dp)
                    ) {
                        Icon(
                            imageVector = if (playerState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (playerState.isPlaying) "Pause" else "Play",
                            tint = Color(0xFF09090D),
                            modifier = Modifier.size(36.dp)
                        )
                    }

                    IconButton(
                        onClick = { seekByFromRemote(10_000L) },
                        modifier = Modifier
                            .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                            .springPress()
                            .size(54.dp)
                            .liquidGlass(CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Forward10,
                            contentDescription = "Forward 10 seconds",
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    if (media.isSeries) {
                        val hasNext = nextEpisodeObj != null
                        IconButton(
                            onClick = {
                                if (nextEpisodeObj != null) triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
                            },
                            enabled = hasNext,
                            modifier = Modifier
                                .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                .springPress(enabled = hasNext)
                                .size(48.dp)
                                .liquidGlass(CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.SkipNext,
                                contentDescription = "Next Episode",
                                tint = if (hasNext) Color.White else Color(0x55FFFFFF),
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }
                }

                // Bottom Bar: Floating Liquid Glass Control Dock
                val totalDurMs = playerState.durationMs.coerceAtLeast(0L)
                val safeDurMs = totalDurMs.coerceAtLeast(1L)
                val displayedPosMs = if (isScrubbing) scrubPositionMs else playerState.currentPositionMs.coerceIn(0L, safeDurMs)

                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp)
                        .liquidGlass(RoundedCornerShape(26.dp), elevated = true)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isScrubbing) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.CenterHorizontally)
                                .liquidGlass(RoundedCornerShape(50), elevated = true)
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = formatPlayerTime(displayedPosMs),
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                    if (isTv) {
                        val fraction = (displayedPosMs.toFloat() / safeDurMs.toFloat()).coerceIn(0f, 1f)
                        BoxWithConstraints(
                            contentAlignment = Alignment.CenterStart,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                                .tvFocusHighlight(RoundedCornerShape(50), focusedScale = 1.02f)
                                .padding(horizontal = 8.dp)
                                .focusable()
                                .onPreviewKeyEvent { ev ->
                                    if (ev.type == KeyEventType.KeyDown) {
                                        when (ev.key) {
                                            Key.DirectionLeft -> {
                                                seekByFromRemote(-10_000L)
                                                true
                                            }
                                            Key.DirectionRight -> {
                                                seekByFromRemote(10_000L)
                                                true
                                            }
                                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                                togglePlayPause()
                                                true
                                            }
                                            else -> false
                                        }
                                    } else {
                                        false
                                    }
                                }
                        ) {
                            val trackWidth = (maxWidth - 12.dp).coerceAtLeast(1.dp)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x45FFFFFF))
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(fraction)
                                        .fillMaxHeight()
                                        .background(Color(0xFFFF2438))
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .offset(x = trackWidth * fraction)
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(Color.White)
                            )
                        }
                    } else {
                        Slider(
                            value = displayedPosMs.toFloat().coerceIn(0f, safeDurMs.toFloat()),
                            onValueChange = { raw ->
                                isScrubbing = true
                                scrubPositionMs = raw.toLong()
                                controllerInteractionTick++
                            },
                            onValueChangeFinished = {
                                performSeekTo(scrubPositionMs)
                                isScrubbing = false
                            },
                            valueRange = 0f..safeDurMs.toFloat(),
                            enabled = totalDurMs > 0L,
                            colors = SliderDefaults.colors(
                                thumbColor = Color.White,
                                activeTrackColor = Color(0xFFFF2438),
                                inactiveTrackColor = Color(0x45FFFFFF),
                                disabledThumbColor = Color(0x88FFFFFF),
                                disabledActiveTrackColor = Color(0x88E50914),
                                disabledInactiveTrackColor = Color(0x33FFFFFF)
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(28.dp)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = "${formatPlayerTime(displayedPosMs)} / ${if (totalDurMs > 0L) formatPlayerTime(totalDurMs) else "--:--"}",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                            Text(
                                text = playerState.activeServerLabel,
                                color = Color(0xFFD0D4DE),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(Color(0x24FFFFFF))
                                    .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(50))
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            )
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            IconButton(
                                onClick = {
                                    statusToastLabel = playbackController.cycleResizeMode()
                                    bumpControlsTimer()
                                },
                                modifier = Modifier
                                    .size(38.dp)
                                    .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                    .springPress()
                                    .clip(CircleShape)
                                    .background(Color(0x22FFFFFF))
                                    .border(1.dp, Color(0x2EFFFFFF), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.AspectRatio,
                                    contentDescription = "Zoom / Aspect Ratio",
                                    tint = Color.White,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    bumpControlsTimer()
                                    openSettingsSheet("Captions")
                                },
                                modifier = Modifier
                                    .size(38.dp)
                                    .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                    .springPress()
                                    .clip(CircleShape)
                                    .background(Color(0x22FFFFFF))
                                    .border(1.dp, Color(0x2EFFFFFF), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ClosedCaption,
                                    contentDescription = "Captions",
                                    tint = Color.White,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            IconButton(
                                onClick = {
                                    bumpControlsTimer()
                                    openSettingsSheet("Main")
                                },
                                modifier = Modifier
                                    .size(38.dp)
                                    .tvFocusHighlight(CircleShape, focusedScale = 1.12f)
                                    .springPress()
                                    .clip(CircleShape)
                                    .background(Color(0x22FFFFFF))
                                    .border(1.dp, Color(0x2EFFFFFF), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Settings,
                                    contentDescription = "Player Settings",
                                    tint = Color.White,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = statusToastLabel != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 24.dp)
        ) {
            Box(
                modifier = Modifier
                    .liquidGlass(RoundedCornerShape(50), elevated = true)
                    .padding(horizontal = 18.dp, vertical = 9.dp)
            ) {
                Text(
                    text = statusToastLabel ?: "",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        AnimatedVisibility(
            visible = playerState.activeSkipSegment != null && !isResolvingOverlay && !showRightSettingsSheet,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = 148.dp)
        ) {
            val seg = playerState.activeSkipSegment
            if (seg != null) {
                Box(
                    modifier = Modifier
                        .tvFocusHighlight(RoundedCornerShape(50))
                        .springPress()
                        .liquidGlass(RoundedCornerShape(50), elevated = true)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { performSkipSegment() }
                        .padding(horizontal = 18.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = if (isTv) "⏭ Skip ${seg.label}  (press OK)" else "⏭ Skip ${seg.label}",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = media.isSeries &&
                    nextEpisodeObj != null &&
                    preloadedNextStream != null &&
                    playerState.secondsRemaining in 1..75 &&
                    !isResolvingOverlay &&
                    !showRightSettingsSheet,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = 86.dp)
        ) {
            Box(
                modifier = Modifier
                    .liquidGlass(RoundedCornerShape(22.dp), elevated = true)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column {
                        Text(
                            text = if (isTv) "Up Next in ${playerState.secondsRemaining}s · press OK"
                            else "Up Next in ${playerState.secondsRemaining}s (Buffered)",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        if (nextEpisodeObj != null) {
                            Text(
                                text = "S${nextEpisodeObj.seasonNumber} E${nextEpisodeObj.episodeNumber} • ${nextEpisodeObj.title}",
                                color = Color(0xFFB8BCC8),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .tvFocusHighlight(RoundedCornerShape(50))
                            .springPress()
                            .accentGlassPill(RoundedCornerShape(50), elevation = 8.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                if (nextEpisodeObj != null) {
                                    triggerEpisodeTransition(nextEpisodeObj, preloadedNextStream)
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text("⏭ Next Episode", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showRightSettingsSheet,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onFocusChanged { controlsHaveFocus = it.hasFocus }
                    .background(Color(0x66000000))
                    // Tap outside closes the panel (pointerInput so the remote can't land on it)
                    .pointerInput(Unit) { detectTapGestures { showRightSettingsSheet = false } }
            )
        }

        AnimatedVisibility(
            visible = showRightSettingsSheet,
            enter = slideInHorizontally(
                initialOffsetX = { it },
                animationSpec = spring(dampingRatio = 0.76f, stiffness = 400f)
            ),
            exit = slideOutHorizontally(targetOffsetX = { it }),
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .fillMaxHeight()
                .padding(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .width(304.dp)
                    .fillMaxHeight()
                    .liquidGlass(RoundedCornerShape(24.dp), elevated = true)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (settingsTab != "Main") {
                            Text(
                                text = "←",
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .tvFocusHighlight(RoundedCornerShape(8.dp))
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null
                                    ) { settingsTab = "Main" }
                                    .padding(horizontal = 6.dp)
                            )
                        }
                        Text(
                            text = when (settingsTab) {
                                "Quality" -> "Quality"
                                "Audio" -> "Audio"
                                "Captions" -> "Captions"
                                "Speed" -> "Speed"
                                "Servers" -> "Servers (${candidateServersList.size})"
                                else -> "Settings"
                            },
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                    Text(
                        text = "✕",
                        color = Color.White,
                        fontSize = 17.sp,
                        modifier = Modifier
                            .tvFocusHighlight(CircleShape)
                            .springPress()
                            .clip(CircleShape)
                            .background(Color(0x1EFFFFFF))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { showRightSettingsSheet = false }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                when (settingsTab) {
                    "Main" -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            item {
                                val qualitySummary = playerState.currentVideoResolutionLabel?.let { playing ->
                                    if (playerState.selectedQuality.shortLabel == "Auto" || playerState.selectedQuality.shortLabel == "Highest") {
                                        "${playerState.selectedQuality.shortLabel} · $playing"
                                    } else {
                                        playerState.selectedQuality.shortLabel
                                    }
                                } ?: playerState.selectedQuality.shortLabel
                                RightDrawerMainItem(
                                    modifier = Modifier.focusRequester(sheetFirstFocus),
                                    iconText = "HD",
                                    isBoxedIcon = true,
                                    title = "Quality",
                                    subtitle = qualitySummary
                                ) { settingsTab = "Quality" }
                            }
                            item {
                                RightDrawerMainItem(
                                    iconText = "🔊",
                                    isBoxedIcon = false,
                                    title = "Audio",
                                    subtitle = playerState.selectedAudioMode
                                ) { settingsTab = "Audio" }
                            }
                            item {
                                val capLabel = when {
                                    playerState.selectedSubtitleIndex == -1 -> "Off"
                                    playerState.availableSubtitles.isNotEmpty() ->
                                        playerState.availableSubtitles.getOrNull(playerState.selectedSubtitleIndex)?.label ?: "English"
                                    playerState.hasEmbeddedCaptions -> "Embedded CC"
                                    else -> "Off"
                                }
                                RightDrawerMainItem(
                                    iconText = "CC",
                                    isBoxedIcon = true,
                                    title = "Captions",
                                    subtitle = capLabel
                                ) { settingsTab = "Captions" }
                            }
                            item {
                                val speedLabel = if (playerState.playbackSpeed == 1.0f) "Normal" else "${playerState.playbackSpeed}x"
                                RightDrawerMainItem(
                                    iconText = "⏲",
                                    isBoxedIcon = false,
                                    title = "Speed",
                                    subtitle = speedLabel
                                ) { settingsTab = "Speed" }
                            }
                            item {
                                RightDrawerMainItem(
                                    iconText = "⏭",
                                    isBoxedIcon = false,
                                    title = "Auto-Skip",
                                    subtitle = if (autoSkipEnabled) "Enabled" else "Disabled"
                                ) {
                                    autoSkipEnabled = !autoSkipEnabled
                                    ServiceLocator.streamCache.autoSkipEnabled = autoSkipEnabled
                                }
                            }
                            item {
                                RightDrawerMainItem(
                                    iconText = "Aa",
                                    isBoxedIcon = true,
                                    title = "Caption Size",
                                    subtitle = captionScaleLabel
                                ) {
                                    captionScale = when (captionScale) {
                                        0.8f -> 1.0f
                                        1.0f -> 1.3f
                                        1.3f -> 1.6f
                                        else -> 0.8f
                                    }
                                }
                            }
                            item {
                                RightDrawerMainItem(
                                    iconText = "🖥",
                                    isBoxedIcon = false,
                                    title = "Servers (${candidateServersList.size})",
                                    subtitle = playerState.activeServerLabel
                                ) { settingsTab = "Servers" }
                            }
                        }
                    }

                    "Quality" -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(playerState.availableQualities) { qIdx, qOpt ->
                                RightDrawerSubOption(
                                    modifier = if (qIdx == 0) Modifier.focusRequester(sheetFirstFocus) else Modifier,
                                    label = qOpt.label,
                                    isSelected = playerState.selectedQuality.label == qOpt.label
                                ) {
                                    playbackController.setQuality(qOpt)
                                    settingsTab = "Main"
                                }
                            }
                        }
                    }

                    "Audio" -> {
                        val audioModes = listOf("Default (Original Audio)", "English Boost")
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(audioModes) { aIdx, mode ->
                                RightDrawerSubOption(
                                    modifier = if (aIdx == 0) Modifier.focusRequester(sheetFirstFocus) else Modifier,
                                    label = mode,
                                    isSelected = playerState.selectedAudioMode == mode
                                ) {
                                    playbackController.setAudioMode(mode)
                                    settingsTab = "Main"
                                }
                            }
                        }
                    }

                    "Captions" -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            item {
                                RightDrawerSubOption(
                                    modifier = Modifier.focusRequester(sheetFirstFocus),
                                    label = "Off",
                                    isSelected = playerState.selectedSubtitleIndex == -1
                                ) {
                                    playbackController.selectSubtitleIndex(-1)
                                    settingsTab = "Main"
                                }
                            }
                            if (playerState.hasEmbeddedCaptions) {
                                item {
                                    RightDrawerSubOption(
                                        label = "Embedded Stream Captions",
                                        isSelected = playerState.selectedSubtitleIndex == -2
                                    ) {
                                        playbackController.selectSubtitleIndex(-2)
                                        settingsTab = "Main"
                                    }
                                }
                            }
                            itemsIndexed(playerState.availableSubtitles) { idx, sub ->
                                RightDrawerSubOption(
                                    label = sub.label,
                                    isSelected = playerState.selectedSubtitleIndex == idx
                                ) {
                                    playbackController.selectSubtitleIndex(idx)
                                    settingsTab = "Main"
                                }
                            }
                            if (com.victor.stream.player.SubDlSubtitles.isConfigured && !media.isAnime) {
                                item {
                                    RightDrawerSubOption(
                                        label = if (subdlSearching) "Searching SubDL\u2026" else "\uD83D\uDD0D  Find more subtitles (SubDL)",
                                        isSelected = false
                                    ) {
                                        searchSubDl(manual = true)
                                    }
                                }
                            }
                        }
                    }

                    "Speed" -> {
                        val speeds = listOf(
                            0.5f to "0.5x",
                            0.75f to "0.75x",
                            1.0f to "Normal (1x)",
                            1.25f to "1.25x",
                            1.5f to "1.5x",
                            2.0f to "2.0x"
                        )
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(speeds) { sIdx, (spdVal, spdText) ->
                                RightDrawerSubOption(
                                    modifier = if (sIdx == 0) Modifier.focusRequester(sheetFirstFocus) else Modifier,
                                    label = spdText,
                                    isSelected = playerState.playbackSpeed == spdVal
                                ) {
                                    playbackController.setSpeed(spdVal)
                                    settingsTab = "Main"
                                }
                            }
                        }
                    }

                    "Servers" -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            itemsIndexed(candidateServersList) { svIdx, candidate: ServerCandidate ->
                                val isCurrent = playerState.activeProviderId == candidate.providerId
                                val cachedStream = ServiceLocator.resolveStreamUseCase.getCachedStream(
                                    media.id,
                                    activeEpisode,
                                    candidate.providerId
                                )
                                val displayLabel = if (cachedStream != null) {
                                    "${candidate.label} ⚡"
                                } else {
                                    candidate.label
                                }
                                RightDrawerSubOption(
                                    modifier = if (svIdx == 0) Modifier.focusRequester(sheetFirstFocus) else Modifier,
                                    label = displayLabel,
                                    isSelected = isCurrent
                                ) {
                                    showRightSettingsSheet = false
                                    val savedPos = playbackController.exoPlayer.currentPosition.coerceAtLeast(0L)
                                    if (cachedStream != null) {
                                        val updatedSession = activeSession.copy(
                                            stream = cachedStream,
                                            startAtMs = savedPos,
                                            origin = PlayOrigin.MANUAL_SERVER
                                        )
                                        ServiceLocator.sessionStore.put(updatedSession)
                                        activeSession = updatedSession
                                        statusToastLabel = "Switched to ${cachedStream.serverLabel}"
                                        playbackController.prepare(
                                            media = media,
                                            stream = cachedStream,
                                            startAtMs = savedPos,
                                            episodeTitle = activeEpisode?.title
                                        )
                                    } else {
                                        val singlePlan = activeSession.plan.copy(candidates = listOf(candidate))
                                        resolveOverlayText = "Loading ${candidate.label}..."
                                        resolveSingleCandidateOrPlan(
                                            planToRun = singlePlan,
                                            targetEpisode = activeEpisode,
                                            startAtMs = savedPos,
                                            origin = PlayOrigin.MANUAL_SERVER
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (isResolvingOverlay) {
            ResolvingOverlay(
                statusText = resolveOverlayText,
                onCancel = {
                    activeResolverJob?.cancel()
                    ServiceLocator.streamResolver.cancelActive()
                    isResolvingOverlay = false
                }
            )
        }

        if (playerState.playerErrorMessage != null) {
            Text(
                text = playerState.playerErrorMessage!!,
                color = Color(0xFFFF5252),
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 58.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(8.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            )
        }

        if (isCasting) {
            CastingOverlay(
                media = media,
                episode = activeEpisode,
                onStopCasting = {
                    // Carry on playing on the phone from where the TV was
                    val pos = CastController.stop()
                    playbackController.exoPlayer.seekTo(pos)
                    playbackController.exoPlayer.play()
                }
            )
        }
        if (showCastPicker) {
            CastDevicePickerDialog(onDismiss = { showCastPicker = false })
        }
    }
}

@Composable
fun RightDrawerMainItem(
    iconText: String,
    isBoxedIcon: Boolean,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight(RoundedCornerShape(14.dp), focusedScale = 1.03f)
            .springPress()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x14FFFFFF))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (isBoxedIcon) {
            Box(
                modifier = Modifier
                    .size(width = 24.dp, height = 19.dp)
                    .border(1.3.dp, Color.White, RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = iconText, color = Color.White, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
            }
        } else {
            Box(
                modifier = Modifier.size(width = 24.dp, height = 19.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(text = iconText, color = Color.White, fontSize = 14.sp)
            }
        }
        Text(
            text = title,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = Color(0xFFB8BCC8),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 110.dp)
            )
        }
        Text(text = "›", color = Color(0xFF9EA3B0), fontSize = 18.sp, fontWeight = FontWeight.Light)
    }
}

@Composable
fun RightDrawerSubOption(
    label: String,
    isSelected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .tvFocusHighlight(RoundedCornerShape(14.dp), focusedScale = 1.03f)
            .springPress()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isSelected) Color(0x28FFFFFF) else Color(0x0DFFFFFF))
            .then(
                if (isSelected) Modifier.border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(14.dp))
                else Modifier
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = if (isSelected) Color.White else Color.LightGray,
            fontSize = 13.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (isSelected) {
            Text(text = "✓", color = Color(0xFFFF2438), fontSize = 15.sp, fontWeight = FontWeight.Black)
        }
    }
}