package com.guny90.reader

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSettingsTest {
    @After fun dayMode() {
        Ink.night = false
    }

    @Test fun defaults() {
        val s = ReaderSettings(MemoryPrefs(), canJustify = true)
        assertEquals(20, s.fontSp)
        assertEquals(0, s.fontIndex)
        assertEquals(1, s.lineSpacing)
        assertEquals(1, s.paragraphSpacing)
        assertEquals(1, s.marginIndex)
        assertFalse(s.justify)
        assertTrue(s.showPictures)
        assertTrue(s.grayPictures)
        assertFalse(s.night)
        assertTrue(s.invertPdfAtNight)
        assertFalse(s.turnUpDown)
        assertEquals(1f, s.speechRate)
        assertEquals(OneWord.DICTIONARY, s.oneWordAction)
        assertEquals(SeveralWords.TRANSLATE, s.severalWordsAction)
    }

    @Test fun changesAreSavedUnderTheOldKeys() {
        val prefs = MemoryPrefs()
        ReaderSettings(prefs, canJustify = true).apply {
            fontSp = 28
            fontIndex = 1
            lineSpacing = 3
            paragraphSpacing = 0
            marginIndex = 2
            justify = true
            showPictures = false
            grayPictures = false
            invertPdfAtNight = false
            turnUpDown = true
            speechRate = 1.5f
            oneWordAction = OneWord.ASK
            severalWordsAction = SeveralWords.COPY
        }
        assertEquals(
            mapOf(
                "font_sp" to 28, "font" to 1, "line_spacing" to 3, "paragraph_spacing" to 0, "margin" to 2,
                "justify" to true, "pictures" to false, "gray_pictures" to false, "night_invert_pdf" to false,
                "turn_up_down" to true, "speech_rate" to 1.5f, "one_word_action" to "ASK",
                "several_words_action" to "COPY",
            ),
            prefs.map,
        )
        val again = ReaderSettings(prefs, canJustify = true)
        assertEquals(28, again.fontSp)
        assertEquals(3, again.lineSpacing)
        assertTrue(again.justify)
        assertEquals(OneWord.ASK, again.oneWordAction)
        assertEquals(SeveralWords.COPY, again.severalWordsAction)
    }

    @Test fun nightModeSetsInk() {
        val prefs = MemoryPrefs()
        val s = ReaderSettings(prefs, canJustify = true)
        s.night = true
        assertTrue(Ink.night)
        assertEquals(true, prefs.map["night"])
        assertTrue(s.invertPictures)
        s.invertPdfAtNight = false
        assertFalse(s.invertPictures)

        Ink.night = false
        ReaderSettings(prefs, canJustify = true) // read at start
        assertTrue(Ink.night)
    }

    @Test fun outOfRangeValuesFallBack() {
        val prefs = MemoryPrefs()
        prefs.edit().putInt("font", 99).putInt("line_spacing", -1).putInt("margin", 7)
            .putString("one_word_action", "GONE").apply()
        val s = ReaderSettings(prefs, canJustify = true)
        assertEquals(Fonts.names.lastIndex, s.fontIndex)
        assertEquals(0, s.lineSpacing)
        assertEquals(Pages.MARGINS.lastIndex, s.marginIndex)
        assertEquals(OneWord.DICTIONARY, s.oneWordAction)
    }

    @Test fun noJustifyWithoutSupport() {
        val prefs = MemoryPrefs()
        prefs.edit().putBoolean("justify", true).apply()
        assertFalse(ReaderSettings(prefs, canJustify = false).justify)
        assertTrue(ReaderSettings(prefs, canJustify = true).justify)
    }
}
