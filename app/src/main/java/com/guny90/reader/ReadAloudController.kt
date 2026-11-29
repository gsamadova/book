package com.guny90.reader

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.view.View
import java.util.Locale

/**
 * Reading the book aloud: starts at the top of the page, turns pages along with the voice,
 * goes on into the next chapter, and shows the sentence being read. Its [bar] sits under the
 * page. Main thread only.
 */
class ReadAloudController(
    private val context: Context,
    private val reader: Reader,
    private val pageView: PageView,
    private val settings: ReaderSettings,
    private val dialogs: Dialogs,
    private val awake: ScreenAwake,
    private val handler: Handler,
) {
    private var speech: ReadAloud? = null
    /** The read-aloud bar is shown (playing or paused). */
    var active = false
        private set
    /** The voice is reading (not paused). */
    var speaking = false
        private set
    /** The sentence being (or last) read, in the current chapter. */
    private var spokenRange: IntRange? = null
    /** Start speaking at the top of the page once the chapter being loaded is shown. */
    private var speakAfterLoad = false

    val hasEngine by lazy {
        context.packageManager.queryIntentServices(Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0).isNotEmpty()
    }

    val bar = ReadAloudBar(
        context,
        onPlayPause = { if (speaking) pause() else resume() },
        onRate = ::changeRate,
        onStop = ::stop,
    ).also { it.show(speaking, settings.speechRate) }

    private fun speech(): ReadAloud = speech ?: ReadAloud(context, speechListener).also {
        it.rate = settings.speechRate
        speech = it
    }

    fun start() {
        if (!hasEngine) return dialogs.message("Read aloud", ReadAloud.NO_ENGINE)
        if (reader.pages == null) return
        active = true
        spokenRange = null
        bar.visibility = View.VISIBLE
        resume()
    }

    /** Play: continues the current sentence if it's on this page, else starts at the top of the page. */
    private fun resume() {
        val p = reader.pages ?: return
        speaking = true
        awake.keepOn() // the screen timeout would stop it
        updateBar()
        if (reader.loading) {
            speakAfterLoad = true
            return
        }
        val spoken = spokenRange
        speakFrom(if (spoken != null && p.pageForOffset(spoken.first) == reader.page) spoken.first else p.offsetOf(reader.page))
    }

    private fun speakFrom(offset: Int) {
        val text = reader.chapterText ?: return
        // Footnote markers ("[1]") would be read out as numbers: blank them, keeping the offsets.
        val markers = HtmlText.noteMarkers(text)
        val speakable = if (markers.isEmpty()) text else StringBuilder(text).apply {
            for (r in markers) for (i in r) setCharAt(i, ' ')
        }
        speech().start(speakable, offset, reader.bookLocale())
    }

    fun pause() {
        speaking = false
        speakAfterLoad = false
        handler.removeCallbacks(restartAtNewRate)
        speech?.stop()
        awake.stayAwake()
        updateBar()
    }

    fun stop() {
        if (!active) return
        pause()
        active = false
        spokenRange = null
        pageView.setSpoken(null)
        bar.visibility = View.GONE
    }

    /** Says one word, e.g. from the dictionary popup. */
    fun speakWord(word: String) {
        speech().speakWord(word, reader.bookLocale())
    }

    fun shutdown() {
        speech?.shutdown()
    }

    /** Night mode changed: the bar's buttons take their colors when built. */
    fun recolor() {
        bar.build()
    }

    // ---------------------------------------------------------------- following the reader

    /** The chapter's text is replaced: the sentence's offsets belong to another chapter. */
    fun onChapterTextReplaced() {
        if (spokenRange != null) {
            spokenRange = null
            pageView.setSpoken(null, redraw = false)
        }
    }

    /** While reading aloud, a re-layout (e.g. the bar appearing) keeps the spoken sentence in view. */
    fun offsetToShow(at: Int): Int {
        val spoken = spokenRange
        return if (speaking && !speakAfterLoad && spoken != null) spoken.first else at
    }

    fun onChapterShown() {
        if (speakAfterLoad) {
            speakAfterLoad = false
            if (speaking) speakFrom(reader.pageStart())
        }
    }

    private val speechListener = object : ReadAloud.Listener {
        override fun onSentence(range: IntRange) {
            if (!speaking) return
            spokenRange = range
            reader.turnPageTo(range.first)
            pageView.setSpoken(range)
        }

        override fun onProgress(offset: Int) {
            if (speaking) reader.turnPageTo(offset) // a sentence continuing on the next page
        }

        override fun onChapterEnd() {
            if (!speaking) return
            val b = reader.book ?: return
            if (reader.chapter + 1 < b.spine.size) {
                speakAfterLoad = true
                reader.loadChapter(reader.chapter + 1, 0)
            } else {
                stop()
                dialogs.message("Read aloud", "End of the book.")
            }
        }

        override fun onError(message: String) {
            pause()
            dialogs.message("Read aloud", message)
        }

        override fun onMissingVoice(locale: Locale, downloadable: Boolean) {
            val language = locale.getDisplayLanguage(Locale.ENGLISH).ifEmpty { locale.toString() }
            val message = if (downloadable) {
                "The $language voice isn't downloaded, so reading may need the internet or may not work.\n\n" +
                    "Download it in the text-to-speech settings (engine settings → Install voice data)."
            } else {
                "The text-to-speech engine has no $language voice, so another voice is used."
            }
            dialogs.show(
                dialogs.builder()
                    .setTitle("Read aloud")
                    .setMessage(message)
                    .setPositiveButton("Voice settings") { _, _ -> openSpeechSettings() }
                    .setNegativeButton("OK", null)
            )
        }
    }

    private fun openSpeechSettings() {
        try {
            context.startActivity(Intent(ReadAloud.SETTINGS_ACTION))
        } catch (e: Exception) {
            dialogs.message("Read aloud", "Open Settings → Accessibility (or Language & input) → Text-to-speech output.")
        }
    }

    // ---------------------------------------------------------------- speed

    private fun changeRate(delta: Float) {
        val rate = ((settings.speechRate + delta) * 10).let { Math.round(it) / 10f }.coerceIn(0.5f, 3f)
        if (rate == settings.speechRate) return
        settings.speechRate = rate
        speech?.rate = rate
        updateBar()
        // Already queued sentences keep the old speed: after a short pause in the presses,
        // restart the current sentence at the new speed.
        if (speaking) {
            handler.removeCallbacks(restartAtNewRate)
            handler.postDelayed(restartAtNewRate, 700)
        }
    }

    private val restartAtNewRate = Runnable {
        val spoken = spokenRange
        if (speaking && !reader.loading && spoken != null) speakFrom(spoken.first)
    }

    private fun updateBar() {
        bar.show(speaking, settings.speechRate)
    }
}
