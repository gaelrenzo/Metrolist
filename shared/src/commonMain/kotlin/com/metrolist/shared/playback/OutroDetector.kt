/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playback

import kotlin.concurrent.Volatile
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Tracks a song's loudness and flags when it falls well below its own average, which near the end means the
 * fade-out or the closing silence has begun: the point a DJ starts the next track instead of waiting for the end.
 *
 * ponytail: level heuristic, so a quiet breakdown inside the last [CROSSFADE_OUTRO_WINDOW_MS] also counts as the
 * outro. Beat/phrase analysis of the decoded track would be the upgrade.
 */
class OutroDetector(
    private val sampleRate: Int,
    private val channelCount: Int,
) {
    @Volatile var outroStarted = false
        private set

    private var averageDb = Double.NaN
    private var recentDb = Double.NaN
    private var heardMs = 0.0

    fun accept(
        samples: ShortArray,
        count: Int,
    ) {
        if (count <= 0) return
        var sum = 0.0
        for (i in 0 until count) sum += samples[i].toDouble() * samples[i]
        val db = 20 * log10(sqrt(sum / count) / Short.MAX_VALUE + 1e-9)
        val bufferMs = count * 1_000.0 / (sampleRate * channelCount)
        heardMs += bufferMs
        recentDb = smooth(recentDb, db, bufferMs, RECENT_MS)
        // Only learn the song's level while it is playing normally, so the fade-out does not drag the average down.
        if (!outroStarted) averageDb = smooth(averageDb, db, bufferMs, AVERAGE_MS)
        outroStarted = heardMs >= MIN_HEARD_MS && recentDb < averageDb - DROP_DB
    }

    /** Same as [accept] for little-endian 16-bit PCM bytes. */
    fun acceptPcm16Le(data: ByteArray) {
        val count = data.size / 2
        if (scratch.size < count) scratch = ShortArray(count)
        for (i in 0 until count) {
            scratch[i] = ((data[2 * i].toInt() and 0xff) or (data[2 * i + 1].toInt() shl 8)).toShort()
        }
        accept(scratch, count)
    }

    private var scratch = ShortArray(0)

    fun reset() {
        outroStarted = false
        averageDb = Double.NaN
        recentDb = Double.NaN
        heardMs = 0.0
    }

    private fun smooth(
        current: Double,
        sample: Double,
        stepMs: Double,
        timeConstantMs: Double,
    ): Double = if (current.isNaN()) sample else current + (sample - current) * (1 - exp(-stepMs / timeConstantMs))

    private companion object {
        const val RECENT_MS = 1_500.0
        const val AVERAGE_MS = 30_000.0
        const val DROP_DB = 12.0
        const val MIN_HEARD_MS = 20_000.0
    }
}

/** How far before the end a detected outro may start the crossfade early. */
const val CROSSFADE_OUTRO_WINDOW_MS = 25_000L

/** Whether the crossfade should begin now: at the outro if one was detected, otherwise [fadeDurationMs] from the end. */
fun crossfadeStartsNow(
    remainingMs: Long,
    fadeDurationMs: Long,
    outroStarted: Boolean,
): Boolean = remainingMs <= fadeDurationMs || (outroStarted && remainingMs <= CROSSFADE_OUTRO_WINDOW_MS)
