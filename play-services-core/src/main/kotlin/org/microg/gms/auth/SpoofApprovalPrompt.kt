/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.microg.gms.accountaction.sendSpoofApprovalNotification
import org.microg.gms.auth.login.LoginActivity
import org.microg.gms.common.PackageSpoofUtils
import org.microg.gms.common.SpoofApproval
import org.microg.gms.common.SpoofClaim
import org.microg.gms.ui.MainSettingsActivity
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "SpoofApprovalPrompt"

/**
 * Brings the question of [SpoofApprovalActivity] to the user: when an app whose claim is not
 * decided on is turned down, and when the user opens this app while such a claim is waiting.
 */
object SpoofApprovalPrompt {
    private val notified: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val askedOnOpen: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    /** To be called in every process of this app, as each of them can turn an app down. */
    fun register(application: Application) {
        PackageSpoofUtils.undecidedClaimListener = { context, claim -> ask(context.applicationContext ?: context, claim) }
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                // The screens a user who cannot sign in to an app ends up on
                if (savedInstanceState == null && (activity is LoginActivity || activity is MainSettingsActivity)) askOnOpen(activity)
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    private fun ask(context: Context, claim: SpoofClaim) {
        // Not again for a claim that is reported once more, which would bring back a notification
        // the user put away
        if (notified.add(claim.id)) context.sendSpoofApprovalNotification(claim)
        // The system only lets an app open a screen from the background in some cases, such as
        // up to Android 13 while it serves an app that is visible. The notification is for the
        // rest, and the claim is reported again while the app keeps being turned down.
        try {
            context.startActivity(
                SpoofApprovalActivity.createIntent(context, claim.packageName, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not ask about ${claim.packageName} at once", e)
        }
    }

    /**
     * Asks about one claim an app declares that is waiting for a decision, once per process for
     * each claim. This is what a user is left with where neither the screen nor the notification
     * of [ask] could be shown.
     */
    private fun askOnOpen(activity: Activity) {
        val context = activity.applicationContext
        Thread {
            try {
                val claim = SpoofApproval.listClaims(context.packageManager).firstOrNull {
                    it.isDeclared && !SpoofApproval.isTrusted(context, it.packageName) &&
                            SpoofApproval.getState(context, it) == SpoofApproval.State.UNDECIDED && askedOnOpen.add(it.id)
                } ?: return@Thread
                Handler(Looper.getMainLooper()).post {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        activity.startActivity(SpoofApprovalActivity.createIntent(activity, claim.packageName, true))
                    }
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not look for claims that are waiting", e)
            }
        }.start()
    }
}
