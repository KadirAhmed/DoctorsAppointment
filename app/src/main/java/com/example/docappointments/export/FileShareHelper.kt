package com.example.docappointments.export

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

/**
 * In-app file sharing, viewing, and saved-export management helper for Doctor Appointments.
 * Supports FileProvider URIs, MediaStore Downloads URIs, and SAF-picked URIs.
 */
object FileShareHelper {

    data class ExportedFileItem(
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
        val modifiedMillis: Long,
        val mimeType: String,
        val legacyFilePath: String? = null
    )

    fun shareFile(
        context: Context,
        uri: Uri,
        mimeType: String = AppointmentExcelExporter.MIME_XLSX,
        chooserTitle: String = "Share file",
        subject: String? = null
    ) {
        val displayName = queryDisplayName(context, uri)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            if (!subject.isNullOrBlank()) {
                putExtra(Intent.EXTRA_SUBJECT, subject)
            }
            clipData = ClipData.newRawUri(displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(shareIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app available to share this file.", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareMultipleFiles(
        context: Context,
        uris: List<Uri>,
        mimeType: String = "*/*",
        chooserTitle: String = "Share files"
    ) {
        if (uris.isEmpty()) {
            Toast.makeText(context, "No files selected to share.", Toast.LENGTH_SHORT).show()
            return
        }
        if (uris.size == 1) {
            val single = uris.first()
            val resolvedMime = context.contentResolver.getType(single) ?: mimeType
            shareFile(context, single, resolvedMime, chooserTitle)
            return
        }

        val clip = ClipData.newRawUri(queryDisplayName(context, uris.first()), uris.first())
        for (i in 1 until uris.size) {
            clip.addItem(ClipData.Item(uris[i]))
        }

        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mimeType
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, chooserTitle).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(chooser)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, "No app available to share these files.", Toast.LENGTH_SHORT).show()
        }
    }

    fun sharePickedFile(context: Context, uri: Uri) {
        val displayName = queryDisplayName(context, uri)
        val mime = context.contentResolver.getType(uri) ?: guessMimeFromName(displayName)
        shareFile(
            context = context,
            uri = uri,
            mimeType = mime,
            chooserTitle = "Share $displayName",
            subject = displayName
        )
    }

    fun openFile(
        context: Context,
        uri: Uri,
        mimeType: String = AppointmentExcelExporter.MIME_XLSX
    ) {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(Intent.createChooser(viewIntent, "Open with"))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                context,
                "Install Excel or Google Sheets to open this file.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * Lists .xlsx files exported by Doctor Appointments into Downloads/DoctorAppointments/.
     * Zero storage permissions needed on API 29+ for files created by this app.
     */
    fun listSavedExports(context: Context): List<ExportedFileItem> {
        val items = mutableListOf<ExportedFileItem>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val selectionArgs = arrayOf("%${AppointmentExcelExporter.DOWNLOAD_SUBFOLDER}%", "%.xlsx")
            val sortOrder = "${MediaStore.Downloads.DATE_MODIFIED} DESC"

            context.contentResolver.query(
                collection,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(collection, id)
                    val name = cursor.getString(nameCol) ?: "export.xlsx"
                    val size = cursor.getLong(sizeCol)
                    val modMs = cursor.getLong(modCol) * 1000L
                    val mime = cursor.getString(mimeCol) ?: AppointmentExcelExporter.MIME_XLSX
                    items.add(ExportedFileItem(uri, name, size, modMs, mime))
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                AppointmentExcelExporter.DOWNLOAD_SUBFOLDER
            )
            dir.listFiles { f -> f.isFile && f.name.endsWith(".xlsx", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { file ->
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        file
                    )
                    items.add(
                        ExportedFileItem(
                            uri = uri,
                            name = file.name,
                            sizeBytes = file.length(),
                            modifiedMillis = file.lastModified(),
                            mimeType = AppointmentExcelExporter.MIME_XLSX,
                            legacyFilePath = file.absolutePath
                        )
                    )
                }
        }
        return items
    }

    fun deleteExport(context: Context, item: ExportedFileItem): Boolean {
        return try {
            if (item.legacyFilePath != null) {
                File(item.legacyFilePath).delete()
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        } catch (_: SecurityException) {
            false
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "DoctorAppointments_File"
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }

    private fun guessMimeFromName(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "xlsx" -> AppointmentExcelExporter.MIME_XLSX
            "xls" -> "application/vnd.ms-excel"
            "csv" -> "text/csv"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            else -> "*/*"
        }
}
