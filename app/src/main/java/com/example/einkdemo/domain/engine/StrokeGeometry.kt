package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokePoints
import com.example.einkdemo.domain.model.StrokeStyle
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max

/** Whole-stroke eraser hit testing on stroke data (never on pixels). */
object StrokeHitTester {

    /**
     * Returns ids of strokes touched by an eraser of [radius] moving from (x0,y0) to (x1,y1).
     * The movement is sampled so fast eraser swipes don't skip over thin strokes.
     */
    fun strokesHit(
        strokes: List<Stroke>,
        x0: Float, y0: Float, x1: Float, y1: Float,
        radius: Float,
        exclude: Set<String> = emptySet(),
    ): List<String> {
        val sweep = Bounds(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)).inflate(radius)
        val len = hypot(x1 - x0, y1 - y0)
        val steps = max(1, ceil(len / (radius * 0.5f).coerceAtLeast(0.5f)).toInt())
        val result = ArrayList<String>()
        for (stroke in strokes) {
            if (stroke.id in exclude || !stroke.bounds.intersects(sweep)) continue
            for (s in 0..steps) {
                val f = s.toFloat() / steps
                if (hits(stroke, x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, radius)) {
                    result.add(stroke.id)
                    break
                }
            }
        }
        return result
    }

    fun hits(stroke: Stroke, cx: Float, cy: Float, radius: Float): Boolean {
        if (!stroke.bounds.inflate(radius).contains(cx, cy)) return false
        val n = stroke.pointCount
        if (n == 1) return hypot(stroke.x(0) - cx, stroke.y(0) - cy) <= radius + stroke.width(0) / 2f
        for (i in 1 until n) {
            val reach = radius + max(stroke.width(i - 1), stroke.width(i)) / 2f
            if (distToSegment(cx, cy, stroke.x(i - 1), stroke.y(i - 1), stroke.x(i), stroke.y(i)) <= reach) return true
        }
        return false
    }

    fun distToSegment(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-9f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }
}

/** Lasso selection: a stroke is selected when most of its points fall inside the loop. */
object LassoSelector {

    fun select(
        strokes: List<Stroke>,
        polyX: FloatArray,
        polyY: FloatArray,
        count: Int,
        minInsideFraction: Float = 0.6f,
    ): Set<String> {
        if (count < 3) return emptySet()
        val lassoBounds = Bounds.ofPoints(polyX, polyY, count, 0f)
        val selected = LinkedHashSet<String>()
        for (stroke in strokes) {
            if (!stroke.bounds.intersects(lassoBounds)) continue
            val n = stroke.pointCount
            var inside = 0
            for (i in 0 until n) {
                if (contains(polyX, polyY, count, stroke.x(i), stroke.y(i))) inside++
            }
            if (n > 0 && inside.toFloat() / n >= minInsideFraction) selected.add(stroke.id)
        }
        return selected
    }

