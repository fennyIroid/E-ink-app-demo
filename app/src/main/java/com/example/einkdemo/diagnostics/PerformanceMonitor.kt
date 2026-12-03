package com.example.einkdemo.diagnostics

import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import com.example.einkdemo.ui.writing.canvas.LiveSegment
import java.text.SimpleDateFormat
import java.util.BitSet
import java.util.Date
import java.util.Locale

/**
 * Collects input, rendering and display-refresh metrics for the POC's developer diagnostics
 * and performance logging (spec section 8 item 14, section 9).
 *
 * Main-thread only: every writer (input, onDraw, refresh adapter) and reader (diagnostics UI
 * poll) runs on the UI thread, so no locking is needed and the pen path stays cheap.
 * Render-thread timings from the front-buffered renderer are posted to the main thread first.
 */
class PerformanceMonitor {

    // ---- input ----
    var touchEvents = 0L; private set
    var moveEvents = 0L; private set
    var samples = 0L; private set
    var historicalSamples = 0L; private set
    var hoverEvents = 0L; private set
    var rejectedPointers = 0L; private set
    var cancelledStrokes = 0L; private set
    var completedStrokes = 0L; private set
    var lastToolType = -1; private set
    var lastPressure = 0f; private set
    var lastTiltRad = 0f; private set
    var lastButtonState = 0; private set
    var lastCancelReason: String? = null; private set
    /** Last pen/touch sample or hover (uptime ms). The diagnostics UI pauses while this is recent. */
    var lastPenActivityUptimeMs = 0L; private set
    var eraserToolSeen = false; private set
    var stylusButtonSeen = false; private set
    private var minPressure = Float.MAX_VALUE
    private var maxPressure = 0f
    private val pressureBuckets = BitSet(PRESSURE_BUCKETS + 1)

    // ---- rendering ----
    private val inputToDrawMs = FloatRing(300)
    private val drawTimeMs = FloatRing(300)
    private val cacheRebuildMs = FloatRing(60)
    private var pendingInputUptime = -1L
    var renderModeLabel = "-"

    // ---- display refresh ----
    var partialRefreshes = 0L; private set
    var fullRefreshes = 0L; private set
    var lastRefresh: String = "-"; private set
    var displayMode: String = "-"
    var einkAdapterName: String = "-"

