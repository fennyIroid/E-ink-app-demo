package com.example.einkdemo.input

import android.view.InputDevice
import android.view.MotionEvent

/**
 * What the platform *reports* about the pen. Per the spec we never assume pressure or tilt
 * exist just because the hardware datasheet mentions them: these flags come from InputDevice
 * motion ranges, and the diagnostics panel additionally shows what was actually observed.
 */
data class InputCapabilities(
    val stylusDeviceName: String?,
    val stylusDetected: Boolean,
    val pressureSupported: Boolean,
    val tiltSupported: Boolean,
    val orientationSupported: Boolean,
    val touchDeviceNames: List<String>,
) {
    companion object {
        fun detect(): InputCapabilities {
            var stylusName: String? = null
            var pressure = false
            var tilt = false
            var orientation = false
            val touchNames = ArrayList<String>()
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                if (dev.supportsSource(InputDevice.SOURCE_STYLUS)) {
                    stylusName = stylusName ?: dev.name
                    // Ranges are often registered under a combined source (e.g. the AiPaper's
                    // Wacom digitizer uses TOUCHSCREEN | STYLUS), so getMotionRange(axis,
                    // SOURCE_STYLUS) would miss them; match with isFromSource instead.
                    for (range in dev.motionRanges) {
                        if (!range.isFromSource(InputDevice.SOURCE_STYLUS) || range.max <= range.min) continue
                        when (range.axis) {
                            MotionEvent.AXIS_PRESSURE -> pressure = true
                            MotionEvent.AXIS_TILT -> tilt = true
                            MotionEvent.AXIS_ORIENTATION -> orientation = true
                        }
                    }
                } else if (dev.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)) {
                    touchNames.add(dev.name)
                }
            }
            return InputCapabilities(stylusName, stylusName != null, pressure, tilt, orientation, touchNames)
        }
    }
}
