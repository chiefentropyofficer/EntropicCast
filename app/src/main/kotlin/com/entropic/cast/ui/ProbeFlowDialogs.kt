package com.entropic.cast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.entropic.cast.conduit.CandidateDeckEntry
import com.entropic.cast.conduit.CandidateStatus
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.ConduitUiSnapshot
import com.entropic.cast.conduit.PreparedLaunch
import com.entropic.cast.probe.LanReceiver
import com.entropic.cast.ui.datum.DatumDrawables
import com.entropic.cast.ui.datum.DatumTokens

/**
 * Pure ENTROPIC // DATUM Home-screen flow components:
 *  1. Multi-display LAN chooser dialog (when Run Probe finds >1 or 0 LAN displays).
 *  2. Conduit Probe inline prompt ("Solve for Display Adapter?" -> Yes / Cast sealed / Later).
 *  3. Top-3 distinct candidate adapter button deck (plus [SELF_HEAL] banner / blocker notice).
 *  4. Auto-opening Cast Feedback tab (Black screen / Loading / Casting).
 */
object ProbeFlowDialogs {

    fun showDisplayChooserDialog(
        context: Context,
        receivers: List<LanReceiver>,
        recentReceivers: List<LanReceiver> = emptyList(),
        currentManualHost: String,
        vpnActive: Boolean,
        onPickReceiver: (LanReceiver) -> Unit,
        onManualHost: (String) -> Unit,
        onOpenWifiSettings: () -> Unit
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, DatumTokens.RULE_ACTIVE, DatumTokens.RADIUS_WELL_DP)
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
        }

        val liveIps = receivers.map { it.hostIp.lowercase() }.toSet()
        val extraRecents = recentReceivers.filterNot { it.hostIp.lowercase() in liveIps }

        card.addView(TextView(context).apply {
            text = when {
                receivers.isNotEmpty() -> "Select display to probe"
                extraRecents.isNotEmpty() -> "No live reply — recent displays"
                else -> "No LAN display found"
            }
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        card.addView(TextView(context).apply {
            text = when {
                receivers.isNotEmpty() -> "${receivers.size} display(s) answered on this Wi-Fi. Tap one to run Stack Probe."
                extraRecents.isNotEmpty() && vpnActive -> "VPN active — live broadcast was silent. Tap a recent display below for a direct probe, or exclude EntropicCast from VPN."
                extraRecents.isNotEmpty() -> "No display answered broadcast. Tap a recent display on this Wi-Fi for a direct probe, or enter an IP below."
                vpnActive -> "A VPN/firewall is active and may be blocking LAN discovery. Exclude EntropicCast or enter your TV's IP (not the router IP) below."
                else -> "No TV answered SSDP/mDNS on this Wi-Fi. Enter your TV's IP or switch Wi-Fi in OS Settings."
            }
            setTextColor(if (vpnActive && receivers.isEmpty()) DatumTokens.CAUTION else DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, context.dp(4), 0, context.dp(10))
        })

        fun buildReceiverRow(rx: LanReceiver, isRecentFallback: Boolean): LinearLayout {
            val warnColor = when (rx.warningSeverity) {
                com.entropic.cast.probe.WarningSeverity.BLOCKED -> DatumTokens.STOP
                com.entropic.cast.probe.WarningSeverity.CAUTION -> DatumTokens.CAUTION
                com.entropic.cast.probe.WarningSeverity.NONE -> DatumTokens.RULE
            }
            val borderColor = when {
                rx.hasWarning -> warnColor
                isRecentFallback -> DatumTokens.CAUTION
                else -> DatumTokens.RULE
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
                background = DatumDrawables.flatPlate(
                    context,
                    DatumTokens.GROUND,
                    borderColor,
                    DatumTokens.RADIUS_WELL_DP
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(6) }
                setOnClickListener {
                    dialog.dismiss()
                    onPickReceiver(rx)
                }
            }
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(context).apply {
                text = if (isRecentFallback) "${rx.name} (Recent)" else rx.name
                setTextColor(DatumTokens.INK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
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
            col.addView(titleRow)
            col.addView(TextView(context).apply {
                val svcs = rx.services.joinToString(" · ").ifBlank { "LAN" }
                text = "${rx.hostIp}  ·  $svcs"
                setTextColor(DatumTokens.INK_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            if (rx.hasWarning && rx.warningDetail.isNotBlank()) {
                col.addView(TextView(context).apply {
                    text = rx.warningDetail
                    setTextColor(warnColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, context.dp(2), 0, 0)
                })
            }
            row.addView(col)
            row.addView(TextView(context).apply {
                text = if (rx.warningSeverity == com.entropic.cast.probe.WarningSeverity.BLOCKED) "Inspect" else "Probe"
                setTextColor(if (rx.hasWarning) warnColor else DatumTokens.SIGNAL)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = EntropicCastTheme.FONT_MEDIUM
                setPadding(context.dp(10), 0, 0, 0)
            })
            return row
        }

        if (receivers.isNotEmpty() || extraRecents.isNotEmpty()) {
            val scroll = ScrollView(context).apply {
                // R3-M19: a WRAP_CONTENT ScrollView inside a WRAP_CONTENT dialog window is
                // measured without a height constraint, so it never scrolls — with 25+
                // rows the manual-IP row and the footer buttons were pushed off-screen.
                // Bound the list to ~52% of the screen height instead.
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (context.resources.displayMetrics.heightPixels * 0.52f).toInt()
                ).apply { bottomMargin = context.dp(10) }
            }
            val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            for (rx in receivers) listCol.addView(buildReceiverRow(rx, isRecentFallback = false))
            for (rx in extraRecents) listCol.addView(buildReceiverRow(rx, isRecentFallback = true))
            scroll.addView(listCol)
            card.addView(scroll)
        }

        // Manual IP fallback row
        val manualRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(10) }
        }
        val ipEdit = EditText(context).apply {
            setText(currentManualHost)
            hint = "TV IP (e.g. 192.168.1.50)"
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
        val goIpBtn = makeFlatBtn(context, "Probe IP", DatumTokens.WELL, DatumTokens.INK, DatumTokens.RULE_ACTIVE) {
            val ip = ipEdit.text.toString().trim()
            if (ip.isNotEmpty()) {
                dialog.dismiss()
                onManualHost(ip)
            }
        }
        manualRow.addView(ipEdit)
        manualRow.addView(goIpBtn)
        card.addView(manualRow)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        footer.addView(
            makeFlatBtn(context, "Switch Wi-Fi (OS)", DatumTokens.GROUND, DatumTokens.CAUTION, DatumTokens.RULE) {
                dialog.dismiss()
                onOpenWifiSettings()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(8)
            }
        )
        footer.addView(makeFlatBtn(context, "Cancel", DatumTokens.GROUND, DatumTokens.INK_SECONDARY, DatumTokens.RULE) {
            dialog.dismiss()
        })
        card.addView(footer)

        dialog.setContentView(card)
        dialog.window?.setLayout(
            (context.resources.displayMetrics.widthPixels * 0.92f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
        return dialog
    }

    /**
     * Inline Conduit Probe prompt card asking "Solve for Display Adapter?" after a probe completes.
     */
    fun buildConduitPromptCard(
        context: Context,
        ui: ConduitUiSnapshot,
        onSolveYes: () -> Unit,
        onCastSealed: () -> Unit,
        onLater: () -> Unit
    ): LinearLayout {
        val warnColor = when (ui.warningSeverity) {
            com.entropic.cast.probe.WarningSeverity.BLOCKED -> DatumTokens.STOP
            com.entropic.cast.probe.WarningSeverity.CAUTION -> DatumTokens.CAUTION
            com.entropic.cast.probe.WarningSeverity.NONE -> DatumTokens.SIGNAL
        }
        val hasWarn = ui.warningBadge.isNotBlank()
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, if (hasWarn) warnColor else DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(context).apply {
            text = "Conduit Probe"
            setTextColor(if (hasWarn) warnColor else DatumTokens.SIGNAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (hasWarn) {
            headerRow.addView(
                EntropicCastTheme.makeBadge(context, ui.warningBadge, warnColor, DatumTokens.WELL),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = context.dp(6)
                }
            )
        }
        headerRow.addView(TextView(context).apply {
            text = ui.targetHost
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        })
        card.addView(headerRow)

        card.addView(TextView(context).apply {
            val arch = if (ui.stackArchetype.isNotBlank()) " · ${ui.stackArchetype}" else ""
            text = "${ui.label}$arch"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(0, context.dp(3), 0, context.dp(2))
        })

        if (hasWarn && ui.warningDetail.isNotBlank()) {
            card.addView(TextView(context).apply {
                text = "${ui.warningBadge}: ${ui.warningDetail}"
                setTextColor(warnColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                background = DatumDrawables.flatPlate(context, DatumTokens.WELL, warnColor, DatumTokens.RADIUS_WELL_DP)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(4); bottomMargin = context.dp(6) }
            })
        }

        card.addView(TextView(context).apply {
            text = when {
                ui.proxyIntercepted -> "VPN/proxy intercept detected on LAN traffic. Exclude EntropicCast from VPN, then probe again."
                ui.blockedByDrmWall -> "Closed encryption/DRM detected. Tap 'Yes, solve' to inspect eliminated protocols or pick another display."
                ui.hasSealedPrimary -> "Solve for Display Adapter? (Sealed primary available: ${ui.sealedSummary})"
                else -> "Solve for Display Adapter? ConduitCube will thread 8 orthogonal slots and rank the 3 strongest distinct adapters."
            }
            setTextColor(if (ui.proxyIntercepted || ui.blockedByDrmWall) warnColor else DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, 0, 0, context.dp(10))
        })

        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            makeFlatBtn(context, "Yes, solve", DatumTokens.SIGNAL, DatumTokens.INK, DatumTokens.SIGNAL) { onSolveYes() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = context.dp(6) }
        )
        if (ui.hasSealedPrimary) {
            btnRow.addView(
                makeFlatBtn(context, "Cast sealed", DatumTokens.WELL, DatumTokens.PROVEN, DatumTokens.PROVEN) { onCastSealed() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
            )
        }
        btnRow.addView(
            makeFlatBtn(context, "Later", DatumTokens.GROUND, DatumTokens.INK_SECONDARY, DatumTokens.RULE) { onLater() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        card.addView(btnRow)
        return card
    }

    /**
     * Inline Top-3 Candidate Adapter Button Deck (plus optional warning sign, self-heal banner, or blocker card).
     */
    fun buildCandidateDeckCard(
        context: Context,
        ui: ConduitUiSnapshot,
        activeLaunchIndex: Int,
        onPickCandidate: (Int) -> Unit,
        onReProbe: () -> Unit,
        onOpenSettings: () -> Unit
    ): LinearLayout {
        val warnColor = when (ui.warningSeverity) {
            com.entropic.cast.probe.WarningSeverity.BLOCKED -> DatumTokens.STOP
            com.entropic.cast.probe.WarningSeverity.CAUTION -> DatumTokens.CAUTION
            com.entropic.cast.probe.WarningSeverity.NONE -> DatumTokens.RULE_ACTIVE
        }
        val hasWarn = ui.warningBadge.isNotBlank()
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, if (hasWarn) warnColor else DatumTokens.RULE_ACTIVE, DatumTokens.RADIUS_WELL_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(6) }
        }
        headerRow.addView(TextView(context).apply {
            val titlePrefix = when {
                ui.healPassCount > 0 -> "Repaired Display Adapters (Pass ${ui.healPassCount})"
                ui.blueprintMatched -> "Display Adapters (Blueprint)"
                else -> "Display Adapter Candidates"
            }
            text = "$titlePrefix · ${ui.label}"
            setTextColor(if (ui.healPassCount > 0) DatumTokens.CAUTION else DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (hasWarn) {
            headerRow.addView(
                EntropicCastTheme.makeBadge(context, ui.warningBadge, warnColor, DatumTokens.WELL),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(6)
                }
            )
        } else if (ui.stackArchetype.isNotBlank()) {
            headerRow.addView(TextView(context).apply {
                text = ui.stackArchetype
                setTextColor(DatumTokens.INK_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setPadding(context.dp(6), 0, 0, 0)
            })
        }
        card.addView(headerRow)

        if (hasWarn && ui.warningDetail.isNotBlank()) {
            card.addView(TextView(context).apply {
                text = "${ui.warningBadge} — ${ui.warningDetail}"
                setTextColor(warnColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                background = DatumDrawables.flatPlate(context, DatumTokens.WELL, warnColor, DatumTokens.RADIUS_WELL_DP)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
            })
        }

        if (ui.degraded) {
            card.addView(TextView(context).apply {
                text = "\u26A0 Degraded: ${ui.degradedDetail}"
                setTextColor(DatumTokens.CAUTION)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
            })
        }

        if (ui.lastHealSummary.isNotBlank()) {
            card.addView(TextView(context).apply {
                text = "[SELF_HEAL] ${ui.lastHealSummary}"
                setTextColor(DatumTokens.CAUTION)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.RADIUS_WELL_DP)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
            })
        }

        if (ui.deck.isEmpty()) {
            card.addView(TextView(context).apply {
                text = ui.blockerReason.ifBlank { "No viable casting adapters found for this receiver." }
                setTextColor(DatumTokens.STOP)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, context.dp(2), 0, context.dp(8))
            })
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(
                makeFlatBtn(context, "Re-probe", DatumTokens.GROUND, DatumTokens.SIGNAL, DatumTokens.SIGNAL) { onReProbe() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(6) }
            )
            row.addView(
                makeFlatBtn(context, "Settings", DatumTokens.GROUND, DatumTokens.INK_SECONDARY, DatumTokens.RULE) { onOpenSettings() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            card.addView(row)
            return card
        }

        for (entry in ui.deck) {
            card.addView(buildCandidateButton(context, entry, entry.index == activeLaunchIndex) {
                onPickCandidate(entry.index)
            })
        }

        if (ui.blockerReason.isNotBlank()) {
            card.addView(TextView(context).apply {
                text = ui.blockerReason
                setTextColor(DatumTokens.STOP)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, context.dp(4), 0, 0)
            })
        }

        return card
    }

    private fun buildCandidateButton(
        context: Context,
        entry: CandidateDeckEntry,
        isActive: Boolean,
        onClick: () -> Unit
    ): LinearLayout {
        val (borderColor, badgeColor) = when {
            isActive || entry.status == CandidateStatus.CASTING -> DatumTokens.SIGNAL to DatumTokens.SIGNAL
            entry.status == CandidateStatus.SEALED -> DatumTokens.PROVEN to DatumTokens.PROVEN
            entry.status == CandidateStatus.HEALED -> DatumTokens.CAUTION to DatumTokens.CAUTION
            entry.status == CandidateStatus.FAILED_BLACK || entry.status == CandidateStatus.FAILED_OTHER -> DatumTokens.STOP to DatumTokens.STOP
            entry.status == CandidateStatus.FAILED_LOADING -> DatumTokens.CAUTION to DatumTokens.CAUTION
            else -> DatumTokens.RULE_ACTIVE to DatumTokens.INK_SECONDARY
        }
        val bgColor = if (isActive) DatumTokens.WELL else DatumTokens.GROUND

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(10), context.dp(9), context.dp(10), context.dp(9))
            background = DatumDrawables.flatPlate(context, bgColor, borderColor, DatumTokens.RADIUS_WELL_DP)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(6) }
            setOnClickListener { onClick() }
        }

        row.addView(TextView(context).apply {
            text = "#${entry.index + 1}"
            setTextColor(if (isActive) DatumTokens.SIGNAL else DatumTokens.INK_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, context.dp(10), 0)
        })

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(context).apply {
            text = entry.adapter.displayTitle()
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        textCol.addView(TextView(context).apply {
            val sub = if (entry.lastDiagnosis.isNotBlank() &&
                (entry.status == CandidateStatus.FAILED_BLACK || entry.status == CandidateStatus.FAILED_LOADING || entry.status == CandidateStatus.FAILED_OTHER)
            ) {
                entry.lastDiagnosis
            } else {
                "${entry.adapter.displaySubtitle()} · ${entry.ir.video.width}x${entry.ir.video.height}"
            }
            text = sub
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        row.addView(textCol)

        row.addView(
            EntropicCastTheme.makeBadge(context, entry.status.badge, badgeColor, DatumTokens.WELL),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(8)
            }
        )
        return row
    }

    /**
     * Auto-appearing Cast Feedback tab docked cleanly while casting a candidate.
     * Lets the user answer Black screen / Loading / Casting in one tap while watching the live log.
     */
    fun buildFeedbackTabCard(
        context: Context,
        launch: PreparedLaunch,
        browserQrUrl: String? = null,
        onBlackScreen: () -> Unit,
        onLoading: () -> Unit,
        onCasting: () -> Unit,
        onStop: () -> Unit
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = DatumDrawables.flatPlate(context, DatumTokens.PLATE, DatumTokens.SIGNAL, DatumTokens.RADIUS_WELL_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = context.dp(4) }
        }
        topRow.addView(TextView(context).apply {
            text = "What is on the TV?"
            setTextColor(DatumTokens.INK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(context).apply {
            text = "Stop"
            setTextColor(DatumTokens.STOP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
            setPadding(context.dp(8), context.dp(2), context.dp(2), context.dp(2))
            setOnClickListener { onStop() }
        })
        card.addView(topRow)

        card.addView(TextView(context).apply {
            val src = if (launch.ir.video.captureSource == CaptureSource.LIVE_SCREEN) "Live screen" else "Test pattern"
            text = "${if (launch.deckIndex >= 0) "#${launch.deckIndex + 1}" else "#W"} ${launch.adapter.displayTitle()} · $src · ir=${launch.ir.irHash}"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, 0, context.dp(6))
        })

        val hintText = when (launch.ir.talk.protocol) {
            com.entropic.cast.conduit.TalkProtocol.GOOGLE_CAST_STREAMING ->
                "Negotiating stock OpenScreen Cast Streaming (0F5096E8) -> hardware H.264 AES-CTR RTP (~120ms)..."
            com.entropic.cast.conduit.TalkProtocol.TIZEN_BROWSER_MSE -> when {
                launch.ir.talk.tizenAuthToken.isBlank() ->
                    "First time: press 'Allow' on your Samsung TV remote to open Browser Mirror."
                launch.ir.pack.container == com.entropic.cast.conduit.PackContainer.DIRECT_FRAME_WS ->
                    "Opening Samsung TV Browser for ~60-120 ms EntropicDirect HD mirroring (WebP + crisp settle)..."
                launch.ir.pack.container == com.entropic.cast.conduit.PackContainer.MJPEG_LIVE ->
                    "Opening Samsung TV Browser in zero-JS MJPEG compatibility mode..."
                else ->
                    "Opening Samsung TV Browser for hardened MSE mirroring..."
            }
            com.entropic.cast.conduit.TalkProtocol.GOOGLE_CAST_V2 -> when (launch.ir.pack.container) {
                com.entropic.cast.conduit.PackContainer.DIRECT_FRAME_WS ->
                    "Launching Cast Web Receiver (${launch.ir.talk.castAppId}) -> EntropicDirect HD zero-lag canvas..."
                com.entropic.cast.conduit.PackContainer.FMP4_HTTP_LIVE ->
                    "Launching Google Default Media Receiver (CC1AD845) -> CORS live fMP4 (/live.mp4)..."
                else ->
                    "Launching Google Default Media Receiver (CC1AD845) over TLS :8009 (CORS live HLS)..."
            }
            com.entropic.cast.conduit.TalkProtocol.LG_WEBOS_SSAP ->
                if (launch.ir.talk.webOsClientKey.isBlank()) {
                    "First time: press 'Accept' on your LG TV prompt to launch webOS Browser Mirror..."
                } else {
                    "Launching LG webOS Browser -> ${launch.ir.pack.container.name}..."
                }
            com.entropic.cast.conduit.TalkProtocol.HISENSE_VIDAA_MQTT ->
                "Sending Hisense VIDAA MQTT launchapp -> ${launch.ir.pack.container.name}..."
            com.entropic.cast.conduit.TalkProtocol.ROKU_ECP ->
                "Launching Roku ECP channel ${launch.ir.talk.rokuChannelId} -> Live HLS stream..."
            com.entropic.cast.conduit.TalkProtocol.AIRPLAY_DYNAMIC ->
                "Negotiating open-crypto AirPlay on :${launch.ir.talk.rtspPort} (Curve25519 / HAP)..."
            com.entropic.cast.conduit.TalkProtocol.UPNP_AVTRANSPORT ->
                if (launch.ir.pack.container == com.entropic.cast.conduit.PackContainer.RTSP_RTP_H264) {
                    "Starting local RTSP/RTP H.264 server (:8554) and pushing rtsp:// to DLNA renderer (~200ms)..."
                } else null
            com.entropic.cast.conduit.TalkProtocol.UNIVERSAL_BROWSER_QR ->
                "Type this short URL in your TV, Fire Stick Silk, or PC browser:"
            com.entropic.cast.conduit.TalkProtocol.MIRACAST_OS_HANDOFF ->
                "Select your TV in Android's Wireless Display (Miracast) picker."
            else -> null
        }

        if (!hintText.isNullOrBlank()) {
            card.addView(TextView(context).apply {
                text = hintText
                setTextColor(DatumTokens.CAUTION)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, 0, 0, context.dp(6))
            })
        }

        if (!browserQrUrl.isNullOrBlank()) {
            val shortUrl = if (browserQrUrl.endsWith("/direct")) {
                "${browserQrUrl.removeSuffix("/direct")}/d"
            } else {
                browserQrUrl
            }
            val urlBox = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
                background = DatumDrawables.recessedWell(context)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
            }
            val urlCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            urlCol.addView(TextView(context).apply {
                text = shortUrl
                setTextColor(DatumTokens.PROVEN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextIsSelectable(true)
            })
            val schemeEnd = shortUrl.indexOf("://").let { if (it >= 0) it + 3 else 0 }
            val mjpegBase = if (shortUrl.indexOf('/', schemeEnd) >= 0) shortUrl.substringBeforeLast('/') else shortUrl.trimEnd('/')
            val mjpegUrl = "$mjpegBase/live.mjpeg"
            urlCol.addView(TextView(context).apply {
                text = "Zero-JS fallback: $mjpegUrl"
                setTextColor(DatumTokens.INK_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setPadding(0, context.dp(3), 0, 0)
            })
            urlBox.addView(urlCol)
            urlBox.addView(
                makeFlatBtn(context, "Copy", DatumTokens.WELL, DatumTokens.PROVEN, DatumTokens.PROVEN) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("EntropicCast URL", shortUrl))
                    android.widget.Toast.makeText(context, "Copied $shortUrl", android.widget.Toast.LENGTH_SHORT).show()
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dp(8)
                }
            )
            card.addView(urlBox)
        }

        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            makeFlatBtn(context, "Black screen", DatumTokens.WELL, DatumTokens.STOP, DatumTokens.STOP) { onBlackScreen() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(5) }
        )
        btnRow.addView(
            makeFlatBtn(context, "Loading", DatumTokens.WELL, DatumTokens.CAUTION, DatumTokens.CAUTION) { onLoading() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(5) }
        )
        btnRow.addView(
            makeFlatBtn(context, "Casting", DatumTokens.WELL, DatumTokens.PROVEN, DatumTokens.PROVEN) { onCasting() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(btnRow)
        return card
    }

    /** Shown once the user confirms "Casting" so they can keep casting cleanly or stop/switch anytime. */
    fun buildSealedActiveCard(
        context: Context,
        launch: PreparedLaunch,
        onShowCandidates: () -> Unit,
        onStop: () -> Unit
    ): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = DatumDrawables.flatPlate(context, DatumTokens.WELL, DatumTokens.PROVEN, DatumTokens.RADIUS_WELL_DP)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(context).apply {
            text = "Casting · ${launch.adapter.displayTitle()}"
            setTextColor(DatumTokens.PROVEN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = EntropicCastTheme.FONT_MEDIUM
        })
        col.addView(TextView(context).apply {
            text = "Sealed as primary adapter for this display"
            setTextColor(DatumTokens.INK_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        })
        card.addView(col)
        card.addView(
            makeFlatBtn(context, "Adapters", DatumTokens.PLATE, DatumTokens.INK_SECONDARY, DatumTokens.RULE) { onShowCandidates() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dp(6)
            }
        )
        card.addView(
            makeFlatBtn(context, "Stop", DatumTokens.PLATE, DatumTokens.STOP, DatumTokens.STOP) { onStop() }
        )
        return card
    }

    private fun makeFlatBtn(
        context: Context,
        label: String,
        bg: Int,
        fg: Int,
        stroke: Int,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = EntropicCastTheme.FONT_MEDIUM
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(context.dp(10), context.dp(9), context.dp(10), context.dp(9))
        background = DatumDrawables.flatPlate(context, bg, stroke, DatumTokens.RADIUS_WELL_DP)
        setOnClickListener { onClick() }
    }
}
