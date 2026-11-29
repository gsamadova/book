package com.guny90.reader

import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import com.guny90.reader.dict.Dictionaries

/**
 * The menu, in the [sidebar]: the header (title, chapter, progress), then reading, the page's
 * look, setup, and the library, with sections (Text, Words, Sync, Contents) opening in place.
 * Changing a setting here applies it right away. Main thread only.
 */
class ReaderMenu(
    private val context: Context,
    private val sidebar: Sidebar,
    private val reader: Reader,
    private val settings: ReaderSettings,
    private val pageView: PageView,
    private val dictionaries: Dictionaries,
    private val readAloud: ReadAloudController,
    private val words: WordActions,
    private val sync: SyncController,
    private val library: LibraryController,
    private val dialogs: Dialogs,
    /** Night mode was switched: the screen's colors change. */
    private val onNightChanged: () -> Unit,
) {
    fun showMenu() {
        val b = reader.book
        val d = reader.pdf
        val rows = ArrayList<Sidebar.Row>()
        rows += header()
        val nightRow = Sidebar.Row.Item("Night mode", if (settings.night) "On" else "Off") { toggleNight(); showMenu() }
        val turnsRow = Sidebar.Row.Item("Page turns", if (settings.turnUpDown) "Top & bottom" else "Sides") {
            settings.turnUpDown = !settings.turnUpDown
            pageView.turnUpDown = settings.turnUpDown
            showMenu()
        }
        val wordsRow = Sidebar.Row.Item("Words", opens = true) { showWordsMenu() }
        val syncRow = Sidebar.Row.Item("Sync", opens = true) { showSyncMenu() }
        when {
            d != null -> {
                // Pages are pictures: no text settings or reading aloud, but words can be selected.
                rows += Sidebar.Row.Item("Colors", pictureColorsName()) { togglePictureColors(); showMenu() }
                if (settings.night) rows += Sidebar.Row.Item("Invert pages at night", if (settings.invertPdfAtNight) "On" else "Off") {
                    settings.invertPdfAtNight = !settings.invertPdfAtNight
                    applyPictureColors()
                    showMenu()
                }
                rows += nightRow
                rows += turnsRow
                rows += Sidebar.Row.Divider
                rows += wordsRow
                rows += syncRow
            }
            b != null -> {
                rows += if (readAloud.active) Sidebar.Row.Item("Stop reading aloud") { sidebar.hide(); readAloud.stop() }
                else Sidebar.Row.Item("Read aloud") { sidebar.hide(); readAloud.start() }
                rows += Sidebar.Row.Divider
                rows += Sidebar.Row.Stepper("Aa", "${settings.fontSp}", { changeFont(-2); showMenu() }, { changeFont(+2); showMenu() })
                rows += Sidebar.Row.Item("Text", opens = true) { showTextMenu() }
                rows += nightRow
                rows += turnsRow
                rows += Sidebar.Row.Divider
                rows += wordsRow
                rows += syncRow
            }
            else -> {
                rows += Sidebar.Row.Item("Dictionaries", opens = true) { showDictionaries(::showMenu, "Menu") }
                rows += syncRow
                rows += nightRow
                rows += turnsRow
            }
        }
        rows += Sidebar.Row.Divider
        rows += Sidebar.Row.Item("Library") { library.showLibrary() }
        sidebar.show(rows)
    }

    /** Title, then where you are and how much is read (tap: Contents, or Go to page for a PDF). */
    private fun header(): Sidebar.Row.Header {
        val d = reader.pdf
        if (d != null) {
            return Sidebar.Row.Header(
                d.title, "Page ${reader.pdfPage + 1} of ${d.pageCount}", { sidebar.hide(); showGoToPage() },
            )
        }
        val b = reader.book ?: return Sidebar.Row.Header("Book", null, null)
        return Sidebar.Row.Header(b.title, reader.chapterLabel(), ::showContents, "${reader.percentShown()}%")
    }

    /** Font, spacing, margins and pictures (the size is in the menu itself). */
    private fun showTextMenu() {
        val rows = ArrayList<Sidebar.Row>()
        rows += Sidebar.Row.Item("Font", Fonts.names[settings.fontIndex]) { chooseFont() }
        rows += Sidebar.Row.Item("Line spacing", Pages.LINE_SPACINGS[settings.lineSpacing].first) {
            chooseLayoutOption("Line spacing", Pages.LINE_SPACINGS.map { it.first }, settings.lineSpacing) {
                settings.lineSpacing = it
            }
        }
        rows += Sidebar.Row.Item("Paragraph spacing", Pages.PARAGRAPH_SPACINGS[settings.paragraphSpacing].first) {
            chooseLayoutOption("Paragraph spacing", Pages.PARAGRAPH_SPACINGS.map { it.first }, settings.paragraphSpacing) {
                settings.paragraphSpacing = it
            }
        }
        rows += Sidebar.Row.Item("Margins", Pages.MARGINS[settings.marginIndex].first) {
            chooseLayoutOption("Margins", Pages.MARGINS.map { it.first }, settings.marginIndex) {
                settings.marginIndex = it
                pageView.margin = marginPx(it)
            }
        }
        if (Build.VERSION.SDK_INT >= 26) rows += Sidebar.Row.Item("Justify", if (settings.justify) "On" else "Off") {
            settings.justify = !settings.justify
            reader.relayout()
            showTextMenu()
        }
        rows += Sidebar.Row.Item("Pictures", if (settings.showPictures) "On" else "Off") {
            settings.showPictures = !settings.showPictures
            reader.relayout() // same text either way: the position is kept
            showTextMenu()
        }
        if (settings.showPictures) {
            rows += Sidebar.Row.Item("Picture colors", pictureColorsName()) { togglePictureColors(); showTextMenu() }
        }
        sidebar.show(rows, "Menu", ::showMenu)
    }

    /** What selecting words does, and the dictionaries used for it. */
    private fun showWordsMenu() {
        val count = dictionaries.list().size
        sidebar.show(listOf(
            Sidebar.Row.Item("One word", settings.oneWordAction.label) {
                chooseOption("When one word is selected", OneWord.entries.map { it.label }, settings.oneWordAction.ordinal, ::showWordsMenu, "Words") {
                    settings.oneWordAction = OneWord.entries[it]
                }
            },
            Sidebar.Row.Item("Several words", settings.severalWordsAction.label) {
                chooseOption("When several words are selected", SeveralWords.entries.map { it.label }, settings.severalWordsAction.ordinal, ::showWordsMenu, "Words") {
                    settings.severalWordsAction = SeveralWords.entries[it]
                }
            },
            Sidebar.Row.Item("Dictionaries", if (count == 0) "none" else "$count", opens = true) {
                showDictionaries(::showWordsMenu, "Words")
            },
        ), "Menu", ::showMenu)
    }

    /** The dictionaries: tap one to remove it, or add more. Back returns to [parent] ([parentLabel]). */
    private fun showDictionaries(parent: () -> Unit, parentLabel: String) {
        val dicts = dictionaries.list()
        val rows = ArrayList<Sidebar.Row>()
        if (dicts.isEmpty()) rows += Sidebar.Row.Note("No dictionaries yet")
        for (dict in dicts) rows += Sidebar.Row.Item(dict.name, "${dict.words} words") {
            sidebar.hide()
            words.confirmRemove(dict) { showDictionaries(parent, parentLabel) }
        }
        rows += Sidebar.Row.Divider
        rows += Sidebar.Row.Item("Add…") { sidebar.hide(); words.pickDictionary() }
        sidebar.show(rows, parentLabel, parent)
    }

    private fun showSyncMenu() {
        sidebar.show(listOf(
            Sidebar.Row.Item("Reading position", sync.positionLabel) {
                sidebar.hide()
                sync.showPositionSettings(::showSyncMenu)
            },
            Sidebar.Row.Item("Books", sync.folderLabel) {
                sidebar.hide()
                sync.showFolderSettings(::showSyncMenu)
            },
        ), "Menu", ::showMenu)
    }

    /** The book's contents, the current chapter marked and in view; a tap goes there. */
    private fun showContents() {
        if (reader.book == null) return
        val entries = reader.contents()
        val current = reader.currentEntry(entries)
        val rows = entries.mapIndexed { i, entry ->
            Sidebar.Row.Item(entry.title, marked = i == current) {
                sidebar.hide()
                reader.goToEntry(entry)
            }
        }
        sidebar.show(rows, "Menu", ::showMenu, scrollTo = current)
    }

    private fun showGoToPage() {
        val d = reader.pdf ?: return
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val input = EditText(context).apply {
            hint = "1–${d.pageCount}"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val form = LinearLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input, MATCH_PARENT, WRAP_CONTENT)
        }
        fun go() {
            val number = input.text.toString().trim().toIntOrNull() ?: return
            reader.showPdfPage(number - 1)
        }
        val dialog = dialogs.show(
            dialogs.builder()
                .setTitle("Go to page")
                .setView(form)
                .setPositiveButton("Go") { _, _ -> go() }
                .setNegativeButton("Cancel", null),
            ::showMenu,
        )
        input.setOnEditorActionListener { _, _, _ ->
            dialog.dismiss()
            go()
            true
        }
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    // ---------------------------------------------------------------- choices

    private fun chooseFont() {
        chooseOption("Font", Fonts.names, settings.fontIndex, ::showTextMenu, "Text") { i ->
            if (i == settings.fontIndex) return@chooseOption
            settings.fontIndex = i
            reader.relayout()
        }
    }

    /** A text layout choice; the chapter is laid out again, keeping the position. */
    private fun chooseLayoutOption(title: String, names: List<String>, selected: Int, apply: (Int) -> Unit) {
        chooseOption(title, names, selected, ::showTextMenu, "Text") { i ->
            if (i == selected) return@chooseOption
            apply(i)
            reader.relayout()
        }
    }

    /** One of [names], [selected] marked; picking one runs [onPick], then goes [back] to its section ([backLabel]). */
    private fun chooseOption(
        title: String, names: List<String>, selected: Int, back: () -> Unit, backLabel: String, onPick: (Int) -> Unit,
    ) {
        val rows = ArrayList<Sidebar.Row>()
        rows += Sidebar.Row.Header(title, null, null)
        names.forEachIndexed { i, name ->
            rows += Sidebar.Row.Item(name, marked = i == selected) {
                onPick(i)
                back()
            }
        }
        sidebar.show(rows, backLabel, back)
    }

    // ---------------------------------------------------------------- settings applied

    private fun changeFont(deltaSp: Int) {
        val newSize = (settings.fontSp + deltaSp).coerceIn(12, 40)
        if (newSize == settings.fontSp) return
        settings.fontSp = newSize
        reader.relayout()
    }

    /** Light text on black, for reading in the dark. Pictures keep their colors; PDF pages are inverted. */
    private fun toggleNight() {
        settings.night = !settings.night
        PictureSpan.setColors(settings.grayPictures, settings.invertPictures)
        onNightChanged()
    }

    private fun togglePictureColors() {
        settings.grayPictures = !settings.grayPictures
        applyPictureColors()
    }

    private fun applyPictureColors() {
        PictureSpan.setColors(settings.grayPictures, settings.invertPictures)
        pageView.invalidate()
    }

    private fun pictureColorsName() = if (settings.grayPictures) "Gray" else "Original"

    /** The page margin of [Pages.MARGINS] entry [index], in pixels. */
    fun marginPx(index: Int) = (Pages.MARGINS[index].second * context.resources.displayMetrics.density).toInt()
}
