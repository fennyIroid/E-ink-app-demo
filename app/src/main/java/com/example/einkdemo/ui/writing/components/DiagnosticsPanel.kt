package com.example.einkdemo.ui.writing.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.einkdemo.data.preferences.EditorSettings
import com.example.einkdemo.diagnostics.PerfLogExporter
import com.example.einkdemo.diagnostics.PerfSnapshot
import com.example.einkdemo.diagnostics.PerformanceMonitor
import com.example.einkdemo.diagnostics.SystemSnapshot
import com.example.einkdemo.diagnostics.SystemStatsSampler
import com.example.einkdemo.eink.EinkDisplayAdapter
import com.example.einkdemo.input.InputCapabilities
import com.example.einkdemo.recognition.ModelStatus
import com.example.einkdemo.rendering.RenderMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.os.SystemClock
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Optional developer diagnostics: input events, rendering timings, display refresh activity,
 * system load, plus switches for the comparison tests. Polls twice per second only while open.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsPanel(
    perf: PerformanceMonitor,
    capabilities: InputCapabilities,
    eink: EinkDisplayAdapter,
    settings: EditorSettings,
    strokeCount: Int,
    modelStatus: ModelStatus,
    onRenderMode: (RenderMode) -> Unit,
    onFingerDrawing: (Boolean) -> Unit,
    onFastInk: (Boolean) -> Unit,
    onSmallDamage: (Boolean) -> Unit,
    onPredictionMs: (Int) -> Unit,
    onAutoRefreshEvery: (Int) -> Unit,
    onMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sampler = remember { SystemStatsSampler(context.applicationContext) }
    var snap by remember { mutableStateOf<PerfSnapshot?>(null) }
    var sys by remember { mutableStateOf<SystemSnapshot?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            // Frozen while the pen is writing or hovering: a refresh here costs main-thread time
            // in the middle of a stroke and an extra E-Ink update competing with the live ink.
            if (SystemClock.uptimeMillis() - perf.lastPenActivityUptimeMs < PAUSE_WHILE_WRITING_MS) {
                delay(250)
                continue
            }
            // Battery/heap sampling involves a binder call: keep it off the main thread.
            sys = withContext(Dispatchers.Default) { sampler.sample() }
            snap = perf.snapshot()
            delay(500)
        }
    }

    Column(
        modifier
            .width(380.dp)
            .fillMaxHeight()
            .background(Color.White)
            .border(2.dp, Color.Black)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val s = snap ?: return@Column
        val y = sys
        Header("Pen / input")
        Line("Stylus device", capabilities.stylusDeviceName ?: "NOT DETECTED")
        Line("Reports pressure / tilt", "${yn(capabilities.pressureSupported)} / ${yn(capabilities.tiltSupported)}")
        Line("Last tool", s.lastTool)
        Line("Last pressure / tilt", "%.3f / %.0f°".format(Locale.US, s.lastPressure, s.lastTiltDeg))
        Line("Pressure seen", "%.3f – %.3f".format(Locale.US, s.minPressure, s.maxPressure))
        Line("Distinct pressure levels", s.distinctPressureLevels.toString())
        Line("Buttons (last)", "0x%x".format(s.lastButtonState))
        Line("HW eraser / side button seen", "${yn(s.eraserToolSeen)} / ${yn(s.stylusButtonSeen)}")
        Line("Events / samples", "${s.touchEvents} / ${s.samples}")
        Line("Historical samples", "${s.historicalSamples} (${pct(s.historicalSamples, s.samples)})")
        Line("Hover events", s.hoverEvents.toString())
        Line("Rejected pointers (palm/finger)", s.rejectedPointers.toString())
        Line("Cancelled strokes", s.cancelledStrokes.toString())
        s.lastCancelReason?.let { Line("Last cancel", it) }

        Header("Rendering")
        Line("Mode", s.renderMode)
        Line("Input→draw avg / p95 / max", "%.1f / %.1f / %.1f ms".format(Locale.US, s.latencyAvgMs, s.latencyP95Ms, s.latencyMaxMs))
        Line("onDraw avg / max", "%.2f / %.2f ms".format(Locale.US, s.drawAvgMs, s.drawMaxMs))
        Line("Full page re-render avg", "%.1f ms".format(Locale.US, s.cacheRebuildAvgMs))
        Line("Strokes on page", strokeCount.toString())
        Text("App-side timing only; panel latency needs a high-speed camera.", fontSize = 11.sp)

        Header("E-Ink display")
        Line("Adapter", s.einkAdapter)
        Line("Display mode", s.displayMode)
        Line("Partial / full refreshes", "${s.partialRefreshes} / ${s.fullRefreshes}")
        Line("Last", s.lastRefresh)
        Line("Auto full refresh every", if (settings.autoFullRefreshEvery == 0) "off" else "${settings.autoFullRefreshEvery} updates")
        Text(eink.capabilities.notes, fontSize = 11.sp)

        Header("System")
        if (y != null) {
            Line("CPU (process)", "%.1f %%".format(Locale.US, y.cpuPercent))
            Line("Java heap", "%.1f / %.0f MB".format(Locale.US, y.javaHeapMb, y.javaHeapMaxMb))
            Line("Native heap", "%.1f MB".format(Locale.US, y.nativeHeapMb))
            Line("Battery / temp", "%d%% / %.1f °C".format(Locale.US, y.batteryPercent, y.batteryTempC))
        }
        Line("Recognition model", modelLabel(modelStatus))

        Header("Test controls")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RenderMode.entries.forEach { m ->
                val label = when (m) {
                    RenderMode.STANDARD -> "Standard"
                    RenderMode.FRONT_BUFFERED -> "Canvas FB"
                    RenderMode.GL_FRONT_BUFFERED -> "OpenGL FB"
                    RenderMode.JETPACK_INK -> "Jetpack Ink"
                }
                EinkButton(label, { onRenderMode(m) }, selected = settings.renderMode == m)
            }
            EinkButton(
                if (settings.fingerDrawingEnabled) "Finger ink: On" else "Finger ink: Off",
                { onFingerDrawing(!settings.fingerDrawingEnabled) },
                selected = settings.fingerDrawingEnabled,
            )
            EinkButton(
                if (settings.fastInk) "Fast ink: On" else "Fast ink: Off",
                { onFastInk(!settings.fastInk) },
                selected = settings.fastInk,
            )
            EinkButton(
                if (settings.smallDamage) "Small damage: On" else "Small damage: Off",
                { onSmallDamage(!settings.smallDamage) },
                selected = settings.smallDamage,
            )
            EinkButton(
                if (settings.motionPrediction) "Predict: ${settings.predictionMs} ms" else "Predict: Off",
                {
                    // Cycle Off -> 16 -> 24 -> 32 -> 48 -> Off.
                    val steps = listOf(16, 24, 32, 48)
                    val cur = if (settings.motionPrediction) settings.predictionMs else 0
                    onPredictionMs(steps.firstOrNull { it > cur } ?: 0)
                },
                selected = settings.motionPrediction,
            )
            EinkButton("Auto −", { onAutoRefreshEvery((settings.autoFullRefreshEvery - 10).coerceAtLeast(0)) })
            EinkButton("Auto +", { onAutoRefreshEvery(settings.autoFullRefreshEvery + 10) })
            EinkButton("Export log", {
                val system = y ?: sampler.sample()
                scope.launch {
                    val file = runCatching { PerfLogExporter.export(context, perf, capabilities, system) }
                    onMessage(file.fold({ "Log written: ${it.absolutePath}" }, { "Export failed: ${it.message}" }))
                }
            })
            EinkButton("Reset", { perf.reset() })
        }

        Header("Event log")
        s.eventLog.asReversed().take(40).forEach {
            Text(it, fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 13.sp)
        }
    }
}

@Composable
private fun Header(text: String) {
    HorizontalDivider(color = Color.Black, modifier = Modifier.padding(top = 6.dp))
    Text(text, fontWeight = FontWeight.Bold, fontSize = 15.sp)
}

@Composable
private fun Line(label: String, value: String) {
    Text("$label: $value", fontSize = 13.sp, lineHeight = 16.sp)
}

private fun yn(b: Boolean) = if (b) "yes" else "no"
private fun pct(part: Long, total: Long) = if (total == 0L) "0%" else "${part * 100 / total}%"
private fun modelLabel(s: ModelStatus) = when (s) {
    ModelStatus.Unknown -> "checking…"
    ModelStatus.NotDownloaded -> "not downloaded"
    ModelStatus.Downloading -> "downloading…"
    ModelStatus.Ready -> "on device (offline OK)"
    is ModelStatus.Unavailable -> "unavailable: ${s.reason}"
}

/** Diagnostics stay frozen until the pen has been idle (not writing or hovering) this long. */
private const val PAUSE_WHILE_WRITING_MS = 1500L