    /** Even-odd ray casting point-in-polygon test. */
    fun contains(polyX: FloatArray, polyY: FloatArray, count: Int, x: Float, y: Float): Boolean {
        var inside = false
        var j = count - 1
        for (i in 0 until count) {
            val yi = polyY[i]
            val yj = polyY[j]
            if ((yi > y) != (yj > y)) {
                val xCross = (polyX[j] - polyX[i]) * (y - yi) / (yj - yi) + polyX[i]
                if (x < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }
}

/**
 * Partial (precision) eraser: removes only the part of a stroke under the eraser and keeps the rest
 * as new strokes, so one touch cuts a line instead of deleting it whole.
 */
object StrokeEraser {

    /**
     * [pieces]: what is left of the stroke, in drawing order (empty = erased completely).
     * [dirty]: page area whose rendering changed (cut region plus smoothing around it), so only
     * that needs redrawing, not the whole stroke.
     */
    class Result(val pieces: List<Stroke>, val dirty: Bounds)

    /**
     * Erases along the eraser movement (x0,y0)->(x1,y1) with [radius] from [stroke].
     * @return null when the stroke is not touched.
     */
    fun erase(
        stroke: Stroke,
        x0: Float, y0: Float, x1: Float, y1: Float,
        radius: Float,
        newId: () -> String,
        nowEpochMs: Long,
    ): Result? {
        val sweep = Bounds(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)).inflate(radius)
        if (!stroke.bounds.intersects(sweep)) return null
        // Cheap exact test first: misses (most strokes near the eraser) allocate nothing.
        if (!touches(stroke, x0, y0, x1, y1, radius)) return null
        val src = stroke.points
        val n = src.size
        // Resample along the curve the renderer actually draws (quadratic pieces through the
        // midpoints, see StrokeRenderer.segmentGeometry), at fine spacing. Cutting the raw samples
        // or straight lines between them left hooks and kinks at the cut, because the drawn curve
        // only passes near the samples.
        val out = resampleRenderedCurve(src, RESAMPLE_STEP)
        val erased = BooleanArray(out.size)
        var any = false
        for (i in 0 until out.size) {
            val w = StrokeStyle.width(stroke.brush, stroke.baseWidth, stroke.usesPressure, out.p[i])
            if (StrokeHitTester.distToSegment(out.x[i], out.y[i], x0, y0, x1, y1) <= radius + w / 2f) {
                erased[i] = true
                any = true
            }
        }
        if (!any) return null

        val kept = BooleanArray(out.size)
        val pieces = ArrayList<Stroke>()
        var start = -1
        for (i in 0..out.size) {
            val keep = i < out.size && !erased[i]
            if (keep && start < 0) start = i
            if (!keep && start >= 0) {
                // Crumbs (shorter than the eraser or 1.5 line widths) stay behind as specks the
                // user meant to wipe: drop them.
                if (i - start >= 2 && out.length(start, i) >= minPieceLength(stroke, radius)) {
                    pieces += out.toStroke(stroke, start, i, newId(), nowEpochMs)
                    for (k in start until i) kept[k] = true
                }
                start = -1
            }
        }

        // Everything not kept disappears (erased points and dropped crumbs alike), and the
        // smoothing next to it changes: that is the area to redraw. Leaving crumbs out left their
        // pixels on the canvas with no stroke behind them, so they could never be erased.
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until out.size) {
            if (kept[i]) continue
            for (j in maxOf(0, i - 2)..minOf(out.size - 1, i + 2)) {
                l = minOf(l, out.x[j]); t = minOf(t, out.y[j]); r = maxOf(r, out.x[j]); b = maxOf(b, out.y[j])
            }
        }
        val dirty = Bounds(l, t, r, b).inflate(stroke.baseWidth + 2f)
        return Result(pieces, dirty)
    }

    /** Spacing of resampled points, page units (~1.3 px on the AiPaper Pro). */
    private const val RESAMPLE_STEP = 1f

    private fun minPieceLength(stroke: Stroke, radius: Float) = maxOf(2f, stroke.baseWidth * 1.5f, radius)

    /** Points along the rendered (smoothed) stroke, every ~[step] page units. */
    private fun resampleRenderedCurve(s: StrokePoints, step: Float): PointBuffer {
        val n = s.size
        val out = PointBuffer(n * 2 + 16)
        out.addMix(s, 0, 0, 0, 0, 0f, 0f, 0f)
        if (n == 1) return out
        // Segment i: from S (p0, or mid of p[i-2],p[i-1]) with control p[i-1] to E = mid(p[i-1], p[i]).
        for (i in 1 until n) {
            val sa = if (i == 1) 0 else i - 2
            val sb = i - 1
            val ea = i - 1
            val eb = i
            val sx = (s.x[sa] + s.x[sb]) / 2f; val sy = (s.y[sa] + s.y[sb]) / 2f
            val cx = s.x[i - 1]; val cy = s.y[i - 1]
            val ex = (s.x[ea] + s.x[eb]) / 2f; val ey = (s.y[ea] + s.y[eb]) / 2f
            val len = hypot(cx - sx, cy - sy) + hypot(ex - cx, ey - cy)
            val k = maxOf(1, ceil(len / step).toInt())
            for (j in 1..k) {
                val f = j.toFloat() / k
                val u = 1f - f
                out.addMix(
                    s, sa, sb, ea, eb, f,
                    u * u * sx + 2f * u * f * cx + f * f * ex,
                    u * u * sy + 2f * u * f * cy + f * f * ey,
                )
            }
        }
        // Tail: straight from the last midpoint to the last sample.
        val ax = (s.x[n - 2] + s.x[n - 1]) / 2f; val ay = (s.y[n - 2] + s.y[n - 1]) / 2f
        val k = maxOf(1, ceil(hypot(s.x[n - 1] - ax, s.y[n - 1] - ay) / step).toInt())
        for (j in 1..k) {
            val f = j.toFloat() / k
            out.addMix(s, n - 2, n - 1, n - 1, n - 1, f, ax + (s.x[n - 1] - ax) * f, ay + (s.y[n - 1] - ay) * f)
        }
        return out
    }

    /** Whether any part of the stroke's ink lies within [radius] of the eraser movement. */
    fun touches(stroke: Stroke, x0: Float, y0: Float, x1: Float, y1: Float, radius: Float): Boolean {
        val n = stroke.pointCount
        val maxReach = radius + stroke.baseWidth / 2f
        val sl = minOf(x0, x1) - maxReach; val sr = maxOf(x0, x1) + maxReach
        val st = minOf(y0, y1) - maxReach; val sb = maxOf(y0, y1) + maxReach
        if (n == 1) {
            return StrokeHitTester.distToSegment(stroke.x(0), stroke.y(0), x0, y0, x1, y1) <= radius + stroke.width(0) / 2f
        }
        for (i in 1 until n) {
            val ax = stroke.x(i - 1); val ay = stroke.y(i - 1); val bx = stroke.x(i); val by = stroke.y(i)
            if (maxOf(ax, bx) < sl || minOf(ax, bx) > sr || maxOf(ay, by) < st || minOf(ay, by) > sb) continue
            val reach = radius + maxOf(stroke.width(i - 1), stroke.width(i)) / 2f
            if (segmentDistance(ax, ay, bx, by, x0, y0, x1, y1) <= reach) return true
        }
        return false
    }

    private fun segmentDistance(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float,
    ): Float {
        if (segmentsCross(ax, ay, bx, by, cx, cy, dx, dy)) return 0f
        return minOf(
            minOf(StrokeHitTester.distToSegment(ax, ay, cx, cy, dx, dy), StrokeHitTester.distToSegment(bx, by, cx, cy, dx, dy)),
            minOf(StrokeHitTester.distToSegment(cx, cy, ax, ay, bx, by), StrokeHitTester.distToSegment(dx, dy, ax, ay, bx, by)),
        )
    }

    private fun segmentsCross(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float,
    ): Boolean {
        fun cross(ox: Float, oy: Float, px: Float, py: Float, qx: Float, qy: Float) =
            (px - ox) * (qy - oy) - (py - oy) * (qx - ox)
        val d1 = cross(cx, cy, dx, dy, ax, ay)
        val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy)
        val d4 = cross(ax, ay, bx, by, dx, dy)
        return ((d1 > 0f && d2 < 0f) || (d1 < 0f && d2 > 0f)) && ((d3 > 0f && d4 < 0f) || (d3 < 0f && d4 > 0f))
    }

