package com.tomppi.enderslicer.splat

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.rawmechatronics.easyscanner.SessionExport
import java.io.File
import java.io.IOException

/**
 * Copies exported STL meshes or PLY/splat clouds to `Download/EasyScanner/` via
 * `MediaStore.Downloads` (requiring no storage permission on API 29+) and offers the standard
 * Android Share sheet.
 */
object StlExport {
    private const val TAG = "StlExport"
    const val STL_MIME = "model/stl"
    const val PLY_MIME = "application/octet-stream"

    data class Saved(val uri: Uri, val relativePath: String)

    fun copyToDownloads(
        context: Context,
        file: File,
        mimeType: String = if (file.extension.equals("stl", ignoreCase = true)) STL_MIME else PLY_MIME,
    ): Saved {
        require(file.isFile && file.length() > 0L) { "File not found: ${file.name}" }
        val relDir = Environment.DIRECTORY_DOWNLOADS + "/" + SessionExport.DOWNLOADS_DIR
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, relDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        var uri: Uri? = null
        try {
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("MediaStore refused the entry")
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IOException("Could not open Downloads stream")
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null,
            )
            return Saved(uri = uri, relativePath = "${SessionExport.DOWNLOADS_DIR}/${file.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Copy to Downloads failed for ${file.name}", e)
            uri?.let { resolver.delete(it, null, null) }
            throw e
        }
    }

    fun launchShare(context: Context, uri: Uri, mimeType: String, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeType)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, title))
    }
}
