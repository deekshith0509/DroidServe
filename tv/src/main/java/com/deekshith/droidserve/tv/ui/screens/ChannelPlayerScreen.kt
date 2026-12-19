package com.deekshith.droidserve.tv.ui.screens

import android.os.Build
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.ui.viewinterop.AndroidView
import com.deekshith.droidserve.tv.BufferingStallEvaluator
import com.deekshith.droidserve.tv.PlaybackRetryBudget
import com.deekshith.droidserve.tv.StreamLink
import com.deekshith.droidserve.tv.UiScreen
import com.deekshith.droidserve.tv.ui.ContextAction
import com.deekshith.droidserve.tv.ui.ContextMenu
import com.deekshith.droidserve.tv.ui.DsColor
import com.deekshith.droidserve.tv.ui.DsIcon
import com.deekshith.droidserve.tv.ui.DsIcons
import com.deekshith.droidserve.tv.ui.DsTextField
import com.deekshith.droidserve.tv.ui.DsType
import com.deekshith.droidserve.tv.ui.FocusRow
import com.deekshith.droidserve.tv.ui.InitialFocus
import com.deekshith.droidserve.tv.ui.NavChip
import com.deekshith.droidserve.tv.ui.Thumb
import com.deekshith.droidserve.tv.ui.iconForLink
import kotlinx.coroutines.delay

private const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android TV) DroidServe/ExoPlayer"
private const val MAX_RETRIES = 5
// A stream must play this long before a later drop re-earns a full retry budget; without it a
// stream that flaps READY<->error resets the counter forever and the player reconnects endlessly.
private const val STABLE_MS = 20_000L

// ISO 639-2 -> ISO 639-1 for correct Locale.forLanguageTag() normalization.
private val ISO639_2_TO_1 = mapOf(
    "hin" to "hi", "eng" to "en", "tel" to "te", "tam" to "ta", "kan" to "kn",
    "mal" to "ml", "ben" to "bn", "mar" to "mr", "guj" to "gu", "urd" to "ur",
    "pan" to "pa", "ori" to "or", "fra" to "fr", "deu" to "de", "spa" to "es",
    "jpn" to "ja", "kor" to "ko", "zho" to "zh", "ara" to "ar", "rus" to "ru"
)

private fun normalizeIso639(code: String): String {
    val c = code.trim().lowercase()
    return ISO639_2_TO_1[c.take(3)] ?: if (c.length <= 2) c else c.take(2)
}

/**
 * Full-screen native IPTV player. ExoPlayer lives in BrowseViewModel so channel-flip navigation
 * (player -> EPG guide -> player) doesn't restart playback. One long-lived ExoPlayer plays the
 * current channel; flipping channels swaps the media source (no recreate -> instant zap, flat RAM).
 *
 * Remote: **up/down** flip channels * **OK/left** channel-list overlay * **right** last channel *
 * **digits** zap * **MENU** audio/subtitle/speed/fit/sleep * per-channel User-Agent/Referer on
 * the data source; dropped streams auto-reconnect with exponential backoff; EPG bar shows
 * now/next when a guide exists.
 */
