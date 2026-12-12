package com.taocrypt.micmask.perftest

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * qnntest-9「导出日志」用的只读文件提供者（等价于 FileProvider，只开放 cacheDir/export 下的文件，免引 androidx.core）。
 * content://com.taocrypt.micmask.perftest.export/<文件名>，经 ACTION_SEND + FLAG_GRANT_READ_URI_PERMISSION 临时授权给接收方。
 */
class ExportProvider : ContentProvider() {
    private fun file(uri: Uri): File? {
        val name = uri.lastPathSegment ?: return null
        val dir = File(context!!.cacheDir, "export")
        val f = File(dir, name)
        return if (f.parentFile?.canonicalPath == dir.canonicalPath && f.isFile) f else null
    }
    override fun onCreate() = true
    override fun getType(uri: Uri) = if (uri.lastPathSegment?.endsWith(".zip") == true) "application/zip" else "text/plain"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(uri) ?: throw java.io.FileNotFoundException(uri.toString()), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val f = file(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols).apply {
            if (f != null) addRow(cols.map { c -> when (c) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } })
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object { const val AUTHORITY = "com.taocrypt.micmask.perftest.export" }
}
