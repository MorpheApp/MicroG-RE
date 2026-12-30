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

package org.microg.gms.accountaction

import android.accounts.Account
import android.accounts.AccountManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager.CERT_INPUT_SHA256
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
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthPrefs
import org.microg.gms.auth.AuthRequest
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.Constants.GOOGLE_GMS_PACKAGE_NAME
import org.microg.gms.common.NotOkayException
import org.microg.gms.ui.buildAlertDialog
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val GOOGLE_ACCOUNT_TYPE = "com.google"
private const val STATE_CHOOSING_ACCOUNT = "choosing"

class FamilyLinkActivity : AppCompatActivity() {

    private lateinit var account: Account
    private var isChoosingAccount = false

    private val accountPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        isChoosingAccount = false
        if (result.resultCode != RESULT_OK) return@registerForActivityResult finish()

        val accountType = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE)
        val accountName = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
        if (accountType != GOOGLE_ACCOUNT_TYPE || !account.name.equals(accountName, ignoreCase = true)) {
            return@registerForActivityResult showConfirmationError()
        }

        lifecycleScope.launch {
            if (!FamilyLink.confirm(this@FamilyLinkActivity, account)) return@launch showConfirmationError()
            cancelAccountNotificationChannel(account)
            setResult(RESULT_OK)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val accountName = intent.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return finish()
        account = Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        if (!FamilyLink.hasSupervisor(this)) return finish()
        isChoosingAccount = savedInstanceState?.getBoolean(STATE_CHOOSING_ACCOUNT) == true
        if (isChoosingAccount) return

        buildAlertDialog()
            .setTitle(R.string.auth_family_link_title)
            .setMessage(getString(R.string.auth_family_link_message, accountName))
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .setPositiveButton(R.string.credentials_assisted_choose_account_label) { _, _ ->
                // Android can hide the Google account from MicroG until the user selects it here.
                val pickerIntent = AccountManager.newChooseAccountIntent(
                    null,
                    listOf(Account(accountName, GOOGLE_ACCOUNT_TYPE)),
                    arrayOf(GOOGLE_ACCOUNT_TYPE),
                    null, null, null, null
                )
                isChoosingAccount = true
                accountPicker.launch(pickerIntent)
            }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_CHOOSING_ACCOUNT, isChoosingAccount)
    }

    private fun showConfirmationError() {
        buildAlertDialog()
            .setMessage(getString(R.string.auth_family_link_mismatch, account.name))
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { finish() }
            .show()
    }

    companion object {
        @JvmStatic
        fun createIntent(context: Context, account: Account) =
            Intent(context, FamilyLinkActivity::class.java).putExtra(AccountManager.KEY_ACCOUNT_NAME, account.name)
    }
}

internal object FamilyLink {
    private const val SUPERVISOR_PACKAGE = "com.google.android.gms.supervision"
    private val SUPERVISOR_CERT_SHA256 =
        "84ce21fa4f621e838cbc8c4d2cd6010fec19afdcb4978926a3f1fd37a3ae1676".hexToByteArray()
    private val PLAY_SERVICES_CERT_SHA256 =
        "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83".hexToByteArray()

    private const val THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED = "ThirdPartyDeviceManagementRequired"
    private const val SUPERVISION_DM = "SupervisionDM"
    private const val FEATURE_SUPERVISED_ACCOUNT = "service_usm"
    private const val FEATURE_CHILD_ACCOUNT = "service_uca"

    private const val KEY_FAMILY_LINK = "familyLink"
    private const val PENDING = "pending"
    private const val CONFIRMED = "confirmed"

    private fun requiresSupervision(status: String?, reason: String?): Boolean =
        status == THIRD_PARTY_DEVICE_MANAGEMENT_REQUIRED && reason == SUPERVISION_DM

    @JvmStatic
    fun shouldConfirmAtLogin(context: Context, response: AuthResponse): Boolean =
        requiresSupervision(response.dmStatus, response.dmReason) &&
                AuthPrefs.shouldIncludeAndroidId(context) && hasSupervisor(context)

    @JvmStatic
    fun isConfirmationPending(context: Context, account: Account): Boolean =
        AccountManager.get(context).getUserData(account, KEY_FAMILY_LINK) == PENDING &&
                AuthPrefs.shouldIncludeAndroidId(context) && hasSupervisor(context)

