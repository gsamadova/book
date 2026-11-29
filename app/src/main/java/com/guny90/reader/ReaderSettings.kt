package com.guny90.reader

import android.content.SharedPreferences
import android.os.Build

/** What selecting one word does on release; ASK shows the action list. */
enum class OneWord(val label: String) { DICTIONARY("Dictionary"), TRANSLATE("Google Translate"), ASK("Ask") }

/** What selecting several words does on release; ASK shows the action list. */
enum class SeveralWords(val label: String) { TRANSLATE("Google Translate"), COPY("Copy"), ASK("Ask") }

/**
 * The reader's settings, the same for every book. Read once from [prefs]; each change is saved
 * right away. Out-of-range values saved by an older version fall back to valid ones.
 * Main thread only.
 */
class ReaderSettings(
    private val prefs: SharedPreferences,
    /** Justified text needs Android 8. */
    private val canJustify: Boolean = Build.VERSION.SDK_INT >= 26,
) {
    var fontSp = prefs.getInt("font_sp", 20)
        set(value) { field = value; save { putInt("font_sp", value) } }

    /** Index into [Fonts.names]. */
    var fontIndex = prefs.getInt("font", 0).coerceIn(0, Fonts.names.lastIndex)
        set(value) { field = value; save { putInt("font", value) } }

    /** Index into [Pages.LINE_SPACINGS]. */
    var lineSpacing = prefs.getInt("line_spacing", 1).coerceIn(0, Pages.LINE_SPACINGS.lastIndex)
        set(value) { field = value; save { putInt("line_spacing", value) } }

    /** Index into [Pages.PARAGRAPH_SPACINGS]. */
    var paragraphSpacing = prefs.getInt("paragraph_spacing", 1).coerceIn(0, Pages.PARAGRAPH_SPACINGS.lastIndex)
        set(value) { field = value; save { putInt("paragraph_spacing", value) } }

    /** Index into [Pages.MARGINS]. */
    var marginIndex = prefs.getInt("margin", 1).coerceIn(0, Pages.MARGINS.lastIndex)
        set(value) { field = value; save { putInt("margin", value) } }

    var justify = prefs.getBoolean("justify", false) && canJustify
        set(value) { field = value; save { putBoolean("justify", value) } }

    var showPictures = prefs.getBoolean("pictures", true)
        set(value) { field = value; save { putBoolean("pictures", value) } }

    /** Pictures and PDF pages drawn in gray rather than their own colors. */
    var grayPictures = prefs.getBoolean("gray_pictures", true)
        set(value) { field = value; save { putBoolean("gray_pictures", value) } }

    /** Light text on black. Also sets [Ink.night], which the views draw with. */
    var night = prefs.getBoolean("night", false)
        set(value) { field = value; Ink.night = value; save { putBoolean("night", value) } }

    /** In night mode, PDF pages are inverted (good for text, odd for pictures). */
    var invertPdfAtNight = prefs.getBoolean("night_invert_pdf", true)
        set(value) { field = value; save { putBoolean("night_invert_pdf", value) } }

    /** Pages turn by tapping the top and bottom rather than the sides. */
    var turnUpDown = prefs.getBoolean("turn_up_down", false)
        set(value) { field = value; save { putBoolean("turn_up_down", value) } }

    var speechRate = prefs.getFloat("speech_rate", 1f)
        set(value) { field = value; save { putFloat("speech_rate", value) } }

    var oneWordAction = OneWord.entries.firstOrNull { it.name == prefs.getString("one_word_action", null) }
        ?: OneWord.DICTIONARY
        set(value) { field = value; save { putString("one_word_action", value.name) } }

    var severalWordsAction = SeveralWords.entries.firstOrNull { it.name == prefs.getString("several_words_action", null) }
        ?: SeveralWords.TRANSLATE
        set(value) { field = value; save { putString("several_words_action", value.name) } }

    init {
        Ink.night = night
    }

    /** Whether PDF pages and pictures are drawn inverted right now. */
    val invertPictures get() = night && invertPdfAtNight

    private inline fun save(change: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(change).apply()
    }
}
