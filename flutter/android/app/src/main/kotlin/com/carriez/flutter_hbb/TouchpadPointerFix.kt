package com.carriez.flutter_hbb

import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.min

/**
 * Makes touchpads (keyboard covers, USB and Bluetooth pads) drive the remote cursor.
 *
 * Android reports a touchpad cursor as SOURCE_MOUSE with TOOL_TYPE_FINGER. Flutter maps
 * TOOL_TYPE_FINGER to PointerDeviceKind.touch and InputModel ignores touch-kind hover, so
 * gliding never moved the remote cursor, a click became a screen tap and the right button
 * was lost. This class rewrites those events before Flutter sees them:
 *
 *  - Hover with a finger tool: relabeled as a mouse, so the remote cursor follows.
 *  - Finger events with a button (physical click, tap-to-click): relabeled as a mouse, so
 *    left, right and drag keep their buttons.
 *  - Android 14+ CLASSIFICATION_TWO_FINGER_SWIPE: relabeled as a button-less mouse drag,
 *    which Flutter turns into a trackpad pan and RustDesk into remote scrolling.
 *  - A button-less finger stream (DOWN/MOVE/UP) from a pad that also reports hover. This is
 *    how HarmonyOS and Android 12/13 pads report a two-finger swipe and a light tap (#17320).
 *    Its movement becomes ACTION_SCROLL wheel steps, and a short stream becomes a click:
 *    one finger left, two fingers right. A second finger tapping while the first rests on
 *    the pad is a right click too. The approach follows upstream PR #17321.
 *  - A button-less finger stream from a pad that never reports hover (its contact is the
 *    cursor): turned into hover, and a short tap becomes a left click.
 *
 * Touchscreen, stylus, real mouse and pinch events pass through unchanged.
 */
internal class TouchpadPointerFix(private val density: Float) {
    companion object {
        private const val TAG = "RdTouchpad"
        private const val SCROLL_STEP_DP = 16f
        private const val MAX_STEPS_PER_EVENT = 5
        private const val NATURAL_SCROLL = true
        private const val TAP_MAX_MS = 450L
        private const val TAP_MAX_TRAVEL_DP = 14f
    }

    private val scrollStepPx = SCROLL_STEP_DP * density
    private val tapMaxTravelPx = TAP_MAX_TRAVEL_DP * density

    private enum class Mode { NONE, BUTTON, HOVER, SCROLL }
    private enum class Axis { NONE, V, H }

    /** Devices seen sending finger-tool hover: their button-less streams are gestures. */
    private val hoverDevices = HashSet<Int>()

    private var mode = Mode.NONE
    private var streamDevice = 0
    private var downTime = 0L
    private var startX = 0f
    private var startY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var accX = 0f
    private var accY = 0f
    private var axis = Axis.NONE
    private var maxTravel = 0f
    private var maxPointers = 1
    private var scrolled = false
    private var clicked = false
    private var fingerDownTime = 0L
    private var cursorX = Float.NaN
    private var cursorY = Float.NaN

    /** Short description of the last touchpad gesture, for the on-screen test overlay. */
    var lastNote: String = ""
        private set(value) {
            field = value
            noteSeq++
            Log.d(TAG, "-> $value")
        }

    /** Goes up with every note, so the overlay shows a note again even when it repeats. */
    var noteSeq = 0
        private set

    /** Logs every pointer event that is not from the touchscreen (adb logcat -s RdTouchpad). */
    fun log(event: MotionEvent) {
        if (!event.isFromSource(InputDevice.SOURCE_CLASS_POINTER) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return
        val sb = StringBuilder()
        sb.append("t=").append(event.eventTime)
            .append(" dev=").append(event.deviceId)
            .append(" src=0x").append(Integer.toHexString(event.source))
            .append(' ').append(MotionEvent.actionToString(event.action))
            .append(" n=").append(event.pointerCount)
            .append(" btn=").append(event.buttonState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) sb.append(" cls=").append(event.classification)
        for (i in 0 until event.pointerCount) {
            sb.append(" [id=").append(event.getPointerId(i))
                .append(" tool=").append(event.getToolType(i))
                .append(' ').append(event.getX(i).toInt()).append(',').append(event.getY(i).toInt())
                .append(']')
        }
        val v = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        val h = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
        if (v != 0f || h != 0f) sb.append(" scroll=").append(h).append(',').append(v)
        Log.d(TAG, sb.toString())
    }

    fun log(event: KeyEvent) {
        Log.d(TAG, "key ${KeyEvent.keyCodeToString(event.keyCode)} " +
            "${if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"} dev=${event.deviceId} " +
            "src=0x${Integer.toHexString(event.source)} repeat=${event.repeatCount}")
    }