    @ChecksSdkIntAtLeast(api = 28)
    fun hasSupervisor(context: Context): Boolean {
        if (SDK_INT < 28) return false
        val policy = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!policy.isProfileOwnerApp(SUPERVISOR_PACKAGE)) return false

        val pm = context.packageManager
        if (!pm.hasSigningCertificate(SUPERVISOR_PACKAGE, SUPERVISOR_CERT_SHA256, CERT_INPUT_SHA256)) return false
        if (!pm.hasSigningCertificate(GOOGLE_GMS_PACKAGE_NAME, PLAY_SERVICES_CERT_SHA256, CERT_INPUT_SHA256)) return false
        return AccountManager.get(context).authenticatorTypes.any {
            it.type == GOOGLE_ACCOUNT_TYPE && it.packageName == GOOGLE_GMS_PACKAGE_NAME
        }
    }

    private fun isAccountSupervised(context: Context, account: Account): Boolean? {
        val manager = AccountManager.get(context)
        return try {
            if (!hasSupervisor(context)) return false
            val googleAccount = manager.getAccountsByType(GOOGLE_ACCOUNT_TYPE)
                .singleOrNull { account.name.equals(it.name, ignoreCase = true) } ?: return false

            fun hasFeature(feature: String) =
                manager.hasFeatures(googleAccount, arrayOf(feature), null, null).getResult(5, TimeUnit.SECONDS)

            hasFeature(FEATURE_SUPERVISED_ACCOUNT) || hasFeature(FEATURE_CHILD_ACCOUNT)
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify Family Link supervision", e)
            null
        }
    }

    suspend fun confirm(context: Context, account: Account): Boolean {
        val supervised = withContext(Dispatchers.IO) { isAccountSupervised(context, account) }
        if (supervised != true) return false
        AccountManager.get(context).setUserData(account, KEY_FAMILY_LINK, CONFIRMED)
        return true
    }

    @JvmStatic
    fun isConfirmed(context: Context, account: Account): Boolean =
        AccountManager.get(context).getUserData(account, KEY_FAMILY_LINK) == CONFIRMED &&
                isAccountSupervised(context, account) == true

    @JvmStatic
    fun supports(account: Account, request: AuthRequest): Boolean {
        if (SDK_INT < 28 || account.type != AuthConstants.DEFAULT_ACCOUNT_TYPE) return false
        if (request.androidIdHex.isNullOrEmpty() || request.androidIdHex == "0") return false
        if (request.delegationType != null || request.delegateeUserId != null) return false
        if (request.app.isNullOrBlank()) return false

        if (request.includeGrantedScopes != null || request.oauth2Prompt != null) return false
        if (request.oauth2IncludeEmail != null || request.oauth2IncludeProfile != null) return false
        if (request.tokenRequestOptions != null || request.itCaveatTypes != null) return false
        if (!request.dynamicFields.isNullOrEmpty()) return false

        val service = request.service ?: return false
        return (service.startsWith(AuthConstants.SCOPE_OAUTH2) || service.startsWith("weblogin:")) &&
                service.substringAfter(':').isNotBlank()
    }

    private fun String.errorField(key: String) =
        lineSequence().singleOrNull { it.startsWith("$key=") }?.substringAfter('=')

    @JvmStatic
    @Throws(IOException::class)
    fun retry(context: Context, account: Account, request: AuthRequest, error: NotOkayException): AuthResponse {
        val message = error.message ?: throw error
        if (!supports(account, request)) throw error
        if (!requiresSupervision(message.errorField("Error"), message.errorField("ErrorCode"))) throw error
        if (!hasSupervisor(context)) throw error

        val manager = AccountManager.get(context)
        val state = manager.getUserData(account, KEY_FAMILY_LINK)
        if (state == PENDING) throw error

        // If Android can't tell us whether the account is still supervised, fail this
        // request and keep the user's confirmation for the next one.
        val confirmed = state == CONFIRMED && (isAccountSupervised(context, account) ?: throw error)
        if (!confirmed) {
            manager.setUserData(account, KEY_FAMILY_LINK, PENDING)
            context.sendAccountActionNotification(account, FamilyLinkActivity.createIntent(context, account))
            throw error
        }

        // Even on a supervised device, Google can reject a token request that includes
        // MicroG's device ID and accept the same request without it.
        request.androidIdHex = null
        val response = request.response
        if (!isConfirmed(context, account)) throw error
        return response
    }
}
