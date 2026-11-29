package com.guny90.reader

import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.guny90.reader.dict.Dictionaries
import com.guny90.reader.sync.PositionSync
import com.guny90.reader.sync.SharedFolder
import java.io.File

/**
 * The single screen: the page, the read-aloud bar under it and the menu over it. It builds the
 * parts and connects them, and passes on what Android tells it (lifecycle, keys, Back, picked
 * files). The work is done by:
 *
 * - [Reader]: the open book, laying out chapters and turning pages
 * - [ReadAloudController]: reading the book aloud
 * - [ReaderMenu]: the menu and its sections
 * - [LibraryController]: the Library and opening books
 * - [WordActions]: selected words (dictionary, Google Translate, copy)
 * - [SyncController]: syncing the position and the books between devices
 */
class MainActivity : Activity() {

    private val workers = Workers()
    private lateinit var prefs: SharedPreferences
    private lateinit var settings: ReaderSettings
    private lateinit var dialogs: Dialogs
    private lateinit var awake: ScreenAwake

    private lateinit var pageView: PageView
    private lateinit var root: LinearLayout
    /** [root] with the [sidebar] menu over it. */
    private lateinit var frame: FrameLayout
    private lateinit var sidebar: Sidebar

    private lateinit var reader: Reader
    private lateinit var readAloud: ReadAloudController
    private lateinit var words: WordActions
    private lateinit var sync: SyncController
    private lateinit var library: LibraryController
    private lateinit var menu: ReaderMenu
    private lateinit var links: Links

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ErrorLog.catchCrashes(this)
        window.setWindowAnimations(0)
        prefs = getSharedPreferences("reader", MODE_PRIVATE)
        settings = ReaderSettings(prefs)
        dialogs = Dialogs(this)
        PictureSpan.setColors(settings.grayPictures, settings.invertPictures)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val state = ReadingState(prefs)
        val bookFiles = Library(File(filesDir, "library"), prefs)
        val sharedFolder = SharedFolder(this, prefs)
        val dictionaries = Dictionaries(File(filesDir, "dicts"))

        pageView = PageView(this)
        pageView.turnUpDown = settings.turnUpDown
        sidebar = Sidebar(this)
        awake = ScreenAwake(window, workers.mainHandler) { readAloud.speaking }
        reader = Reader(this, pageView, settings, state, workers)
        readAloud = ReadAloudController(this, reader, pageView, settings, dialogs, awake, workers.mainHandler)
        words = WordActions(this, pageView, dictionaries, reader, readAloud, settings, state, dialogs, workers)
        sync = SyncController(this, reader, PositionSync(prefs, deviceName()), sharedFolder, bookFiles, dialogs, workers)
        library = LibraryController(this, bookFiles, sharedFolder, reader, state, sidebar, pageView, prefs, dialogs, workers) {
            menu.showMenu()
        }
        menu = ReaderMenu(this, sidebar, reader, settings, pageView, dictionaries, readAloud, words, sync, library, dialogs, ::onNightChanged)
        links = Links(this, reader, dialogs)
        reader.listener = readerListener
        library.removeOldPdfText()

