package com.entropic.cast.conduit

import android.content.Context
import com.entropic.cast.log.SessionTimeline
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Saved Cast profile keyed by `(ssid, deviceFingerprint, adapterKey)`.
 * Stored atomically under `context.filesDir/conduit/saved-casts.json`.
 */
data class SavedCastProfile(
    val ssid: String,
    val deviceFingerprint: String,
    val adapterKey: String,
    val shortLabel: String,
    val hostIp: String = "",
    val services: List<String> = emptyList(),
    val savedAtMs: Long = System.currentTimeMillis()
) {
    val compositeKey: String
        get() = buildKey(ssid, deviceFingerprint, adapterKey)

    fun toJson(): JSONObject = JSONObject().apply {
        put("ssid", ssid)
        put("device_fingerprint", deviceFingerprint)
        put("adapter_key", adapterKey)
        put("short_label", shortLabel)
        put("host_ip", hostIp)
        put("services", JSONArray(services))
        put("saved_at_ms", savedAtMs)
    }

    companion object {
        // 802.11 SSIDs are case-SENSITIVE ("Home" and "home" are distinct networks):
        // only fingerprints/adapterKeys fold to lowercase, never the ssid, or two
        // different networks collide onto one saved-cast key.
        fun buildKey(ssid: String, deviceFingerprint: String, adapterKey: String): String =
            "${ssid.trim()}|${deviceFingerprint.trim().lowercase()}|${adapterKey.trim().lowercase()}"

        fun fromJson(obj: JSONObject): SavedCastProfile? {
            val ssid = obj.optString("ssid").trim()
            val fp = obj.optString("device_fingerprint").trim()
            val key = obj.optString("adapter_key").trim()
            val label = obj.optString("short_label").trim()
            if (fp.isBlank() || key.isBlank() || label.isBlank()) return null
            val svcsArr = obj.optJSONArray("services")
            val svcs = mutableListOf<String>()
            if (svcsArr != null) {
                for (i in 0 until svcsArr.length()) {
                    val s = svcsArr.optString(i).trim()
                    if (s.isNotBlank()) svcs.add(s)
                }
            }
            return SavedCastProfile(
                ssid = ssid,
                deviceFingerprint = fp,
                adapterKey = key,
                shortLabel = label,
                hostIp = obj.optString("host_ip").trim(),
                services = svcs,
                savedAtMs = obj.optLong("saved_at_ms", 0L)
            )
        }
    }
}

object SavedCastStore {
    private const val FILE_NAME = "saved-casts.json"
    private val lock = Any()

    private fun storeFile(context: Context): File =
        File(CastAdapterStore.rootDir(context), FILE_NAME)

    fun loadAll(context: Context): List<SavedCastProfile> = synchronized(lock) {
        loadAllLocked(context)
    }

    fun findForSsid(context: Context, ssid: String): List<SavedCastProfile> = synchronized(lock) {
        val norm = ssid.trim()
        if (norm.isBlank() || norm == "(hidden/unknown)") return emptyList()
        loadAllLocked(context)
            .filter { it.ssid.trim() == norm }
            .sortedByDescending { it.savedAtMs }
    }

    fun findMatch(
        context: Context,
        ssid: String,
        deviceFingerprint: String,
        adapterKey: String = ""
    ): SavedCastProfile? = synchronized(lock) {
        val normSsid = ssid.trim()
        if (normSsid.isBlank() || normSsid == "(hidden/unknown)") return null
        val normFp = deviceFingerprint.trim().lowercase()
        val normKey = adapterKey.trim().lowercase()
        val all = loadAllLocked(context)
        if (normKey.isNotBlank()) {
            all.firstOrNull {
                it.ssid.trim() == normSsid &&
                    it.deviceFingerprint.trim().lowercase() == normFp &&
                    it.adapterKey.trim().lowercase() == normKey
            }?.let { return it }
        }
        return all.filter {
            it.ssid.trim() == normSsid &&
                it.deviceFingerprint.trim().lowercase() == normFp
        }.maxByOrNull { it.savedAtMs }
    }

