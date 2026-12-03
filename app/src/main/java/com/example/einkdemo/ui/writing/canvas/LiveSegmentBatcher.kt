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
 * The layer is never cleared with the renderer's clear(): that hides the front-buffer layer and
 * presents a full-screen buffer, and the next frame (the first ink of the next stroke) then has
 * to wait for the old buffer's release fence and re-show the layer. Ink that the canvas already
 * shows is instead erased with an ordinary small front-buffer frame, so the layer stays visible
 * and every stroke starts on the same fast path as the middle of a stroke.
 *
 * Main thread only, except [onRendered] which may be called from the render thread.
 */
class LiveSegmentBatcher(
    private val perf: PerformanceMonitor,
    private val submit: (LiveBatch) -> Unit,
    /** Runs the callback once the window's next frame (with the canvas redraw) is committed. */
    private val afterNextWindowFrame: (Runnable) -> Unit,
) {
    // Asynchronous: these messages skip the UI sync barrier. With a normal handler the "frame done"
    // message waited for the next UI frame (vsync), which on the idle E-Ink panel took 60–90 ms,
    // stalling the second frame of strokes started after a pause.
    private val mainHandler = Handler.createAsync(Looper.getMainLooper())
    private var pending = ArrayList<LiveSegment>(64)
    private var inFlight = false
    private var inFlightSince = 0L
    private var newestAddedAt = 0L
    private var lastSubmitAt = 0L

    // Prediction: the front buffer can only add pixels, so the previous guess is erased by
    // clearing its rectangle and redrawing the real ink (from [onLayer]) that it covered.
    private var prediction: LivePrediction? = null
    private var predictionChanged = false
    private var drawnPredictionRect: RectF? = null
    /** Every segment currently on the layer (since the last erase), oldest first. */
    private var onLayer = ArrayList<LiveSegment>(1024)

    /**
     * Erasing ink the canvas now shows: the first [staleCount] segments of onLayer + pending are
     * stale. Segments added later (a new stroke) are kept. [eraseGeneration] makes only the latest
     * request's callbacks act.
     */
    private var staleCount = 0
    private var eraseRequested = false
    private var eraseGeneration = 0

    /** Builds the eraser patch on demand (null = nothing pending); see [requestPatch]. */
    var patchSource: (() -> LiveSegment?)? = null
    private var patchRequested = false

    /**
     * Eraser output is pending: the patch is pulled from [patchSource] only when a frame is
     * actually submitted, so eraser moves made while a frame renders merge into one patch.
     */
    fun requestPatch() {
        patchRequested = true
        flush()
    }

    fun add(segment: LiveSegment) {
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
        if (pending.isEmpty() && !predictionChanged && !eraseRequested && !patchRequested) return
        if (inFlight && SystemClock.uptimeMillis() - inFlightSince < STUCK_FRAME_MS) return
        if (patchRequested) {
            patchRequested = false
            patchSource?.invoke()?.let {
                pending.add(it)
                newestAddedAt = SystemClock.uptimeMillis()
            }
            if (pending.isEmpty() && !predictionChanged && !eraseRequested) return
        }
        val batch = if (eraseRequested) eraseBatch() else inkBatch()
        drawnPredictionRect = batch.prediction?.bounds
        predictionChanged = false
        pending = ArrayList(64)
        inFlight = true
        inFlightSince = SystemClock.uptimeMillis()
        lastSubmitAt = inFlightSince
        submit(batch)
    }

    private fun inkBatch(): LiveBatch {
        val erase = drawnPredictionRect
        val redraw = if (erase == null) emptyList() else onLayer.filter { intersects(it, erase) }
        onLayer.addAll(pending)
        return LiveBatch(pending, erase, redraw, prediction, newestAddedAt, SystemClock.uptimeMillis())
    }

    /** Clears the stale ink (and the old prediction) and redraws the newer ink it covered. */
    private fun eraseBatch(): LiveBatch {
        eraseRequested = false
        val staleOnLayer = minOf(staleCount, onLayer.size)
        val stalePending = (staleCount - staleOnLayer).coerceAtMost(pending.size)
        staleCount = 0
        var rect: RectF? = drawnPredictionRect?.let { RectF(it) }
        fun cover(s: LiveSegment) {
            val h = s.width / 2f + 2f
            val l = minOf(s.sx, s.cx, s.ex) - h
            val t = minOf(s.sy, s.cy, s.ey) - h
            val r = maxOf(s.sx, s.cx, s.ex) + h
            val b = maxOf(s.sy, s.cy, s.ey) + h
            rect = rect?.apply { union(l, t, r, b) } ?: RectF(l, t, r, b)
        }
        for (i in 0 until staleOnLayer) cover(onLayer[i])
        // Stale segments never drawn yet are simply dropped.
        val kept = ArrayList<LiveSegment>(maxOf(1024, onLayer.size - staleOnLayer))
        kept.addAll(onLayer.subList(staleOnLayer, onLayer.size))
        val erase = rect
        val redraw = if (erase == null) emptyList() else kept.filter { intersects(it, erase) }
        val fresh = ArrayList(pending.subList(stalePending, pending.size))
        kept.addAll(fresh)
        onLayer = kept
        return LiveBatch(fresh, erase, redraw, prediction, newestAddedAt, SystemClock.uptimeMillis())
    }

    /** Render thread: [batch] is on screen. Releases the next frame and records latency. */
    fun onRendered(batch: LiveBatch, renderedAtUptimeMs: Long) {
        CpuBoost.onRenderThread()
        mainHandler.post {
            inFlight = false
            perf.onFrontBufferBatch(batch.segments, batch.newestAddedAtMs, batch.submittedAtMs, renderedAtUptimeMs)
            flush()
        }
    }

    /**
     * Committed ink is now in the canvas view (just invalidated): erase it from this layer once the
     * canvas frame has been committed, plus [CLEAR_DELAY_MS] for it to reach the panel, so the ink
     * never disappears for a moment. A fixed delay alone could beat the canvas when the idle UI's
     * vsync is slow to resume.
     */
    fun clearAfterCommit() {
        staleCount = onLayer.size + pending.size
        val generation = ++eraseGeneration
        val erase = Runnable {
            if (generation == eraseGeneration) {
                eraseGeneration++ // run once (commit callback or fallback, whichever is later)
                requestErase()
            }
        }
        afterNextWindowFrame(Runnable {
            mainHandler.removeCallbacks(erase)
            mainHandler.postDelayed(erase, CLEAR_DELAY_MS)
        })
        // In case no window frame follows (nothing else to draw).
        mainHandler.postDelayed(erase, CLEAR_FALLBACK_MS)
    }

    /** Removes everything from the layer right away (cancelled stroke). */
    fun cancel() {
        staleCount = onLayer.size + pending.size
        eraseGeneration++
        prediction = null
        requestErase()
    }

    /**
     * The pen came into hover range: submit an empty frame so the render thread, compositor and
     * front-buffer layer are awake (and the layer shown) before the first real ink. Skipped when
     * frames went out recently, so it never competes with writing.
     */
    fun warmUp() {
        if (inFlight || pending.isNotEmpty() || eraseRequested) return
        val now = SystemClock.uptimeMillis()
        if (lastSubmitAt != 0L && now - lastSubmitAt < WARM_IDLE_MS) return
        inFlight = true
        inFlightSince = now
        lastSubmitAt = now
        submit(LiveBatch(emptyList(), null, emptyList(), null, now, now))
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        pending.clear()
        onLayer.clear()
        staleCount = 0
        eraseRequested = false
        patchRequested = false
        eraseGeneration++
        inFlight = false
    }

    private fun requestErase() {
        if (staleCount == 0 && drawnPredictionRect == null && prediction == null) return
        eraseRequested = true
        flush()
    }

    private fun intersects(s: LiveSegment, r: RectF): Boolean {
        val h = s.width / 2f + 1f
        return minOf(s.sx, s.cx, s.ex) - h <= r.right && maxOf(s.sx, s.cx, s.ex) + h >= r.left &&
            minOf(s.sy, s.cy, s.ey) - h <= r.bottom && maxOf(s.sy, s.cy, s.ey) + h >= r.top
    }

    private companion object {
        /** After the canvas frame is committed, time for it to be composed before the erase. */
        const val CLEAR_DELAY_MS = 48L
        /** Erase anyway if no window frame was committed by then. */
        const val CLEAR_FALLBACK_MS = 400L
        /** Pipeline considered cold (worth a warm-up frame) after this long without frames. */
        const val WARM_IDLE_MS = 500L
        /**
         * Don't hold new ink longer than ~one 85 Hz panel frame for a previous frame's completion
         * message (measured: that message sometimes arrives 20–50 ms late at stroke start). Still at
         * most ~1 extra frame per refresh, so no backlog builds up.
         */
        const val STUCK_FRAME_MS = 12L
    }
}
