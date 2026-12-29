package com.carriez.flutter_hbb

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent

/**
 * Android 13+ reports the cursor of a touchpad (built-in or USB/Bluetooth)
 * as SOURCE_MOUSE with TOOL_TYPE_FINGER. Flutter maps TOOL_TYPE_FINGER to
 * PointerDeviceKind.touch, and InputModel drops touch-kind hover events, so
 * plain gliding never moves the remote cursor and a click is handled as a
 * screen tap. Relabel those single-pointer events as TOOL_TYPE_MOUSE before
 * Flutter sees them. Touchscreen, stylus, real mouse and multi-finger
 * gestures (two-finger scroll, swipes) are passed through unchanged.
 */
internal object TouchpadPointerFix {
    fun needsRelabel(event: MotionEvent): Boolean {
        if (event.pointerCount != 1) return false
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return false
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            event.classification != MotionEvent.CLASSIFICATION_NONE
        ) return false
        return true
    }

    /** Returns a new event the caller must recycle. */
    fun relabel(event: MotionEvent): MotionEvent {
        val props = MotionEvent.PointerProperties()
        event.getPointerProperties(0, props)
        props.toolType = MotionEvent.TOOL_TYPE_MOUSE
        val coords = MotionEvent.PointerCoords()
        event.getPointerCoords(0, coords)
        return MotionEvent.obtain(
            event.downTime, event.eventTime, event.action, 1,
            arrayOf(props), arrayOf(coords), event.metaState, event.buttonState,
            event.xPrecision, event.yPrecision, event.deviceId, event.edgeFlags,
            event.source, event.flags
        )
    }
}
