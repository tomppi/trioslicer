package com.rawmechatronics.easyscanner

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.io.IOException
import java.util.Locale

/**
 * Generates the exact 1:1 A4 vector PDF of 12 mm `DICT_4X4_50` tracking tags via [TagSheetPdf],
 * saves it to `Download/EasyScanner/`, and launches Android's Share / Print chooser.
 */
object TagSheetExporter {
    private const val TAG = "TagSheetExporter"
    private const val PDF_MIME = "application/pdf"

    fun saveAndShareA4Pdf(ctx: Context, tagSizeMm: Double = TagSheetPdf.DEFAULT_TAG_SIZE_MM) {
        val appCtx = ctx.applicationContext
        val main = Handler(Looper.getMainLooper())
        Thread {
            val sizeLabel = if (tagSizeMm == tagSizeMm.toInt().toDouble()) {
                "${tagSizeMm.toInt()}mm"
            } else {
                String.format(Locale.US, "%.1fmm", tagSizeMm)
            }
            val fileName = "easyscanner-aruco-$sizeLabel-a4.pdf"
            val pdfBytes = TagSheetPdf.generateA4PdfBytes(tagSizeMm)
            val spec = TagSheetPdf.computeLayout(tagSizeMm)

            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, PDF_MIME)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + SessionExport.DOWNLOADS_DIR,
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            var uri: Uri? = null
            try {
                val resolver = appCtx.contentResolver
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("MediaStore refused the PDF entry")
                resolver.openOutputStream(uri)!!.use { it.write(pdfBytes) }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                Log.w(TAG, "saving tag sheet PDF failed", e)
                uri?.let { runCatching { appCtx.contentResolver.delete(it, null, null) } }
                uri = null
            }

            main.post {
                if (uri == null) {
                    Toast.makeText(ctx, "Could not save $fileName to Downloads", Toast.LENGTH_LONG).show()
                    return@post
                }
                Toast.makeText(
                    ctx,
                    "Saved ${spec.totalStickers} × $sizeLabel tags to Download/${SessionExport.DOWNLOADS_DIR}/$fileName — print at 100% scale",
                    Toast.LENGTH_LONG,
                ).show()
                val send = Intent(Intent.ACTION_SEND)
                    .setType(PDF_MIME)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "EasyScanner $sizeLabel Tracking Tags (A4 PDF)")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val chooser = Intent.createChooser(send, "Print or Share 12mm Tag Sheet (A4 PDF)")
                if (ctx !is android.app.Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { ctx.startActivity(chooser) }
            }
        }.start()
    }
}
