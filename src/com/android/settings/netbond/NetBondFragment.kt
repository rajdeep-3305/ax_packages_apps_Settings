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
import android.content.Intent
import android.os.Bundle
import android.os.UserManager
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.android.settings.R
import com.android.settings.dashboard.DashboardFragment
import com.android.settings.search.BaseSearchIndexProvider
import com.android.settings.widget.SettingsMainSwitchPreference
import com.android.settingslib.search.SearchIndexable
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
    private var lastStatusIconRes = 0
    private var consentPending = false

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
        lastStatusIconRes = 0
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

        render()
    }

    override fun onResume() {
        super.onResume()
        requireActivity().setTitle(R.string.net_bond_title)
        render()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                client.states().collect {
                    state = it
                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CONSENT_PENDING, consentPending)
    }

    override fun onDestroyView() {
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

    private fun linkIcon(type: String): Int = when (type) {
        Stats.TYPE_WIFI -> R.drawable.ic_wifi_signal_4
        Stats.TYPE_CELLULAR -> R.drawable.ic_settings_cellular
        Stats.TYPE_ETHERNET -> R.drawable.ic_settings_ethernet
        else -> R.drawable.ic_settings_netbond
    }

    private fun render() {
        if (!::mainSwitch.isInitialized) return
        val phase = state.phase
        val stats = state.stats
        val running = phase == Phase.ON
        mainSwitch.setCheckedInternal(phase != Phase.OFF)
        mainSwitch.isEnabled = !consentPending && !isRestricted()


        findPreference<PreferenceCategory>("netbond_status_category")?.isVisible =
            consentPending || (phase != Phase.OFF && !(running && stats.size >= 2))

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
        }

    }

    companion object {
        internal fun modeName(mode: Mode): Int = when (mode) {
            Mode.TURBO_BOOST -> R.string.netbond_mode_turbo_name
            Mode.SMART_ADAPTIVE -> R.string.netbond_mode_adaptive_name
            Mode.DATA_SAVER -> R.string.netbond_mode_saver_name
            Mode.SPLIT_EVENLY -> R.string.netbond_mode_split_name
        }

        private const val TAG = "NetBondFragment"
        private const val STATE_CONSENT_PENDING = "netbond_consent_pending"

        @JvmField
        val SEARCH_INDEX_DATA_PROVIDER: BaseSearchIndexProvider =
            object : BaseSearchIndexProvider(R.xml.netbond_settings) {
                // The entry on the Internet page is the one search result; indexing this
                // page as well would list Network Bonding two more times.
                override fun isPageSearchEnabled(context: Context): Boolean = false
            }
    }
}
