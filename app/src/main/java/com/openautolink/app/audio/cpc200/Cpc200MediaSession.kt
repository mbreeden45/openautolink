// SPDX-License-Identifier: GPL-3.0-or-later
//
// MediaSession for the CPC200 build: steering-wheel / media-UI play, pause, next, previous go to
// the dongle as COMMANDs, and the dongle's now-playing (MEDIA_DATA) becomes session metadata the
// car's media screens and cluster can show.
//
// The session is process-wide and created once; its token is handed to the MediaBrowserService
// exactly once (carlink_native crashed setting it twice during fast reconnects).
package com.openautolink.app.audio.cpc200

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import com.openautolink.app.transport.cpc200.Cpc200Command

@SuppressLint("StaticFieldLeak")
object Cpc200MediaSession {
    private var session: MediaSessionCompat? = null
    private var sendCommand: ((Cpc200Command) -> Unit)? = null
    private var onUserPlay: (() -> Unit)? = null
    private var log: (String) -> Unit = {}

    private var title: String? = null
    private var artist: String? = null
    private var album: String? = null
    private var appName: String? = null
    private var durationMs: Long = -1
    private var positionMs: Long = 0
    private var cover: ByteArray? = null
    @Volatile var playing: Boolean = false
        private set

    val token: MediaSessionCompat.Token? get() = session?.sessionToken

    @Synchronized
    fun init(context: Context, log: (String) -> Unit, sendCommand: (Cpc200Command) -> Unit, onUserPlay: () -> Unit) {
        if (session != null) return
        this.log = log
        this.sendCommand = sendCommand
        this.onUserPlay = onUserPlay
        session = MediaSessionCompat(context.applicationContext, "OalCarPlay").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = key("PLAY", Cpc200Command.PLAY).also { this@Cpc200MediaSession.onUserPlay?.invoke() }
                override fun onPause() = key("PAUSE", Cpc200Command.PAUSE)
                override fun onStop() = key("STOP->PAUSE", Cpc200Command.PAUSE)
                override fun onSkipToNext() = key("NEXT", Cpc200Command.NEXT)
                override fun onSkipToPrevious() = key("PREV", Cpc200Command.PREV)
            })
            isActive = true
        }
        publishState()
        log("[MEDIA] session created")
    }

    private fun key(name: String, cmd: Cpc200Command) {
        log("[KEY] media $name -> dongle ${cmd.name}")
        sendCommand?.invoke(cmd)
    }

    @Synchronized
    fun setPlaying(p: Boolean) {
        if (p == playing) return
        playing = p
        log("[MEDIA] playback ${if (p) "PLAYING" else "PAUSED"}")
        publishState()
    }

    @Synchronized
    fun onNowPlaying(fields: Map<String, String>) {
        val newTitle = fields["MediaSongName"]?.takeIf { it.isNotEmpty() }
        if (newTitle != null && newTitle != title) {
            // New song: drop stale fields so they don't mix with the new track.
            artist = null; album = null; cover = null; durationMs = -1; positionMs = 0
            log("[MEDIA] now playing: $newTitle")
        }
        newTitle?.let { title = it }
        fields["MediaArtistName"]?.takeIf { it.isNotEmpty() }?.let { artist = it }
        fields["MediaAlbumName"]?.takeIf { it.isNotEmpty() }?.let { album = it }
        fields["MediaAPPName"]?.takeIf { it.isNotEmpty() }?.let { appName = it }
        fields["MediaSongDuration"]?.toLongOrNull()?.let { durationMs = it }
        fields["MediaSongPlayTime"]?.toLongOrNull()?.let { positionMs = it }
        publishMetadata()
        publishState()
    }

    @Synchronized
    fun onAlbumCover(bytes: ByteArray) {
        cover = bytes
        publishMetadata()
    }

    private fun publishMetadata() {
        val s = session ?: return
        val b = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title ?: "CarPlay")
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist ?: appName ?: "")
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album ?: "")
        if (durationMs > 0) b.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, durationMs)
        cover?.let { bytes ->
            runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()?.let {
                b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it)
            }
        }
        s.setMetadata(b.build())
    }

    private fun publishState() {
        val s = session ?: return
        s.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                        PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_STOP,
                )
                .setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    positionMs.coerceAtLeast(0), if (playing) 1f else 0f,
                )
                .build(),
        )
    }
}
