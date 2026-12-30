package com.carriez.flutter_hbb

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.lang.ref.WeakReference

/**
 * Sends keyboard shortcuts that the system would take for itself (Alt+F4, Alt+Tab, the
 * Windows key) to the remote computer. It asks to filter keys and to perform touches, the
 * latter only to hold the keyboard's space bar while Alt+V is held (see [VoiceKey]). It
 * cannot read the screen, and it takes keys only while a remote session is in front.
 */
class SessionKeyService : AccessibilityService() {
    companion object {
        private const val SCAN_CTRL_LEFT = 29
        private var target: WeakReference<MainActivity>? = null

        fun setTarget(activity: MainActivity?) {
            target = activity?.let { WeakReference(it) }
        }
    }

    /** Keys whose press went to the session; their release has to follow. */
    private val taken = HashMap<Int, WeakReference<MainActivity>>()

    /** Alt keys the session believes to be down, by id. */
    private val alts = HashMap<Int, KeyEvent>()

    /** Keys kept from both the session and the system until their release. */
    private val swallowed = HashSet<Int>()

    private val voice by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) VoiceKey(this) else null
    }
    private var voiceId = 0

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val id = event.scanCode.takeIf { it != 0 } ?: -event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            if (swallowed.remove(id)) {
                if (id == voiceId || isAlt(event.keyCode)) stopVoice()
                return true
            }
            alts.remove(id)
            val activity = taken.remove(id) ?: return false
            activity.get()?.dispatchKeyEvent(translate(event))
            return true
        }
        if (swallowed.contains(id)) return true
        val activity = target?.get()
        if (activity != null && activity.hasWindowFocus() && isVoiceKey(event)) {
            releaseAlt(activity, event)
            swallowed.add(id)
            voiceId = id
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) voice?.down(activity)
            return true
        }
        if (voiceHeld()) {
            // Typing now would reach the keyboard while it listens.
            if (taken.containsKey(id)) return true
            swallowed.add(id)
            return true
        }
        if (activity == null || !activity.hasWindowFocus() || !wanted(event)) {
            // A repeat of a key we took must not reach the system half way through.
            return taken.containsKey(id)
        }
        taken[id] = WeakReference(activity)
        if (isAlt(event.keyCode)) alts[id] = event
        activity.dispatchKeyEvent(translate(event))
        return true
    }

    private fun isAlt(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT

    private fun isVoiceKey(event: KeyEvent): Boolean =
        voice != null && event.deviceId > 0 && event.keyCode == KeyEvent.KEYCODE_V &&
            event.repeatCount == 0 && event.isAltPressed && !event.isCtrlPressed &&
            !event.isShiftPressed && !event.isMetaPressed

    private fun voiceHeld(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && voice?.held == true

    private fun stopVoice() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) voice?.up()
    }

    /**
     * Lets the session release Alt before the text arrives. Windows moves the focus to the
     * menu bar when Alt is pressed and released alone, so Ctrl is tapped in between.
     */
    private fun releaseAlt(activity: MainActivity, now: KeyEvent) {
        if (alts.isEmpty()) return
        val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        fun send(like: KeyEvent, action: Int, keyCode: Int, scanCode: Int, meta: Int) {
            activity.dispatchKeyEvent(KeyEvent(
                now.eventTime, now.eventTime, action, keyCode, 0, meta,
                like.deviceId, scanCode, like.flags, like.source
            ))
        }
        send(now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, SCAN_CTRL_LEFT, alt or ctrl)
        send(now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, SCAN_CTRL_LEFT, alt)
        for ((id, down) in alts) {
            send(down, KeyEvent.ACTION_UP, down.keyCode, down.scanCode, 0)
            taken.remove(id)
            swallowed.add(id)
        }
        alts.clear()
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

    override fun onUnbind(intent: Intent?): Boolean {
        stopVoice()
        return super.onUnbind(intent)
    }
}
