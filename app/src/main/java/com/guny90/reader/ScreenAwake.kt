package com.guny90.reader

import android.os.Handler
import android.view.Window
import android.view.WindowManager

/**
 * Keeps the screen on while you read: the phone's screen timeout (often 30 s) is shorter than
 * a page. After [AWAKE_MS] without turning a page, the usual timeout applies again, unless
 * [held] (reading aloud, which the timeout would stop).
 */
class ScreenAwake(private val window: Window, private val handler: Handler, private val held: () -> Boolean) {

    private val allowScreenOff = Runnable {
        if (!held()) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** A page was turned: the screen stays on for [AWAKE_MS] more. */
    fun stayAwake() {
        // Only when it's off: setting a window flag lays out the whole window again, on every page turn.
        if (window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON == 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        handler.removeCallbacks(allowScreenOff)
        handler.postDelayed(allowScreenOff, AWAKE_MS)
    }

    /** The screen stays on until [stayAwake] is called again (with [held] false by then). */
    fun keepOn() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handler.removeCallbacks(allowScreenOff)
    }

    private companion object {
        /** How long the screen stays on after the last page turn. */
        const val AWAKE_MS = 5 * 60 * 1000L
    }
}
