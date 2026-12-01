package com.example.einkdemo.eink

import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import com.example.einkdemo.diagnostics.PerformanceMonitor
import java.lang.ref.WeakReference

/**
 * Adapter that uses only public Android APIs.
 *
 * On the AiPaper Pro (ro.eink.type=SoftSolution) the system E-Ink pipeline converts ordinary
 * framebuffer updates into panel updates and only changed pixels are refreshed, so partial
 * refresh happens implicitly when the app invalidates small regions. A full refresh is forced
 * by briefly flashing the canvas black then white, which makes the pipeline drive a full
 * waveform over the whole area and clears ghosting. No proprietary/undocumented interface is
 * used (development rule 2).
 */
class GenericEinkDisplayAdapter(
    private val perf: PerformanceMonitor,
) : EinkDisplayAdapter {

    override val name = "Generic Android (no vendor SDK)"
    override val capabilities = EinkCapabilities(
        vendorSdk = false,
        partialRefresh = true,
        fullRefresh = true,
        displayModes = false,
        fastWritingMode = false,
        notes = "Partial = implicit via region invalidation; Full = black/white flash. " +
            "Display modes and fast-writing need the vendor E-Ink SDK.",
    )

    override var displayMode = EinkDisplayMode.WRITING
        private set

    override var autoFullRefreshEvery: Int = 40

    private val handler = Handler(Looper.getMainLooper())
    private var partialsSinceFull = 0
    private var penDown = false
    private var autoTarget: WeakReference<EinkSurface>? = null
    private var flashing = false

    private val autoRefreshRunnable = Runnable {
        val surface = autoTarget?.get() ?: return@Runnable
        if (!penDown) requestFullRefresh(surface, "auto: $partialsSinceFull partial updates")
    }

    init {
        perf.einkAdapterName = name
        perf.displayMode = displayMode.name
    }

    override fun setDisplayMode(mode: EinkDisplayMode, reason: String) {
        if (mode == displayMode) return
        displayMode = mode
        // No public API to change waveform modes; recorded so tests know which mode applied.
        perf.onDisplayModeChanged(mode.name, reason)
    }

    override fun onPenDown(surface: EinkSurface) {
        penDown = true
        handler.removeCallbacks(autoRefreshRunnable)
    }

    override fun onPenUp(surface: EinkSurface) {
        penDown = false
        scheduleAutoRefreshIfNeeded(surface)
    }

    override fun onRegionUpdated(surface: EinkSurface, region: Rect, reason: String) {
        if (region.isEmpty) return
        partialsSinceFull++
        perf.onPartialRefresh(region.toShortString(), reason)
        if (!penDown) scheduleAutoRefreshIfNeeded(surface)
    }

    override fun requestFullRefresh(surface: EinkSurface, reason: String) {
        handler.removeCallbacks(autoRefreshRunnable)
        partialsSinceFull = 0
        perf.onFullRefresh(reason)
        if (flashing) return
        flashing = true
        val ref = WeakReference(surface)
        surface.showFlash(Color.BLACK)
        handler.postDelayed({
            ref.get()?.showFlash(Color.WHITE)
            handler.postDelayed({
                ref.get()?.showFlash(null)
                flashing = false
            }, FLASH_PHASE_MS)
        }, FLASH_PHASE_MS)
    }

    private fun scheduleAutoRefreshIfNeeded(surface: EinkSurface) {
        val every = autoFullRefreshEvery
        if (every <= 0 || partialsSinceFull < every) return
        autoTarget = WeakReference(surface)
        handler.removeCallbacks(autoRefreshRunnable)
        // Wait until the student pauses so the flash never interrupts writing.
        handler.postDelayed(autoRefreshRunnable, IDLE_BEFORE_AUTO_REFRESH_MS)
    }

    override fun release() {
        handler.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val FLASH_PHASE_MS = 110L
        const val IDLE_BEFORE_AUTO_REFRESH_MS = 1500L
    }
}
