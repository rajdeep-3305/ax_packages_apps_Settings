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
import android.os.UserManager
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import com.android.settings.R
import com.android.settings.core.BasePreferenceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.netbond.client.NetBondClient
import org.netbond.client.NetBondContract
import org.netbond.client.NetBondState
import org.netbond.client.Phase

class NetBondPreferenceController(context: Context, key: String) :
    BasePreferenceController(context, key), DefaultLifecycleObserver {

    private var preference: Preference? = null
    private var scope: CoroutineScope? = null
    internal var state = NetBondState()

    override fun getAvailabilityStatus(): Int {
        if (!NetBondContract.isSupported(mContext)) return UNSUPPORTED_ON_DEVICE
        val um = mContext.getSystemService(UserManager::class.java)
        if (um?.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN) == true) {
            return DISABLED_FOR_USER
        }
        return AVAILABLE
    }

    override fun displayPreference(screen: PreferenceScreen) {
        super.displayPreference(screen)
        preference = screen.findPreference(preferenceKey)
    }

    override fun onStart(owner: LifecycleOwner) {
        scope?.cancel()
        if (availabilityStatus != AVAILABLE) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            it.launch {
                NetBondClient(mContext).states().collect { latest ->
                    state = latest
                    preference?.let(::refreshSummary)
                }
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        scope?.cancel()
        scope = null
    }

    override fun getSummary(): CharSequence = when (state.phase) {
        Phase.OFF -> mContext.getString(R.string.netbond_status_off)
        Phase.STARTING -> mContext.getString(R.string.netbond_status_starting)
        Phase.ON -> {
            val count = state.stats.size
            if (count == 0) {
                mContext.getString(R.string.netbond_notif_waiting)
            } else {
                val modeTitle = mContext.getString(NetBondFragment.modeName(state.effectiveMode))
                val status = if (count >= 2) {
                    mContext.resources.getQuantityString(
                        R.plurals.netbond_status_networks, count, count,
                    )
                } else {
                    mContext.getString(R.string.netbond_status_on)
                }
                "$status · $modeTitle"
            }
        }
    }
}
