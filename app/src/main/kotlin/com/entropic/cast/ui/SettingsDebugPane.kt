package com.entropic.cast.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.LanReceiver
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.CastStreamHandler
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens
import java.util.Locale

/**
 * Tucked-away Settings / Debug workbench pane organized into 4 collapsed-by-default
 * ENTROPIC // DATUM accordions with smooth sticky-bottom auto-scroll on expand.
 *
 * Wi-Fi connections and saved credentials are owned solely by Android OS Settings;
 * EntropicCast auto-syncs live to whichever Wi-Fi the OS connects to.
 */
internal class SettingsDebugPane(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onOpenOsWifiSettings()
        fun onOpenSystemCastSettings()
        fun onProbeManualIp(host: String)
        fun onScanLanReceivers()
        fun onPickLanReceiver(rx: LanReceiver)
        fun onToggleCaptureSource()
        fun onToggleTsDiskCapture()
        fun onManualCastMode(mode: CastStreamHandler.Mode)
        fun onOpenHandshake()
        fun onToggleSink()
        fun onToggleAirPlayD1()
        fun onCycleAirPlayD8()
        fun onWorkbenchCastSelected()
        fun onWorkbenchNextCandidate()
        fun onWorkbenchSealCurrent()
        fun onWorkbenchRollback()
        fun onWorkbenchResetChamber()
        fun onSaveCustomCastAppId(appId: String)
        fun onTvMarkerLog(entry: ProbeLogEntry)
        fun onTvMarkerRecorded(stateName: String, kb: String)
        fun onOpenLocationSettings()
        fun onRefreshLink()
        fun onSaveMasterLog()
    }

    private class CastBtn(val view: TextView, val label: String, val accent: Int)
    private class AccordionHandle(
        val wrapper: LinearLayout,
        val header: LinearLayout,
        val content: LinearLayout,
        val arrow: TextView,
        var expanded: Boolean = false
    )

    val rootScroll: ScrollView
    private val castButtons = HashMap<CastStreamHandler.Mode, CastBtn>()
    private val accordions = ArrayList<AccordionHandle>()
    private lateinit var wifiAccordion: AccordionHandle

    private lateinit var osWifiSummaryText: TextView
    private lateinit var hostInput: EditText
    private lateinit var lanStatusText: TextView
    private lateinit var lanListContainer: LinearLayout
    private lateinit var captureSourceBtn: TextView
    private lateinit var tsCaptureBtn: TextView
    private lateinit var sinkToggleBtn: TextView
    private lateinit var phaseASummary: TextView
    private lateinit var d1Btn: TextView
    private lateinit var d8Btn: TextView
    private lateinit var conduitWorkbenchText: TextView
    private lateinit var castAppInput: EditText
    private lateinit var linkInfoText: TextView
    private lateinit var encoderLabel: TextView

    private var lanQuery: String = ""
    private var cachedLanReceivers: List<LanReceiver> = emptyList()

    init {
        rootScroll = ScrollView(context).apply {
            visibility = View.GONE
            isFillViewport = false
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(24))
        }

        col.addView(TextView(context).apply {
            text = "Settings & debug workbench"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(2), 0, 0, context.dp(2))
        })
        col.addView(TextView(context).apply {
            text = "Wi-Fi is managed by Android OS Settings and auto-synced live."
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(context.dp(2), 0, 0, context.dp(10))
        })

        // 1. Displays & OS Wi-Fi
        wifiAccordion = addAccordion(
            col = col,
            title = "Displays & OS Wi-Fi",
            subtitle = "Switch OS Wi-Fi (shared keychain), scan LAN displays & manual IP",
            isFirst = true,
            content = buildDisplaysContent()
        )

        // 2. Manual lanes & overrides
        addAccordion(
            col = col,
            title = "Manual lanes & overrides",
            subtitle = "Capture source, AirPlay / HLS / MPEG-TS / Audit, Handshake, Sink",
            isFirst = false,
            content = buildManualLanesContent()
        )

        // 3. ConduitCube workbench
        addAccordion(
            col = col,
            title = "ConduitCube workbench",
            subtitle = "8-slot IR inspector, Blueprint, Elimination Chamber, Self-Heal ledger",
            isFirst = false,
            content = buildConduitWorkbenchContent()
        )

        // 4. Diagnostics & link
        addAccordion(
            col = col,
            title = "Diagnostics & link",
            subtitle = "TV screen markers, Wi-Fi link, H.264 encoder, TS dump & Save Master Log",
            isFirst = false,
            content = buildDiagnosticsContent()
        )

        rootScroll.addView(col)
    }

    private fun addAccordion(
        col: LinearLayout,
        title: String,
        subtitle: String,
        isFirst: Boolean,
        content: LinearLayout
    ): AccordionHandle {
        val wrapper = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        content.visibility = View.GONE
        content.setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(12))
        content.background = DatumDrawables.hairlineBorder(context, DatumTokens.GROUND, bottom = true)

        val arrow = TextView(context).apply {
            text = "▸"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(context.dp(18), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = DatumDrawables.hairlineBorder(context, DatumTokens.PLATE, top = isFirst, bottom = true)
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        textCol.addView(TextView(context).apply {
            text = subtitle
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        })
        header.addView(arrow)
        header.addView(textCol)

        val handle = AccordionHandle(wrapper, header, content, arrow, expanded = false)
        accordions += handle

        header.setOnClickListener {
            setAccordionExpanded(handle, !handle.expanded, isFirst)
        }

        wrapper.addView(header)
        wrapper.addView(content)
        col.addView(wrapper)
        return handle
    }

    private fun setAccordionExpanded(handle: AccordionHandle, expanded: Boolean, isFirst: Boolean) {
        handle.expanded = expanded
        handle.content.visibility = if (expanded) View.VISIBLE else View.GONE
        handle.arrow.text = if (expanded) "▾" else "▸"
        handle.header.background = if (expanded) {
            DatumDrawables.selectionRow(
                context = context,
                bgColor = DatumTokens.GROUND,
                topRuleColor = if (isFirst) DatumTokens.RULE else Color.TRANSPARENT
            )
        } else {
            DatumDrawables.hairlineBorder(context, DatumTokens.PLATE, top = isFirst, bottom = true)
        }
        if (expanded) {
            handle.wrapper.post {
                val availH = rootScroll.height - rootScroll.paddingTop - rootScroll.paddingBottom
                if (handle.wrapper.height <= availH) {
                    val bottomTarget = (rootScroll.paddingTop + handle.wrapper.bottom + rootScroll.paddingBottom - rootScroll.height).coerceAtLeast(0)
                    if (bottomTarget > rootScroll.scrollY) rootScroll.smoothScrollTo(0, bottomTarget)
                } else {
                    rootScroll.smoothScrollTo(0, handle.wrapper.top.coerceAtLeast(0))
                }
            }
        }
    }

    fun expandWifiAccordion() {
        setAccordionExpanded(wifiAccordion, true, isFirst = true)
    }

    private fun buildDisplaysContent(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL

        addView(makeSubLabel("Active OS Wi-Fi (auto-synced)"))
        osWifiSummaryText = TextView(context).apply {
            text = "Checking OS Wi-Fi..."
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = DatumDrawables.recessedWell(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(8) }
        }
        addView(osWifiSummaryText)

        addView(makeRow(
            makeBtn("Switch Wi-Fi (OS)", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.SIGNAL) {
                callbacks.onOpenOsWifiSettings()
            },
            makeBtn("Wireless Display (OS)", DatumTokens.PLATE, DatumTokens.CAUTION, DatumTokens.RULE_ACTIVE) {
                callbacks.onOpenSystemCastSettings()
            }
        ))

        addView(makeSubLabel("Manual target IP override"))
        val ipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        }
        hostInput = EditText(context).apply {
            hint = "Target IP (auto-synced on Wi-Fi switch)"
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setSingleLine(true)
            background = DatumDrawables.recessedWell(context)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        ipRow.addView(hostInput)
        ipRow.addView(makeBtn("Probe IP", DatumTokens.PLATE, DatumTokens.INK, DatumTokens.RULE_ACTIVE) {
            callbacks.onProbeManualIp(hostInput.text.toString().trim())
        })
        addView(ipRow)

        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(8) }
        }
        val searchWell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.recessedWell(context)
            setPadding(context.dp(10), context.dp(7), context.dp(8), context.dp(7))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        val searchInput = EditText(context).apply {
            hint = "Filter LAN displays..."
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            background = null
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(context).apply {
            text = "×"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(context.dp(6), 0, context.dp(2), 0)
            visibility = View.GONE
            setOnClickListener { searchInput.setText("") }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                lanQuery = s?.toString().orEmpty()
                clearBtn.visibility = if (lanQuery.isNotBlank()) View.VISIBLE else View.GONE
                renderLanReceivers(cachedLanReceivers)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        searchWell.addView(searchInput)
        searchWell.addView(clearBtn)
        searchRow.addView(searchWell)
        searchRow.addView(makeBtn("Scan LAN", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.SIGNAL) {
            callbacks.onScanLanReceivers()
        })
        addView(searchRow)

        lanStatusText = TextView(context).apply {
            text = "Idle"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(context.dp(2), 0, 0, context.dp(6))
        }
        addView(lanStatusText)

        lanListContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(lanListContainer)
    }

    private fun buildManualLanesContent(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL

        addView(makeSubLabel("Video capture source"))
        captureSourceBtn = makeBtn("Capture source: Live screen (MediaProjection)", DatumTokens.WELL, DatumTokens.PROVEN, DatumTokens.PROVEN) {
            callbacks.onToggleCaptureSource()
        }
        addView(captureSourceBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(10) })

        addView(makeSubLabel("Manual lanes (bypass Conduit solver)"))
        addView(makeRow(
            buildCastBtn(CastStreamHandler.Mode.AIRPLAY, "AirPlay", DatumTokens.SIGNAL),
            buildCastBtn(CastStreamHandler.Mode.HLS, "HLS cast", DatumTokens.CAUTION)
        ))
        addView(makeRow(
            buildCastBtn(CastStreamHandler.Mode.MPEGTS, "MPEG-TS", DatumTokens.PROVEN),
            buildCastBtn(CastStreamHandler.Mode.AUDIT, "Run audit", DatumTokens.INK_SECONDARY)
        ))
        addView(
            makeBtn("Handshake console", DatumTokens.PLATE, DatumTokens.INK) { callbacks.onOpenHandshake() },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        )

        addView(makeSubLabel("Loopback receiver"))
        sinkToggleBtn = makeBtn("Sink: off", DatumTokens.PLATE, DatumTokens.INK_SECONDARY) {
            callbacks.onToggleSink()
        }
        addView(sinkToggleBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(10) })

        addView(makeSubLabel("AirPlay manual overrides (D1 / D8 / D4)"))
        phaseASummary = TextView(context).apply {
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(context.dp(2), 0, 0, context.dp(6))
        }
        addView(phaseASummary)
        d1Btn = makeBtn("D1 timestamp: bootUs", DatumTokens.PLATE, DatumTokens.INK) { callbacks.onToggleAirPlayD1() }
        d8Btn = makeBtn("D8 video: 720p30 Default (4M VBR)", DatumTokens.PLATE, DatumTokens.INK) { callbacks.onCycleAirPlayD8() }
        addView(d1Btn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(6) })
        addView(d8Btn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(6) })
        addView(TextView(context).apply {
            text = "D4 handshake: 7000+7100 (locked — 7100 requires 7000)"
            setTextColor(DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP)
        })
    }

    private fun buildConduitWorkbenchContent(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL

        conduitWorkbenchText = TextView(context).apply {
            text = "No receiver probed yet."
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = DatumDrawables.recessedWell(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(8) }
        }
        addView(conduitWorkbenchText)

        addView(makeRow(
            makeBtn("Cast selected", DatumTokens.PLATE, DatumTokens.PROVEN, DatumTokens.PROVEN) { callbacks.onWorkbenchCastSelected() },
            makeBtn("Next candidate", DatumTokens.PLATE, DatumTokens.SIGNAL) { callbacks.onWorkbenchNextCandidate() }
        ))
        addView(makeRow(
            makeBtn("Seal current", DatumTokens.PLATE, DatumTokens.INK) { callbacks.onWorkbenchSealCurrent() },
            makeBtn("Rollback .prev", DatumTokens.PLATE, DatumTokens.CAUTION) { callbacks.onWorkbenchRollback() }
        ))
        addView(
            makeBtn("Reset chamber & self-heals", DatumTokens.PLATE, DatumTokens.STOP, DatumTokens.STOP) {
                callbacks.onWorkbenchResetChamber()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = context.dp(10)
            }
        )

        addView(makeSubLabel("Google Cast Web Receiver App ID (optional, default 84912283)"))
        val castAppRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        castAppInput = EditText(context).apply {
            hint = "84912283 (DashCast)"
            setHintTextColor(DatumTokens.INK_MUTED)
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            background = DatumDrawables.recessedWell(context)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            }
        }
        castAppRow.addView(castAppInput)
        castAppRow.addView(makeBtn("Set App ID", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.RULE_ACTIVE) {
            callbacks.onSaveCustomCastAppId(castAppInput.text.toString().trim())
        })
        addView(castAppRow)
    }

    fun setCustomCastAppId(appId: String) {
        if (!::castAppInput.isInitialized) return
        if (!castAppInput.hasFocus() && castAppInput.text.toString() != appId) {
            castAppInput.setText(appId)
        }
    }

    private fun buildDiagnosticsContent(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL

        addView(makeSubLabel("Detailed TV screen markers"))
        addView(
            TvScreenMarkerBar.build(
                context = context,
                onLog = { callbacks.onTvMarkerLog(it) },
                onMarkerRecorded = { state, kb -> callbacks.onTvMarkerRecorded(state, kb) }
            ),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        )

        addView(makeSubLabel("Active Wi-Fi link"))
        linkInfoText = TextView(context).apply {
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = DatumDrawables.recessedWell(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        }
        addView(linkInfoText)

        addView(makeSubLabel("Hardware video encoder"))
        encoderLabel = TextView(context).apply {
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = DatumDrawables.recessedWell(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        }
        addView(encoderLabel)

        tsCaptureBtn = makeBtn("TS 2MB disk dump: off (zero flash jitter)", DatumTokens.PLATE, DatumTokens.INK_SECONDARY) {
            callbacks.onToggleTsDiskCapture()
        }
        addView(tsCaptureBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(8) })

        addView(makeRow(
            makeBtn("Location settings", DatumTokens.PLATE, DatumTokens.CAUTION) { callbacks.onOpenLocationSettings() },
            makeBtn("Refresh link", DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.SIGNAL) { callbacks.onRefreshLink() }
        ))
        addView(
            makeBtn("Save master log", DatumTokens.PLATE, DatumTokens.PROVEN, DatumTokens.PROVEN) {
                callbacks.onSaveMasterLog()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
    }

    fun getHostText(): String = hostInput.text.toString().trim()
    fun setHostText(ip: String) { hostInput.setText(ip) }
    fun setLanStatus(text: String) { lanStatusText.text = text }
    fun updateOsWifiSummary(text: String) { osWifiSummaryText.text = text }
    fun updateLinkInfo(text: String) { linkInfoText.text = text }
    fun updateEncoderInfo(text: String) { encoderLabel.text = text }
    fun getLinkInfoText(): CharSequence = linkInfoText.text
    fun getEncoderInfoText(): CharSequence = encoderLabel.text
    fun updateWorkbenchText(text: String) { conduitWorkbenchText.text = text }

    fun refreshTsDiskCapture(enabled: Boolean) {
        tsCaptureBtn.text = if (enabled) "TS 2MB disk dump: ON (writes /Downloads)" else "TS 2MB disk dump: off (zero flash jitter)"
        tsCaptureBtn.setTextColor(if (enabled) DatumTokens.CAUTION else DatumTokens.INK_SECONDARY)
        tsCaptureBtn.background = DatumDrawables.flatPlate(
            context,
            if (enabled) DatumTokens.WELL else DatumTokens.PLATE,
            if (enabled) DatumTokens.CAUTION else DatumTokens.RULE,
            DatumTokens.RADIUS_WELL_DP
        )
    }

    fun refreshCaptureSource(source: CaptureSource) {
        val isLive = source == CaptureSource.LIVE_SCREEN
        captureSourceBtn.text = if (isLive) {
            "Capture source: Live screen (MediaProjection)"
        } else {
            "Capture source: Test pattern (diagnostic bars)"
        }
        captureSourceBtn.setTextColor(if (isLive) DatumTokens.PROVEN else DatumTokens.CAUTION)
        captureSourceBtn.background = DatumDrawables.flatPlate(
            context, DatumTokens.WELL, if (isLive) DatumTokens.PROVEN else DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP
        )
    }

    fun refreshCastButtons(active: CastStreamHandler.Mode?, pending: CastStreamHandler.Mode?) {
        for ((mode, cb) in castButtons) {
            when {
                active == mode -> {
                    cb.view.text = "${cb.label}: stop"
                    cb.view.setTextColor(DatumTokens.INK)
                    cb.view.background = DatumDrawables.flatPlate(context, DatumTokens.STOP, DatumTokens.STOP, DatumTokens.RADIUS_WELL_DP)
                }
                pending == mode -> {
                    cb.view.text = "${cb.label}: cancel"
                    cb.view.setTextColor(DatumTokens.CAUTION)
                    cb.view.background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP)
                }
                else -> {
                    cb.view.text = cb.label
                    cb.view.setTextColor(cb.accent)
                    cb.view.background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, cb.accent, DatumTokens.RADIUS_WELL_DP)
                }
            }
        }
    }

    fun refreshSinkButton(running: Boolean) {
        sinkToggleBtn.text = if (running) "Sink: on (UDP 5004, monitor)" else "Sink: off"
        sinkToggleBtn.setTextColor(if (running) DatumTokens.PROVEN else DatumTokens.INK_SECONDARY)
        sinkToggleBtn.background = DatumDrawables.flatPlate(
            context,
            if (running) DatumTokens.WELL else DatumTokens.PLATE,
            if (running) DatumTokens.PROVEN else DatumTokens.RULE,
            DatumTokens.RADIUS_WELL_DP
        )
    }

    fun refreshAirPlayConfig(useQ3232: Boolean, profile: AirPlayVideoProfile) {
        val tsLabel = if (useQ3232) "q3232" else "bootUs"
        phaseASummary.text = "Manual AirPlay: $tsLabel + 7000+7100 · ${profile.label}"
        d1Btn.text = "D1 timestamp: $tsLabel"
        d1Btn.setTextColor(if (useQ3232) DatumTokens.CAUTION else DatumTokens.INK)
        d1Btn.background = DatumDrawables.flatPlate(
            context, if (useQ3232) DatumTokens.WELL else DatumTokens.PLATE,
            if (useQ3232) DatumTokens.CAUTION else DatumTokens.RULE, DatumTokens.RADIUS_WELL_DP
        )
        val isDef = profile.id == AirPlayVideoProfile.DEFAULT_720P.id
        d8Btn.text = "D8 video: ${profile.label}"
        d8Btn.setTextColor(if (isDef) DatumTokens.INK else DatumTokens.CAUTION)
        d8Btn.background = DatumDrawables.flatPlate(
            context, if (isDef) DatumTokens.PLATE else DatumTokens.WELL,
            if (isDef) DatumTokens.RULE else DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP
        )
    }

    fun renderLanReceivers(receivers: List<LanReceiver>) {
        cachedLanReceivers = receivers
        lanListContainer.removeAllViews()
        val q = lanQuery.trim().lowercase(Locale.ROOT)
        val shown = if (q.isEmpty()) receivers else receivers.filter {
            it.name.lowercase(Locale.ROOT).contains(q) ||
                it.hostIp.lowercase(Locale.ROOT).contains(q) ||
                it.services.any { s -> s.lowercase(Locale.ROOT).contains(q) }
        }
        if (shown.isEmpty()) {
            lanListContainer.addView(TextView(context).apply {
                text = if (receivers.isEmpty()) "No LAN receivers found yet (tap Scan LAN while on Wi-Fi)." else "No matching LAN receivers."
                setTextColor(DatumTokens.INK_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
            })
            return
        }
        for (rx in shown) {
            val warnColor = when (rx.warningSeverity) {
                com.entropic.cast.probe.WarningSeverity.BLOCKED -> DatumTokens.STOP
                com.entropic.cast.probe.WarningSeverity.CAUTION -> DatumTokens.CAUTION
                com.entropic.cast.probe.WarningSeverity.NONE -> DatumTokens.RULE
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(10), context.dp(9), context.dp(10), context.dp(9))
                background = DatumDrawables.hairlineBorder(context, DatumTokens.PLATE, bottom = true)
                setOnClickListener { callbacks.onPickLanReceiver(rx) }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(context).apply {
                text = rx.name
                setTextColor(DatumTokens.INK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (rx.hasWarning) {
                titleRow.addView(
                    EntropicCastTheme.makeBadge(context, rx.warningBadge, warnColor, DatumTokens.WELL),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dp(6)
                    }
                )
            }
            textCol.addView(titleRow)
            textCol.addView(TextView(context).apply {
                val svcText = rx.services.joinToString(" · ").ifBlank { "UPnP" }
                text = "${rx.hostIp}  ·  $svcText"
                setTextColor(DatumTokens.INK_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            if (rx.hasWarning && rx.warningDetail.isNotBlank()) {
                textCol.addView(TextView(context).apply {
                    text = rx.warningDetail
                    setTextColor(warnColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                })
            }
            row.addView(textCol)
            row.addView(TextView(context).apply {
                text = if (rx.warningSeverity == com.entropic.cast.probe.WarningSeverity.BLOCKED) "Inspect" else "Probe"
                setTextColor(if (rx.hasWarning) warnColor else DatumTokens.SIGNAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                setPadding(context.dp(8), 0, 0, 0)
            })
            lanListContainer.addView(row)
        }
    }

    private fun buildCastBtn(mode: CastStreamHandler.Mode, label: String, accent: Int): TextView {
        val btn = makeBtn(label, DatumTokens.PLATE, accent, accent) { callbacks.onManualCastMode(mode) }
        castButtons[mode] = CastBtn(btn, label, accent)
        return btn
    }

    private fun makeSubLabel(title: String): TextView = TextView(context).apply {
        text = title
        setTextColor(DatumTokens.INK_MUTED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = EntropicCastTheme.FONT_MEDIUM
        setPadding(context.dp(2), 0, 0, context.dp(6))
    }

    private fun makeRow(left: View, right: View): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = context.dp(8) }
        addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(4) })
        addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = context.dp(4) })
    }

    private fun makeBtn(
        label: String,
        bg: Int,
        fg: Int,
        stroke: Int = DatumTokens.RULE,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = EntropicCastTheme.FONT_MEDIUM
        gravity = Gravity.CENTER
        setPadding(context.dp(10), context.dp(9), context.dp(10), context.dp(9))
        background = DatumDrawables.flatPlate(context, bg, stroke, DatumTokens.RADIUS_WELL_DP)
        setOnClickListener { onClick() }
    }
}
