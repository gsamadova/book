package com.guny90.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadingStateTest {
    private val prefs = MemoryPrefs()
    private val state = ReadingState(prefs)

    @Test fun unknownBook() {
        val id = state.idOf("Beloved", 1234)
        assertNull(state.position(id))
        assertNull(state.percent(id))
        assertNull(state.dictionary(id))
    }

    @Test fun savesPositionAndPercent() {
        val id = state.idOf("Beloved", 1234)
        state.save(id, ReadingState.Position(3, 4567), 37)
        assertEquals(ReadingState.Position(3, 4567), state.position(id))
        assertEquals(37, state.percent(id))
        // Another book (or the same title with another file) is kept apart.
        assertNull(state.position(state.idOf("Beloved", 1235)))
    }

    /** Positions saved by earlier versions, under their keys, still open where you left off. */
    @Test fun readsTheKeysOfEarlierVersions() {
        val key = ("Beloved|1234").hashCode()
        prefs.edit().putString("pos_$key", "5:120").putInt("pct_$key", 12).putString("dict_$key", "sjp").apply()
        val id = state.idOf("Beloved", 1234)
        assertEquals(ReadingState.Position(5, 120), state.position(id))
        assertEquals(12, state.percent(id))
        assertEquals("sjp", state.dictionary(id))
    }

    @Test fun pdfPositionHasNoOffset() {
        val key = ("Paper|99").hashCode()
        prefs.edit().putString("pos_$key", "41").apply()
        assertEquals(ReadingState.Position(41, 0), state.position(state.idOf("Paper", 99)))
    }

    @Test fun dictionaryPerBook() {
        val a = state.idOf("A", 1)
        state.setDictionary(a, "sjp")
        assertEquals("sjp", state.dictionary(a))
        assertNull(state.dictionary(state.idOf("B", 1)))
    }
}