@OptIn(UnstableApi::class)
@Composable
fun ChannelPlayerScreen(
    state: UiScreen.ChannelPlayer,
    exo: ExoPlayer,
    getPlaybackPosition: (String) -> Long,
    savePlaybackPosition: (String, Long) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onJump: (Int) -> Unit,
    onOverlay: (Boolean) -> Unit,
    onDigit: (Int) -> Unit,
    onExternal: () -> Unit,
    onPreviousChannel: () -> Unit,
    onSaveToHome: () -> Unit,
    onGuide: () -> Unit,
    onVlc: () -> Unit = {},
    onVlcAll: () -> Unit = {},
    vlcInstalled: Boolean = false,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var playerState by remember { mutableIntStateOf(Player.STATE_IDLE) }
    var failed by remember { mutableStateOf(false) }
    var reconnectAttempt by remember { mutableIntStateOf(0) }
    var retryPositionMs by remember { mutableLongStateOf(0L) }
    val retryBudget = remember { PlaybackRetryBudget(MAX_RETRIES, STABLE_MS) }
    val lastLoadedUrl = remember { arrayOf<String?>(null) }
    var tracks by remember { mutableStateOf<Tracks?>(null) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var menuOpen by remember { mutableStateOf(false) }
    var sleepMin by remember { mutableIntStateOf(0) }
    var slept by remember { mutableStateOf(false) }
    var userPaused by remember { mutableStateOf(false) }
    var retryCtr by remember { mutableIntStateOf(0) }
    var preferredAudioLang by remember { mutableStateOf<String?>(null) }
    val latestPreferredLang = rememberUpdatedState(preferredAudioLang)
    val latestOnNext = rememberUpdatedState(onNext)
    var overlayCategory by remember { mutableStateOf<String?>(null) }
    var overlayQuery by remember { mutableStateOf("") }
    var overlayCategoryFilter by remember { mutableStateOf("") }

    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                playerState = s
                if (s == Player.STATE_READY) {
                    reconnectAttempt = 0; failed = false; retryPositionMs = 0L
                    retryBudget.ready(android.os.SystemClock.elapsedRealtime())
                }
                if (s == Player.STATE_ENDED) {
                    // Live streams never "end" cleanly: a STATE_ENDED on a dynamic window is an
                    // upstream drop — trigger the standard reconnect path, don't flip channels.
                    if (exo.isCurrentMediaItemDynamic) {
                        val attempt = retryBudget.error(android.os.SystemClock.elapsedRealtime())
                        if (attempt != null) reconnectAttempt = attempt else { failed = true; reconnectAttempt = 0 }
                    } else {
                        // VOD on a real playlist with a next item: advance. Otherwise stay put so a
                        // single-channel "queue" or last-channel-ended doesn't restart in a loop.
                        latestOnNext.value()
                    }
                }
            }
            override fun onPlayerError(e: PlaybackException) {
                var cause: Throwable? = e.cause
                var httpStatus: Int? = null
                var dnsDead = false
                while (cause != null) {
                    if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) httpStatus = cause.responseCode
                    if (cause is java.net.UnknownHostException) dnsDead = true
                    cause = cause.cause
                }
                // Non-recoverable: dead DNS, 4xx HTTP, file not found, or parse failure
                // (parse failure catches GDrive quota HTML masquerading as video).
                if (dnsDead ||
                    e.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                    e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                    httpStatus in 400..499) {
                    failed = true; reconnectAttempt = 0; return
                }
                // Save position for VOD retry; for live streams currentPosition is irrelevant.
                val pos = exo.currentPosition
                if (pos > 3_000L) retryPositionMs = pos
                val attempt = retryBudget.error(android.os.SystemClock.elapsedRealtime())
                if (attempt != null) reconnectAttempt = attempt
                else { failed = true; reconnectAttempt = 0 }
            }
            override fun onTracksChanged(t: Tracks) {
                tracks = t
                val pref = latestPreferredLang.value ?: return
                t.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { g ->
                    for (i in 0 until g.length) {
                        if (!g.isTrackSupported(i)) continue
                        val lang = g.getTrackFormat(i).language ?: continue
                        if (normalizeIso639(lang) == normalizeIso639(pref)) {
                            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                                .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                            return
                        }
                    }
                }
            }
        }
        exo.addListener(listener)
        onDispose { exo.removeListener(listener) }
    }

    // Save resume position when leaving the channel (channel flip or screen navigation).
    // Only persist for seekable VOD: live HLS has a sliding/dynamic window, so a saved position
    // (isCurrentMediaItemDynamic) produces garbage seeks / failed joins on the next tune. A VOD
    // watched to the end is cleared so it restarts next time instead of resuming at the credits.
    DisposableEffect(state.current.id) {
        onDispose {
            val pos = exo.currentPosition
            val dur = exo.duration
            if (!exo.isCurrentMediaItemDynamic && dur > 0L && pos > 3_000L && pos < dur - 10_000L) {
                savePlaybackPosition(state.current.url, pos)
            } else if (!exo.isCurrentMediaItemDynamic && dur > 0L && pos >= dur - 10_000L) {
                savePlaybackPosition(state.current.url, 0L) // finished VOD → clear stored resume
            }
            // live stream or unknown duration → never persist a resume position
        }
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_STOP -> exo.pause()
                Lifecycle.Event.ON_START -> if (!slept && !userPaused) exo.play()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // Keep the TV awake while the player is on-screen.
    DisposableEffect(Unit) {
        val window = (context as? android.app.Activity)?.window
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // Network recovery: when connectivity is restored and the stream is in failed state, retry.
    DisposableEffect(Unit) {
        val cm = context.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                as android.net.ConnectivityManager
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                if (failed) retryCtr++
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { cm.registerDefaultNetworkCallback(cb) }
        }
        onDispose { runCatching { cm.unregisterNetworkCallback(cb) } }
    }

    val current = state.current
    LaunchedEffect(current.id, retryCtr) {
        // If the player already has this URL loaded and is healthy, skip re-preparing
        // (happens when returning from EPG guide navigation without changing channel).
        if (retryCtr == 0 && lastLoadedUrl[0] == current.url &&
            exo.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING)) {
            playerState = exo.playbackState
            return@LaunchedEffect
        }
        failed = false; slept = false; userPaused = false; reconnectAttempt = 0
        retryPositionMs = 0L; retryBudget.reset(); lastLoadedUrl[0] = current.url
        // RTMP is not supported by ExoPlayer — fail immediately so the user sees the external-player
        // option without burning through 3 retries and 30 seconds of spinner.
        if (current.url.startsWith("rtmp://", ignoreCase = true) ||
            current.url.startsWith("rtmps://", ignoreCase = true)) {
            failed = true; return@LaunchedEffect
        }
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(current.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_UA)
            .setConnectTimeoutMs(12_000)   // raised from 8s — TCP connect during Doze/power-save needs more room
            .setReadTimeoutMs(30_000)      // raised from 15s — brief Doze windows on the phone server
                                           // can stall responses; 15s triggered false reconnect cycles
            .setAllowCrossProtocolRedirects(true)
        current.referrer?.takeIf { it.isNotBlank() }
            ?.let { http.setDefaultRequestProperties(mapOf("Referer" to it)) }
        val resumeMs = getPlaybackPosition(current.url)
        exo.setMediaSource(DefaultMediaSourceFactory(http).createMediaSource(MediaItem.fromUri(current.url)))
        exo.prepare()
        exo.playWhenReady = true
        if (resumeMs > 3_000L) exo.seekTo(resumeMs)
    }

    // Coroutine-based reconnect with exponential backoff (replaces Handler.postDelayed to
    // eliminate the race where a stale handler fires after the channel has already changed).
    LaunchedEffect(reconnectAttempt, current.id) {
        if (reconnectAttempt <= 0) return@LaunchedEffect
        delay(minOf(1_200L shl (reconnectAttempt - 1), 30_000L))
        runCatching { exo.prepare(); exo.playWhenReady = true }
        if (retryPositionMs > 3_000L && !exo.isCurrentMediaItemDynamic) exo.seekTo(retryPositionMs)
    }

    // Buffering stall watchdog: if no buffer progress in 10 s while STATE_BUFFERING, the
    // phone's SAF read has stalled (or the range response hung). Trigger the standard retry
    // path so the player self-heals without waiting the full 30 s read timeout.
    // Keyed on playerState+retryCtr so it restarts on every new buffering session.
    LaunchedEffect(playerState, retryCtr) {
        if (playerState != Player.STATE_BUFFERING) return@LaunchedEffect
        val startBuffered = exo.bufferedPosition
        val startPlayPos = exo.currentPosition
        delay(10_000L)
        if (playerState != Player.STATE_BUFFERING) return@LaunchedEffect
        if (BufferingStallEvaluator.hasStalled(startBuffered, exo.bufferedPosition, startPlayPos, exo.currentPosition)) {
            val pos = exo.currentPosition
            if (pos > 3_000L) retryPositionMs = pos
            val attempt = retryBudget.error(android.os.SystemClock.elapsedRealtime())
            if (attempt != null) reconnectAttempt = attempt else { failed = true; reconnectAttempt = 0 }
        }
    }

    // Auto-retry after 60 s in the failed state so the player self-heals when the phone wakes
    // from Doze without requiring user interaction (network-change callbacks only fire when the
    // TV's own connectivity changes, not when the remote phone server becomes reachable again).
    // RTMP is excluded — it always fails immediately and would just spin forever.
    LaunchedEffect(failed, current.id) {
        val isRtmp = current.url.startsWith("rtmp://", ignoreCase = true) ||
            current.url.startsWith("rtmps://", ignoreCase = true)
        if (!failed || isRtmp) return@LaunchedEffect
        delay(60_000L)
        if (failed) retryCtr++
    }

    // Sleep timer: after the chosen delay, pause and show a resume prompt.
    LaunchedEffect(sleepMin) {
        if (sleepMin <= 0) return@LaunchedEffect
        delay(sleepMin * 60_000L)
        exo.pause(); slept = true
    }

    val playerFocus = remember { FocusRequester() }
    val overlayFocus = remember { FocusRequester() }
    LaunchedEffect(state.overlayOpen, menuOpen) {
        if (!state.overlayOpen && !menuOpen) runCatching { playerFocus.requestFocus() }
    }

    var infoVisible by remember { mutableStateOf(true) }
    // Keyed only on index — EPG data updates don't restart the 6-second timer (avoids banner flicker
    // every time the EPG poller updates the now/next title while the user is watching).
    LaunchedEffect(state.index) { infoVisible = true; delay(6000); infoVisible = false }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(playerFocus)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (state.overlayOpen || menuOpen || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                infoVisible = true
                val code = ev.nativeKeyEvent.keyCode
                if (slept) {
                    return@onPreviewKeyEvent when (code) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { slept = false; exo.play(); true }
                        else -> false
                    }
                }
                if (failed && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)) {
                    retryCtr++; return@onPreviewKeyEvent true
                }
                digitOf(code)?.let { onDigit(it); return@onPreviewKeyEvent true }
                // Allow seeking in both READY and BUFFERING states; duration > 0 means the
                // container header was parsed so the file is a fixed-length asset, not live.
                val isVod = exo.duration > 0L && !exo.isCurrentMediaItemDynamic
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { onPrev(); true }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { onNext(); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { onOverlay(true); true }
                    // VOD: left/right seeks 10s/30s; live: left opens overlay, right switches last channel.
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (isVod) {
                        exo.seekTo(maxOf(0L, exo.currentPosition - 10_000L)); true
                    } else { onOverlay(true); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (isVod) {
                        val dur = exo.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                        exo.seekTo(minOf(dur, exo.currentPosition + 30_000L)); true
                    } else { onPreviousChannel(); true }
                    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_MODE -> { menuOpen = true; true }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE ->
                        { if (exo.isPlaying) { exo.pause(); userPaused = true } else { exo.play(); userPaused = false }; true }
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (isVod) {
                            val dur = exo.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                            exo.seekTo(minOf(dur, exo.currentPosition + 30_000L))
                        }
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (isVod) exo.seekTo(maxOf(0L, exo.currentPosition - 10_000L))
                        true
                    }
                    KeyEvent.KEYCODE_MEDIA_STOP -> { exo.pause(); userPaused = true; true }
                    else -> false
                }
            },
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    player = exo
                    isFocusable = false
                    descendantFocusability = android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    setBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { it.resizeMode = resizeMode },
            onRelease = { it.player = null },
        )

        when {
            slept -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                DsIcon(DsIcons.Play, tint = DsColor.Amber, size = 40.dp)
                Spacer(Modifier.height(10.dp))
                Text("Sleep timer — press OK to resume", style = DsType.Title)
            }
            failed -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val isRtmp = current.url.startsWith("rtmp://", ignoreCase = true) || current.url.startsWith("rtmps://", ignoreCase = true)
                DsIcon(DsIcons.Warning, tint = DsColor.Coral, size = 40.dp)
                Spacer(Modifier.height(10.dp))
                Text("“${current.label}”".let { "Can't play $it" }, style = DsType.Title)
                Spacer(Modifier.height(4.dp))
                if (isRtmp)
                    Text("RTMP stream — press MENU to open in VLC/external player", style = DsType.Meta)
                else
                    Text("Press OK to retry · ↑/↓ for another channel · MENU to open externally", style = DsType.Meta)
            }
            reconnectAttempt > 0 -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = DsColor.Amber, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(10.dp))
                Text("Reconnecting… ($reconnectAttempt / $MAX_RETRIES)", style = DsType.Meta)
            }
            playerState == Player.STATE_BUFFERING ->
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (current.logo != null) {
                        Thumb(current.logo, iconForLink(current.url),
                            Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)),
                            fallbackTint = DsColor.Muted, iconSize = 32.dp, contentScale = ContentScale.Fit)
                        Spacer(Modifier.height(16.dp))
                    }
                    CircularProgressIndicator(color = DsColor.Amber, modifier = Modifier.size(44.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(current.label, style = DsType.Item, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val pct = exo.bufferedPercentage
                    if (pct in 1..99) {
                        Spacer(Modifier.height(4.dp))
                        Text("$pct%", style = DsType.Caption.copy(color = DsColor.Amber))
                    }
                }
        }

        if (state.numberInput.isNotEmpty()) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(36.dp)
                    .background(DsColor.Ink.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 22.dp, vertical = 12.dp),
            ) { Text(state.numberInput, style = DsType.Hero.copy(color = DsColor.Amber)) }
        }

        if ((infoVisible || state.overlayOpen) && !slept) {
            val isLive = exo.playbackState == Player.STATE_READY && exo.isCurrentMediaItemDynamic
            ChannelInfoBar(state, isLive, Modifier.align(Alignment.BottomStart))
        }

        if (state.overlayOpen) {
            ChannelOverlay(state, overlayFocus, overlayCategory, overlayQuery, overlayCategoryFilter,
                { overlayCategory = it }, { overlayQuery = it }, { overlayCategoryFilter = it },
                onDismiss = { onOverlay(false) }, onJump)
        }
    }

    if (menuOpen) {
        ContextMenu("Player", playerMenuActions(exo, tracks, resizeMode, sleepMin, { resizeMode = it }, { sleepMin = it; slept = false }, onExternal, state.title, onSaveToHome, onGuide, state.canGuide, vlcInstalled, state.channels.isNotEmpty(), onVlc, onVlcAll, onAudioLangSelected = { preferredAudioLang = it }), onDismiss = { menuOpen = false })
    }

    LaunchedEffect(Unit) { runCatching { playerFocus.requestFocus() } }
}

