// RE specific changes
/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import android.util.Log
import com.google.android.gms.phenotype.internal.IFlagUpdateListener

internal object PhenotypeListeners {
    private const val UPDATE_PERMISSION = "com.google.android.gms.permission.PHENOTYPE_UPDATE_BROADCAST"

    private data class Entry(val listener: IFlagUpdateListener, val death: IBinder.DeathRecipient)

    private val entries = mutableMapOf<Pair<String, String?>, Entry>()

    fun register(caller: String, processName: String?, listener: IFlagUpdateListener) {
        val key = caller to processName
        lateinit var entry: Entry
        entry = Entry(listener, IBinder.DeathRecipient { remove(key, entry) })
        synchronized(entries) {
            listener.asBinder().linkToDeath(entry.death, 0)
            entries.put(key, entry)?.let { it.listener.asBinder().unlinkToDeath(it.death, 0) }
        }
    }

    private fun remove(key: Pair<String, String?>, entry: Entry) {
        synchronized(entries) {
            if (entries[key] === entry) {
                entries.remove(key)
                entry.listener.asBinder().unlinkToDeath(entry.death, 0)
            }
        }
    }

    fun notifyChanges(context: Context, configPackages: Set<String>) {
        val database = PhenotypeDatabase.getInstance(context)
        val androidPackages = database.getAndroidPackageNames(configPackages)
        val byApplication = configPackages.mapNotNull { name -> androidPackages[name]?.let { it to name } }
            .groupBy({ it.first }, { it.second })
        for ((application, packages) in byApplication) {
            // RE changes start
            val targetApps = resolveTargetApplications(context, application)
            val recipients = synchronized(entries) { entries.filterKeys { it.first in targetApps }.toList() }
            // RE changes end
            if (recipients.isNotEmpty()) {
                val payload = FlagUpdate(packages.sorted()).encode()
                for ((key, entry) in recipients) {
                    try {
                        entry.listener.onFlagUpdate(payload)
                    } catch (e: RemoteException) {
                        remove(key, entry)
                        Log.w(PHENOTYPE_LOG_TAG, "Flag listener is unavailable")
                    }
                }
            }
            // RE changes start
            for (targetApp in targetApps) {
                try {
                    val intent = updateIntent(context, targetApp)
                    for (pkg in packages) {
                        context.sendBroadcast(
                            Intent(intent)
                                .putExtra("com.google.android.gms.phenotype.PACKAGE_NAME", pkg)
                        )
                    }
                } catch (e: Exception) {
                    Log.w(PHENOTYPE_LOG_TAG, "Failed to send Phenotype update broadcast to $targetApp", e)
                }
            }
            // RE changes end
        }
    }

    // RE changes start
    private fun resolveTargetApplications(context: Context, application: String): Set<String> {
        val result = linkedSetOf(application)
        try {
            @Suppress("DEPRECATION")
            for (pkgInfo in context.packageManager.getInstalledPackages(0)) {
                val pkg = pkgInfo.packageName
                if (pkg != application && resolveTargetGooglePackage(pkg, context) == application) {
                    result.add(pkg)
                }
            }
        } catch (e: Exception) {
            Log.w(PHENOTYPE_LOG_TAG, "Failed to resolve installed packages for $application", e)
        }
        return result
    }
    // RE changes end

    private fun updateIntent(context: Context, application: String): Intent {
        val intent = Intent("com.google.android.gms.phenotype.UPDATE").setPackage(application)
        val uid = Process.myUid()
        if (context.checkPermission(UPDATE_PERMISSION, Process.myPid(), uid) == PackageManager.PERMISSION_GRANTED) return intent

        try {
            val receivers = context.packageManager.queryBroadcastReceivers(intent, 0)
            if (receivers.isNotEmpty() && receivers.all {
                    it.activityInfo.permission == UPDATE_PERMISSION && it.activityInfo.applicationInfo.uid != uid
                }) {
                // These manifest receivers cannot accept our broadcast. Runtime receivers still can.
                intent.addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
            }
        } catch (e: SecurityException) {
            Log.w(PHENOTYPE_LOG_TAG, "Could not inspect Phenotype receivers for $application", e)
        }
        return intent
    }

    fun notifyPendingChanges(context: Context, androidPackageName: String) {
        notifyChanges(context, PhenotypeDatabase.getInstance(context).getPendingUpdatePackages(androidPackageName))
    }
}
