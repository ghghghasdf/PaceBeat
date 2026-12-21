package com.pacebeat.app.audio

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.SegmentPlaybackSpec

internal class TempoSchedule(segments: List<SegmentPlaybackSpec>) {
    class Point(
        val schedule: TempoSchedule,
        val startMs: Long,
        val nextStartUs: Long?,
        val bpm: Double,
        val parameters: PlaybackParameters
    )

    private val points = segments.mapIndexed { index, segment ->
        Point(
            this, segment.startMs, segments.getOrNull(index + 1)?.startMs?.times(1_000L),
            segment.rawBpm, PlaybackParameters(segment.speed, segment.pitch)
        )
    }

    fun at(positionMs: Long): Point {
        var low = 0
        var high = points.size
        while (low + 1 < high) {
            val mid = (low + high) ushr 1
            if (points[mid].startMs <= positionMs) low = mid else high = mid
        }
        return points[low]
    }
}

@OptIn(UnstableApi::class)
internal object PlaybackBridge {
    private var processor: MetronomeAudioProcessor? = null
    private var latest = MetronomeConfig()
    @Volatile var controller: PlaybackManager? = null
    @Volatile var tempoSchedule: TempoSchedule? = null
        private set
    @Volatile var renderedTempo: TempoSchedule.Point? = null
        private set

    fun isStaleMedia(playerMediaId: String?) =
        controller?.isStaleMedia(playerMediaId) == true

    fun interceptExternalPlay(playerMediaId: String?) =
        controller?.interceptExternalPlay(playerMediaId) == true

    @Synchronized
    fun setTempoSchedule(schedule: TempoSchedule?) {
        if (schedule === tempoSchedule) return
        tempoSchedule = schedule
        renderedTempo = null
    }

    fun publishTempo(point: TempoSchedule.Point) {
        if (point === renderedTempo) return
        synchronized(this) {
            if (point.schedule === tempoSchedule) renderedTempo = point
        }
    }

    @Synchronized
    fun attach(processor: MetronomeAudioProcessor) {
        this.processor = processor
        processor.updateConfig(latest)
    }

    @Synchronized
    fun detach(processor: MetronomeAudioProcessor) {
        if (this.processor === processor) this.processor = null
    }

    @Synchronized
    fun updateConfig(config: MetronomeConfig) {
        latest = config
        processor?.updateConfig(config)
    }
}
