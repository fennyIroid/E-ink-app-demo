package com.example.einkdemo.ui.writing.canvas

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process

/**
 * Asks the CPU governor for full speed the moment the pen approaches or touches the page, through
 * the public PerformanceHintManager API (a no-op where the device doesn't support hint sessions).
 *
 * After a pause the cores idle at low clocks and ramp up only once load is seen, so the first
 * frames of a stroke were rendered slowly. Reporting one work cycle that overran its target (the
 * public ADPF signal; sendHint(CPU_LOAD_UP) is not in the SDK) makes the system raise the clocks
 * for the main (input) thread and the front-buffer render thread before the ink work arrives.
 */
object CpuBoost {
    private var session: PerformanceHintManager.Session? = null
    private val tids = LinkedHashSet<Int>()
    @Volatile private var renderTid = 0

    /** Call on the main thread. */
    fun init(context: Context) {
        if (session != null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        tids += Process.myTid()
        session = try {
            context.getSystemService(PerformanceHintManager::class.java)
                ?.createHintSession(tids.toIntArray(), TARGET_FRAME_NS)
        } catch (e: RuntimeException) {
            null
        }
    }

    val isAvailable: Boolean get() = session != null

    /** Render thread: called once per frame; registers the thread with the session. */
    fun onRenderThread() {
        if (renderTid == 0) renderTid = Process.myTid()
    }

    /** Main thread: the pen is near or down. */
    fun boost() {
        val s = session ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val rt = renderTid
            if (rt != 0 && rt !in tids && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                tids += rt
                s.setThreads(tids.toIntArray())
            }
            s.reportActualWorkDuration(TARGET_FRAME_NS * OVERRUN_FACTOR)
        } catch (e: RuntimeException) {
            // A dead thread id or a revoked session: boosting is best-effort.
        }
    }

    /** One 85 Hz panel frame. */
    private const val TARGET_FRAME_NS = 11_000_000L
    private const val OVERRUN_FACTOR = 3L
}
