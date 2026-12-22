package com.pacebeat.app.audio

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import com.pacebeat.app.domain.model.MetronomeConfig
import com.pacebeat.app.domain.model.MetronomeTick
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

    fun outputFramesBetween(startUs: Long, endUs: Long, sampleRate: Int): Double {
        if (endUs <= startUs || sampleRate <= 0 || points.isEmpty()) return 0.0
        var cursorUs = startUs
        var frames = 0.0
        for (point in points) {
            val segEndUs = point.nextStartUs ?: Long.MAX_VALUE
            if (segEndUs <= cursorUs) continue
            val stopUs = minOf(endUs, segEndUs)
            if (stopUs > cursorUs) {
                val speed = point.parameters.speed.toDouble().coerceAtLeast(0.01)
                frames += (stopUs - cursorUs) / 1_000_000.0 / speed * sampleRate
                cursorUs = stopUs
            }
            if (cursorUs >= endUs) break
        }
        return frames
    }
}

internal data class TrackAudioPlan(
    val slotId: Int,
    val trackId: String,
    val schedule: TempoSchedule,
    val ticks: List<MetronomeTick>,
    val targetBpm: Int
)

@OptIn(UnstableApi::class)
internal object PlaybackBridge {
    private var processor: MetronomeAudioProcessor? = null
    private var mixSettings = MetronomeConfig()
    @Volatile var controller: PlaybackManager? = null
    @Volatile private var currentSlot: TrackAudioPlan? = null
    @Volatile private var nextSlot: TrackAudioPlan? = null
    @Volatile private var audioRenderedSlotId: Int = 0
    @Volatile var tempoSchedule: TempoSchedule? = null
        private set
    @Volatile var renderedTempo: TempoSchedule.Point? = null
        private set

    fun isStaleMedia(playerMediaId: String?) =
        controller?.isStaleMedia(playerMediaId) == true

    fun interceptExternalPlay(playerMediaId: String?) =
        controller?.interceptExternalPlay(playerMediaId) == true

    fun hasActiveSchedule(): Boolean =
        currentSlot != null || nextSlot != null || tempoSchedule != null

    fun peekNextPlan(): TrackAudioPlan? = nextSlot

    fun activeAudioSchedule(slotId: Int): TempoSchedule? {
        if (slotId != 0) {
            currentSlot?.takeIf { it.slotId == slotId }?.let { return it.schedule }
            nextSlot?.takeIf { it.slotId == slotId }?.let { return it.schedule }
        }
        return currentSlot?.schedule ?: tempoSchedule
    }

    @Synchronized
    fun buildConfigFor(plan: TrackAudioPlan): MetronomeConfig =
        mixSettings.copy(ticks = plan.ticks, targetBpm = plan.targetBpm)

    @Synchronized
    fun buildConfigForSlot(slotId: Int): MetronomeConfig? {
        val plan = currentSlot?.takeIf { it.slotId == slotId }
            ?: nextSlot?.takeIf { it.slotId == slotId }
            ?: return null
        return mixSettings.copy(ticks = plan.ticks, targetBpm = plan.targetBpm)
    }

    @Synchronized
    fun planForSlot(slotId: Int): TrackAudioPlan? =
        currentSlot?.takeIf { it.slotId == slotId }
            ?: nextSlot?.takeIf { it.slotId == slotId }

    @Synchronized
    fun snapshotSlot(slotId: Int): Pair<TrackAudioPlan, MetronomeConfig>? {
        val plan = planForSlot(slotId) ?: return null
        return plan to mixSettings.copy(ticks = plan.ticks, targetBpm = plan.targetBpm)
    }

    @Synchronized
    fun currentMixSettings(): MetronomeConfig = mixSettings

    @Synchronized
    fun onAudioEnterSlot(slotId: Int) {
        audioRenderedSlotId = slotId
    }

