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
 * Minimal content provider that serves the downloaded update APK to the system installer.
 * (The app has no AndroidX, so we can't use androidx FileProvider.) Serving the APK through a
 * content:// URI lets us launch the standard installer UI, where Play Protect's "Install anyway"
 * is offered inline — unlike the PackageInstaller session API, which can hang on these devices.
 */
class ApkProvider : ContentProvider() {
    private fun apk() = File(context!!.cacheDir, "update.apk")

    override fun onCreate() = true

    override fun getType(uri: Uri) = "application/vnd.android.package-archive"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(apk(), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = apk()
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols)
        cursor.addRow(cols.map { when (it) {
            OpenableColumns.DISPLAY_NAME -> "ava-remote-companion.apk"
            OpenableColumns.SIZE -> f.length()
            else -> null
        } }.toTypedArray())
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
}
