package com.deekshith.droidserve.tv

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.deekshith.droidserve.tv.ui.DsColor
import com.deekshith.droidserve.tv.ui.DsType
import com.deekshith.droidserve.tv.ui.FocusContainer
import com.deekshith.droidserve.tv.ui.DsIcon
import com.deekshith.droidserve.tv.ui.DsIcons
import com.deekshith.droidserve.tv.ui.LocalReduceMotion
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import com.deekshith.droidserve.tv.ui.screens.AlbumSongsScreen
import com.deekshith.droidserve.tv.ui.screens.ApkInstallScreen
import com.deekshith.droidserve.tv.ui.screens.AudioPlayerScreen
import com.deekshith.droidserve.tv.ui.screens.AuthScreen
import com.deekshith.droidserve.tv.ui.screens.BrowseScreen
import com.deekshith.droidserve.tv.ui.screens.ChannelPlayerScreen
import com.deekshith.droidserve.tv.ui.screens.CrashScreen
import com.deekshith.droidserve.tv.ui.screens.DiscoverScreen
import com.deekshith.droidserve.tv.ui.screens.DiscoveryScreen
import com.deekshith.droidserve.tv.ui.screens.EpgGuideScreen
import com.deekshith.droidserve.tv.ui.screens.LinkGroupScreen
import com.deekshith.droidserve.tv.ui.screens.LinksScreen
import com.deekshith.droidserve.tv.ui.screens.MusicLibraryScreen
import com.deekshith.droidserve.tv.ui.screens.SavedPlaylistScreen
import com.deekshith.droidserve.tv.ui.screens.ViewerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val vm: BrowseViewModel by viewModels()

    private companion object { const val REQ_PLAYER = 1001; const val NAV_PLAYLIST = "nav_playlist"; const val NAV_LAST_VIDEO = "nav_last_video" }

    // The URL of the video we last handed to an external player, so we can attribute the returned
    // resume position to the right file.
    private var lastVideoUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Restore the screen we were on if the OS killed us in the background (e.g. a heavy external
        // player like VLC under memory pressure), so Back from the player returns here, not to home.
        savedInstanceState?.getString(NAV_PLAYLIST)?.let { vm.restorePlaylist(it) }
        lastVideoUrl = savedInstanceState?.getString(NAV_LAST_VIDEO)

        PlaybackStore.pruneIfLarge(application)

        // Clean stale update/APK files from previous sessions.
        java.io.File(application.cacheDir, "update").listFiles()?.forEach { it.delete() }
        java.io.File(application.cacheDir, "apk").listFiles()?.forEach { it.delete() }

        val crashFile = App.crashFile(application)
        val lastCrash = if (crashFile.exists()) {
            val t = runCatching { crashFile.readText() }.getOrNull()
            runCatching { crashFile.delete() }
            t
        } else null

        lifecycleScope.launch { vm.open.collect { req -> openInDefaultApp(req) } }
        lifecycleScope.launch { vm.install.collect { file -> installApk(file) } }
        lifecycleScope.launch { vm.toast.collect { msg -> Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() } }

        val reduceMotion = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

        setContent {
            CompositionLocalProvider(LocalReduceMotion provides reduceMotion) {
                var crash by remember { mutableStateOf(lastCrash) }
                val c = crash
                if (c != null) {
                    CrashScreen(c) { crash = null }
                } else {
                    val screen by vm.screen.collectAsStateWithLifecycle()
                    val updateInfo by vm.updateInfo.collectAsStateWithLifecycle()
                    val updDownloading by vm.updateDownloading.collectAsStateWithLifecycle()
                    Box(Modifier.fillMaxSize().background(DsColor.Ink)) {
                        when (val s = screen) {
                            is UiScreen.PlaylistDetail -> SavedPlaylistScreen(s, vm::setPlaylistFilter, vm::onLinkClick, vm::removeSavedPlaylist, vm::saveChannelToHome, vm::removeSavedChannel, vm::isChannelSaved)
                            is UiScreen.Discovery -> DiscoveryScreen(s, vm::connect, vm::connectManual, vm::rescan, vm::setDiscoveryFilter, vm::openSavedPlaylist, vm::onLinkClick, vm::removeSavedPlaylist, vm::removeSavedChannel, vm::saveChannelToHome, vm::isChannelSaved, vm::toggleShowAll, vm::openCatalog, vm::onLinkClick)
                            is UiScreen.Auth -> AuthScreen(s, vm::submitAuth, vm::forgetSaved)
                            is UiScreen.Browse -> BrowseScreen(s, vm::onEntryClick, vm::setFilter, vm::setSort, vm::clearCastToast, vm::toggleView, vm::openMusic, vm::openLinks, vm::cycleDensity) { vm.openFolder(s.server, s.path) }
                            is UiScreen.Viewer -> ViewerScreen(s)
                            is UiScreen.AudioPlayer -> AudioPlayerScreen(s, vm::audioPrev, vm::audioNext, vm::audioCompleted)
                            is UiScreen.ApkInstall -> ApkInstallScreen(s, vm::installReady)
                            is UiScreen.MusicLibrary -> MusicLibraryScreen(s, vm::openAlbum, vm::setMusicFilter)
                            is UiScreen.AlbumSongs -> AlbumSongsScreen(s, vm::playSong)
                            is UiScreen.Links -> LinksScreen(s, vm::onLinkClick, vm::openLinkGroup, vm::saveLinkGroupToHome, vm::saveChannelToHome, vm::removeSavedPlaylist, vm::removeSavedChannel, vm::isGroupSaved, vm::isChannelSaved, vm::playLinkInVlc, vm::openLinkInBrowser, vm::copyLinkUrl)
                            is UiScreen.LinkGroup -> LinkGroupScreen(s, vm::onLinkClick, vm::saveLinkGroupToHome, vm::saveChannelToHome, vm::removeSavedPlaylist, vm::removeSavedChannel, vm::isGroupSaved, vm::isChannelSaved, vm::playLinkInVlc, vm::openLinkInBrowser, vm::copyLinkUrl)
                            is UiScreen.ChannelPlayer -> ChannelPlayerScreen(s, vm.exoPlayer, vm::getPlaybackPosition, vm::savePlaybackPosition, vm::channelPrev, vm::channelNext, vm::jumpToChannel, vm::setChannelOverlay, vm::pushZapDigit, vm::openCurrentExternally, vm::previousChannel, vm::saveCurrentPlayerToHome, vm::openEpgGuide, vm::playCurrentInVlc, vm::playAllInVlc, vm.vlcInstalled)
                            is UiScreen.Catalog -> DiscoverScreen(s, vm::selectCatalogTab, vm::loadBundle)
                            is UiScreen.EpgGuide -> EpgGuideScreen(s, vm::pickGuideChannel)
                        }
                        // Update banner pinned to top-end
                        AnimatedVisibility(
                            visible = updateInfo != null,
                            modifier = Modifier.align(Alignment.TopEnd).padding(top = 16.dp, end = 24.dp)
                        ) {
                            FocusContainer(
                                onClick = { vm.downloadAndInstallUpdate() },
                                resting = DsColor.Ink2,
                                shape = RoundedCornerShape(12.dp),
                            ) { _ ->
                                Row(
                                    Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    DsIcon(DsIcons.Refresh, tint = DsColor.Amber, size = 20.dp)
                                    Text("Update ${updateInfo?.tag ?: ""}", style = DsType.Item)
                                    if (updDownloading) CircularProgressIndicator(
                                        color = DsColor.Amber, strokeWidth = 2.dp,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        (vm.screen.value as? UiScreen.PlaylistDetail)?.let { outState.putString(NAV_PLAYLIST, it.name) }
        lastVideoUrl?.let { outState.putString(NAV_LAST_VIDEO, it) }
    }

    /**
     * Delegate playback/viewing to whatever app the user already has (VLC, MX Player, a photo
     * viewer, etc). Hardware decoding and broad codec support for free, and the TV app stays tiny.
     */
    private fun openInDefaultApp(req: OpenRequest) {
        val isVideo = req.mime.startsWith("video/")
        val uri = Uri.parse(req.url)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (req.mime.isBlank()) setData(uri) else setDataAndType(uri, req.mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            req.subUrl?.let { s ->
                val subUri = Uri.parse(s)
                putExtra("subtitles_location", s)                 // VLC for Android
                putExtra("subs", arrayOf(subUri))                 // MX Player
                putExtra("subs.name", arrayOf("Subtitles"))
            }
            if (req.resumeMs > 0) {
                putExtra("position", req.resumeMs)                 // VLC
                putExtra("return_result", true)                   // MX: ask it to report back
            } else if (isVideo) {
                putExtra("return_result", true)
            }
        }
        lastVideoUrl = if (isVideo) req.url else null
        if (req.forceChooser) {
            try {
                startActivityForResult(Intent.createChooser(intent, "Open with"), REQ_PLAYER)
            } catch (e: Exception) {
                Toast.makeText(this, "No app can open this link", Toast.LENGTH_LONG).show()
            }
            return
        }
        try {
            if (isVideo) startActivityForResult(intent, REQ_PLAYER) else {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(intent)
            }
        } catch (e: Exception) {
            try {
                startActivity(Intent.createChooser(intent, "Open with").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (e2: Exception) {
                Toast.makeText(this, "No app can open this file", Toast.LENGTH_LONG).show()
            }
        }
    }

    // Hand a downloaded APK to the system installer via a FileProvider content:// URI. On API 26+
    // the app needs the per-source "install unknown apps" grant; if missing, route the user there.
    private fun installApk(file: java.io.File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                Toast.makeText(this, "Allow DroidServe to install apps, then press Install", Toast.LENGTH_LONG).show()
                return
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "Install failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PLAYER) return
        val url = lastVideoUrl ?: return
        val pos = data?.let {
            when {
                it.hasExtra("extra_position") -> it.getLongExtra("extra_position", 0L)  // MX
                it.hasExtra("position") -> it.getLongExtra("position", 0L)               // VLC
                else -> -1L
            }
        } ?: -1L
        if (pos >= 0L) vm.recordPlaybackPosition(url, pos)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!vm.onBack()) super.onBackPressed()
    }
}
