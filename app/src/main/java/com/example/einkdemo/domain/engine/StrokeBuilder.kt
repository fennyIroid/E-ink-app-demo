package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.InkPath
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokePoints
import com.example.einkdemo.domain.model.StrokeStyle

/**
 * Accumulates input samples for the stroke currently being written.
 *
 * Allocation-free on the hot path (amortised array growth only) and implements [InkPath]
 * so the renderer can draw the live stroke with exactly the same code as saved strokes.
 */
class StrokeBuilder(
    override val brush: BrushType,
    override val color: Int,
    val baseWidth: Float,
    val usesPressure: Boolean,
    /** Uptime (ms) of the first input sample; point times are stored relative to it. */
    private val startUptimeMs: Long,
    /** Wall-clock creation time stored with the stroke. */
    val createdAtEpochMs: Long,
    /** Samples closer than this (page units) to the previous point are coalesced. */
    private val minDistance: Float = DEFAULT_MIN_DISTANCE,
) : InkPath {

    private var capacity = 256
    private var xs = FloatArray(capacity)
    private var ys = FloatArray(capacity)
    private var ps = FloatArray(capacity)
    private var tilts = FloatArray(capacity)
    private var orients = FloatArray(capacity)
    private var times = IntArray(capacity)

    var size = 0
        private set

    // Latest sample that was skipped by the distance filter; flushed by finish() so the
    // stroke always ends exactly where the pen lifted.
    private var hasPending = false
    private var pX = 0f
    private var pY = 0f
    private var pP = 0f
    private var pTilt = 0f
    private var pOrient = 0f
    private var pT = 0

    override val pointCount: Int get() = size
    override fun x(i: Int): Float = xs[i]
    override fun y(i: Int): Float = ys[i]
    override fun width(i: Int): Float = StrokeStyle.width(brush, baseWidth, usesPressure, ps[i])

    /** @return true when a new point was appended (renderer should draw a new segment). */
    fun add(x: Float, y: Float, pressure: Float, tilt: Float, orientation: Float, uptimeMs: Long): Boolean {
        val t = (uptimeMs - startUptimeMs).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (size > 0) {
            val dx = x - xs[size - 1]
            val dy = y - ys[size - 1]
            if (dx * dx + dy * dy < minDistance * minDistance) {
                hasPending = true
                pX = x; pY = y; pP = pressure; pTilt = tilt; pOrient = orientation; pT = t
                return false
            }
        }
        append(x, y, pressure, tilt, orientation, t)
        return true
    }

    /** Flushes a coalesced trailing sample. @return true if a point was appended. */
    fun finish(): Boolean {
        if (!hasPending) return false
        val dx = pX - xs[size - 1]
        val dy = pY - ys[size - 1]
        if (dx * dx + dy * dy < 1e-6f) {
            hasPending = false
            return false
        }
        append(pX, pY, pP, pTilt, pOrient, pT)
        return true
    }

    private fun append(x: Float, y: Float, p: Float, tilt: Float, orient: Float, t: Int) {
        if (size == capacity) grow()
        xs[size] = x
        ys[size] = y
        ps[size] = p
        tilts[size] = tilt
        orients[size] = orient
        times[size] = t
        size++
        hasPending = false
    }

    private fun grow() {
        capacity *= 2
        xs = xs.copyOf(capacity)
        ys = ys.copyOf(capacity)
        ps = ps.copyOf(capacity)
        tilts = tilts.copyOf(capacity)
        orients = orients.copyOf(capacity)
        times = times.copyOf(capacity)
    }

    fun build(id: String): Stroke = Stroke(
        id = id,
        brush = brush,
        color = color,
        baseWidth = baseWidth,
        usesPressure = usesPressure,
        points = StrokePoints(
            size = size,
            x = xs.copyOf(size),
            y = ys.copyOf(size),
            pressure = ps.copyOf(size),
            tilt = tilts.copyOf(size),
            orientation = orients.copyOf(size),
            timeOffsetMs = times.copyOf(size),
        ),
        createdAt = createdAtEpochMs,
    )

    companion object {
        const val DEFAULT_MIN_DISTANCE = 0.4f
    }
}
