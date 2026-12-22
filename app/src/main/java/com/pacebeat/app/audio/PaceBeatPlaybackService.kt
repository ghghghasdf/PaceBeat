package com.pacebeat.app.audio

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.session.CacheBitmapLoader
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.pacebeat.app.data.youtube.OkHttpDownloader
import com.pacebeat.app.domain.log.DiagnosticLog
import java.util.NoSuchElementException

@OptIn(UnstableApi::class)
internal class InvalidatingBitmapLoader(private val delegate: BitmapLoader) : BitmapLoader by delegate {
    private var cache = CacheBitmapLoader(delegate)
    private var activeKey: Pair<android.net.Uri?, Int?>? = null
    private val pending = mutableSetOf<ListenableFuture<Bitmap>>()

    @Synchronized
    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap>? {
        val key = metadata.artworkUri to metadata.artworkData?.contentHashCode()
        if (key != activeKey) {
            // Media3 skips callback invalidation for missing artwork and can reuse a cancelled cache entry.
            activeKey = key
            cache = CacheBitmapLoader(delegate)
            val stale = pending.toList()
            pending.clear()
            stale.forEach { it.cancel(false) }
        }
        // Return a non-null completed future so Media3 invalidates queued callbacks even when artwork is absent.
        val future = cache.loadBitmapFromMetadata(metadata)
            ?: return Futures.immediateFailedFuture(NoSuchElementException("No artwork"))
        if (!future.isDone && pending.add(future)) {
            future.addListener({ synchronized(this) { pending.remove(future) } }, Runnable::run)
        }
        return future
    }
}

@OptIn(UnstableApi::class)
class PaceBeatPlaybackService : MediaSessionService() {
    private val chain = PaceBeatAudioProcessorChain()
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.record("Service", "onCreate")
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                DiagnosticLog.record("Service", "foreground start denied by OS")
            }
        })
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = PaceBeatAudioSink(context, chain, false)
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val player = ExoPlayer.Builder(this, renderers)
            .setAudioAttributes(attributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        PlaybackBridge.attach(chain.metronomeAudioProcessor)
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(OkHttpDownloader.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
        val artworkLoader = DataSourceBitmapLoader.Builder(this)
            .setDataSourceFactory(DefaultDataSource.Factory(this, http))
            .setMaximumOutputDimension(MediaSession.getBitmapDimensionLimit(this))
            .setMakeShared(true)
            .build()
        val builder = MediaSession.Builder(this, QueuePlayer(player))
            .setBitmapLoader(InvalidatingBitmapLoader(artworkLoader))
        packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            builder.setSessionActivity(
                PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        session = builder.build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        DiagnosticLog.record("Service", "onTaskRemoved")
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        clearListener()
        DiagnosticLog.record("Service", "onDestroy")
        PlaybackBridge.detach(chain.metronomeAudioProcessor)
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    // Headset skips follow the app queue, not the limited ExoPlayer preload window.
    internal class QueuePlayer(player: Player) : ForwardingPlayer(player) {
        override fun prepare() {
            if (!PlaybackBridge.isStaleMedia(currentMediaItem?.mediaId)) super.prepare()
        }

        override fun seekToDefaultPosition() {
            if (!PlaybackBridge.isStaleMedia(currentMediaItem?.mediaId)) super.seekToDefaultPosition()
        }

        override fun seekToDefaultPosition(mediaItemIndex: Int) {
            if (!PlaybackBridge.isStaleMedia(currentMediaItem?.mediaId)) super.seekToDefaultPosition(mediaItemIndex)
        }

        override fun seekTo(positionMs: Long) {
            if (!PlaybackBridge.isStaleMedia(currentMediaItem?.mediaId)) super.seekTo(positionMs)
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            if (!PlaybackBridge.isStaleMedia(currentMediaItem?.mediaId)) super.seekTo(mediaItemIndex, positionMs)
        }

        override fun play() {
            if (!PlaybackBridge.interceptExternalPlay(currentMediaItem?.mediaId)) super.play()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady && PlaybackBridge.interceptExternalPlay(currentMediaItem?.mediaId)) return
            super.setPlayWhenReady(playWhenReady)
        }

        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands()
            .buildUpon()
            .removeAll(Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE)
            .addAll(
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
            )
            .build()

        override fun isCommandAvailable(command: Int) = availableCommands.contains(command)

        override fun setRepeatMode(repeatMode: Int) = Unit
        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) = Unit

        override fun seekToNext() {
            PlaybackBridge.controller?.skipNext()
        }

        override fun seekToPrevious() {
            PlaybackBridge.controller?.skipPrevious()
        }

        override fun seekToNextMediaItem() = seekToNext()
        override fun seekToPreviousMediaItem() = seekToPrevious()
    }
}
