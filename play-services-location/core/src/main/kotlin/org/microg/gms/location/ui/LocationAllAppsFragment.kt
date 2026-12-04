/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.ui

import android.os.Bundle
import android.text.format.DateUtils
import android.view.View
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.location.manager.LocationAppsDatabase
import org.microg.gms.ui.AppIconPreference
import org.microg.gms.ui.getApplicationInfoIfExists
import org.microg.gms.ui.navigate
import org.microg.gms.location.core.R
import java.util.concurrent.TimeUnit

class LocationAllAppsFragment : PreferenceFragmentCompat() {
    private var shownApps: List<String>? = null
    private lateinit var progress: Preference
    private lateinit var locationApps: PreferenceCategory
    private lateinit var database: LocationAppsDatabase

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        database = LocationAppsDatabase(requireContext())
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_location_all_apps)
        progress = preferenceScreen.findPreference("pref_location_apps_all_progress") ?: progress
        locationApps = preferenceScreen.findPreference("prefcat_location_apps") ?: locationApps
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


    private fun updateContent() {
        // Not held to the resumed state: a page whose entrance waits for its list is not resumed
        viewLifecycleOwner.lifecycleScope.launch {
            val context = requireContext()
            val apps = withContext(Dispatchers.IO) {
                val res = database.listAppsByAccessTime().map { app ->
                    app to context.packageManager.getApplicationInfoIfExists(app.first)
                }.map { (app, applicationInfo) ->
                    val pref = AppIconPreference(context)
                    pref.title = applicationInfo?.loadLabel(context.packageManager) ?: app.first
                    pref.summary = getString(R.string.location_app_last_access_at, DateUtils.getRelativeTimeSpanString(app.second))
                    pref.icon = applicationInfo?.loadIcon(context.packageManager) ?: AppCompatResources.getDrawable(context, android.R.mipmap.sym_def_app_icon)
                    pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
                        findNavController().navigate(requireContext(), R.id.openLocationAppDetailsFromAll, bundleOf("package" to app.first))
                        true
                    }
                    pref.key = "pref_location_app_" + app.first
                    pref
                }.sortedBy {
                    it.title.toString().lowercase()
                }.mapIndexed { idx, pair ->
                    pair.order = idx
                    pair
                }
                database.close()
                res
            }
            // Rebuilt only when it changed: rebuilt the same, the list still faded its rows out and in
            val shown = apps.map { "${it.key} ${it.summary}" }
            if (shown == shownApps) return@launch startEnter()
            shownApps = shown
            locationApps.removeAll()
            locationApps.isVisible = true

            apps.forEachIndexed { index, pref ->
                pref.layoutResource = chooseLayoutForPosition(index, apps.size)
                locationApps.addPreference(pref)
            }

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
