/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.ui

import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.safetynet.SafetyNetDatabase
import org.microg.gms.vending.PlayIntegrityData
import org.microg.gms.vending.VendingPreferences
import java.util.concurrent.TimeUnit

class SafetyNetAllAppsFragment : PreferenceFragmentCompat() {
    private var shownApps: List<String>? = null
    private lateinit var database: SafetyNetDatabase
    private lateinit var apps: PreferenceCategory
    private lateinit var appsNone: Preference
    private lateinit var progress: Preference

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        database = SafetyNetDatabase(requireContext())
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // Opens once its list is in: it used to open on a progress bar, with the list fading in
        // once the page had settled. A slow read still lets it open in time, on the progress bar,
        // and the list then takes its place at once, without its rows fading in.
        listView.itemAnimator = null
        postponeEnterTransition(MAX_ENTER_DELAY_MS, TimeUnit.MILLISECONDS)
        updateContent()
    }

    override fun onResume() {
        super.onResume()
        updateContent()
    }

    override fun onPause() {
        super.onPause()
        database.close()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_safetynet_all_apps)
        apps = preferenceScreen.findPreference("prefcat_safetynet_apps_all") ?: apps
        appsNone = preferenceScreen.findPreference("pref_safetynet_apps_all_none") ?: appsNone
        progress = preferenceScreen.findPreference("pref_safetynet_apps_all_progress") ?: progress
    }

    private fun updateContent() {
        val context = requireContext()
        // Not held to the resumed state: a page whose entrance waits for its list is not resumed
        viewLifecycleOwner.lifecycleScope.launch {
            val playIntegrityData = VendingPreferences.getPlayIntegrityAppList(context)
            val apps = withContext(Dispatchers.IO) {
                val playPairs = PlayIntegrityData.loadDataSet(playIntegrityData).map { it.packageName to it.lastTime }
                val res = (database.recentApps + playPairs).map { app ->
                    val pref = AppIconPreference(context)
                    pref.packageName = app.first
                    pref.summary = when {
                        app.second > 0 -> getString(R.string.safetynet_last_run_at, DateUtils.getRelativeTimeSpanString(app.second))
                        else -> null
                    }
                    pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
                        findNavController().navigate(
                            requireContext(), R.id.openSafetyNetAppDetailsFromAll, bundleOf(
                                "package" to app.first
                            )
                        )
                        true
                    }
                    pref.key = "pref_safetynet_app_" + app.first
                    pref
                }.sortedBy {
                    it.title.toString().lowercase()
                }
                database.close()
                res
            }
            // Rebuilt only when it changed: rebuilt the same, the list still faded its rows out and in
            val shown = apps.map { "${it.key} ${it.summary}" }
            if (shown == shownApps) return@launch startEnter()
            shownApps = shown
            this@SafetyNetAllAppsFragment.apps.removeAll()
            this@SafetyNetAllAppsFragment.apps.isVisible = true

            val appList = apps.ifEmpty { listOf(appsNone) }

            appList.forEachIndexed { index, pref ->
                pref.layoutResource = chooseLayoutForPosition(index, appList.size)
                this@SafetyNetAllAppsFragment.apps.addPreference(pref)
            }

            appsNone.isVisible = apps.isEmpty()
            progress.isVisible = false
            startEnter()
        }
    }

    /** Starts the entrance once the list has taken in the change, which it does a step later. */
    private fun startEnter() {
        listView.post { startPostponedEnterTransition() }
    }

    private fun chooseLayoutForPosition(index: Int, total: Int): Int {
        return when {
            total <= 1 -> R.layout.preference_material_secondary_single
            total == 2 -> if (index == 0) {
                R.layout.preference_material_secondary_top
            } else {
                R.layout.preference_material_secondary_bottom
            }

            else -> when (index) {
                0 -> R.layout.preference_material_secondary_top
                total - 1 -> R.layout.preference_material_secondary_bottom
                else -> R.layout.preference_material_secondary_middle
            }
        }
    }

    private companion object {
        const val MAX_ENTER_DELAY_MS = 400L
    }
}
