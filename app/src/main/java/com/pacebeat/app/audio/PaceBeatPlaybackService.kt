package com.pacebeat.app.audio

import android.app.PendingIntent
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

@OptIn(UnstableApi::class)
class PaceBeatPlaybackService : MediaSessionService() {
    private val chain = PaceBeatAudioProcessorChain()
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = PaceBeatAudioSink(context, chain, enableFloatOutput)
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
        val builder = MediaSession.Builder(this, QueuePlayer(player))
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

    override fun onDestroy() {
        PlaybackBridge.detach(chain.metronomeAudioProcessor)
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    // Only the prepared item is in ExoPlayer; headset skips must prepare the next queue entry first.
    private class QueuePlayer(player: Player) : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands()
            .buildUpon()
            .addAll(
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
            )
            .build()

        override fun isCommandAvailable(command: Int) = availableCommands.contains(command)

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
