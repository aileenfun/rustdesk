package com.carriez.flutter_hbb

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowInsets
import androidx.annotation.RequiresApi

/**
 * Push-to-talk with the tablet's own input method. No API starts the voice input of another
 * app's keyboard, so while the shortcut is held this opens the soft keyboard and holds a
 * simulated finger on its space bar, which is how WeChat Input and others start listening.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class VoiceKey(private val service: AccessibilityService) {
    private companion object {
        const val TAG = "VoiceKey"
        const val POLL_MS = 50L
        /** The keyboard slides in after its insets are reported. */
        const val SETTLE_MS = 300L
        const val OPEN_TIMEOUT_MS = 4000L
        /** Length of one piece of the hold, so also the longest delay after a release. */
        const val SEGMENT_MS = 150L
        /** Space bar, as a part of the keyboard's size. In both the split and the full layout. */
        const val SPACE_X = 0.37f
        const val SPACE_Y = 0.853f
    }

    private val handler = Handler(Looper.getMainLooper())
    private var activity: MainActivity? = null
    private var waited = 0L
    private var visibleFor = 0L
    private var touching = false
    private var x = 0f
    private var y = 0f

    /** Changes with every press, so callbacks of an earlier one are ignored. */
    private var press = 0

    /** True while the shortcut is held. */
    var held = false
        private set

    private val waitForKeyboard = object : Runnable {
        override fun run() {
            val a = activity ?: return
            val height = keyboardHeight(a)
            visibleFor = if (height > 0) visibleFor + POLL_MS else 0
            waited += POLL_MS
            when {
                visibleFor > SETTLE_MS -> touch(a, height)
                waited > OPEN_TIMEOUT_MS -> {
                    Log.w(TAG, "no keyboard")
                    finish("cancel")
                }
                else -> handler.postDelayed(this, POLL_MS)
            }
        }
    }

    fun down(target: MainActivity) {
        if (held) return
        // The previous finger may still be lifting.
        if (touching) return
        held = true
        press++
        activity = target
        waited = 0
        visibleFor = 0
        notifyFlutter("start")
        handler.removeCallbacks(waitForKeyboard)
        handler.postDelayed(waitForKeyboard, POLL_MS)
    }

    fun up() {
        if (!held) return
        held = false
        // While touching, the next piece of the hold lifts the finger. Without an activity
        // this press already ended by itself.
        if (!touching && activity != null) finish("cancel")
    }

    private fun keyboardHeight(a: MainActivity): Int {
        val insets = a.window.decorView.rootWindowInsets ?: return 0
        if (!insets.isVisible(WindowInsets.Type.ime())) return 0
        return insets.getInsets(WindowInsets.Type.ime()).bottom
    }

    private fun touch(a: MainActivity, height: Int) {
        val decor = a.window.decorView
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        x = origin[0] + decor.width * SPACE_X
        y = origin[1] + decor.height - height * (1 - SPACE_Y)
        touching = true
        segment(null, press)
    }

    private fun segment(previous: GestureDescription.StrokeDescription?, id: Int) {
        val path = Path().apply { moveTo(x, y) }
        val more = held
        val stroke = previous?.continueStroke(path, 0, SEGMENT_MS, more)
            ?: GestureDescription.StrokeDescription(path, 0, SEGMENT_MS, more)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) {
                if (id != press) return
                if (more) segment(stroke, id) else finish("end")
            }

            override fun onCancelled(description: GestureDescription?) {
                Log.w(TAG, "touch cancelled")
                if (id == press) finish("end")
            }
        }
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        if (!service.dispatchGesture(gesture, callback, handler)) {
            Log.w(TAG, "touch refused")
            finish("cancel")
        }
    }

    private fun finish(state: String) {
        handler.removeCallbacks(waitForKeyboard)
        touching = false
        notifyFlutter(state)
        activity = null
    }

    private fun notifyFlutter(state: String) {
        MainActivity.flutterMethodChannel?.invokeMethod("voice_key", state)
    }
}