    @Synchronized
    fun commitAudioSlot(slotId: Int) {
        audioRenderedSlotId = slotId
        pushActiveConfigLocked()
    }

    @Synchronized
    fun onAudioFlush() {
        audioRenderedSlotId = 0
        pushActiveConfigLocked()
    }

    @Synchronized
    fun setCurrentPlan(plan: TrackAudioPlan?, mix: MetronomeConfig) {
        val scheduleChanged = plan?.schedule !== tempoSchedule
        currentSlot = plan
        mixSettings = mix.copy(ticks = emptyList())
        tempoSchedule = plan?.schedule
        if (plan == null) {
            nextSlot = null
            audioRenderedSlotId = 0
            renderedTempo = null
        } else if (scheduleChanged) {
            renderedTempo = null
        }
        pushActiveConfigLocked()
    }

    @Synchronized
    fun setNextPlan(plan: TrackAudioPlan?) {
        nextSlot = plan
        if (plan != null && audioRenderedSlotId == plan.slotId) {
            pushActiveConfigLocked()
        }
    }

    @Synchronized
    fun clearNextPlan(expectedSlotId: Int? = null) {
        if (expectedSlotId != null && nextSlot?.slotId != expectedSlotId) return
        nextSlot = null
    }

    @Synchronized
    fun promoteNextToCurrent(slotId: Int, updatedPlan: TrackAudioPlan?, mix: MetronomeConfig) {
        val promoted = updatedPlan ?: nextSlot?.takeIf { it.slotId == slotId }
        currentSlot = promoted
        if (nextSlot?.slotId == slotId) nextSlot = null
        mixSettings = mix.copy(ticks = emptyList())
        val previousSchedule = tempoSchedule
        tempoSchedule = promoted?.schedule
        audioRenderedSlotId = promoted?.slotId ?: 0
        if (renderedTempo?.schedule !== tempoSchedule && previousSchedule !== tempoSchedule) {
            renderedTempo = null
        }
        pushActiveConfigLocked()
    }

    @Synchronized
    fun setTempoSchedule(schedule: TempoSchedule?) {
        if (schedule === tempoSchedule && currentSlot == null && nextSlot == null) return
        currentSlot = null
        nextSlot = null
        audioRenderedSlotId = 0
        tempoSchedule = schedule
        renderedTempo = null
    }

    fun publishTempo(point: TempoSchedule.Point) {
        if (point === renderedTempo) return
        synchronized(this) {
            val active = currentSlot?.schedule ?: tempoSchedule
            if (point.schedule === active || point.schedule === nextSlot?.schedule) {
                renderedTempo = point
            }
        }
    }

    @Synchronized
    fun attach(processor: MetronomeAudioProcessor) {
        this.processor = processor
        pushActiveConfigLocked()
    }

    @Synchronized
    fun detach(processor: MetronomeAudioProcessor) {
        if (this.processor === processor) this.processor = null
    }

    @Synchronized
    fun updateConfig(config: MetronomeConfig) {
        mixSettings = config.copy(ticks = emptyList())
        val activeSlot = activeSlotLocked()
        if (activeSlot != null) {
            processor?.updateConfig(mixSettings.copy(ticks = activeSlot.ticks, targetBpm = activeSlot.targetBpm))
        } else {
            processor?.updateConfig(config)
        }
    }

    private fun activeSlotLocked(): TrackAudioPlan? {
        val renderedId = audioRenderedSlotId
        if (renderedId != 0) {
            currentSlot?.takeIf { it.slotId == renderedId }?.let { return it }
            nextSlot?.takeIf { it.slotId == renderedId }?.let { return it }
        }
        return currentSlot
    }

    private fun pushActiveConfigLocked() {
        val target = processor ?: return
        val active = activeSlotLocked()
        if (active != null) {
            target.updateConfig(mixSettings.copy(ticks = active.ticks, targetBpm = active.targetBpm))
        } else {
            target.updateConfig(mixSettings)
        }
    }
}
