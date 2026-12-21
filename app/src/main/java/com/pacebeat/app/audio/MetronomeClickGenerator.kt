package com.pacebeat.app.audio

import com.pacebeat.app.domain.model.AccentPattern
import com.pacebeat.app.domain.model.MetronomeSound
import com.pacebeat.app.domain.model.MetronomeTick
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

object MetronomeClickGenerator {
    enum class Accent(val peak: Float) {
        STRONG(1f), NORMAL(0.76f), SUB(0.45f)
    }

    fun accentFor(tick: MetronomeTick, pattern: AccentPattern): Accent {
        val period = when (pattern) {
            AccentPattern.UNIFORM_180 -> return Accent.NORMAL
            AccentPattern.TWO_BEAT_LR -> 2
            AccentPattern.FOUR_BEAT_ACCENT -> 4
        }
        return when {
            Math.floorMod(tick.tickIndex, period) == 0 -> Accent.STRONG
            !tick.isPrimaryBeat -> Accent.SUB
            else -> Accent.NORMAL
        }
    }

    fun generate(sound: MetronomeSound, sampleRate: Int, accent: Accent = Accent.NORMAL): FloatArray {
        require(sampleRate > 0)
        val duration = when (sound) {
            MetronomeSound.WOODBLOCK -> 0.032
            MetronomeSound.ELECTRONIC_TICK -> 0.021
            MetronomeSound.RIMSHOT -> 0.030
        }
        val strong = accent == Accent.STRONG
        val pitch = if (accent == Accent.SUB) 0.82 else 1.0
        val woodHz = if (strong) 1150.0 else 850.0
        val tickHz = if (strong) 2200.0 else 1600.0
        val rimHz = if (strong) 1800.0 else 500.0
        val highCut = 1.0 - exp(-2.0 * PI * 6500.0 / sampleRate)
        val lowCut = 1.0 - exp(-2.0 * PI * 1300.0 / sampleRate)
        var low = 0.0
        var high = 0.0
        var seed = 0x4d5a1234
        var peak = 0f
        val wave = FloatArray((duration * sampleRate).roundToInt().coerceAtLeast(1)) { i ->
            val t = i.toDouble() / sampleRate
            val phase = 2.0 * PI * t * pitch
            val signal = when (sound) {
                MetronomeSound.WOODBLOCK ->
                    cos(woodHz * phase) + 0.35 * exp(-300 * t) * sin(2.7 * woodHz * phase)
                MetronomeSound.ELECTRONIC_TICK ->
                    sin(tickHz * phase + 0.4) + 0.3 * sin(2 * tickHz * phase)
                MetronomeSound.RIMSHOT -> {
                    seed = seed xor (seed shl 13)
                    seed = seed xor (seed ushr 17)
                    seed = seed xor (seed shl 5)
                    val noise = seed.toDouble() / Int.MAX_VALUE
                    high += highCut * (noise - high)
                    low += lowCut * (noise - low)
                    0.65 * cos(rimHz * phase) + 0.55 * exp(-1200 * t) * cos(3600 * phase) +
                        1.4 * (high - low) * exp(-180 * t)
                }
            }
            val sample = (signal * exp(-5.5 * t / duration)).toFloat()
            peak = maxOf(peak, abs(sample))
            sample
        }
        for (i in wave.indices) wave[i] = wave[i] / peak * accent.peak
        return wave
    }

    fun toPcm16(wave: FloatArray): ByteArray {
        val pcm = ByteBuffer.allocate(wave.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in wave) {
            pcm.putShort((sample.coerceIn(-1f, 1f) * Short.MAX_VALUE).roundToInt().toShort())
        }
        return pcm.array()
    }
}
