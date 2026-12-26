/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/MicroG-RE/pull/241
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

package org.microg.gms.ui.updater

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.google.android.material.color.DynamicColors
import org.microg.gms.common.PackageUtils
import org.microg.gms.crashlog.CrashLogWriter
import org.microg.gms.migration.LegacyMicroG
import org.microg.gms.ui.ThemeOption
import kotlin.concurrent.thread

// Blocks the start of the app, and other apps that wait for it, so this must stay well below the 5 seconds
// after which Android says that an app does not respond.
private const val MAX_WAIT_FOR_ACCOUNTS_AT_START_MILLISECONDS = 3_000L
private const val MAX_WAIT_FOR_ACCOUNTS_MILLISECONDS = 60_000L

/**
 * Applies the wallpaper color scheme on Android 12+, and schedules the daily background
 * update check on app start so the alarm exists even if the user never opens the settings
 * screen or reboots.
 *
 * [UpdateCheckScheduler.schedule] is idempotent: calling it again (from any process or any
 * later launch) leaves the existing alarm and its due time alone.
 */
class UpdaterApplication : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Earliest point in every process, before content providers and onCreate run.
        CrashLogWriter.install(this)
        // Android lets other apps use the content providers before onCreate has run. The first
        // app that connects must already find the accounts, or it signs the user out. This also
        // works if the user never opens MicroG.
        if (PackageUtils.isMainProcess(this)) {
            LegacyMicroG.migrateAccounts(this, MAX_WAIT_FOR_ACCOUNTS_AT_START_MILLISECONDS)
        }
        // Enable the FIDO passkey QR activity only when stock Google Play services is not
        // installed, so MicroG RE does not compete with it for FIDO: links (issue #422).
        try {
            base.packageManager.getPackageInfo("com.google.android.gms", 0)
        } catch (e: PackageManager.NameNotFoundException) {
            base.packageManager.setComponentEnabledSetting(
                ComponentName(base.packageName, ".ui.hybrid.HybridAuthenticateActivity"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The values-v31 theme pins the md_theme palette, and this overlay is applied on
        // top of it, so the wallpaper colors win wherever the system provides them.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }
        // After DynamicColors, so pure black lands on top of the wallpaper colors.
        ThemeOption.register(this)
        UpdateCheckScheduler.schedule(this)
        AppUpdater.persistDevChannelIfNeeded(this)
        if (PackageUtils.isMainProcess(this)) {
            thread(name = "LegacyMicroG") {
                LegacyMicroG.migrateSettings(this)
                // Only does something if the accounts could not be copied at the start.
                LegacyMicroG.migrateAccounts(this, MAX_WAIT_FOR_ACCOUNTS_MILLISECONDS)
            }
        }
    }
}
