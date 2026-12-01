package com.example.einkdemo.diagnostics

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat

data class SystemSnapshot(
    val cpuPercent: Float,
    val javaHeapMb: Float,
    val javaHeapMaxMb: Float,
    val nativeHeapMb: Float,
    val batteryPercent: Int,
    val batteryTempC: Float,
)

/** Samples process CPU, memory, battery level and temperature for the diagnostics panel. */
class SystemStatsSampler(private val context: Context) {
    private var lastCpuMs = Process.getElapsedCpuTime()
    private var lastWallMs = SystemClock.elapsedRealtime()
    private val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    fun sample(): SystemSnapshot {
        val cpu = Process.getElapsedCpuTime()
        val wall = SystemClock.elapsedRealtime()
        val cpuPercent = if (wall > lastWallMs) {
            100f * (cpu - lastCpuMs) / ((wall - lastWallMs).toFloat() * cores)
        } else 0f
        lastCpuMs = cpu
        lastWallMs = wall

        val rt = Runtime.getRuntime()
        val battery: Intent? = ContextCompat.registerReceiver(
            context, null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0

        return SystemSnapshot(
            cpuPercent = cpuPercent,
            javaHeapMb = (rt.totalMemory() - rt.freeMemory()) / MB,
            javaHeapMaxMb = rt.maxMemory() / MB,
            nativeHeapMb = Debug.getNativeHeapAllocatedSize() / MB,
            batteryPercent = if (level >= 0 && scale > 0) level * 100 / scale else -1,
            batteryTempC = temp / 10f,
        )
    }

    private companion object {
        const val MB = 1024f * 1024f
    }
}
