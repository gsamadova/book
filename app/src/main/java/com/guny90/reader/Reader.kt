package com.guny90.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Process
import android.util.TypedValue
import com.guny90.reader.sync.PositionSync
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The open book (EPUB or PDF) and where you are in it: shows a book, lays out its chapters
 * (the next one ahead of time), turns pages, follows links inside the book and saves the
 * position. File, parsing and layout work happens on [Workers.worker]; the main thread only
 * swaps the finished page in and redraws once.
 *
 * Main thread only, except where noted. It doesn't know about menus, dialogs or reading aloud:
 * what they need to hear goes through [Listener].
 */
class Reader(
    private val context: Context,
    private val pageView: PageView,
    private val settings: ReaderSettings,
    private val state: ReadingState,
    private val workers: Workers,
) {
    interface Listener {
        /** The open book is about to be closed: it's still open, at its position. */
        fun onClosing()
        fun onOpened(title: String)
        /** A page was shown (also each page while reading aloud). */
        fun onPageShown()
        /** The first page of the book just opened is shown. */
        fun onFirstPageShown()
        /** Links were followed, or gone back from: [canGoBack] may have changed. */
        fun onBackStackChanged()
        /** The chapter's text is being replaced by another chapter's: offsets into it no longer apply. */
        fun onChapterTextReplaced()
        /** Where to show a chapter just laid out; [at] is the offset asked for. */
        fun offsetToShow(at: Int): Int
        /** A chapter was laid out and its page shown. */
        fun onChapterShown()
    }

    lateinit var listener: Listener

    /** The open EPUB. */
    var book: EpubBook? = null
        private set
    /** Open PDF (instead of [book]); its pages are shown as pictures. */
    var pdf: PdfBook? = null
        private set
    /** The PDF page shown (or being rendered). */
    var pdfPage = 0
        private set
    /** Reads the open PDF's words, page by page (used on [Workers.wordsWorker] only). */
    private var pdfWords: PdfWords? = null
    /** The page whose words are wanted; older requests are skipped (the reader moved on). */
    @Volatile private var wantedWordsPage = -1
    /** The open book's file (EPUB or PDF), in the library. */
    var currentFile: File? = null
        private set
    /** Book fingerprint (same on every device), used as the sync document id. */
    var bookHash: String? = null
        private set
    /** Where this book's position is kept, in [state]; null while no book is open. */
    var stateId: Int? = null
        private set
    /** The first page of the book just opened isn't shown yet. */
    var firstPagePending = false
        private set

    val isOpen get() = book != null || pdf != null

    /** The chapter (spine index) shown, or being loaded. */
    var chapter = 0
        private set
    var chapterText: CharSequence? = null
        private set
    /** Link targets (ids) of [chapterText]: their character offsets. */
    private var chapterAnchors: Map<String, Int> = emptyMap()
    /** Where to return to after following links (chapter, offset), newest last. */
    private val backStack = ArrayList<Pair<Int, Int>>()
    /** The chapter last read for showing a note from another chapter (worker thread only). */
    private var noteChapter: Pair<Int, HtmlText.Chapter>? = null
    var pages: Pages? = null
        private set
    /** How [pages] was laid out: a ready chapter is used only if laid out the same way. */
    private var pagesLayout: TextLayout? = null
    /** The chapter [pages] belongs to ([chapter] already changes while the next one loads). */
    private var shownChapter = -1
    /** The page of [pages] shown. */
    var page = 0
        private set
    private var pendingOffset = 0
    /** Waiting for a chapter, a PDF page or a book. Paging waits too. */
    var loading = false
        private set
    @Volatile private var jobId = 0 // also read on the worker, to skip superseded PDF renders
    private var laidOutW = 0
    private var laidOutH = 0

    /** Chapters next to the open one, laid out ahead. */
    private val readyChapters = ArrayList<ReadyChapter>()
    /** Bumped to drop a layout ahead that's still running (the book or the layout changed). */
    @Volatile private var prefetchGen = 0
    /** The chapter being laid out ahead right now, and how. */
    private var prefetching: Pair<Int, TextLayout>? = null
    /** A load waiting for the chapter being laid out ahead, instead of laying it out a second time. */
    private var awaitingPrefetch: AwaitedChapter? = null
    private class AwaitedChapter(val jobId: Int, val offset: Int, val anchor: String?)
    @Volatile private var prefetchThreadId = 0
    /**
     * Lays out the next chapter while the current one is read, so turning into it is instant.
     * Low priority: it only uses the CPU when reading doesn't need it.
     */
    private val prefetchWorker = Executors.newSingleThreadExecutor { task ->
        Thread({
            prefetchThreadId = Process.myTid()
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "prefetch")
    }

    /** Latest page waiting for its pictures to be decoded. */
    private var pictureJob = 0
    /** Pictures holding a decoded bitmap, oldest first (worker thread only). */
    private val decodedPictures = ArrayDeque<PictureSpan>()

    // ---------------------------------------------------------------- jobs

    /**
     * Starts loading something that will replace the page (a book being opened): earlier loads
     * still running are dropped. Returns the job's id, for [isCurrentJob] and [endJob].
     */
    fun beginJob(message: String? = null): Int {
        val id = ++jobId
        loading = true
        if (message != null) pageView.showMessage(message)
        return id
    }

    /** No later load replaced job [id]. */
    fun isCurrentJob(id: Int) = id == jobId

    /** The current job ended without showing a book, and [message] says why. */
    fun endJob(message: String? = null) {
        loading = false
        if (message != null) pageView.showMessage(message)
    }

    // ---------------------------------------------------------------- opening & closing

    fun openPdf(newPdf: PdfBook, hash: String, file: File) {
        close()
        pdf = newPdf
        currentFile = file
        pdfWords = PdfWords(context.applicationContext, file)
        listener.onOpened(newPdf.title)
        stateId = state.idOf(newPdf.title, file.length())
        chapterText = null
        pages = null
        bookHash = hash
        firstPagePending = true
        showPdfPage(state.position(stateId!!)?.chapter ?: 0)
    }

    fun openBook(newBook: EpubBook, hash: String, file: File) {
        close()
        book = newBook
        currentFile = file
        listener.onOpened(newBook.title)
        stateId = state.idOf(newBook.title, file.length())
        chapterText = null
        pages = null
        val saved = state.position(stateId!!)
        bookHash = hash
        firstPagePending = true
        loadChapter(saved?.chapter ?: 0, saved?.offset ?: 0)
    }

    /** Closes the open book (EPUB or PDF), once the listener has saved its position. */
    private fun close() {
        listener.onClosing()
        backStack.clear()
        listener.onBackStackChanged()
        chapterAnchors = emptyMap()
        val oldNotes = noteChapter
        if (oldNotes != null) workers.worker.execute { if (noteChapter === oldNotes) noteChapter = null }
        val oldBook = book
        val oldPdf = pdf
        val oldWords = pdfWords
        prefetchGen++
        prefetching = null
        awaitingPrefetch = null
        readyChapters.clear()
        pagesLayout = null
        book = null
        pdf = null
        pdfWords = null
        if (oldBook != null || oldPdf != null) workers.worker.execute {
            oldBook?.close()
            oldPdf?.close()
        }
        if (oldWords != null) {
            wantedWordsPage = -1
            workers.wordsWorker.execute { oldWords.close() }
        }
    }

    /** The app is closing: closes the book on the workers, before they're shut down. */
    fun release() {
        val b = book
        val d = pdf
        val words = pdfWords
        workers.worker.execute {
            b?.close()
            d?.close()
        }
        wantedWordsPage = -1
        workers.wordsWorker.execute { words?.close() }
        prefetchGen++
        prefetchWorker.shutdown()
    }

    // ---------------------------------------------------------------- layout & paging

    /**
     * Loads (or re-paginates) a chapter and shows the page containing [offset], or the id
     * [anchor] if the chapter has it. Int.MAX_VALUE means "last page" (used when paging backwards).
     */
    fun loadChapter(index: Int, offset: Int, anchor: String? = null) {
        val b = book ?: return
        val target = index.coerceIn(0, b.spine.size - 1)
        val w = pageView.textWidth
        val h = pageView.textHeight
        val cached = if (target == chapter) chapterText else null
        val cachedAnchors = chapterAnchors
        if (cached == null) listener.onChapterTextReplaced()
        chapter = target
        pendingOffset = offset
        if (w <= 0 || h <= 0) {
            loading = true // the view isn't measured yet; onTextAreaLaidOut will call us again
            return
        }
        laidOutW = w
        laidOutH = h
        val id = ++jobId
        loading = true
        val layout = textLayout(w, h)
        val ready = if (cached != null) null
        else readyChapters.firstOrNull { it.book === b && it.chapter == target && it.layout == layout }
        if (ready != null) {
            val at = anchor?.let { findAnchor(ready.content.anchors, it) } ?: offset
            chapterLaidOut(b, target, ready.content, ready.pages, layout, at)
            return
        }
        if (cached == null && prefetching == target to layout) {
            // Turned into the next chapter before it was ready: hurry it up, and show it when done.
            awaitingPrefetch = AwaitedChapter(id, offset, anchor)
            try { Process.setThreadPriority(prefetchThreadId, Process.THREAD_PRIORITY_DEFAULT) } catch (e: Exception) { }
            return
        }
        workers.worker.execute {
            try {
                val content = if (cached != null) HtmlText.Chapter(cached, cachedAnchors)
                else HtmlText.toText(b.readChapter(target), b.spine[target])
                val at = anchor?.let { findAnchor(content.anchors, it) } ?: offset
                val result = layout.paginate(b, content.text)
                workers.post {
                    if (id != jobId) return@post
                    chapterLaidOut(b, target, content, result, layout, at)
                }
            } catch (e: Throwable) {
                val message = ErrorLog.message(context, "Laying out chapter ${target + 1} of ${b.title}", e, "Could not read chapter ${target + 1}.")
                workers.post {
                    if (id != jobId) return@post
                    loading = false
                    pageView.showMessage(message)
                }
            }
        }
    }

    /** Lays out the chapter again with the current settings, keeping the position. */
    fun relayout() {
        loadChapter(chapter, currentOffset())
    }

    private fun textLayout(w: Int, h: Int): TextLayout {
        val metrics = context.resources.displayMetrics
        return TextLayout(
            w, h,
            textPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, settings.fontSp.toFloat(), metrics),
            paragraphSpacing = Pages.PARAGRAPH_SPACINGS[settings.paragraphSpacing].second,
            pictures = settings.showPictures,
            fontIndex = settings.fontIndex,
            typeface = Fonts.typeface(context, settings.fontIndex),
            lineHeight = Pages.LINE_SPACINGS[settings.lineSpacing].second,
            justify = settings.justify,
            locale = bookLocale(),
            // Picture pixels are CSS pixels: as large as on a phone screen, then fitted to the page.
            pixelScale = metrics.density,
        )
    }

    /** Shows the page at offset [at] of a chapter just laid out (or laid out ahead). */
    private fun chapterLaidOut(b: EpubBook, target: Int, content: HtmlText.Chapter, result: Pages, layout: TextLayout, at: Int) {
        // The chapter being left stays ready, for paging back into it.
        val left = pages
        val leftText = chapterText
        val leftLayout = pagesLayout
        val leftChapter = shownChapter
        if (left != null && leftText != null && leftLayout != null && leftChapter != target) {
            readyChapters.add(ReadyChapter(b, leftChapter, HtmlText.Chapter(leftText, chapterAnchors), left, leftLayout))
        }
        chapterText = content.text
        chapterAnchors = content.anchors
        pages = result
        pagesLayout = layout
        shownChapter = target
        loading = false
        // Keep only the neighbors of this chapter, laid out the current way.
        readyChapters.removeAll { it.book !== b || it.layout != layout || (it.chapter != target - 1 && it.chapter != target + 1) }
        prefetch(b, target + 1, layout)
        // [page] must belong to the new pages right away: showPage sets it only once the
        // page's pictures are decoded, and the code below (sync check, reading) uses it now.
        page = result.pageForOffset(listener.offsetToShow(at))
        showPage(page)
        listener.onChapterShown()
        firstPageShown()
    }

    private fun firstPageShown() {
        if (firstPagePending) {
            firstPagePending = false
            listener.onFirstPageShown()
        }
    }

    /** Lays out chapter [index] in the background, unless it's ready already or doesn't exist. */
    private fun prefetch(b: EpubBook, index: Int, layout: TextLayout) {
        if (index >= b.spine.size || readyChapters.any { it.chapter == index }) return
        val gen = ++prefetchGen
        prefetching = index to layout
        prefetchWorker.execute {
            if (gen != prefetchGen) return@execute
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) // raised if a load waited for the last one
            val ready = try {
                val content = HtmlText.toText(b.readChapter(index), b.spine[index])
                ReadyChapter(b, index, content, layout.paginate(b, content.text), layout)
            } catch (e: Throwable) { // e.g. the book was closed meanwhile, or out of memory: load it when needed
                null
            }
            workers.post {
                if (gen != prefetchGen || book !== b) return@post
                prefetching = null
                val awaited = awaitingPrefetch
                awaitingPrefetch = null
                if (awaited != null && awaited.jobId == jobId) {
                    if (ready != null) {
                        val at = awaited.anchor?.let { findAnchor(ready.content.anchors, it) } ?: awaited.offset
                        chapterLaidOut(b, index, ready.content, ready.pages, layout, at)
                    } else {
                        loadChapter(index, awaited.offset, awaited.anchor) // the usual way, which shows any error
                    }
                } else if (ready != null && pagesLayout == layout && shownChapter == index - 1) {
                    readyChapters.add(ready)
                }
            }
        }
    }

    /** Everything a chapter's layout depends on: equal settings give equal pages. */
    private data class TextLayout(
        val width: Int, val height: Int, val textPx: Float, val paragraphSpacing: Float, val pictures: Boolean,
        val fontIndex: Int, val typeface: Typeface, val lineHeight: Float, val justify: Boolean, val locale: Locale,
        val pixelScale: Float,
    ) {
        /** Runs on a background thread. */
        fun paginate(b: EpubBook, text: CharSequence) = Pages.paginate(
            text, width, height, textPx, paragraphSpacing, if (pictures) b::pictureSize else null, pixelScale,
            typeface, lineHeight, justify, locale,
        )
    }

    private class ReadyChapter(
        val book: EpubBook, val chapter: Int, val content: HtmlText.Chapter, val pages: Pages, val layout: TextLayout,
    )

    /** Position to keep when re-paginating. While a chapter is loading, that's the load target. */
    private fun currentOffset(): Int {
        val p = pages
        return if (p != null && !loading) p.offsetOf(page.coerceIn(0, p.count - 1)) else pendingOffset
    }

    /** The offset where the page shown starts; 0 before a chapter is laid out. */
    fun pageStart(): Int {
        val p = pages
        return if (p != null && page < p.count) p.offsetOf(page) else 0
    }

    /** The page view was laid out again (e.g. the read-aloud bar appeared): lays out the page to fit. */
    fun onTextAreaLaidOut() {
        if (pdf != null) {
            if (pageView.imageWidth > 0 && pageView.imageHeight > 0 &&
                (pageView.imageWidth != laidOutW || pageView.imageHeight != laidOutH)
            ) showPdfPage(pdfPage)
            return
        }
        val w = pageView.textWidth
        val h = pageView.textHeight
        if (book == null || w <= 0 || h <= 0 || (w == laidOutW && h == laidOutH)) return
        loadChapter(chapter, currentOffset())
    }

    fun showPage(newPage: Int) {
        val p = pages ?: return
        val b = book ?: return
        val target = newPage.coerceIn(0, p.count - 1)
        // Decode the page's pictures first, so the page appears once, complete (one e-ink refresh).
        val missing = p.picturesToLoad(target)
        val job = ++pictureJob
        if (missing.isNotEmpty()) {
            workers.worker.execute {
                for (picture in missing) decodePicture(b, picture)
                workers.post { if (job == pictureJob && pages === p) showPage(target) }
            }
            return
        }
        page = target
        pageView.showPage(
            p, page,
            statusLeft = b.title,
            statusRight = "${page + 1}/${p.count}   ch ${chapter + 1}/${b.spine.size}   ${percentShown()}%",
        )
        stateId?.let { state.save(it, ReadingState.Position(chapter, p.offsetOf(page)), percentShown()) }
        listener.onPageShown()
    }

    /** Turns to the page with [offset], if it isn't shown (reading aloud goes on to the next page). */
    fun turnPageTo(offset: Int) {
        val p = pages ?: return
        if (loading) return // the page is chosen by Listener.offsetToShow when the layout is ready
        val target = p.pageForOffset(offset)
        if (target != page) showPage(target)
    }

    /**
     * Renders and shows PDF page [index]. Taps while a page is rendering aren't lost: the newest
     * request wins. The next page is rendered ahead, so paging forward is usually instant.
     */
    fun showPdfPage(index: Int) {
        val d = pdf ?: return
        val target = index.coerceIn(0, d.pageCount - 1)
        pdfPage = target
        val w = pageView.imageWidth
        val h = pageView.imageHeight
        if (w <= 0 || h <= 0) {
            loading = true // the view isn't measured yet; onTextAreaLaidOut will call us again
            return
        }
        laidOutW = w
        laidOutH = h
        val id = ++jobId
        loading = true
        workers.worker.execute {
            if (id != jobId) return@execute // already superseded by a later tap
            val result = try {
                Result.success(d.page(target, w, h))
            } catch (e: Throwable) { // includes OutOfMemoryError
                Result.failure(e)
            }
            workers.post {
                if (id != jobId || pdf !== d) return@post
                loading = false
                val rendered = result.getOrNull()
                if (rendered != null) {
                    pageView.showImage(rendered, d.title, "${target + 1}/${d.pageCount}   ${pdfPercent(target, d)}%")
                    listener.onPageShown()
                    loadWords(target)
                } else {
                    val e = result.exceptionOrNull()
                    pageView.showMessage("Could not show page ${target + 1}.\n${e?.message ?: e?.javaClass?.simpleName ?: ""}")
                }
                stateId?.let { state.save(it, ReadingState.Position(target, 0), pdfPercent(target, d)) }
                firstPageShown()
            }
            if (target + 1 < d.pageCount && id == jobId) {
                try { d.page(target + 1, w, h) } catch (e: Throwable) { } // shown later, or the error then
            }
        }
    }

    /**
     * Reads the words of the PDF page being shown, in the background while it's read, so a
     * long-press can select them. Pages left before their turn came are skipped.
     */
    private fun loadWords(page: Int) {
        val source = pdfWords ?: return
        wantedWordsPage = page
        workers.wordsWorker.execute {
            if (wantedWordsPage != page) return@execute
            val words = try { source.page(page) } catch (e: Throwable) { emptyList() } // incl. OutOfMemoryError
            workers.post { if (pdfWords === source) pageView.setWords(page, words) }
        }
    }

    fun nextPage() {
        pdf?.let { d ->
            if (pdfPage + 1 < d.pageCount) showPdfPage(pdfPage + 1)
            return
        }
        val p = pages ?: return
        if (loading) return
        when {
            page + 1 < p.count -> showPage(page + 1)
            chapter + 1 < (book?.spine?.size ?: 0) -> loadChapter(chapter + 1, 0)
        }
    }

    fun prevPage() {
        if (pdf != null) {
            if (pdfPage > 0) showPdfPage(pdfPage - 1)
            return
        }
        if (pages == null || loading) return
        when {
            page > 0 -> showPage(page - 1)
            chapter > 0 -> loadChapter(chapter - 1, Int.MAX_VALUE)
        }
    }

    /** Goes to [position]: from another device, so its chapter is a page for a PDF. */
    fun goTo(position: PositionSync.Position) {
        if (pdf != null) showPdfPage(position.chapter) else loadChapter(position.chapter, position.offset)
    }

    // ---------------------------------------------------------------- pictures

    /** Worker thread. Keeps only the last few decoded pictures in memory. */
    private fun decodePicture(b: EpubBook, picture: PictureSpan) {
        if (picture.bitmap != null || picture.failed) return
        val bitmap = try {
            b.decodePicture(picture.path, picture.width, picture.height)
        } catch (e: Throwable) { // includes OutOfMemoryError: show a frame instead
            null
        }
        if (bitmap == null) {
            picture.failed = true
            return
        }
        picture.bitmap = bitmap
        decodedPictures.addLast(picture)
        while (decodedPictures.size > MAX_DECODED_PICTURES) decodedPictures.removeFirst().bitmap = null
    }

    /** Decodes [picture] as large as fits [maxWidth] × [maxHeight]; null if it can't be shown. */
    fun decodeToFit(picture: PictureSpan, maxWidth: Int, maxHeight: Int, done: (Bitmap?) -> Unit) {
        val b = book ?: return
        workers.worker.execute {
            val bitmap = try {
                val size = b.pictureSize(picture.path)
                if (size == null) null else {
                    val fit = minOf(maxWidth.toFloat() / size[0], maxHeight.toFloat() / size[1])
                    b.decodePicture(
                        picture.path,
                        (size[0] * fit).toInt().coerceAtLeast(1),
                        (size[1] * fit).toInt().coerceAtLeast(1),
                    )
                }
            } catch (e: Throwable) {
                null
            }
            workers.post { done(bitmap) }
        }
    }

    // ---------------------------------------------------------------- contents & links

    /** Where the open chapter's link target [id] is; null if it has none. */
    fun anchorOffset(id: String): Int? = findAnchor(chapterAnchors, id)

    /** "The Clearing": the name of the part of the book shown, from its contents. */
    fun chapterLabel(): String {
        val b = book ?: return ""
        val name = ChapterLabel.currentName(b.toc, chapter, pageStart(), ::anchorOffset)
        return ChapterLabel.label(chapter + 1, name)
    }

    /** The book's contents; a chapter each if the book has none. */
    fun contents(): List<EpubBook.TocEntry> {
        val b = book ?: return emptyList()
        return b.toc.ifEmpty { b.spine.indices.map { EpubBook.TocEntry("Chapter ${it + 1}", it) } }
    }

    /** The index of the contents entry the page shown is in; -1 if before the first. */
    fun currentEntry(entries: List<EpubBook.TocEntry>): Int {
        val start = pageStart()
        return entries.indexOfLast { e ->
            e.spineIndex < chapter ||
                (e.spineIndex == chapter && (e.anchor == null || (anchorOffset(e.anchor) ?: 0) <= start))
        }
    }

    fun goToEntry(entry: EpubBook.TocEntry) {
        val shown = pages
        val offset = entry.anchor?.let(::anchorOffset)
        // Same chapter, already laid out: just turn to the page.
        if (entry.spineIndex == chapter && shown != null && !loading && offset != null) showPage(shown.pageForOffset(offset))
        else loadChapter(entry.spineIndex, 0, entry.anchor)
    }

    /** The chapter of [target] ("path#id"); -1 if it isn't one the book shows. */
    fun chapterOf(target: String): Int = book?.spine?.indexOf(target.substringBefore('#')) ?: -1

    /** Goes to [target] ("path#id"), a chapter of the book ([chapterOf]); [goBack] returns here. */
    fun jumpTo(target: String) {
        val index = chapterOf(target)
        if (index < 0) return
        val anchor = target.substringAfter('#', "").ifEmpty { null }
        backStack += chapter to currentOffset()
        if (backStack.size > MAX_BACK) backStack.removeAt(0)
        listener.onBackStackChanged()
        val p = pages
        val offset = anchor?.let(::anchorOffset)
        if (index == chapter && p != null && !loading) showPage(p.pageForOffset(offset ?: 0))
        else loadChapter(index, 0, anchor)
    }

    val canGoBack get() = backStack.isNotEmpty()

    /** Returns to where the last followed link was tapped. */
    fun goBack() {
        val (ch, offset) = backStack.removeLastOrNull() ?: return
        listener.onBackStackChanged()
        val p = pages
        if (ch == chapter && p != null && !loading) showPage(p.pageForOffset(offset)) else loadChapter(ch, offset)
    }

    /**
     * The footnote at [target] ("path#id"), for showing it without leaving the page: [done] gets
     * it, or null if it can't be found. Not called if another book is opened meanwhile.
     */
    fun findNote(target: String, done: (CharSequence?) -> Unit) {
        val b = book ?: return
        val index = chapterOf(target)
        val anchor = target.substringAfter('#', "")
        if (index < 0 || anchor.isEmpty()) return done(null)
        val current = chapterText
        if (index == chapter && current != null) {
            val offset = anchorOffset(anchor) ?: return done(null)
            return done(HtmlText.noteAt(HtmlText.Chapter(current, chapterAnchors), offset))
        }
        workers.worker.execute {
            val note = try {
                val cachedNotes = noteChapter
                val content = if (cachedNotes != null && cachedNotes.first == index) cachedNotes.second
                else HtmlText.toText(b.readChapter(index), b.spine[index]).also { noteChapter = index to it }
                findAnchor(content.anchors, anchor)?.let { HtmlText.noteAt(content, it) }
            } catch (e: Exception) {
                null
            }
            workers.post { if (book === b) done(note) }
        }
    }

    /** An id from a link's #fragment, as written or percent-decoded. */
    private fun findAnchor(anchors: Map<String, Int>, id: String): Int? = anchors[id] ?: anchors[Uri.decode(id)]

    // ---------------------------------------------------------------- position & progress

    /** Voice and hyphenation language: the book's own (dc:language), else the device's. */
    fun bookLocale(): Locale =
        book?.language?.let { Locale.forLanguageTag(it.replace('_', '-')) }?.takeIf { it.language.isNotEmpty() }
            ?: Locale.getDefault()

    /** For a PDF, the "chapter" is the page number (from 0) and the offset is 0. */
    fun currentPosition() =
        if (pdf != null) PositionSync.Position(pdfPage, 0)
        else PositionSync.Position(chapter, currentOffset().coerceAtLeast(0))

    /** Rough share of the book read, for showing "45%" on the other device. */
    fun percentRead(): Double {
        pdf?.let { return ((pdfPage + 1).toDouble() / it.pageCount).coerceIn(0.0, 1.0) }
        val b = book ?: return 0.0
        val length = chapterText?.length ?: 0
        val inChapter = if (length > 0) (currentOffset().toDouble() / length).coerceIn(0.0, 1.0) else 0.0
        return b.fractionRead(chapter, inChapter)
    }

    /**
     * Percent of the book read once this page is read: counts up to the page's end, so the last
     * page shows 100%. Chapters count by their size, so a short cover page counts for little.
     */
    fun percentShown(): Int {
        val b = book ?: return 0
        val p = pages ?: return 0
        val length = chapterText?.length ?: 0
        val end = if (page + 1 < p.count) p.offsetOf(page + 1) else length
        val inChapter = if (length > 0) (end.toDouble() / length).coerceIn(0.0, 1.0) else 1.0
        return (b.fractionRead(chapter, inChapter) * 100).toInt()
    }

    private fun pdfPercent(page: Int, d: PdfBook) = (page + 1) * 100 / d.pageCount.coerceAtLeast(1)

    private companion object {
        const val MAX_DECODED_PICTURES = 6
        /** Followed links remembered for Back. */
        const val MAX_BACK = 20
    }
}
