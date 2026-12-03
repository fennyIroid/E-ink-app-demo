package com.example.einkdemo.ui.writing.canvas

import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Damage tracking for front-buffer frames.
 *
 * androidx.graphics submits every front-buffer frame without a damage region, so the system treats
 * the whole layer as changed. On this E-Ink device the display driver works out its panel update
 * from the composed frame in software, so telling the compositor that only the few pixels around
 * the new ink changed (public SurfaceControl.Transaction.setDamageRegion) can cut per-frame work.
 * Toggleable from diagnostics so the effect can be measured.
 */
object FrontBufferDamage {
    /** Set from editor settings (main thread), read on the render thread. */
    @Volatile var enabled: Boolean = true

    private const val PAD_PX = 3f

    /**
     * Bounding box of everything [batch] draws, in buffer pixels. A batch that draws nothing (a
     * warm-up frame) gets one pixel: no damage region would mean the whole layer changed.
     */
    fun bounds(batch: LiveBatch, bufferWidth: Int, bufferHeight: Int): Rect? {
        val r = RectF()
        var any = false
        fun add(l: Float, t: Float, rt: Float, b: Float) {
            if (!any) { r.set(l, t, rt, b); any = true } else r.union(l, t, rt, b)
        }
        batch.eraseRect?.let { add(it.left, it.top, it.right, it.bottom) }
        for (s in batch.segments) {
            val h = s.width / 2f
            add(minOf(s.sx, s.cx, s.ex) - h, minOf(s.sy, s.cy, s.ey) - h,
                maxOf(s.sx, s.cx, s.ex) + h, maxOf(s.sy, s.cy, s.ey) + h)
        }
        batch.prediction?.bounds?.let { add(it.left, it.top, it.right, it.bottom) }
        if (!any) return Rect(0, 0, 1, 1)
        val out = Rect(
            floor(r.left - PAD_PX).toInt().coerceAtLeast(0),
            floor(r.top - PAD_PX).toInt().coerceAtLeast(0),
            ceil(r.right + PAD_PX).toInt().coerceAtMost(bufferWidth),
            ceil(r.bottom + PAD_PX).toInt().coerceAtMost(bufferHeight),
        )
        return if (out.isEmpty) null else out
    }
}
