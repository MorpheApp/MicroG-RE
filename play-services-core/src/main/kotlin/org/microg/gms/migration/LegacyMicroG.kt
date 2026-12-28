/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.microg.gms.migration

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.microg.gms.auth.AuthConstants
import org.microg.gms.backup.AccountBackup
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsContract.App
import org.microg.gms.settings.SettingsContract.Auth
import org.microg.gms.settings.SettingsContract.CheckIn
import org.microg.gms.settings.SettingsContract.DroidGuard
import org.microg.gms.settings.SettingsContract.GameProfile
import org.microg.gms.settings.SettingsContract.Gcm
import org.microg.gms.settings.SettingsContract.Location
import org.microg.gms.settings.SettingsContract.Profile
import org.microg.gms.settings.SettingsContract.SafetyNet
import org.microg.gms.settings.SettingsContract.Vending
import org.microg.gms.settings.SettingsContract.WorkProfile
import java.io.File
import java.io.IOException

/**
 * Moves accounts and settings over from MicroG 7 and older, which has another package name and
 * so stays installed next to this app instead of being updated by it.
 *
 * Android lets this app read the accounts and settings of the old one because both are signed
 * with the same key. A MicroG of another developer under the same package name is left alone.
 */
object LegacyMicroG {
    const val PACKAGE_NAME = "app.revanced.android.gms"

    private const val TAG = "LegacyMicroG"
    private const val ACCOUNT_TYPE = "app.revanced"

    /** Start of the permissions an app requests if it was patched to use the old MicroG. */
    private const val PERMISSION_PREFIX = "app.revanced.android."

    /**
     * Manifest metadata of patched apps with the package name of the MicroG they use. The name of
     * the entry is the same for every MicroG.
     */
    private const val METADATA_MICROG_PACKAGE_NAME = "app.revanced.MICROG_PACKAGE_NAME"

    // Files instead of preferences, because the settings screens are in another process.
    private const val MARKER_ACCOUNTS = "legacy_microg_accounts_migrated"
    private const val MARKER_SETTINGS = "legacy_microg_settings_migrated"
    private const val MARKER_UNINSTALL_OFFERED = "legacy_microg_uninstall_offered"

    private const val ACCOUNT_TYPE_CHECK_INTERVAL_MILLISECONDS = 100L

    /** Settings to copy. State such as the device registration is left out, this app has its own. */
    private class Section(
        val id: String,
        val booleans: List<String> = emptyList(),
        val ints: List<String> = emptyList(),
        val strings: List<String> = emptyList()
    )

    private val SECTIONS = listOf(
        Section(CheckIn.ID, booleans = listOf(CheckIn.ENABLED, CheckIn.BRAND_SPOOF)),
        Section(
            Gcm.ID,
            booleans = listOf(Gcm.ENABLE_GCM, Gcm.FULL_LOG, Gcm.CONFIRM_NEW_APPS),
            ints = listOf(Gcm.NETWORK_MOBILE, Gcm.NETWORK_WIFI, Gcm.NETWORK_ROAMING, Gcm.NETWORK_OTHER)
        ),
        Section(
            Auth.ID,
            booleans = listOf(
                Auth.TRUST_GOOGLE, Auth.VISIBLE, Auth.INCLUDE_ANDROID_ID, Auth.STRIP_DEVICE_NAME,
                Auth.TWO_STEP_VERIFICATION, Auth.FIND_DEVICES, Auth.TRUST_PACKAGE_OVERRIDE_REQUEST
            )
        ),
        Section(SafetyNet.ID, booleans = listOf(SafetyNet.ENABLED)),
        Section(
            DroidGuard.ID,
            booleans = listOf(DroidGuard.ENABLED, DroidGuard.HARDWARE_ATTESTATION_BLOCKED),
            strings = listOf(DroidGuard.MODE, DroidGuard.NETWORK_SERVER_URL)
        ),
        Section(Profile.ID, strings = listOf(Profile.PROFILE, Profile.SERIAL)),
        Section(
            Location.ID,
            booleans = listOf(
                Location.WIFI_ICHNAEA, Location.WIFI_MOVING, Location.WIFI_LEARNING,
                Location.CELL_ICHNAEA, Location.CELL_LEARNING, Location.GEOCODER_NOMINATIM,
                Location.ICHNAEA_CONTRIBUTE, Location.MAPS_TIMELINE, Location.MAPS_TIMELINE_UPLOAD
            ),
            strings = listOf(
                Location.ICHNAEA_ENDPOINT, Location.ONLINE_SOURCE, Location.MAP_ENGINE,
                Location.STADIA_API_KEY, Location.HMS_API_KEY
            )
        ),
        Section(
            Vending.ID,
            booleans = listOf(
                Vending.LICENSING, Vending.LICENSING_PURCHASE_FREE_APPS, Vending.SPLIT_INSTALL,
                Vending.BILLING, Vending.ASSET_DELIVERY, Vending.ASSET_DEVICE_SYNC, Vending.APPS_INSTALL
            ),
            strings = listOf(Vending.APPS_INSTALLER_LIST, Vending.PLAY_INTEGRITY_APP_LIST)
        ),
        Section(WorkProfile.ID, booleans = listOf(WorkProfile.CREATE_WORK_ACCOUNT)),
        Section(
            GameProfile.ID,
            booleans = listOf(GameProfile.ALLOW_CREATE_PLAYER, GameProfile.ALLOW_UPLOAD_GAME_PLAYED)
        ),
        Section(App.ID, booleans = listOf(App.PURE_BLACK, App.INCLUDE_PRERELEASE)),
    )

