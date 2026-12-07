/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.common

import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build.VERSION.SDK_INT
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import org.microg.gms.auth.AuthConstants
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsContract.Auth
import java.security.MessageDigest

/**
 * What an installed app asks to be presented as, to this device and to Google, in place of what
 * it is. A re-signed fork of a Google app asks for the name and the signature of the original.
 */
class SpoofClaim internal constructor(
    val packageName: String,
    /** SHA-256 digests of the certificates the app is signed with, sorted. */
    val certificates: List<String>,
    /** The package name the app declares, if it is not its own. */
    val spoofedPackageName: String?,
    /** The SHA-1 signature digest the app declares, if it is not its own. */
    val spoofedSignature: String?,
    /** The signature digest that goes with the package name of the app, if it is not its own. */
    val implicitSignature: String?,
) {
    /** Whether the app itself declares what it is to be presented as. */
    val isDeclared: Boolean
        get() = spoofedPackageName != null || spoofedSignature != null

    /**
     * Names this app, as it is signed, together with what it declares. A decision is stored under
     * it, so a decision does not carry over to an app that is signed with another certificate or
     * that declares something else.
     */
    val id: String = listOf(packageName, certificates.joinToString(","), spoofedPackageName.orEmpty(), spoofedSignature.orEmpty())
        // The length keeps a separator inside one value from reading as the start of the next
        .joinToString("") { "${it.length}:$it" }
        .let { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()) }
        .joinToString("") { "%02x".format(it) }
}

/**
 * The decisions of the user on which apps may be presented as another app, see [SpoofClaim].
 *
 * An app whose claim is not allowed is treated as what it is. Without this, any app could declare
 * itself to be a Google app and be given tokens of the accounts on this device.
 */
object SpoofApproval {
    private const val TAG = "SpoofApproval"

    enum class State { ALLOWED, DENIED, UNDECIDED }

    private class Decisions(val allowed: Set<String>, val denied: Set<String>)

    private val lock = Any()
    private var generation = 0
    private var cached: Decisions? = null
    /** Whether changes to the decisions are reported to this process, null until that was tried. */
    private var observed: Boolean? = null

    /** The claims of all installed apps. */
    fun listClaims(packageManager: PackageManager): List<SpoofClaim> = listClaimsOrNull(packageManager).orEmpty()

    /** The claims of all installed apps, or null while the installed apps cannot be read. */
    private fun listClaimsOrNull(packageManager: PackageManager): List<SpoofClaim>? = try {
        @Suppress("DEPRECATION")
        packageManager.getInstalledPackages(PackageManager.GET_META_DATA or PackageManager.GET_SIGNATURES)
            .mapNotNull { PackageSpoofUtils.readClaim(it) }
    } catch (e: RuntimeException) {
        Log.w(TAG, "Installed packages are not available", e)
        null
    }

    /**
     * Whether [packageName] is this app or is signed like it. Such an app needs no decision of
     * the user, as it comes from whoever built this app.
     */
    fun isTrusted(context: Context, packageName: String): Boolean =
        packageName == context.packageName ||
                context.packageManager.checkSignatures(context.packageName, packageName) == PackageManager.SIGNATURE_MATCH

    fun getState(context: Context, claim: SpoofClaim): State {
        val decisions = decisions(context)
        return when (claim.id) {
            in decisions.allowed -> State.ALLOWED
            in decisions.denied -> State.DENIED
            else -> State.UNDECIDED
        }
    }

    /** Stores the decision of the user on [claim]. [State.UNDECIDED] forgets it. */
    fun setState(context: Context, claim: SpoofClaim, state: State) {
        val current = load(context) ?: throw IllegalStateException("Decisions are not available")
        val allowed = current.allowed - claim.id
        val denied = current.denied - claim.id
        SettingsContract.setSettings(context, Auth.getContentUri(context)) {
            put(Auth.SPOOF_ALLOWED, encode(if (state == State.ALLOWED) allowed + claim.id else allowed))
            put(Auth.SPOOF_DENIED, encode(if (state == State.DENIED) denied + claim.id else denied))
        }
        invalidate()
    }

    /**
     * The claims to allow when decisions are introduced on a device: those of the apps an account
     * was made visible to, which is what happens once an app is given a token. They had what an
     * allowed claim gives, so nothing is granted that was not granted already, and an update does
     * not sign them out.
     *
     * @return The ids of these claims, or null while the apps or the accounts cannot be read.
     */
    internal fun initialAllowed(context: Context): Set<String>? {
        // Account visibility per app exists since Android 8
        if (SDK_INT < 26) return emptySet()
        val claims = (listClaimsOrNull(context.packageManager) ?: return null).filterNot { isTrusted(context, it.packageName) }
        if (claims.isEmpty()) return emptySet()
        val visibleTo = try {
            packagesWithVisibleAccount(context)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Accounts are not available", e)
            return null
        }
        return claims.filter { it.packageName in visibleTo }.map { it.id }.toSet()
    }

    /** The apps an account of this device was explicitly made visible to. */
    // The authenticator of an account type reads the accounts of that type without a permission
    @SuppressLint("MissingPermission")
    @RequiresApi(26)
    private fun packagesWithVisibleAccount(context: Context): Set<String> {
        val accountManager = AccountManager.get(context)
        val packages = HashSet<String>()
        for (account in accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)) {
            for ((packageName, visibility) in accountManager.getPackagesAndVisibilityForAccount(account)) {
                if (visibility == AccountManager.VISIBILITY_VISIBLE || visibility == AccountManager.VISIBILITY_USER_MANAGED_VISIBLE) {
                    packages.add(packageName)
                }
            }
        }
        return packages
    }

    internal fun encode(ids: Set<String>): String = ids.joinToString(",")

    internal fun decode(ids: String?): Set<String> = ids.orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

    private fun decisions(context: Context): Decisions {
        val start = synchronized(lock) {
            cached?.let { return it }
            generation
        }
        // Before the decisions are read, so that a change made after that is not missed
        val observing = observe(context)
        // Not kept, so that they are read again the next time
        val loaded = load(context) ?: return Decisions(emptySet(), emptySet())
        if (observing) synchronized(lock) {
            if (generation == start) cached = loaded
        }
        return loaded
    }

    private fun load(context: Context): Decisions? = try {
        SettingsContract.getSettings(context, Auth.getContentUri(context), arrayOf(Auth.SPOOF_ALLOWED, Auth.SPOOF_DENIED)) { c ->
            Decisions(decode(c.getString(0)), decode(c.getString(1)))
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "Decisions are not available", e)
        null
    }

    private fun invalidate() = synchronized(lock) {
        generation++
        cached = null
    }

    /**
     * Has changes to the decisions, which another process of this app may make, drop the ones kept
     * in this process.
     *
     * @return Whether changes are reported, without which the decisions must not be kept.
     */
    private fun observe(context: Context): Boolean = synchronized(lock) {
        observed?.let { return it }
        val appContext = context.applicationContext ?: context
        val registered = try {
            appContext.contentResolver.registerContentObserver(
                Auth.getContentUri(appContext), false,
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) = invalidate()
                })
            true
        } catch (e: RuntimeException) {
            Log.w(TAG, "Changes to the decisions are not reported", e)
            false
        }
        observed = registered
        registered
    }
}
