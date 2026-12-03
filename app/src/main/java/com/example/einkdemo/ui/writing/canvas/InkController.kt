package com.example.einkdemo.ui.writing.canvas

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.MotionEvent
import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.diagnostics.PerformanceMonitor
import com.example.einkdemo.domain.engine.LassoSelector
import com.example.einkdemo.domain.engine.StrokeBuilder
import com.example.einkdemo.domain.engine.StrokeHitTester
import com.example.einkdemo.domain.model.Bounds
import com.example.einkdemo.domain.model.BrushType
import com.example.einkdemo.domain.model.EditorTool
import com.example.einkdemo.domain.model.PageBackground
import com.example.einkdemo.domain.model.PageSpec
import com.example.einkdemo.domain.model.Stroke
import com.example.einkdemo.domain.model.StrokeStyle
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.eink.EinkSurface
import com.example.einkdemo.input.StylusInputAdapter
import com.example.einkdemo.rendering.PageBackgroundRenderer
import com.example.einkdemo.rendering.PageRasterCache
import com.example.einkdemo.rendering.PageViewport
import com.example.einkdemo.rendering.StrokeRenderer
import java.util.UUID

/**
 * The critical pen path: input -> stroke engine -> region-based rendering.
 *
 * Runs entirely on the UI thread with no I/O, recognition, database or network work.
 * Committed ink lives in a [PageRasterCache]; the live stroke is drawn on top of it each frame
 * (or by the front-buffered overlay). Only finished gestures are reported to the ViewModel.
 *
 * Erasing is applied locally first for immediate feedback and reported to the ViewModel; the
 * ViewModel's resulting stroke list is reconciled via [bind] (an id-based diff), so the canvas
 * and the persisted model can never drift apart.
 */