    fun findByHostOnSsid(context: Context, ssid: String, hostIp: String): SavedCastProfile? = synchronized(lock) {
        val normSsid = ssid.trim()
        val normIp = hostIp.trim()
        if (normSsid.isBlank() || normSsid == "(hidden/unknown)" || normIp.isBlank()) return null
        return loadAllLocked(context)
            .filter {
                it.ssid.trim() == normSsid &&
                    it.hostIp.trim() == normIp
            }
            .maxByOrNull { it.savedAtMs }
    }

    fun save(context: Context, profile: SavedCastProfile): Boolean = synchronized(lock) {
        val cleaned = profile.copy(
            ssid = profile.ssid.trim(),
            deviceFingerprint = profile.deviceFingerprint.trim(),
            adapterKey = profile.adapterKey.trim(),
            shortLabel = profile.shortLabel.trim().take(32),
            hostIp = profile.hostIp.trim(),
            savedAtMs = System.currentTimeMillis()
        )
        // A blank or "(hidden/unknown)" ssid would create an entry no consumer can ever find.
        if (cleaned.ssid.isBlank() || cleaned.ssid == "(hidden/unknown)" ||
            cleaned.deviceFingerprint.isBlank() || cleaned.adapterKey.isBlank() || cleaned.shortLabel.isBlank()
        ) {
            return false
        }
        return CastAdapterStore.withStateFileLock(storeFile(context)) {
            val list = loadAllLocked(context).toMutableList()
            val idx = list.indexOfFirst { it.compositeKey == cleaned.compositeKey }
            if (idx >= 0) {
                list[idx] = cleaned
            } else {
                list.add(cleaned)
            }
            val arr = JSONArray()
            list.sortedByDescending { it.savedAtMs }.forEach { arr.put(it.toJson()) }
            CastAdapterStore.atomicWriteText(storeFile(context), arr.toString(2))
        }
    }

    fun remove(context: Context, ssid: String, deviceFingerprint: String, adapterKey: String): Boolean =
        synchronized(lock) {
            val targetKey = SavedCastProfile.buildKey(ssid, deviceFingerprint, adapterKey)
            return CastAdapterStore.withStateFileLock(storeFile(context)) {
                val list = loadAllLocked(context)
                val filtered = list.filterNot { it.compositeKey == targetKey }
                if (filtered.size == list.size) {
                    false
                } else {
                    val arr = JSONArray()
                    filtered.forEach { arr.put(it.toJson()) }
                    CastAdapterStore.atomicWriteText(storeFile(context), arr.toString(2))
                }
            }
        }

    private fun loadAllLocked(context: Context): List<SavedCastProfile> {
        val f = storeFile(context)
        if (!f.isFile || f.length() < 2L) return emptyList()
        val parsed = runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    SavedCastProfile.fromJson(obj)?.let { add(it) }
                }
            }
        }
        if (parsed.isSuccess) return parsed.getOrDefault(emptyList())
        quarantineCorruptStoreLocked(f)
        return emptyList()
    }

    /**
     * A corrupt store file must never be silently wiped by the next save(): move it aside
     * (same directory, ".corrupt" suffix) so the on-disk evidence survives, and log why
     * the saved casts vanished. A failed rename never propagates — the original file
     * simply stays and the caller proceeds with an empty in-memory list.
     */
    private fun quarantineCorruptStoreLocked(f: File) {
        val aside = File(f.parentFile, f.name + ".corrupt")
        val moved = runCatching {
            if (aside.isFile) aside.delete()
            f.renameTo(aside)
        }.getOrDefault(false)
        SessionTimeline.state(
            "SAVEDCAST",
            if (moved) {
                "${f.name} unreadable (corrupt); moved aside as ${aside.name} — existing saved casts preserved from memory only"
            } else {
                "${f.name} unreadable (corrupt); could not move aside — existing saved casts preserved from memory only"
            }
        )
    }
}
