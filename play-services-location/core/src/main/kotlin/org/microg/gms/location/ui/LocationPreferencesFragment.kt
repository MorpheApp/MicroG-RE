/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.location.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.location.LocationManager
import android.net.Uri
import android.os.*
import android.text.SpannableStringBuilder
import android.text.method.LinkMovementMethod
import android.util.Log
import android.view.*
import android.view.Menu.NONE
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.getSystemService
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.core.text.HtmlCompat
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.fragment.findNavController
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.location.*
import org.microg.gms.location.core.R
import org.microg.gms.location.manager.LocationAppsDatabase
import org.microg.gms.location.network.OnlineSource
import org.microg.gms.location.network.effectiveEndpoint
import org.microg.gms.location.network.onlineSource
import org.microg.gms.ui.AppIconPreference
import org.microg.gms.ui.buildAlertDialog
import org.microg.gms.ui.getApplicationInfoIfExists
import org.microg.gms.ui.navigate

class LocationPreferencesFragment : PreferenceFragmentCompat() {
    private lateinit var locationApps: PreferenceCategory
    private lateinit var locationAppsAll: Preference
    private lateinit var locationAppsNone: Preference
    private lateinit var networkSourceCategory: PreferenceCategory
    private lateinit var useSystemNetworkLocation: TwoStatePreference
    private lateinit var networkProviderCategory: PreferenceCategory
    private lateinit var wifiIchnaea: TwoStatePreference
    private lateinit var wifiMoving: TwoStatePreference
    private lateinit var wifiLearning: TwoStatePreference
    private lateinit var cellIchnaea: TwoStatePreference
    private lateinit var cellLearning: TwoStatePreference
    private lateinit var nominatim: TwoStatePreference
    private lateinit var database: LocationAppsDatabase
    private lateinit var timelineEnabled: TwoStatePreference
    private lateinit var timelineUpload: TwoStatePreference
    private lateinit var mapEngine: ListPreference
    private lateinit var stadiaApiKey: EditTextPreference
    private lateinit var hmsApiKey: EditTextPreference
    private var shownApps: Pair<List<String>, Boolean>? = null

    companion object {
        private const val MENU_ICHNAEA_URL = Menu.FIRST
        private const val MENU_IMPORT_EXPORT = Menu.FIRST + 1
    }

    private val menuProvider = object : MenuProvider {
        override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
            if (requireContext().hasNetworkLocationServiceBuiltIn()) {
                menu.add(NONE, MENU_ICHNAEA_URL, NONE, R.string.pref_location_source_title)
                menu.add(NONE, MENU_IMPORT_EXPORT, NONE, R.string.pref_location_import_export_title)
            }
        }

