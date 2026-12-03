package com.example.einkdemo.rendering

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.createBitmap
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.InkPath
import com.example.einkdemo.domain.model.Stroke

/**
 * Draws handwriting with midpoint quadratic smoothing.
 *
 * Segment i (i >= 1) runs from the midpoint of (p[i-2], p[i-1]) to the midpoint of
 * (p[i-1], p[i]) with p[i-1] as control point; the first segment starts at p[0] and a final
 * "tail" reaches the last point. Live (incremental) drawing and full re-rendering both use
 * [segmentGeometry], so ink looks identical before and after a full refresh.
 *
 * Not thread-safe (reuses Paint/Path); create one per rendering thread.
 */
class StrokeRenderer {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val seg = FloatArray(SEGMENT_FIELDS)

    /**
     * When false, ink is drawn as pure 1-bit pixels. On E-Ink this lets the display pipeline use
     * its fast black/white waveform instead of the slower greyscale one needed for soft edges.
     */
    var antiAlias: Boolean = true
        set(value) {
            field = value
            linePaint.isAntiAlias = value
            dotPaint.isAntiAlias = value
        }

    /**
     * Draws [ink]. With [clip] (page units), segments entirely outside it are skipped: redrawing a
     * small area must not cost a full pass over every long stroke crossing it.
     */
    fun drawStroke(canvas: Canvas, ink: InkPath, clip: Bounds? = null) {
        val n = ink.pointCount
        if (n == 0) return
        if (ink.brush == BrushType.HIGHLIGHTER) {
            // One translucent path, so overlaps don't darken; can't be split.
            drawUniformPath(canvas, ink)
            return
        }
        if (n == 1) {
            drawDot(canvas, ink)
            return
        }
        for (i in 1 until n) {
            if (clip == null || near(ink, maxOf(0, i - 2), i, clip)) drawSegment(canvas, ink, i)
        }
        if (clip == null || near(ink, n - 2, n - 1, clip)) drawTail(canvas, ink)
    }

    /** Whether points [from]..[to] (with their line width) can touch [clip]. */
    private fun near(ink: InkPath, from: Int, to: Int, clip: Bounds): Boolean {
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        var w = 0f
        for (k in from..to) {
            val x = ink.x(k); val y = ink.y(k)
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            if (y > b) b = y
            w = maxOf(w, ink.width(k))
        }
        val pad = w / 2f + 1f
        return l - pad <= clip.right && r + pad >= clip.left && t - pad <= clip.bottom && b + pad >= clip.top
    }

    fun drawDot(canvas: Canvas, ink: InkPath) {
        dotPaint.color = ink.color
        canvas.drawCircle(ink.x(0), ink.y(0), ink.width(0) / 2f, dotPaint)
    }

    fun drawSegment(canvas: Canvas, ink: InkPath, i: Int) {
        segmentGeometry(ink, i, seg)
        path.reset()
        path.moveTo(seg[0], seg[1])
        path.quadTo(seg[2], seg[3], seg[4], seg[5])
        linePaint.color = ink.color
        linePaint.strokeWidth = seg[6]
        canvas.drawPath(path, linePaint)
    }

    fun drawTail(canvas: Canvas, ink: InkPath) {
        val n = ink.pointCount
        if (n < 2) return
        tailGeometry(ink, seg)
        linePaint.color = ink.color
        linePaint.strokeWidth = seg[6]
        canvas.drawLine(seg[0], seg[1], seg[4], seg[5], linePaint)
    }

    /** Highlighter: one uniform translucent path, so overlapping segments don't darken. */
    private fun drawUniformPath(canvas: Canvas, ink: InkPath) {
        val n = ink.pointCount
        path.reset()
        path.moveTo(ink.x(0), ink.y(0))
        if (n == 1) {
            path.lineTo(ink.x(0) + 0.01f, ink.y(0))
        } else {
            for (i in 1 until n) {
                val mx = (ink.x(i - 1) + ink.x(i)) / 2f
                val my = (ink.y(i - 1) + ink.y(i)) / 2f
                path.quadTo(ink.x(i - 1), ink.y(i - 1), mx, my)
            }
            path.lineTo(ink.x(n - 1), ink.y(n - 1))
        }
        linePaint.color = ink.color
        linePaint.strokeWidth = ink.width(0)
        canvas.drawPath(path, linePaint)
    }

    /** Renders strokes to a white bitmap, e.g. for image-based OCR or the AI assistant. */
    fun renderToBitmap(strokes: List<Stroke>, region: Bounds, pxPerUnit: Float, paddingPx: Int = 16): Bitmap {
        val w = (region.width * pxPerUnit).toInt().coerceAtLeast(1) + 2 * paddingPx
        val h = (region.height * pxPerUnit).toInt().coerceAtLeast(1) + 2 * paddingPx
        val bmp = createBitmap(w, h)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        c.translate(paddingPx.toFloat(), paddingPx.toFloat())
        c.scale(pxPerUnit, pxPerUnit)
        c.translate(-region.left, -region.top)
        strokes.forEach { drawStroke(c, it) }
        return bmp
    }

    companion object {
        /** sx, sy, cx, cy, ex, ey, width */
        const val SEGMENT_FIELDS = 7

        fun segmentGeometry(ink: InkPath, i: Int, out: FloatArray) {
            val px = ink.x(i - 1)
            val py = ink.y(i - 1)
            if (i == 1) {
                out[0] = px; out[1] = py
            } else {
                out[0] = (ink.x(i - 2) + px) / 2f
                out[1] = (ink.y(i - 2) + py) / 2f
            }
            out[2] = px; out[3] = py
            out[4] = (px + ink.x(i)) / 2f
            out[5] = (py + ink.y(i)) / 2f
            out[6] = (ink.width(i - 1) + ink.width(i)) / 2f
        }

        fun tailGeometry(ink: InkPath, out: FloatArray) {
            val n = ink.pointCount
            out[0] = (ink.x(n - 2) + ink.x(n - 1)) / 2f
            out[1] = (ink.y(n - 2) + ink.y(n - 1)) / 2f
            out[2] = ink.x(n - 1); out[3] = ink.y(n - 1)
            out[4] = ink.x(n - 1); out[5] = ink.y(n - 1)
            out[6] = ink.width(n - 1)
        }
    }
}
