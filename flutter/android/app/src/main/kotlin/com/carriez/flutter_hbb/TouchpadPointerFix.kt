package com.carriez.flutter_hbb

import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent

/**
 * Makes touchpads (built-in keyboard covers, USB and Bluetooth pads) drive
 * the remote cursor.
 *
 * Android reports a touchpad cursor as SOURCE_MOUSE with TOOL_TYPE_FINGER.
 * Flutter maps TOOL_TYPE_FINGER to PointerDeviceKind.touch and InputModel
 * ignores touch-kind hover, so gliding never moved the remote cursor, a
 * click became a screen tap and the right button was lost. This class
 * rewrites those events before Flutter sees them:
 *
 *  - one finger, no button: hover move (moves the remote cursor). On pads
 *    that report finger contact as ACTION_DOWN with no button, the contact
 *    is turned into hover and a short tap becomes a left click.
 *  - one finger with a button (physical click, tap-to-click, the pad's
 *    secondary click): relabeled as a mouse, so left, right and drag keep
 *    their buttons.
 *  - two-finger swipe (CLASSIFICATION_TWO_FINGER_SWIPE, Android 14+):
 *    relabeled as a button-less mouse drag, which Flutter turns into a
 *    trackpad pan, which RustDesk sends to the remote as wheel scrolling.
 *
 * Touchscreen, stylus, real mouse and pinch events pass through unchanged.
 */
internal class TouchpadPointerFix(private val touchSlopPx: Float) {
    companion object {
        private const val TAP_TIMEOUT_MS = 180L
    }

    private enum class Mode { NONE, HOVER, BUTTON }

    private var mode = Mode.NONE
    private var deviceId = 0
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    fun dispatchGeneric(event: MotionEvent, superGeneric: (MotionEvent) -> Boolean): Boolean? {
        if (!isTouchpadFinger(event) || classification(event) != MotionEvent.CLASSIFICATION_NONE) {
            return null
        }
        return send(event, event.action, event.buttonState, superGeneric)
    }

    fun dispatchTouch(
        event: MotionEvent,
        superTouch: (MotionEvent) -> Boolean,
        superGeneric: (MotionEvent) -> Boolean
    ): Boolean? {
        if (!isTouchpadFinger(event)) {
            if (mode != Mode.NONE && event.deviceId == deviceId) mode = Mode.NONE
            return null
        }
        if (isTwoFingerSwipe(event)) {
            return send(event, event.action, 0, superTouch)
        }
        if (classification(event) != MotionEvent.CLASSIFICATION_NONE) return null

        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                deviceId = event.deviceId
                downTime = event.eventTime
                downX = event.x
                downY = event.y
                moved = false
                if (event.buttonState != 0) {
                    mode = Mode.BUTTON
                    send(event, MotionEvent.ACTION_DOWN, event.buttonState, superTouch)
                } else {
                    mode = Mode.HOVER
                    send(event, MotionEvent.ACTION_HOVER_MOVE, 0, superGeneric)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && (Math.abs(event.x - downX) > touchSlopPx ||
                        Math.abs(event.y - downY) > touchSlopPx)) {
                    moved = true
                }
                when (mode) {
                    Mode.HOVER -> if (event.buttonState != 0) {
                        mode = Mode.BUTTON
                        send(event, MotionEvent.ACTION_DOWN, event.buttonState, superTouch)
                    } else {
                        send(event, MotionEvent.ACTION_HOVER_MOVE, 0, superGeneric)
                    }
                    Mode.BUTTON -> if (event.buttonState == 0) {
                        // Button released while the finger stays on the pad.
                        mode = Mode.HOVER
                        moved = true
                        send(event, MotionEvent.ACTION_UP, 0, superTouch)
                    } else {
                        send(event, MotionEvent.ACTION_MOVE, event.buttonState, superTouch)
                    }
                    Mode.NONE -> null
                }
            }
            MotionEvent.ACTION_UP -> {
                val was = mode
                mode = Mode.NONE
                when (was) {
                    Mode.BUTTON -> send(event, MotionEvent.ACTION_UP, 0, superTouch)
                    Mode.HOVER -> {
                        if (!moved && event.eventTime - downTime <= TAP_TIMEOUT_MS) {
                            send(event, MotionEvent.ACTION_DOWN,
                                MotionEvent.BUTTON_PRIMARY, superTouch)
                            send(event, MotionEvent.ACTION_UP, 0, superTouch)
                        } else {
                            true
                        }
                    }
                    Mode.NONE -> null
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val was = mode
                mode = Mode.NONE
                if (was == Mode.BUTTON) {
                    send(event, MotionEvent.ACTION_CANCEL, 0, superTouch)
                } else if (was == Mode.HOVER) {
                    true
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun isTouchpadFinger(event: MotionEvent): Boolean =
        event.pointerCount == 1 &&
            event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
            event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER

    private fun classification(event: MotionEvent): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) event.classification
        else MotionEvent.CLASSIFICATION_NONE

    private fun isTwoFingerSwipe(event: MotionEvent): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE

    /** Sends a copy of [event] as a mouse pointer with the given action and buttons. */
    private fun send(
        event: MotionEvent,
        action: Int,
        buttonState: Int,
        dispatch: (MotionEvent) -> Boolean
    ): Boolean {
        val props = MotionEvent.PointerProperties()
        event.getPointerProperties(0, props)
        props.toolType = MotionEvent.TOOL_TYPE_MOUSE
        val coords = MotionEvent.PointerCoords()
        event.getPointerCoords(0, coords)
        val copy = MotionEvent.obtain(
            if (action == MotionEvent.ACTION_DOWN) event.eventTime else event.downTime,
            event.eventTime, action, 1, arrayOf(props), arrayOf(coords),
            event.metaState, buttonState, event.xPrecision, event.yPrecision,
            event.deviceId, event.edgeFlags, event.source, event.flags
        )
        return try {
            dispatch(copy)
        } finally {
            copy.recycle()
        }
    }
}
