package com.example.einkdemo.diagnostics

import android.content.Context
import android.os.Build
import com.example.einkdemo.input.InputCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes performance logs as CSV to the app's external files dir so QA can collect them with
 * `adb pull /sdcard/Android/data/<package>/files/perf-logs/`.
 */
object PerfLogExporter {

    /** Call on the main thread (reads the monitor), writes on IO. @return the written file. */
    suspend fun export(
        context: Context,
        monitor: PerformanceMonitor,
        capabilities: InputCapabilities,
        system: SystemSnapshot,
    ): File {
        val summary = monitor.snapshot()
        val strokes = monitor.strokeRecords()
        val refreshes = monitor.refreshRecords()
        return withContext(Dispatchers.IO) {
            val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "perf-logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "perf-$stamp.csv")
            file.bufferedWriter().use { w ->
                w.appendLine("# device,${Build.MANUFACTURER} ${Build.MODEL},android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}),build ${Build.DISPLAY}")
                w.appendLine("# stylus,${capabilities.stylusDeviceName ?: "none"},pressure=${capabilities.pressureSupported},tilt=${capabilities.tiltSupported}")
                w.appendLine("# render_mode,${summary.renderMode},eink_adapter,${summary.einkAdapter},display_mode,${summary.displayMode}")
                w.appendLine("# latency_ms(app input->draw) avg,%.2f,p95,%.2f,max,%.2f".format(Locale.US, summary.latencyAvgMs, summary.latencyP95Ms, summary.latencyMaxMs))
                w.appendLine("# draw_ms avg,%.2f,max,%.2f".format(Locale.US, summary.drawAvgMs, summary.drawMaxMs))
                w.appendLine("# pressure min,%.4f,max,%.4f,distinct_levels,%d".format(Locale.US, summary.minPressure, summary.maxPressure, summary.distinctPressureLevels))
                w.appendLine("# refresh partial,${summary.partialRefreshes},full,${summary.fullRefreshes}")
                w.appendLine("# system cpu%%,%.1f,java_heap_mb,%.1f,native_heap_mb,%.1f,battery%%,%d,battery_temp_c,%.1f".format(Locale.US, system.cpuPercent, system.javaHeapMb, system.nativeHeapMb, system.batteryPercent, system.batteryTempC))
                w.appendLine("# NOTE: latency is app-side (input event -> frame drawn). Panel latency must be measured with a high-speed camera.")
                w.appendLine()
                w.appendLine("section,started_at,tool,input_mode,render_mode,display_mode,points,samples,events,duration_ms,avg_batch,avg_latency_ms,max_latency_ms,min_pressure,max_pressure,cancelled")
                strokes.forEach { r ->
                    w.appendLine(
                        "stroke,%d,%s,%s,%s,%s,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.4f,%.4f,%b".format(
                            Locale.US, r.startedAt, r.tool, r.inputMode, r.renderMode, r.displayMode,
                            r.points, r.samples, r.events, r.durationMs, r.avgBatch,
                            r.avgLatencyMs, r.maxLatencyMs, r.minPressure, r.maxPressure, r.cancelled,
                        )
                    )
                }
                w.appendLine()
                w.appendLine("section,at,kind,region,reason,display_mode")
                refreshes.forEach { r ->
                    w.appendLine("refresh,${r.at},${r.kind},\"${r.region}\",\"${r.reason}\",${r.displayMode}")
                }
            }
            file
        }
    }
}
