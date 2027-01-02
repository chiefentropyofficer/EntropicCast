package com.entropic.cast.probe

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Persists recently discovered real LAN displays in private app storage.
 *
 * Entries are stored under per-/24 bucket keys (`subnet_<A.B.C>` — the historical format,
 * kept byte-compatible so old entries still load), but LOOKUPS match at the phone link's
 * real prefix length (audit M-20): on /16 or /8 LANs every stored bucket inside the
 * phone's subnet is merged, so "Recent on this Wi-Fi" and the known-host unicast
 * fallback no longer silently vanish, and the /24 default keeps legacy behavior exact.
 *
 * Used for two high-leverage recovery paths on home WLANs:
 *  1. Direct unicast mDNS (QU :5353) and unicast SSDP (:1900) queries to known TVs when
 *     a VPN or router IGMP/multicast filter drops multicast discovery packets.
 *  2. One-tap "Recent on this Wi-Fi" entries in the Display Chooser (never pre-filling
 *     the WLAN router gateway IP as a display).
 */
class KnownLanDisplayStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    fun remember(receiver: LanReceiver, excludeGatewayIp: String = "") {
        rememberHost(
            hostIp = receiver.hostIp,
            name = receiver.name,
            services = receiver.services,
            airPlayPort = receiver.airPlayPort,
            warningSeverity = receiver.warningSeverity,
            warningBadge = receiver.warningBadge,
            warningDetail = receiver.warningDetail,
            excludeGatewayIp = excludeGatewayIp
        )
    }

    fun rememberHost(
        hostIp: String,
        name: String,
        services: Set<String>,
        airPlayPort: Int = 0,
        warningSeverity: WarningSeverity = WarningSeverity.NONE,
        warningBadge: String = "",
        warningDetail: String = "",
        overwriteWarning: Boolean = false,
        excludeGatewayIp: String = ""
    ) {
        val ip = hostIp.trim()
        val subnet = slash24Prefix(ip) ?: return
        if (excludeGatewayIp.isNotBlank() && ip.equals(excludeGatewayIp.trim(), ignoreCase = true)) return
        if (ip == "0.0.0.0" || ip == "255.255.255.255" || ip.startsWith("127.")) return

        synchronized(lock) {
            val now = System.currentTimeMillis()
            val current = loadLocked(subnet, now)
            val list = current.filterNot { it.hostIp.equals(ip, ignoreCase = true) }.toMutableList()
            val prev = current.firstOrNull { it.hostIp.equals(ip, ignoreCase = true) }
            val mergedName = name.trim().takeIf { it.isNotBlank() && it != ip }
                ?: prev?.name?.takeIf { it.isNotBlank() && it != ip }
                ?: ip
            val mergedServices = LinkedHashSet<String>().apply {
                if (prev != null) addAll(prev.services)
                addAll(services.filter { it.isNotBlank() })
            }
            val mergedPort = if (airPlayPort in 1..65535) airPlayPort else (prev?.airPlayPort ?: 0)
            val mergedWarnSev: WarningSeverity
            val mergedWarnBadge: String
            val mergedWarnDetail: String
            if (overwriteWarning) {
                // Authoritative full probe result: clears stale transient warnings (e.g. VPN off / TV back online)
                mergedWarnSev = warningSeverity
                mergedWarnBadge = warningBadge
                mergedWarnDetail = warningDetail
            } else {
                mergedWarnSev = if (warningBadge.isNotBlank()) warningSeverity else (prev?.warningSeverity ?: WarningSeverity.NONE)
                mergedWarnBadge = warningBadge.ifBlank { prev?.warningBadge.orEmpty() }
                mergedWarnDetail = warningDetail.ifBlank { prev?.warningDetail.orEmpty() }
            }
            list.add(
                0,
                StoredDisplay(
                    hostIp = ip,
                    name = mergedName,
                    services = mergedServices.toSortedSet(),
                    airPlayPort = mergedPort,
                    warningSeverity = mergedWarnSev,
                    warningBadge = mergedWarnBadge,
                    warningDetail = mergedWarnDetail,
                    lastSeenMs = now
                )
            )
            saveLocked(subnet, list.take(MAX_PER_SUBNET))
        }
    }

    /**
     * Merges persisted deep-probe warnings (e.g. `⚠ VIDAA mTLS`, `⚠ Roku locked`, HTTP-403 `⚠ Encrypted / DRM`)
     * onto live [LanReceiver] entries discovered by shallow SSDP/mDNS scans so badges remain visible on live TVs.
     */
    fun enrichWithStoredWarnings(
        live: List<LanReceiver>,
        phoneIp: String,
        excludeGatewayIp: String = "",
        prefixLen: Int = 24
    ): List<LanReceiver> {
        if (live.isEmpty()) return live
        val storedByIp = recentForPhoneIp(phoneIp, excludeGatewayIp, prefixLen).associateBy { it.hostIp.lowercase() }
        if (storedByIp.isEmpty()) return live
        return live.map { rx ->
            val saved = storedByIp[rx.hostIp.lowercase()]
            if (!rx.hasWarning && saved != null && saved.hasWarning) {
                rx.copy(
                    warningSeverity = saved.warningSeverity,
                    warningBadge = saved.warningBadge,
                    warningDetail = saved.warningDetail
                )
            } else {
                rx
            }
        }
    }

    /**
     * Entries recently seen on the phone's subnet. [prefixLen] is the phone link's real
     * prefix length (audit M-20): /24-or-LONGER lookups read only the phone's own /24
     * bucket (exact legacy behavior); SHORTER prefixes (/16, /8) merge every stored
     * bucket inside the phone's subnet via [storedSubnetsWithinPrefix].
     */
    fun recentForPhoneIp(phoneIp: String, excludeGatewayIp: String = "", prefixLen: Int = 24): List<LanReceiver> {
        val subnet = slash24Prefix(phoneIp) ?: return emptyList()
        val excl = excludeGatewayIp.trim()
        return synchronized(lock) {
            val now = System.currentTimeMillis()
            val buckets = subnetsToLoadLocked(phoneIp, subnet, prefixLen)
            val merged = LinkedHashMap<String, StoredDisplay>() // lowercase hostIp -> newest entry
            for (b in buckets) {
                for (d in loadLocked(b, now)) {
                    val k = d.hostIp.lowercase(Locale.ROOT)
                    val prev = merged[k]
                    if (prev == null || d.lastSeenMs > prev.lastSeenMs) merged[k] = d
                }
            }
            merged.values
                .sortedByDescending { it.lastSeenMs }
                .filterNot { excl.isNotEmpty() && it.hostIp.equals(excl, ignoreCase = true) }
                // R3-Low9: on a wide prefix (/16-/8 merges every stored /24 bucket in the
                // phone's subnet) the merged "Recent" list could grow to dozens of rows;
                // keep the newest CAP so the chooser dialog stays usable (per-bucket caps
                // and the 7-day TTL already bound the store itself).
                .take(MERGED_RECENT_CAP)
                .map { d ->
                    LanReceiver(
                        hostIp = d.hostIp,
                        name = d.name.ifBlank { d.hostIp },
                        services = if (d.services.isEmpty()) setOf("Recent") else d.services,
                        detail = "Recently seen on this Wi-Fi",
                        ports = if (d.airPlayPort in 1..65535) setOf(d.airPlayPort) else emptySet(),
                        airPlayPort = d.airPlayPort,
                        warningSeverity = d.warningSeverity,
                        warningBadge = d.warningBadge,
                        warningDetail = d.warningDetail
                    )
                }
        }
    }

    fun recentHostsForPhoneIp(phoneIp: String, excludeGatewayIp: String = "", prefixLen: Int = 24): List<String> =
        recentForPhoneIp(phoneIp, excludeGatewayIp, prefixLen).map { it.hostIp }

    /**
     * Which persisted buckets a lookup must read: just the phone's own /24 for /24-or-longer
     * prefixes (backward-compatible), or the own bucket plus every stored bucket inside the
     * phone's [prefixLen] subnet for SHORTER prefixes (/16, /8 — the phone's subnet then spans
     * several stored /24 buckets). Must be called under [lock].
     */
    private fun subnetsToLoadLocked(phoneIp: String, ownSubnet: String, prefixLen: Int): List<String> {
        if (LanPrefix.effectivePrefixLen(prefixLen) >= 24) return listOf(ownSubnet)
        val storedKeys = runCatching { prefs.all.keys }.getOrNull().orEmpty()
        val extras = storedSubnetsWithinPrefix(storedKeys, phoneIp, prefixLen)
        return if (ownSubnet in extras) extras else listOf(ownSubnet) + extras
    }

    private fun loadLocked(subnet: String, nowMs: Long): List<StoredDisplay> {
        val raw = prefs.getString(keyFor(subnet), null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<StoredDisplay>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ip = obj.optString("ip").trim()
                if (ip.isEmpty()) continue
                val lastSeen = obj.optLong("ts", 0L)
                if (lastSeen <= 0L || nowMs - lastSeen > TTL_MS) continue
                val svcArr = obj.optJSONArray("svcs")
                val svcs = LinkedHashSet<String>()
                if (svcArr != null) {
                    for (j in 0 until svcArr.length()) {
                        val s = svcArr.optString(j).trim()
                        if (s.isNotEmpty()) svcs += s
                    }
                }
                val warnSevName = obj.optString("warnSev", WarningSeverity.NONE.name)
                val warnSev = WarningSeverity.entries.firstOrNull { it.name == warnSevName } ?: WarningSeverity.NONE
                out += StoredDisplay(
                    hostIp = ip,
                    name = obj.optString("name", ip).trim().ifBlank { ip },
                    services = svcs,
                    airPlayPort = obj.optInt("apPort", 0),
                    warningSeverity = warnSev,
                    warningBadge = obj.optString("warnBadge", ""),
                    warningDetail = obj.optString("warnDetail", ""),
                    lastSeenMs = lastSeen
                )
            }
            out.sortedByDescending { it.lastSeenMs }
        }.getOrDefault(emptyList())
    }

    private fun saveLocked(subnet: String, list: List<StoredDisplay>) {
        val arr = JSONArray()
        for (d in list) {
            val obj = JSONObject()
            obj.put("ip", d.hostIp)
            obj.put("name", d.name)
            obj.put("apPort", d.airPlayPort)
            obj.put("warnSev", d.warningSeverity.name)
            obj.put("warnBadge", d.warningBadge)
            obj.put("warnDetail", d.warningDetail)
            obj.put("ts", d.lastSeenMs)
            val svcs = JSONArray()
            for (s in d.services) svcs.put(s)
            obj.put("svcs", svcs)
            arr.put(obj)
        }
        prefs.edit().putString(keyFor(subnet), arr.toString()).apply()
    }

    private fun keyFor(subnet: String): String = "subnet_$subnet"

    private data class StoredDisplay(
        val hostIp: String,
        val name: String,
        val services: Set<String>,
        val airPlayPort: Int,
        val warningSeverity: WarningSeverity,
        val warningBadge: String,
        val warningDetail: String,
        val lastSeenMs: Long
    )

    companion object {
        private const val PREFS_NAME = "entropic_known_lan_displays"
        private const val MAX_PER_SUBNET = 6
        private const val TTL_MS = 7L * 24L * 60L * 60L * 1000L

        /** R3-Low9: cap on the merged "Recent" list when a wide prefix merges many buckets. */
        const val MERGED_RECENT_CAP = 24

        /**
         * The /24 bucket key format of a display's IP. This IS the persisted store key
         * format (`subnet_<A.B.C>`) and stays byte-stable for backward compatibility —
         * old entries load and still match under the generalized [storedSubnetsWithinPrefix]
         * comparison (audit M-20).
         */
        fun slash24Prefix(ip: String): String? {
            val parts = ip.trim().split('.')
            if (parts.size != 4) return null
            val octets = parts.map { p ->
                if (p.isEmpty() || p.length > 3 || p.any { it !in '0'..'9' }) return null
                if (p.length > 1 && p[0] == '0') return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                v
            }
            return "${octets[0]}.${octets[1]}.${octets[2]}"
        }

        /**
         * Pure (JVM-testable): which persisted `subnet_<A.B.C>` store keys lie inside
         * [phoneIp]'s [prefixLen] subnet (a stored key covers `A.B.C.0/24`). Returns the
         * buckets to MERGE beyond the phone's own /24 bucket; always empty for /24-or-longer
         * prefixes (the own bucket alone preserves exact legacy behavior). Order follows
         * [storedKeys] iteration order, deduplicated.
         */
        fun storedSubnetsWithinPrefix(storedKeys: Set<String>, phoneIp: String, prefixLen: Int): List<String> {
            val effLen = LanPrefix.effectivePrefixLen(prefixLen)
            if (effLen >= 24) return emptyList()
            val out = LinkedHashSet<String>()
            for (k in storedKeys) {
                val prefix = k.takeIf { it.startsWith("subnet_") }?.removePrefix("subnet_") ?: continue
                if (prefix.count { it == '.' } != 2) continue
                if (LanPrefix.samePrefix("$prefix.0", phoneIp, effLen)) out += prefix
            }
            return out.toList()
        }
    }
}
