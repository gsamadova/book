package com.guny90.reader

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns

/** Request codes of the screens the app opens for a result (file and folder pickers, permissions). */
object Requests {
    const val OPEN_BOOK = 1
    const val DICTIONARY = 2
    const val FOLDER = 3
    const val LOG_ACCESS = 4
}

/** The name of the file at [uri], as the app that has it shows it; null if unknown. */
fun ContentResolver.displayName(uri: Uri): String? = try {
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
} catch (e: Exception) {
    null
} ?: uri.lastPathSegment?.substringAfterLast('/')