    fun dispatchGeneric(event: MotionEvent, superGeneric: (MotionEvent) -> Boolean): Boolean? {
        if (!isPadPointer(event) || !isUnclassified(event)) return null
        if (event.actionMasked != MotionEvent.ACTION_HOVER_EXIT) {
            cursorX = event.x
            cursorY = event.y
        }
        if (!hasFinger(event)) return null
        if (event.actionMasked == MotionEvent.ACTION_HOVER_MOVE) hoverDevices.add(event.deviceId)
        return relabel(event, event.action, event.buttonState, superGeneric)
    }

    fun dispatchTouch(
        event: MotionEvent,
        superTouch: (MotionEvent) -> Boolean,
        superGeneric: (MotionEvent) -> Boolean
    ): Boolean? {
        val action = event.actionMasked
        if (mode != Mode.NONE && event.deviceId == streamDevice && action != MotionEvent.ACTION_DOWN) {
            return continueStream(event, superTouch, superGeneric)
        }
        if (!isPadPointer(event)) return null
        if (!hasFinger(event)) {
            if (action == MotionEvent.ACTION_DOWN && event.buttonState != 0) {
                lastNote = "pad mouse button=${event.buttonState}"
            }
            return null
        }
        if (isTwoFingerSwipe(event)) {
            return relabel(event, event.action, 0, superTouch)
        }
        if (!isUnclassified(event)) return null
        if (action != MotionEvent.ACTION_DOWN) {
            // A pad stream whose DOWN we did not see: drop it rather than give Flutter an
            // orphan move or up.
            return true
        }
        streamDevice = event.deviceId
        downTime = event.eventTime
        startX = event.x
        startY = event.y
        lastX = event.x
        lastY = event.y
        accX = 0f
        accY = 0f
        axis = Axis.NONE
        maxTravel = 0f
        maxPointers = 1
        scrolled = false
        clicked = false
        fingerDownTime = event.eventTime
        mode = when {
            event.buttonState != 0 -> Mode.BUTTON
            hoverDevices.contains(event.deviceId) -> Mode.SCROLL
            else -> Mode.HOVER
        }
        lastNote = "pad ${mode.name.lowercase()} sdk=${Build.VERSION.SDK_INT}"
        return when (mode) {
            Mode.BUTTON -> relabel(event, MotionEvent.ACTION_DOWN, event.buttonState, superTouch)
            Mode.HOVER -> relabel(event, MotionEvent.ACTION_HOVER_MOVE, 0, superGeneric)
            else -> true
        }
    }