@OptIn(UnstableApi::class)
private fun playerMenuActions(
    exo: ExoPlayer,
    tracks: Tracks?,
    resizeMode: Int,
    sleepMin: Int,
    onResize: (Int) -> Unit,
    onSleep: (Int) -> Unit,
    onExternal: () -> Unit,
    saveTitle: String?,
    onSave: () -> Unit,
    onGuide: () -> Unit,
    canGuide: Boolean,
    vlcInstalled: Boolean,
    hasChannels: Boolean,
    onVlc: () -> Unit,
    onVlcAll: () -> Unit,
    onAudioLangSelected: (String?) -> Unit,
): List<ContextAction> = buildList {
    if (canGuide) add(ContextAction("TV guide (now & next)", DsIcons.Info) { onGuide() })
    if (saveTitle != null) add(ContextAction("Save “$saveTitle” to Home", DsIcons.Link) { onSave() })
    if (vlcInstalled) {
        add(ContextAction("Play this channel in VLC", DsIcons.Play) { onVlc() })
        if (hasChannels) add(ContextAction("Play all in VLC", DsIcons.Play) { onVlcAll() })
    }
    val groups = tracks?.groups ?: emptyList()

    // Compact audio: single cycling item instead of one-per-track flood
    val audioTracks = groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { i -> g to i } }
    if (audioTracks.size > 1) {
        val selIdx = audioTracks.indexOfFirst { (g, i) -> g.isTrackSelected(i) }.coerceAtLeast(0)
        val (sg, si) = audioTracks[selIdx]
        val label = trackName(sg.getTrackFormat(si), si)
        val nextIdx = (selIdx + 1) % audioTracks.size
        val (ng, ni) = audioTracks[nextIdx]
        add(ContextAction("Audio: $label (${selIdx + 1}/${audioTracks.size}) →", DsIcons.Play) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setOverrideForType(TrackSelectionOverride(ng.mediaTrackGroup, ni)).build()
            onAudioLangSelected(ng.getTrackFormat(ni).language)
        })
    }

    // Compact subtitles: single cycling item (Off -> track 1 -> ... -> Off)
    val subTracks = groups.filter { it.type == C.TRACK_TYPE_TEXT }
        .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { i -> g to i } }
    if (subTracks.isNotEmpty()) {
        val disabled = exo.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        val selIdx = if (disabled) -1 else subTracks.indexOfFirst { (g, i) -> g.isTrackSelected(i) }
        val curLabel = if (selIdx < 0) "Off" else subTracks[selIdx].let { (g, i) -> trackName(g.getTrackFormat(i), i) }
        val countLabel = if (selIdx < 0) "Off" else "${selIdx + 1}/${subTracks.size}"
        add(ContextAction("Subtitles: $curLabel ($countLabel) →", DsIcons.ListView) {
            if (selIdx < 0 || selIdx + 1 >= subTracks.size) {
                if (selIdx < 0) {
                    val (ng, ni) = subTracks[0]
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(ng.mediaTrackGroup, ni)).build()
                } else {
                    exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
            } else {
                val (ng, ni) = subTracks[selIdx + 1]
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(ng.mediaTrackGroup, ni)).build()
            }
        })
    }

    // Playback speed cycling: 1x -> 1.5x -> 2x -> 1x
    val speeds = floatArrayOf(1.0f, 1.5f, 2.0f)
    val speedLabels = arrayOf("1x", "1.5x", "2x")
    val curSpeedIdx = speeds.indexOfFirst { kotlin.math.abs(it - exo.playbackParameters.speed) < 0.1f }.coerceAtLeast(0)
    val nextSpeedIdx = (curSpeedIdx + 1) % speeds.size
    add(ContextAction("Speed: ${speedLabels[curSpeedIdx]} →", DsIcons.Play) {
        exo.setPlaybackSpeed(speeds[nextSpeedIdx])
    })

    add(ContextAction("Video fit · ${fitName(resizeMode)}", DsIcons.ListView) { onResize(nextFit(resizeMode)) })
    add(ContextAction("Sleep timer · ${sleepName(sleepMin)}", DsIcons.Chevron) { onSleep(nextSleep(sleepMin)) })
    add(ContextAction("Open in external player", DsIcons.Link) { onExternal() })
}

