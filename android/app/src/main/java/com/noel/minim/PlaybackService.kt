package com.noel.minim

import android.app.PendingIntent
import android.content.Intent
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Minim"

/** How often a watchtime ping goes out while a track plays, in seconds. */
private const val PING_EVERY = 30.0

/** Reporting starts once this much of a track has been heard: a skipped track leaves no history. */
private const val REPORT_AFTER = 15.0

/**
 * Playback reporting for the current track. YouTube credits only the listening time it is told
 * about, so the spans actually heard (media seconds, the st/et params) are collected as the track
 * plays, sent every PING_EVERY seconds, and flushed with a final ping when it ends.
 */
private class Watch(val vid: String) {
    val segs = mutableListOf<Pair<Double, Double>>()
    var play: Play? = null
    var fetching = false
    var retryAt = 0.0
    var sent = 0.0
    var nextPing = 0.0

    /** Extend the span being played, or open a new one when the position jumped (a seek). */
    fun at(pos: Double) {
        val last = segs.lastOrNull()
        if (last != null && ((pos + 1.0 >= last.second && pos <= last.second + 3.0) || segs.size >= 60)) {
            segs[segs.size - 1] = last.first to maxOf(pos, last.second)
            return
        }
        segs.add(pos to pos)
    }

    fun heard(): Double = segs.sumOf { (it.second - it.first).coerceAtLeast(0.0) }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val app get() = MinimApp.app
    private var watch: Watch? = null
    private var autoplaySeed: String? = null
    private var failures = 0

    override fun onCreate() {
        super.onCreate()
        val upstream = OkHttpDataSource.Factory(app.http).setUserAgent(Streams.UA)
        val dsf = DataSource.Factory { YtDataSource(upstream.createDataSource(), app.streams) }
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dsf))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = app.prefs.repeat
        player.addListener(listener)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        session = MediaSession.Builder(this, player).setCallback(callback).setSessionActivity(open).build()
        scope.launch {
            while (isActive) {
                tick()
                delay(1000)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        endTrack()
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    // MediaItems from a controller arrive without their URI: give them back the minim: one.
    private val callback = object : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { it.buildUpon().setUri("minim:${it.mediaId}").build() }.toMutableList())
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            endTrack()
            failures = 0
            val vid = mediaItem?.mediaId ?: return
            if (app.api.signedIn) watch = Watch(vid)
            prefetchNext()
            maybeAutoplay()
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            prefetchNext()
            maybeAutoplay()
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            app.prefs.repeat = repeatMode
            maybeAutoplay()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) {
                endTrack()
                maybeAutoplay(force = true)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val cur = player.currentMediaItem ?: return
            Log.w(TAG, "can't play ${cur.mediaId}: ${error.errorCodeName} ${error.message}")
            app.streams.forget(cur.mediaId)
            failures++
            if (failures == 1) {
                // one retry with a fresh stream URL, from where it stopped
                player.prepare()
                player.play()
                return
            }
            val title = cur.mediaMetadata.title?.toString()?.take(40) ?: ""
            MinimApp.status.value = "Can't play “$title”, skipping"
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }
    }

    /** Resolve the next track's stream ahead of time so the change is quick. */
    private fun prefetchNext() {
        val i = player.nextMediaItemIndex
        if (i == C.INDEX_UNSET) return
        val vid = player.getMediaItemAt(i).mediaId
        if (app.streams.cached(vid) != null || Downloads.audio(vid) != null) return
        scope.launch(Dispatchers.IO) { runCatching { app.streams.resolve(vid) } }
    }

    /** At the last song of the queue, with autoplay on, append a radio of similar songs. */
    private fun maybeAutoplay(force: Boolean = false) {
        if (!app.prefs.autoplay || player.repeatMode != Player.REPEAT_MODE_OFF) return
        val cur = player.currentMediaItem ?: return
        if (player.hasNextMediaItem()) return
        if (!force && autoplaySeed == cur.mediaId) return
        autoplaySeed = cur.mediaId
        val have = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }.toSet()
        scope.launch {
            val tracks = withContext(Dispatchers.IO) { runCatching { app.api.radio(cur.mediaId) }.getOrElse { emptyList() } }
            val new = tracks.filter { it.id !in have }.distinctBy { it.id }
            if (new.isEmpty()) {
                MinimApp.status.value = "End of queue"
                return@launch
            }
            player.addMediaItems(new.map { it.toMedia() })
            if (player.playbackState == Player.STATE_ENDED) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }
    }

    // ------------------------------------------------------------ history + watchtime
    private fun tick() {
        val w = watch ?: return
        if (player.currentMediaItem?.mediaId != w.vid) return
        if (player.isPlaying) w.at(player.currentPosition / 1000.0)
        if (w.play == null && !w.fetching && w.heard() >= REPORT_AFTER && nowF() >= w.retryAt) {
            w.fetching = true
            scope.launch {
                val p = withContext(Dispatchers.IO) { runCatching { app.api.playTracking(w.vid) } }
                w.fetching = false
                p.onSuccess {
                    w.play = it
                    ping(w, false)
                }.onFailure {
                    // offline (a downloaded song away from wifi): try again in a minute
                    w.retryAt = nowF() + 60
                    Log.w(TAG, "tracking failed $it")
                }
            }
        } else if (w.play != null && nowF() >= w.nextPing) {
            ping(w, false)
        }
    }

    private fun ping(w: Watch, last: Boolean) {
        val play = w.play ?: return
        val heard = w.heard()
        if (!last && heard - w.sent < 1.0) return
        val segs = w.segs.toList()
        w.sent = heard
        w.nextPing = nowF() + PING_EVERY
        Thread {
            try {
                app.api.reportWatchtime(play, segs, if (last) "paused" else "playing", last)
                Log.i(TAG, "watchtime reported ${w.vid} ${heard.toInt()}s${if (last) " (final)" else ""}")
            } catch (e: Exception) {
                Log.w(TAG, "watchtime report failed $e")
            }
        }.start()
    }

    /** Flush the final ping for the track that is ending and forget it. */
    private fun endTrack() {
        watch?.let { ping(it, true) }
        watch = null
    }
}