    /** If the old MicroG is installed and signed with the key of this app. */
    fun isInstalled(context: Context): Boolean =
        context.packageManager.checkSignatures(context.packageName, PACKAGE_NAME) == PackageManager.SIGNATURE_MATCH

    fun areAccountsMigrated(context: Context): Boolean = marker(context, MARKER_ACCOUNTS).exists()

    /**
     * Copies the accounts of the old MicroG once. Accounts this app already has are kept as they
     * are, and an account that is removed here later does not come back.
     *
     * Only asks the system account service, so it is fast enough for app start. Tried again on the
     * next start if it fails.
     *
     * @param maxWaitMilliseconds How long to wait if Android does not let this app add accounts yet.
     *                            That is the case for a short time after this app was installed.
     */
    fun migrateAccounts(context: Context, maxWaitMilliseconds: Long) {
        if (areAccountsMigrated(context) || !isInstalled(context)) return
        try {
            val accountManager = AccountManager.get(context)
            if (!waitForAccountType(accountManager, maxWaitMilliseconds)) {
                Log.w(TAG, "Did not copy the accounts yet, Android has not registered the account type of this app")
                return
            }
            val copied = accountManager.getAccountsByType(ACCOUNT_TYPE).count { oldAccount ->
                val account = AccountBackup.readAccount(accountManager, oldAccount)
                AccountBackup.restoreAccount(accountManager, account).also { added ->
                    if (added) copyVisibility(accountManager, oldAccount)
                }
            }
            Log.i(TAG, "Copied $copied account(s) from $PACKAGE_NAME")
            createMarker(context, MARKER_ACCOUNTS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy the accounts from $PACKAGE_NAME", e)
        }
    }

    /**
     * Android registers the account type of an app some time after the app was installed, and adding
     * an account fails before that. The user can open this app earlier.
     *
     * @return If accounts can be added.
     */
    private fun waitForAccountType(accountManager: AccountManager, maxWaitMilliseconds: Long): Boolean {
        val endTime = SystemClock.elapsedRealtime() + maxWaitMilliseconds
        while (accountManager.authenticatorTypes.none { it.type == AuthConstants.DEFAULT_ACCOUNT_TYPE }) {
            if (SystemClock.elapsedRealtime() >= endTime) return false
            SystemClock.sleep(ACCOUNT_TYPE_CHECK_INTERVAL_MILLISECONDS)
        }
        return true
    }

    /** If apps that did not ask for the account can see it, which is set by [Auth.VISIBLE]. */
    private fun copyVisibility(accountManager: AccountManager, oldAccount: Account) {
        if (Build.VERSION.SDK_INT < 26) return
        val key = AccountManager.PACKAGE_NAME_KEY_LEGACY_NOT_VISIBLE
        val visibility = accountManager.getAccountVisibility(oldAccount, key)
        if (visibility == AccountManager.VISIBILITY_UNDEFINED) return
        accountManager.setAccountVisibility(Account(oldAccount.name, AuthConstants.DEFAULT_ACCOUNT_TYPE), key, visibility)
    }

    /**
     * Copies the settings of the old MicroG once. Starts the old MicroG to read them, so this must
     * not be called on the main thread.
     */
    fun migrateSettings(context: Context) {
        if (marker(context, MARKER_SETTINGS).exists() || !isInstalled(context)) return
        try {
            SECTIONS.forEach { copySettings(context, it) }
            Log.i(TAG, "Copied the settings from $PACKAGE_NAME")
            createMarker(context, MARKER_SETTINGS)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy the settings from $PACKAGE_NAME", e)
        }
    }

    private fun copySettings(context: Context, section: Section) {
        val oldValues = readSettings(context, "$PACKAGE_NAME.microg.settings", section)
        val currentValues = readSettings(context, SettingsContract.getAuthority(context), section)
        // Values that are the same are not saved, so they keep following the default.
        val changed = ContentValues()
        oldValues.valueSet().forEach { (key, value) ->
            if (value == currentValues.get(key)) return@forEach
            when (value) {
                is Boolean -> changed.put(key, value)
                is Int -> changed.put(key, value)
                is String -> changed.put(key, value)
            }
        }
        if (changed.size() == 0) return
        SettingsContract.setSettings(context, settingsUri(SettingsContract.getAuthority(context), section)) {
            putAll(changed)
        }
    }

    private fun settingsUri(authority: String, section: Section): Uri = Uri.parse("content://$authority/${section.id}")

    /** Settings that are not set, or that an older version does not know, are left out. */
    private fun readSettings(context: Context, authority: String, section: Section): ContentValues =
        // Without a projection, since an older version fails for settings it does not know.
        SettingsContract.getSettings(context, settingsUri(authority, section), null) { cursor ->
            fun index(key: String) = cursor.getColumnIndex(key).takeIf { it >= 0 && !cursor.isNull(it) }
            ContentValues().apply {
                section.booleans.forEach { key -> index(key)?.let { put(key, cursor.getInt(it) != 0) } }
                section.ints.forEach { key -> index(key)?.let { put(key, cursor.getInt(it)) } }
                section.strings.forEach { key -> index(key)?.let { put(key, cursor.getString(it)) } }
            }
        }

    /**
     * Names of the installed apps that stop working without the old MicroG, because they were
     * patched to use it.
     */
    fun findDependentApps(context: Context): List<String> {
        val packageManager = context.packageManager
        return packageManager.getInstalledPackages(PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS)
            .filter { it.packageName != PACKAGE_NAME && it.packageName != context.packageName && usesOldMicroG(it) }
            .map { it.applicationInfo?.loadLabel(packageManager)?.toString() ?: it.packageName }
            .distinct()
            .sorted()
    }

    private fun usesOldMicroG(packageInfo: PackageInfo): Boolean {
        val microG = packageInfo.applicationInfo?.metaData?.getString(METADATA_MICROG_PACKAGE_NAME)
        if (microG != null) return microG == PACKAGE_NAME
        // Patches of other developers may not add the metadata.
        return packageInfo.requestedPermissions.orEmpty().any { it.startsWith(PERMISSION_PREFIX) }
    }

    /** If the user was already asked to uninstall the old MicroG, by a dialog or a notification. */
    fun wasUninstallOffered(context: Context): Boolean = marker(context, MARKER_UNINSTALL_OFFERED).exists()

    fun setUninstallOffered(context: Context) = createMarker(context, MARKER_UNINSTALL_OFFERED)

    fun getVersionName(context: Context): String =
        context.packageManager.getPackageInfo(PACKAGE_NAME, 0).versionName.orEmpty()

    private fun marker(context: Context, name: String) = File(context.noBackupFilesDir, name)

    private fun createMarker(context: Context, name: String) {
        val file = marker(context, name)
        if (!file.exists() && !file.createNewFile() && !file.exists()) throw IOException("Could not create $file")
    }
}
