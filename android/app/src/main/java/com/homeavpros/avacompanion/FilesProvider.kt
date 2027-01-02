package com.homeavpros.avacompanion

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Read-only content provider that serves files under the app's external files dir
 * (where received transfers land), so a notification's "open" intent can hand the
 * file to another app. No AndroidX, so this replaces androidx FileProvider.
 */
class FilesProvider : ContentProvider() {

    private fun root(): File? = context?.getExternalFilesDir(null)

    private fun resolve(uri: Uri): File? {
        val root = root() ?: return null
        val rel = uri.path?.trim('/') ?: return null
        val f = File(root, rel)
        return try {
            val rc = root.canonicalFile
            val fc = f.canonicalFile
            if ((fc == rc || fc.path.startsWith(rc.path + File.separator)) && fc.isFile) fc else null
        } catch (_: Exception) { null }
    }

    override fun onCreate() = true

    override fun getType(uri: Uri) = "application/octet-stream"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = resolve(uri) ?: return null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        cursor.addRow(cols.map { when (it) {
            OpenableColumns.DISPLAY_NAME -> f?.name ?: uri.lastPathSegment
            OpenableColumns.SIZE -> f?.length() ?: 0L
            else -> null
        } }.toTypedArray())
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
