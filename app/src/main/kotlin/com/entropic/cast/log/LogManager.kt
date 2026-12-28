package com.entropic.cast.log

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single Master Log Manager for EntropicCast.
 *
 * Enforces rule: NO separate log files for each run.
 * Appends all diagnostics, probes, RTSP handshakes, and errors into ONE single file:
 *   /Downloads/EntropicCast_Master_Log.txt
 *
 * Features:
 *  - Appends to existing master file (never overwrites).
 *  - Includes timestamped section banners (`=== LOG ENTRY [2026-12-26 02:00:15] - AIRPLAY_RTSP ===`).
 *  - Fallback error logging: If MediaStore fails, appends to app-private storage or legacy Downloads.
 *  - Internal error log file (`EntropicCast_Save_Errors.log`) for debugging save issues.
 */
object LogManager {

    private const val MASTER_LOG_FILENAME = "EntropicCast_Master_Log.txt"
    private const val SAVE_ERROR_FILENAME = "EntropicCast_Save_Errors.log"
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun appendToMasterLog(
        context: Context,
        tag: String,
        content: String,
        onResult: ((ok: Boolean, message: String) -> Unit)? = null
    ) {
        val timestamp = dateFmt.format(Date())
        val banner = "\n\n========================================================================\n" +
                "=== LOG ENTRY [$timestamp] - ${tag.uppercase()}\n" +
                "========================================================================\n"
        val entryText = banner + content.trim() + "\n"

        var success = false
        var logMsg = ""

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                success = appendViaMediaStore(context, MASTER_LOG_FILENAME, entryText)
                if (success) {
                    logMsg = "Appended to /Downloads/$MASTER_LOG_FILENAME"
                } else {
                    logMsg = "MediaStore append returned false, trying fallback"
                }
            }
        } catch (t: Throwable) {
            logSaveError(context, "MediaStore append error: ${t.message}")
        }

        if (!success) {
            try {
                success = appendViaLegacyFile(MASTER_LOG_FILENAME, entryText)
                if (success) {
                    logMsg = "Appended via direct file to /Downloads/$MASTER_LOG_FILENAME"
                }
            } catch (t: Throwable) {
                logSaveError(context, "Legacy file append error: ${t.message}")
            }
        }

        if (!success) {
            try {
                success = appendToInternalFile(context, MASTER_LOG_FILENAME, entryText)
                if (success) {
                    logMsg = "Saved to internal app storage (Downloads inaccessible)"
                }
            } catch (t: Throwable) {
                logSaveError(context, "Internal file append error: ${t.message}")
                logMsg = "All save mechanisms failed: ${t.message}"
            }
        }

        onResult?.invoke(success, logMsg)
    }

    /**
     * Appends raw pre-formatted timeline lines to the single master log file
     * without adding a section banner per line. Used by [SessionTimeline].
     */
    @Synchronized
    fun appendRawBatch(context: Context, rawText: String): Boolean {
        if (rawText.isEmpty()) return true
        val bytes = rawText.toByteArray(Charsets.UTF_8)
        var success = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                success = appendViaMediaStore(context, MASTER_LOG_FILENAME, bytes)
            }
        } catch (t: Throwable) {
            logSaveError(context, "MediaStore raw batch error: ${t.message}")
        }
        if (!success) {
            try {
                success = appendViaLegacyFile(MASTER_LOG_FILENAME, rawText)
            } catch (t: Throwable) {
                logSaveError(context, "Legacy raw batch error: ${t.message}")
            }
        }
        if (!success) {
            try {
                success = appendToInternalFile(context, MASTER_LOG_FILENAME, rawText)
            } catch (t: Throwable) {
                logSaveError(context, "Internal raw batch error: ${t.message}")
            }
        }
        return success
    }

    private fun appendViaMediaStore(context: Context, fileName: String, text: ByteArray): Boolean {
        val resolver = context.contentResolver
        val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI

        // Check if master log already exists in MediaStore
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
        val selectionArgs = arrayOf(fileName)

        var existingUri: Uri? = null
        resolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                existingUri = ContentUris.withAppendedId(uri, id)
            }
        }

        val targetUri = existingUri ?: run {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            resolver.insert(uri, values)
        } ?: return false

        return runCatching {
            // "wa" mode = Write & Append
            val streamed = resolver.openOutputStream(targetUri, "wa")?.use { out ->
                out.write(text)
                out.flush()
                true
            } ?: false
            if (streamed) return@runCatching true

            // Fallback to "a" mode if "wa" was not accepted
            resolver.openOutputStream(targetUri, "a")?.use { out ->
                out.write(text)
                out.flush()
                true
            } ?: false
        }.getOrElse {
            runCatching {
                resolver.openOutputStream(targetUri, "a")?.use { out ->
                    out.write(text)
                    out.flush()
                    true
                } ?: false
            }.getOrDefault(false)
        }
    }

    private fun appendViaMediaStore(context: Context, fileName: String, text: String): Boolean =
        appendViaMediaStore(context, fileName, text.toByteArray(Charsets.UTF_8))

    private fun appendViaLegacyFile(fileName: String, text: String): Boolean {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists()) downloadsDir.mkdirs()
        val file = File(downloadsDir, fileName)
        FileOutputStream(file, true).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        return true
    }

    private fun appendToInternalFile(context: Context, fileName: String, text: String): Boolean {
        val file = File(context.filesDir, fileName)
        FileOutputStream(file, true).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        return true
    }

    private fun logSaveError(context: Context, errorDetails: String) {
        val text = "[${dateFmt.format(Date())}] SAVE_ERROR: $errorDetails\n"
        runCatching {
            val file = File(context.filesDir, SAVE_ERROR_FILENAME)
            FileOutputStream(file, true).use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun readMasterLogSnippet(context: Context, maxLines: Int = 100): String {
        return runCatching {
            val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), MASTER_LOG_FILENAME)
            if (file.exists() && file.canRead()) {
                file.readLines().takeLast(maxLines).joinToString("\n")
            } else {
                val intFile = File(context.filesDir, MASTER_LOG_FILENAME)
                if (intFile.exists()) intFile.readLines().takeLast(maxLines).joinToString("\n") else "No master log file found yet."
            }
        }.getOrDefault("Error reading master log snippet.")
    }
}
