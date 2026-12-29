package com.entropic.cast.conduit

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Atomic on-disk store for sealed Primary adapters, .prev rollbacks, and the receiver index.
 * Lives strictly under app-private context.filesDir/conduit/ (no external storage, no raw SSIDs/IPs).
 */
object CastAdapterStore {
    private const val ROOT_DIR = "conduit"
    private const val SINKS_DIR = "sinks"
    private const val INDEX_FILE = "sinks-index.json"
    private const val PRIMARY_FILE = "conduit-adapter.json"
    private const val PREV_FILE = "conduit-adapter.json.prev"

    fun rootDir(context: Context): File = File(context.filesDir, ROOT_DIR)

    fun sinkDir(context: Context, fingerprint: String): File =
        File(File(rootDir(context), SINKS_DIR), sanitizeFp(fingerprint))

    fun primaryFile(context: Context, fingerprint: String): File =
        File(sinkDir(context, fingerprint), PRIMARY_FILE)

    fun previousFile(context: Context, fingerprint: String): File =
        File(sinkDir(context, fingerprint), PREV_FILE)

    private fun indexFile(context: Context): File =
        File(rootDir(context), INDEX_FILE)

    fun loadPrimary(context: Context, fingerprint: String): ResolvedCastAdapter? {
        val f = primaryFile(context, fingerprint)
        if (!f.isFile || f.length() < 16L) return null
        val loaded = runCatching {
            ResolvedCastAdapter.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        if (loaded.schemaVersion < ResolvedCastAdapter.CURRENT_SCHEMA_VERSION) return null
        return loaded
    }

    fun hasPrevious(context: Context, fingerprint: String): Boolean {
        val f = previousFile(context, fingerprint)
        return f.isFile && f.length() >= 16L
    }

    fun needsBuild(context: Context, fingerprint: String): Boolean {
        val primary = loadPrimary(context, fingerprint) ?: return true
        return !primary.scorecard.sightGatePassed
    }

    /** Atomically rotates any existing Primary -> .prev and writes the new Primary. */
    fun saveAsPrimary(context: Context, adapter: ResolvedCastAdapter): Pair<Boolean, Boolean> {
        val primary = primaryFile(context, adapter.fingerprint)
        val prev = previousFile(context, adapter.fingerprint)
        var rotated = false
        val ok = runCatching {
            primary.parentFile?.mkdirs()
            if (primary.isFile && primary.length() >= 16L) {
                primary.copyTo(prev, overwrite = true)
                rotated = true
            }
            atomicWriteText(primary, adapter.toJson().toString(2))
        }.getOrDefault(false)
        if (ok) {
            updateIndex(context, adapter)
        }
        return ok to rotated
    }

    fun rollbackToPrevious(context: Context, fingerprint: String): ResolvedCastAdapter? {
        val primary = primaryFile(context, fingerprint)
        val prev = previousFile(context, fingerprint)
        if (!prev.isFile || prev.length() < 16L) return null
        val restored = runCatching {
            ResolvedCastAdapter.fromJson(JSONObject(prev.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        val ok = atomicWriteText(primary, restored.copy(source = "rollback").toJson().toString(2))
        return if (ok) restored.copy(source = "rollback") else null
    }

    fun atomicWriteText(dst: File, content: String): Boolean = runCatching {
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (tmp.renameTo(dst)) true
        else {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
            true
        }
    }.getOrDefault(false)

    private fun updateIndex(context: Context, adapter: ResolvedCastAdapter) {
        val f = indexFile(context)
        val root = runCatching {
            if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject()
        }.getOrDefault(JSONObject())
        root.put(
            adapter.fingerprint,
            JSONObject().apply {
                put("label", adapter.sink.displayLabel)
                put("last_seen_ms", System.currentTimeMillis())
                put("adapter_key", adapter.adapterKey)
                put("pct", adapter.scorecard.percentage)
                put("latency", adapter.latencyClass.name)
            }
        )
        atomicWriteText(f, root.toString(2))
    }

    private fun sanitizeFp(fp: String): String =
        fp.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sink_unknown" }
}
