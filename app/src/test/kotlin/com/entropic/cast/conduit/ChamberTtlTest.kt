package com.entropic.cast.conduit

import java.io.File
import java.nio.file.Files

/**
 * M-7 regression gate for the CastEliminationChamber (plain-JVM main() runner):
 *  - TTL: `self_heal:*`-sourced quarantines auto-lift 24 h after they were recorded
 *    (backward-compatible: legacy JSON missing quarantined_at_ms starts its clock at the
 *    FIRST load, which backfills + persists "now"); explicit user/feedback eliminations
 *    stay PERMANENT.
 *  - Full-branch viability (recordFailure): an alternative that satisfies the prior-slot
 *    tokens but breaks a LATER slot's requires is a PHANTOM alternative — the guard must
 *    report "no viable alts" instead of quarantining the lane on a dead-end branch.
 */
private var failures = 0

private fun assertChamber(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private const val HOUR_MS = 3_600_000L

// ---------------- JVM-test codec (hand-rolled, controlled format) ----------------
// The SDK's android.jar stubs every org.json method at plain-JVM runtime ("Stub!"), so the
// suite swaps the chamber's internal codec for this minimal one. It round-trips the full
// chamber schema for the flat shapes these tests use; a MISSING quarantined_at_ms decodes
// to 0 exactly like the real fromJson optLong default, which is what the legacy-fixture
// backward-compatibility assertions depend on.
private fun jsonStr(text: String, key: String): String =
    Regex("\"$key\":\"([^\"]*)\"").find(text)?.groupValues?.getOrNull(1).orEmpty()

private fun jsonLong(text: String, key: String): Long =
    Regex("\"$key\":(\\d+)").find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

private fun installTestChamberCodec() {
    CastEliminationChamber.ChamberJsonCodec.encode = { st ->
        fun strs(key: String, values: Collection<String>): String =
            "\"$key\":[" + values.joinToString(",") { "\"$it\"" } + "]"
        buildString {
            append("{\"schema_version\":3,\"fingerprint\":\"").append(st.fingerprint).append("\"")
            append(",\"quarantined\":[")
            st.quarantined.values.forEachIndexed { i, e ->
                if (i > 0) append(",")
                append("{\"slot\":\"").append(e.slot.name).append("\"")
                append(",\"recipe_id\":\"").append(e.recipeId).append("\"")
                append(",\"reason\":\"").append(e.reason).append("\"")
                append(",\"feedback\":\"").append(e.feedback).append("\"")
                append(",\"recorded_at_ms\":").append(e.recordedAtMs)
                append(",\"quarantined_at_ms\":").append(e.quarantinedAtMs)
                append("}")
            }
            append("],")
            append(strs("verified_recipes", st.verifiedRecipes)).append(",")
            append(strs("failed_adapters", st.failedAdapters)).append(",")
            append("\"transient_events\":[")
            st.transientEvents.forEachIndexed { i, t ->
                if (i > 0) append(",")
                append("{\"reason\":\"").append(t.reason).append("\",\"detail\":\"").append(t.detail)
                    .append("\",\"at_ms\":").append(t.atMs).append("}")
            }
            append("],\"updated_at_ms\":").append(st.updatedAtMs).append("}")
        }
    }
    CastEliminationChamber.ChamberJsonCodec.decode = { text, fallbackFp ->
        val t = text.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) null
        else {
            val fp = jsonStr(t, "fingerprint").ifBlank { fallbackFp }
            // Mirrors the real fromJson: pre-v3 schema files wipe to empty.
            if (jsonLong(t, "schema_version") < CastEliminationChamberState.CURRENT_SCHEMA_VERSION) {
                CastEliminationChamberState.empty(fp)
            } else {
                val qMap = LinkedHashMap<String, QuarantineEntry>()
                val qArray = t.substringAfter("\"quarantined\":[", "").substringBefore("]")
                Regex("\\{[^{}]*\\}").findAll(qArray).forEach { m ->
                    val e = m.value
                    val slot = CastSlot.fromName(jsonStr(e, "slot")) ?: return@forEach
                    val id = jsonStr(e, "recipe_id")
                    if (id.isNotBlank()) {
                        qMap["${slot.name}:$id"] = QuarantineEntry(
                            slot = slot,
                            recipeId = id,
                            reason = jsonStr(e, "reason"),
                            feedback = jsonStr(e, "feedback"),
                            recordedAtMs = jsonLong(e, "recorded_at_ms"),
                            quarantinedAtMs = jsonLong(e, "quarantined_at_ms") // missing -> 0 (legacy)
                        )
                    }
                }
                fun strs(key: String): Set<String> =
                    t.substringAfter("\"$key\":[", "").substringBefore("]")
                        .split(",").mapNotNull { s -> s.trim().removeSurrounding("\"").takeIf { it.isNotBlank() } }
                        .toSet()
                CastEliminationChamberState(
                    fingerprint = fp,
                    verifiedRecipes = strs("verified_recipes"),
                    quarantined = qMap,
                    failedAdapters = strs("failed_adapters"),
                    transientEvents = emptyList(),
                    updatedAtMs = jsonLong(t, "updated_at_ms")
                )
            }
        }
    }
}

