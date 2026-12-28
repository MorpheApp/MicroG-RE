/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.Log
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.core.os.bundleOf
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import com.google.android.gms.R
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.checkin.CheckinPreferences
import org.microg.gms.common.ForegroundServiceContext
import org.microg.gms.common.ForegroundServiceOemUtils
import org.microg.gms.gcm.GcmDatabase
import org.microg.gms.gcm.GcmPrefs
import org.microg.gms.gcm.McsConstants
import org.microg.gms.gcm.TriggerReceiver
import org.microg.gms.gcm.getGcmServiceInfo

class PushNotificationFragment : PreferenceFragmentCompat() {
    private lateinit var switchBarPreference: SwitchBarPreference
    private lateinit var pushStatusCategory: PreferenceCategory
    private lateinit var pushStatus: Preference
    private lateinit var pushApps: PreferenceCategory
    private lateinit var pushAppsAll: Preference
    private lateinit var pushAppsNone: Preference
    private lateinit var database: GcmDatabase
    private val handler = Handler(Looper.getMainLooper())
    private var shownPushApps: Pair<List<String>, Boolean>? = null
    private var reconnectChecked = false
    private val updateRunnable = Runnable { updateStatus() }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super, which creates the preferences: the app list is read along with them
        database = GcmDatabase(requireContext())
        super.onCreate(savedInstanceState)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.setBackgroundColor(MaterialColors.getColor(view, org.microg.gms.base.core.R.attr.colorSettingsPage))
        // In the app bar while the page is the one shown
        requireActivity().addMenuProvider(menuProvider, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_push_notifications)
        // Saved state is a cheap local read. Apply it here, before the list adapter exists, so
        // the first frame is already final: no switch flipping on and no "Details" group that
        // is drawn and then removed (which slid the info text up).
        val enabled = GcmPrefs.get(requireContext()).isEnabled
        findPreference<SwitchBarPreference>("pref_push_enabled")?.apply {
            isEnabled = CheckinPreferences.isEnabled(requireContext())
            isChecked = enabled
        }
        findPreference<Preference>("prefcat_push_status")?.isVisible = enabled
        updateBackgroundNotificationPreference()
        // The apps as well. Loaded once the page was drawn, they replaced "None" while the list
        // played the change, sliding everything below them up and back down.
        pushApps = findPreference("prefcat_push_apps")!!
        pushAppsAll = findPreference("pref_push_apps_all")!!
        pushAppsNone = findPreference("pref_push_apps_none")!!
        val (apps, showAll) = loadPushApps(requireContext())
        showPushApps(apps, showAll)
    }

    @SuppressLint("RestrictedApi")
    override fun onBindPreferences() {
        switchBarPreference = preferenceScreen.findPreference("pref_push_enabled") ?: switchBarPreference
        pushStatusCategory = preferenceScreen.findPreference("prefcat_push_status") ?: pushStatusCategory
        pushStatus = preferenceScreen.findPreference("pref_push_status") ?: pushStatus
        pushApps = preferenceScreen.findPreference("prefcat_push_apps") ?: pushApps
        pushAppsAll = preferenceScreen.findPreference("pref_push_apps_all") ?: pushAppsAll
        pushAppsNone = preferenceScreen.findPreference("pref_push_apps_none") ?: pushAppsNone
        pushAppsAll.setOnPreferenceClickListener {
            findNavController().navigate(requireContext(), R.id.openAllGcmApps)
            true
        }
        switchBarPreference.setOnPreferenceChangeListener { _, newValue ->
            val newStatus = newValue as Boolean
            GcmPrefs.setEnabled(requireContext(), newStatus)
            pushStatusCategory.isVisible = newStatus
            true
        }
        findPreference<Preference>(PREF_BACKGROUND_NOTIFICATION)?.setOnPreferenceClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    startActivity(ForegroundServiceContext.getNotificationChannelIntent(requireContext()))
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "Failed to open foreground notification channel settings", e)
                }
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()

        switchBarPreference.isEnabled = CheckinPreferences.isEnabled(requireContext())
        switchBarPreference.isChecked = GcmPrefs.get(requireContext()).isEnabled

        reconnectChecked = false
        updateBackgroundNotificationPreference()
        updateStatus()
        updateContent()
    }

    private fun updateBackgroundNotificationPreference() {
        val ctx = context ?: return
        val show = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                (ForegroundServiceOemUtils.isXiaomi() || !ForegroundServiceContext.isIgnoringBatteryOptimizations(ctx))
        findPreference<Preference>(PREF_BACKGROUND_NOTIFICATION)?.isVisible = show
        findPreference<Preference>("pref_push_status")?.layoutResource =
            if (show) R.layout.preference_material_top else R.layout.preference_material_single
    }

    override fun onPause() {
        super.onPause()
        database.close()
        handler.removeCallbacks(updateRunnable)
    }

    private fun updateStatus() {
        handler.postDelayed(updateRunnable, UPDATE_INTERVAL)
        val appContext = requireContext().applicationContext
        lifecycleScope.launch {
            val statusInfo = getGcmServiceInfo(appContext)
            if (!reconnectChecked) {
                reconnectChecked = true
                if (statusInfo.configuration.enabled && !statusInfo.connected) {
                    appContext.sendBroadcast(Intent(McsConstants.ACTION_RECONNECT, null, appContext, TriggerReceiver::class.java))
                }
            }
            switchBarPreference.isChecked = statusInfo.configuration.enabled
            pushStatusCategory.isVisible = statusInfo.configuration.enabled
            pushStatus.summary = if (statusInfo.connected) {
                appContext.getString(R.string.gcm_network_state_connected, DateUtils.getRelativeTimeSpanString(statusInfo.startTimestamp, System.currentTimeMillis(), 0))
            } else {
                appContext.getString(R.string.gcm_network_state_disconnected)
            }
        }
    }

    private fun updateContent() {
        val context = requireContext()
        lifecycleScope.launch {
            val (apps, showAll) = withContext(Dispatchers.IO) { loadPushApps(context) }
            showPushApps(apps, showAll)
        }
    }

    /** The registered apps that got a message last, up to three, and whether there are more. */
    private fun loadPushApps(context: Context): Pair<List<Pair<String, ApplicationInfo>>, Boolean> {
        val apps = database.appList.sortedByDescending { it.lastMessageTimestamp }
        database.close()
        val shown = apps.asSequence().mapNotNull { app ->
            context.packageManager.getApplicationInfoIfExists(app.packageName)?.let { app.packageName to it }
        }.take(3).toList()
        return shown to (shown.size < apps.size)
    }

    private fun showPushApps(apps: List<Pair<String, ApplicationInfo>>, showAll: Boolean) {
        // Rebuilt only when it changed: rebuilt the same, the list still faded its rows out and in
        val shown = apps.map { it.first } to showAll
        if (shown == shownPushApps) return
        shownPushApps = shown
        val context = requireContext()

        pushApps.removeAll()

        val totalDisplayed = when {
            apps.isEmpty() -> 1
            showAll -> apps.size + 1
            else -> apps.size
        }

        apps.forEachIndexed { index, (packageName, applicationInfo) ->
            val pref = AppIconPreference(context)
            pref.order = index
            pref.applicationInfo = applicationInfo
            pref.onPreferenceClickListener = Preference.OnPreferenceClickListener {
                findNavController().navigate(requireContext(), R.id.openGcmAppDetails, bundleOf(
                        "package" to packageName
                ))
                true
            }
            pref.key = "pref_push_app_$packageName"
            pref.layoutResource = chooseLayoutForPosition(index, totalDisplayed)
            pref.isIconSpaceReserved = true
            pushApps.addPreference(pref)
        }

        if (apps.isEmpty()) {
            pushAppsNone.layoutResource = chooseLayoutForPosition(0, totalDisplayed)
            pushAppsNone.isIconSpaceReserved = false
            pushApps.addPreference(pushAppsNone)
        } else if (showAll) {
            pushAppsAll.layoutResource = chooseLayoutForPosition(apps.size, totalDisplayed)
            pushAppsAll.isIconSpaceReserved = false
            pushApps.addPreference(pushAppsAll)
        }
        pushAppsAll.isVisible = showAll
    }

    private fun chooseLayoutForPosition(index: Int, total: Int): Int {
        return when {
            total <= 1 -> R.layout.preference_material_secondary_single
            total == 2 -> if (index == 0) R.layout.preference_material_secondary_top else R.layout.preference_material_secondary_bottom
            else -> when (index) {
                0 -> R.layout.preference_material_secondary_top
                total - 1 -> R.layout.preference_material_secondary_bottom
                else -> R.layout.preference_material_secondary_middle
            }
        }
    }

    private val menuProvider = object : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menuInflater.inflate(R.menu.gcm_menu_item, menu)
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
            return when (menuItem.itemId) {
                R.id.menu_settings -> {
                    findNavController().navigate(requireContext(), R.id.openGcmAdvancedSettings)
                    true
                }
                else -> false
            }
        }
    }

    companion object {
        private const val TAG = "PushNotificationFrag"
        private const val PREF_BACKGROUND_NOTIFICATION = "pref_push_background_notification"
        private const val UPDATE_INTERVAL = 1000L
    }
}
