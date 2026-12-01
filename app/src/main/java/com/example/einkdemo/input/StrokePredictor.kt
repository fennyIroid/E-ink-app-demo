package com.example.einkdemo.input

import kotlin.math.hypot
import kotlin.math.min

/**
 * Predicts where the pen will be [horizonMs] from now, so ink can be drawn ahead of the tip and
 * hide part of the display's latency (on E-Ink the panel waveform dominates, so the horizon is
 * deliberately longer than one display frame).
 *
 * Velocity is a least-squares fit over the last [WINDOW_MS] of samples (robust to the digitizer's
 * jitter), extrapolated linearly from the newest sample. No acceleration term: on handwriting
 * curves it overshoots more than it helps. Prediction is skipped when the pen is nearly still and
 * capped at [maxDistancePx] so a fast flick can't draw a long wrong line.
 *
 * Plain Kotlin (no Android types) so it is unit-testable.
 */
class StrokePredictor(private val maxDistancePx: Float) {

    private val xs = FloatArray(CAPACITY)
    private val ys = FloatArray(CAPACITY)
    private val ts = LongArray(CAPACITY)
    private var count = 0
    private var next = 0

    fun reset() {
        count = 0
        next = 0
    }

    fun add(x: Float, y: Float, uptimeMs: Long) {
        xs[next] = x
        ys[next] = y
        ts[next] = uptimeMs
        next = (next + 1) % CAPACITY
        if (count < CAPACITY) count++
    }

    /**
     * Writes up to [points] predicted positions (evenly spaced up to [horizonMs] ahead) into
     * [outX]/[outY]. @return the number written; 0 = no reliable prediction.
     */
    fun predict(horizonMs: Int, outX: FloatArray, outY: FloatArray, points: Int = DEFAULT_POINTS): Int {
        if (horizonMs <= 0 || count < MIN_SAMPLES) return 0
        val newest = (next - 1 + CAPACITY) % CAPACITY
        val tLast = ts[newest]

        // Least-squares slope of x(t) and y(t) over the recent window (t relative to newest).
        var n = 0
        var sumT = 0.0; var sumX = 0.0; var sumY = 0.0
        var sumTT = 0.0; var sumTX = 0.0; var sumTY = 0.0
        var oldestT = 0L
        for (k in 0 until count) {
            val i = (newest - k + CAPACITY) % CAPACITY
            val dt = ts[i] - tLast
            if (-dt > WINDOW_MS) break
            val t = dt.toDouble()
            sumT += t; sumX += xs[i]; sumY += ys[i]
            sumTT += t * t; sumTX += t * xs[i]; sumTY += t * ys[i]
            oldestT = ts[i]
            n++
        }
        if (n < MIN_SAMPLES || tLast - oldestT < MIN_SPAN_MS) return 0
        val denom = n * sumTT - sumT * sumT
        if (denom <= 1e-9) return 0
        val vx = ((n * sumTX - sumT * sumX) / denom).toFloat() // px per ms
        val vy = ((n * sumTY - sumT * sumY) / denom).toFloat()

        val speed = hypot(vx, vy)
        if (speed < MIN_SPEED_PX_PER_MS) return 0
        val reach = speed * horizonMs
        val scale = min(1f, maxDistancePx / reach)

        val m = points.coerceIn(1, min(outX.size, outY.size))
        val x0 = xs[newest]
        val y0 = ys[newest]
        for (k in 1..m) {
            val f = horizonMs * scale * k / m
            outX[k - 1] = x0 + vx * f
            outY[k - 1] = y0 + vy * f
        }
        return m
    }

    companion object {
        private const val CAPACITY = 32
        private const val MIN_SAMPLES = 3
        /** Velocity window: a few digitizer samples, short enough to follow handwriting curves. */
        const val WINDOW_MS = 20L
        private const val MIN_SPAN_MS = 4L
        /** Below ~60 px/s the pen is essentially resting; predicting would only add noise. */
        private const val MIN_SPEED_PX_PER_MS = 0.06f
        const val DEFAULT_POINTS = 3
    }
}