    private fun continueStream(
        event: MotionEvent,
        superTouch: (MotionEvent) -> Boolean,
        superGeneric: (MotionEvent) -> Boolean
    ): Boolean {
        val action = event.actionMasked
        val ending = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
        val current = mode
        if (ending) mode = Mode.NONE
        if (event.pointerCount > maxPointers) maxPointers = event.pointerCount
        return when (current) {
            Mode.BUTTON -> {
                if (event.pointerCount != 1) return true
                when (action) {
                    MotionEvent.ACTION_MOVE -> if (event.buttonState == 0) {
                        // Button released while the finger stays on the pad.
                        mode = Mode.HOVER
                        startX = event.x; startY = event.y
                        maxTravel = tapMaxTravelPx + 1
                        relabel(event, MotionEvent.ACTION_UP, 0, superTouch)
                    } else {
                        relabel(event, MotionEvent.ACTION_MOVE, event.buttonState, superTouch)
                    }
                    MotionEvent.ACTION_UP -> relabel(event, MotionEvent.ACTION_UP, 0, superTouch)
                    MotionEvent.ACTION_CANCEL -> relabel(event, MotionEvent.ACTION_CANCEL, 0, superTouch)
                    else -> true
                }
            }
            Mode.HOVER -> {
                if (event.pointerCount != 1) return true
                trackTravel(event.x, event.y)
                when (action) {
                    MotionEvent.ACTION_MOVE -> if (event.buttonState != 0) {
                        mode = Mode.BUTTON
                        relabel(event, MotionEvent.ACTION_DOWN, event.buttonState, superTouch)
                    } else {
                        relabel(event, MotionEvent.ACTION_HOVER_MOVE, 0, superGeneric)
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isTap(event)) sendClick(event, MotionEvent.BUTTON_PRIMARY, event.x, event.y, superTouch)
                        true
                    }
                    else -> true
                }
            }
            Mode.SCROLL -> {
                if (action == MotionEvent.ACTION_POINTER_DOWN) fingerDownTime = event.eventTime
                handleScroll(event, superGeneric)
                if (action == MotionEvent.ACTION_POINTER_UP && !clicked && !scrolled &&
                    maxTravel <= tapMaxTravelPx && event.eventTime - fingerDownTime <= TAP_MAX_MS
                ) {
                    // A second finger tapped while another stays on the pad (or two fingers
                    // tapped together): right click.
                    clicked = true
                    sendClick(event, MotionEvent.BUTTON_SECONDARY, cursorX, cursorY, superTouch)
                } else if (action == MotionEvent.ACTION_POINTER_UP && !clicked) {
                    lastNote = "pad finger up, no click: scrolled=$scrolled " +
                        "${event.eventTime - fingerDownTime}ms move=${(maxTravel / density).toInt()}dp"
                }
                if (action == MotionEvent.ACTION_UP && !clicked && isTap(event)) {
                    val button = if (maxPointers >= 2) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY
                    sendClick(event, button, cursorX, cursorY, superTouch)
                } else if (action == MotionEvent.ACTION_UP && !clicked && !scrolled) {
                    lastNote = "pad stream fingers=$maxPointers ${event.eventTime - downTime}ms " +
                        "move=${(maxTravel / density).toInt()}dp"
                }
                true
            }
            Mode.NONE -> true
        }
    }

    /**
     * Some systems (seen on HarmonyOS) turn a touchpad's secondary click into a Back key.
     * When that key comes from a pad that reports finger hover, send a right button instead.
     */
    fun dispatchKey(event: KeyEvent, superTouch: (MotionEvent) -> Boolean): Boolean? {
        if (event.keyCode != KeyEvent.KEYCODE_BACK) return null
        if (!hoverDevices.contains(event.deviceId)) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                lastNote = "back key device=${event.deviceId} source=0x${Integer.toHexString(event.source)}"
            }
            return null
        }
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                lastNote = "pad back key -> right click"
                sendButton(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_SECONDARY, event.deviceId,
                    event.metaState, superTouch)
            }
            KeyEvent.ACTION_UP -> sendButton(MotionEvent.ACTION_UP, 0, event.deviceId,
                event.metaState, superTouch)
        }
        return true
    }

    private var buttonDownTime = 0L

    private fun sendButton(
        action: Int, buttons: Int, deviceId: Int, metaState: Int,
        superTouch: (MotionEvent) -> Boolean
    ) {
        if (cursorX.isNaN()) return
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) buttonDownTime = now
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = cursorX
            y = cursorY
            pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
        })
        val e = MotionEvent.obtain(
            buttonDownTime, now, action, 1, props, coords,
            metaState, buttons, 1f, 1f, deviceId, 0, InputDevice.SOURCE_MOUSE, 0
        )
        try {
            superTouch(e)
        } finally {
            e.recycle()
        }
    }

    private fun handleScroll(event: MotionEvent, superGeneric: (MotionEvent) -> Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                // A finger count change moves the average point; that is not scrolling.
                val skip = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
                val (fx, fy) = focus(event, skip)
                startX += fx - lastX
                startY += fy - lastY
                lastX = fx
                lastY = fy
            }
            MotionEvent.ACTION_MOVE -> {
                val (fx, fy) = focus(event, -1)
                accX += fx - lastX
                accY += fy - lastY
                lastX = fx
                lastY = fy
                trackTravel(fx, fy)
                if (axis == Axis.NONE) {
                    if (abs(accY) >= scrollStepPx && abs(accY) >= abs(accX)) axis = Axis.V
                    else if (abs(accX) >= scrollStepPx) axis = Axis.H
                }
                val sign = if (NATURAL_SCROLL) 1f else -1f
                when (axis) {
                    Axis.V -> {
                        accX = 0f
                        val steps = (accY / scrollStepPx).toInt()
                        accY -= steps * scrollStepPx
                        repeat(min(abs(steps), MAX_STEPS_PER_EVENT)) {
                            sendScroll(event, 0f, sign * if (steps > 0) 1f else -1f, superGeneric)
                        }
                    }
                    Axis.H -> {
                        accY = 0f
                        val steps = (accX / scrollStepPx).toInt()
                        accX -= steps * scrollStepPx
                        repeat(min(abs(steps), MAX_STEPS_PER_EVENT)) {
                            sendScroll(event, -sign * if (steps > 0) 1f else -1f, 0f, superGeneric)
                        }
                    }
                    Axis.NONE -> {}
                }
            }
        }
    }

    private fun trackTravel(x: Float, y: Float) {
        val travel = abs(x - startX) + abs(y - startY)
        if (travel > maxTravel) maxTravel = travel
    }

    private fun isTap(event: MotionEvent): Boolean =
        !scrolled && maxTravel <= tapMaxTravelPx && event.eventTime - downTime <= TAP_MAX_MS

    private fun isPadPointer(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE) &&
            !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)

    private fun hasFinger(event: MotionEvent): Boolean {
        for (i in 0 until event.pointerCount) {
            if (event.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER) return true
        }
        return false
    }

    private fun isUnclassified(event: MotionEvent): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            event.classification == MotionEvent.CLASSIFICATION_NONE

    private fun isTwoFingerSwipe(event: MotionEvent): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            event.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE

    private fun focus(event: MotionEvent, skipIndex: Int): Pair<Float, Float> {
        var sx = 0f
        var sy = 0f
        var c = 0
        for (i in 0 until event.pointerCount) {
            if (i == skipIndex) continue
            sx += event.getX(i)
            sy += event.getY(i)
            c++
        }
        return if (c == 0) Pair(event.x, event.y) else Pair(sx / c, sy / c)
    }

    private fun sendScroll(src: MotionEvent, h: Float, v: Float, superGeneric: (MotionEvent) -> Boolean) {
        val x = if (cursorX.isNaN()) src.x else cursorX
        val y = if (cursorY.isNaN()) src.y else cursorY
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
            setAxisValue(MotionEvent.AXIS_HSCROLL, h)
        })
        val now = SystemClock.uptimeMillis()
        val scroll = MotionEvent.obtain(
            now, now, MotionEvent.ACTION_SCROLL, 1, props, coords,
            src.metaState, 0, 1f, 1f, src.deviceId, 0, InputDevice.SOURCE_MOUSE, 0
        )
        scrolled = true
        lastNote = "pad scroll ${if (v != 0f) "v" else "h"} fingers=$maxPointers sdk=${Build.VERSION.SDK_INT}"
        try {
            superGeneric(scroll)
        } finally {
            scroll.recycle()
        }
    }

    private fun sendClick(
        src: MotionEvent, button: Int, atX: Float, atY: Float,
        superTouch: (MotionEvent) -> Boolean
    ) {
        val x = if (atX.isNaN()) src.x else atX
        val y = if (atY.isNaN()) src.y else atY
        lastNote = "pad tap ${if (button == MotionEvent.BUTTON_SECONDARY) "right" else "left"} click"
        val down = SystemClock.uptimeMillis()
        for ((action, buttons) in listOf(MotionEvent.ACTION_DOWN to button, MotionEvent.ACTION_UP to 0)) {
            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == MotionEvent.ACTION_DOWN) 1f else 0f
            })
            val e = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action, 1, props, coords,
                src.metaState, buttons, 1f, 1f, src.deviceId, 0, InputDevice.SOURCE_MOUSE, 0
            )
            try {
                superTouch(e)
            } finally {
                e.recycle()
            }
        }
    }

    /** Sends a copy of a one-pointer [event] as a mouse with the given action and buttons. */
    private fun relabel(
        event: MotionEvent,
        action: Int,
        buttonState: Int,
        dispatch: (MotionEvent) -> Boolean
    ): Boolean {
        val n = event.pointerCount
        val props = Array(n) { i ->
            MotionEvent.PointerProperties().also {
                event.getPointerProperties(i, it)
                if (it.toolType == MotionEvent.TOOL_TYPE_FINGER) it.toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        }
        val coords = Array(n) { i -> MotionEvent.PointerCoords().also { event.getPointerCoords(i, it) } }
        val copy = MotionEvent.obtain(
            if (action == MotionEvent.ACTION_DOWN) event.eventTime else event.downTime,
            event.eventTime, action, n, props, coords,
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
