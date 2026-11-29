package com.guny90.reader

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/** Tapping a link in the book: a web link, a footnote, or another part of the book. Main thread only. */
class Links(private val context: Context, private val reader: Reader, private val dialogs: Dialogs) {

    fun follow(link: HtmlText.Link) {
        when (link.kind) {
            HtmlText.Link.Kind.EXTERNAL -> openExternal(link.target)
            HtmlText.Link.Kind.NOTE -> showNote(link.target)
            HtmlText.Link.Kind.INTERNAL -> jumpTo(link.target)
        }
    }

    /** Asks first: a stray tap shouldn't take you out of the book. */
    private fun openExternal(url: String) {
        dialogs.show(
            dialogs.builder()
                .setTitle("Open in browser?")
                .setMessage(url)
                .setPositiveButton("Open") { _, _ ->
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: ActivityNotFoundException) {
                        dialogs.toast("No app on this device can open this link.")
                    }
                }
                .setNegativeButton("Cancel", null)
        )
    }

    /** Goes to [target] ("path#id") in the book; Back returns here. */
    private fun jumpTo(target: String) {
        if (reader.book == null) return
        if (reader.chapterOf(target) < 0) {
            dialogs.toast("This link points to a part of the book that can't be shown.")
            return
        }
        reader.jumpTo(target)
    }

    /**
     * Shows the footnote [target] points to in a popup, without leaving the page. If the note
     * can't be found, goes there instead.
     */
    private fun showNote(target: String) {
        reader.findNote(target) { note ->
            if (note == null || note.isBlank()) return@findNote jumpTo(target)
            dialogs.show(
                dialogs.builder()
                    .setTitle("Note")
                    .setMessage(note)
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Go to note") { _, _ -> jumpTo(target) }
            )
        }
    }
}
