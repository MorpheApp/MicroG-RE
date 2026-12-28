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

package org.microg.gms.ui

import android.Manifest
import android.app.PendingIntent
import android.content.Context
import android.content.Context.MODE_PRIVATE
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.microg.gms.migration.LegacyMicroG
import org.microg.gms.ui.updater.AppUpdater

/**
 * Offers to uninstall the old MicroG once its accounts were copied and no app needs it anymore.
 * While apps still need it, tells once which ones have to be patched again first.
 */
object LegacyMicroGDialog {
    private const val TAG = "LegacyMicroGDialog"

    // Only used by the process of the settings screens.
    private const val PREFERENCES_NAME = "legacy_microg_dialog"
    private const val PREF_IN_USE_SHOWN = "in_use_shown"
    private const val PREF_DONT_SHOW_AGAIN = "dont_show_again"

    private const val NOTIFICATION_ID = 0x5A18

    private const val MAX_WAIT_FOR_ACCOUNTS_MILLISECONDS = 30_000L

    private class State(val versionName: String, val dependentApps: List<String>)

    /**
     * @param onDone Called when the dialog is closed or there is nothing to show, so that the
     *               other dialogs of the settings screen do not open on top of this one.
     *               Not called if the activity is destroyed first.
     */
    @JvmStatic
    fun showIfNeeded(activity: AppCompatActivity, onDone: Runnable) {
        if (preferences(activity).getBoolean(PREF_DONT_SHOW_AGAIN, false) || !LegacyMicroG.isInstalled(activity)) {
            onDone.run()
            return
        }
        val context = activity.applicationContext
        activity.lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) { loadState(context, MAX_WAIT_FOR_ACCOUNTS_MILLISECONDS) }
            val dialog = state?.let { createDialog(activity, it) }
            if (dialog == null) {
                onDone.run()
                return@launch
            }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss()
            }
            activity.lifecycle.addObserver(observer)
            dialog.setOnDismissListener {
                activity.lifecycle.removeObserver(observer)
                if (!activity.isFinishing && !activity.isDestroyed && !activity.isChangingConfigurations) onDone.run()
            }
            dialog.show()
        }
    }

    /**
     * Tells once with a notification that the old MicroG can be uninstalled, for users who do not
     * open MicroG. Tapping it opens the settings, which show the dialog. If notifications are not
     * allowed, this is tried again on the next call.
     */
    fun notifyIfUnused(context: Context) {
        try {
            if (!LegacyMicroG.isInstalled(context) || LegacyMicroG.wasUninstallOffered(context)) return
            val notificationManager = NotificationManagerCompat.from(context)
            if (!notificationManager.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val state = loadState(context, 0)
            if (state == null || state.dependentApps.isNotEmpty()) return

            AppUpdater.ensureNotificationChannel(context)
            val intent = Intent(context, MainSettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            // Not the request code of the update notification, which opens the same activity.
            val pendingIntent = PendingIntent.getActivity(
                context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, AppUpdater.NOTIFICATION_CHANNEL)
                .setSmallIcon(R.drawable.ic_delete)
                .setContentTitle(context.getString(R.string.legacy_microg_title))
                .setContentText(context.getString(R.string.legacy_microg_notification_text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()
            notificationManager.notify(NOTIFICATION_ID, notification)
            LegacyMicroG.setUninstallOffered(context)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to notify about the old MicroG", e)
        }
    }

    /** @return null if the accounts could not be copied, in which case the old MicroG is still needed. */
    private fun loadState(context: Context, maxWaitMilliseconds: Long): State? = try {
        // Usually done by the main process already, but that one may not have been started yet.
        LegacyMicroG.migrateAccounts(context, maxWaitMilliseconds)
        LegacyMicroG.migrateSettings(context)
        if (LegacyMicroG.areAccountsMigrated(context)) {
            State(LegacyMicroG.getVersionName(context), LegacyMicroG.findDependentApps(context))
        } else {
            null
        }
    } catch (e: Exception) {
        Log.e(TAG, "Failed to check the old MicroG", e)
        null
    }

    private fun createDialog(activity: AppCompatActivity, state: State): AlertDialog? {
        val preferences = preferences(activity)
        val builder = activity.buildAlertDialog().setTitle(R.string.legacy_microg_title)
        if (state.dependentApps.isNotEmpty()) {
            if (preferences.getBoolean(PREF_IN_USE_SHOWN, false)) return null
            preferences.edit().putBoolean(PREF_IN_USE_SHOWN, true).apply()
            val apps = state.dependentApps.joinToString("\n") { "• $it" }
            return builder
                .setMessage(activity.getString(R.string.legacy_microg_in_use_message, state.versionName, apps))
                .setPositiveButton(android.R.string.ok, null)
                .create()
        }
        LegacyMicroG.setUninstallOffered(activity)
        NotificationManagerCompat.from(activity).cancel(NOTIFICATION_ID)
        return builder
            .setMessage(activity.getString(R.string.legacy_microg_uninstall_message, state.versionName))
            .setPositiveButton(R.string.legacy_microg_uninstall) { _, _ -> uninstall(activity) }
            .setNegativeButton(R.string.update_notification_permission_not_now, null)
            .setNeutralButton(R.string.update_notification_permission_dont_show_again) { _, _ ->
                preferences.edit().putBoolean(PREF_DONT_SHOW_AGAIN, true).apply()
            }
            .create()
    }

    private fun uninstall(activity: AppCompatActivity) {
        try {
            activity.startActivity(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", LegacyMicroG.PACKAGE_NAME, null)))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open the uninstall dialog", e)
        }
    }

    private fun preferences(context: Context) = context.getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
}
