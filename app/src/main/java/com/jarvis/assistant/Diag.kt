package com.jarvis.assistant

import kotlin.math.sqrt

/** Live wake-word diagnostics shown in the app so detection problems are visible. */
object Diag {
    @Volatile var rms = 0f
    @Volatile var score = 0f
    @Volatile var peak = 0f
    @Volatile var ms = 0f
    @Volatile var chunks = 0L
    private var peakAt = 0L

    fun update(pcm: ShortArray, newScore: Float, processMs: Float) {
        var sum = 0.0
        for (s in pcm) sum += s.toDouble() * s
        rms = sqrt(sum / pcm.size).toFloat()
        score = newScore
        ms = if (ms == 0f) processMs else ms * 0.9f + processMs * 0.1f
        val now = System.currentTimeMillis()
        if (newScore >= peak || now - peakAt > 8_000) {
            peak = newScore
            peakAt = now
        }
        chunks++
    }
}