@Composable
private fun ChannelInfoBar(state: UiScreen.ChannelPlayer, isLive: Boolean, modifier: Modifier) {
    val ch = state.current
    val epg = state.epg
    Column(
        modifier.fillMaxWidth()
            .background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, DsColor.Ink.copy(alpha = 0.95f))))
            .padding(horizontal = 36.dp, vertical = 20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Channel number badge
            Box(
                Modifier.background(DsColor.Amber.copy(alpha = 0.18f), RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
            ) { Text("${state.index + 1}", style = DsType.Title.copy(color = DsColor.Amber)) }
            Spacer(Modifier.width(14.dp))
            if (ch.logo != null) {
                Thumb(ch.logo, iconForLink(ch.url), Modifier.size(36.dp).clip(RoundedCornerShape(8.dp)),
                    fallbackTint = DsColor.Muted, iconSize = 20.dp, contentScale = ContentScale.Fit)
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ch.label, style = DsType.Title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (isLive) {
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.background(DsColor.Coral.copy(alpha = 0.85f), RoundedCornerShape(4.dp)).padding(horizontal = 7.dp, vertical = 3.dp)) {
                            Text("LIVE", style = DsType.Caption.copy(color = Color.White))
                        }
                    }
                }
                val sub = when {
                    epg?.now != null -> "Now: ${epg.now}" + (epg.next?.let { "  ·  Next: $it" } ?: "")
                    ch.group != null -> ch.group
                    else -> "Channel ${state.index + 1} of ${state.channels.size}"
                }
                Text(sub, style = DsType.Meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(16.dp))
            Text("▲▼ zap  OK list  → last  ☰ menu", style = DsType.Caption.copy(color = DsColor.Muted))
        }
        epg?.progress(System.currentTimeMillis())?.let { p ->
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)).background(DsColor.Line)) {
                Box(Modifier.fillMaxWidth(p).height(3.dp).background(DsColor.Amber))
            }
            epg.next?.let { next ->
                Spacer(Modifier.height(4.dp))
                Text("Up next: $next", style = DsType.Caption.copy(color = DsColor.Muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ChannelOverlay(
    state: UiScreen.ChannelPlayer,
    firstFocus: FocusRequester,
    category: String?,
    query: String,
    categoryFilter: String,
    onCategoryChange: (String?) -> Unit,
    onQueryChange: (String) -> Unit,
    onCategoryFilterChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onJump: (Int) -> Unit,
) {
    val searchFocus = remember { FocusRequester() }
    val groupSearchFocus = remember { FocusRequester() }
    // Track text-field focus so Back routes to list instead of dismissing overlay entirely.
    var searchHasFocus by remember { mutableStateOf(false) }
    var groupFilterHasFocus by remember { mutableStateOf(false) }
    val categories = remember(state.channels) { state.channels.mapNotNull { it.group }.distinct().sorted() }
    val f = query.trim().lowercase()
    val filtered = remember(state.channels, category, f) {
        state.channels.withIndex().filter { (_, ch) ->
            (category == null || ch.group == category) && (f.isEmpty() || ch.label.lowercase().contains(f))
        }
    }
    val focusRow = filtered.indexOfFirst { it.index == state.index }.let { if (it >= 0) it else 0 }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = focusRow.coerceAtLeast(0))
    LaunchedEffect(category, f) {
        if (category != null || f.isNotEmpty()) runCatching { listState.scrollToItem(0) }
        else runCatching { listState.scrollToItem(focusRow.coerceAtLeast(0)) }
    }
    val visibleCategories = remember(categories, categoryFilter) {
        if (categoryFilter.isBlank()) categories
        else categories.filter { it.lowercase().contains(categoryFilter.trim().lowercase()) }
    }

    Box(
        Modifier
            .fillMaxHeight()
            .width(440.dp)
            .background(DsColor.Ink.copy(alpha = 0.97f))
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (e.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
                    // Back from a text field returns focus to the channel list (keeps overlay open).
                    // Back from the channel list dismisses the overlay.
                    if (searchHasFocus || groupFilterHasFocus) runCatching { firstFocus.requestFocus() }
                    else onDismiss()
                    true
                } else false
            },
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp)) {
            // Header: active group name + visible channel count
            val countLabel = when {
                query.isNotBlank() -> "${filtered.size} match${if (filtered.size != 1) "es" else ""}"
                category != null -> "${filtered.size} channels"
                else -> "${state.channels.size} channels"
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(category ?: "All Channels", style = DsType.Section,
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.width(8.dp))
                Text(countLabel, style = DsType.Caption.copy(color = DsColor.Amber))
            }
            Spacer(Modifier.height(10.dp))
            DsTextField(query, { onQueryChange(it) }, "Search channels…",
                Modifier
                    .fillMaxWidth()
                    .focusRequester(searchFocus)
                    .focusProperties { down = if (categories.size > 25) groupSearchFocus else firstFocus }
                    .onFocusChanged { searchHasFocus = it.hasFocus })
            Spacer(Modifier.height(4.dp))
            Text("Back → list  ▼ / D-pad → channels", style = DsType.Caption.copy(color = DsColor.Muted))
            if (categories.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                if (categories.size > 25) {
                    DsTextField(categoryFilter, { onCategoryFilterChange(it) }, "Filter groups (e.g. India)…",
                        Modifier
                            .fillMaxWidth()
                            .focusRequester(groupSearchFocus)
                            .focusProperties { down = firstFocus }
                            .onFocusChanged { groupFilterHasFocus = it.hasFocus })
                    Spacer(Modifier.height(6.dp))
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { NavChip("All", null, active = category == null) { onCategoryChange(null); onCategoryFilterChange("") } }
                    items(visibleCategories.size) { i ->
                        val c = visibleCategories[i]
                        NavChip(c, null, active = category == c) { onCategoryChange(c) }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            if (filtered.isEmpty()) {
                Text("No channels match", style = DsType.Meta.copy(color = DsColor.Muted))
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(filtered.size, key = { filtered[it].value.id }) { r ->
                        val gi = filtered[r].index
                        val ch = filtered[r].value
                        val isPlaying = gi == state.index
                        val mod = Modifier
                            .focusProperties { left = searchFocus }
                            .then(if (r == focusRow) Modifier.focusRequester(firstFocus) else Modifier)
                        FocusRow(onClick = { onJump(gi) }, modifier = mod) { focused ->
                            // Amber left strip = currently playing channel
                            Box(
                                Modifier
                                    .width(3.dp)
                                    .height(30.dp)
                                    .background(if (isPlaying) DsColor.Amber else Color.Transparent, RoundedCornerShape(2.dp))
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("${gi + 1}",
                                style = DsType.Caption.copy(color = if (isPlaying) DsColor.Amber else DsColor.Muted),
                                modifier = Modifier.width(32.dp))
                            if (ch.logo != null) {
                                Thumb(ch.logo, iconForLink(ch.url), Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)),
                                    fallbackTint = if (focused || isPlaying) DsColor.Amber else DsColor.Muted,
                                    iconSize = 18.dp, contentScale = ContentScale.Fit)
                            } else {
                                DsIcon(iconForLink(ch.url),
                                    tint = if (focused || isPlaying) DsColor.Amber else DsColor.Muted, size = 20.dp)
                            }
                            Spacer(Modifier.width(10.dp))
                            Text(ch.label,
                                style = if (isPlaying) DsType.Item.copy(color = DsColor.Amber) else DsType.Item,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    InitialFocus(firstFocus, enabled = filtered.isNotEmpty(), state.index, category)
}

@OptIn(UnstableApi::class)
private fun trackName(f: Format, i: Int): String {
    val lang = f.language?.let { langLabel(it) }
    return lang ?: f.label ?: "Track ${i + 1}"
}

private fun langLabel(code: String): String {
    val c = code.trim().lowercase()
    val tag = ISO639_2_TO_1[c.take(3)] ?: if (c.length <= 2) c else c.take(2)
    return try {
        java.util.Locale.forLanguageTag(tag)
            .getDisplayLanguage(java.util.Locale.ENGLISH)
            .takeIf { it.isNotEmpty() && it != tag }
    } catch (_: Exception) { null } ?: langLabelFallback(c)
}

private fun langLabelFallback(c: String): String = when (c.take(3)) {
    "tel" -> "Telugu"; "hin" -> "Hindi"; "eng" -> "English"; "tam" -> "Tamil"
    "kan" -> "Kannada"; "mal" -> "Malayalam"; "ben" -> "Bengali"; "mar" -> "Marathi"
    "guj" -> "Gujarati"; "urd" -> "Urdu"; "pan" -> "Punjabi"; "ori" -> "Odia"
    else -> c.uppercase()
}

@OptIn(UnstableApi::class)
private fun fitName(mode: Int): String = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Fill"
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom"
    else -> "Fit"
}

@OptIn(UnstableApi::class)
private fun nextFit(mode: Int): Int = when (mode) {
    AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    AspectRatioFrameLayout.RESIZE_MODE_FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
}

private fun sleepName(min: Int): String = if (min <= 0) "Off" else "$min min"
private fun nextSleep(min: Int): Int = when (min) { 0 -> 15; 15 -> 30; 30 -> 60; else -> 0 }

/** Map a keycode for 0-9 on a d-pad/remote to the corresponding digit, or null if not a digit key. */
private fun digitOf(keyCode: Int): Int? = when (keyCode) {
    KeyEvent.KEYCODE_0 -> 0; KeyEvent.KEYCODE_1 -> 1; KeyEvent.KEYCODE_2 -> 2
    KeyEvent.KEYCODE_3 -> 3; KeyEvent.KEYCODE_4 -> 4; KeyEvent.KEYCODE_5 -> 5
    KeyEvent.KEYCODE_6 -> 6; KeyEvent.KEYCODE_7 -> 7; KeyEvent.KEYCODE_8 -> 8
    KeyEvent.KEYCODE_9 -> 9; else -> null
}
