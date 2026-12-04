/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Low-shelf filter (RBJ cookbook, S = 1) on interleaved 16-bit PCM, used to cut a song's bass during a crossfade.
 * [cutDb] is set from the transition loop; the audio thread picks it up on the next buffer.
 */
class BassSwapFilter(
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    @Volatile var cutDb: Float = 0f

    private var appliedDb = 0f
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private val x1 = DoubleArray(channelCount)
    private val x2 = DoubleArray(channelCount)
    private val y1 = DoubleArray(channelCount)
    private val y2 = DoubleArray(channelCount)

    /** Filters [count] interleaved samples in place. */
    fun process(
        samples: ShortArray,
        count: Int,
    ) {
        val target = cutDb
        if (target == 0f && appliedDb == 0f) return
        if (target != appliedDb) updateCoefficients(target)
        val frames = count / channelCount
        for (frame in 0 until frames) {
            for (ch in 0 until channelCount) {
                val i = frame * channelCount + ch
                val x = samples[i].toDouble()
                val y = b0 * x + b1 * x1[ch] + b2 * x2[ch] - a1 * y1[ch] - a2 * y2[ch]
                x2[ch] = x1[ch]
                x1[ch] = x
                y2[ch] = y1[ch]
                y1[ch] = y
                samples[i] = y.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        if (target == 0f) reset()
    }

    /** Same as [process] for little-endian 16-bit PCM bytes, as the desktop renderer handles them. */
    fun processPcm16Le(data: ByteArray) {
        if (cutDb == 0f && appliedDb == 0f) return
        val count = data.size / 2
        if (scratch.size < count) scratch = ShortArray(count)
        for (i in 0 until count) {
            scratch[i] = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort()
        }
        process(scratch, count - count % channelCount)
        for (i in 0 until count) {
            data[2 * i] = scratch[i].toByte()
            data[2 * i + 1] = (scratch[i].toInt() shr 8).toByte()
        }
    }

    private var scratch = ShortArray(0)

    private fun updateCoefficients(gainDb: Float) {
        appliedDb = gainDb
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * SHELF_HZ / sampleRate
        val cosW = cos(w0)
        val alpha = sin(w0) / 2.0 * sqrt(2.0)
        val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
        val a0 = (a + 1) + (a - 1) * cosW + twoSqrtAAlpha
        b0 = a * ((a + 1) - (a - 1) * cosW + twoSqrtAAlpha) / a0
        b1 = 2 * a * ((a - 1) - (a + 1) * cosW) / a0
        b2 = a * ((a + 1) - (a - 1) * cosW - twoSqrtAAlpha) / a0
        a1 = -2 * ((a - 1) + (a + 1) * cosW) / a0
        a2 = ((a + 1) + (a - 1) * cosW - twoSqrtAAlpha) / a0
    }

    private fun reset() {
        appliedDb = 0f
        x1.fill(0.0)
        x2.fill(0.0)
        y1.fill(0.0)
        y2.fill(0.0)
    }

    private companion object {
        // Kick and bass sit below ~200 Hz; a DJ mixer's low EQ band covers the same range.
        const val SHELF_HZ = 200.0
    }
}
