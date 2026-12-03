package com.example.einkdemo.ui.writing.canvas

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.example.einkdemo.diagnostics.PerformanceMonitor
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.input.StylusInputAdapter
import com.example.einkdemo.rendering.RenderMode

/**
 * Native writing canvas. A plain [View] (not a Compose Canvas) so pen events go straight from
 * the input pipeline to [InkController] without recomposition in the critical path.
 */
@SuppressLint("ViewConstructor")
class InkCanvasView(
    context: Context,
    private val perf: PerformanceMonitor,
    eink: EinkDisplayAdapter,
) : View(context), InkController.Host {

    val controller = InkController(this, perf, eink, resources.displayMetrics.density)

    internal var frontBufferSink: InkController.FrontBufferSink? = null
    // Falls back to standard rendering if the front-buffered renderer is unavailable.
    override val frontBuffer: InkController.FrontBufferSink? get() = frontBufferSink?.takeIf { it.isReady }

    internal var motionEventInkSink: InkController.MotionEventInkSink? = null
    override val motionEventInk: InkController.MotionEventInkSink? get() = motionEventInkSink?.takeIf { it.isReady }

    private var flashColor: Int? = null

    override val view: View get() = this

    init {
        isHapticFeedbackEnabled = false
        isSoundEffectsEnabled = false
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        controller.onSizeChanged(w, h)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        controller.onFingerTouch(event)
        return controller.input.onTouchEvent(this, event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (StylusInputAdapter.isStylus(event.getToolType(0))) controller.notePenHover()
        controller.input.onHoverEvent(event)
        return super.onHoverEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val start = SystemClock.elapsedRealtimeNanos()
        val flash = flashColor
        if (flash != null) {
            canvas.drawColor(flash)
            return
        }
        controller.draw(canvas)
        perf.onFrameDrawn((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000f)
    }

    override fun invalidateCanvas() = invalidate()

    override fun showFlash(color: Int?) {
        flashColor = color
        invalidate()
    }
}

/**
 * Hosts the canvas and, in [RenderMode.FRONT_BUFFERED], a transparent low-latency overlay that
 * draws only the live stroke. Committed ink always lives in [InkCanvasView].
 */
@SuppressLint("ViewConstructor")
class InkCanvasContainer(
    context: Context,
    perf: PerformanceMonitor,
    private val eink: EinkDisplayAdapter,
    renderMode: RenderMode,
) : FrameLayout(context) {

    val canvasView = InkCanvasView(context, perf, eink)
    val controller: InkController get() = canvasView.controller

    init {
        addView(canvasView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val full = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        when (renderMode) {
            RenderMode.STANDARD -> Unit
            RenderMode.FRONT_BUFFERED -> FrontBufferedInkOverlay(context, perf).let {
                addView(it, full)
                canvasView.frontBufferSink = it
            }
            RenderMode.GL_FRONT_BUFFERED -> GlFrontBufferedInkOverlay(context, perf).let {
                addView(it, full)
                canvasView.frontBufferSink = it
            }
            RenderMode.JETPACK_INK -> JetpackInkOverlay(context, perf).let {
                addView(it.view, full)
                canvasView.motionEventInkSink = it
            }
        }
        perf.renderModeLabel = renderMode.label
        perf.log("Render mode: ${renderMode.label}")
    }

    fun requestFullRefresh(reason: String) {
        // The flash is drawn by the canvas view: live-layer ink on top would survive it.
        controller.endWritingSession("full refresh")
        eink.requestFullRefresh(canvasView, reason)
    }
}
