package com.carriez.flutter_hbb

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Turns raw touchpad contacts into mouse actions. Plain Kotlin, so recorded input can be
 * replayed against it without a device.
 *
 *  - one finger moves the cursor, a one-finger tap is a left click
 *  - tap, then touch again within [DRAG_WINDOW_MS] and slide: drag with the left button
 *  - a two-finger tap, or one finger resting while another taps: right click
 *  - two fingers sliding: scroll
 *  - pressing the pad down: left button, or right button with two fingers on it
 *
 * The left button of a tap is released [DRAG_WINDOW_MS] later, so that a drag is one press
 * and not a double click followed by a move.
 */
internal class TouchpadGestures(
    private val out: Output,
    private val unitsPerMm: Float,
    private val pxPerUnit: Float,
    private val scrollStepPx: Float
) {
    companion object {
        const val LEFT = 1
        const val RIGHT = 2
        const val DRAG_WINDOW_MS = 300L
        const val TAP_MS = 200L
        const val MULTI_TAP_MS = 300L
        private const val TAP_TRAVEL_MM = 1.5f
        private const val JITTER_MM = 0.4f
        private const val SETTLE_MS = 100L
        private const val MAX_STEPS_PER_FRAME = 5

        // Android's own pointer acceleration, so the cursor feels the same as before.
        private const val SPEED_LOW = 500f
        private const val SPEED_HIGH = 3000f
        private const val ACCELERATION = 3f
        private const val SPEED_WINDOW_MS = 80L
    }

    interface Output {
        fun move(dx: Float, dy: Float)
        fun button(button: Int, down: Boolean)
        fun scroll(h: Int, v: Int)
        fun note(text: String)
    }

    class Finger(val id: Int, val x: Float, val y: Float)

    private class Contact(val id: Int, val start: Long, var x: Float, var y: Float) {
        var refX = x
        var refY = y
        /** Largest distance from the reference point, which moves when another finger lands. */
        var travel = 0f
        var dx = 0f
        var dy = 0f
        var moving = false
        var noTap = false
        var joined = false
    }

    private enum class Hold { NONE, TAP, DRAG, PAD }

    private val contacts = LinkedHashMap<Int, Contact>()
    private var maxFingers = 0
    private var scrolling = false
    private var hold = Hold.NONE
    private var heldButton = 0
    private var padDown = false
    private var settleUntil = 0L
    private var sumX = 0f
    private var sumY = 0f
    private var accX = 0f
    private var accY = 0f
    private var vertical: Boolean? = null
    private val speed = ArrayDeque<Pair<Long, Float>>()

    /** Scales the cursor only, on top of the pointer acceleration. */
    var cursorSpeed = 1f

    /** When [onTime] has to be called to release a tap, or 0. */
    var deadline = 0L
        private set

    fun onTime(time: Long) {
        if (deadline != 0L && time >= deadline) release()
    }

    fun reset() {
        release()
        contacts.clear()
        padDown = false
        speed.clear()
    }

    fun frame(time: Long, fingers: List<Finger>, padPressed: Boolean) {
        onTime(time)
        val lifted = contacts.values.filter { c -> fingers.none { it.id == c.id } }
        val landed = fingers.filter { it.id !in contacts }
        for (f in fingers) contacts[f.id]?.let { c ->
            c.dx = f.x - c.x
            c.dy = f.y - c.y
            c.x = f.x
            c.y = f.y
            c.travel = max(c.travel, hypot(c.x - c.refX, c.y - c.refY))
        }
        for (c in lifted) lift(time, c)
        for (f in landed) land(time, f)
        if (padPressed != padDown) {
            padDown = padPressed
            if (padPressed) {
                release()
                contacts.values.forEach { it.noTap = true }
                press(if (contacts.size == 2) RIGHT else LEFT, Hold.PAD)
                out.note("pad press ${if (heldButton == RIGHT) "right" else "left"}")
            } else if (hold == Hold.PAD) {
                release()
            }
        }
        if (lifted.isEmpty() && landed.isEmpty()) {
            slide(time)
        } else {
            speed.clear()
        }
    }

    private fun land(time: Long, f: Finger) {
        val c = Contact(f.id, time, f.x, f.y)
        if (contacts.isEmpty()) {
            maxFingers = 0
            scrolling = false
            settleUntil = 0L
            if (hold == Hold.TAP) {
                hold = Hold.DRAG
                deadline = 0L
            }
        } else {
            c.joined = true
            for (o in contacts.values) {
                o.refX = o.x
                o.refY = o.y
                o.travel = 0f
            }
            // Two fingers after a tap are a new gesture unless the drag is already moving.
            if (hold == Hold.TAP || (hold == Hold.DRAG && contacts.values.none { it.moving })) release()
        }
        contacts[f.id] = c
        maxFingers = max(maxFingers, contacts.size)
        sumX = 0f
        sumY = 0f
        accX = 0f
        accY = 0f
        vertical = null
    }

    private fun lift(time: Long, c: Contact) {
        contacts.remove(c.id)
        val held = time - c.start
        val still = !c.noTap && c.travel <= TAP_TRAVEL_MM * unitsPerMm
        val others = contacts.values
        if (maxFingers == 1) {
            if (hold == Hold.DRAG) {
                val again = still && !c.moving && held <= MULTI_TAP_MS
                release()
                if (again) tap(time, "pad double tap")
                else out.note("pad drag end")
            } else if (hold == Hold.NONE && still && held <= TAP_MS) {
                tap(time, "pad tap left click")
            }
            return
        }
        if (maxFingers == 2 && hold == Hold.NONE && !scrolling && still && c.joined.or(others.isNotEmpty()) &&
            held <= MULTI_TAP_MS && others.all { it.travel <= TAP_TRAVEL_MM * unitsPerMm }
        ) {
            others.forEach { it.noTap = true }
            press(RIGHT, Hold.PAD)
            release()
            out.note("pad tap right click ${held}ms")
        }
        if (others.isEmpty()) {
            if (hold == Hold.DRAG) release()
        } else {
            settleUntil = time + SETTLE_MS
        }
    }

    private fun tap(time: Long, note: String) {
        press(LEFT, Hold.TAP)
        deadline = time + DRAG_WINDOW_MS
        out.note(note)
    }

    private fun press(button: Int, by: Hold) {
        heldButton = button
        hold = by
        out.button(button, true)
    }

    private fun release() {
        deadline = 0L
        if (hold == Hold.NONE) return
        hold = Hold.NONE
        out.button(heldButton, false)
        heldButton = 0
    }

    private fun slide(time: Long) {
        if (contacts.isEmpty()) return
        val dx: Float
        val dy: Float
        val scroll = contacts.size == 2 && hold == Hold.NONE
        if (scroll) {
            dx = contacts.values.map { it.dx }.average().toFloat()
            dy = contacts.values.map { it.dy }.average().toFloat()
        } else {
            val c = contacts.values.maxByOrNull { abs(it.dx) + abs(it.dy) }!!
            dx = c.dx
            dy = c.dy
        }
        val gain = pxPerUnit * acceleration(time, hypot(dx, dy) * pxPerUnit)
        if (time < settleUntil) return
        if (scroll) {
            if (maxFingers == 2) scroll(dx, dy, gain)
            return
        }
        if (contacts.size > 1 && hold == Hold.NONE) return
        val c = contacts.values.first()
        if (!c.moving) {
            // Ignore the small shift of a finger that is only tapping.
            val far = contacts.values.any { it.travel > JITTER_MM * unitsPerMm }
            if (!far) return
            c.moving = true
            if (hold == Hold.DRAG) out.note("pad drag")
        }
        if (dx != 0f || dy != 0f) out.move(dx * gain * cursorSpeed, dy * gain * cursorSpeed)
    }

    private fun scroll(dx: Float, dy: Float, gain: Float) {
        sumX += dx
        sumY += dy
        if (!scrolling) {
            if (hypot(sumX, sumY) <= TAP_TRAVEL_MM * unitsPerMm) return
            scrolling = true
            contacts.values.forEach { it.noTap = true }
        }
        if (vertical == null) vertical = abs(sumY) >= abs(sumX)
        if (vertical == true) accY += dy * gain else accX += dx * gain
        val v = (accY / scrollStepPx).toInt()
        val h = (accX / scrollStepPx).toInt()
        if (v == 0 && h == 0) return
        accY -= v * scrollStepPx
        accX -= h * scrollStepPx
        out.scroll(
            h.coerceIn(-MAX_STEPS_PER_FRAME, MAX_STEPS_PER_FRAME),
            v.coerceIn(-MAX_STEPS_PER_FRAME, MAX_STEPS_PER_FRAME)
        )
        out.note("pad scroll ${if (v != 0) "v" else "h"}")
    }

    /** Bluetooth pads deliver frames in uneven bursts, so the speed is averaged over a window. */
    private fun acceleration(time: Long, distance: Float): Float {
        speed.addLast(Pair(time, distance))
        while (time - speed.first().first > SPEED_WINDOW_MS) speed.removeFirst()
        val span = max(time - speed.first().first, 25L)
        val v = speed.sumOf { it.second.toDouble() }.toFloat() * 1000f / span
        return when {
            v <= SPEED_LOW -> 1f
            v >= SPEED_HIGH -> ACCELERATION
            else -> 1f + (v - SPEED_LOW) / (SPEED_HIGH - SPEED_LOW) * (ACCELERATION - 1f)
        }
    }
}
