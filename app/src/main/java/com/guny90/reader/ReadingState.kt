package com.guny90.reader

import android.content.SharedPreferences

/**
 * What this device remembers about each book: where you are, how much is read, and the
 * dictionary chosen for it. A book is known by its title and file size ([idOf]), as before the
 * library existed, so positions saved by older versions still apply.
 *
 * This is the one place that knows how that state is stored (in [prefs] for now), so moving
 * it to a database, e.g. when highlights need one, changes only this class.
 */
class ReadingState(private val prefs: SharedPreferences) {

    /** Where a book was left: a chapter (spine index) and a character offset in it. For a PDF, the page and 0. */
    data class Position(val chapter: Int, val offset: Int)

    fun idOf(title: String, fileLength: Long): Int = (title + "|" + fileLength).hashCode()

    /** Null if the book was never opened on this device. */
    fun position(id: Int): Position? {
        val parts = prefs.getString("pos_$id", null)?.split(':') ?: return null
        return Position(parts.getOrNull(0)?.toIntOrNull() ?: 0, parts.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    /** Saves the position and the [percent] read, shown in the Library. */
    fun save(id: Int, position: Position, percent: Int) {
        prefs.edit()
            .putString("pos_$id", "${position.chapter}:${position.offset}")
            .putInt("pct_$id", percent)
            .apply()
    }

    /** The percentage read when the book was last open; null if unknown. */
    fun percent(id: Int): Int? = if (prefs.contains("pct_$id")) prefs.getInt("pct_$id", 0) else null

    /** The id of the dictionary chosen for the book, if one was. */
    fun dictionary(id: Int): String? = prefs.getString("dict_$id", null)

    fun setDictionary(id: Int, dictionaryId: String) {
        prefs.edit().putString("dict_$id", dictionaryId).apply()
    }
}
