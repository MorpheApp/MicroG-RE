/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.ui

import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.auth.SpoofApprovalActivity
import org.microg.gms.common.SpoofApproval

/**
 * Lists the apps that ask to be presented as another app, with what the user decided on each.
 * A decision is made and changed on [SpoofApprovalActivity].
 */
class SpoofApprovalFragment : PreferenceFragmentCompat() {
    private lateinit var apps: PreferenceCategory
    private lateinit var appsNone: Preference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_spoof_approval)
        apps = preferenceScreen.findPreference("prefcat_spoof_approval_apps") ?: apps
        appsNone = preferenceScreen.findPreference("pref_spoof_approval_apps_none") ?: appsNone
    }

    override fun onResume() {
        super.onResume()
        updateContent()
    }

    private fun updateContent() {
        val context = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val claims = withContext(Dispatchers.IO) {
                SpoofApproval.listClaims(context.packageManager)
                    .filterNot { SpoofApproval.isTrusted(context, it.packageName) }
                    .map { it to SpoofApproval.getState(context, it) }
                    // An app that declares nothing is only of interest once the user was asked about it
                    .filter { (claim, state) -> claim.isDeclared || state != SpoofApproval.State.UNDECIDED }
            }
            val preferences = claims.map { (claim, state) ->
                AppIconPreference(context).apply {
                    packageName = claim.packageName
                    key = "pref_spoof_approval_app_" + claim.packageName
                    summary = getString(
                        when (state) {
                            SpoofApproval.State.ALLOWED -> R.string.spoof_approval_state_allowed
                            SpoofApproval.State.DENIED -> R.string.spoof_approval_state_denied
                            SpoofApproval.State.UNDECIDED -> R.string.spoof_approval_state_undecided
                        }
                    )
                    onPreferenceClickListener = Preference.OnPreferenceClickListener {
                        startActivity(SpoofApprovalActivity.createIntent(context, claim.packageName, false))
                        true
                    }
                }
            }.sortedBy { it.title.toString().lowercase() }

            apps.removeAll()
            val shown = preferences.ifEmpty { listOf(appsNone) }
            shown.forEachIndexed { index, preference ->
                preference.layoutResource = chooseLayoutForPosition(index, shown.size)
                apps.addPreference(preference)
            }
        }
    }

    private fun chooseLayoutForPosition(index: Int, total: Int): Int {
        return when {
            total <= 1 -> R.layout.preference_material_secondary_single
            index == 0 -> R.layout.preference_material_secondary_top
            index == total - 1 -> R.layout.preference_material_secondary_bottom
            else -> R.layout.preference_material_secondary_middle
        }
    }
}
