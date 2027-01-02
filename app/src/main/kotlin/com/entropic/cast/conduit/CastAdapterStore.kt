package com.entropic.cast.conduit

import android.content.Context
import com.entropic.cast.log.SessionTimeline
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * Atomic on-disk store for:
 *  - Sealed per-sink Primary adapters + `.prev` rollbacks (`files/conduit/sinks/<fp>/`)
 *  - Master Receiver Stack Blueprints (`files/conduit/blueprints/<bpKey>.json`) so identical
 *    TV models/firmware resolve in <3ms without re-running Sight Gate from scratch
 *    (mirrors EntropicLinux's `ConduitAdapterStore` Master Silicon Blueprint store).
 *
 * Lives strictly under app-private `context.filesDir/conduit/` (zero external storage, zero raw SSIDs).
 *
 * All File-based core operations take the store root as a [File] so the whole store is
 * plain-JVM testable; the Context versions delegate (audit M-5).
 *
 * H-1(c): every state-file mutation runs under a sidecar `<file>.lock` java.nio FileLock —
 * the MainActivity coordinator and the CastBridgeRuntime coordinator (and any second OS
 * process) share these per-fingerprint files, so plain last-writer-wins full-file writes
 * could erase each other's committed quarantines/seals. Callers that need read-modify-write
 * semantics use the merge-aware `applyAndSave` entry points in CastEliminationChamber /
 * SinkGloveboxStore, which reload the latest on-disk state under the lock.
 */
object CastAdapterStore {
    private const val ROOT_DIR = "conduit"
    private const val SINKS_DIR = "sinks"
    private const val BLUEPRINTS_DIR = "blueprints"
    private const val INDEX_FILE = "sinks-index.json"
    private const val PRIMARY_FILE = "conduit-adapter.json"
    private const val PREV_FILE = "conduit-adapter.json.prev"
    private const val LOCK_SUFFIX = ".lock"

    fun rootDir(context: Context): File = File(context.filesDir, ROOT_DIR)

    fun sinkDir(storeRoot: File, fingerprint: String): File =
        File(File(storeRoot, SINKS_DIR), sanitizeId(fingerprint))

    fun sinkDir(context: Context, fingerprint: String): File =
        sinkDir(rootDir(context), fingerprint)

    fun primaryFile(storeRoot: File, fingerprint: String): File =
        File(sinkDir(storeRoot, fingerprint), PRIMARY_FILE)

    fun primaryFile(context: Context, fingerprint: String): File =
        primaryFile(rootDir(context), fingerprint)

    fun previousFile(storeRoot: File, fingerprint: String): File =
        File(sinkDir(storeRoot, fingerprint), PREV_FILE)

    fun previousFile(context: Context, fingerprint: String): File =
        previousFile(rootDir(context), fingerprint)

    fun blueprintFile(storeRoot: File, stackBlueprintKey: String): File =
        File(File(storeRoot, BLUEPRINTS_DIR), "${sanitizeId(stackBlueprintKey)}.json")

    fun blueprintFile(context: Context, stackBlueprintKey: String): File =
        blueprintFile(rootDir(context), stackBlueprintKey)

    private fun indexFile(storeRoot: File): File = File(storeRoot, INDEX_FILE)

    private val storeLock = Any()

    /**
     * JVM-test seam for the adapter JSON codec. Production uses Android's real org.json via
     * [ResolvedCastAdapter.toJson]/[ResolvedCastAdapter.fromJson]; the SDK's android.jar
     * STUBS every org.json method at plain-JVM runtime (they all throw "Stub!" — the same
     * android.jar-stub tolerance SessionTimeline shows with its File-based init overload and
     * runCatching SystemClock fallback), so the plain-JVM test suite swaps in a hand-rolled
     * codec to exercise this store's atomicity / rotation / .prev-fallback / blueprint
     * retirement logic. Android behavior is untouched: the defaults below are the exact
     * org.json calls the store always made.
     */
    internal object AdapterJsonCodec {
        @Volatile var encode: (ResolvedCastAdapter) -> String = { it.toJson().toString(2) }
        @Volatile var decode: (String) -> ResolvedCastAdapter? = { text ->
            runCatching { ResolvedCastAdapter.fromJson(JSONObject(text)) }.getOrNull()
        }
    }

    /**
     * H-1(c): serializes [body] against ONE conduit state file across threads, coordinator
     * instances, AND OS processes. In-process this is the reentrant [storeLock] (JVM
     * FileLocks are process-wide, never per-thread — two threads locking the same sidecar
     * would throw OverlappingFileLockException); cross-process it is a blocking java.nio
     * FileLock on the sidecar `<file>.lock`. Filesystems without lock support degrade to
     * in-process serialization only.
     */
    internal fun <T> withStateFileLock(file: File, body: () -> T): T = synchronized(storeLock) {
        val sidecar = File(file.parentFile, file.name + LOCK_SUFFIX)
        val raf = runCatching {
            sidecar.parentFile?.mkdirs()
            RandomAccessFile(sidecar, "rw")
        }.getOrNull() ?: return body()
        try {
            val lock = runCatching { raf.channel.lock() }.getOrNull() ?: return body()
            try {
                return body()
            } finally {
                runCatching { lock.release() }
            }
        } finally {
            runCatching { raf.close() }
        }
    }

    /** Parses one adapter JSON file; null when missing, too short, corrupt, or schema-stale. */
    private fun readAdapterJson(f: File): ResolvedCastAdapter? {
        if (!f.isFile || f.length() < 16L) return null
        val loaded = readAdapterJsonFromText(f.readText(Charsets.UTF_8)) ?: return null
        return loaded
    }

    private fun readAdapterJsonFromText(text: String): ResolvedCastAdapter? {
        val loaded = AdapterJsonCodec.decode(text) ?: return null
        if (loaded.schemaVersion < ResolvedCastAdapter.CURRENT_SCHEMA_VERSION) return null
        return loaded
    }

    fun loadPrimary(storeRoot: File, fingerprint: String): ResolvedCastAdapter? = synchronized(storeLock) {
        readAdapterJson(primaryFile(storeRoot, fingerprint))?.let { return it }
        // M-5: the sealed Primary JSON is unreadable/corrupt — fall back to the sealed `.prev`
        // rollback copy so one torn write can never silently delete the 1-tap fast path.
        val prev = readAdapterJson(previousFile(storeRoot, fingerprint)) ?: return null
        SessionTimeline.err(
            "CONDUIT_STORE",
            "Primary adapter JSON for $fingerprint is unreadable/corrupt — serving the sealed .prev rollback copy (key=${prev.adapterKey}); re-seal the adapter to repair the file"
        )
        return prev
    }

    fun loadPrimary(context: Context, fingerprint: String): ResolvedCastAdapter? =
        loadPrimary(rootDir(context), fingerprint)

    fun hasPrevious(storeRoot: File, fingerprint: String): Boolean = synchronized(storeLock) {
        val f = previousFile(storeRoot, fingerprint)
        f.isFile && f.length() >= 16L
    }

    fun hasPrevious(context: Context, fingerprint: String): Boolean =
        hasPrevious(rootDir(context), fingerprint)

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
    fun findStableFingerprintByHost(storeRoot: File, host: String): String? = synchronized(storeLock) {
        if (host.isBlank()) return null
        val sinksRoot = File(storeRoot, SINKS_DIR)
        val dirs = runCatching { sinksRoot.listFiles()?.toList() }.getOrNull() ?: return null
        var bestFp: String? = null
        var bestSealedAtMs = -1L
        for (d in dirs) {
            val adapter = readAdapterJson(File(d, PRIMARY_FILE)) ?: continue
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

    fun findStableFingerprintByHost(context: Context, host: String): String? =
        findStableFingerprintByHost(rootDir(context), host)

    /**
     * Atomically rotates any existing Primary -> .prev, writes the new Primary, and updates
     * Blueprint if verified. Cross-instance safe via the Primary's sidecar file lock (H-1c).
     */
    fun saveAsPrimary(storeRoot: File, adapter: ResolvedCastAdapter): Pair<Boolean, Boolean> {
        val primary = primaryFile(storeRoot, adapter.fingerprint)
        return withStateFileLock(primary) {
            val prev = previousFile(storeRoot, adapter.fingerprint)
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
                atomicWriteText(primary, AdapterJsonCodec.encode(adapter))
            }.getOrDefault(false)
            if (ok) {
                updateIndexLocked(storeRoot, adapter)
                if (adapter.scorecard.sightGatePassed && adapter.stackBlueprintKey.isNotBlank()) {
                    saveBlueprintLocked(storeRoot, adapter)
                }
            }
            ok to rotated
        }
    }

    fun saveAsPrimary(context: Context, adapter: ResolvedCastAdapter): Pair<Boolean, Boolean> =
        saveAsPrimary(rootDir(context), adapter)

    /**
     * Loads a verified Master Receiver Stack Blueprint matching [stackBlueprintKey] (for <3ms
     * instant cloning onto another receiver with the exact same wire stack signature).
     */
    fun loadBlueprint(storeRoot: File, stackBlueprintKey: String): ResolvedCastAdapter? = synchronized(storeLock) {
        if (stackBlueprintKey.isBlank()) return null
        val loaded = readAdapterJson(blueprintFile(storeRoot, stackBlueprintKey)) ?: return null
        if (!loaded.scorecard.sightGatePassed) return null
        return loaded
    }

    fun loadBlueprint(context: Context, stackBlueprintKey: String): ResolvedCastAdapter? =
        loadBlueprint(rootDir(context), stackBlueprintKey)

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
        var latency: LatencyClass? = null
        var hwDecoded = false
        for (slot in CastSlot.ordered) {
            val r = recipes[slot] ?: continue
            params.putAll(r.params)
            orderSum += r.orderHint
            r.automationTier?.let { if (it.rank > automation.rank) automation = it }
            if (slot == CastSlot.PACK) hwDecoded = r.isHardwareDecoded
            r.latencyClass?.let { lc ->
                // R6: worst-stage latency, mirroring CastCubeCompiler's aggregation — a
                // serial pipeline is as slow as its slowest slot (see the compiler fix).
                if (latency == null || lc == LatencyClass.BLOCKED ||
                    (latency != LatencyClass.BLOCKED && lc.rank > latency!!.rank)
                ) {
                    latency = lc
                }
            }
        }
        val latencyFinal = latency ?: LatencyClass.VIEWING_FLOOR
        val recipeTupleKey = CastSlot.ordered.mapNotNull { recipes[it] }.joinToString("|") { "${it.slot.name}:${it.id}" }
        val reboundAdapterKey = SinkFingerprint.sha256Hex(recipeTupleKey).take(16)
        val deliveryTier = CastCubeCompiler.classifyDeliveryTier(latencyFinal, automation, hwDecoded)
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
            latencyClass = latencyFinal,
            scorecard = CapabilityScorecard(
                potentialTotal = entries.size,
                actualTotal = entries.size,
                percentage = 100,
                sightGatePassed = false,
                latencyClass = latencyFinal,
                entries = entries
            )
        )
    }

    /**
     * Restores the sealed `.prev` rollback as the Primary. M-6: the rolled-back-from
     * adapter's Master Blueprint is retired — the user's "this adapter is broken" verdict
     * must propagate to every same-model TV that would otherwise clone the rejected tuple
     * at rank #1 and silently undo the rollback. R3-Low13 hardening:
     *  - a SECOND rollback tap is refused when the current Primary is byte-identical to
     *    `.prev` (the old code would "restore" the adapter the user just rejected, and
     *    retire the GOOD adapter's blueprint in the process);
     *  - the blueprint retire happens only AFTER the primary write succeeds (a failed
     *    write no longer retires a blueprint without taking effect).
     * Cross-instance safe via the Primary's sidecar file lock (H-1c).
     */
    fun rollbackToPrevious(storeRoot: File, fingerprint: String): ResolvedCastAdapter? =
        // R4-9: the null-returning shape is kept for existing callers/tests; the
        // detailed variant carries the honest refusal reason.
        rollbackToPreviousDetailed(storeRoot, fingerprint).restored

    fun rollbackToPrevious(context: Context, fingerprint: String): ResolvedCastAdapter? =
        rollbackToPrevious(rootDir(context), fingerprint)

    fun rollbackToPreviousDetailed(context: Context, fingerprint: String): RollbackAttempt =
        rollbackToPreviousDetailed(rootDir(context), fingerprint)

    /**
     * R4-9: rollback attempt with an honest refusal reason. The old null collapsed
     * "no .prev saved", "already rolled back once", and "primary write failed" into one
     * outcome — the UI then toasted "No .prev rollback saved" for all of them, which is
     * false for the second-tap refusal (the .prev file exists and holds the adapter the
     * user just rejected) and for a failed write (the reason is the disk, not the
     * history). The refusal reason here is user-facing plain English; the timeline keeps
     * its own structured line.
     */
    data class RollbackAttempt(val restored: ResolvedCastAdapter?, val refusalReason: String)

    fun rollbackToPreviousDetailed(storeRoot: File, fingerprint: String): RollbackAttempt {
        val primary = primaryFile(storeRoot, fingerprint)
        return withStateFileLock(primary) {
        val prev = previousFile(storeRoot, fingerprint)
        if (!prev.isFile || prev.length() < 16L) {
            return@withStateFileLock RollbackAttempt(null, "no .prev rollback saved for this display")
        }
        val restored = readAdapterJson(prev)
            ?: return@withStateFileLock RollbackAttempt(null, "the saved .prev rollback could not be read")
        if (restored.fingerprint != fingerprint || !restored.scorecard.sightGatePassed) {
            return@withStateFileLock RollbackAttempt(null, "the saved .prev rollback failed validation for this display")
        }
        val prevPrimaryText = if (primary.isFile && primary.length() >= 16L) primary.readText(Charsets.UTF_8) else null
        // R3-Low13: the current Primary was ITSELF produced by a rollback (source
        // marker) — the only thing left in .prev is the adapter the user just
        // rejected. A second tap must refuse instead of ping-ponging the bad adapter
        // back in as Primary (and retiring the good one's blueprint with it).
        val currentPrimary = prevPrimaryText?.let { readAdapterJsonFromText(it) }
        if (currentPrimary?.source == "rollback") {
            SessionTimeline.state("CONDUIT_ROLLBACK", "fp=$fingerprint refused: already rolled back once (.prev holds the rejected adapter)")
            return@withStateFileLock RollbackAttempt(null, "already rolled back once — .prev holds the adapter you just rejected")
        }
        val updated = restored.copy(source = "rollback")
        val ok = atomicWriteText(primary, AdapterJsonCodec.encode(updated))
        if (!ok) {
            return@withStateFileLock RollbackAttempt(null, "the primary adapter file could not be written — rollback not applied")
        }
        // M-6 retire AFTER the primary write succeeded (R3-Low13 ordering).
        retireBlueprintForPrimaryLocked(storeRoot, prevPrimaryText)
        if (prevPrimaryText != null && !atomicWriteText(prev, prevPrimaryText)) {
            SessionTimeline.err(
                "CONDUIT_ROLLBACK",
                "fp=$fingerprint rolled back primary, but failed to rotate old primary to .prev"
            )
        }
        updateIndexLocked(storeRoot, updated)
        RollbackAttempt(updated, "")
        }
    }

    /**
     * M-6: deletes `blueprints/<stackBlueprintKey>.json` for the CURRENT (bad) Primary
     * identified by its raw JSON text, so a same-model TV B can no longer clone the
     * user-rejected adapter. When the bad Primary's JSON cannot be parsed at all its
     * blueprint key is unknowable — the retirement is skipped and loudly logged.
     */
    private fun retireBlueprintForPrimaryLocked(storeRoot: File, prevPrimaryText: String?): Boolean {
        if (prevPrimaryText == null) return false
        val badKey = AdapterJsonCodec.decode(prevPrimaryText)?.stackBlueprintKey.orEmpty()
            .ifBlank {
                // Anchored raw fallback (blueprint keys never contain quotes/backslashes):
                // still retires the blueprint when the full adapter parse fails.
                BLUEPRINT_KEY_TEXT_REGEX.find(prevPrimaryText)?.groupValues?.getOrNull(1).orEmpty()
            }
        if (badKey.isBlank()) {
            SessionTimeline.err(
                "CONDUIT_ROLLBACK",
                "Could not determine the rolled-back-from Primary's blueprint key — its Master Blueprint was NOT retired; same-model TVs may still clone the rejected adapter until it is re-sealed"
            )
            return false
        }
        val bpFile = blueprintFile(storeRoot, badKey)
        val deleted = runCatching { bpFile.isFile && bpFile.delete() }.getOrDefault(false)
        if (deleted) {
            SessionTimeline.state("CONDUIT_ROLLBACK", "Retired Master Blueprint $badKey (rolled-back-from adapter must not be cloned by same-model TVs)")
        } else {
            SessionTimeline.state("CONDUIT_ROLLBACK", "No Master Blueprint file for $badKey present to retire")
        }
        return deleted
    }

    /**
     * Atomic tmp+rename write. M-5: a failed `renameTo` returns false WITHOUT ever touching
     * [dst] — the old non-atomic `copyTo(overwrite = true)` fallback truncated the sealed
     * Primary first and could leave it half-written exactly in the disk-full condition that
     * made the rename fail, silently deleting the 1-tap fast path. The tmp file is always
     * cleaned up.
     */
    fun atomicWriteText(dst: File, content: String): Boolean = synchronized(storeLock) {
        var tmp: File? = null
        try {
            val dir = dst.parentFile ?: return false
            dir.mkdirs()
            tmp = File.createTempFile("${dst.name}.", ".tmp", dir)
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            if (tmp.renameTo(dst)) {
                tmp = null
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { tmp?.delete() }
        }
    }

    private fun saveBlueprintLocked(storeRoot: File, adapter: ResolvedCastAdapter) {
        val bpFile = blueprintFile(storeRoot, adapter.stackBlueprintKey)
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
        withStateFileLock(bpFile) {
            atomicWriteText(bpFile, AdapterJsonCodec.encode(template))
        }
    }

    /**
     * Read-merge-write of the sinks index under its sidecar file lock (H-1c). Best-effort:
     * the index is a display cache — a failed update must never fail the seal/rollback that
     * owns the real state files.
     */
    private fun updateIndexLocked(storeRoot: File, adapter: ResolvedCastAdapter) {
        runCatching {
            val f = indexFile(storeRoot)
            withStateFileLock(f) {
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
        }.onFailure {
            SessionTimeline.err("CONDUIT_STORE", "sinks-index update failed (non-fatal display cache)", it)
        }
    }

    private fun sanitizeId(id: String): String =
        id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "sink_unknown" }

    private val BLUEPRINT_KEY_TEXT_REGEX = Regex("\"stack_blueprint_key\"\\s*:\\s*\"([^\"]*)\"")
}
