package com.example.einkdemo.ui.writing.canvas

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.authoring.ExperimentalLatencyDataApi
import androidx.ink.authoring.latency.LatencyDataCallback
import androidx.ink.brush.Brush
import androidx.ink.brush.StockBrushes
import androidx.ink.strokes.Stroke as InkStroke
import com.example.einkdemo.diagnostics.PerformanceMonitor

/**
 * Live-stroke overlay using Jetpack Ink's [InProgressStrokesView] (androidx.ink), which renders
 * in-progress strokes through its own low-latency front-buffered pipeline.
 *
 * Jetpack Ink only draws the live ink. Our own stroke engine still builds the stored Stroke from
 * the same MotionEvents, so storage, eraser, undo and recognition are identical in every mode.
 * Finished Jetpack Ink strokes are removed shortly after our canvas has drawn the committed stroke.
 */
@OptIn(ExperimentalLatencyDataApi::class)
class JetpackInkOverlay(
    context: Context,
    perf: PerformanceMonitor,
) : InkController.MotionEventInkSink, InProgressStrokesFinishedListener {

    /** Added above the canvas by [InkCanvasContainer]. InProgressStrokesView is final, so wrap it. */
    val view = InProgressStrokesView(context).apply {
        isClickable = false
        isFocusable = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var debugCount = 0
    private var currentId: InProgressStrokeId? = null
    private val ready: Boolean = try {
        view.addFinishedStrokesListener(this)
        // Jetpack Ink's own timing: OS input time -> its draw calls finished (same metric as the
        // other front-buffer modes). LatencyData is pooled, so copy the values before posting.
        // The property is hidden from Kotlin callers in ink 1.0.0, so set it reflectively (diagnostics only).
        val latencyCallback = LatencyDataCallback { d ->
            val osNs = d.osDetectsEvent
            // The front-buffer render helper fills its own "finishes draw calls" time.
            val fbNs = d.canvasFrontBufferStrokesRenderHelperData.finishesDrawCalls
            val drawnNs = if (fbNs > 0) fbNs else d.strokesViewFinishesDrawCalls
            if (debugCount++ < 3) android.util.Log.i(PerformanceMonitor.PERF_TAG, "jetpack latency os=$osNs drawn=$drawnNs")
            if (osNs > 0 && drawnNs > osNs) {
                mainHandler.post { perf.onFrontBufferFrame(osNs / 1_000_000, drawnNs / 1_000_000) }
            }
        }
        try {
            InProgressStrokesView::class.java
                .getMethod("setLatencyDataCallback", LatencyDataCallback::class.java)
                .invoke(view, latencyCallback)
            android.util.Log.i(PerformanceMonitor.PERF_TAG, "jetpack latency hook installed")
        } catch (e: ReflectiveOperationException) {
            perf.log("Jetpack Ink latency data unavailable: ${e.message}")
            android.util.Log.w(PerformanceMonitor.PERF_TAG, "jetpack latency hook failed", e)
        }
        view.eagerInit()
        true
    } catch (e: RuntimeException) {
        perf.log("Jetpack Ink unavailable, using standard canvas: ${e.message}")
        false
    }

    override val isReady: Boolean get() = ready

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        view.cancelUnfinishedStrokes()
    }

    override fun begin(event: MotionEvent, pointerId: Int, color: Int, widthPx: Float, pressure: Boolean, highlighter: Boolean) {
        val family = when {
            highlighter -> StockBrushes.marker()
            pressure -> StockBrushes.pressurePen()
            else -> StockBrushes.marker()
        }
        val brush = Brush.createWithColorIntArgb(family, color, widthPx, BRUSH_EPSILON)
        currentId = view.startStroke(event, pointerId, brush)
    }

    override fun move(event: MotionEvent, pointerId: Int) {
        val id = currentId ?: return
        view.addToStroke(event, pointerId, id)
    }

    override fun end(event: MotionEvent, pointerId: Int) {
        val id = currentId ?: return
        currentId = null
        view.finishStroke(event, pointerId, id)
    }

    override fun cancel() {
        currentId = null
        view.cancelUnfinishedStrokes()
    }

    override fun onStrokesFinished(strokes: Map<InProgressStrokeId, InkStroke>) {
        // The committed stroke is already in InkCanvasView; drop Jetpack Ink's copy once that
        // frame has been presented so the hand-off does not flicker.
        val ids = strokes.keys.toSet()
        mainHandler.postDelayed({ view.removeFinishedStrokes(ids) }, HANDOFF_DELAY_MS)
    }

    private companion object {
        const val BRUSH_EPSILON = 0.1f
        const val HANDOFF_DELAY_MS = 48L
    }
}
