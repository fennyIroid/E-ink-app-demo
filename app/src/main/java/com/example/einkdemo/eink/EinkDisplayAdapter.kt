package com.example.einkdemo.eink

import android.graphics.Rect
import android.view.View

enum class EinkDisplayMode {
    /** Pen on the canvas: favour fast, low-latency (typically A2/DU-style) updates. */
    WRITING,
    /** Dialogs, reading, page navigation: favour image quality (GC16-style). */
    READING,
}

data class EinkCapabilities(
    val vendorSdk: Boolean,
    val partialRefresh: Boolean,
    val fullRefresh: Boolean,
    val displayModes: Boolean,
    val fastWritingMode: Boolean,
    val notes: String,
)

/** A drawing surface the adapter can refresh. Implemented by the ink canvas. */
interface EinkSurface {
    val view: View
    /** Show a solid [color] over the canvas (null = normal content). Used to force full waveforms. */
    fun showFlash(color: Int?)
}

/**
 * E-Ink Hardware Adapter (spec section 6).
 *
 * Every hardware-specific display behaviour goes through this interface so the vendor's SDK can
 * be integrated (or swapped) without touching the stroke engine, renderer or UI.
 * All methods are called on the main thread.
 */
interface EinkDisplayAdapter {
    val name: String
    val capabilities: EinkCapabilities
    val displayMode: EinkDisplayMode

    /** Anti-ghosting policy: full refresh after this many partial updates when idle (0 = off). */
    var autoFullRefreshEvery: Int

    fun setDisplayMode(mode: EinkDisplayMode, reason: String)

    /** Pen touched down / lifted. Vendor fast-writing modes are usually entered/exited here. */
    fun onPenDown(surface: EinkSurface)
    fun onPenUp(surface: EinkSurface)

    /** The app changed only [region] (view pixels). Vendor SDKs can issue a partial update. */
    fun onRegionUpdated(surface: EinkSurface, region: Rect, reason: String)

    /** Full-screen refresh to clear ghosting (manual button, page open, auto policy). */
    fun requestFullRefresh(surface: EinkSurface, reason: String)

    fun release()
}
