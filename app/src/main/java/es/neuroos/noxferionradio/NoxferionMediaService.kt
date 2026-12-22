package es.neuroos.noxferionradio

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class NoxferionMediaService : MediaLibraryService() {

    companion object {
        const val STREAM_URL = "https://radio.neuro-os.es/live.mp3"
        const val STATUS_URL = "https://radio.neuro-os.es/api/radio-status"
        const val ARTWORK_URL = "https://neuro-os.es/logo.png"
        private const val ROOT_ID = "noxferion_root"
        private const val LIVE_ID = "noxferion_live"
    }

    private lateinit var player: ExoPlayer
    private var mediaLibrarySession: MediaLibrarySession? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var currentTitle: String = "Noxferion Radio · En directo"

    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.setMediaItem(buildLiveMediaItem(currentTitle))
        player.prepare()

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaLibrarySession = MediaLibrarySession.Builder(this, player, LibraryCallback())
            .setSessionActivity(sessionActivity)
            .build()

        startMetadataPolling()
    }

    private fun buildLiveMediaItem(title: String): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist("Noxferion Radio")
            .setAlbumTitle("Emisión 24h en directo")
            .setArtworkUri(Uri.parse(ARTWORK_URL))
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
            .build()

        return MediaItem.Builder()
            .setMediaId(LIVE_ID)
            .setUri(STREAM_URL)
            .setMediaMetadata(metadata)
            .build()
    }

    private fun startMetadataPolling() {
        serviceScope.launch {
            while (isActive) {
                val fetched = withContext(Dispatchers.IO) { fetchCurrentTrack() }
                if (!fetched.isNullOrBlank() && fetched != currentTitle) {
                    currentTitle = fetched
                    val updatedMeta = MediaMetadata.Builder()
                        .setTitle(currentTitle)
                        .setArtist("Noxferion Radio")
                        .setAlbumTitle("Emisión 24h en directo")
                        .setArtworkUri(Uri.parse(ARTWORK_URL))
                        .setIsPlayable(true)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                        .build()
                    val current = player.currentMediaItem
                    if (current != null) {
                        player.replaceMediaItem(
                            player.currentMediaItemIndex,
                            current.buildUpon().setMediaMetadata(updatedMeta).build()
                        )
                    }
                }
                delay(12_000L)
            }
        }
    }

    private fun fetchCurrentTrack(): String? {
        return try {
            val conn = (URL(STATUS_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("Cache-Control", "no-cache")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val json = JSONObject(body)
            json.optString("title")
                .ifBlank { json.optString("song") }
                .ifBlank { json.optString("now_playing") }
                .ifBlank { json.optString("track") }
                .ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaLibrarySession?.release()
        mediaLibrarySession = null
        player.release()
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Noxferion Radio")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS)
                        .build()
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val items = if (parentId == ROOT_ID) {
                ImmutableList.of(buildLiveMediaItem(currentTitle))
            } else {
                ImmutableList.of()
            }
            return Futures.immediateFuture(LibraryResult.ofItemList(items, params))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                if (item.mediaId == LIVE_ID || item.localConfiguration == null) {
                    buildLiveMediaItem(currentTitle)
                } else {
                    item
                }
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }
    }
}

