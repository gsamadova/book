package com.guny90.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import com.guny90.reader.sync.KoSync
import com.guny90.reader.sync.SharedFolder
import java.io.File

/**
 * Getting books in front of the reader: the Library screen, opening a book from it, from a
 * file or from the shared folder, and the book read last when the app starts. Main thread only.
 */
class LibraryController(
    private val activity: Activity,
    private val library: Library,
    private val sharedFolder: SharedFolder,
    private val reader: Reader,
    private val state: ReadingState,
    private val sidebar: Sidebar,
    private val pageView: PageView,
    private val prefs: SharedPreferences,
    private val dialogs: Dialogs,
    private val workers: Workers,
    /** Back from the Library to the menu. */
    private val showMenu: () -> Unit,
) {
    private val filesDir get() = activity.filesDir

    /**
     * The books opened on this device, most recent first, below "Add a new book…", then the
     * books in the shared folder that aren't on this device yet.
     */
    fun showLibrary() {
        if (!sharedFolder.isEnabled) return showLibrary(emptyList(), null)
        // Listing the folder can be slow: if the user has moved on by then, don't take over the screen.
        val asked = sidebar.generation
        workers.folderWorker.execute {
            val (shared, error) = try {
                sharedFolder.books() to null
            } catch (e: Exception) {
                emptyList<SharedFolder.Book>() to e
            }
            workers.post { if (!activity.isFinishing && sidebar.generation == asked) showLibrary(shared, error) }
        }
    }

    private fun showLibrary(shared: List<SharedFolder.Book>, folderError: Exception?) {
        if (folderError != null) {
            dialogs.toast("Can't read the shared folder: ${folderError.message ?: folderError.javaClass.simpleName}", long = true)
        }
        val entries = library.entries()
        val here = entries.map { it.fileName.substringBeforeLast('.') }.toSet()
        val onlyShared = shared.filter { it.hash !in here }
        if (entries.isEmpty() && onlyShared.isEmpty()) { // nothing to choose from yet
            sidebar.hide()
            return pickBook()
        }
        val open = reader.currentFile?.name
        val rows = ArrayList<Sidebar.Row>()
        rows += Sidebar.Row.Item("Add a new book…") { sidebar.hide(); pickBook() }
        for (e in entries) {
            val isOpen = e.fileName == open
            rows += Sidebar.Row.Item(
                e.title + if (e.isPdf) " (PDF)" else "", savedPercent(e)?.let { "$it%" }, marked = isOpen,
                onLongPress = {
                    if (isOpen) {
                        dialogs.toast("This book is open. Open another book first, then remove it.", long = true)
                    } else {
                        sidebar.hide()
                        confirmRemove(e)
                    }
                },
            ) {
                sidebar.hide()
                if (!isOpen) openFromLibrary(e)
            }
        }
        for (b in onlyShared) {
            rows += Sidebar.Row.Item(
                "⇣ " + b.title + if (b.isPdf) " (PDF)" else "",
                onLongPress = { sidebar.hide(); confirmDeleteShared(b) },
            ) {
                sidebar.hide()
                openUri(b.uri)
            }
        }
        sidebar.show(rows, "Menu", showMenu)
    }

    /** The percentage read of a library book, as saved when it was last open; null if unknown. */
    private fun savedPercent(entry: Library.Entry): Int? =
        state.percent(state.idOf(entry.title, library.file(entry).length()))

    private fun confirmDeleteShared(book: SharedFolder.Book) {
        dialogs.show(
            dialogs.builder()
                .setTitle("Delete from the shared folder?")
                .setMessage("${book.name}\n\nThe sync app will delete it on your other devices' folders too. Books already in a device's library stay there.")
                .setPositiveButton("Delete") { _, _ ->
                    workers.folderWorker.execute {
                        val error = try { sharedFolder.delete(book); null } catch (e: Exception) { e }
                        workers.post {
                            if (error != null) dialogs.message("Could not delete", error.message ?: error.javaClass.simpleName)
                            else showLibrary()
                        }
                    }
                }
                .setNegativeButton("Cancel") { _, _ -> showLibrary() }
                .setOnCancelListener { showLibrary() }
        )
    }

    /** Copies a book just added to the library into the shared folder, if one is set. */
    private fun shareBook(file: File, title: String, hash: String, isPdf: Boolean) {
        if (!sharedFolder.isEnabled) return
        workers.folderWorker.execute {
            try {
                sharedFolder.add(file, title, hash, isPdf)
            } catch (e: Throwable) {
                ErrorLog.write(activity, "Copying to the shared folder: $title", e)
                workers.post {
                    dialogs.toast("Couldn't copy the book to the shared folder: ${e.message ?: e.javaClass.simpleName}", long = true)
                }
            }
        }
    }

    private fun confirmRemove(entry: Library.Entry) {
        dialogs.show(
            dialogs.builder()
                .setTitle("Remove from library?")
                .setMessage("${entry.title}\n\nIts reading position is kept, so if you add it again it opens where you left off.")
                .setPositiveButton("Remove") { _, _ ->
                    workers.worker.execute { // deletes the file: not on the main thread
                        library.remove(entry)
                        val left = library.entries().isNotEmpty()
                        workers.post { if (left) showLibrary() }
                    }
                }
                .setNegativeButton("Cancel") { _, _ -> showLibrary() }
                .setOnCancelListener { showLibrary() }
        )
    }

    fun pickBook() {
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*") // many devices don't know the epub mime type
        try {
            activity.startActivityForResult(open, Requests.OPEN_BOOK)
        } catch (e: ActivityNotFoundException) {
            // Some e-ink firmwares strip the system document picker.
            try {
                activity.startActivityForResult(Intent.createChooser(
                    Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
                    "Open book"
                ), Requests.OPEN_BOOK)
            } catch (e2: ActivityNotFoundException) {
                pageView.showMessage("No file picker found on this device.\nOpen an .epub or .pdf from your file manager with Book.")
            }
        }
    }

    /** Copies the chosen file into the library, so it can be reopened later without permissions, and opens it. */
    fun openUri(uri: Uri) {
        val id = reader.beginJob("Opening…")
        val resolver = activity.contentResolver
        workers.worker.execute {
            // What was being done, for the error message and log.
            var step = "reading the file"
            val name = try { resolver.displayName(uri) } catch (e: Exception) { null } ?: uri.toString()
            try {
                val tmp = File(filesDir, "incoming")
                val input = resolver.openInputStream(uri) ?: error("Cannot read file")
                input.use { inp -> tmp.outputStream().use { inp.copyTo(it, 64 * 1024) } }
                step = "checking it (${tmp.length() / 1024} KB)"
                val isPdf = PdfBook.isPdf(tmp)
                // Validate before adding it to the library.
                if (isPdf) PdfBook.open(tmp, "").close() else EpubBook.open(tmp).close()
                step = "storing it in the library"
                val hash = KoSync.partialMd5(tmp)
                val target = library.fileFor(hash, isPdf)
                if (target.exists()) {
                    tmp.delete() // the same book is already in the library (maybe open right now)
                } else if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                step = "opening it"
                if (isPdf) {
                    // A PDF's title isn't readable without a library: use the file name.
                    val title = resolver.displayName(uri)?.let { if (it.endsWith(".pdf", true)) it.dropLast(4) else it }
                        ?.ifBlank { null } ?: "PDF"
                    val opened = PdfBook.open(target, title)
                    library.add(target, title)
                    shareBook(target, title, hash, isPdf = true)
                    workers.post {
                        if (reader.isCurrentJob(id)) showing(name, id) { reader.openPdf(opened, hash, target) }
                        else workers.worker.execute { opened.close() }
                    }
                } else {
                    val opened = EpubBook.open(target)
                    library.add(target, opened.title)
                    shareBook(target, opened.title, hash, isPdf = false)
                    workers.post {
                        if (reader.isCurrentJob(id)) showing(name, id) { reader.openBook(opened, hash, target) }
                        else workers.worker.execute { opened.close() }
                    }
                }
            } catch (e: Throwable) { // also out of memory, which would otherwise close the app
                val message = ErrorLog.message(activity, "Adding a book: $name, while $step", e, "Adding this book failed while $step.")
                workers.post {
                    if (reader.isCurrentJob(id)) reader.endJob("$message\n\nTap the middle to try another.")
                }
            }
        }
    }

    /** Shows a book just opened by [show]; if that fails, says so instead of closing the app. */
    private fun showing(name: String, id: Int, show: () -> Unit) {
        try {
            show()
        } catch (e: Throwable) {
            val message = ErrorLog.message(activity, "Showing the book: $name", e, "Could not show this book.")
            if (reader.isCurrentJob(id)) reader.endJob("$message\n\nTap the middle to open another book.")
        }
    }

    /** Opens the most recent book of the library, if any. */
    fun restoreLastBook() {
        val id = reader.beginJob()
        workers.worker.execute {
            migrateCurrentBook()
            val entry = library.entries().firstOrNull()
            workers.post {
                if (!reader.isCurrentJob(id)) return@post
                if (entry != null) {
                    reader.endJob()
                    openFromLibrary(entry)
                } else {
                    reader.endJob("Book\n\nTap the middle of the screen\nto open an .epub or .pdf book.")
                }
            }
        }
    }

    /**
     * Worker thread. Before the library, only one book was kept, as current.epub or current.pdf: it becomes the
     * library's first book. Positions are kept, as they don't depend on the file's name.
     */
    private fun migrateCurrentBook() {
        for (old in listOf(File(filesDir, "current.epub"), File(filesDir, "current.pdf"))) {
            if (!old.exists()) continue
            try {
                val isPdf = old.name.endsWith(".pdf")
                val target = library.fileFor(KoSync.partialMd5(old), isPdf)
                if (!old.renameTo(target)) {
                    old.copyTo(target, overwrite = true)
                    old.delete()
                }
                val title = if (isPdf) prefs.getString("pdf_title", null) ?: "PDF"
                else EpubBook.open(target).use { it.title }
                library.add(target, title)
            } catch (e: Exception) {
                // unreadable: leave it; the library starts empty
            }
        }
        prefs.edit().remove("pdf_title").apply()
    }

    /**
     * Deletes what the removed PDF text view left behind: the cached text of a PDF, its
     * per-book setting, and PdfBox temp files of an interrupted run.
     */
    fun removeOldPdfText() {
        File(filesDir, "current.pdftext").delete()
        File(filesDir, "current.pdftext.tmp").delete()
        val keys = prefs.all.keys.filter { it.startsWith("pdf_text_view_") }
        if (keys.isNotEmpty()) prefs.edit().apply { keys.forEach { remove(it) } }.apply()
        activity.cacheDir.listFiles { f -> f.name.startsWith("PDFBox") }?.forEach { it.delete() }
    }

    private fun openFromLibrary(entry: Library.Entry) {
        val file = library.file(entry)
        val id = reader.beginJob("Opening…")
        workers.worker.execute {
            try {
                val hash = KoSync.partialMd5(file)
                if (entry.isPdf) {
                    val opened = PdfBook.open(file, entry.title)
                    workers.post {
                        if (reader.isCurrentJob(id)) showing(entry.title, id) { reader.openPdf(opened, hash, file) }
                        else workers.worker.execute { opened.close() }
                    }
                } else {
                    val opened = EpubBook.open(file)
                    workers.post {
                        if (reader.isCurrentJob(id)) showing(entry.title, id) { reader.openBook(opened, hash, file) }
                        else workers.worker.execute { opened.close() }
                    }
                }
                library.touch(entry)
            } catch (e: Throwable) {
                val message = ErrorLog.message(activity, "Opening from the library: ${entry.title}", e, "Could not open ${entry.title}.")
                workers.post {
                    if (reader.isCurrentJob(id)) reader.endJob("$message\n\nTap the middle to open another book.")
                }
            }
        }
    }
}
