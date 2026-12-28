/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/230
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

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.microg.gms.ui.LegacyMicroGDialog
import java.util.concurrent.TimeUnit

/**
 * Daily background update check while the app is not actively used.
 *
 * Uses [AlarmManager] instead of WorkManager because WorkManager's initializer is
 * disabled in this application's merged manifest.
 */
object UpdateCheckScheduler {

    const val ACTION_CHECK = "org.microg.gms.ui.updater.CHECK"

    private const val REQUEST_CODE = 0x5A17
    private val INTERVAL_MS = TimeUnit.DAYS.toMillis(1)

    /**
     * Schedules the daily background update check, keeping the alarm if one already exists.
     * Setting it again would restart the 24 hour wait, and this runs on every process start,
     * so the check would never come due.
     */
    @JvmStatic
    fun schedule(context: Context) {
        // The pending intent lasts as long as the alarm: a reboot or force stop clears both.
        if (findPendingIntent(context, PendingIntent.FLAG_NO_CREATE) != null) return
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = findPendingIntent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        // Inexact repeating alarm: low battery impact; may be deferred slightly while dozing.
        alarmManager.setInexactRepeating(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + INTERVAL_MS,
            INTERVAL_MS,
            pending
        )
    }

    /** Runs the update check in the background now, which shows a notification if there is an update. */
    fun checkNow(context: Context) {
        context.sendBroadcast(checkIntent(context))
    }

    private fun checkIntent(context: Context) =
        Intent(context, UpdateCheckReceiver::class.java).setAction(ACTION_CHECK)

    /** Returns null only with [PendingIntent.FLAG_NO_CREATE], when there is no pending intent yet. */
    private fun findPendingIntent(context: Context, flag: Int): PendingIntent? {
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            checkIntent(context),
            flag or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/** Runs the update check and posts a notification when a newer release is available. */
class UpdateCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        // Schedule after a reboot, which clears alarms, or after an in-place upgrade on
        // devices that cleared them.
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED ||
            intent?.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            UpdateCheckScheduler.schedule(context)
            org.microg.gms.ui.LauncherEntries.sync(context)
            return
        }
        if (intent?.action != UpdateCheckScheduler.ACTION_CHECK) return

        val pendingResult = goAsync()
        Thread {
            try {
                LegacyMicroGDialog.notifyIfUnused(context)
                val noiconVariant =
                    context.resources.getBoolean(com.google.android.gms.R.bool.hide_launcher_icon_available)
                val includePrerelease = AppUpdater.includePrerelease(context)
                val update = AppUpdater.fetchLatestUpdate(noiconVariant, includePrerelease)
                AppUpdater.rememberLatest(context, update, includePrerelease)
                if (update == null || !AppUpdater.isNewerThanInstalled(update)) return@Thread
                val ignored = AppUpdater.ignoredVersion(context)
                if (ignored != null && AppUpdater.compareVersions(update.version, ignored) <= 0) return@Thread
                AppUpdater.postUpdateNotification(context, update)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
