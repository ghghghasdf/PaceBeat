package com.pacebeat.app.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal class Fft(private val size: Int) {
    init {
        require(size >= 2 && size.countOneBits() == 1)
    }

    private val reversed = IntArray(size) { Integer.reverse(it) ushr (32 - size.countTrailingZeroBits()) }
    private val cosine = DoubleArray(size / 2) { cos(2 * PI * it / size) }
    private val sine = DoubleArray(size / 2) { -sin(2 * PI * it / size) }

    fun hann() = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / (size - 1)) }

    fun transform(real: DoubleArray, imaginary: DoubleArray) {
        for (i in reversed.indices) {
            val j = reversed[i]
            if (j > i) {
                real[i] = real[j].also { real[j] = real[i] }
                imaginary[i] = imaginary[j].also { imaginary[j] = imaginary[i] }
            }
        }
        var half = 1
        while (half < size) {
            val width = half * 2
            val stride = size / width
            for (base in 0 until size step width) {
                for (offset in 0 until half) {
                    val a = base + offset
                    val b = a + half
                    val k = offset * stride
                    val x = real[b] * cosine[k] - imaginary[b] * sine[k]
                    val y = real[b] * sine[k] + imaginary[b] * cosine[k]
                    real[b] = real[a] - x
                    imaginary[b] = imaginary[a] - y
                    real[a] += x
                    imaginary[a] += y
                }
            }
            half = width
        }
    }
}
