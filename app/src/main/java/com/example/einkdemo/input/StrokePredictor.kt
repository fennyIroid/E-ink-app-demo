package com.example.einkdemo.input

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Predicts where the pen will be [horizonMs] from now, so ink can be drawn ahead of the tip and
 * hide part of the display's latency.
 *
 * A wrong guess shows up as a "blip" (ink drawn where the pen never went, then erased), and on
 * E-Ink an erased blip can leave a faint ghost. So the predictor is conservative:
 *  - **Curves**: velocity is fitted separately over the older and newer half of a 20 ms window;
 *    the heading change between them gives a turn rate, and the tail is extrapolated along that
 *    arc (handwriting is mostly arcs), not a straight line.
 *  - **Sharp turns / reversals** (heading change > [MAX_TURN_DEG]): no prediction.
 *  - **Slowing down** (before a stop, turn or lift): reach shrinks with the deceleration.
 *  - **Lifting** (pressure falling well below the recent peak): no prediction.
 *  - **Stroke start**: nothing until [MIN_SPAN_MS] of samples exist.
 *  - Reach is capped at [maxDistancePx].
 *  - **Slow writing**: no prediction while the guess would reach less than [minDistancePx]. A tiny
 *    tail hides almost nothing, but it is erased and redrawn right under the nib every frame;
 *    on E-Ink those flipping pixels collide with the update still running there, so the panel
 *    has to wait and slow strokes visibly lag. Hysteresis keeps it from toggling on and off.
 *
 * Plain Kotlin (no Android types) so it is unit-testable.
 */
