/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeHex
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.auth.AuthRequest
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.Constants
import org.microg.gms.common.NotOkayException
import org.microg.gms.people.PeopleManager
import org.microg.gms.ui.buildAlertDialog
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val GOOGLE_ACCOUNT_TYPE = "com.google"
private const val SUPERVISOR = "com.google.android.gms.supervision"
private const val SUPERVISOR_CERT = "84ce21fa4f621e838cbc8c4d2cd6010fec19afdcb4978926a3f1fd37a3ae1676"
private const val PLAY_SERVICES_CERT = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"
private const val MANAGEMENT_REQUIRED = "ThirdPartyDeviceManagementRequired"
private const val SUPERVISION = "SupervisionDM"
private const val KEY_FAMILY_LINK = "familyLink"
private const val PENDING = "pending"
private const val CONFIRMED = "1"
private const val YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"

class FamilyLinkActivity : AppCompatActivity() {
    private lateinit var account: Account
    private var choosing = false

    private val chooseAccount = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        choosing = false
        val data = result.data
        if (result.resultCode != RESULT_OK) return@registerForActivityResult finish()
        if (data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) != GOOGLE_ACCOUNT_TYPE ||
            !account.name.equals(data.getStringExtra(AccountManager.KEY_ACCOUNT_NAME), ignoreCase = true)) {
            return@registerForActivityResult showError()
        }
        lifecycleScope.launch {
            val supervised = withContext(Dispatchers.IO) {
                FamilyLink.isSupervised(this@FamilyLinkActivity, account)
            }
            if (supervised != true) return@launch showError()
            AccountManager.get(this@FamilyLinkActivity).setUserData(account, KEY_FAMILY_LINK, CONFIRMED)
            cancelAccountNotificationChannel(account)
            setResult(RESULT_OK)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return finish()
        account = Account(name, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        if (!FamilyLink.hasFamilyLink(this)) return finish()
        choosing = savedInstanceState?.getBoolean("choosing") == true
        if (choosing) return

        buildAlertDialog()
            .setTitle(R.string.auth_family_link_title)
            .setMessage(getString(R.string.auth_family_link_message, name))
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .setPositiveButton(R.string.credentials_assisted_choose_account_label) { _, _ ->
                choosing = true
                chooseAccount.launch(AccountManager.newChooseAccountIntent(
                    null, listOf(Account(name, GOOGLE_ACCOUNT_TYPE)), arrayOf(GOOGLE_ACCOUNT_TYPE), null, null, null, null
                ))
            }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("choosing", choosing)
    }

    private fun showError() {
        buildAlertDialog()
            .setMessage(getString(R.string.auth_family_link_mismatch, account.name))
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        @JvmStatic
        fun createIntent(context: Context, account: Account): Intent =
            Intent(context, FamilyLinkActivity::class.java).putExtra(AccountManager.KEY_ACCOUNT_NAME, account.name)
    }
}

internal object FamilyLink {
    @JvmStatic
    fun shouldConfirm(context: Context, response: AuthResponse): Boolean =
        response.dmStatus == MANAGEMENT_REQUIRED && response.dmReason == SUPERVISION &&
                AuthPrefs.shouldIncludeAndroidId(context) && hasFamilyLink(context)

    fun needsConfirmation(context: Context, account: Account): Boolean =
        AccountManager.get(context).getUserData(account, KEY_FAMILY_LINK) == PENDING &&
                AuthPrefs.shouldIncludeAndroidId(context) && hasFamilyLink(context)