    private class PointBuffer(capacity: Int) {
        var size = 0
        var x = FloatArray(capacity); var y = FloatArray(capacity); var p = FloatArray(capacity)
        var tilt = FloatArray(capacity); var orient = FloatArray(capacity); var t = IntArray(capacity)

        /**
         * Adds point (px, py) whose other attributes blend from the average of samples sa,sb to the
         * average of samples ea,eb by [f].
         */
        fun addMix(s: StrokePoints, sa: Int, sb: Int, ea: Int, eb: Int, f: Float, px: Float, py: Float) {
            if (size == x.size) {
                val c = size * 2
                x = x.copyOf(c); y = y.copyOf(c); p = p.copyOf(c)
                tilt = tilt.copyOf(c); orient = orient.copyOf(c); t = t.copyOf(c)
            }
            fun mix(a: FloatArray): Float {
                val from = (a[sa] + a[sb]) / 2f
                return from + ((a[ea] + a[eb]) / 2f - from) * f
            }
            x[size] = if (size == 0) s.x[0] else px
            y[size] = if (size == 0) s.y[0] else py
            p[size] = mix(s.pressure)
            tilt[size] = mix(s.tilt)
            orient[size] = mix(s.orientation)
            val t0 = (s.timeOffsetMs[sa] + s.timeOffsetMs[sb]) / 2f
            t[size] = (t0 + ((s.timeOffsetMs[ea] + s.timeOffsetMs[eb]) / 2f - t0) * f).toInt()
            size++
        }

        fun length(from: Int, to: Int): Float {
            var len = 0f
            for (i in from + 1 until to) len += hypot(x[i] - x[i - 1], y[i] - y[i - 1])
            return len
        }

        fun toStroke(src: Stroke, from: Int, to: Int, id: String, now: Long) = Stroke(
            id = id,
            brush = src.brush,
            color = src.color,
            baseWidth = src.baseWidth,
            usesPressure = src.usesPressure,
            points = StrokePoints(
                size = to - from,
                x = x.copyOfRange(from, to),
                y = y.copyOfRange(from, to),
                pressure = p.copyOfRange(from, to),
                tilt = tilt.copyOfRange(from, to),
                orientation = orient.copyOfRange(from, to),
                timeOffsetMs = t.copyOfRange(from, to),
            ),
            createdAt = src.createdAt,
            modifiedAt = now,
        )
    }
}
