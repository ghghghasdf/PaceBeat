package com.pacebeat.app.audio

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.domain.contract.PlaybackController
import com.pacebeat.app.domain.model.BpmMatchComputation
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.SpeedMatchMode
import com.pacebeat.app.domain.model.TempoSegment
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class TempoSchedule(
    segments: List<TempoSegment>,
    anchorBpm: Double,
    targetBpm: Int,
    mode: SpeedMatchMode,
    val pitchLock: Boolean,
    computeLockedMatch: (
        rawBpm: Double, anchorBpm: Double, targetBpm: Int, mode: SpeedMatchMode, pitchLock: Boolean
    ) -> BpmMatchComputation
) {
    class Point(
        val schedule: TempoSchedule,
        val startMs: Long,
        val bpm: Double,
        val parameters: PlaybackParameters
    )

    // Resolve the calculator on the control thread, never in the PCM hot path.
    private val points = segments.map {
        val match = computeLockedMatch(it.bpm, anchorBpm, targetBpm, mode, pitchLock)
        Point(this, it.startMs, it.bpm, PlaybackParameters(match.speed, match.pitch))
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
    @Volatile var controller: PlaybackController? = null
    @Volatile var tempoSchedule: TempoSchedule? = null
        private set
    private val renderedTempo = MutableStateFlow<TempoSchedule.Point?>(null)
    val activeTempo = renderedTempo.asStateFlow()

    @Synchronized
    fun setTempoSchedule(schedule: TempoSchedule?) {
        if (schedule === tempoSchedule) return
        tempoSchedule = schedule
        renderedTempo.value = null
    }

    fun publishTempo(point: TempoSchedule.Point) {
        if (point === renderedTempo.value) return
        synchronized(this) {
            if (point.schedule === tempoSchedule) renderedTempo.value = point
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