class StrokePredictor(
    private val maxDistancePx: Float,
    private val minDistancePx: Float = 0f,
) {

    private val xs = FloatArray(CAPACITY)
    private val ys = FloatArray(CAPACITY)
    private val ps = FloatArray(CAPACITY)
    private val ts = LongArray(CAPACITY)
    private var count = 0
    private var next = 0
    /** Whether the last call predicted; the reach threshold is lower while it does (hysteresis). */
    private var predicting = false

    fun reset() {
        count = 0
        next = 0
        predicting = false
    }

    /** [pressure] in 0..1; pass 1 when the device has no pressure. */
    fun add(x: Float, y: Float, uptimeMs: Long, pressure: Float = 1f) {
        xs[next] = x
        ys[next] = y
        ps[next] = pressure
        ts[next] = uptimeMs
        next = (next + 1) % CAPACITY
        if (count < CAPACITY) count++
    }

    /**
     * Writes up to [points] predicted positions (evenly spaced in time up to [horizonMs] ahead)
     * into [outX]/[outY]. @return the number written; 0 = no confident prediction.
     */
    fun predict(horizonMs: Int, outX: FloatArray, outY: FloatArray, points: Int = DEFAULT_POINTS): Int {
        val n = predictInternal(horizonMs, outX, outY, points)
        predicting = n > 0
        return n
    }

    private fun predictInternal(horizonMs: Int, outX: FloatArray, outY: FloatArray, points: Int): Int {
        if (horizonMs <= 0 || count < MIN_SAMPLES) return 0
        val newest = idx(0)
        val tLast = ts[newest]

        // Samples inside the window, and the pressure peak over it.
        var n = 0
        var peakP = 0f
        while (n < count && tLast - ts[idx(n)] <= WINDOW_MS) {
            peakP = maxOf(peakP, ps[idx(n)])
            n++
        }
        if (n < MIN_SAMPLES || tLast - ts[idx(n - 1)] < MIN_SPAN_MS) return 0
        // Lifting off: pressure collapsing means the stroke is about to end.
        if (peakP > 0f && ps[newest] < peakP * LIFT_PRESSURE_RATIO) return 0

        val all = fit(0, n) ?: return 0
        val half = WINDOW_MS / 2
        var split = 0
        while (split < n && tLast - ts[idx(split)] <= half) split++
        val recent = if (split >= 2) fit(0, split) else null
        val older = if (n - split >= 2) fit(split, n) else null

        // Velocity used for extrapolation: the recent half when available (follows turns sooner).
        val v = recent ?: all
        val speed = hypot(v.vx, v.vy)
        if (speed < MIN_SPEED_PX_PER_MS) return 0

        var horizon = horizonMs.toFloat()
        var turnRate = 0f // rad per ms
        if (recent != null && older != null) {
            val oldSpeed = hypot(older.vx, older.vy)
            if (oldSpeed >= MIN_SPEED_PX_PER_MS) {
                val dTheta = angleDiff(atan2(recent.vy, recent.vx), atan2(older.vy, older.vx))
                val dThetaDeg = abs(dTheta) * 180f / PI.toFloat()
                if (dThetaDeg > MAX_TURN_DEG) return 0
                // Shorten the guess as the turn gets sharper.
                if (dThetaDeg > SOFT_TURN_DEG) {
                    horizon *= 1f - (dThetaDeg - SOFT_TURN_DEG) / (MAX_TURN_DEG - SOFT_TURN_DEG)
                }
                val dt = (recent.tMean - older.tMean).coerceAtLeast(1f)
                turnRate = (dTheta / dt).coerceIn(-MAX_TURN_RATE, MAX_TURN_RATE)
                // Decelerating: the pen is about to stop, turn or lift — reach less far.
                if (speed < oldSpeed) horizon *= speed / oldSpeed
            }
        }
        if (horizon < MIN_HORIZON_MS) return 0

        // Integrate along an arc of constant speed and turn rate, capped in length.
        val m = points.coerceIn(1, min(outX.size, outY.size))
        val maxLen = min(maxDistancePx, speed * horizon)
        val minLen = if (predicting) minDistancePx * MIN_DISTANCE_KEEP_RATIO else minDistancePx
        if (maxLen < minLen) return 0
        var x = xs[newest]
        var y = ys[newest]
        // The fitted velocity is the heading at the fit's mean time (a few ms ago): advance it to now.
        var theta = atan2(v.vy, v.vx) + turnRate * -v.tMean
        var travelled = 0f
        val stepMs = horizon / (m * SUBSTEPS)
        for (k in 0 until m) {
            repeat(SUBSTEPS) {
                val step = min(speed * stepMs, maxLen - travelled)
                if (step > 0f) {
                    x += cos(theta) * step
                    y += sin(theta) * step
                    travelled += step
                }
                theta += turnRate * stepMs
            }
            outX[k] = x
            outY[k] = y
        }
        return m
    }

    private class Fit(val vx: Float, val vy: Float, val tMean: Float)

    /** Least-squares velocity over samples [from, to) (0 = newest); t relative to the newest. */
    private fun fit(from: Int, to: Int): Fit? {
        val tLast = ts[idx(0)]
        val n = to - from
        var sumT = 0.0; var sumX = 0.0; var sumY = 0.0
        var sumTT = 0.0; var sumTX = 0.0; var sumTY = 0.0
        for (k in from until to) {
            val i = idx(k)
            val t = (ts[i] - tLast).toDouble()
            sumT += t; sumX += xs[i]; sumY += ys[i]
            sumTT += t * t; sumTX += t * xs[i]; sumTY += t * ys[i]
        }
        val denom = n * sumTT - sumT * sumT
        if (denom <= 1e-9) return null
        return Fit(
            vx = ((n * sumTX - sumT * sumX) / denom).toFloat(),
            vy = ((n * sumTY - sumT * sumY) / denom).toFloat(),
            tMean = (sumT / n).toFloat(),
        )
    }

    /** Ring index of the k-th newest sample. */
    private fun idx(k: Int) = (next - 1 - k + 2 * CAPACITY) % CAPACITY

    private fun angleDiff(a: Float, b: Float): Float {
        var d = a - b
        val twoPi = (2 * PI).toFloat()
        while (d > PI) d -= twoPi
        while (d < -PI) d += twoPi
        return d
    }

    companion object {
        private const val CAPACITY = 32
        private const val MIN_SAMPLES = 4
        /** Velocity window: a few digitizer samples, short enough to follow handwriting curves. */
        const val WINDOW_MS = 20L
        /** No prediction during the first few ms of a stroke (direction not yet known). */
        private const val MIN_SPAN_MS = 10L
        /** Below ~60 px/s the pen is essentially resting; predicting would only add noise. */
        private const val MIN_SPEED_PX_PER_MS = 0.06f
        /** Turns sharper than this between the two half-windows: don't guess at all. */
        const val MAX_TURN_DEG = 50f
        /** Turns sharper than this shorten the guess progressively. */
        private const val SOFT_TURN_DEG = 15f
        /** Cap on the arc's turn rate (rad/ms) so jitter can't make it curl. */
        private const val MAX_TURN_RATE = 0.03f
        /** Pressure below this share of the recent peak = lifting off. */
        const val LIFT_PRESSURE_RATIO = 0.6f
        /** A guess shorter than this isn't worth an erase/redraw cycle. */
        private const val MIN_HORIZON_MS = 4f
        private const val SUBSTEPS = 4
        /** Once predicting, keep going until the reach drops below this share of the minimum. */
        const val MIN_DISTANCE_KEEP_RATIO = 0.6f
        const val DEFAULT_POINTS = 4
    }
}
