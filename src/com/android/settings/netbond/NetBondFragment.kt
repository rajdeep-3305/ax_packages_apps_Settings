/*
 * Copyright (C) 2026 AxionOS
 * Copyright (C) 2026 Casanova.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settings.netbond

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.UserManager
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.android.settings.R
import com.android.settings.dashboard.DashboardFragment
import com.android.settings.search.BaseSearchIndexProvider
import com.android.settings.widget.SettingsMainSwitchPreference
import com.android.settingslib.search.SearchIndexable
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.netbond.client.Mode
import org.netbond.client.NetBondClient
import org.netbond.client.NetBondContract
import org.netbond.client.NetBondState
import org.netbond.client.Phase
import org.netbond.client.Stats

@SearchIndexable
class NetBondFragment : DashboardFragment() {

    private lateinit var mainSwitch: SettingsMainSwitchPreference
    private lateinit var statusPreference: Preference
    private lateinit var modePreference: ListPreference
    private lateinit var excludedAppsPreference: Preference
    private lateinit var statsGrid: NetBondStatsPreference
    private lateinit var networks: PreferenceCategory
    private lateinit var chart: NetBondChartPreference
    private val networkRows = linkedMapOf<String, Preference>()
    private var lastModeIconRes = 0
    private var lastStatusIconRes = 0
    private var consentPending = false
    private var pendingDialog = DIALOG_NONE
    private var modeDialog: AlertDialog? = null
    private var detailsDialog: AlertDialog? = null
    private var detailsUpdater: (() -> Unit)? = null

    private lateinit var client: NetBondClient
    private var state = NetBondState()

    private val vpnConsent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        // The consent activity turns bonding on itself, or explains why it could not.
        consentPending = false
        render()
    }

    override fun onAttach(context: Context) {
        client = NetBondClient(context)
        super.onAttach(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consentPending = savedInstanceState?.getBoolean(STATE_CONSENT_PENDING) ?: false
        pendingDialog = savedInstanceState?.getInt(STATE_DIALOG, DIALOG_NONE) ?: DIALOG_NONE
        if (!NetBondContract.isSupported(requireContext())) finish()
    }

    override fun getPreferenceScreenResId() = R.xml.netbond_settings

    override fun getLogTag() = TAG

    override fun getMetricsCategory() =
        com.android.settingslib.core.instrumentation.Instrumentable.METRICS_CATEGORY_UNKNOWN

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        mainSwitch = findPreference<SettingsMainSwitchPreference>("netbond_enabled")!!
        statusPreference = findPreference<Preference>("netbond_status")!!
        modePreference = findPreference<ListPreference>("netbond_mode")!!
        excludedAppsPreference = findPreference<Preference>("netbond_excluded_apps")!!
        statsGrid = findPreference<NetBondStatsPreference>("netbond_stats_grid")!!
        networks = findPreference<PreferenceCategory>("netbond_networks")!!
        chart = findPreference<NetBondChartPreference>("netbond_chart")!!
        networkRows.clear()
        lastModeIconRes = 0
        lastStatusIconRes = 0

        statusPreference.setOnPreferenceClickListener {
            showConnectionDetailsDialog()
            true
        }

        mainSwitch.setOnBeforeCheckedChangeListener { enabled ->
            // The widget also calls this when a redraw syncs a stale view to the current
            // state; only a value that differs from that state is a request from the user.
            if (enabled == (state.phase != Phase.OFF)) {
                false
            } else {
                setBondingEnabled(enabled)
                true
            }
        }

        modePreference.setOnPreferenceChangeListener { _, value ->
            if (isRestricted()) {
                false
            } else {
                val mode = Mode.fromId((value as String).toIntOrNull() ?: 0)
                state = state.copy(mode = mode)
                send { it.setMode(mode) }
                updateModeSummary(mode)
                true
            }
        }

        updateExcludedAppsSummary()

        render()
    }

    override fun onResume() {
        super.onResume()
        requireActivity().setTitle(R.string.net_bond_title)
        updateExcludedAppsSummary()
        render()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val restoreDialog = pendingDialog
        pendingDialog = DIALOG_NONE
        when (restoreDialog) {
            DIALOG_MODE -> showModePicker()
            DIALOG_DETAILS -> showConnectionDetailsDialog()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                client.states().collect {
                    state = it
                    updateExcludedAppsSummary()
                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONSENT_PENDING, consentPending)
        val openDialog = when {
            modeDialog?.isShowing == true -> DIALOG_MODE
            detailsDialog?.isShowing == true -> DIALOG_DETAILS
            else -> pendingDialog
        }
        outState.putInt(STATE_DIALOG, openDialog)
    }

    override fun onDestroyView() {
        modeDialog?.dismiss()
        modeDialog = null
        detailsDialog?.dismiss()
        detailsDialog = null
        detailsUpdater = null
        super.onDestroyView()
    }

    private fun setBondingEnabled(enabled: Boolean) {
        if (isRestricted()) return
        if (!enabled) consentPending = false
        val app = client
        lifecycleScope.launch {
            val needsConsent = withContext(Dispatchers.IO) { app.setEnabled(enabled) }
            if (needsConsent && isResumed) {
                consentPending = true
                render()
                vpnConsent.launch(
                    Intent(NetBondContract.ACTION_CONSENT).setPackage(NetBondContract.PACKAGE),
                )
            }
        }
    }

    /** Provider calls may have to start the app's process, so keep them off the main thread. */
    private fun send(request: (NetBondClient) -> Unit) {
        val app = client
        lifecycleScope.launch(Dispatchers.IO) { request(app) }
    }

    private fun isRestricted() = requireContext().getSystemService(UserManager::class.java)
        ?.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN) == true

    private fun modeIconRes(mode: Mode): Int = when (mode) {
        Mode.TURBO_BOOST -> R.drawable.ic_netbond_mode_turbo
        Mode.SMART_ADAPTIVE -> R.drawable.ic_netbond_mode_adaptive
        Mode.DATA_SAVER -> R.drawable.ic_netbond_mode_saver
        Mode.SPLIT_EVENLY -> R.drawable.ic_netbond_mode_split
    }

    private fun updateModeSummary(mode: Mode) {
        val inUse = if (state.batterySaver) Mode.DATA_SAVER else mode
        val iconRes = modeIconRes(inUse)
        if (iconRes != lastModeIconRes) {
            modePreference.setIcon(iconRes)
            lastModeIconRes = iconRes
        }
        val name = getString(modeName(inUse))
        modePreference.summary = if (state.batterySaver) {
            getString(R.string.netbond_mode_battery_saver, name)
        } else {
            name
        }
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference === modePreference) {
            showModePicker()
        } else {
            super.onDisplayPreferenceDialog(preference)
        }
    }

    private fun showModePicker() {
        if (isRestricted()) return
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        val attrs = ctx.obtainStyledAttributes(
            intArrayOf(
                android.R.attr.textColorPrimary,
                android.R.attr.textColorSecondary,
                android.R.attr.selectableItemBackground,
                android.R.attr.textAppearanceListItem,
                android.R.attr.textAppearanceListItemSecondary,
            ),
        )
        val primaryColor = attrs.getColor(0, 0)
        val secondaryColor = attrs.getColor(1, 0)
        val rowBackground = attrs.getResourceId(2, 0)
        val titleAppearance = attrs.getResourceId(3, 0)
        val summaryAppearance = attrs.getResourceId(4, 0)
        attrs.recycle()

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.netbond_mode_title)
            .setView(ScrollView(ctx).apply { addView(container) })
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        Mode.values().sortedBy { it.id }.forEach { mode ->
            val radio = RadioButton(ctx).apply {
                isChecked = mode == state.mode
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val icon = ImageView(ctx).apply {
                setImageResource(modeIconRes(mode))
                imageTintList = ColorStateList.valueOf(primaryColor)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    marginEnd = dp(16)
                    topMargin = dp(2)
                }
            }
            val text = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(TextView(ctx).apply {
                    setText(modeName(mode))
                    if (titleAppearance != 0) setTextAppearance(titleAppearance)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(primaryColor)
                })
                addView(TextView(ctx).apply {
                    setText(modeDescription(mode))
                    if (summaryAppearance != 0) setTextAppearance(summaryAppearance)
                    setTextColor(secondaryColor)
                    setLineSpacing(2f * density, 1f)
                    setPadding(0, dp(2), 0, 0)
                })
            }
            container.addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                setPadding(dp(24), dp(12), dp(16), dp(12))
                setBackgroundResource(rowBackground)
                isSelected = radio.isChecked
                stateDescription = if (radio.isChecked) {
                    getString(R.string.netbond_mode_selected)
                } else {
                    null
                }
                addView(icon)
                addView(text)
                addView(radio, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) })
                setOnClickListener {
                    val value = mode.id.toString()
                    if (modePreference.callChangeListener(value)) modePreference.value = value
                    dialog.dismiss()
                }
            })
        }

        modeDialog?.dismiss()
        modeDialog = dialog
        dialog.setOnDismissListener {
            if (modeDialog === dialog) modeDialog = null
        }
        dialog.show()
    }

    private fun modeDescription(mode: Mode): Int = when (mode) {
        Mode.TURBO_BOOST -> R.string.netbond_mode_turbo_desc
        Mode.SMART_ADAPTIVE -> R.string.netbond_mode_adaptive_desc
        Mode.DATA_SAVER -> R.string.netbond_mode_saver_desc
        Mode.SPLIT_EVENLY -> R.string.netbond_mode_split_desc
    }

    private fun updateExcludedAppsSummary() {
        val count = state.excludedApps.size
        excludedAppsPreference.summary = if (count == 0) {
            getString(R.string.netbond_excluded_apps_none)
        } else {
            resources.getQuantityString(R.plurals.netbond_excluded_apps_count, count, count)
        }
    }

    private fun linkOrder(type: String): Int = when (type) {
        Stats.TYPE_WIFI -> 0
        Stats.TYPE_CELLULAR -> 1
        Stats.TYPE_ETHERNET -> 2
        else -> 3
    }

    private fun linkIcon(type: String): Int = when (type) {
        Stats.TYPE_WIFI -> R.drawable.ic_wifi_signal_4
        Stats.TYPE_CELLULAR -> R.drawable.ic_settings_cellular
        Stats.TYPE_ETHERNET -> R.drawable.ic_settings_ethernet
        else -> R.drawable.ic_settings_netbond
    }

    private fun showConnectionDetailsDialog() {
        detailsDialog?.dismiss()

        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val ta = ctx.obtainStyledAttributes(
            intArrayOf(
                android.R.attr.textColorPrimary,
                android.R.attr.textColorSecondary,
                android.R.attr.colorControlNormal,
                android.R.attr.textAppearanceListItem,
                android.R.attr.textAppearanceListItemSecondary,
            ),
        )
        val primaryColor: Int
        val secondaryColor: Int
        val iconColor: Int
        val titleAppearance: Int
        val secondaryAppearance: Int
        try {
            primaryColor = ta.getColor(0, 0xFFFFFFFF.toInt())
            secondaryColor = ta.getColor(1, 0xFFAAAAAA.toInt())
            iconColor = ta.getColor(2, primaryColor)
            titleAppearance = ta.getResourceId(3, 0)
            secondaryAppearance = ta.getResourceId(4, 0)
        } finally {
            ta.recycle()
        }

        fun appendStyled(sb: SpannableStringBuilder, text: String, bold: Boolean, color: Int) {
            val start = sb.length
            sb.append(text)
            val end = sb.length
            sb.setSpan(ForegroundColorSpan(color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (bold) {
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        val padH = (24 * density).toInt()
        val iconSize = (24 * density).toInt()
        val iconMarginEnd = (16 * density).toInt()
        val iconTopMargin = (2 * density).toInt()
        val iconTint = ColorStateList.valueOf(iconColor)

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, (14 * density).toInt(), padH, (4 * density).toInt())
        }

        val waitingView = TextView(ctx).apply {
            if (secondaryAppearance != 0) setTextAppearance(secondaryAppearance)
            setTextColor(secondaryColor)
            setLineSpacing(2f * density, 1f)
            visibility = View.GONE
        }
        container.addView(waitingView)

        val modeIcon = ImageView(ctx).apply {
            imageTintList = iconTint
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = iconMarginEnd
                topMargin = iconTopMargin
            }
        }
        val modeTitleView = TextView(ctx).apply {
            if (titleAppearance != 0) setTextAppearance(titleAppearance)
            setTextColor(primaryColor)
        }
        val summarySubView = TextView(ctx).apply {
            if (secondaryAppearance != 0) setTextAppearance(secondaryAppearance)
            setTextColor(secondaryColor)
            setLineSpacing(2f * density, 1f)
            setPadding(0, (2 * density).toInt(), 0, 0)
            fontFeatureSettings = "tnum"
        }
        val summaryCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(modeTitleView)
            addView(summarySubView)
        }
        val summaryRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            addView(modeIcon)
            addView(summaryCol)
        }
        container.addView(summaryRow)

        val divider = View(ctx).apply {
            setBackgroundColor(
                ctx.getColor(
                    com.android.settingslib.widget.theme.R.color.settingslib_materialColorOutlineVariant,
                ),
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                maxOf(1, (1 * density).toInt()),
            ).apply {
                topMargin = (14 * density).toInt()
                bottomMargin = (14 * density).toInt()
            }
        }
        container.addView(divider)

        val linksContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(linksContainer)

        class LinkRowViews(
            val root: LinearLayout,
            val icon: ImageView,
            val title: TextView,
            val meta: TextView,
            val traffic: TextView,
            var iconRes: Int = 0,
        )

        val linkRows = linkedMapOf<String, LinkRowViews>()

        val scroll = ScrollView(ctx).apply { addView(container) }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.netbond_status_dialog_title)
            .setView(scroll)
            .setPositiveButton(R.string.netbond_status_close, null)
            .setNeutralButton(R.string.netbond_status_internet_settings) { _, _ ->
                runCatching {
                    startActivity(Intent(android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
                }.onFailure {
                    runCatching {
                        startActivity(Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS))
                    }
                }
            }
            .create()
        detailsDialog = dialog

        var lastModeIcon = 0
        val update: () -> Unit = {
            if (isAdded) {
                val stats = state.stats
                val mode = state.mode
                val phase = state.phase
                dialog.getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility =
                    if (stats.size < 2) View.VISIBLE else View.GONE

                if (stats.isEmpty()) {
                    waitingView.text = getString(
                        if (phase == Phase.OFF) R.string.netbond_status_off
                        else R.string.netbond_waiting_summary,
                    )
                    waitingView.visibility = View.VISIBLE
                    summaryRow.visibility = View.GONE
                    divider.visibility = View.GONE
                    linksContainer.visibility = View.GONE
                } else {
                    waitingView.visibility = View.GONE
                    summaryRow.visibility = View.VISIBLE
                    divider.visibility = View.VISIBLE
                    linksContainer.visibility = View.VISIBLE

                    val expectedModeIcon = modeIconRes(mode)
                    if (expectedModeIcon != lastModeIcon) {
                        modeIcon.setImageResource(expectedModeIcon)
                        lastModeIcon = expectedModeIcon
                    }

                    val modeSb = SpannableStringBuilder()
                    appendStyled(modeSb, getString(modeName(mode)), bold = true, color = primaryColor)
                    if (state.batterySaver) {
                        val bsRes = if (mode == Mode.DATA_SAVER) {
                            R.string.netbond_battery_saver_short
                        } else {
                            R.string.netbond_status_battery_saver
                        }
                        appendStyled(
                            modeSb,
                            " · ${getString(bsRes)}",
                            bold = false,
                            color = secondaryColor,
                        )
                    }
                    modeTitleView.text = modeSb

                    val down = stats.sumOf { it.rateIn }
                    val up = stats.sumOf { it.rateOut }
                    val totalSpeed = down + up
                    val totalConns = stats.sumOf { it.active }
                    val totalBytes = Stats.size(state.sessionBytes.toDouble())
                    val connsText = resources.getQuantityString(
                        R.plurals.netbond_open_connections,
                        totalConns.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        totalConns,
                    )
                    val summarySb = SpannableStringBuilder()
                    appendStyled(summarySb, connsText, bold = true, color = primaryColor)
                    appendStyled(summarySb, " · ", bold = false, color = secondaryColor)
                    val transferredText = getString(R.string.netbond_details_transferred, totalBytes)
                    val bytesStart = summarySb.length
                    appendStyled(summarySb, transferredText, bold = false, color = secondaryColor)
                    val bytesOffset = transferredText.indexOf(totalBytes)
                    if (bytesOffset >= 0) {
                        val bStart = bytesStart + bytesOffset
                        val bEnd = bStart + totalBytes.length
                        summarySb.setSpan(ForegroundColorSpan(primaryColor), bStart, bEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                        summarySb.setSpan(StyleSpan(Typeface.BOLD), bStart, bEnd, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    summarySubView.text = summarySb

                    val activeNames = stats.map { it.name }.toSet()
                    linkRows.keys.filter { it !in activeNames }.forEach { removed ->
                        linkRows.remove(removed)?.let { linksContainer.removeView(it.root) }
                    }

                    stats.forEachIndexed { index, s ->
                        val row = linkRows.getOrPut(s.name) {
                            val iconView = ImageView(ctx).apply {
                                imageTintList = iconTint
                                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                                    marginEnd = iconMarginEnd
                                    topMargin = iconTopMargin
                                }
                            }
                            val titleView = TextView(ctx).apply {
                                if (titleAppearance != 0) setTextAppearance(titleAppearance)
                            }
                            val metaView = TextView(ctx).apply {
                                if (secondaryAppearance != 0) {
                                    setTextAppearance(secondaryAppearance)
                                }
                                setTextColor(secondaryColor)
                                setPadding(0, (2 * density).toInt(), 0, 0)
                                fontFeatureSettings = "tnum"
                            }
                            val trafficView = TextView(ctx).apply {
                                if (secondaryAppearance != 0) {
                                    setTextAppearance(secondaryAppearance)
                                }
                                setPadding(0, (2 * density).toInt(), 0, 0)
                                fontFeatureSettings = "tnum"
                            }
                            val col = LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                                )
                                addView(titleView)
                                addView(metaView)
                                addView(trafficView)
                            }
                            val root = LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.TOP
                                addView(iconView)
                                addView(col)
                            }
                            linksContainer.addView(root)
                            LinkRowViews(root, iconView, titleView, metaView, trafficView)
                        }

                        row.root.setPadding(
                            0, 0, 0,
                            if (index < stats.lastIndex) (14 * density).toInt() else 0,
                        )
                        val expectedIcon = linkIcon(s.type)
                        if (expectedIcon != row.iconRes) {
                            row.icon.setImageResource(expectedIcon)
                            row.iconRes = expectedIcon
                        }

                        val statusBase = getString(when (s.status) {
                            "up" -> R.string.netbond_network_up
                            "checking" -> R.string.netbond_network_checking
                            else -> R.string.netbond_network_no_internet
                        })
                        val titleSb = SpannableStringBuilder()
                        appendStyled(titleSb, s.name, bold = true, color = primaryColor)
                        appendStyled(titleSb, " · $statusBase", bold = false, color = secondaryColor)
                        if (s.rtt > 0) {
                            appendStyled(titleSb, " · ${s.rttString}", bold = false, color = secondaryColor)
                        }
                        row.title.text = titleSb

                        val v4Up = s.state == "up"
                        val v6Up = s.state6 == "up"
                        val proto = when {
                            v4Up && v6Up -> getString(R.string.netbond_status_ipv4_ipv6)
                            v4Up -> getString(R.string.netbond_status_ipv4_only)
                            v6Up -> getString(R.string.netbond_status_ipv6_only)
                            else -> "--"
                        }
                        row.meta.text = if (totalSpeed > 0) {
                            val share = if (s.ratio > 0) {
                                s.ratio.toInt()
                            } else {
                                ((s.rateIn + s.rateOut) / totalSpeed * 100).toInt()
                            }
                            getString(R.string.netbond_details_meta, proto, share, s.active)
                        } else {
                            getString(R.string.netbond_details_meta_idle, proto, s.active)
                        }

                        val linkBytes = Stats.size(s.bytesIn.toDouble() + s.bytesOut)
                        val trafficSb = SpannableStringBuilder()
                        appendStyled(
                            trafficSb,
                            getString(
                                R.string.netbond_network_rates,
                                Stats.rate(s.rateIn),
                                Stats.rate(s.rateOut),
                            ),
                            bold = true,
                            color = primaryColor,
                        )
                        appendStyled(trafficSb, " · $linkBytes", bold = false, color = secondaryColor)
                        row.traffic.text = trafficSb
                    }
                }
            }
        }

        detailsUpdater = update
        dialog.setOnDismissListener {
            if (detailsDialog === dialog) {
                detailsDialog = null
                detailsUpdater = null
            }
        }
        dialog.show()
        update()
    }

    private fun render() {
        if (!::mainSwitch.isInitialized) return
        val phase = state.phase
        val stats = state.stats
        val orderedStats = stats.sortedWith(compareBy({ linkOrder(it.type) }, { it.name }))
        val running = phase == Phase.ON
        mainSwitch.setCheckedInternal(phase != Phase.OFF)
        mainSwitch.isEnabled = !consentPending && !isRestricted()

        modePreference.value = state.mode.id.toString()
        updateModeSummary(state.mode)
        modePreference.isEnabled = !isRestricted()
        excludedAppsPreference.isEnabled = !isRestricted()

        val down = stats.sumOf { it.rateIn }
        val up = stats.sumOf { it.rateOut }

        val statusIconRes =
            if (stats.size == 1) linkIcon(stats[0].type) else R.drawable.ic_settings_netbond
        if (statusIconRes != lastStatusIconRes) {
            statusPreference.setIcon(statusIconRes)
            lastStatusIconRes = statusIconRes
        }

        when {
            consentPending -> {
                statusPreference.title = getString(R.string.netbond_connection_status)
                statusPreference.summary = getString(R.string.netbond_status_permission)
            }
            phase == Phase.OFF -> {
                statusPreference.title = getString(R.string.netbond_connection_status)
                statusPreference.summary = getString(R.string.netbond_status_off)
            }
            phase == Phase.STARTING -> {
                statusPreference.title = getString(R.string.netbond_connection_status)
                statusPreference.summary = getString(R.string.netbond_status_starting)
            }
            stats.isEmpty() -> {
                statusPreference.title = getString(R.string.netbond_notif_waiting)
                statusPreference.summary = getString(R.string.netbond_waiting_summary)
            }
            stats.size == 1 -> {
                val s = stats[0]
                statusPreference.title = resources.getQuantityString(
                    R.plurals.netbond_status_networks, 1, 1,
                )
                val hint = getString(
                    if (s.type == Stats.TYPE_CELLULAR) R.string.netbond_status_hint_wifi
                    else R.string.netbond_status_hint_mobile,
                )
                statusPreference.summary = "${s.name} · $hint"
            }
            else -> {
                statusPreference.title = resources.getQuantityString(
                    R.plurals.netbond_status_networks, stats.size, stats.size,
                )
                statusPreference.summary = orderedStats.joinToString(" · ") { it.name }
            }
        }

        val live = running && stats.isNotEmpty()
        findPreference<PreferenceCategory>("netbond_statistics")!!.isVisible = live
        networks.isVisible = live
        chart.isVisible = live
        findPreference<PreferenceCategory>("netbond_chart_category")?.isVisible = live
        statsGrid.update(
            download = Stats.rate(down),
            upload = Stats.rate(up),
            transferred = Stats.size(state.sessionBytes.toDouble()),
        )

        val names = orderedStats.map { it.name }.toSet()
        networkRows.keys.filter { it !in names }.forEach { name ->
            networks.removePreference(networkRows.remove(name)!!)
        }
        val linkTotal = orderedStats.sumOf { it.bytesIn + it.bytesOut }
        orderedStats.forEachIndexed { index, stat ->
            val row = networkRows.getOrPut(stat.name) {
                Preference(preferenceScreen.context).apply {
                    key = "netbond_network_${stat.name}"
                    isSelectable = true
                    isPersistent = false
                    isIconSpaceReserved = true
                    setOnPreferenceClickListener {
                        showConnectionDetailsDialog()
                        true
                    }
                    networks.addPreference(this)
                }
            }
            row.order = index
            row.setIcon(linkIcon(stat.type))
            row.title = stat.name
            val rates = getString(
                R.string.netbond_network_rates,
                Stats.rate(stat.rateIn), Stats.rate(stat.rateOut),
            )
            row.summary = when {
                stat.status == "checking" -> getString(R.string.netbond_network_checking)
                stat.status != "up" -> getString(R.string.netbond_network_no_internet)
                stats.size > 1 && linkTotal > 0 -> getString(
                    R.string.netbond_network_share,
                    ((stat.bytesIn + stat.bytesOut) * 100.0 / linkTotal).roundToInt(), rates,
                )
                else -> rates
            }
        }
        chart.update(stats, state.history)
        if (detailsDialog?.isShowing == true) {
            detailsUpdater?.invoke()
        }
    }

    companion object {
        internal fun modeName(mode: Mode): Int = when (mode) {
            Mode.TURBO_BOOST -> R.string.netbond_mode_turbo_name
            Mode.SMART_ADAPTIVE -> R.string.netbond_mode_adaptive_name
            Mode.DATA_SAVER -> R.string.netbond_mode_saver_name
            Mode.SPLIT_EVENLY -> R.string.netbond_mode_split_name
        }

        internal fun mergeExcludedApps(
            existing: Set<String>,
            visiblePackages: Set<String>,
            checkedVisible: Set<String>,
        ): Set<String> = (existing - visiblePackages) + checkedVisible

        private const val TAG = "NetBondFragment"
        private const val STATE_CONSENT_PENDING = "netbond_consent_pending"
        private const val STATE_DIALOG = "netbond_dialog"
        private const val DIALOG_NONE = 0
        private const val DIALOG_MODE = 1
        private const val DIALOG_DETAILS = 2

        @JvmField
        val SEARCH_INDEX_DATA_PROVIDER: BaseSearchIndexProvider =
            object : BaseSearchIndexProvider(R.xml.netbond_settings) {
                // The entry on the Internet page is the one search result; indexing this
                // page as well would list Network Bonding two more times.
                override fun isPageSearchEnabled(context: Context): Boolean = false
            }
    }
}
