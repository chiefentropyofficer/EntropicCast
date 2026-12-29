package com.entropic.cast.log

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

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
 *  - Runs banner appends on a dedicated single daemon thread so UI callers never block on MediaStore I/O.
 *  - Fallback error logging: If MediaStore fails, appends to app-private storage or legacy Downloads.
 *  - Internal error log file (`EntropicCast_Save_Errors.log`) for debugging save issues.
 */
object LogManager {

    private const val MASTER_LOG_FILENAME = "EntropicCast_Master_Log.txt"
    private const val SAVE_ERROR_FILENAME = "EntropicCast_Save_Errors.log"
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileLock = Any()
    private val writerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "entropic-log-writer").apply { isDaemon = true }
    }

    /**
     * Appends a bannered section asynchronously on [writerExecutor] so callers on the
     * main thread never block on MediaStore queries or file I/O.
     * [onResult] is invoked on [writerExecutor].
     */
    fun appendToMasterLog(
        context: Context,
        tag: String,
        content: String,
        onResult: ((ok: Boolean, message: String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val timestamp = synchronized(dateFmt) { dateFmt.format(Date()) }
        val banner = "\n\n========================================================================\n" +
            "=== LOG ENTRY [$timestamp] - ${tag.uppercase(Locale.ROOT)}\n" +
            "========================================================================\n"
        val entryText = banner + content.trim() + "\n"

        runCatching {
            writerExecutor.execute {
                val (success, logMsg) = writeEntrySynchronized(appCtx, entryText)
                onResult?.invoke(success, logMsg)
            }
        }.onFailure { t ->
            onResult?.invoke(false, "Log queue rejected write: ${t.message}")
        }
    }

    private fun writeEntrySynchronized(context: Context, entryText: String): Pair<Boolean, String> =
        synchronized(fileLock) {
            var success = false
            var logMsg = ""

            try {
                success = appendViaMediaStore(context, MASTER_LOG_FILENAME, entryText)
                logMsg = if (success) {
                    "Appended to /Downloads/$MASTER_LOG_FILENAME"
                } else {
                    "MediaStore append returned false, trying fallback"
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
            success to logMsg
        }

    /**
     * Appends raw pre-formatted timeline lines to the single master log file
     * without adding a section banner per line. Used by [SessionTimeline].
     */
    fun appendRawBatch(context: Context, rawText: String): Boolean {
        if (rawText.isEmpty()) return true
        val appCtx = context.applicationContext
        val bytes = rawText.toByteArray(Charsets.UTF_8)
        return synchronized(fileLock) {
            var success = false
            try {
                success = appendViaMediaStore(appCtx, MASTER_LOG_FILENAME, bytes)
            } catch (t: Throwable) {
                logSaveError(appCtx, "MediaStore raw batch error: ${t.message}")
            }
            if (!success) {
                try {
                    success = appendViaLegacyFile(MASTER_LOG_FILENAME, rawText)
                } catch (t: Throwable) {
                    logSaveError(appCtx, "Legacy raw batch error: ${t.message}")
                }
            }
            if (!success) {
                try {
                    success = appendToInternalFile(appCtx, MASTER_LOG_FILENAME, rawText)
                } catch (t: Throwable) {
                    logSaveError(appCtx, "Internal raw batch error: ${t.message}")
                }
            }
            success
        }
    }

    private val cachedMediaStoreUris = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    private fun appendViaMediaStore(context: Context, fileName: String, text: ByteArray): Boolean {
        val resolver = context.contentResolver
        val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val downloadsRel = Environment.DIRECTORY_DOWNLOADS
        val downloadsRelSlash = "$downloadsRel/"

        val cached = cachedMediaStoreUris[fileName]
        if (cached != null) {
            val ok = try {
                resolver.openOutputStream(cached, "wa")?.use { out ->
                    out.write(text)
                    out.flush()
                    true
                } ?: false
            } catch (t: Throwable) {
                logSaveError(context, "MediaStore cached write failed ($fileName): ${t.message}")
                false
            }
            if (ok) return true
            cachedMediaStoreUris.remove(fileName)
        }

        val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf(fileName, "$downloadsRel%")

        var existingUri: Uri? = null
        runCatching {
            resolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val relIdx = cursor.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val rel = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else downloadsRelSlash
                    if (rel == downloadsRel || rel == downloadsRelSlash) {
                        existingUri = ContentUris.withAppendedId(uri, cursor.getLong(idIdx))
                        break
                    }
                }
            }
        }

        var insertedNew = false
        val targetUri = existingUri ?: run {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, downloadsRel)
            }
            insertedNew = true
            resolver.insert(uri, values)
        } ?: return false

        // "wa" mode = write & append (documented ContentResolver mode).
        return try {
            val ok = resolver.openOutputStream(targetUri, "wa")?.use { out ->
                out.write(text)
                out.flush()
                true
            } ?: false
            if (ok) {
                cachedMediaStoreUris[fileName] = targetUri
            } else if (insertedNew) {
                runCatching { resolver.delete(targetUri, null, null) }
            }
            ok
        } catch (t: Throwable) {
            if (insertedNew) {
                runCatching { resolver.delete(targetUri, null, null) }
            }
            logSaveError(context, "MediaStore write failed ($fileName): ${t.message}")
            false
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
        val stamp = synchronized(dateFmt) { dateFmt.format(Date()) }
        val text = "[$stamp] SAVE_ERROR: $errorDetails\n"
        runCatching {
            val file = File(context.filesDir, SAVE_ERROR_FILENAME)
            FileOutputStream(file, true).use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun readMasterLogSnippet(context: Context, maxLines: Int = 100): String {
        return runCatching {
            val file = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), MASTER_LOG_FILENAME)
            val target = if (file.exists() && file.canRead()) file else File(context.filesDir, MASTER_LOG_FILENAME)
            if (!target.exists()) return@runCatching "No master log file found yet."
            java.io.RandomAccessFile(target, "r").use { raf ->
                val len = raf.length()
                val start = (len - 65_536L).coerceAtLeast(0L)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8).lineSequence().toList().takeLast(maxLines).joinToString("\n")
            }
        }.getOrDefault("Error reading master log snippet.")
    }
}
