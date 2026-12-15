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
import android.content.pm.ResolveInfo
import android.os.Bundle
import android.os.UserManager
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.SearchView
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.android.settings.R
import com.android.settings.SettingsPreferenceFragment
import com.android.settingslib.core.instrumentation.Instrumentable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.netbond.client.NetBondClient
import org.netbond.client.NetBondContract

class NetBondAppsFragment : SettingsPreferenceFragment(), SearchView.OnQueryTextListener {

    private class App(val pkg: String, val label: String, val resolveInfo: ResolveInfo)

    private lateinit var client: NetBondClient
    private var excluded = emptySet<String>()
    private var listed = emptySet<String>()
    private var chosen: MutableSet<String>? = null
    private var restored: Set<String>? = null
    private var query = ""
    private var searchExpanded = false
    private var searchItem: MenuItem? = null
    private var searchView: SearchView? = null

    override fun onAttach(context: Context) {
        client = NetBondClient(context)
        super.onAttach(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restored = savedInstanceState?.getStringArray(STATE_CHOSEN)?.toSet()
        query = savedInstanceState?.getString(STATE_QUERY).orEmpty()
        searchExpanded = savedInstanceState?.getBoolean(STATE_SEARCH_EXPANDED) == true
        setHasOptionsMenu(true)
        if (!NetBondContract.isSupported(requireContext())) finish()
    }

    override fun getPreferenceScreenResId() = R.xml.netbond_apps

    override fun getMetricsCategory() = Instrumentable.METRICS_CATEGORY_UNKNOWN

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setLoading(true, false)
        val appContext = requireContext().applicationContext
        val app = client
        viewLifecycleOwner.lifecycleScope.launch {
            val (current, apps) = withContext(Dispatchers.IO) {
                app.state().excludedApps to loadLaunchableApps(appContext)
            }
            excluded = current
            val rows = show(apps)
            setLoading(false, false)
            val pm = appContext.packageManager
            for (batch in rows.chunked(12)) {
                val icons = withContext(Dispatchers.IO) {
                    batch.map { (entry, pref) -> pref to entry.resolveInfo.loadIcon(pm) }
                }
                for ((pref, icon) in icons) {
                    pref.icon = icon
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        chosen?.let { outState.putStringArray(STATE_CHOSEN, it.toTypedArray()) }
        outState.putString(STATE_QUERY, query)
        outState.putBoolean(
            STATE_SEARCH_EXPANDED,
            searchItem?.isActionViewExpanded == true ||
                (searchView?.let { !it.isIconified } ?: searchExpanded),
        )
    }

    override fun onStop() {
        if (activity?.isChangingConfigurations != true) {
            chosen?.let { checked ->
                val updated = NetBondFragment.mergeExcludedApps(excluded, listed, checked)
                if (updated != excluded) {
                    excluded = updated
                    val app = client
                    // Not the fragment's scope: that is cancelled while the page closes.
                    CoroutineScope(Dispatchers.IO).launch { app.setExcludedApps(updated) }
                }
            }
        }
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)
        inflater.inflate(R.menu.netbond_apps_search, menu)
        val item = menu.findItem(R.id.netbond_apps_search)
        searchItem = item
        val search = item.actionView as SearchView
        searchView = search
        search.queryHint = getText(R.string.search_settings)
        search.maxWidth = Int.MAX_VALUE
        val savedQuery = query
        if (searchExpanded || savedQuery.isNotEmpty()) {
            item.expandActionView()
            search.isIconified = false
            search.setQuery(savedQuery, false)
        }
        search.setOnQueryTextListener(this)
    }

    override fun onQueryTextSubmit(text: String?) = true

    override fun onQueryTextChange(text: String?): Boolean {
        query = text.orEmpty()
        filter()
        return true
    }

    private fun show(apps: List<App>): List<Pair<App, SwitchPreferenceCompat>> {
        val list = findPreference<PreferenceCategory>(KEY_LIST) ?: return emptyList()
        list.removeAll()
        listed = apps.mapTo(HashSet()) { it.pkg }
        val checked = (restored ?: excluded).filterTo(HashSet()) { it in listed }
        chosen = checked
        val restricted = requireContext().getSystemService(UserManager::class.java)
            ?.hasUserRestriction(UserManager.DISALLOW_CONFIG_VPN) == true
        val rows = apps.sortedWith(
            compareByDescending<App> { it.pkg in checked }.thenBy { it.label.lowercase() }
        ).mapIndexed { index, entry ->
            val pref = SwitchPreferenceCompat(list.context).apply {
                key = "netbond_app_${entry.pkg}"
                isPersistent = false
                isIconSpaceReserved = true
                order = index
                title = entry.label
                isChecked = entry.pkg in checked
                isEnabled = !restricted
                setOnPreferenceChangeListener { _, value ->
                    if (value as Boolean) checked.add(entry.pkg) else checked.remove(entry.pkg)
                    true
                }
            }
            list.addPreference(pref)
            entry to pref
        }
        filter()
        return rows
    }

    private fun filter() {
        val list = findPreference<PreferenceCategory>(KEY_LIST) ?: return
        for (i in 0 until list.preferenceCount) {
            val row = list.getPreference(i)
            row.isVisible = row.title?.toString()?.contains(query, ignoreCase = true) == true
        }
    }

    private fun loadLaunchableApps(appContext: Context): List<App> {
        val pm = appContext.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != appContext.packageName }
            .filter { it.activityInfo.packageName != NetBondContract.PACKAGE }
            .map { App(it.activityInfo.packageName, it.loadLabel(pm).toString(), it) }
    }

    private companion object {
        const val KEY_LIST = "netbond_apps_list"
        const val STATE_CHOSEN = "netbond_apps_chosen"
        const val STATE_QUERY = "netbond_apps_query"
        const val STATE_SEARCH_EXPANDED = "netbond_apps_search_expanded"
    }
}
