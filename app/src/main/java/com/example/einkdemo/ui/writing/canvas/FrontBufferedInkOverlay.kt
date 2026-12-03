package com.example.einkdemo.ui.writing.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Region
import android.view.Surface
import android.os.SystemClock
import android.view.SurfaceView
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import com.example.einkdemo.diagnostics.PerformanceMonitor

/**
 * Low-latency live ink: a transparent SurfaceView above the canvas that renders only the live
 * stroke into a front buffer (single-buffered, bypassing the normal double-buffered present).
 * On E-Ink the panel waveform still adds its own delay, which only camera measurements on the
 * real panel capture.
 *
 * Segments are submitted through [LiveSegmentBatcher] (one frame in flight, the rest merged), so
 * the render thread never builds a backlog. Callbacks run on the renderer's own thread.
 */
@SuppressLint("ViewConstructor")
class FrontBufferedInkOverlay(
    context: Context,
    private val perf: PerformanceMonitor,
) : SurfaceView(context),
    CanvasFrontBufferedRenderer.Callback<LiveBatch>,
    InkController.FrontBufferSink {

    private var renderer: CanvasFrontBufferedRenderer<LiveBatch>? = null
    private val batcher = LiveSegmentBatcher(
        perf,
        submit = { renderer?.renderFrontBufferedLayer(it) },
        afterNextWindowFrame = { viewTreeObserver.registerFrameCommitCallback(it) },
    )

    // Render-thread only.
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    /** Area the last front-buffer draw touched; handed to the compositor as damage. */
    private val damageLock = Any()
    private var pendingDamage: Rect? = null
    @Volatile private var unrotated = true

    init {
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        isClickable = false
        isFocusable = false
    }

    override val isReady: Boolean get() = renderer?.isValid() == true

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        unrotated = display?.rotation == Surface.ROTATION_0
        renderer = try {
            CanvasFrontBufferedRenderer(this, this)
        } catch (e: RuntimeException) {
            perf.log("Front-buffered renderer unavailable, using standard canvas: ${e.message}")
            null
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) {
        super.onConfigurationChanged(newConfig)
        unrotated = display?.rotation == Surface.ROTATION_0
    }

    override fun onDetachedFromWindow() {
        batcher.release()
        renderer?.release(true)
        renderer = null
        super.onDetachedFromWindow()
    }

    // ---- FrontBufferSink (main thread)
    override fun renderSegment(segment: LiveSegment) = batcher.add(segment)
    override fun flush() = batcher.flush()
    override fun clearAfterCommit() = batcher.clearAfterCommit()
    override fun cancelLive() = batcher.cancel()
    override fun warmUp() = batcher.warmUp()
    override fun setPatchSource(source: () -> LiveSegment?) { batcher.patchSource = source }
    override fun requestPatch() = batcher.requestPatch()
    override fun setPrediction(prediction: LivePrediction?) = batcher.setPrediction(prediction)

    // ---- CanvasFrontBufferedRenderer.Callback (render thread)
    override fun onDrawFrontBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, param: LiveBatch) {
        // 1. Remove the previous predicted tail, restoring the real ink it covered.
        param.eraseRect?.let { r ->
            canvas.save()
            canvas.clipRect(r)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            for (seg in param.redraw) drawSegment(canvas, seg)
            canvas.restore()
        }
        // 2. New real ink.
        for (seg in param.segments) drawSegment(canvas, seg)
        // 3. New predicted tail.
        param.prediction?.let { p ->
            path.reset()
            path.moveTo(p.xs[0], p.ys[0])
            for (i in 1 until p.xs.size) path.lineTo(p.xs[i], p.ys[i])
            linePaint.isAntiAlias = p.antiAlias
            linePaint.color = p.color
            linePaint.strokeWidth = p.width
            canvas.drawPath(path, linePaint)
        }
        if (FrontBufferDamage.enabled) {
            val d = FrontBufferDamage.bounds(param, bufferWidth, bufferHeight)
            synchronized(damageLock) {
                pendingDamage = d?.let { r -> pendingDamage?.apply { union(r) } ?: r }
            }
        }
        batcher.onRendered(param, SystemClock.uptimeMillis())
    }

    override fun onFrontBufferedLayerRenderComplete(
        frontBufferedLayerSurfaceControl: SurfaceControlCompat,
        transaction: SurfaceControlCompat.Transaction,
    ) {
        val damage = synchronized(damageLock) { pendingDamage.also { pendingDamage = null } }
        // Buffer coordinates equal view coordinates only without a buffer rotation.
        if (damage != null && FrontBufferDamage.enabled && unrotated) {
            transaction.setDamageRegion(frontBufferedLayerSurfaceControl, Region(damage))
            perf.onFrontBufferDamage(damage.width() * damage.height())
        }
    }

    private fun drawSegment(canvas: Canvas, seg: LiveSegment) {
        val patch = seg.patch
        if (patch != null) {
            canvas.drawBitmap(patch, seg.sx, seg.sy, null)
        } else if (seg.isDot) {
            dotPaint.isAntiAlias = seg.antiAlias
            dotPaint.color = seg.color
            canvas.drawCircle(seg.sx, seg.sy, seg.width / 2f, dotPaint)
        } else {
            // Segments have varying (pressure) widths, so each is its own path.
            path.reset()
            path.moveTo(seg.sx, seg.sy)
            path.quadTo(seg.cx, seg.cy, seg.ex, seg.ey)
            linePaint.isAntiAlias = seg.antiAlias
            linePaint.color = seg.color
            linePaint.strokeWidth = seg.width
            canvas.drawPath(path, linePaint)
        }
    }

    override fun onDrawMultiBufferedLayer(
        canvas: Canvas,
        bufferWidth: Int,
        bufferHeight: Int,
        params: Collection<LiveBatch>,
    ) {
        // Committed ink is drawn by InkCanvasView underneath; keep this layer transparent.
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
    }
}
