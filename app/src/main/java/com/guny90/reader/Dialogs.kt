package com.guny90.reader

import android.app.AlertDialog
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast

/** Dialogs and toasts made for e-ink: no animation, no dimming, and night colors at night. */
class Dialogs(private val context: Context) {

    fun builder(): AlertDialog.Builder =
        if (Ink.night) AlertDialog.Builder(context, R.style.Theme_Reader_Dialog_Night) else AlertDialog.Builder(context)

    /**
     * Shows a dialog without animation or gray dimming (each costs an extra e-ink refresh).
     * With [back], the Back button or gesture closes it and calls [back] (to show the menu it
     * was opened from); tapping outside still closes it altogether.
     */
    fun show(builder: AlertDialog.Builder, back: (() -> Unit)? = null): AlertDialog {
        val dialog = builder.create()
        dialog.window?.apply {
            setWindowAnimations(0)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            if (Ink.night) {
                // Black on a black page: a thin border shows where the dialog is (it has no visible shadow).
                val dp = context.resources.displayMetrics.density
                setBackgroundDrawable(InsetDrawable(GradientDrawable().apply {
                    setColor(Ink.paper)
                    setStroke((1 * dp).toInt().coerceAtLeast(1), Ink.text)
                    cornerRadius = 2 * dp
                }, (16 * dp).toInt()))
            }
        }
        dialog.show()
        if (back != null) onBack(dialog, back)
        return dialog
    }

    private fun onBack(dialog: AlertDialog, back: () -> Unit) {
        var done = false
        fun goUp() {
            if (done) return
            done = true
            dialog.dismiss()
            back()
        }
        // Android 13+ with the back gesture: registered after show(), so it runs instead of the dialog's own.
        if (Build.VERSION.SDK_INT >= 33) {
            dialog.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            ) { goUp() }
        }
        // Older versions, and the Back key.
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_BACK) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) goUp()
            true
        }
    }

    fun message(title: String, message: String) {
        show(builder().setTitle(title).setMessage(message).setPositiveButton("OK", null))
    }

    fun list(title: String, items: List<String>, onCancel: (() -> Unit)? = null, onPick: (Int) -> Unit) {
        val builder = builder()
            .setTitle(title)
            .setItems(items.toTypedArray()) { _, which -> onPick(which) }
        if (onCancel != null) builder.setOnCancelListener { onCancel() }
        show(builder)
    }

    fun toast(text: String, long: Boolean = false) {
        Toast.makeText(context, text, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
}
