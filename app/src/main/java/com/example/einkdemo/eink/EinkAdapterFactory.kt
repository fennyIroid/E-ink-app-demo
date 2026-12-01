package com.example.einkdemo.eink

import com.example.einkdemo.diagnostics.PerformanceMonitor

/**
 * Chooses the E-Ink adapter for the running device.
 *
 * VENDOR INTEGRATION POINT: when the hardware vendor delivers its documented E-Ink SDK
 * (refresh modes, fast-writing / handwriting acceleration), add a `VendorEinkDisplayAdapter`
 * implementing [EinkDisplayAdapter] that maps:
 *   - setDisplayMode(WRITING/READING) -> SDK waveform/display mode
 *   - onPenDown / onPenUp              -> SDK fast-writing enter/exit (if provided)
 *   - onRegionUpdated(rect)            -> SDK partial refresh of rect
 *   - requestFullRefresh               -> SDK full (GC16) refresh
 * and return it here when the SDK reports it is available. Nothing else in the app changes.
 *
 * The device exposes proprietary services (e.g. EinkMessageHandler, com.viwoods.refresh.service);
 * these are intentionally NOT used because they are undocumented Viwoods interfaces.
 */
object EinkAdapterFactory {
    fun create(perf: PerformanceMonitor): EinkDisplayAdapter = GenericEinkDisplayAdapter(perf)
}
