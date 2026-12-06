/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.ui

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import com.android.volley.Request
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.Volley
import com.google.android.gms.BuildConfig
import com.google.android.gms.R
import com.google.android.gms.recaptcha.Recaptcha
import com.google.android.gms.recaptcha.RecaptchaAction
import com.google.android.gms.recaptcha.RecaptchaActionType
import com.google.android.gms.safetynet.SafetyNet
import com.google.android.gms.tasks.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.microg.gms.checkin.CheckinPreferences
import org.microg.gms.droidguard.core.DroidGuardPreferences
import org.microg.gms.safetynet.SafetyNetDatabase
import org.microg.gms.safetynet.SafetyNetPreferences
import org.microg.gms.safetynet.SafetyNetRequestType.*
import org.microg.gms.utils.singleInstanceOf
import org.microg.gms.vending.PlayIntegrityData
import org.microg.gms.vending.VendingPreferences
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SafetyNetFragment : PreferenceFragmentCompat() {
    private lateinit var switchBarPreference: SwitchBarPreference
    private lateinit var runReCaptcha: Preference
    private lateinit var runReCaptchaEnterprise: Preference
    private lateinit var apps: PreferenceCategory
    private lateinit var appsAll: Preference
    private lateinit var appsNone: Preference
    private lateinit var droidguardUnsupported: Preference
    private var shownApps: Pair<List<String>, Boolean>? = null

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_safetynet)

        switchBarPreference = preferenceScreen.findPreference("pref_safetynet_enabled") ?: switchBarPreference
        runReCaptcha = preferenceScreen.findPreference("pref_recaptcha_run_test") ?: runReCaptcha
        runReCaptchaEnterprise = preferenceScreen.findPreference("pref_recaptcha_enterprise_run_test") ?: runReCaptchaEnterprise
        apps = preferenceScreen.findPreference("prefcat_safetynet_apps") ?: apps
        appsAll = preferenceScreen.findPreference("pref_safetynet_apps_all") ?: appsAll
        appsNone = preferenceScreen.findPreference("pref_safetynet_apps_none") ?: appsNone
        // The warning's group, so its spacer hides along with it.
        droidguardUnsupported = preferenceScreen.findPreference("prefcat_droidguard_unsupported") ?: droidguardUnsupported

        // Saved state is a cheap local read: apply it before the list is first drawn.
        switchBarPreference.isEnabled = CheckinPreferences.isEnabled(requireContext())
        switchBarPreference.isChecked = SafetyNetPreferences.isEnabled(requireContext()) && DroidGuardPreferences.isEnabled(requireContext())
        droidguardUnsupported.isVisible = switchBarPreference.isChecked && !DroidGuardPreferences.isAvailable(requireContext())

        runReCaptcha.isVisible = RECAPTCHA_SITE_KEY != null
        runReCaptchaEnterprise.isVisible = RECAPTCHA_ENTERPRISE_SITE_KEY != null
        // Builds without reCAPTCHA keys show neither test: drop the empty group and its gap.
        preferenceScreen.findPreference<Preference>("prefcat_safetynet_tests")?.isVisible =
            runReCaptcha.isVisible || runReCaptchaEnterprise.isVisible
        // Keep the reCAPTCHA test group rounded correctly when only one test is available.
        if (runReCaptcha.isVisible != runReCaptchaEnterprise.isVisible) {
            runReCaptcha.layoutResource = R.layout.preference_material_single
            runReCaptchaEnterprise.layoutResource = R.layout.preference_material_single
        }

        runReCaptcha.setOnPreferenceClickListener { runReCaptchaAttest(); true }
        runReCaptchaEnterprise.setOnPreferenceClickListener { runReCaptchaEnterpriseAttest();true }
        appsAll.setOnPreferenceClickListener { findNavController().navigate(requireContext(), R.id.openAllSafetyNetApps);true }
        switchBarPreference.setOnPreferenceChangeListener { _, newValue ->
            val newStatus = newValue as Boolean
            SafetyNetPreferences.setEnabled(requireContext(), newStatus)
            DroidGuardPreferences.setEnabled(requireContext(), newStatus)
            droidguardUnsupported.isVisible = newStatus && !DroidGuardPreferences.isAvailable(requireContext())
            true
        }

        // The recent apps as well. Loaded once the page was drawn, they replaced "None" while the
        // list played the change, sliding everything below them up and back down.
        val (recentApps, showAll) = loadApps(requireContext())
        showApps(recentApps, showAll)
    }

    private fun runReCaptchaAttest() {
        val context = context ?: return
        runReCaptcha.setIcon(R.drawable.ic_circle_pending)
        runReCaptcha.setSummary(R.string.pref_test_summary_running)
        lifecycleScope.launch {
            try {
                val response = SafetyNet.getClient(requireActivity())
                    .verifyWithRecaptcha(RECAPTCHA_SITE_KEY).await()
                val result = if (response.tokenResult != null) {
                    val queue = singleInstanceOf { Volley.newRequestQueue(context.applicationContext) }
                    val json =
                        if (RECAPTCHA_SECRET != null) {
                            suspendCancellableCoroutine { continuation ->
                                queue.add(object : JsonObjectRequest(
                                    Method.POST,
                                    "https://www.google.com/recaptcha/api/siteverify",
                                    null,
                                    { continuation.resume(it) },
                                    { continuation.resumeWithException(it) }
                                ) {
                                    override fun getBodyContentType(): String =
                                        "application/x-www-form-urlencoded; charset=UTF-8"

                                    override fun getBody(): ByteArray =
                                        "secret=$RECAPTCHA_SECRET&response=${
                                            URLEncoder.encode(
                                                response.tokenResult,
                                                "UTF-8"
                                            )
                                        }".encodeToByteArray()
                                })
                            }
                        } else {
                            // Can't properly verify, everything becomes a success
                            JSONObject(mapOf("success" to true))
                        }
                    Log.d(TAG, "Result: $json")
                    json.toString()
                } else {
                    null
                }
                formatSummaryForSafetyNetResult(context, result, response.result.status, RECAPTCHA)
                    .let { (summary, icon) ->
                        runReCaptcha.summary = summary
                        runReCaptcha.icon = icon
                    }
            } catch (e: Exception) {
                runReCaptcha.summary = getString(R.string.pref_test_summary_failed, e.message)
                runReCaptcha.icon = ContextCompat.getDrawable(context, R.drawable.ic_circle_warn)
            }
            updateContent()
        }
    }

    private fun runReCaptchaEnterpriseAttest() {
        val context = context ?: return
        runReCaptchaEnterprise.setIcon(R.drawable.ic_circle_pending)
        runReCaptchaEnterprise.setSummary(R.string.pref_test_summary_running)
        lifecycleScope.launch {
            try {
                val client = Recaptcha.getClient(requireActivity())
                val handle = client.init(RECAPTCHA_ENTERPRISE_SITE_KEY).await()
                val actionType = RecaptchaActionType.SIGNUP
                val response = client.execute(handle, RecaptchaAction(RecaptchaActionType(actionType))).await()
                Log.d(TAG, "Recaptcha Token: " + response.tokenResult)
                client.close(handle).await()
                val result = if (response.tokenResult != null) {
                    val queue = singleInstanceOf { Volley.newRequestQueue(context.applicationContext) }
                    val json = if (RECAPTCHA_ENTERPRISE_API_KEY != null) {
                        suspendCancellableCoroutine { continuation ->
                            queue.add(
                                JsonObjectRequest(
                                Request.Method.POST,
                                "https://recaptchaenterprise.googleapis.com/v1/projects/$RECAPTCHA_ENTERPRISE_PROJECT_ID/assessments?key=$RECAPTCHA_ENTERPRISE_API_KEY",
                                JSONObject(
                                    mapOf(
                                        "event" to JSONObject(
                                            mapOf(
                                                "token" to response.tokenResult,
                                                "siteKey" to RECAPTCHA_ENTERPRISE_SITE_KEY,
                                                "expectedAction" to actionType
                                            )
                                        )
                                    )
                                ),
                                { continuation.resume(it) },
                                { continuation.resumeWithException(it) }
                            ))
                        }
                    } else {
                        // Can't properly verify, everything becomes a success
                        JSONObject(mapOf("tokenProperties" to JSONObject(mapOf("valid" to true)), "riskAnalysis" to JSONObject(mapOf("score" to "unknown"))))
                    }
                    Log.d(TAG, "Result: $json")
                    json.toString()
                } else {
                    null
                }
                formatSummaryForSafetyNetResult(context, result, null, RECAPTCHA_ENTERPRISE)
                    .let { (summary, icon) ->
                        runReCaptchaEnterprise.summary = summary
                        runReCaptchaEnterprise.icon = icon
                    }
            } catch (e: Exception) {
                runReCaptchaEnterprise.summary = getString(R.string.pref_test_summary_failed, e.message)
                runReCaptchaEnterprise.icon = ContextCompat.getDrawable(context, R.drawable.ic_circle_warn)
            }
            updateContent()
        }
    }

    override fun onResume() {
        super.onResume()

        switchBarPreference.isEnabled = CheckinPreferences.isEnabled(requireContext())
        switchBarPreference.isChecked = SafetyNetPreferences.isEnabled(requireContext()) && DroidGuardPreferences.isEnabled(requireContext())
        droidguardUnsupported.isVisible = switchBarPreference.isChecked && !DroidGuardPreferences.isAvailable(requireContext())

        updateContent()
    }

    fun updateContent() {
        val context = requireContext()
        lifecycleScope.launch {
            val (apps, showAll) = withContext(Dispatchers.IO) { loadApps(context) }
            showApps(apps, showAll)
        }
    }

    /** The apps that asked for an attestation last, up to three, and whether there are more. */
    private fun loadApps(context: Context): Pair<List<Pair<String, ApplicationInfo>>, Boolean> {
        val playIntegrityData = VendingPreferences.getPlayIntegrityAppList(context)
        val db = SafetyNetDatabase(context)
        val apps = db.use { db ->
            db.recentApps + PlayIntegrityData.loadDataSet(playIntegrityData).map { it.packageName to it.lastTime }
        }
        val shown = apps.sortedByDescending { it.second }.asSequence().mapNotNull { app ->
            context.packageManager.getApplicationInfoIfExists(app.first)?.let { app.first to it }
        }.take(3).toList()
        return shown to (shown.size < apps.size)
    }

    private fun showApps(apps: List<Pair<String, ApplicationInfo>>, showAll: Boolean) {
        // Rebuilt only when it changed: rebuilt the same, the list still faded its rows out and in
        val shown = apps.map { it.first } to showAll
        if (shown == shownApps) return
        shownApps = shown
        val context = requireContext()

        this.apps.removeAll()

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
                findNavController().navigate(
                    requireContext(), R.id.openSafetyNetAppDetails, bundleOf(
                        "package" to packageName
                    )
                )
                true
            }
            pref.key = "pref_safetynet_app_$packageName"
            pref.layoutResource = chooseLayoutForPosition(index, totalDisplayed)
            this.apps.addPreference(pref)
        }

        if (apps.isEmpty()) {
            appsNone.layoutResource = chooseLayoutForPosition(0, totalDisplayed)
            this.apps.addPreference(appsNone)
        } else if (showAll) {
            appsAll.layoutResource = chooseLayoutForPosition(apps.size, totalDisplayed)
            this.apps.addPreference(appsAll)
        }
        appsAll.isVisible = showAll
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

    private val menuProvider = object : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            menu.add(0, MENU_ADVANCED, 0, org.microg.gms.base.core.R.string.menu_advanced)
            menu.add(0, MENU_CLEAR_REQUESTS, 0, R.string.menu_clear_recent_requests)
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
            return when (menuItem.itemId) {
                MENU_ADVANCED -> {
                    findNavController().navigate(requireContext(), R.id.openSafetyNetAdvancedSettings)
                    true
                }
                MENU_CLEAR_REQUESTS -> {
                    val db = SafetyNetDatabase(requireContext())
                    db.clearAllRequests()
                    db.close()
                    updateContent()
                    true
                }
                else -> false
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // In the app bar while the page is the one shown
        requireActivity().addMenuProvider(menuProvider, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    companion object {
        private val RECAPTCHA_SITE_KEY: String? = BuildConfig.RECAPTCHA_SITE_KEY.takeIf { it.isNotBlank() }
        private val RECAPTCHA_SECRET: String? = BuildConfig.RECAPTCHA_SECRET.takeIf { it.isNotBlank() }
        private val RECAPTCHA_ENTERPRISE_PROJECT_ID: String? = BuildConfig.RECAPTCHA_ENTERPRISE_PROJECT_ID.takeIf { it.isNotBlank() }
        private val RECAPTCHA_ENTERPRISE_SITE_KEY: String? = BuildConfig.RECAPTCHA_ENTERPRISE_SITE_KEY.takeIf { it.isNotBlank() }
        private val RECAPTCHA_ENTERPRISE_API_KEY: String? = BuildConfig.RECAPTCHA_ENTERPRISE_API_KEY.takeIf { it.isNotBlank() }
        private const val MENU_ADVANCED = Menu.FIRST
        private const val MENU_CLEAR_REQUESTS = Menu.FIRST + 1
    }
}
