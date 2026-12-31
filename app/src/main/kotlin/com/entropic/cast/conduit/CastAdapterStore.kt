package com.entropic.cast.conduit

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Atomic on-disk store for:
 *  - Sealed per-sink Primary adapters + `.prev` rollbacks (`files/conduit/sinks/<fp>/`)
 *  - Master Receiver Stack Blueprints (`files/conduit/blueprints/<bpKey>.json`) so identical
 *    TV models/firmware resolve in <3ms without re-running Sight Gate from scratch
 *    (mirrors EntropicLinux's `ConduitAdapterStore` Master Silicon Blueprint store).
 *
 * Lives strictly under app-private `context.filesDir/conduit/` (zero external storage, zero raw SSIDs).
 */
object CastAdapterStore {
    private const val ROOT_DIR = "conduit"
    private const val SINKS_DIR = "sinks"
    private const val BLUEPRINTS_DIR = "blueprints"
    private const val INDEX_FILE = "sinks-index.json"
    private const val PRIMARY_FILE = "conduit-adapter.json"
    private const val PREV_FILE = "conduit-adapter.json.prev"

    fun rootDir(context: Context): File = File(context.filesDir, ROOT_DIR)

    fun sinkDir(context: Context, fingerprint: String): File =
        File(File(rootDir(context), SINKS_DIR), sanitizeId(fingerprint))

    fun primaryFile(context: Context, fingerprint: String): File =
        File(sinkDir(context, fingerprint), PRIMARY_FILE)

    fun previousFile(context: Context, fingerprint: String): File =
        File(sinkDir(context, fingerprint), PREV_FILE)

    fun blueprintFile(context: Context, stackBlueprintKey: String): File =
        File(File(rootDir(context), BLUEPRINTS_DIR), "${sanitizeId(stackBlueprintKey)}.json")

    private fun indexFile(context: Context): File =
        File(rootDir(context), INDEX_FILE)

    private val storeLock = Any()

    fun loadPrimary(context: Context, fingerprint: String): ResolvedCastAdapter? = synchronized(storeLock) {
        val f = primaryFile(context, fingerprint)
        if (!f.isFile || f.length() < 16L) return null
        val loaded = runCatching {
            ResolvedCastAdapter.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        if (loaded.schemaVersion < ResolvedCastAdapter.CURRENT_SCHEMA_VERSION) return null
        return loaded
    }

    fun hasPrevious(context: Context, fingerprint: String): Boolean = synchronized(storeLock) {
        val f = previousFile(context, fingerprint)
        return f.isFile && f.length() >= 16L
    }

    /**
     * Fingerprint reconciliation: returns the persisted sink fingerprint whose stored
     * [SinkVector] lives at [host] AND carries a stable device identity (UDN / mDNS deviceid /
     * ATV cert CN). Called only when a fresh probe fell back to host-IP keying
     * ([SinkFingerprint.isHostFallback]) so one flaky probe cannot silently orphan the sealed
     * Primary, Elimination Chamber history, and glovebox of the same physical receiver.
     *
     * B-16: when several stored fingerprints claim the same host (DHCP reassignment can seat
     * a new receiver at a recycled IP), the MOST RECENTLY SEALED match wins instead of
     * directory-listing order — the newest identity is the one the user last sight-verified.
     * The caller additionally re-requires the Sight Gate after a host-based reconcile, so a
     * wrong guess degrades to a fresh verification instead of a silent identity swap.
     */
    fun findStableFingerprintByHost(context: Context, host: String): String? = synchronized(storeLock) {
        if (host.isBlank()) return null
        val sinksRoot = File(File(rootDir(context), SINKS_DIR), "")
        val dirs = runCatching { sinksRoot.listFiles()?.toList() }.getOrNull() ?: return null
        var bestFp: String? = null
        var bestSealedAtMs = -1L
        for (d in dirs) {
            val f = File(d, PRIMARY_FILE)
            if (!f.isFile || f.length() < 16L) continue
            val adapter = runCatching {
                ResolvedCastAdapter.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
            }.getOrNull() ?: continue
            val sink = adapter.sink
            if (!sink.targetHost.trim().equals(host.trim(), ignoreCase = true)) continue
            val mdnsDeviceId = sink.mdnsTxt["deviceid"]?.trim().orEmpty()
                .ifBlank { sink.mdnsReplies.firstOrNull { it.contains("deviceid=", ignoreCase = true) }.orEmpty() }
            val hasStrongIdentity = sink.upnpUdn.isNotBlank() ||
                mdnsDeviceId.isNotBlank() ||
                sink.androidTvCertCn.isNotBlank()
            if (!hasStrongIdentity) continue
            if (adapter.sealedAtMs > bestSealedAtMs) {
                bestSealedAtMs = adapter.sealedAtMs
                bestFp = adapter.fingerprint
            }
        }
        return bestFp
    }

    /** Atomically rotates any existing Primary -> .prev, writes the new Primary, and updates Blueprint if verified. */
    fun saveAsPrimary(context: Context, adapter: ResolvedCastAdapter): Pair<Boolean, Boolean> = synchronized(storeLock) {
        val primary = primaryFile(context, adapter.fingerprint)
        val prev = previousFile(context, adapter.fingerprint)
        var rotated = false
        val ok = runCatching {
            primary.parentFile?.mkdirs()
            if (primary.isFile && primary.length() >= 16L) {
                val prevText = primary.readText(Charsets.UTF_8)
                // Never destroy the only known-good Primary: if the .prev rotation fails
                // (disk-full, transient IO error), abort the whole save so the existing
                // sealed adapter and its rollback path stay intact.
                if (!atomicWriteText(prev, prevText)) return@runCatching false
                rotated = true
            }
            atomicWriteText(primary, adapter.toJson().toString(2))
        }.getOrDefault(false)
        if (ok) {
            updateIndexLocked(context, adapter)
            if (adapter.scorecard.sightGatePassed && adapter.stackBlueprintKey.isNotBlank()) {
                saveBlueprintLocked(context, adapter)
            }
        }
        return ok to rotated
    }

    /**
     * Loads a verified Master Receiver Stack Blueprint matching [stackBlueprintKey] (for <3ms
     * instant cloning onto another receiver with the exact same wire stack signature).
     */
    fun loadBlueprint(context: Context, stackBlueprintKey: String): ResolvedCastAdapter? = synchronized(storeLock) {
        if (stackBlueprintKey.isBlank()) return null
        val f = blueprintFile(context, stackBlueprintKey)
        if (!f.isFile || f.length() < 16L) return null
        val loaded = runCatching {
            ResolvedCastAdapter.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        if (loaded.schemaVersion < ResolvedCastAdapter.CURRENT_SCHEMA_VERSION) return null
        if (!loaded.scorecard.sightGatePassed) return null
        return loaded
    }

    /**
     * Re-binds a Master Receiver Stack Blueprint to a new sink's [SinkVector] and validates
     * all 8 slots against the live vector before returning a cloned candidate.
     */
    fun cloneBlueprintForSink(blueprint: ResolvedCastAdapter, vec: SinkVector): CompiledCastAdapter? {
        val recipes = LinkedHashMap<CastSlot, CastRecipe>()
        val bpLinkId = blueprint.chosenRecipeIds[CastSlot.LINK]
        val exactLink = bpLinkId?.let { id ->
            CastRecipeRegistry.candidatesForSlot(CastSlot.LINK, vec).firstOrNull { it.id == id }
        }?.takeIf { it.requires(vec, emptySet()) && CastCubeCompiler.runSilentBuildKernel(it, vec) == null }
        val reboundLink = exactLink ?: CastRecipeRegistry.candidatesForSlot(CastSlot.LINK, vec).firstOrNull { cand ->
            cand.requires(vec, emptySet()) && CastCubeCompiler.runSilentBuildKernel(cand, vec) == null
        } ?: return null
        recipes[CastSlot.LINK] = reboundLink

        for (slot in CastSlot.ordered) {
            if (slot == CastSlot.LINK) continue
            val id = blueprint.chosenRecipeIds[slot] ?: return null
            val r = CastRecipeRegistry.findById(id, vec) ?: return null
            recipes[slot] = r
        }
        val check = CastCubeCompiler.validateSelection(vec, recipes)
        if (!check.valid) return null
        val params = LinkedHashMap<String, String>()
        var orderSum = 0
        var automation = AutomationTier.ZERO_TOUCH
        var latency = LatencyClass.VIEWING_FLOOR
        var hwDecoded = false
        for (slot in CastSlot.ordered) {
            val r = recipes[slot] ?: continue
            params.putAll(r.params)
            orderSum += r.orderHint
            r.automationTier?.let { if (it.rank > automation.rank) automation = it }
            if (slot == CastSlot.PACK) hwDecoded = r.isHardwareDecoded
            r.latencyClass?.let { lc ->
                if (lc == LatencyClass.BLOCKED || (latency != LatencyClass.BLOCKED && lc.rank < latency.rank)) {
                    latency = lc
                }
            }
        }
        val recipeTupleKey = CastSlot.ordered.mapNotNull { recipes[it] }.joinToString("|") { "${it.slot.name}:${it.id}" }
        val reboundAdapterKey = SinkFingerprint.sha256Hex(recipeTupleKey).take(16)
        val deliveryTier = CastCubeCompiler.classifyDeliveryTier(latency, automation, hwDecoded)
        val entries = CastSlot.ordered.mapNotNull { slot ->
            recipes[slot]?.let { r ->
                SubsystemScoreEntry(slot, r.id, r.title, 1, 1, "BLUEPRINT", r.description)
            }
        }
        return CompiledCastAdapter(
            adapterKey = reboundAdapterKey,
            fingerprint = vec.fingerprint,
            recipes = recipes,
            compiledParams = params,
            orderHintSum = orderSum,
            deliveryTier = deliveryTier,
            automationTier = automation,
            isHardwareDecoded = hwDecoded,
            latencyClass = latency,
            scorecard = CapabilityScorecard(
                potentialTotal = entries.size,
                actualTotal = entries.size,
                percentage = 100,
                sightGatePassed = false,
                latencyClass = latency,
                entries = entries
            )
        )
    }

    fun rollbackToPrevious(context: Context, fingerprint: String): ResolvedCastAdapter? = synchronized(storeLock) {
        val primary = primaryFile(context, fingerprint)
        val prev = previousFile(context, fingerprint)
        if (!prev.isFile || prev.length() < 16L) return null
        val restored = runCatching {
            ResolvedCastAdapter.fromJson(JSONObject(prev.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        if (restored.schemaVersion < ResolvedCastAdapter.CURRENT_SCHEMA_VERSION) return null
        if (restored.fingerprint != fingerprint || !restored.scorecard.sightGatePassed) return null
        val prevPrimaryText = if (primary.isFile && primary.length() >= 16L) primary.readText(Charsets.UTF_8) else null
        val updated = restored.copy(source = "rollback")
        val ok = atomicWriteText(primary, updated.toJson().toString(2))
        if (ok) {
            if (prevPrimaryText != null) atomicWriteText(prev, prevPrimaryText)
            updateIndexLocked(context, updated)
            updated
        } else {
            null
        }
    }

    fun atomicWriteText(dst: File, content: String): Boolean = synchronized(storeLock) {
        var tmp: File? = null
        try {
            val dir = dst.parentFile ?: return false
            dir.mkdirs()
            tmp = File.createTempFile("${dst.name}.", ".tmp", dir)
            tmp.writeText(content, Charsets.UTF_8)
            if (tmp.renameTo(dst)) {
                tmp = null
                true
            } else {
                tmp.copyTo(dst, overwrite = true)
                true
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { tmp?.delete() }
        }
    }

    private fun saveBlueprintLocked(context: Context, adapter: ResolvedCastAdapter) {
        val bpFile = blueprintFile(context, adapter.stackBlueprintKey)
        // Strip device-specific host IP/UDN from saved blueprint template
        val sanitizedSink = adapter.sink.copy(
            fingerprint = "blueprint",
            targetHost = "",
            phoneIp = "",
            gatewayIp = "",
            upnpUdn = ""
        )
        val template = adapter.copy(
            fingerprint = "blueprint",
            source = "blueprint_master",
            sink = sanitizedSink
        )
        atomicWriteText(bpFile, template.toJson().toString(2))
    }

    private fun updateIndexLocked(context: Context, adapter: ResolvedCastAdapter) {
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
                put("blueprint_key", adapter.stackBlueprintKey)
                put("pct", adapter.scorecard.percentage)
                put("tier", adapter.deliveryTier.name)
                put("latency", adapter.latencyClass.name)
            }
        )
        atomicWriteText(f, root.toString(2))
    }

    private fun sanitizeId(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sink_unknown" }
}