class InkController(
    private val host: Host,
    private val perf: PerformanceMonitor,
    private val eink: EinkDisplayAdapter,
    density: Float,
) : StylusInputAdapter.Callback {

    interface Host : EinkSurface {
        fun invalidateCanvas()
        /** Non-null when a front-buffered overlay draws the live stroke from LiveSegments. */
        val frontBuffer: FrontBufferSink?
        /** Non-null when a MotionEvent-driven renderer (Jetpack Ink) draws the live stroke. */
        val motionEventInk: MotionEventInkSink?
    }

    /** Live renderer fed with raw MotionEvents (Jetpack Ink). */
    interface MotionEventInkSink {
        val isReady: Boolean
        fun begin(event: MotionEvent, pointerId: Int, color: Int, widthPx: Float, pressure: Boolean, highlighter: Boolean)
        fun move(event: MotionEvent, pointerId: Int)
        fun end(event: MotionEvent, pointerId: Int)
        fun cancel()
    }

    /** True when something other than this controller's onDraw renders the live stroke. */
    private val liveInkExternal: Boolean get() = host.frontBuffer != null || host.motionEventInk != null
    private var motionInkActive = false

    interface FrontBufferSink {
        /** False until the low-latency renderer is attached and valid (or if it failed). */
        val isReady: Boolean
        /** Queues a segment; nothing is drawn until [flush]. */
        fun renderSegment(segment: LiveSegment)
        /** End of an input batch: draw everything queued as one front-buffer frame. */
        fun flush()
        /** Predicted tail ahead of the pen (null = remove it); drawn with the next [flush]. */
        fun setPrediction(prediction: LivePrediction?)
        /** Committed ink is now in the main view: clear the overlay once it has been drawn. */
        fun clearAfterCommit()
        fun cancelLive()
        /** Pen approaching: wake the render pipeline before the first ink. */
        fun warmUp()
    }

    var listener: InkCanvasListener? = null
    val input = StylusInputAdapter(this, perf, density)
    val viewport = PageViewport()

    init {
        CpuBoost.init(host.view.context)
        perf.log("CPU boost hints: ${if (CpuBoost.isAvailable) "on" else "unavailable"}")
    }

    private val renderer = StrokeRenderer()
    private val cache = PageRasterCache(renderer, PageBackgroundRenderer())
    private val marginPx = 12f * density

    // Document state as last reconciled with the ViewModel.
    private var strokes: List<Stroke> = emptyList()
    private var pageKey: String? = null
    private var background = PageBackground.BLANK
    private var settings = EditorSettings()
    private var selectedIds: Set<String> = emptySet()
    private var selectionBounds: Bounds? = null

    // Active gesture.
    private enum class Mode { NONE, DRAW, ERASE, LASSO }
    private var mode = Mode.NONE
    private var builder: StrokeBuilder? = null
    private var eraserX = 0f
    private var eraserY = 0f
    private val erasedThisGesture = HashSet<String>()
    private var lassoX = FloatArray(256)
    private var lassoY = FloatArray(256)
    private var lassoCount = 0

    // Predicted pen positions (page coords) drawn ahead of the live stroke; never committed.
    private val predX = FloatArray(8)
    private val predY = FloatArray(8)
    private var predCount = 0
    // View coords of the newest pen sample and of where the drawn live stroke currently ends.
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var lastRawT = 0L
    private var lastLiveEndX = 0f
    private var lastLiveEndY = 0f
    private val predictionPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    /**
     * Writing session (front-buffered modes): finished strokes stay on the live-ink layer while the
     * student keeps writing; the canvas view is redrawn and the layer cleared only after a pause.
     * Redrawing per stroke (as before) made two extra E-Ink updates between strokes that competed
     * with the next stroke's ink. Non-null = committed ink not yet shown by the canvas view.
     */
    private var sessionDirty: Rect? = null
    private val sessionSyncRunnable = Runnable { endWritingSession("pen idle") }

    private val segBuf = FloatArray(StrokeRenderer.SEGMENT_FIELDS)
    private val lassoPath = Path()
    private val overlayPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    // ---------------------------------------------------------------- binding

    fun onSizeChanged(width: Int, height: Int) {
        viewport.layout(width, height, marginPx)
        cache.resize(width, height)
        val s = viewport.scale
        overlayPaint.strokeWidth = 1.5f / s
        overlayPaint.pathEffect = DashPathEffect(floatArrayOf(8f / s, 6f / s), 0f)
        if (pageKey != null) {
            rebuildAll("layout ${width}x$height")
            eink.requestFullRefresh(host, "layout changed")
        }
    }

    /** Reconciles the canvas with ViewModel state. Cheap when nothing changed. */
    fun bind(
        pageKey: String,
        background: PageBackground,
        strokes: List<Stroke>,
        selectedIds: Set<String>,
        settings: EditorSettings,
    ) {
        this.settings = settings
        input.fingerDrawingEnabled = settings.fingerDrawingEnabled
        input.predictionHorizonMs = if (settings.motionPrediction) settings.predictionMs else 0
        eink.autoFullRefreshEvery = settings.autoFullRefreshEvery
        FrontBufferDamage.enabled = settings.smallDamage
        val antiAlias = !settings.fastInk
        if (renderer.antiAlias != antiAlias) {
            renderer.antiAlias = antiAlias
            predictionPaint.isAntiAlias = antiAlias
            if (pageKey == this.pageKey && this.pageKey != null) {
                rebuildAll("ink style changed")
                eink.requestFullRefresh(host, "ink style changed")
            }
        }

        if (pageKey != this.pageKey || background != this.background) {
            if (input.isStrokeActive) input.cancel("page changed")
            this.pageKey = pageKey
            this.background = background
            this.strokes = strokes
            rebuildAll("page opened")
            eink.requestFullRefresh(host, "page opened")
        } else if (strokes !== this.strokes) {
            applyDiff(strokes, "model update")
        }
        if (selectedIds != this.selectedIds) setSelection(selectedIds)
    }

    private fun setSelection(ids: Set<String>) {
        selectedIds = ids
        selectionBounds = if (ids.isEmpty()) null
        else Bounds.unionOf(strokes.filter { it.id in ids }.map { it.bounds }).takeIf { !it.isEmpty }
        host.invalidateCanvas()
    }

    private fun rebuildAll(reason: String) {
        endWritingSession(reason)
        if (viewport.viewWidth == 0) return
        val ms = cache.redrawAll(viewport, background, strokes)
        perf.onCacheRebuilt(ms, reason)
        host.invalidateCanvas()
    }

    /** Id-based diff between what is rasterised and [newList]; redraws only what changed. */
    private fun applyDiff(newList: List<Stroke>, reason: String) {
        val old = strokes
        val common = minOf(old.size, newList.size)
        var prefix = 0
        while (prefix < common && old[prefix] == newList[prefix]) prefix++

        if (prefix == old.size && newList.size == old.size) {
            // Nothing changed (e.g. the ViewModel echoing a stroke the canvas already drew).
            // No redraw: it would be an extra E-Ink update in the middle of writing.
            strokes = newList
            return
        }
        // A real document change must be visible in the canvas, not hidden under the live layer.
        endWritingSession(reason)
        strokes = newList
        if (prefix == old.size) {
            // Pure append (e.g. redo of a stroke): draw just the new strokes.
            var dirty: Rect? = null
            for (i in prefix until newList.size) {
                val r = cache.appendStroke(viewport, newList[i])
                dirty = dirty?.apply { union(r) } ?: Rect(r)
            }
            dirty?.let { eink.onRegionUpdated(host, it, "$reason: +${newList.size - prefix}") }
        } else {
            val oldIds = old.mapTo(HashSet(old.size)) { it.id }
            val newIds = newList.mapTo(HashSet(newList.size)) { it.id }
            var region = Bounds.EMPTY
            var changed = 0
            for (s in old) if (s.id !in newIds) { region = region.union(s.bounds); changed++ }
            for (s in newList) if (s.id !in oldIds) { region = region.union(s.bounds); changed++ }
            if (changed == 0) {
                // Same strokes, different order: re-render everything they cover.
                for (i in prefix until newList.size) region = region.union(newList[i].bounds)
            }
            val pageArea = PageSpec.WIDTH * PageSpec.HEIGHT
            if (region.area > LARGE_CHANGE_FRACTION * pageArea) {
                rebuildAll("$reason: large change")
                eink.requestFullRefresh(host, "$reason: $changed strokes changed")
            } else if (!region.isEmpty) {
                val dirty = cache.redrawRegion(viewport, background, strokes, region)
                eink.onRegionUpdated(host, dirty, "$reason: $changed changed")
            }
        }
        if (selectedIds.isNotEmpty()) setSelection(selectedIds.filterTo(HashSet()) { id -> newList.any { it.id == id } })
        host.invalidateCanvas()
    }

    // ---------------------------------------------------------------- input callbacks

    override fun onStrokeBegin(sample: StylusInputAdapter.InputSample, eraserRequested: Boolean, toolType: Int) {
        if (pageKey == null || viewport.viewWidth == 0) return
        lastRawX = sample.x
        lastRawY = sample.y
        lastRawT = sample.uptimeMs
        val px = viewport.toPageX(sample.x)
        val py = viewport.toPageY(sample.y)
        mode = when {
            eraserRequested || settings.tool == EditorTool.ERASER -> Mode.ERASE
            settings.tool == EditorTool.LASSO -> Mode.LASSO
            else -> Mode.DRAW
        }
        if (mode == Mode.DRAW) {
            // Keep writing on the live layer: postpone the session sync.
            host.view.removeCallbacks(sessionSyncRunnable)
        } else {
            endWritingSession("tool ${mode.name.lowercase()}")
        }
        CpuBoost.boost()
        eink.onPenDown(host)
        perf.onStrokeStarted(
            tool = if (mode == Mode.ERASE) "eraser" else settings.tool.name.lowercase(),
            mode = PerformanceMonitor.toolName(toolType),
        )
        when (mode) {
            Mode.DRAW -> {
                val brush = settings.tool.brush ?: BrushType.PEN
                val b = StrokeBuilder(
                    brush = brush,
                    color = StrokeStyle.defaultColor(brush),
                    baseWidth = settings.widthFor(brush),
                    usesPressure = settings.pressureEnabled && StylusInputAdapter.isStylus(toolType),
                    startUptimeMs = sample.uptimeMs,
                    createdAtEpochMs = System.currentTimeMillis(),
                )
                b.add(px, py, sample.pressure, sample.tilt, sample.orientation, sample.uptimeMs)
                builder = b
                emitLiveSegment(b, 0, sample.uptimeMs)
            }
            Mode.ERASE -> {
                erasedThisGesture.clear()
                eraserX = px
                eraserY = py
                listener?.onEraseStarted()
                eraseTo(px, py)
            }
            Mode.LASSO -> {
                lassoCount = 0
                addLassoPoint(px, py)
                if (selectedIds.isNotEmpty()) {
                    setSelection(emptySet())
                    listener?.onSelectionChanged(emptySet())
                }
            }
            Mode.NONE -> Unit
        }
    }

    override fun onStrokeSample(sample: StylusInputAdapter.InputSample) {
        lastRawX = sample.x
        lastRawY = sample.y
        lastRawT = sample.uptimeMs
        val px = viewport.toPageX(sample.x)
        val py = viewport.toPageY(sample.y)
        when (mode) {
            Mode.DRAW -> {
                val b = builder ?: return
                if (b.add(px, py, sample.pressure, sample.tilt, sample.orientation, sample.uptimeMs)) {
                    emitLiveSegment(b, b.size - 1, sample.uptimeMs)
                }
            }
            Mode.ERASE -> eraseTo(px, py)
            Mode.LASSO -> addLassoPoint(px, py)
            Mode.NONE -> Unit
        }
    }

    override fun onPrediction(xs: FloatArray, ys: FloatArray, count: Int) {
        host.frontBuffer?.let { fb ->
            fb.setPrediction(livePrediction(xs, ys, count))
            return
        }
        if (mode != Mode.DRAW || host.motionEventInk != null) {
            predCount = 0
            return
        }
        for (i in 0 until count) {
            predX[i] = viewport.toPageX(xs[i])
            predY[i] = viewport.toPageY(ys[i])
        }
        predCount = count
    }

    /**
     * The front-buffer tail: from where the drawn stroke ends (the smoothed curve stops halfway to
     * the newest sample), through the newest sample, to the predicted points. Same colour and the
     * current width, so it reads as the stroke itself.
     */
    private fun livePrediction(xs: FloatArray, ys: FloatArray, count: Int): LivePrediction? {
        val b = builder
        if (count == 0 || mode != Mode.DRAW || b == null || b.size == 0 || b.brush == BrushType.HIGHLIGHTER) return null
        val px = FloatArray(count + 2)
        val py = FloatArray(count + 2)
        px[0] = lastLiveEndX; py[0] = lastLiveEndY
        px[1] = lastRawX; py[1] = lastRawY
        for (i in 0 until count) {
            px[i + 2] = xs[i]
            py[i + 2] = ys[i]
        }
        return LivePrediction(px, py, b.width(b.size - 1) * viewport.scale, b.color, renderer.antiAlias)
    }

    override fun onPenNear() {
        if (pageKey == null) return
        CpuBoost.boost()
        host.frontBuffer?.warmUp()
    }

    override fun onRawEvent(event: MotionEvent, pointerId: Int, phase: StylusInputAdapter.RawPhase) {
        val sink = host.motionEventInk ?: return
        when (phase) {
            StylusInputAdapter.RawPhase.DOWN -> {
                val b = builder
                if (mode != Mode.DRAW || b == null) return
                sink.begin(
                    event, pointerId,
                    color = b.color,
                    widthPx = b.baseWidth * viewport.scale,
                    pressure = b.usesPressure,
                    highlighter = b.brush == BrushType.HIGHLIGHTER,
                )
                motionInkActive = true
            }
            StylusInputAdapter.RawPhase.MOVE -> if (motionInkActive) sink.move(event, pointerId)
            StylusInputAdapter.RawPhase.UP -> if (motionInkActive) {
                motionInkActive = false
                sink.end(event, pointerId)
            }
        }
    }

    override fun onBatchProcessed(eventUptimeMs: Long) {
        // Runs after pen-up too (mode is NONE by then) so the stroke's last segment is drawn.
        host.frontBuffer?.flush()
        if (mode == Mode.NONE) return
        // Front-buffered strokes are measured on the render thread instead.
        if (mode == Mode.DRAW && liveInkExternal) return
        perf.markInputPending(eventUptimeMs)
        host.invalidateCanvas()
    }

    override fun onStrokeEnd() {
        when (mode) {
            Mode.DRAW -> commitStroke()
            Mode.ERASE -> {
                perf.onStrokeFinished(erasedThisGesture.size)
                listener?.onEraseFinished()
            }
            Mode.LASSO -> {
                val ids = LassoSelector.select(strokes, lassoX, lassoY, lassoCount)
                lassoCount = 0
                perf.onStrokeFinished(0)
                setSelection(ids)
                listener?.onSelectionChanged(ids)
            }
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        predCount = 0
        eink.onPenUp(host)
        // During a writing session the live layer already shows the ink; redraw at session end.
        if (sessionDirty == null) host.invalidateCanvas()
    }

    override fun onStrokeCancel(reason: String) {
        when (mode) {
            // The live stroke was never rasterised, so dropping it leaves no marks.
            Mode.DRAW -> {
                builder = null
                // Cancelling wipes the whole live layer, so earlier session strokes go to the canvas first.
                endWritingSession("stroke cancelled")
                host.frontBuffer?.cancelLive()
                if (motionInkActive) host.motionEventInk?.cancel()
                motionInkActive = false
            }
            Mode.ERASE -> listener?.onEraseFinished()
            Mode.LASSO -> lassoCount = 0
            Mode.NONE -> Unit
        }
        mode = Mode.NONE
        predCount = 0
        perf.onStrokeCancelled(reason)
        eink.onPenUp(host)
        host.invalidateCanvas()
    }

    private fun commitStroke() {
        val b = builder ?: return
        builder = null
        if (b.finish()) emitLiveSegment(b, b.size - 1, lastRawT)
        if (b.size == 0) return
        emitLiveTail(b)
        val stroke = b.build(UUID.randomUUID().toString())
        strokes = strokes + stroke
        val dirty = cache.appendStroke(viewport, stroke)
        val fb = host.frontBuffer
        if (fb != null && stroke.brush != BrushType.HIGHLIGHTER) {
            // Live layer keeps showing it; the canvas catches up when the pen pauses.
            sessionDirty = sessionDirty?.apply { union(dirty) } ?: Rect(dirty)
            host.view.removeCallbacks(sessionSyncRunnable)
            host.view.postDelayed(sessionSyncRunnable, SESSION_IDLE_MS)
        } else {
            // The live highlighter is an opaque stand-in colour: show the real one right away.
            endWritingSession("highlighter")
            fb?.clearAfterCommit()
            eink.onRegionUpdated(host, dirty, "stroke")
        }
        perf.onStrokeFinished(stroke.pointCount)
        listener?.onStrokeCompleted(stroke)
    }

    /**
     * Shows all session strokes through the canvas view and clears the live layer once that has
     * been drawn. Called after a pen pause and before anything that changes or flashes the canvas.
     */
    fun endWritingSession(reason: String) {
        host.view.removeCallbacks(sessionSyncRunnable)
        val dirty = sessionDirty ?: return
        sessionDirty = null
        host.frontBuffer?.clearAfterCommit()
        eink.onRegionUpdated(host, dirty, "strokes ($reason)")
        host.invalidateCanvas()
    }

    private fun eraseTo(px: Float, py: Float) {
        val hits = StrokeHitTester.strokesHit(
            strokes, eraserX, eraserY, px, py, settings.eraserRadius, erasedThisGesture
        )
        eraserX = px
        eraserY = py
        if (hits.isEmpty()) return
        erasedThisGesture.addAll(hits)
        val hitSet = hits.toHashSet()
        applyDiff(strokes.filterNot { it.id in hitSet }, "erase")
        listener?.onEraseHits(hits)
    }

    private fun addLassoPoint(px: Float, py: Float) {
        if (lassoCount == lassoX.size) {
            lassoX = lassoX.copyOf(lassoCount * 2)
            lassoY = lassoY.copyOf(lassoCount * 2)
        }
        lassoX[lassoCount] = px
        lassoY[lassoCount] = py
        lassoCount++
    }

    private fun emitLiveSegment(b: StrokeBuilder, index: Int, uptimeMs: Long) {
        val sink = host.frontBuffer ?: return
        val color = if (b.brush == BrushType.HIGHLIGHTER) LIVE_HIGHLIGHTER_COLOR else b.color
        val s = viewport.scale
        if (index == 0) {
            val x = viewport.toViewX(b.x(0))
            val y = viewport.toViewY(b.y(0))
            sink.renderSegment(LiveSegment(x, y, x, y, x, y, b.width(0) * s, color, true, uptimeMs, renderer.antiAlias))
            lastLiveEndX = x
            lastLiveEndY = y
            return
        }
        StrokeRenderer.segmentGeometry(b, index, segBuf)
        sink.renderSegment(
            LiveSegment(
                viewport.toViewX(segBuf[0]), viewport.toViewY(segBuf[1]),
                viewport.toViewX(segBuf[2]), viewport.toViewY(segBuf[3]),
                viewport.toViewX(segBuf[4]), viewport.toViewY(segBuf[5]),
                segBuf[6] * s, color, false, uptimeMs, renderer.antiAlias,
            )
        )
        lastLiveEndX = viewport.toViewX(segBuf[4])
        lastLiveEndY = viewport.toViewY(segBuf[5])
    }

    /**
     * Live segments end halfway to the newest point; at pen-up draw the last half on the live
     * layer too, since the canvas only takes over when the writing session ends.
     */
    private fun emitLiveTail(b: StrokeBuilder) {
        val sink = host.frontBuffer ?: return
        if (b.size < 2) return
        StrokeRenderer.tailGeometry(b, segBuf)
        val color = if (b.brush == BrushType.HIGHLIGHTER) LIVE_HIGHLIGHTER_COLOR else b.color
        sink.renderSegment(
            LiveSegment(
                viewport.toViewX(segBuf[0]), viewport.toViewY(segBuf[1]),
                viewport.toViewX(segBuf[2]), viewport.toViewY(segBuf[3]),
                viewport.toViewX(segBuf[4]), viewport.toViewY(segBuf[5]),
                segBuf[6] * viewport.scale, color, false, lastRawT, renderer.antiAlias,
            )
        )
    }

    // ---------------------------------------------------------------- drawing

    private fun drawPrediction(canvas: Canvas, b: StrokeBuilder) {
        if (predCount == 0 || b.size == 0 || b.brush == BrushType.HIGHLIGHTER) return
        val last = b.size - 1
        predictionPaint.color = b.color
        predictionPaint.strokeWidth = b.width(last)
        var px = b.x(last)
        var py = b.y(last)
        for (i in 0 until predCount) {
            canvas.drawLine(px, py, predX[i], predY[i], predictionPaint)
            px = predX[i]
            py = predY[i]
        }
    }

    fun draw(canvas: Canvas) {
        cache.bitmap?.let { canvas.drawBitmap(it, 0f, 0f, null) }
        canvas.save()
        canvas.concat(viewport.pageToView)
        if (!liveInkExternal) builder?.let { b ->
            renderer.drawStroke(canvas, b)
            drawPrediction(canvas, b)
        }

        selectionBounds?.let { b ->
            val pad = 6f / viewport.scale
            canvas.drawRect(b.left - pad, b.top - pad, b.right + pad, b.bottom + pad, overlayPaint)
        }
        if (lassoCount > 1) {
            lassoPath.reset()
            lassoPath.moveTo(lassoX[0], lassoY[0])
            for (i in 1 until lassoCount) lassoPath.lineTo(lassoX[i], lassoY[i])
            canvas.drawPath(lassoPath, overlayPaint)
        }
        if (mode == Mode.ERASE) {
            canvas.drawCircle(eraserX, eraserY, settings.eraserRadius, overlayPaint)
        }
        canvas.restore()
    }

    private companion object {
        /** Above this share of the page, a region update becomes a full refresh. */
        const val LARGE_CHANGE_FRACTION = 0.5f
        /** Opaque stand-in for the translucent highlighter in the incremental front buffer. */
        const val LIVE_HIGHLIGHTER_COLOR = 0xFFC8C8C8.toInt()
        /**
         * Pen-up pause after which the canvas view takes over the session's strokes. Longer than
         * the pauses of slow writing, so the sync (a canvas redraw plus an erase frame on the live
         * layer) rarely lands on the start of the next stroke.
         */
        const val SESSION_IDLE_MS = 1500L
    }
}
