package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.Stroke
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