    // ---- per-stroke log for CSV export ----
    private val strokeRecords = ArrayDeque<StrokePerfRecord>()
    private val refreshRecords = ArrayDeque<RefreshRecord>()
    private val eventLog = ArrayDeque<String>()
    private var cur: StrokeAccumulator? = null
    /** Latency samples since the last pen-up, written to logcat (tag EInkPerf) off the pen path. */
    private val latSinceFlush = ArrayList<Float>(256)
    private val tipSinceFlush = ArrayList<Float>(256)
    private var worstTip = 0L
    private var worstTipDetail = ""

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    // ------------------------------------------------------------------ input
    fun onPointerDown(toolType: Int, pressure: Float, buttonState: Int, x: Float, y: Float, accepted: Boolean) {
        lastPenActivityUptimeMs = SystemClock.uptimeMillis()
        touchEvents++
        lastToolType = toolType
        lastButtonState = buttonState
        if (toolType == MotionEvent.TOOL_TYPE_ERASER) eraserToolSeen = true
        if (buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY) != 0) {
            stylusButtonSeen = true
        }
        if (!accepted) rejectedPointers++
        log(
            "DOWN ${toolName(toolType)} p=%.3f btn=0x%x (%.0f,%.0f)%s".format(
                Locale.US, pressure, buttonState, x, y, if (accepted) "" else " REJECTED"
            )
        )
    }

    fun onStrokeStarted(tool: String, mode: String) {
        cur = StrokeAccumulator(tool, mode, SystemClock.uptimeMillis())
    }

    fun onSample(pressure: Float, tiltRad: Float, historical: Boolean) {
        samples++
        if (historical) historicalSamples++
        lastPressure = pressure
        lastTiltRad = tiltRad
        if (pressure < minPressure) minPressure = pressure
        if (pressure > maxPressure) maxPressure = pressure
        pressureBuckets.set((pressure.coerceIn(0f, 1f) * PRESSURE_BUCKETS).toInt())
        cur?.let {
            it.samples++
            if (pressure < it.minP) it.minP = pressure
            if (pressure > it.maxP) it.maxP = pressure
        }
    }

    fun onMoveEvent(batchSize: Int) {
        lastPenActivityUptimeMs = SystemClock.uptimeMillis()
        touchEvents++
        moveEvents++
        cur?.let { it.events++; it.batchTotal += batchSize }
    }

    fun onHover() {
        lastPenActivityUptimeMs = SystemClock.uptimeMillis()
        hoverEvents++
    }

    fun onStrokeFinished(points: Int) {
        completedStrokes++
        finishRecord(points, cancelled = false)
        log("UP points=$points")
    }

    fun onStrokeCancelled(reason: String) {
        cancelledStrokes++
        lastCancelReason = reason
        finishRecord(0, cancelled = true)
        log("CANCEL $reason")
    }

    private fun finishRecord(points: Int, cancelled: Boolean) {
        // One short line per stroke (full sample lists overflow logcat's 4 KB line limit).
        if (latSinceFlush.isNotEmpty() || tipSinceFlush.isNotEmpty()) {
            Log.i(PERF_TAG, "mode=$renderModeLabel samples=${latSinceFlush.size} sampleLat[${pctl(latSinceFlush)}] " +
                "tipFrames=${tipSinceFlush.size} tip[${pctl(tipSinceFlush)}] worstTip=${worstTip}ms ($worstTipDetail) " +
                "fbFrames=$frontBufferFrames fbSegs=$frontBufferSegments " +
                "damage=${if (damageFrames == 0) "full" else "${damagePixels / damageFrames}px/frame"}")
            damageFrames = 0
            damagePixels = 0
            latSinceFlush.clear()
            tipSinceFlush.clear()
            worstTip = 0
            worstTipDetail = ""
        }
        val a = cur ?: return
        cur = null
        strokeRecords.addLast(
            StrokePerfRecord(
                startedAt = System.currentTimeMillis(),
                tool = a.tool,
                inputMode = a.mode,
                renderMode = renderModeLabel,
                displayMode = displayMode,
                points = points,
                samples = a.samples,
                events = a.events,
                durationMs = SystemClock.uptimeMillis() - a.startUptime,
                avgBatch = if (a.events > 0) a.batchTotal.toFloat() / a.events else 0f,
                avgLatencyMs = if (a.latCount > 0) a.latSum / a.latCount else 0f,
                maxLatencyMs = a.latMax,
                minPressure = if (a.samples > 0) a.minP else 0f,
                maxPressure = a.maxP,
                cancelled = cancelled,
            )
        )
        while (strokeRecords.size > MAX_RECORDS) strokeRecords.removeFirst()
    }

    private fun pctl(values: List<Float>): String {
        if (values.isEmpty()) return "-"
        val v = values.sorted()
        fun at(p: Double) = v[((v.size - 1) * p).toInt()].toInt()
        return "p50=${at(0.5)} p90=${at(0.9)} p99=${at(0.99)} max=${v.last().toInt()}"
    }

    // ------------------------------------------------------------------ rendering
    /** Called once per processed input batch with the MotionEvent time (uptime ms). */
    fun markInputPending(eventUptimeMs: Long) {
        if (pendingInputUptime < 0) pendingInputUptime = eventUptimeMs
    }

    /** Called when a frame containing pending input has been drawn by the app. */
    fun onFrameDrawn(drawDurationMs: Float, drawnAtUptimeMs: Long = SystemClock.uptimeMillis()) {
        drawTimeMs.add(drawDurationMs)
        if (pendingInputUptime >= 0) {
            recordLatency((drawnAtUptimeMs - pendingInputUptime).toFloat())
            pendingInputUptime = -1
        }
    }

    /** Front-buffered path: one frame drew [segments]; latency per pen sample, measured on the render thread. */
    fun onFrontBufferBatch(
        segments: List<LiveSegment>,
        newestAddedAtMs: Long,
        submittedAtMs: Long,
        renderedAtUptimeMs: Long,
    ) {
        frontBufferFrames++
        if (segments.isEmpty()) return // prediction-only frame
        for (s in segments) recordLatency((renderedAtUptimeMs - s.eventUptimeMs).toFloat())
        // Pen-tip latency = newest sample of the frame; split into where the time went.
        val newest = segments.last()
        val tip = renderedAtUptimeMs - newest.eventUptimeMs
        val deliver = newestAddedAtMs - newest.eventUptimeMs
        val wait = submittedAtMs - newestAddedAtMs
        val render = renderedAtUptimeMs - submittedAtMs
        if (tipSinceFlush.size < 4096) tipSinceFlush.add(tip.toFloat())
        if (tip > worstTip) {
            worstTip = tip
            worstTipDetail = "deliver=$deliver wait=$wait render=$render segs=${segments.size}"
        }
        frontBufferSegments += segments.size
    }

    /** Damage-region pixels sent with front-buffer frames since the last pen-up (0 frames = damage off). */
    @Volatile private var damageFrames = 0
    @Volatile private var damagePixels = 0L

    fun onFrontBufferDamage(pixels: Int) {
        damageFrames++
        damagePixels += pixels
    }

    /** Latency of one live-ink frame for one event (Jetpack Ink). */
    fun onFrontBufferFrame(eventUptimeMs: Long, renderedAtUptimeMs: Long) {
        recordLatency((renderedAtUptimeMs - eventUptimeMs).toFloat())
    }

    /** Front-buffer frames and the segments they carried (segments/frame > 1 = merging is active). */
    var frontBufferFrames = 0L; private set
    var frontBufferSegments = 0L; private set

    private fun recordLatency(ms: Float) {
        inputToDrawMs.add(ms)
        if (latSinceFlush.size < 4096) latSinceFlush.add(ms)
        cur?.let {
            it.latSum += ms
            it.latCount++
            if (ms > it.latMax) it.latMax = ms
        }
    }

    fun onCacheRebuilt(ms: Float, reason: String) {
        cacheRebuildMs.add(ms)
        log("CACHE rebuild %.1fms (%s)".format(Locale.US, ms, reason))
    }

    // ------------------------------------------------------------------ display
    fun onPartialRefresh(region: String, reason: String) {
        partialRefreshes++
        lastRefresh = "PARTIAL $region ($reason)"
        addRefresh("PARTIAL", region, reason)
    }

    fun onFullRefresh(reason: String) {
        fullRefreshes++
        lastRefresh = "FULL ($reason)"
        addRefresh("FULL", "screen", reason)
        log("FULL refresh: $reason")
    }

    fun onDisplayModeChanged(mode: String, reason: String) {
        displayMode = mode
        log("MODE $mode ($reason)")
    }

    private fun addRefresh(kind: String, region: String, reason: String) {
        refreshRecords.addLast(RefreshRecord(System.currentTimeMillis(), kind, region, reason, displayMode))
        while (refreshRecords.size > MAX_RECORDS) refreshRecords.removeFirst()
    }

    // ------------------------------------------------------------------ log & snapshot
    fun log(message: String) {
        eventLog.addLast("${timeFmt.format(Date())}  $message")
        while (eventLog.size > MAX_LOG_LINES) eventLog.removeFirst()
    }

    fun reset() {
        touchEvents = 0; moveEvents = 0; samples = 0; historicalSamples = 0; hoverEvents = 0
        rejectedPointers = 0; cancelledStrokes = 0; completedStrokes = 0
        partialRefreshes = 0; fullRefreshes = 0
        minPressure = Float.MAX_VALUE; maxPressure = 0f; pressureBuckets.clear()
        inputToDrawMs.clear(); drawTimeMs.clear(); cacheRebuildMs.clear()
        strokeRecords.clear(); refreshRecords.clear(); eventLog.clear()
        log("Counters reset")
    }

    fun snapshot(): PerfSnapshot = PerfSnapshot(
        touchEvents = touchEvents,
        moveEvents = moveEvents,
        samples = samples,
        historicalSamples = historicalSamples,
        hoverEvents = hoverEvents,
        rejectedPointers = rejectedPointers,
        cancelledStrokes = cancelledStrokes,
        completedStrokes = completedStrokes,
        lastTool = toolName(lastToolType),
        lastPressure = lastPressure,
        lastTiltDeg = Math.toDegrees(lastTiltRad.toDouble()).toFloat(),
        lastButtonState = lastButtonState,
        lastCancelReason = lastCancelReason,
        eraserToolSeen = eraserToolSeen,
        stylusButtonSeen = stylusButtonSeen,
        minPressure = if (minPressure == Float.MAX_VALUE) 0f else minPressure,
        maxPressure = maxPressure,
        distinctPressureLevels = pressureBuckets.cardinality(),
        latencyAvgMs = inputToDrawMs.average(),
        latencyP95Ms = inputToDrawMs.percentile(0.95f),
        latencyMaxMs = inputToDrawMs.max(),
        drawAvgMs = drawTimeMs.average(),
        drawMaxMs = drawTimeMs.max(),
        cacheRebuildAvgMs = cacheRebuildMs.average(),
        renderMode = renderModeLabel,
        partialRefreshes = partialRefreshes,
        fullRefreshes = fullRefreshes,
        lastRefresh = lastRefresh,
        displayMode = displayMode,
        einkAdapter = einkAdapterName,
        eventLog = eventLog.toList(),
    )

    fun strokeRecords(): List<StrokePerfRecord> = strokeRecords.toList()
    fun refreshRecords(): List<RefreshRecord> = refreshRecords.toList()

    private class StrokeAccumulator(val tool: String, val mode: String, val startUptime: Long) {
        var samples = 0
        var events = 0
        var batchTotal = 0
        var latSum = 0f
        var latCount = 0
        var latMax = 0f
        var minP = Float.MAX_VALUE
        var maxP = 0f
    }

    companion object {
        /** Finer than the 4096 levels the digitizer reports, so distinct levels can be counted. */
        const val PRESSURE_BUCKETS = 8192
        private const val MAX_RECORDS = 5000
        private const val MAX_LOG_LINES = 80
        const val PERF_TAG = "EInkPerf"

        fun toolName(toolType: Int): String = when (toolType) {
            MotionEvent.TOOL_TYPE_STYLUS -> "stylus"
            MotionEvent.TOOL_TYPE_ERASER -> "eraser"
            MotionEvent.TOOL_TYPE_FINGER -> "finger"
            MotionEvent.TOOL_TYPE_MOUSE -> "mouse"
            -1 -> "-"
            else -> "unknown($toolType)"
        }
    }
}

