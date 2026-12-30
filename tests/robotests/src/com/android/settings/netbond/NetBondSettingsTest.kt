/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 rajdeep-3305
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
import androidx.preference.Preference
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.settings.R
import com.android.settings.core.BasePreferenceController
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
    fun preferenceController_availabilityAndSummary_reflectState() {
        val controller = NetBondPreferenceController(context, "net_bond")
        assertThat(controller.availabilityStatus).isEqualTo(BasePreferenceController.AVAILABLE)

        val pm = shadowOf(appContext.packageManager)
        pm.setSystemFeature(PackageManager.FEATURE_TELEPHONY, false)
        pm.setSystemFeature(PackageManager.FEATURE_ETHERNET, false)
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
    fun preferenceClick_launchesNetworkBondingApp() {
        val controller = NetBondPreferenceController(context, "net_bond")
        val pref = Preference(context).apply { key = "net_bond" }
        assertThat(controller.handlePreferenceTreeClick(pref)).isTrue()

        val started = shadowOf(appContext as android.app.Application).nextStartedActivity
        assertThat(started.action)
            .isEqualTo(NetBondPreferenceController.ACTION_NETWORK_BONDING_SETTINGS)
        assertThat(started.`package`).isEqualTo(NetBondContract.PACKAGE)
    }
}
