/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth.aang

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Parcel
import android.util.Base64
import android.util.Log
import androidx.core.app.PendingIntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.auth.HasCapabilitiesRequest as LegacyHasCapabilitiesRequest
import com.google.android.gms.auth.aang.AccountData
import com.google.android.gms.auth.aang.ErrorDetails
import com.google.android.gms.auth.aang.FetchAccountsRequest
import com.google.android.gms.auth.aang.FetchAccountsResult
import com.google.android.gms.auth.aang.GetTokenRequest
import com.google.android.gms.auth.aang.GetTokenResponse
import com.google.android.gms.auth.aang.GoogleAccount
import com.google.android.gms.auth.aang.HasCapabilitiesRequest
import com.google.android.gms.auth.aang.Oauth2TokenMetadata
import com.google.android.gms.auth.aang.SyncAccountStateRequest
import com.google.android.gms.auth.aang.SyncAccountStateResponse
import com.google.android.gms.auth.aang.internal.IGoogleAuthAangCallbacks
import com.google.android.gms.auth.aang.internal.IGoogleAuthAangService
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.auth.AskPermissionActivity
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.capabilities.HasCapabilitiesHandler
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GoogleAuthAangService"

private val AANG_FEATURES = arrayOf(
    Feature("google_auth_api", 1L),
    Feature("sync_account_state_api", 1L),
    Feature("embedded_reauth", 1L),
    Feature("remove_account_api", 1L),
    Feature("commit_transient_account_api", 1L)
)

class GoogleAuthAangService : BaseService(TAG, GmsService.GOOGLE_AUTH_AANG) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, request.packageName)
            ?: run {
                callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, null)
                return
            }
        val extended = PackageUtils.callerHasExtendedAccess(this)
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage, extended=$extended")
        val binder = GoogleAuthAangServiceImpl(this, callingPackage, extended, lifecycle).asBinder()
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = AANG_FEATURES }
        )
    }
}