/** Fixed-size ring buffer of float samples. */
class FloatRing(private val capacity: Int) {
    private val data = FloatArray(capacity)
    private var count = 0
    private var next = 0

    fun add(v: Float) {
        data[next] = v
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    fun clear() {
        count = 0; next = 0
    }

    fun average(): Float = if (count == 0) 0f else (0 until count).sumOf { data[it].toDouble() }.toFloat() / count
    fun max(): Float = if (count == 0) 0f else (0 until count).maxOf { data[it] }
    fun percentile(p: Float): Float {
        if (count == 0) return 0f
        val sorted = data.copyOf(count).also { it.sort() }
        return sorted[((count - 1) * p).toInt().coerceIn(0, count - 1)]
    }
}

data class PerfSnapshot(
    val touchEvents: Long,
    val moveEvents: Long,
    val samples: Long,
    val historicalSamples: Long,
    val hoverEvents: Long,
    val rejectedPointers: Long,
    val cancelledStrokes: Long,
    val completedStrokes: Long,
    val lastTool: String,
    val lastPressure: Float,
    val lastTiltDeg: Float,
    val lastButtonState: Int,
    val lastCancelReason: String?,
    val eraserToolSeen: Boolean,
    val stylusButtonSeen: Boolean,
    val minPressure: Float,
    val maxPressure: Float,
    val distinctPressureLevels: Int,
    val latencyAvgMs: Float,
    val latencyP95Ms: Float,
    val latencyMaxMs: Float,
    val drawAvgMs: Float,
    val drawMaxMs: Float,
    val cacheRebuildAvgMs: Float,
    val renderMode: String,
    val partialRefreshes: Long,
    val fullRefreshes: Long,
    val lastRefresh: String,
    val displayMode: String,
    val einkAdapter: String,
    val eventLog: List<String>,
)

data class StrokePerfRecord(
    val startedAt: Long,
    val tool: String,
    val inputMode: String,
    val renderMode: String,
    val displayMode: String,
    val points: Int,
    val samples: Int,
    val events: Int,
    val durationMs: Long,
    val avgBatch: Float,
    val avgLatencyMs: Float,
    val maxLatencyMs: Float,
    val minPressure: Float,
    val maxPressure: Float,
    val cancelled: Boolean,
)

data class RefreshRecord(
    val at: Long,
    val kind: String,
    val region: String,
    val reason: String,
    val displayMode: String,
)
