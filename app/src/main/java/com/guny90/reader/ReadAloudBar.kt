package com.guny90.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * The read-aloud bar under the page: Pause/Play, Slower, speed, Faster, Stop. Plain bordered
 * buttons, like the dictionary popup. Hidden until reading aloud starts.
 */
@SuppressLint("ViewConstructor")
class ReadAloudBar(
    context: Context,
    private val onPlayPause: () -> Unit,
    private val onRate: (delta: Float) -> Unit,
    private val onStop: () -> Unit,
) : LinearLayout(context) {
    private lateinit var playButton: TextView
    private lateinit var rateLabel: TextView
    private var speaking = false
    private var rate = 1f

    init {
        orientation = VERTICAL
        visibility = View.GONE
        build()
    }

    /** Builds the bar in the current [Ink] colors: again when night mode changes. */
    fun build() {
        removeAllViews()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        fun button(label: String, onClick: () -> Unit) = TextView(context).apply {
            text = label
            setTextColor(Ink.text)
            textSize = 16f
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(4), dp(10), dp(4), dp(10))
            background = GradientDrawable().apply {
                setColor(Ink.paper)
                setStroke(dp(1), Ink.text)
                cornerRadius = dp(4).toFloat()
            }
            setOnClickListener { onClick() }
        }
        playButton = button("Pause", onPlayPause)
        rateLabel = TextView(context).apply {
            setTextColor(Ink.text)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            val items = listOf(
                playButton to 1.3f,
                button("Slower") { onRate(-0.1f) } to 1f,
                rateLabel to 0.8f,
                button("Faster") { onRate(+0.1f) } to 1f,
                button("Stop", onStop) to 1f,
            )
            for ((i, item) in items.withIndex()) {
                addView(item.first, LayoutParams(0, WRAP_CONTENT, item.second).apply {
                    if (i > 0) marginStart = dp(8)
                })
            }
        }
        setBackgroundColor(Ink.paper)
        addView(View(context).apply { setBackgroundColor(Ink.text) }, MATCH_PARENT, dp(1))
        addView(row, MATCH_PARENT, WRAP_CONTENT)
        show(speaking, rate)
    }

    fun show(speaking: Boolean, rate: Float) {
        this.speaking = speaking
        this.rate = rate
        playButton.text = if (speaking) "Pause" else "Play"
        rateLabel.text = String.format(Locale.US, "%.1f×", rate)
    }
}