        pageView.margin = menu.marginPx(settings.marginIndex)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ink.paper)
            // Showing the bar shrinks the page; the chapter is re-paginated, keeping the position.
            addView(pageView, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(readAloud.bar, MATCH_PARENT, WRAP_CONTENT)
        }
        sidebar.onHidden = ::updateSidebarBack
        sidebar.onShown = ::updateSidebarBack
        frame = FrameLayout(this).apply {
            // Also behind the system bars (the insets padding): black there at night, as the page.
            setBackgroundColor(Ink.paper)
            addView(root, MATCH_PARENT, MATCH_PARENT)
            addView(sidebar, MATCH_PARENT, MATCH_PARENT)
        }
        setContentView(frame)
        updateSystemBars()
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // While reading aloud, a tap or a link pauses it, rather than doing what it usually does.
        pageView.onTap = { zone ->
            if (readAloud.speaking) readAloud.pause()
            else when (zone) {
                PageView.Zone.PREV -> reader.prevPage()
                PageView.Zone.NEXT -> reader.nextPage()
                PageView.Zone.MENU -> menu.showMenu()
            }
        }
        pageView.onTextAreaLaidOut = reader::onTextAreaLaidOut
        pageView.onTextSelected = { text, singleWord, centerY ->
            if (readAloud.speaking) readAloud.pause()
            words.onTextSelected(text, singleWord, centerY)
        }
        pageView.onPictureLongPress = ::openPicture
        pageView.onLinkTap = { link -> if (readAloud.speaking) readAloud.pause() else links.follow(link) }
        pageView.onNoWords = {
            dialogs.toast("No text to select on this page (it may be a scanned picture).")
        }

        val uri = intent?.data
        if (uri != null && savedInstanceState == null) library.openUri(uri) else library.restoreLastBook()
        askForLogAccess()
    }

    private val readerListener = object : Reader.Listener {
        override fun onClosing() {
            sidebar.hide() // its rows belong to the book being closed
            readAloud.stop()
            sync.pushPosition() // the book being replaced
        }

        override fun onOpened(title: String) = showTitleInRecents(title)
        override fun onPageShown() = awake.stayAwake()
        override fun onFirstPageShown() = sync.checkRemotePosition()
        override fun onBackStackChanged() = updateBackHandler()
        override fun onChapterTextReplaced() = readAloud.onChapterTextReplaced()
        override fun offsetToShow(at: Int) = readAloud.offsetToShow(at)
        override fun onChapterShown() = readAloud.onChapterShown()
    }

    /**
     * Once: asks for the storage access that error logs in local/book/logs need. Without it,
     * they go to the app's own folder (the error message says where).
     */
    private fun askForLogAccess() {
        if (ErrorLog.canWriteShared(this) || prefs.getBoolean("asked_log_access", false)) return
        prefs.edit().putBoolean("asked_log_access", true).apply()
        val settings = Build.VERSION.SDK_INT >= 30
        dialogs.show(
            dialogs.builder()
                .setTitle("Error logs")
                .setMessage(
                    "If something goes wrong, Book saves the details in ${ErrorLog.sharedDir().path.substringAfter("/0/")} " +
                        "on this device. That needs access to its storage." +
                        (if (settings) "\n\nIn the next screen, turn on \"Allow access to manage all files\"." else "")
                )
                .setPositiveButton("Allow") { _, _ ->
                    if (settings) {
                        try {
                            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                        } catch (e: ActivityNotFoundException) {
                            try {
                                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            } catch (e2: ActivityNotFoundException) {
                                dialogs.toast("This device has no setting for it: logs stay in the app's folder.", long = true)
                            }
                        }
                    } else {
                        requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), Requests.LOG_ACCESS)
                    }
                }
                .setNegativeButton("Not now", null),
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let { library.openUri(it) }
    }

    override fun onResume() {
        super.onResume()
        // Back from another app or screen turned on: another device may have read on.
        if (reader.isOpen && !reader.firstPagePending) sync.checkRemotePosition()
    }

    override fun onPause() {
        super.onPause()
        if (readAloud.speaking) readAloud.pause() // no background reading: stops with the screen
        sync.pushPosition() // leaving the app or screen turning off
    }

    override fun onDestroy() {
        reader.release()
        words.release()
        workers.shutdown() // lets closing the book, a pending upload or a copy to the shared folder finish
        readAloud.shutdown()
        super.onDestroy()
    }

    @Deprecated("Plain Activity API; fine for this minimal app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            Requests.OPEN_BOOK -> data.data?.let { library.openUri(it) }
            Requests.FOLDER -> data.data?.let { sync.useSharedFolder(it) }
            Requests.DICTIONARY -> words.onPicked(data)
        }
    }

    /** Labels this app's card in the recent-apps screen with the book title instead of "Book". */
    private fun showTitleInRecents(title: String) {
        val description = if (Build.VERSION.SDK_INT >= 33) {
            ActivityManager.TaskDescription.Builder().setLabel(title).build()
        } else {
            @Suppress("DEPRECATION") ActivityManager.TaskDescription(title)
        }
        setTaskDescription(description)
    }

    /** Long-press on a picture: show it full screen, at the screen's resolution. */
    private fun openPicture(picture: PictureSpan) {
        if (reader.book == null) return
        if (readAloud.speaking) readAloud.pause()
        val metrics = resources.displayMetrics
        reader.decodeToFit(picture, metrics.widthPixels, metrics.heightPixels) { bitmap ->
            if (bitmap == null) dialogs.message("Picture", "This picture can't be shown.")
            else PictureViewer(this, bitmap) { bitmap.recycle() }.show()
        }
    }

    /** The menu switched night mode: the screen's own colors follow. */
    private fun onNightChanged() {
        root.setBackgroundColor(Ink.paper)
        frame.setBackgroundColor(Ink.paper)
        readAloud.recolor()
        updateSystemBars()
        pageView.invalidate()
    }

    /** Dark status and navigation bar icons on white, light ones in night mode. */
    private fun updateSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !Ink.night
            isAppearanceLightNavigationBars = !Ink.night
        }
    }

    private fun deviceName(): String {
        val maker = Build.MANUFACTURER.replaceFirstChar { it.titlecase() }
        return if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else "$maker ${Build.MODEL}"
    }

    // ---------------------------------------------------------------- Back and keys

    /** Returns to where the last followed link was tapped. */
    private fun goBack() {
        if (!reader.canGoBack) return
        if (readAloud.speaking) readAloud.pause()
        reader.goBack()
    }

    /** The system Back gesture goes back along followed links while there are any, else as usual. */
    private val backCallback: Any? by lazy {
        if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { goBack() } else null
    }

    private fun updateBackHandler() {
        if (Build.VERSION.SDK_INT < 33) return
        val callback = backCallback as android.window.OnBackInvokedCallback
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        if (reader.canGoBack) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        }
    }

    @Deprecated("Used below Android 13 only; newer versions use updateBackHandler")
    override fun onBackPressed() {
        if (sidebar.goBack()) return
        if (reader.canGoBack) goBack() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** While the menu shows, the Back gesture goes up in it (before the links' Back). */
    private val sidebarBackCallback: Any? by lazy {
        if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { sidebar.goBack() } else null
    }

    private fun updateSidebarBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val callback = sidebarBackCallback as android.window.OnBackInvokedCallback
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        if (sidebar.isShowing) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val volumeKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (readAloud.active && volumeKey) return super.onKeyDown(keyCode, event) // loudness while listening
        if (sidebar.isShowing) {
            when (keyCode) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> sidebar.hide()
                in PAGE_KEYS, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP -> {}
                else -> return super.onKeyDown(keyCode, event)
            }
            return true
        }
        if (readAloud.speaking && keyCode in PAGE_KEYS) {
            readAloud.pause()
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_SPACE -> reader.nextPage()
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> reader.prevPage()
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> menu.showMenu()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private companion object {
        val PAGE_KEYS = setOf(
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU,
        )
    }
}
