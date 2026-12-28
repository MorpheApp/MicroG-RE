/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/373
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

package org.microg.gms.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.annotation.StyleRes
import com.google.android.gms.R
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsContract.App

/**
 * Switches of App settings that change the look of every activity, on top of the Material You
 * (or static) palette.
 *
 * @param default value while the user never chose, the same as in SettingsProvider
 * @param overlay theme overlay applied while the value is not the default
 */
enum class ThemeOption(val key: String, private val default: Boolean, @param:StyleRes private val overlay: Int) {
    /** True black backgrounds in dark mode. The overlay only has values in values-night, so it does nothing in light mode. */
    PURE_BLACK(App.PURE_BLACK, false, R.style.ThemeOverlay_MicroG_PureBlack),

    /** Blur under menus, dialogs, headers and floating buttons (see FrostedDrawable). */
    BLUR_EFFECT(App.BLUR_EFFECT, true, R.style.ThemeOverlay_MicroG_NoBlur);

    fun setEnabled(context: Context, enabled: Boolean) {
        SettingsContract.setSettings(context, App.getContentUri(context)) { put(key, enabled) }
    }

    companion object {
        private const val TAG = "ThemeOption"

        /**
         * Read and written through the settings provider: the switches live in the :ui process,
         * but only the main process may write the default preferences file.
         */
        fun getEnabled(context: Context): Set<ThemeOption> = try {
            val keys = entries.map { it.key }.toTypedArray()
            SettingsContract.getSettings(context, App.getContentUri(context), keys) { cursor ->
                entries.filterTo(mutableSetOf()) { cursor.getInt(it.ordinal) != 0 }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read settings", e)
            entries.filterTo(mutableSetOf()) { it.default }
        }

        /**
         * Applies the overlays to every activity as it is created. Registered after
         * DynamicColors, so they land on top of the wallpaper colors.
         */
        fun register(application: Application) {
            application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityPreCreated(activity: Activity, savedInstanceState: Bundle?) {
                    apply(activity)
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    // onActivityPreCreated only exists from Android 10
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) apply(activity)
                }

                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
        }

        private fun apply(activity: Activity) {
            val enabled = getEnabled(activity)
            entries.forEach { if ((it in enabled) != it.default) activity.theme.applyStyle(it.overlay, true) }
        }
    }
}
