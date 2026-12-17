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
import android.util.Log
import com.google.android.material.color.DynamicColors
import org.microg.gms.crashlog.CrashLogWriter
import org.microg.gms.ui.PureBlack

/**
 * Applies the wallpaper colour scheme on Android 12+, and schedules the daily background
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
    }

    override fun onCreate() {
        super.onCreate()
        // The values-v31 theme pins the md_theme palette, and this overlay is applied on
        // top of it, so the wallpaper colours win wherever the system provides them.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }
        // After DynamicColors, so pure black lands on top of the wallpaper colors.
        PureBlack.register(this)
        UpdateCheckScheduler.schedule(this)
        AppUpdater.persistDevChannelIfNeeded(this)
        syncFidoHybridActivity()
    }

    /**
     * Stops MicroG from competing with stock Google Play services for FIDO:/ passkey QR links
     * when stock GMS is installed. The manifest ships the activity disabled; enable it only
     * when there is no other GMS to handle the link.
     */
    private fun syncFidoHybridActivity() {
        try {
            val component = ComponentName(this, FIDO_HYBRID_ACTIVITY)
            val pm = packageManager
            val stockGmsInstalled = packageName != "com.google.android.gms" && try {
                pm.getApplicationInfo("com.google.android.gms", 0).enabled
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
            val desired = if (stockGmsInstalled) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            if (pm.getComponentEnabledSetting(component) != desired) {
                pm.setComponentEnabledSetting(component, desired, PackageManager.DONT_KILL_APP)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to sync FIDO hybrid activity state", e)
        }
    }
}
