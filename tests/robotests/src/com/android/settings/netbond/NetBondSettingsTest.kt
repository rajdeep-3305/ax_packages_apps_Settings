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
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.os.UserManager
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.widget.TextView
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceViewHolder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.settings.R
import com.android.settings.core.BasePreferenceController
import com.android.settings.widget.SettingsMainSwitchPreference
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.netbond.client.Mode
import org.netbond.client.NetBondContract
import org.netbond.client.NetBondState
import org.netbond.client.Phase
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class NetBondSettingsTest {
    private lateinit var appContext: Context
    private lateinit var context: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        context = ContextThemeWrapper(appContext, R.style.Theme_SubSettings)
        val pm = shadowOf(appContext.packageManager)
        pm.setSystemFeature(PackageManager.FEATURE_WIFI, true)
        pm.setSystemFeature(PackageManager.FEATURE_TELEPHONY, true)
        pm.addOrUpdateProvider(ProviderInfo().apply {
            authority = NetBondContract.AUTHORITY
            name = "org.netbond.android.BondProvider"
            packageName = NetBondContract.PACKAGE
        })
    }

    @Test
    fun screen_usesNativeNonPersistentControls() {
        val manager = PreferenceManager(context)
        val screen = manager.inflateFromResource(context, R.xml.netbond_settings, null)
        val main = screen.findPreference<Preference>("netbond_enabled")
        val split = screen.findPreference<Preference>("netbond_even_split")
        val mode = screen.findPreference<Preference>("netbond_mode")
        val excludedApps = screen.findPreference<Preference>("netbond_excluded_apps")
        assertThat(screen.title.toString()).isEqualTo(context.getString(R.string.net_bond_title))
        assertThat(main).isInstanceOf(SettingsMainSwitchPreference::class.java)
        assertThat(main!!.isPersistent).isFalse()
        assertThat(split).isNull()
        assertThat(mode).isInstanceOf(ListPreference::class.java)
        assertThat(mode!!.isPersistent).isFalse()
        assertThat(excludedApps).isNotNull()
        assertThat(excludedApps!!.isPersistent).isFalse()
        assertThat(screen.findPreference<Preference>("netbond_chart"))
            .isInstanceOf(NetBondChartPreference::class.java)
    }

    @Test
    fun bondingPage_addsNoSearchResultsOfItsOwn() {
        val keys = NetBondFragment.SEARCH_INDEX_DATA_PROVIDER.getNonIndexableKeys(context)
        assertThat(keys).containsAtLeast("netbond_enabled", "netbond_mode")
    }

    @Test
    fun emptyChart_keepsWaitingLegendVisible() {
        val preference = NetBondChartPreference(context)
        val view = LayoutInflater.from(context).inflate(R.layout.netbond_chart_preference, null)
        preference.onBindViewHolder(PreferenceViewHolder.createInstanceForTests(view))
        val legend = view.findViewById<TextView>(android.R.id.summary)
        assertThat(legend.visibility).isEqualTo(android.view.View.VISIBLE)
        assertThat(legend.text.toString())
            .isEqualTo(context.getString(R.string.netbond_notif_waiting))
    }

    @Test
    fun preferenceController_availabilityAndSummary_reflectState() {
        val controller = NetBondPreferenceController(context, "net_bond")
        assertThat(controller.availabilityStatus).isEqualTo(BasePreferenceController.AVAILABLE)

        val pm = shadowOf(appContext.packageManager)
        pm.setSystemFeature(PackageManager.FEATURE_TELEPHONY, false)
        assertThat(controller.availabilityStatus)
            .isEqualTo(BasePreferenceController.UNSUPPORTED_ON_DEVICE)
        pm.setSystemFeature(PackageManager.FEATURE_TELEPHONY, true)

        val um = shadowOf(appContext.getSystemService(UserManager::class.java))
        val user = android.os.Process.myUserHandle()
        um.setUserRestriction(user, UserManager.DISALLOW_CONFIG_VPN, true)
        assertThat(controller.availabilityStatus)
            .isEqualTo(BasePreferenceController.DISABLED_FOR_USER)
        um.setUserRestriction(user, UserManager.DISALLOW_CONFIG_VPN, false)

        assertThat(controller.summary.toString())
            .isEqualTo(context.getString(R.string.netbond_status_off))
        controller.state = NetBondState(phase = Phase.STARTING)
        assertThat(controller.summary.toString())
            .isEqualTo(context.getString(R.string.netbond_status_starting))
        controller.state = NetBondState(
            phase = Phase.ON,
            mode = Mode.SMART_ADAPTIVE,
            statsJson = """[{"name":"Wi-Fi","present":true},{"name":"Mobile data","present":true}]""",
        )
        assertThat(controller.summary.toString())
            .contains(context.getString(R.string.netbond_mode_adaptive_name))
        assertThat(controller.summary.toString()).contains("2")
        controller.state = controller.state.copy(batterySaver = true)
        assertThat(controller.summary.toString())
            .contains(context.getString(R.string.netbond_mode_saver_name))
    }

    @Test
    fun mergeExcludedApps_preservesHiddenExclusions() {
        val existing = setOf("com.bank.hidden", "com.video.app", "com.game.app")
        val visible = setOf("com.video.app", "com.game.app", "com.music.app")
        val checkedVisible = setOf("com.video.app", "com.music.app")

        val merged = NetBondFragment.mergeExcludedApps(existing, visible, checkedVisible)
        assertThat(merged).containsExactly("com.bank.hidden", "com.video.app", "com.music.app")
    }
}
