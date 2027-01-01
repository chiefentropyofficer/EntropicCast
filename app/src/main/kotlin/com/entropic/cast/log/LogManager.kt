package com.entropic.cast.log

import android.content.ContentUris
import android.content.ContentValues
import android.content.ContentResolver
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
 *  - Rotates the master log once it exceeds ~2 MiB: deletes the Downloads row so the next
 *    append recreates a fresh file (prevents unbounded append-forever growth).
 *  - Includes timestamped section banners (`=== LOG ENTRY [2026-12-26 02:00:15] - AIRPLAY_RTSP ===`).
 *  - Runs banner appends on a dedicated single daemon thread so UI callers never block on MediaStore I/O.
 *  - Fallback error logging: If MediaStore fails, appends to app-private storage.
 *  - Internal error log file (`EntropicCast_Save_Errors.log`) for debugging save issues.
 */
object LogManager {

    private const val MASTER_LOG_FILENAME = "EntropicCast_Master_Log.txt"
    private const val SAVE_ERROR_FILENAME = "EntropicCast_Save_Errors.log"
    private const val MASTER_LOG_MAX_BYTES = 2L * 1024L * 1024L // ~2 MiB rotation cap
    /** R6: hard cap for the save-error lane — truncation (not rotation) keeps recent errors. */
    private const val SAVE_ERROR_MAX_BYTES = 256L * 1024L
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
                    success = appendToInternalFile(appCtx, MASTER_LOG_FILENAME, rawText)
                } catch (t: Throwable) {
                    logSaveError(appCtx, "Internal raw batch error: ${t.message}")
                }
            }
            success
        }
    }

    private val cachedMediaStoreUris = java.util.concurrent.ConcurrentHashMap<String, Uri>()

    /** Returns MediaStore's SIZE for [rowUri], or -1 when the row or its size is unavailable. */
    private fun queryDownloadsSize(resolver: ContentResolver, rowUri: Uri): Long {
        return runCatching {
            var size = -1L
            resolver.query(rowUri, arrayOf(MediaStore.Downloads.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                    if (sizeIdx >= 0) {
                        // getLong() yields 0 for NULL, which simply reads as "not oversized".
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
            size
        }.getOrDefault(-1L)
    }

    /** Deletes the oversized master-log row so the next append recreates a fresh file. */
    private fun rotateMasterLog(resolver: ContentResolver, rowUri: Uri) {
        runCatching { resolver.delete(rowUri, null, null) }
        runCatching { SessionTimeline.state("LOG_ROTATION", "master log rotated at ~2 MiB") }
    }

    private fun appendViaMediaStore(context: Context, fileName: String, text: ByteArray): Boolean {
        val resolver = context.contentResolver
        val uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val downloadsRel = Environment.DIRECTORY_DOWNLOADS
        val downloadsRelSlash = "$downloadsRel/"

        val cached = cachedMediaStoreUris[fileName]
        if (cached != null) {
            if (queryDownloadsSize(resolver, cached) > MASTER_LOG_MAX_BYTES) {
                rotateMasterLog(resolver, cached)
                cachedMediaStoreUris.remove(fileName)
            } else {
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
        }

        val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH, MediaStore.Downloads.SIZE)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val selectionArgs = arrayOf(fileName, "$downloadsRel%")

        var existingUri: Uri? = null
        var existingSize: Long = -1L
        runCatching {
            resolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val relIdx = cursor.getColumnIndex(MediaStore.Downloads.RELATIVE_PATH)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Downloads.SIZE)
                while (cursor.moveToNext()) {
                    val rel = if (relIdx >= 0) cursor.getString(relIdx).orEmpty() else downloadsRelSlash
                    if (rel == downloadsRel || rel == downloadsRelSlash) {
                        existingUri = ContentUris.withAppendedId(uri, cursor.getLong(idIdx))
                        if (sizeIdx >= 0) {
                            // getLong() yields 0 for NULL, which simply reads as "not oversized".
                            existingSize = cursor.getLong(sizeIdx)
                        }
                        break
                    }
                }
            }
        }

        // Rotation cap: delete the oversized row so the append below recreates a fresh file.
        if (existingUri != null && existingSize > MASTER_LOG_MAX_BYTES) {
            rotateMasterLog(resolver, existingUri)
            existingUri = null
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

    private fun appendToInternalFile(context: Context, fileName: String, text: String): Boolean =
        appendInternalRotating(File(context.filesDir, fileName), text.toByteArray(Charsets.UTF_8))

    /**
     * Appends [bytes] to [file], first rotating the existing file to `<file>.1` once it
     * exceeds [maxBytes] — the internal-storage fallback obeys the same ~2 MiB cap as the
     * MediaStore lane instead of growing without bound (the fallback is most used exactly
     * when something is failing and log volume peaks). Rotation keeps exactly one prior
     * generation, so worst-case disk use is bounded at ~2x the cap.
     */
    internal fun appendInternalRotating(file: File, bytes: ByteArray, maxBytes: Long = MASTER_LOG_MAX_BYTES): Boolean {
        if (file.exists() && file.length() > maxBytes) {
            val prev = File(file.parentFile, file.name + ".1")
            // R3-Low5: rename FIRST (POSIX rename atomically replaces the old .1) — the
            // previous code deleted .1 before trying the rename, so a failed rename lost
            // the old generation for nothing, and a failed compensating delete lost BOTH.
            // If rename AND the retry after freeing .1 both fail, delete the oversized
            // active file so the next append starts fresh (bounded) and SAY SO — the old
            // code silently reverted to unbounded growth in that pathological case.
            var rotated = runCatching { file.renameTo(prev) }.getOrDefault(false)
            if (!rotated) {
                runCatching { prev.delete() }
                rotated = runCatching { file.renameTo(prev) }.getOrDefault(false)
            }
            if (rotated) {
                runCatching { SessionTimeline.state("LOG_ROTATION", "internal master log rotated at ~${maxBytes shr 20} MiB") }
            } else {
                runCatching { file.delete() }
                runCatching {
                    SessionTimeline.err(
                        "LOG_ROTATION",
                        "internal master log rotation FAILED (rename unavailable) — active file reset to bound disk use; prior generation lost"
                    )
                }
            }
        }
        FileOutputStream(file, true).use { out ->
            out.write(bytes)
            out.flush()
        }
        return true
    }

    private fun logSaveError(context: Context, errorDetails: String) {
        val stamp = synchronized(dateFmt) { dateFmt.format(Date()) }
        val text = "[$stamp] SAVE_ERROR: $errorDetails\n"
        runCatching {
            val file = File(context.filesDir, SAVE_ERROR_FILENAME)
            // R6: bound the error lane exactly like the master-log fallback (R3-Low5) —
            // this file is most written when everything else is failing (one line per
            // timeline batch while MediaStore is down), which used to grow it without
            // any cap for the lifetime of the failure.
            if (file.exists() && file.length() > SAVE_ERROR_MAX_BYTES) {
                file.delete()
            }
            FileOutputStream(file, true).use { out -> out.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

}
