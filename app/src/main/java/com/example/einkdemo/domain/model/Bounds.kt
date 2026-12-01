package com.example.einkdemo.domain.model

import kotlin.math.max
import kotlin.math.min

/**
 * Immutable axis-aligned rectangle in page coordinates.
 *
 * Pure Kotlin (no android.graphics) so the domain layer stays unit-testable on the JVM.
 */
data class Bounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val isEmpty: Boolean get() = right <= left || bottom <= top
    val area: Float get() = if (isEmpty) 0f else width * height

    fun intersects(other: Bounds): Boolean =
        !isEmpty && !other.isEmpty &&
            left < other.right && other.left < right &&
            top < other.bottom && other.top < bottom

    fun contains(x: Float, y: Float): Boolean = x >= left && x <= right && y >= top && y <= bottom

    fun union(other: Bounds): Bounds = when {
        isEmpty -> other
        other.isEmpty -> this
        else -> Bounds(min(left, other.left), min(top, other.top), max(right, other.right), max(bottom, other.bottom))
    }

    fun inflate(d: Float): Bounds = Bounds(left - d, top - d, right + d, bottom + d)

    companion object {
        val EMPTY = Bounds(0f, 0f, 0f, 0f)

        /** Bounds of [count] points, padded by [pad] on every side. */
        fun ofPoints(xs: FloatArray, ys: FloatArray, count: Int, pad: Float): Bounds {
            if (count == 0) return EMPTY
            var l = xs[0]
            var t = ys[0]
            var r = xs[0]
            var b = ys[0]
            for (i in 1 until count) {
                val x = xs[i]
                val y = ys[i]
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
            return Bounds(l - pad, t - pad, r + pad, b + pad)
        }

        fun unionOf(items: Iterable<Bounds>): Bounds = items.fold(EMPTY) { acc, b -> acc.union(b) }
    }
}
