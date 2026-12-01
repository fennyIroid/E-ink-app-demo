package com.example.einkdemo.ui.writing.canvas

import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.example.einkdemo.diagnostics.PerformanceMonitor

/** Predicted tail ahead of the pen, as a polyline in view pixels. Never committed. */
class LivePrediction(
    val xs: FloatArray,
    val ys: FloatArray,
    val width: Float,
    val color: Int,
    val antiAlias: Boolean,
) {
    /** Pixels the polyline can touch (inclusive of round caps and an anti-alias margin). */
    val bounds: RectF = RectF(xs.min(), ys.min(), xs.max(), ys.max()).apply {
        inset(-(width / 2f + 2f), -(width / 2f + 2f))
    }
}

/**
 * One front-buffer frame. Drawn in order: clear [eraseRect] (the previous prediction) and
 * redraw the real ink that was under it ([redraw]), then the new [segments], then [prediction].
 */
class LiveBatch(
    val segments: List<LiveSegment>,
    val eraseRect: RectF?,
    val redraw: List<LiveSegment>,
    val prediction: LivePrediction?,
    /** When the newest segment reached the app (main thread), uptime ms. */
    val newestAddedAtMs: Long,
    val submittedAtMs: Long,
)

/**
 * Self-pacing submission of live ink to a front-buffered renderer.
 *
 * Submitting one front-buffer frame per pen sample makes the render thread queue up work faster
 * than it can present it (each frame is a GPU submit + buffer transaction), so latency grows
 * through the stroke (measured 70–90 ms sustained on the AiPaper Pro). Instead, at most one frame
 * is in flight: segments arriving meanwhile are merged into the next frame, so the panel always
 * receives the newest ink and the delay is bounded by a single render.
 *
 * Main thread only, except [onRendered] which may be called from the render thread.
 */
class LiveSegmentBatcher(
    private val perf: PerformanceMonitor,
    private val submit: (LiveBatch) -> Unit,
    private val clearRenderer: () -> Unit,
) {
    // Asynchronous: these messages skip the UI sync barrier. With a normal handler the "frame done"
    // message waited for the next UI frame (vsync), which on the idle E-Ink panel took 60–90 ms,
    // stalling the second frame of strokes started after a pause.
    private val mainHandler = Handler.createAsync(Looper.getMainLooper())
    private var pending = ArrayList<LiveSegment>(64)
    private var inFlight = false
    private var inFlightSince = 0L
    private var newestAddedAt = 0L

    // Prediction: the front buffer can only add pixels, so the previous guess is erased by
    // clearing its rectangle and redrawing the real ink (from [onLayer]) that it covered.
    private var prediction: LivePrediction? = null
    private var predictionChanged = false
    private var drawnPredictionRect: RectF? = null
    /** Every segment currently on the layer (since the last clear). */
    private val onLayer = ArrayList<LiveSegment>(1024)
    private var clearPending = false
    private val clearRunnable = Runnable {
        if (clearPending) {
            clearPending = false
            clearLayer()
        }
    }

    fun add(segment: LiveSegment) {
        if (clearPending) {
            // A new stroke started before the previous one was cleared: clear now so the
            // new stroke's first segments aren't wiped later.
            mainHandler.removeCallbacks(clearRunnable)
            clearPending = false
            clearLayer()
        }
        pending.add(segment)
        newestAddedAt = SystemClock.uptimeMillis()
    }

    /** Replaces the predicted tail (null = none); drawn with the next [flush]. */
    fun setPrediction(p: LivePrediction?) {
        if (p == null && prediction == null && drawnPredictionRect == null) return
        prediction = p
        predictionChanged = true
    }

    /** Called once per input batch: submit queued ink unless a frame is still rendering. */
    fun flush() {
        if (pending.isEmpty() && !predictionChanged) return
        if (inFlight && SystemClock.uptimeMillis() - inFlightSince < STUCK_FRAME_MS) return
        val erase = drawnPredictionRect
        val redraw = if (erase == null) emptyList() else onLayer.filter { intersects(it, erase) }
        val pred = prediction
        val batch = LiveBatch(pending, erase, redraw, pred, newestAddedAt, SystemClock.uptimeMillis())
        onLayer.addAll(pending)
        drawnPredictionRect = pred?.bounds
        predictionChanged = false
        pending = ArrayList(64)
        inFlight = true
        inFlightSince = SystemClock.uptimeMillis()
        submit(batch)
    }

    /** Render thread: [batch] is on screen. Releases the next frame and records latency. */
    fun onRendered(batch: LiveBatch, renderedAtUptimeMs: Long) {
        mainHandler.post {
            inFlight = false
            perf.onFrontBufferBatch(batch.segments, batch.newestAddedAtMs, batch.submittedAtMs, renderedAtUptimeMs)
            flush()
        }
    }

    /** Committed ink is now in the main view: clear the overlay once that has been drawn. */
    fun clearAfterCommit() {
        clearPending = true
        mainHandler.removeCallbacks(clearRunnable)
        mainHandler.postDelayed(clearRunnable, CLEAR_DELAY_MS)
    }

    fun cancel() {
        mainHandler.removeCallbacks(clearRunnable)
        clearPending = false
        clearLayer()
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        pending.clear()
        onLayer.clear()
        inFlight = false
    }

    private fun clearLayer() {
        pending.clear()
        onLayer.clear()
        prediction = null
        predictionChanged = false
        drawnPredictionRect = null
        clearRenderer()
    }

    private fun intersects(s: LiveSegment, r: RectF): Boolean {
        val h = s.width / 2f + 1f
        return minOf(s.sx, s.cx, s.ex) - h <= r.right && maxOf(s.sx, s.cx, s.ex) + h >= r.left &&
            minOf(s.sy, s.cy, s.ey) - h <= r.bottom && maxOf(s.sy, s.cy, s.ey) + h >= r.top
    }

    private companion object {
        /** Lets the canvas present the committed stroke before the live one is removed. */
        const val CLEAR_DELAY_MS = 48L
        /**
         * Don't hold new ink longer than ~one 85 Hz panel frame for a previous frame's completion
         * message (measured: that message sometimes arrives 20–50 ms late at stroke start). Still at
         * most ~1 extra frame per refresh, so no backlog builds up.
         */
        const val STUCK_FRAME_MS = 12L
    }
}