internal class GoogleAuthAangServiceImpl(
    private val context: Context,
    private val callingPackage: String,
    private val hasExtendedAccess: Boolean,
    override val lifecycle: Lifecycle
) : IGoogleAuthAangService.Stub(), LifecycleOwner {

    private val accountManager: AccountManager by lazy { AccountManager.get(context) }

    override fun fetchAccounts(callbacks: IGoogleAuthAangCallbacks?, request: FetchAccountsRequest?) {
        val callingPid = Binder.getCallingPid()
        val callingUid = Binder.getCallingUid()
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val accountType = request?.accountType?.takeIf { it.isNotEmpty() }
                    ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
                if (!canInspectAccounts(callingPid, callingUid, accountType)) {
                    callbacks?.onFetchAccountsComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing GET_ACCOUNTS permission"),
                        null
                    )
                    return@launch
                }

                val accounts = visibleAccounts(accountType)
                val googleAccounts = accounts.map { account ->
                    GoogleAccount(readGaiaId(account) ?: account.name, account.type, account.name)
                }
                Log.d(TAG, "fetchAccounts: caller=$callingPackage type=$accountType count=${googleAccounts.size}")
                callbacks?.onFetchAccountsComplete(Status.SUCCESS, FetchAccountsResult(googleAccounts, null))
            } catch (e: Exception) {
                Log.w(TAG, "fetchAccounts failed for $callingPackage", e)
                runCatching { callbacks?.onFetchAccountsComplete(Status.INTERNAL_ERROR, null) }
            }
        }
    }

    override fun getToken(callbacks: IGoogleAuthAangCallbacks?, request: GetTokenRequest?) {
        val callingPid = Binder.getCallingPid()
        val callingUid = Binder.getCallingUid()
        lifecycleScope.launch(Dispatchers.IO) {
            val targetAccount = request?.account
            val scope = resolveScope(request)
            if (targetAccount == null || targetAccount.name.isNullOrEmpty() || scope.isNullOrEmpty()) {
                runCatching {
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid GetTokenRequest"),
                        null,
                        ErrorDetails(false, false)
                    )
                }
                return@launch
            }

            try {
                val localAccount = findLocalAccount(targetAccount.name, targetAccount.type)
                if (localAccount == null) {
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.SIGN_IN_REQUIRED, "Unknown account"),
                        null,
                        ErrorDetails(true, false)
                    )
                    return@launch
                }

                val targetPkg = request.callingPackage?.takeIf { it.isNotEmpty() } ?: callingPackage
                val effectiveScope = if (scope == AuthConstants.SCOPE_OAUTH2) AuthConstants.SCOPE_EM_OP_PRO else scope
                val authManager = AuthManager(context, localAccount.name, targetPkg, effectiveScope).apply {
                    setAccountType(localAccount.type)
                    isGmsApp = true
                }
                val res = authManager.requestAuth(true)
                if (!res.auth.isNullOrEmpty()) {
                    val grantedScopes = effectiveScope.removePrefix(AuthConstants.SCOPE_OAUTH2)
                        .split(' ')
                        .filter { it.isNotEmpty() }
                    val metadata = Oauth2TokenMetadata(
                        res.expiry.takeIf { it > 0L },
                        grantedScopes
                    )
                    Log.d(TAG, "getToken: issued token for ${localAccount.name} to $callingPackage")
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status.SUCCESS,
                        GetTokenResponse(res.auth, metadata),
                        ErrorDetails(false, false)
                    )
                } else {
                    val pi = buildConsentPendingIntent(localAccount, effectiveScope, res.consentDataBase64, callingUid, callingPid)
                    Log.d(TAG, "getToken: NeedPermission for ${localAccount.name} / $callingPackage")
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.SIGN_IN_REQUIRED, "NeedPermission", pi),
                        null,
                        ErrorDetails(true, false)
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "getToken failed for ${targetAccount.name} / $callingPackage", e)
                runCatching {
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.NETWORK_ERROR, e.message ?: "Auth error"),
                        null,
                        ErrorDetails(false, true)
                    )
                }
            }
        }
    }

    override fun clearToken(callback: IStatusCallback?, token: String?) {
        lifecycleScope.launch(Dispatchers.IO) {
            if (token.isNullOrEmpty()) {
                runCatching { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing token")) }
                return@launch
            }
            try {
                accountManager.invalidateAuthToken(AuthConstants.DEFAULT_ACCOUNT_TYPE, token)
                Log.d(TAG, "clearToken: invalidated token for $callingPackage")
                callback?.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                Log.w(TAG, "clearToken failed for $callingPackage", e)
                runCatching { callback?.onResult(Status.INTERNAL_ERROR) }
            }
        }
    }

    override fun hasCapabilities(callbacks: IGoogleAuthAangCallbacks?, request: HasCapabilitiesRequest?) {
        lifecycleScope.launch(Dispatchers.IO) {
            val googleAccount = request?.account
            val capabilities = request?.capabilities?.filter { it.isNotBlank() }.orEmpty()
            if (googleAccount == null || googleAccount.name.isNullOrEmpty() || capabilities.isEmpty()) {
                runCatching {
                    callbacks?.onHasCapabilitiesComplete(Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid request"), 3)
                }
                return@launch
            }
            try {
                val accountType = googleAccount.type?.takeIf { it.isNotEmpty() } ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
                val androidAccount = Account(googleAccount.name, accountType)
                val legacyRequest = LegacyHasCapabilitiesRequest().apply {
                    this.account = androidAccount
                    this.capabilities = capabilities.toTypedArray()
                }
                val result = HasCapabilitiesHandler(context).handle(legacyRequest)
                Log.d(TAG, "hasCapabilities(${googleAccount.name}, $capabilities) = $result")
                callbacks?.onHasCapabilitiesComplete(Status.SUCCESS, result)
            } catch (e: Exception) {
                Log.w(TAG, "hasCapabilities failed for ${googleAccount.name}", e)
                runCatching { callbacks?.onHasCapabilitiesComplete(Status.INTERNAL_ERROR, 3) }
            }
        }
    }

    override fun syncAccountState(callbacks: IGoogleAuthAangCallbacks?, request: SyncAccountStateRequest?) {
        lifecycleScope.launch(Dispatchers.IO) {
            val googleAccount = request?.account
            if (googleAccount == null || googleAccount.name.isNullOrEmpty()) {
                runCatching {
                    callbacks?.onSyncAccountStateComplete(Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing account"), null)
                }
                return@launch
            }
            try {
                val localAccount = findLocalAccount(googleAccount.name, googleAccount.type)
                if (localAccount == null) {
                    callbacks?.onSyncAccountStateComplete(
                        Status.SUCCESS,
                        SyncAccountStateResponse(AccountData(false, true), null)
                    )
                    return@launch
                }

                // Wire tx 4/5 AccountData + ProfileData encodes restriction status & optional localized UI message;
                // no custom restriction message means the account has no capability restriction.
                callbacks?.onSyncAccountStateComplete(
                    Status.SUCCESS,
                    SyncAccountStateResponse(AccountData(false, false), null)
                )
            } catch (e: Exception) {
                Log.w(TAG, "syncAccountState failed for ${googleAccount.name}", e)
                runCatching { callbacks?.onSyncAccountStateComplete(Status.INTERNAL_ERROR, null) }
            }
        }
    }

    private fun findLocalAccount(name: String?, type: String?): Account? {
        if (name.isNullOrEmpty()) return null
        val accountType = type?.takeIf { it.isNotEmpty() } ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
        return accountManager.getAccountsByType(accountType).firstOrNull {
            it.name.equals(name, ignoreCase = true)
        }
    }

    private fun canInspectAccounts(callingPid: Int, callingUid: Int, accountType: String): Boolean {
        if (hasExtendedAccess) return true
        if (context.checkPermission(Manifest.permission.GET_ACCOUNTS, callingPid, callingUid) == PackageManager.PERMISSION_GRANTED) {
            return true
        }
        return accountManager.getAccountsByTypeForPackage(accountType, callingPackage).isNotEmpty()
    }

    private fun visibleAccounts(accountType: String): Array<Account> {
        if (hasExtendedAccess) return accountManager.getAccountsByType(accountType)
        val byPkg = accountManager.getAccountsByTypeForPackage(accountType, callingPackage)
        return if (byPkg.isNotEmpty()) byPkg else accountManager.getAccountsByType(accountType)
    }

    private fun readGaiaId(account: Account): String? =
        accountManager.getUserData(account, "GoogleUserId")?.takeIf { it.isNotEmpty() }

    private fun resolveScope(request: GetTokenRequest?): String? {
        if (request == null) return null
        request.oauth2Scopes?.takeIf { it.isNotEmpty() }?.let {
            return AuthConstants.SCOPE_OAUTH2 + it.joinToString(" ")
        }
        request.webLoginUrls?.takeIf { it.isNotEmpty() }?.let {
            return "weblogin:" + it.joinToString(" ")
        }
        request.clientLoginScopes?.takeIf { it.isNotEmpty() }?.let {
            return it.first()
        }
        request.oauth2TokenIdScopes?.takeIf { it.isNotEmpty() }?.let {
            return "audience:server:client_id:" + it.joinToString(" ")
        }
        return null
    }

    private fun buildConsentPendingIntent(
        account: Account,
        scope: String,
        consentDataBase64: String?,
        callingUid: Int,
        callingPid: Int
    ): PendingIntent? {
        val intent = Intent(context, AskPermissionActivity::class.java).apply {
            putExtra(AccountManager.KEY_ANDROID_PACKAGE_NAME, callingPackage)
            putExtra(AccountManager.KEY_ACCOUNT_TYPE, account.type)
            putExtra(AccountManager.KEY_ACCOUNT_NAME, account.name)
            putExtra(AccountManager.KEY_AUTHTOKEN, scope)
            putExtra(AskPermissionActivity.EXTRA_FROM_ACCOUNT_MANAGER, false)
            putExtra("callerUid", callingUid)
            putExtra("callerPid", callingPid)
            consentDataBase64?.let { raw ->
                runCatching { putExtra(AskPermissionActivity.EXTRA_CONSENT_DATA, Base64.decode(raw, Base64.URL_SAFE)) }
            }
        }
        return PendingIntentCompat.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT, false)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