        override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
            when (menuItem.itemId) {
                MENU_ICHNAEA_URL -> openOnlineSourceSelector()
                MENU_IMPORT_EXPORT -> openImportExportDialog()
                else -> return false
            }
            return true
        }
    }

    private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val intent = Intent(ACTION_NETWORK_IMPORT_EXPORT)
            intent.`package` = requireContext().packageName
            intent.putExtra(EXTRA_DIRECTION, DIRECTION_IMPORT)
            intent.putExtra(EXTRA_MESSENGER, messenger)
            intent.putExtra(EXTRA_URI, uri)
            requireContext().startService(intent)
        } else {
            currentDialog?.dismiss()
        }
    }

    private val messenger by lazy {
        Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                try {
                    when (msg.data.getString(EXTRA_DIRECTION)) {
                        DIRECTION_EXPORT -> {
                            val name = msg.data.getString(EXTRA_NAME)
                            val fileUri = BundleCompat.getParcelable(msg.data, EXTRA_URI, Uri::class.java)
                            if (fileUri != null) {
                                val sendIntent: Intent = Intent(Intent.ACTION_SEND).apply {
                                    putExtra(Intent.EXTRA_STREAM, fileUri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    type = "application/vnd.microg.location.$name+csv+gzip"
                                }

                                startActivity(Intent.createChooser(sendIntent, null))
                            }
                            currentDialog?.dismiss()
                        }

                        DIRECTION_IMPORT -> {
                            val counter = msg.arg1
                            Toast.makeText(requireContext(), getString(R.string.location_data_import_result_toast, counter), Toast.LENGTH_SHORT).show()
                            currentDialog?.dismiss()
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, e)
                }
            }
        })
    }

    private val Int.dp
        get() =  (this * resources.displayMetrics.density).toInt()

    private var currentDialog: Dialog? = null

    private fun openImportExportDialog() {
        val listView = ListView(requireContext()).apply {
            setPadding(0, 8.dp, 0, 16.dp)
            // M3 dialog lists have no dividers between items.
            divider = null
            dividerHeight = 0
            adapter = ArrayAdapter<String>(requireContext(), R.layout.location_dialog_list_item).apply {
                add(requireContext().getString(R.string.location_data_export_wifi_title))
                add(requireContext().getString(R.string.location_data_export_cell_title))
                add(requireContext().getString(R.string.location_data_import_title))
            }
        }
        val progress = CircularProgressIndicator(requireContext()).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
            isIndeterminate = true
            visibility = View.GONE
        }
        val view = FrameLayout(requireContext()).apply {
            addView(listView)
            addView(progress)
        }
        currentDialog = requireContext().buildAlertDialog()
            .setTitle(R.string.pref_location_import_export_title)
            .setView(view)
            .show()
        listView.setOnItemClickListener { _, _, position, _ ->
            if (position == 0 || position == 1) {
                val intent = Intent(ACTION_NETWORK_IMPORT_EXPORT)
                intent.`package` = requireContext().packageName
                intent.putExtra(EXTRA_DIRECTION, DIRECTION_EXPORT)
                intent.putExtra(EXTRA_NAME, if (position == 0) NAME_WIFI else NAME_CELL)
                intent.putExtra(EXTRA_MESSENGER, messenger)
                requireContext().startService(intent)
            } else if (position == 2) {
                importFile.launch(arrayOf("*/*"))
            }
            listView.visibility = View.INVISIBLE
            progress.visibility = View.VISIBLE
            currentDialog?.setCancelable(false)
        }
    }

    private fun openOnlineSourceSelector(callback: () -> Unit = {}) {
        val view = LinearLayout(requireContext())
        view.setPadding(0, 16.dp, 0, 0)
        view.orientation = LinearLayout.VERTICAL
        val settings = LocationSettings(requireContext())
        val currentSourceId = settings.onlineSource?.id
        val unselectHandlerMap = mutableMapOf<String, () -> Unit>()
        var selectedSourceId = currentSourceId
        val customView = layoutInflater.inflate(R.layout.preference_location_custom_url, view, false)
        customView.findViewById<EditText>(android.R.id.edit).setText(settings.customEndpoint)
        customView.visibility = View.GONE
        for ((id1, name, _, host1, terms, suggested) in OnlineSource.ALL) {
            val title = when {
                name != null -> name
                id1 == OnlineSource.ID_CUSTOM -> getText(R.string.pref_location_custom_source_title)
                else -> id1
            }
            val sourceDescription = host1.takeIf { name != it }
            val sourceTerms = terms?.let {
                HtmlCompat.fromHtml("<a href=\"${it}\">${getText(R.string.pref_location_source_terms)}</a>", HtmlCompat.FROM_HTML_MODE_LEGACY)
            }
            val description = when {
                sourceDescription != null && sourceTerms != null -> SpannableStringBuilder().append(sourceDescription).append(" · ").append(sourceTerms)
                sourceDescription != null -> sourceDescription
                sourceTerms != null -> sourceTerms
                else -> null
            }
            val subView = layoutInflater.inflate(R.layout.preference_location_online_source, view, false)
            subView.findViewById<TextView>(android.R.id.title).text = title
            if (description != null) {
                subView.findViewById<TextView>(android.R.id.text1).text = description
                if (sourceTerms != null) subView.findViewById<TextView>(android.R.id.text1).movementMethod = LinkMovementMethod.getInstance()
            } else {
                subView.findViewById<TextView>(android.R.id.text1).visibility = View.GONE
            }
            if (suggested) subView.findViewById<View>(R.id.suggested_tag).visibility = View.VISIBLE
            unselectHandlerMap[id1] = {
                subView.findViewById<ImageView>(R.id.radio_button).setImageResource(org.microg.gms.base.core.R.drawable.ic_radio_unchecked)
                if (id1 == OnlineSource.ID_CUSTOM) customView.visibility = View.GONE
            }
            val selectedHandler = {
                for ((key, value) in unselectHandlerMap) {
                    if (key != id1) {
                        value.invoke()
                    }
                }
                if (id1 == OnlineSource.ID_CUSTOM) customView.visibility = View.VISIBLE
                subView.findViewById<ImageView>(R.id.radio_button).setImageResource(org.microg.gms.base.core.R.drawable.ic_radio_checked)
                selectedSourceId = id1
            }
            if (currentSourceId == id1) selectedHandler.invoke()
            subView.setOnClickListener { selectedHandler.invoke() }
            view.addView(subView)
        }
        view.addView(customView)

        requireContext().buildAlertDialog()
            .setTitle(R.string.pref_location_source_title)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (selectedSourceId == OnlineSource.ID_CUSTOM) {
                    settings.customEndpoint = customView.findViewById<EditText>(android.R.id.edit).text.toString()
                }
                settings.onlineSourceId = selectedSourceId
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->  }
            .setOnDismissListener { callback() }
            .setView(view)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super, which creates the preferences: the recent apps are read along with them
        database = LocationAppsDatabase(requireContext())
        super.onCreate(savedInstanceState)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.preferences_location)

        locationApps = preferenceScreen.findPreference("prefcat_location_apps") ?: locationApps
        locationAppsAll = preferenceScreen.findPreference("pref_location_apps_all") ?: locationAppsAll
        locationAppsNone = preferenceScreen.findPreference("pref_location_apps_none") ?: locationAppsNone
        networkSourceCategory = preferenceScreen.findPreference("prefcat_location_network_source") ?: networkSourceCategory
        useSystemNetworkLocation = preferenceScreen.findPreference("pref_location_use_system_network_location") ?: useSystemNetworkLocation
        networkProviderCategory = preferenceScreen.findPreference("prefcat_location_network_provider") ?: networkProviderCategory
        wifiIchnaea = preferenceScreen.findPreference("pref_location_wifi_mls_enabled") ?: wifiIchnaea
        wifiMoving = preferenceScreen.findPreference("pref_location_wifi_moving_enabled") ?: wifiMoving
        wifiLearning = preferenceScreen.findPreference("pref_location_wifi_learning_enabled") ?: wifiLearning
        cellIchnaea = preferenceScreen.findPreference("pref_location_cell_mls_enabled") ?: cellIchnaea
        cellLearning = preferenceScreen.findPreference("pref_location_cell_learning_enabled") ?: cellLearning
        nominatim = preferenceScreen.findPreference("pref_geocoder_nominatim_enabled") ?: nominatim
        timelineEnabled = preferenceScreen.findPreference("pref_location_timeline") ?: timelineEnabled
        timelineUpload = preferenceScreen.findPreference("pref_location_timeline_upload") ?: timelineUpload
        mapEngine = preferenceScreen.findPreference("pref_map_engine") ?: mapEngine
        stadiaApiKey = preferenceScreen.findPreference("pref_stadia_api_key") ?: stadiaApiKey
        hmsApiKey = preferenceScreen.findPreference("pref_hms_api_key") ?: hmsApiKey

        locationAppsAll.setOnPreferenceClickListener {
            findNavController().navigate(requireContext(), R.id.openAllLocationApps)
            true
        }
        fun configureChangeListener(preference: TwoStatePreference, listener: (Boolean) -> Unit) {
            preference.setOnPreferenceChangeListener { _, newValue ->
                listener(newValue as Boolean)
                true
            }
        }
        configureChangeListener(useSystemNetworkLocation) {
            LocationSettings(requireContext()).useSystemNetworkLocation = it
        }
        configureChangeListener(wifiIchnaea) {
            val settings = LocationSettings(requireContext())
            if (!it || settings.effectiveEndpoint != null) {
                settings.wifiIchnaea = it
            } else {
                openOnlineSourceSelector {
                    if (settings.effectiveEndpoint != null) {
                        settings.wifiIchnaea = true
                    } else {
                        wifiIchnaea.isChecked = false
                    }
                }
            }
        }
        configureChangeListener(wifiMoving) { LocationSettings(requireContext()).wifiMoving = it }
        configureChangeListener(wifiLearning) { LocationSettings(requireContext()).wifiLearning = it }
        configureChangeListener(cellIchnaea) {
            val settings = LocationSettings(requireContext())
            if (!it || settings.effectiveEndpoint != null) {
                settings.cellIchnaea = it
            } else {
                openOnlineSourceSelector {
                    if (settings.effectiveEndpoint != null) {
                        settings.cellIchnaea = true
                    } else {
                        cellIchnaea.isChecked = false
                    }
                }
            }
        }
        configureChangeListener(cellLearning) { LocationSettings(requireContext()).cellLearning = it }
        configureChangeListener(nominatim) { LocationSettings(requireContext()).geocoderNominatim = it }
        configureChangeListener(timelineEnabled) {
            LocationSettings(requireContext()).mapsTimeline = it
            if (!it) {
                LocationSettings(requireContext()).mapsTimelineUpload = false
                timelineUpload.isChecked = false
                timelineUpload.isEnabled = false
            } else {
                timelineUpload.isEnabled = true
            }
        }
        configureChangeListener(timelineUpload) { LocationSettings(requireContext()).mapsTimelineUpload = it }
        // The map renderer is saved through the settings provider, as the switches above are:
        // this screen runs in the :ui process, which must not write the default preferences file.
        mapEngine.setOnPreferenceChangeListener { _, newValue ->
            LocationSettings(requireContext()).mapEngine = newValue as String
            true
        }
        // Both return false: updateMapEngine() shows the trimmed key that was saved, which the
        // preference would otherwise replace with the raw input.
        stadiaApiKey.setOnPreferenceChangeListener { _, newValue ->
            LocationSettings(requireContext()).stadiaApiKey = (newValue as String).trim()
            updateMapEngine(requireContext())
            false
        }
        hmsApiKey.setOnPreferenceChangeListener { _, newValue ->
            LocationSettings(requireContext()).hmsApiKey = (newValue as String).trim()
            updateMapEngine(requireContext())
            false
        }

        val hasSystemNetworkLocation = requireContext().hasSystemNetworkLocationProvider()
        networkSourceCategory.isVisible = hasSystemNetworkLocation
        useSystemNetworkLocation.isChecked = LocationSettings(requireContext()).useSystemNetworkLocation
        networkProviderCategory.isVisible = requireContext().hasNetworkLocationServiceBuiltIn()
        val hasGps = requireContext().getSystemService<LocationManager>()?.allProviders.orEmpty().contains(LocationManager.GPS_PROVIDER)
        wifiLearning.isVisible = hasGps
        cellLearning.isVisible = hasGps

        // The recent apps before the list is first drawn: loaded after it, they replaced "None"
        // while the list played the change, sliding everything below them up and back down.
        val (apps, showAll) = loadApps(requireContext())
        showApps(apps, showAll)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // In the app bar while the page is the one shown
        requireActivity().addMenuProvider(menuProvider, viewLifecycleOwner, Lifecycle.State.RESUMED)
    }

    override fun onStart() {
        super.onStart()
        // Not in onResume: a page is only resumed once its enter animation is over, so the
        // recent apps used to arrive after it had settled and push the rest of it down.
        runCatching { updateContent() }.onFailure {
            Log.w(TAG, "Failed to update location settings", it)
            database.close()
        }
    }

    override fun onResume() {
        super.onResume()
        arguments?.let {
            if (it.containsKey(NavController.KEY_DEEP_LINK_INTENT)) {
                val intent = BundleCompat.getParcelable(it, NavController.KEY_DEEP_LINK_INTENT, Intent::class.java)
                when (intent?.getStringExtra(EXTRA_CONFIGURATION)) {
                    CONFIGURATION_FIELD_ONLINE_SOURCE -> openOnlineSourceSelector()
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        database.close()
    }

    private fun updateContent() {
        lifecycleScope.launch {
            val context = requireContext()
            useSystemNetworkLocation.isChecked = LocationSettings(context).useSystemNetworkLocation
            wifiIchnaea.isChecked = LocationSettings(context).wifiIchnaea
            wifiMoving.isChecked = LocationSettings(context).wifiMoving
            wifiLearning.isChecked = LocationSettings(context).wifiLearning
            cellIchnaea.isChecked = LocationSettings(context).cellIchnaea
            cellLearning.isChecked = LocationSettings(context).cellLearning
            nominatim.isChecked = LocationSettings(context).geocoderNominatim
            timelineEnabled.isChecked = LocationSettings(context).mapsTimeline
            timelineUpload.isEnabled = LocationSettings(context).mapsTimeline
            timelineUpload.isChecked = LocationSettings(context).mapsTimelineUpload
            updateMapEngine(context)
            val (apps, showAll) = withContext(Dispatchers.IO) { loadApps(context) }
            showApps(apps, showAll)
        }
    }

    /**
     * Map renderer dropdown: base engines always available, Stadia/HMS only appear once their
     * API key has been configured in the settings below it.
     */
    private fun updateMapEngine(context: Context) {
        val settings = LocationSettings(context)
        val stadiaKey = settings.stadiaApiKey.orEmpty()
        val hmsKey = settings.hmsApiKey.orEmpty()
        stadiaApiKey.text = stadiaKey
        hmsApiKey.text = hmsKey
        val hmsAvailable = runCatching { Class.forName("org.microg.gms.maps.hms.HmsCreator") }.isSuccess
        val engineEntries = mutableListOf<String>()
        val engineValues = mutableListOf<String>()
        engineEntries += getString(R.string.pref_map_engine_mapbox); engineValues += "mapbox"
        engineEntries += getString(R.string.pref_map_engine_vtm); engineValues += "vtm"
        if (stadiaKey.isNotEmpty()) {
            engineEntries += getString(R.string.pref_map_engine_stadia); engineValues += "stadia"
        }
        if (hmsKey.isNotEmpty() && hmsAvailable) {
            engineEntries += getString(R.string.pref_map_engine_hms); engineValues += "hms"
        }
        mapEngine.entries = engineEntries.toTypedArray()
        mapEngine.entryValues = engineValues.toTypedArray()
        val selected = settings.mapEngine
        mapEngine.value = if (selected in engineValues) selected else "mapbox"
        // A renderer whose key was removed is no longer offered: fall back to the default.
        if (selected != null && selected !in engineValues) settings.mapEngine = "mapbox"
    }

    /** The apps that asked for the location last, up to three, and whether there are more. */
    private fun loadApps(context: Context): Pair<List<Pair<String, ApplicationInfo>>, Boolean> {
        val apps = database.listAppsByAccessTime()
        database.close()
        val shown = apps.asSequence().mapNotNull { app ->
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

        locationApps.removeAll()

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
                findNavController().navigate(requireContext(), R.id.openLocationAppDetails, bundleOf("package" to packageName))
                true
            }
            pref.key = "pref_location_app_$packageName"
            pref.layoutResource = chooseLayoutForPosition(index, totalDisplayed)
            locationApps.addPreference(pref)
        }

        if (apps.isEmpty()) {
            locationAppsNone.layoutResource = chooseLayoutForPosition(0, totalDisplayed)
            locationApps.addPreference(locationAppsNone)
        } else if (showAll) {
            locationAppsAll.layoutResource = chooseLayoutForPosition(apps.size, totalDisplayed)
            locationApps.addPreference(locationAppsAll)
        }
        locationAppsAll.isVisible = showAll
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
}
