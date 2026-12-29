package com.carriez.flutter_hbb

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Reads the touchpad through pointer capture while a remote session is open.
 *
 * HarmonyOS drops some gestures before apps see them: a finger tapping while another rests,
 * and quick two-finger taps, produce no event at all. With pointer capture the pad's raw
 * contacts arrive here, [TouchpadGestures] interprets them, and the result is sent to Flutter
 * as ordinary mouse events at a cursor position kept by this class.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class TouchpadCapture(
    private val activity: Activity,
    private val target: () -> View?,
    private val sendTouch: (MotionEvent) -> Boolean,
    private val sendGeneric: (MotionEvent) -> Boolean,
    private val showNote: (String) -> Unit
) : TouchpadGestures.Output {
    private var sessions = 0
    private var captured = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var buttons = 0
    private var downTime = 0L
    private var gestures: TouchpadGestures? = null
    private var gesturesDevice = 0
    private var arrow: ArrowView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val timer = Runnable {
        gestures?.onTime(SystemClock.uptimeMillis())
        schedule()
    }

    /** Cursor speed in percent, set from the session's display settings. */
    var speed = 100
        set(value) {
            field = value.coerceIn(10, 300)
            gestures?.cursorSpeed = field / 100f
        }

    fun setSession(open: Boolean) {
        sessions = if (open) sessions + 1 else maxOf(0, sessions - 1)
        if (sessions == 0 && captured) target()?.releasePointerCapture()
    }

    /** A touchpad moved the system cursor: take it over if a session is open. */
    fun onPadHover(x: Float, y: Float) {
        if (sessions == 0 || captured) return
        val view = target() ?: return
        cursorX = x
        cursorY = y
        view.setOnCapturedPointerListener { _, event -> handle(event) }
        // Captured events are delivered along the focus path.
        if (activity.currentFocus == null) view.requestFocus()
        view.requestPointerCapture()
    }

    fun onCaptureChanged(hasCapture: Boolean) {
        captured = hasCapture
        if (hasCapture) {
            updateArrow()
        } else {
            gestures?.reset()
            gestures = null
            handler.removeCallbacks(timer)
            if (buttons != 0) setButtons(0)
            arrow?.visibility = View.GONE
        }
    }

    fun handle(event: MotionEvent): Boolean {
        if (!captured) return false
        if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            pad(event)
            return true
        }
        if (event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) {
            relativeMouse(event)
            return true
        }
        return false
    }

    private fun pad(event: MotionEvent) {
        val g = gestures?.takeIf { gesturesDevice == event.deviceId } ?: create(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            g.reset()
            schedule()
            return
        }
        val gone = when (action) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> event.actionIndex
            else -> -1
        }
        val fingers = ArrayList<TouchpadGestures.Finger>()
        for (i in 0 until event.pointerCount) {
            if (i != gone) fingers.add(TouchpadGestures.Finger(event.getPointerId(i), event.getX(i), event.getY(i)))
        }
        g.frame(event.eventTime, fingers, event.buttonState and MotionEvent.BUTTON_PRIMARY != 0)
        schedule()
    }

    private fun create(event: MotionEvent): TouchpadGestures {
        gestures?.reset()
        val device = event.device
        val rx = device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
            ?: device?.getMotionRange(MotionEvent.AXIS_X)
        val ry = device?.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_TOUCHPAD)
            ?: device?.getMotionRange(MotionEvent.AXIS_Y)
        val width = rx?.range?.takeIf { it > 1f } ?: 1536f
        val height = ry?.range?.takeIf { it > 1f } ?: 768f
        val perMm = rx?.resolution?.takeIf { it > 0f } ?: (width / 90f)
        val metrics = activity.resources.displayMetrics
        val screen = hypot(metrics.widthPixels.toFloat(), metrics.heightPixels.toFloat())
        gesturesDevice = event.deviceId
        return TouchpadGestures(this, perMm, 0.8f * screen / hypot(width, height), 16f * metrics.density)
            .also {
                it.cursorSpeed = speed / 100f
                gestures = it
            }
    }

    private fun schedule() {
        handler.removeCallbacks(timer)
        val at = gestures?.deadline ?: 0L
        if (at != 0L) handler.postAtTime(timer, at)
    }

    private fun relativeMouse(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            sendScroll(event.getAxisValue(MotionEvent.AXIS_HSCROLL), event.getAxisValue(MotionEvent.AXIS_VSCROLL))
            return
        }
        if (event.buttonState != buttons) setButtons(event.buttonState)
        if (event.actionMasked == MotionEvent.ACTION_MOVE) {
            var dx = event.x
            var dy = event.y
            for (i in 0 until event.historySize) {
                dx += event.getHistoricalX(i)
                dy += event.getHistoricalY(i)
            }
            move(dx, dy)
        }
    }

    override fun move(dx: Float, dy: Float) {
        val root = activity.window.decorView
        cursorX = (cursorX + dx).coerceIn(0f, maxOf(0f, root.width - 1f))
        cursorY = (cursorY + dy).coerceIn(0f, maxOf(0f, root.height - 1f))
        if (buttons != 0) {
            emit(MotionEvent.ACTION_MOVE, downTime, sendTouch)
        } else {
            emit(MotionEvent.ACTION_HOVER_MOVE, SystemClock.uptimeMillis(), sendGeneric)
        }
        updateArrow()
    }

    override fun button(button: Int, down: Boolean) {
        val mask = if (button == TouchpadGestures.RIGHT) MotionEvent.BUTTON_SECONDARY else MotionEvent.BUTTON_PRIMARY
        setButtons(if (down) buttons or mask else buttons and mask.inv())
    }

    override fun scroll(h: Int, v: Int) {
        repeat(abs(v)) { sendScroll(0f, if (v > 0) 1f else -1f) }
        repeat(abs(h)) { sendScroll(if (h > 0) -1f else 1f, 0f) }
    }

    override fun note(text: String) = showNote(text)

    private fun setButtons(next: Int) {
        val before = buttons
        buttons = next
        when {
            before == 0 && next != 0 -> {
                downTime = SystemClock.uptimeMillis()
                emit(MotionEvent.ACTION_DOWN, downTime, sendTouch)
            }
            before != 0 && next == 0 -> emit(MotionEvent.ACTION_UP, downTime, sendTouch)
            before != next -> emit(MotionEvent.ACTION_MOVE, downTime, sendTouch)
        }
    }

    private fun sendScroll(h: Float, v: Float) =
        emit(MotionEvent.ACTION_SCROLL, SystemClock.uptimeMillis(), sendGeneric, h, v)

    private fun emit(
        action: Int, down: Long, send: (MotionEvent) -> Boolean, h: Float = 0f, v: Float = 0f
    ) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            x = cursorX
            y = cursorY
            pressure = if (buttons != 0) 1f else 0f
            setAxisValue(MotionEvent.AXIS_HSCROLL, h)
            setAxisValue(MotionEvent.AXIS_VSCROLL, v)
        })
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, 1, props, coords,
            0, buttons, 1f, 1f, gesturesDevice, 0, InputDevice.SOURCE_MOUSE, 0
        )
        try {
            send(event)
        } finally {
            event.recycle()
        }
    }

    /**
     * The system cursor is hidden during capture. Over the remote screen RustDesk draws the
     * remote cursor and asks for no pointer icon; elsewhere (toolbar, dialogs) draw an arrow.
     */
    private fun updateArrow() {
        val hidden = target()?.pointerIcon == PointerIcon.getSystemIcon(activity, PointerIcon.TYPE_NULL)
        val view = arrow ?: ArrowView(activity).also {
            val size = (24 * activity.resources.displayMetrics.density).toInt()
            activity.addContentView(it, FrameLayout.LayoutParams(size, size))
            arrow = it
        }
        val origin = IntArray(2)
        (view.parent as? View)?.getLocationInWindow(origin)
        view.translationX = cursorX - origin[0]
        view.translationY = cursorY - origin[1]
        view.visibility = if (captured && !hidden) View.VISIBLE else View.GONE
    }

    private class ArrowView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density
        }
        private val shape = Path().apply {
            val d = resources.displayMetrics.density
            moveTo(0f, 0f)
            lineTo(0f, 16 * d)
            lineTo(4 * d, 12.5f * d)
            lineTo(6.5f * d, 18 * d)
            lineTo(9 * d, 17 * d)
            lineTo(6.5f * d, 11.5f * d)
            lineTo(11.5f * d, 11.5f * d)
            close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawPath(shape, fill)
            canvas.drawPath(shape, line)
        }
    }
}
