package com.guny90.reader

import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * The app's background threads, one per kind of work, so slow work of one kind never delays
 * another, and the main thread's [mainHandler] to come back with the result.
 */
class Workers {
    /** File, parsing and layout work: opening books, laying out chapters, pictures, PDF pages. */
    val worker = Executors.newSingleThreadExecutor()
    /** Separate thread so a lookup never waits behind a chapter load. */
    val dictWorker = Executors.newSingleThreadExecutor()
    /** Network calls for position sync; never blocks reading. */
    val syncWorker = Executors.newSingleThreadExecutor()
    /** Reads the words of PDF pages (for selecting them) without delaying page rendering. */
    val wordsWorker = Executors.newSingleThreadExecutor()
    /** Reads and writes the shared books folder, so a big copy never delays reading or the library. */
    val folderWorker = Executors.newSingleThreadExecutor()
    val mainHandler = Handler(Looper.getMainLooper())

    /** Runs [block] on the main thread. */
    fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    /** Lets work already queued finish (e.g. closing books, a pending upload or copy), then stops. */
    fun shutdown() {
        worker.shutdown()
        wordsWorker.shutdown()
        dictWorker.shutdown()
        syncWorker.shutdown()
        folderWorker.shutdown()
    }
}
