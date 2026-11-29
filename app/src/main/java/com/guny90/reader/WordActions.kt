package com.guny90.reader

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.guny90.reader.dict.DefinitionText
import com.guny90.reader.dict.Dictionaries
import java.io.File

/**
 * What selecting words does: look them up in a dictionary, send them to Google Translate, or
 * copy them. Also adds and removes dictionaries. Main thread only.
 */
class WordActions(
    private val activity: Activity,
    private val pageView: PageView,
    private val dictionaries: Dictionaries,
    private val reader: Reader,
    private val readAloud: ReadAloudController,
    private val settings: ReaderSettings,
    private val state: ReadingState,
    private val dialogs: Dialogs,
    private val workers: Workers,
) {
    private var popup: LookupPopup? = null
    private var lookupId = 0
    private var popupDict: Dictionaries.Info? = null

    /**
     * One gesture, no menu: by default one word opens the dictionary and several words open
     * Google Translate. Falls back when the chosen tool isn't available; "Ask" shows the list.
     */
    fun onTextSelected(text: String, singleWord: Boolean, centerY: Int) {
        val hasDictionary = dictionaries.list().isNotEmpty()
        val translate = translateIntent(text)
        val oneWord = settings.oneWordAction
        if (singleWord) {
            when {
                oneWord == OneWord.DICTIONARY && hasDictionary -> return lookUpWord(text, centerY)
                oneWord == OneWord.TRANSLATE && translate != null -> return openTranslate(translate)
                oneWord != OneWord.ASK && hasDictionary -> return lookUpWord(text, centerY)
                oneWord != OneWord.ASK && translate != null -> return openTranslate(translate)
            }
        } else {
            when {
                settings.severalWordsAction == SeveralWords.TRANSLATE && translate != null -> return openTranslate(translate)
                settings.severalWordsAction != SeveralWords.ASK -> return copyText(text)
            }
        }
        askSelectionAction(text, singleWord, centerY)
    }

    /** The action list: Dictionary (one word only), Google Translate (if installed), Copy. */
    private fun askSelectionAction(text: String, singleWord: Boolean, centerY: Int) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        if (singleWord && dictionaries.list().isNotEmpty()) actions += "Dictionary" to { lookUpWord(text, centerY) }
        translateIntent(text)?.let { intent -> actions += "Google Translate" to { openTranslate(intent) } }
        actions += "Copy" to { copyText(text) }
        val title = if (text.length > 60) "“" + text.take(57).trimEnd() + "…”" else "“$text”"
        dialogs.list(title, actions.map { it.first }, onCancel = { pageView.clearSelection() }) { actions[it].second() }
    }

    /**
     * Google Translate's "translate selected text" screen (PROCESS_TEXT), falling back to sharing
     * the text with it. Null if the app isn't installed. Translate needs internet unless
     * the languages were downloaded for offline use in the Translate app.
     */
    private fun translateIntent(text: String): Intent? {
        val process = Intent(Intent.ACTION_PROCESS_TEXT)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_PROCESS_TEXT, text)
            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
            .setPackage(GOOGLE_TRANSLATE)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
            .setPackage(GOOGLE_TRANSLATE)
        return listOf(process, send).firstOrNull { activity.packageManager.queryIntentActivities(it, 0).isNotEmpty() }
    }

    private fun openTranslate(intent: Intent) {
        pageView.clearSelection()
        try {
            activity.startActivity(intent)
        } catch (e: Exception) {
            dialogs.message("Google Translate", "Could not open Google Translate.\n${e.message ?: ""}")
        }
    }

    private fun copyText(text: String) {
        pageView.clearSelection()
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Book", text))
        // Android 13+ shows its own "copied" confirmation.
        if (Build.VERSION.SDK_INT < 33) dialogs.toast("Copied")
    }

    // ---------------------------------------------------------------- dictionary lookup

    /** Dictionary flow: pick the book's dictionary (asking once if there are several), then look up. */
    private fun lookUpWord(word: String, centerY: Int) {
        val dicts = dictionaries.list()
        if (dicts.isEmpty()) {
            pageView.clearSelection()
            dialogs.show(
                dialogs.builder()
                    .setTitle("No dictionary")
                    .setMessage("Add a StarDict dictionary to look up words.")
                    .setPositiveButton("Add…") { _, _ -> pickDictionary() }
                    .setNegativeButton("Close", null)
            )
            return
        }
        val saved = reader.stateId?.let(state::dictionary)
        val chosen = dicts.firstOrNull { it.id == saved } ?: dicts.singleOrNull()
        if (chosen != null) {
            lookUp(chosen, word, centerY)
        } else {
            chooseDictionary(dicts, onCancel = { pageView.clearSelection() }) { lookUp(it, word, centerY) }
        }
    }

    private fun chooseDictionary(
        dicts: List<Dictionaries.Info>,
        onCancel: (() -> Unit)? = null,
        onChosen: (Dictionaries.Info) -> Unit,
    ) {
        dialogs.list("Dictionary for this book", dicts.map { it.name }, onCancel) { i ->
            reader.stateId?.let { state.setDictionary(it, dicts[i].id) }
            onChosen(dicts[i])
        }
    }

    private fun lookUp(dict: Dictionaries.Info, word: String, centerY: Int) {
        val id = ++lookupId
        workers.dictWorker.execute {
            val content = try {
                val result = dictionaries.lookup(dict.id, word)
                if (result.definitions.isNotEmpty()) {
                    LookupPopup.Content(
                        title = result.definitions.first().word,
                        body = DefinitionText.format(result.definitions),
                        dictName = result.dictName,
                    )
                } else {
                    LookupPopup.Content(
                        title = word,
                        body = null,
                        note = if (result.suggestions.isEmpty()) "Not found." else "Not found. Nearest entries:",
                        suggestions = result.suggestions,
                        dictName = result.dictName,
                    )
                }
            } catch (e: Exception) {
                LookupPopup.Content(word, null, note = "Dictionary error: ${e.message}", dictName = dict.name)
            }
            workers.post { if (id == lookupId) showLookup(content, dict, word, centerY) }
        }
    }

    private fun showLookup(content: LookupPopup.Content, dict: Dictionaries.Info, word: String, centerY: Int) {
        popupDict = dict
        val current = popup
        if (current != null && current.isShowing) {
            current.update(content)
            return
        }
        val newPopup = LookupPopup(
            activity,
            centerY,
            onSuggestion = { suggestion -> lookUp(popupDict ?: dict, suggestion, centerY) },
            onChangeDictionary = {
                chooseDictionary(dictionaries.list()) { chosen -> lookUp(chosen, word, centerY) }
            },
            onSpeak = if (readAloud.hasEngine) { shown -> readAloud.speakWord(shown) } else null,
            onTranslate = translateIntent(word)?.let { intent -> { openTranslate(intent) } },
            onCopy = { copyText(word) },
            onDismiss = {
                popup = null
                pageView.clearSelection()
            },
        )
        popup = newPopup
        newPopup.show(content)
    }

    // ---------------------------------------------------------------- adding and removing dictionaries

    fun confirmRemove(dict: Dictionaries.Info, back: () -> Unit) {
        dialogs.show(
            dialogs.builder()
                .setTitle("Remove dictionary?")
                .setMessage(dict.name)
                .setPositiveButton("Remove") { _, _ ->
                    workers.dictWorker.execute {
                        dictionaries.remove(dict.id)
                        workers.post(back)
                    }
                }
                .setNegativeButton("Cancel", null),
            back,
        )
    }

    fun pickDictionary() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            activity.startActivityForResult(intent, Requests.DICTIONARY)
        } catch (e: ActivityNotFoundException) {
            try {
                activity.startActivityForResult(
                    Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
                    Requests.DICTIONARY,
                )
            } catch (e2: ActivityNotFoundException) {
                dialogs.message("Dictionaries", "No file picker found on this device.")
            }
        }
    }

    /** The files chosen with [pickDictionary]. */
    fun onPicked(data: Intent) {
        val clip = data.clipData
        val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri }
        else listOfNotNull(data.data)
        if (uris.isNotEmpty()) install(uris)
    }

    private fun install(uris: List<Uri>) {
        val busy = dialogs.show(dialogs.builder().setMessage("Adding dictionary…").setCancelable(false))
        workers.dictWorker.execute {
            val temp = File(activity.cacheDir, "dict-import")
            val (title, message) = try {
                temp.deleteRecursively()
                temp.mkdirs()
                val files = uris.mapIndexed { i, uri ->
                    val name = activity.contentResolver.displayName(uri) ?: "file$i"
                    val copy = File(temp, "$i-${name.substringAfterLast('/')}")
                    val input = activity.contentResolver.openInputStream(uri) ?: error("Cannot read $name")
                    input.use { inp -> copy.outputStream().use { inp.copyTo(it, 64 * 1024) } }
                    name to copy
                }
                val names = dictionaries.install(files)
                "Dictionary added" to names.joinToString("\n")
            } catch (e: Dictionaries.UserError) {
                "Could not add dictionary" to (e.message ?: "")
            } catch (e: Exception) {
                "Could not add dictionary" to (e.message ?: e.javaClass.simpleName)
            } finally {
                temp.deleteRecursively()
            }
            workers.post {
                busy.dismiss()
                dialogs.message(title, message)
            }
        }
    }

    /** The app is closing: closes the dictionaries on their thread, before it's shut down. */
    fun release() {
        workers.dictWorker.execute { dictionaries.closeAll() }
    }

    private companion object {
        const val GOOGLE_TRANSLATE = "com.google.android.apps.translate"
    }
}
