package com.guny90.reader

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.text.format.DateUtils
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.guny90.reader.sync.PositionSync
import com.guny90.reader.sync.SharedFolder

/**
 * Keeping devices in step: the reading position on a KOReader sync server, and the books in a
 * folder a sync app shares between devices. Main thread only.
 */
class SyncController(
    private val activity: Activity,
    private val reader: Reader,
    private val positionSync: PositionSync,
    private val sharedFolder: SharedFolder,
    private val library: Library,
    private val dialogs: Dialogs,
    private val workers: Workers,
) {
    // ---------------------------------------------------------------- reading position

    /** Uploads the position in the background; failures (e.g. no Wi-Fi) are retried next time. */
    fun pushPosition(force: Boolean = false, onDone: ((Exception?) -> Unit)? = null) {
        val hash = reader.bookHash
        if (!positionSync.isEnabled || hash == null || (reader.pages == null && reader.pdf == null)) {
            onDone?.invoke(null)
            return
        }
        val position = reader.currentPosition()
        val percentage = reader.percentRead()
        workers.syncWorker.execute {
            val error = try { positionSync.push(hash, position, percentage, force); null } catch (e: Exception) { e }
            if (onDone != null) workers.post { onDone(error) }
        }
    }

    /** Offers to jump if another device uploaded a different position since we last looked. */
    fun checkRemotePosition(onDone: ((found: Boolean, error: Exception?) -> Unit)? = null) {
        val hash = reader.bookHash
        if (!positionSync.isEnabled || hash == null) {
            onDone?.invoke(false, null)
            return
        }
        val current = reader.currentPosition()
        workers.syncWorker.execute {
            val (remote, error) = try { positionSync.pullNewer(hash, current) to null } catch (e: Exception) { null to e }
            workers.post {
                if (remote != null && hash == reader.bookHash) offerRemotePosition(hash, remote)
                onDone?.invoke(remote != null, error)
            }
        }
    }

    private fun offerRemotePosition(hash: String, remote: PositionSync.Remote) {
        val d = reader.pdf
        val (unit, count, here) = when {
            d != null -> Triple("page", d.pageCount, reader.pdfPage)
            else -> Triple("chapter", reader.book?.spine?.size ?: return, reader.chapter)
        }
        val now = System.currentTimeMillis()
        val whenRead = if (now - remote.timestamp * 1000 < DateUtils.MINUTE_IN_MILLIS) "just now"
        else DateUtils.getRelativeTimeSpanString(remote.timestamp * 1000, now, DateUtils.MINUTE_IN_MILLIS)
        val message = "${remote.device} is at ${(remote.percentage * 100).toInt()}% " +
            "($unit ${remote.position.chapter + 1} of $count), $whenRead.\n\n" +
            "This device is at ${(reader.percentRead() * 100).toInt()}% ($unit ${here + 1})."
        dialogs.show(
            dialogs.builder()
                .setTitle("Continue from ${remote.device}?")
                .setMessage(message)
                .setPositiveButton("Go there") { _, _ ->
                    positionSync.markSeen(hash, remote.timestamp)
                    reader.goTo(remote.position)
                }
                .setNegativeButton("Stay here") { _, _ -> positionSync.declined(hash, remote.timestamp) }
                .setOnCancelListener { positionSync.declined(hash, remote.timestamp) }
        )
    }

    /** "Signed in as …", or "Off". */
    val positionLabel get() = if (positionSync.isEnabled) positionSync.username else "Off"

    /** The account, or signing in if there's none. Back goes to [back]. */
    fun showPositionSettings(back: () -> Unit) {
        if (!positionSync.isEnabled) return showSignIn(back)
        dialogs.show(
            dialogs.builder()
                .setTitle("Sync reading position")
                .setMessage(
                    "Signed in as ${positionSync.username}\nServer: ${positionSync.server}\n\n" +
                        "The position is uploaded when you leave the app or turn off the screen, " +
                        "and checked when you open a book or come back to it. " +
                        "Use the same account on your other devices."
                )
                .setPositiveButton("Sync now") { _, _ -> syncNow() }
                .setNegativeButton("Sign out") { _, _ -> positionSync.signOut() }
                .setNeutralButton("Close", null),
            back,
        )
    }

    private fun syncNow() {
        if (reader.bookHash == null) return dialogs.message("Sync", "Open a book first.")
        pushPosition(force = true) { pushError ->
            checkRemotePosition { found, pullError ->
                val error = pushError ?: pullError
                when {
                    error != null -> dialogs.message("Sync failed", error.message ?: error.javaClass.simpleName)
                    !found -> dialogs.message("Sync", "Up to date. This book's position is saved on the server.")
                }
            }
        }
    }

    private fun showSignIn(back: () -> Unit) {
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        fun field(hint: String, value: String = "", password: Boolean = false) = EditText(activity).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val server = field("Server", positionSync.server)
        val user = field("Username", positionSync.username ?: "")
        val password = field("Password", password = true)
        val status = TextView(activity).apply {
            text = "Uses a KOReader sync server. Use the same account on every device."
            setPadding(0, pad / 2, 0, 0)
        }
        val form = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(server)
            addView(user)
            addView(password)
            addView(status)
        }
        val dialog = dialogs.show(
            dialogs.builder()
                .setTitle("Sync reading position")
                .setView(form)
                .setPositiveButton("Sign in", null)
                .setNeutralButton("Create account", null)
                .setNegativeButton("Cancel", null),
            back,
        )
        // Own click handling so the dialog stays open while connecting and on errors.
        fun submit(register: Boolean) {
            val url = server.text.toString().trim()
            val name = user.text.toString().trim()
            val pass = password.text.toString()
            val problem = when {
                !url.startsWith("https://") && !url.startsWith("http://") -> "The server address must start with https://"
                name.isEmpty() || name.contains(':') -> "Enter a username (without \":\")."
                pass.isEmpty() -> "Enter a password."
                else -> null
            }
            if (problem != null) {
                status.text = problem
                return
            }
            status.text = if (register) "Creating account…" else "Signing in…"
            workers.syncWorker.execute {
                val error = try { positionSync.signIn(url, name, pass, register); null } catch (e: Exception) { e }
                workers.post {
                    if (error != null) {
                        status.text = error.message ?: error.javaClass.simpleName
                    } else {
                        dialog.dismiss()
                        dialogs.message("Sync", "Signed in as $name.")
                        checkRemotePosition()
                    }
                }
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit(register = false) }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { submit(register = true) }
    }

    // ---------------------------------------------------------------- shared books folder

    /** The folder's name, or "Off". */
    val folderLabel get() = if (sharedFolder.isEnabled) sharedFolder.displayName else "Off"

    /** What the shared folder is, and choosing it. Back goes to [back]. */
    fun showFolderSettings(back: () -> Unit) {
        val builder = dialogs.builder().setTitle("Sync books")
        if (!sharedFolder.isEnabled) {
            builder.setMessage(
                "Book can use a folder that a sync app, such as Syncthing or FolderSync, keeps the same on all " +
                    "your devices. Books you open are copied into it, and books in it appear in the Library " +
                    "on every device.\n\nSet up the sync app first, then choose its folder here, on each device."
            )
                .setPositiveButton("Choose folder…") { _, _ -> pickSharedFolder() }
                .setNegativeButton("Cancel", null)
        } else {
            builder.setMessage(
                "Folder: ${sharedFolder.displayName}\n\nBooks you open are copied into this folder, and books " +
                    "in it appear in the Library (marked ⇣) until you open them."
            )
                .setPositiveButton("Change folder…") { _, _ -> pickSharedFolder() }
                .setNegativeButton("Stop using") { _, _ -> sharedFolder.clear() }
                .setNeutralButton("Close", null)
        }
        dialogs.show(builder, back)
    }

    private fun pickSharedFolder() {
        try {
            activity.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), Requests.FOLDER)
        } catch (e: ActivityNotFoundException) {
            dialogs.message("Sync books", "This device has no folder picker, so a shared folder can't be chosen.")
        }
    }

    /** Starts using [tree], chosen with [pickSharedFolder], as the shared folder and copies the library's books into it. */
    fun useSharedFolder(tree: Uri) {
        val busy = dialogs.show(dialogs.builder().setMessage("Copying your books to the folder…").setCancelable(false))
        workers.folderWorker.execute {
            val (title, message) = try {
                sharedFolder.set(tree)
                val before = sharedFolder.books().map { it.hash }.toSet()
                var copied = 0
                for (entry in library.entries()) {
                    val hash = entry.fileName.substringBeforeLast('.')
                    if (hash in before) continue
                    sharedFolder.add(library.file(entry), entry.title, hash, entry.isPdf)
                    copied++
                }
                "Sync books" to "Using the folder ${sharedFolder.displayName}.\n\n" +
                    (if (copied == 0) "Your books were already there." else "Copied $copied ${if (copied == 1) "book" else "books"} into it.")
            } catch (e: Exception) {
                "Could not use this folder" to (e.message ?: e.javaClass.simpleName)
            }
            workers.post {
                busy.dismiss()
                dialogs.message(title, message)
            }
        }
    }
}