fun main() {
    installTestChamberCodec()
    val now = System.currentTimeMillis()

    // ---------------- T1: pure TTL filter semantics
    val ttlState = CastEliminationChamberState.empty("sink_ttl").let { st ->
        st.copy(
            quarantined = mapOf(
                "TALK:CTRL_EXPIRED_SELFHEAL" to QuarantineEntry(
                    CastSlot.TALK, "CTRL_EXPIRED_SELFHEAL", "self_heal:cast_streaming_failed", "BLACK_SCREEN", now, now - 25L * HOUR_MS
                ),
                "TALK:CTRL_PERMANENT_EXPLICIT" to QuarantineEntry(
                    CastSlot.TALK, "CTRL_PERMANENT_EXPLICIT", "user verdict: broken", "BLACK_SCREEN", now, now - 25L * HOUR_MS
                ),
                "TALK:CTRL_FRESH_SELFHEAL" to QuarantineEntry(
                    CastSlot.TALK, "CTRL_FRESH_SELFHEAL", "self_heal:rtsp_rejected", "BLACK_SCREEN", now, now - 23L * HOUR_MS
                )
            )
        )
    }
    val lifted = CastEliminationChamber.liftExpiredSelfHealQuarantines(ttlState, now)
    assertChamber(
        "T1: expired self_heal quarantine lifts after the 24h TTL",
        !lifted.isQuarantined(CastSlot.TALK, "CTRL_EXPIRED_SELFHEAL"),
        "q=${lifted.quarantined.keys}"
    )
    assertChamber(
        "T1b: explicit user elimination NEVER lifts (permanent)",
        lifted.isQuarantined(CastSlot.TALK, "CTRL_PERMANENT_EXPLICIT"),
        "q=${lifted.quarantined.keys}"
    )
    assertChamber(
        "T1c: unexpired self_heal quarantine survives",
        lifted.isQuarantined(CastSlot.TALK, "CTRL_FRESH_SELFHEAL"),
        "q=${lifted.quarantined.keys}"
    )
    assertChamber(
        "T1d: quarantineSlotRecipe stamps the TTL anchor quarantinedAtMs=now",
        CastEliminationChamber.quarantineSlotRecipe(
            CastEliminationChamberState.empty("sink_ttl2"), CastSlot.PACK, "CONT_X", "self_heal:x"
        ).quarantined.values.first().quarantinedAtMs > 0L
    )

    // ---------------- T2: load() TTL maintenance via the File-based store (backward compat)
    val root = Files.createTempDirectory("conduit-chamber-ttl").toFile()
    val legacyFp = "sink_ttl_legacy"
    val chamberFile = File(CastAdapterStore.sinkDir(root, legacyFp), "elimination-chamber.json")
    chamberFile.parentFile?.mkdirs()
    // Legacy schema v3 file: quarantined entries WITHOUT the quarantined_at_ms field.
    chamberFile.writeText(
        """
        {"schema_version":3,"fingerprint":"$legacyFp","quarantined":[
        {"slot":"TALK","recipe_id":"CTRL_LEGACY_SELFHEAL","reason":"self_heal:rtsp_rejected","feedback":"BLACK_SCREEN","recorded_at_ms":1000},
        {"slot":"PACK","recipe_id":"CONT_LEGACY_EXPLICIT","reason":"user verdict: permanently broken","feedback":"BLACK_SCREEN","recorded_at_ms":1000}],
        "verified_recipes":[],"failed_adapters":[],"transient_events":[],"updated_at_ms":1000}
        """.trimIndent().replace("\n", "")
    )
    val legacyLoaded = CastEliminationChamber.load(root, legacyFp)
    assertChamber(
        "T2: legacy self_heal quarantine survives its first load (clock starts at first load, not at recorded_at_ms)",
        legacyLoaded.isQuarantined(CastSlot.TALK, "CTRL_LEGACY_SELFHEAL"),
        "q=${legacyLoaded.quarantined.keys}"
    )
    assertChamber(
        "T2b: legacy explicit elimination survives",
        legacyLoaded.isQuarantined(CastSlot.PACK, "CONT_LEGACY_EXPLICIT")
    )
    val backfilledAnchor = CastEliminationChamber.ChamberJsonCodec.decode(chamberFile.readText(Charsets.UTF_8), legacyFp)
        ?.quarantined?.values?.firstOrNull { it.recipeId == "CTRL_LEGACY_SELFHEAL" }?.quarantinedAtMs ?: -1L
    assertChamber(
        "T2c: the backfilled TTL anchor was PERSISTED (otherwise the clock would reset every load)",
        backfilledAnchor > now - HOUR_MS,
        "anchor=$backfilledAnchor"
    )

    // Simulate the 24h window elapsing: rewrite the anchor 25h into the past, reload.
    val agedAnchorMs = (System.currentTimeMillis() - 25L * HOUR_MS).toString()
    val anchorRegex = Regex("(\"recipe_id\":\"CTRL_LEGACY_SELFHEAL\"[^{}]*\"quarantined_at_ms\":)\\d+")
    val agedText = anchorRegex.replace(chamberFile.readText(Charsets.UTF_8)) { m -> m.groupValues[1] + agedAnchorMs }
    chamberFile.writeText(agedText)
    val agedLoaded = CastEliminationChamber.load(root, legacyFp)
    assertChamber(
        "T2d: expired legacy self_heal quarantine LIFTS on load",
        !agedLoaded.isQuarantined(CastSlot.TALK, "CTRL_LEGACY_SELFHEAL"),
        "q=${agedLoaded.quarantined.keys}"
    )
    assertChamber(
        "T2e: the explicit elimination STILL survives the same load",
        agedLoaded.isQuarantined(CastSlot.PACK, "CONT_LEGACY_EXPLICIT"),
        "q=${agedLoaded.quarantined.keys}"
    )
    val persistedAfterLift = chamberFile.readText(Charsets.UTF_8)
    assertChamber(
        "T2f: the lift is persisted (the recovery sticks across loads)",
        !persistedAfterLift.contains("CTRL_LEGACY_SELFHEAL") && persistedAfterLift.contains("CONT_LEGACY_EXPLICIT")
    )

    // ---------------- T3: recordFailure full-branch viability (phantom alternative)
    val vec = SinkVector(
        fingerprint = "sink_mock_phantom",
        displayLabel = "Phantom Alt TV",
        targetHost = "192.0.2.77",
        wifiConnected = true,
        hasInternet = false, // SoftAP profile: real Universal-QR/Miracast TALK recipes are not offered
        openPorts = listOf(55556) // mock-bank activation port only
    )
    val talkPrimary = CastRecipe(
        id = "TALK_MOCK_PRIMARY", slot = CastSlot.TALK, bankId = "bank_mock_phantom",
        title = "Mock Primary Control", description = "Provides the token the mock surface needs",
        orderHint = 100,
        requires = { _, caps -> CastCapToken.AUTH_OPEN in caps },
        provides = setOf(CastCapToken.CTRL_UNIVERSAL_QR)
    )
    val talkAltBroken = CastRecipe(
        id = "TALK_MOCK_ALT_BROKEN", slot = CastSlot.TALK, bankId = "bank_mock_phantom",
        title = "Mock Broken Alt", description = "Satisfies prior tokens but starves the later SURFACE slot",
        orderHint = 90,
        requires = { _, caps -> CastCapToken.AUTH_OPEN in caps },
        provides = emptySet()
    )
    val talkAltOk = CastRecipe(
        id = "TALK_MOCK_ALT_OK", slot = CastSlot.TALK, bankId = "bank_mock_phantom",
        title = "Mock Viable Alt", description = "Satisfies prior tokens AND keeps the branch alive",
        orderHint = 80,
        requires = { _, caps -> CastCapToken.AUTH_OPEN in caps },
        provides = setOf(CastCapToken.CTRL_UNIVERSAL_QR)
    )
    val surfMock = CastRecipe(
        id = "SURF_MOCK", slot = CastSlot.SURFACE, bankId = "bank_mock_phantom",
        title = "Mock Surface", description = "Requires the primary control's token",
        orderHint = 70,
        requires = { _, caps -> CastCapToken.CTRL_UNIVERSAL_QR in caps },
        provides = emptySet()
    )
    fun trivial(slot: CastSlot, id: String): CastRecipe = CastRecipe(
        id = id, slot = slot, bankId = "bank_mock_phantom",
        title = id, description = "Trivial mock recipe", orderHint = 10,
        requires = { _, _ -> true },
        provides = emptySet()
    )
    val mockBank = object : FeatureConstructorBank {
        override val bankId = "bank_mock_phantom"
        override val label = "Mock Phantom Bank"
        override fun matches(vec: SinkVector) = 55556 in vec.openPorts
        override fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> = when (slot) {
            CastSlot.TALK -> listOf(talkPrimary, talkAltBroken, talkAltOk)
            CastSlot.SURFACE -> listOf(surfMock)
            else -> emptyList()
        }
    }
    CastRecipeRegistry.registerExtraBank(mockBank)
    try {
        val linkRecipe = CastRecipeRegistry.findById("LINK_WIFI_SOFTAP", vec)!!
        val trustRecipe = CastRecipeRegistry.findById("AUTH_OPEN_LAN", vec)!!
        val adapter = CompiledCastAdapter(
            adapterKey = "mock_phantom_adapter",
            fingerprint = vec.fingerprint,
            recipes = linkedMapOf(
                CastSlot.LINK to linkRecipe,
                CastSlot.TRUST to trustRecipe,
                CastSlot.TALK to talkPrimary,
                CastSlot.SURFACE to surfMock,
                CastSlot.VIDEO to trivial(CastSlot.VIDEO, "ENC_MOCK"),
                CastSlot.PACK to trivial(CastSlot.PACK, "CONT_MOCK"),
                CastSlot.SEND to trivial(CastSlot.SEND, "TX_MOCK"),
                CastSlot.SUSTAIN to trivial(CastSlot.SUSTAIN, "LIFE_MOCK")
            ),
            compiledParams = emptyMap(),
            orderHintSum = 0,
            deliveryTier = DeliveryTier.T4_COMPAT_FLOOR,
            automationTier = AutomationTier.ZERO_TOUCH,
            isHardwareDecoded = false,
            latencyClass = LatencyClass.VIEWING_FLOOR,
            scorecard = CapabilityScorecard(8, 8, 100, false, LatencyClass.VIEWING_FLOOR, emptyList())
        )
        // Direct proof of the branch semantics the new guard checks:
        assertChamber(
            "T3: the full 8-slot selection validates with the primary TALK recipe",
            CastCubeCompiler.validateSelection(vec, adapter.recipes).valid,
            CastCubeCompiler.validateSelection(vec, adapter.recipes).errors.joinToString("; ")
        )
        val withBroken = LinkedHashMap(adapter.recipes).apply { put(CastSlot.TALK, talkAltBroken) }
        assertChamber(
            "T3b: substituting the broken alternative invalid the branch (later SURFACE slot starved)",
            !CastCubeCompiler.validateSelection(vec, withBroken).valid,
            CastCubeCompiler.validateSelection(vec, withBroken).errors.joinToString("; ")
        )
        val withOk = LinkedHashMap(adapter.recipes).apply { put(CastSlot.TALK, talkAltOk) }
        assertChamber(
            "T3c: substituting the viable alternative keeps the branch valid",
            CastCubeCompiler.validateSelection(vec, withOk).valid,
            CastCubeCompiler.validateSelection(vec, withOk).errors.joinToString("; ")
        )

        // Case A: with a genuinely viable alternative available, the failure quarantines TALK.
        val (stateA, entryA) = CastEliminationChamber.recordFailure(
            state = CastEliminationChamberState.empty(vec.fingerprint),
            adapter = adapter, vec = vec, feedback = VisualFeedback.BLACK_SCREEN,
            detail = "black screen", causalSlots = listOf(CastSlot.TALK)
        )
        assertChamber(
            "T3d: viable alternative present -> failure quarantines the failing TALK lane",
            entryA != null && entryA.slot == CastSlot.TALK && entryA.recipeId == "TALK_MOCK_PRIMARY" &&
                stateA.isQuarantined(CastSlot.TALK, "TALK_MOCK_PRIMARY") &&
                entryA.quarantinedAtMs > 0L,
            "entry=$entryA"
        )

        // Case B: the ONLY remaining alternative passes the old prior-token check but breaks
        // the later SURFACE slot -> the new full-branch guard must report NO viable alts
        // (pre-fix: phantom alternative -> the lane was quarantined on a dead-end branch).
        val preQuarantined = CastEliminationChamberState.empty(vec.fingerprint).copy(
            quarantined = mapOf(
                "TALK:TALK_MOCK_ALT_OK" to QuarantineEntry(
                    CastSlot.TALK, "TALK_MOCK_ALT_OK", "earlier verdict", "BLACK_SCREEN", now, now
                )
            )
        )
        val (stateB, entryB) = CastEliminationChamber.recordFailure(
            state = preQuarantined,
            adapter = adapter, vec = vec, feedback = VisualFeedback.BLACK_SCREEN,
            detail = "black screen", causalSlots = listOf(CastSlot.TALK)
        )
        assertChamber(
            "T3e: prior-token-compatible but branch-dead alternative is a PHANTOM -> no viable alts, no quarantine",
            entryB == null && stateB.quarantined.keys == setOf("TALK:TALK_MOCK_ALT_OK"),
            "entry=$entryB q=${stateB.quarantined.keys}"
        )
        assertChamber(
            "T3f: the failed adapter key is still recorded even without a quarantine",
            stateB.isAdapterFailed("mock_phantom_adapter"),
            "failed=${stateB.failedAdapters}"
        )
    } finally {
        CastRecipeRegistry.unregisterExtraBank(mockBank.bankId)
    }

    runCatching { root.deleteRecursively() }
    println("----")
    println(if (failures == 0) "ALL CHAMBER TTL CHECKS PASSED" else "$failures CHAMBER TTL FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