    @ChecksSdkIntAtLeast(api = 28)
    fun hasFamilyLink(context: Context): Boolean {
        if (SDK_INT < 28) return false
        val policy = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!policy.isProfileOwnerApp(SUPERVISOR)) return false
        val pm = context.packageManager
        return pm.hasSigningCertificate(SUPERVISOR, SUPERVISOR_CERT.decodeHex().toByteArray(), PackageManager.CERT_INPUT_SHA256) &&
                pm.hasSigningCertificate(Constants.GOOGLE_GMS_PACKAGE_NAME, PLAY_SERVICES_CERT.decodeHex().toByteArray(), PackageManager.CERT_INPUT_SHA256) &&
                AccountManager.get(context).authenticatorTypes.any {
                    it.type == GOOGLE_ACCOUNT_TYPE && it.packageName == Constants.GOOGLE_GMS_PACKAGE_NAME
                }
    }

    // The profile owner alone does not tell us which account it supervises.
    fun isSupervised(context: Context, account: Account): Boolean? {
        val manager = AccountManager.get(context)
        return try {
            if (!hasFamilyLink(context)) return false
            val google = manager.getAccountsByType(GOOGLE_ACCOUNT_TYPE)
                .singleOrNull { account.name.equals(it.name, ignoreCase = true) } ?: return false

            // AccountManager requires all features in one query, but supervised accounts can report either flag.
            fun hasFeature(feature: String) =
                manager.hasFeatures(google, arrayOf(feature), null, null).getResult(5, TimeUnit.SECONDS)

            hasFeature("service_usm") || hasFeature("service_uca")
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify Family Link supervision", e)
            null
        }
    }

    @JvmStatic
    fun isConfirmed(context: Context, account: Account): Boolean =
        AccountManager.get(context).getUserData(account, KEY_FAMILY_LINK) == CONFIRMED && isSupervised(context, account) == true

    @JvmStatic
    fun supports(account: Account, request: AuthRequest): Boolean =
        SDK_INT >= 28 && account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE && request.isSupported()

    private fun AuthRequest.isSupported(): Boolean {
        if (androidIdHex.isNullOrEmpty() || androidIdHex == "0" || delegationType != null || delegateeUserId != null) return false
        if (includeGrantedScopes != null || oauth2IncludeEmail != null || oauth2IncludeProfile != null ||
            tokenRequestOptions != null || itCaveatTypes != null || oauth2Prompt != null || !dynamicFields.isNullOrEmpty()) return false
        return when (app) {
            Constants.GOOGLE_GMS_PACKAGE_NAME -> service == PeopleManager.USERINFO_SCOPE
            "com.google.android.youtube", "com.google.android.apps.youtube.music" -> {
                if (!service.startsWith(AuthConstants.SCOPE_OAUTH2)) return false
                val scopes = service.removePrefix(AuthConstants.SCOPE_OAUTH2).split(' ')
                YOUTUBE_SCOPE in scopes && scopes.all {
                    it == YOUTUBE_SCOPE || it == "$YOUTUBE_SCOPE.force-ssl" ||
                            it == "https://www.googleapis.com/auth/accounts.reauth" ||
                            it == "https://www.googleapis.com/auth/identity.lateimpersonation"
                }
            }
            else -> false
        }
    }

    private fun String.field(key: String) = lineSequence().singleOrNull { it.startsWith("$key=") }?.substringAfter('=')

    @JvmStatic
    @Throws(IOException::class)
    fun retry(context: Context, account: Account, request: AuthRequest, error: NotOkayException): AuthResponse {
        val message = error.message ?: throw error
        if (!supports(account, request) || message.field("Error") != MANAGEMENT_REQUIRED ||
            message.field("ErrorCode") != SUPERVISION || !hasFamilyLink(context)) throw error

        val manager = AccountManager.get(context)
        val state = manager.getUserData(account, KEY_FAMILY_LINK)
        if (state == PENDING) throw error
        // A temporary lookup failure should not erase the user's confirmation.
        if (state != CONFIRMED || !(isSupervised(context, account) ?: throw error)) {
            manager.setUserData(account, KEY_FAMILY_LINK, PENDING)
            context.sendAccountActionNotification(account, FamilyLinkActivity.createIntent(context, account))
            throw error
        }

        // Play services owns the supervised registration. microG's separate check-in is not enrolled.
        request.androidIdHex = null
        val response = request.response
        if (!isConfirmed(context, account)) throw error
        return response
    }
}
