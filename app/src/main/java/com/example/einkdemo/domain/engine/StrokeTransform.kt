package com.example.einkdemo.domain.engine

import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokePoints
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 2D affine transform in page units: x' = a*x + b*y + c, y' = d*x + e*y + f.
 * Same value order as android.graphics.Matrix (MSCALE_X, MSKEW_X, MTRANS_X, MSKEW_Y, MSCALE_Y, MTRANS_Y),
 * but pure Kotlin so the domain layer stays JVM-testable.
 */
data class Affine(
    val a: Float = 1f, val b: Float = 0f, val c: Float = 0f,
    val d: Float = 0f, val e: Float = 1f, val f: Float = 0f,
) {
    fun mapX(x: Float, y: Float) = a * x + b * y + c
    fun mapY(x: Float, y: Float) = d * x + e * y + f

    /** This transform followed by [next]. */
    fun then(next: Affine) = Affine(
        next.a * a + next.b * d, next.a * b + next.b * e, next.a * c + next.b * f + next.c,
        next.d * a + next.e * d, next.d * b + next.e * e, next.d * c + next.e * f + next.f,
    )

    val isIdentity: Boolean
        get() = abs(a - 1f) < EPS && abs(b) < EPS && abs(c) < EPS && abs(d) < EPS && abs(e - 1f) < EPS && abs(f) < EPS

    /** How much lengths grow on average (square root of the area change). */
    val scaleFactor: Float get() = sqrt(abs(a * e - b * d))

    /** Rotation in radians. */
    val rotation: Float get() = atan2(d, a)

    /** Axis-aligned bounds of [r]'s four transformed corners. */
    fun mapBounds(r: Bounds): Bounds {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var rr = -Float.MAX_VALUE; var bb = -Float.MAX_VALUE
        for ((x, y) in arrayOf(r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom)) {
            val mx = mapX(x, y); val my = mapY(x, y)
            l = min(l, mx); t = min(t, my); rr = max(rr, mx); bb = max(bb, my)
        }
        return Bounds(l, t, rr, bb)
    }

    fun toArray9() = floatArrayOf(a, b, c, d, e, f, 0f, 0f, 1f)

    companion object {
        private const val EPS = 1e-4f
        val IDENTITY = Affine()
        fun translate(dx: Float, dy: Float) = Affine(c = dx, f = dy)
        fun scale(sx: Float, sy: Float, px: Float, py: Float) = Affine(a = sx, c = px - sx * px, e = sy, f = py - sy * py)
        fun rotate(radians: Float, px: Float, py: Float): Affine {
            val cs = cos(radians); val sn = sin(radians)
            return Affine(cs, -sn, px - cs * px + sn * py, sn, cs, py - sn * px - cs * py)
        }
    }
}

/** Moves, scales and rotates strokes as data (never as pixels). */
object StrokeTransform {

    /**
     * [stroke] with every point mapped by [t]. Line width follows the size change; pen
     * orientation follows the rotation. Keeps the id unless [newId] is given.
     */
    fun apply(stroke: Stroke, t: Affine, now: Long, newId: String = stroke.id): Stroke {
        val p = stroke.points
        val n = p.size
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        for (i in 0 until n) {
            xs[i] = t.mapX(p.x[i], p.y[i])
            ys[i] = t.mapY(p.x[i], p.y[i])
        }
        val rot = t.rotation
        val orientation = if (abs(rot) < 1e-4f) p.orientation.copyOf(n) else FloatArray(n) { p.orientation[it] + rot }
        val points = StrokePoints(n, xs, ys, p.pressure.copyOf(n), p.tilt.copyOf(n), orientation, p.timeOffsetMs.copyOf(n))
        return Stroke(
            id = newId,
            brush = stroke.brush,
            color = stroke.color,
            baseWidth = (stroke.baseWidth * t.scaleFactor).coerceIn(MIN_WIDTH, MAX_WIDTH),
            usesPressure = stroke.usesPressure,
            points = points,
            createdAt = if (newId == stroke.id) stroke.createdAt else now,
            // Strokes compare by id + modifiedAt: a changed stroke must not equal the old one.
            modifiedAt = if (newId == stroke.id) max(now, stroke.modifiedAt + 1) else now,
        )
    }

    private const val MIN_WIDTH = 0.5f
    private const val MAX_WIDTH = 200f
}
