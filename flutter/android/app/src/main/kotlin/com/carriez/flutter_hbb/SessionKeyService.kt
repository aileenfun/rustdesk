package com.carriez.flutter_hbb

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.lang.ref.WeakReference

/**
 * Sends keyboard shortcuts that the system would take for itself (Alt+F4, Alt+Tab, the
 * Windows key) to the remote computer. It only asks to filter keys: it cannot read the
 * screen, and it takes keys only while a remote session is in front.
 */
class SessionKeyService : AccessibilityService() {
    companion object {
        private var target: WeakReference<MainActivity>? = null

        fun setTarget(activity: MainActivity?) {
            target = activity?.let { WeakReference(it) }
        }
    }

    /** Keys whose press went to the session; their release has to follow. */
    private val taken = HashMap<Int, WeakReference<MainActivity>>()

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val id = event.scanCode.takeIf { it != 0 } ?: -event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            val activity = taken.remove(id) ?: return false
            activity.get()?.dispatchKeyEvent(translate(event))
            return true
        }
        val activity = target?.get()
        if (activity == null || !activity.hasWindowFocus() || !wanted(event)) {
            // A repeat of a key we took must not reach the system half way through.
            return taken.containsKey(id)
        }
        taken[id] = WeakReference(activity)
        activity.dispatchKeyEvent(translate(event))
        return true
    }

    private fun wanted(event: KeyEvent): Boolean =
        event.deviceId > 0 && (event.isAltPressed || event.isMetaPressed || when (event.keyCode) {
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_HOME -> true
            else -> false
        })

    /** Tablet keyboards have a Home key where Esc belongs. */
    private fun translate(e: KeyEvent): KeyEvent =
        if (e.keyCode != KeyEvent.KEYCODE_HOME) e
        else KeyEvent(
            e.downTime, e.eventTime, e.action, KeyEvent.KEYCODE_ESCAPE, e.repeatCount,
            e.metaState, e.deviceId, 1, e.flags, e.source
        )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}
}
