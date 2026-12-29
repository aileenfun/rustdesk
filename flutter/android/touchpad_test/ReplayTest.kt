package com.carriez.flutter_hbb

import java.io.File
import kotlin.system.exitProcess

/**
 * Replays touchpad contacts recorded on a HarmonyOS 4.2 tablet (1536x768, 17 units/mm).
 * Each line is: milliseconds, pad pressed, then slot:x:y for every finger on the pad.
 */
private class Recorder : TouchpadGestures.Output {
    var now = 0L
    val log = ArrayList<Pair<Long, String>>()
    var held = 0
    var draggedPx = 0f
    val drags = ArrayList<Float>()
    override fun move(dx: Float, dy: Float) {
        if (held != 0) draggedPx += Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        log.add(now to if (held == 0) "move" else "dragmove")
    }
    override fun button(button: Int, down: Boolean) {
        check(down == (held == 0)) { "unbalanced button at $now" }
        if (down) draggedPx = 0f else if (draggedPx > 50f) drags.add(draggedPx)
        held = if (down) button else 0
        if (down) log.add(now to if (button == TouchpadGestures.RIGHT) "right" else "left")
    }
    override fun scroll(h: Int, v: Int) { log.add(now to "scroll") }
    override fun note(text: String) { println("$now $text") }
}

fun main(args: Array<String>) {
    val out = Recorder()
    val g = TouchpadGestures(out, 17f, 1.56f, 36f)
    fun advance(t: Long) {
        if (g.deadline != 0L && g.deadline <= t) { out.now = g.deadline; g.onTime(g.deadline) }
        out.now = t
    }
    for (line in File(args[0]).readLines()) {
        val p = line.split(',')
        val t = p[0].toLong()
        advance(t)
        g.frame(t, p.drop(2).map { val v = it.split(':'); TouchpadGestures.Finger(v[0].toInt(), v[1].toFloat(), v[2].toFloat()) }, p[1] == "1")
    }
    advance(Long.MAX_VALUE / 2)

    var bad = 0
    fun expect(name: String, want: Any, got: Any) {
        println("${if (want == got) "ok  " else "FAIL"} $name: want $want, got $got")
        if (want != got) bad++
    }
    fun count(kind: String, from: Int, to: Int) = out.log.count { it.second == kind && it.first in from..to }
    expect("glides: clicks", 0, count("left", 0, 5000) + count("right", 0, 5000))
    expect("one-finger taps -> left", 3, count("left", 5001, 10000))
    expect("two-finger taps -> right", 14, count("right", 10001, 32000))
    expect("rest one finger, tap the other -> right", 27, count("right", 32001, 62000))
    expect("same part: left", 0, count("left", 10001, 62000))
    expect("same part: scroll", 0, count("scroll", 10001, 62000))
    // Seven taps followed by a slide: three waited about 0.5 s (too late), four were drags.
    expect("tap, touch again, slide: presses", 7, count("left", 62001, 85000))
    expect("tap, touch again, slide: drags", 4, out.drags.size)
    expect("scroll part: clicks", 0, count("left", 85001, 96500) + count("right", 85001, 96500))
    expect("scroll part: scrolls", true, count("scroll", 85001, 96500) > 20)
    expect("pad presses -> left", 4, count("left", 96501, 200000))
    expect("nothing left pressed", 0, out.held)

    // Not in the recording: double tap, drag timing, and pressing with two fingers.
    fun click(t: Long) { advance(t); g.frame(t, listOf(TouchpadGestures.Finger(0, 500f, 300f)), false); advance(t + 40); g.frame(t + 40, emptyList(), false) }
    val base = 1_000_000L
    g.onTime(base); out.log.clear()
    click(base); click(base + 200); advance(base + 1000)
    expect("double tap -> two clicks", 2, out.log.count { it.second == "left" })
    out.log.clear()
    val two = listOf(TouchpadGestures.Finger(0, 500f, 300f), TouchpadGestures.Finger(1, 800f, 300f))
    g.frame(base + 2000, two, false); g.frame(base + 2050, two, true)
    g.frame(base + 2150, two, false); g.frame(base + 2200, emptyList(), false)
    expect("press with two fingers -> right only", listOf("right"), out.log.map { it.second })
    expect("nothing left pressed", 0, out.held)

    // The speed setting scales the cursor and nothing else.
    fun glide(speed: Float): Float {
        var px = 0f
        val o = object : TouchpadGestures.Output {
            override fun move(dx: Float, dy: Float) { px += dx }
            override fun button(button: Int, down: Boolean) {}
            override fun scroll(h: Int, v: Int) {}
            override fun note(text: String) {}
        }
        val p = TouchpadGestures(o, 17f, 1.56f, 36f).apply { cursorSpeed = speed }
        for (i in 0..20) p.frame(1000L + i * 20, listOf(TouchpadGestures.Finger(0, 300f + i * 10, 300f)), false)
        return px
    }
    expect("half speed -> half distance", true, Math.abs(glide(1f) / 2 - glide(0.5f)) < 0.01f && glide(1f) > 0f)
    if (bad != 0) exitProcess(1)
}
