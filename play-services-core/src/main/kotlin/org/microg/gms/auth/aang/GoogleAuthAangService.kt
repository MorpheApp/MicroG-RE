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
import android.os.Build.VERSION.SDK_INT
import android.os.Parcel
import android.util.Base64
import android.util.Log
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
import org.microg.gms.auth.capabilities.HasCapabilitiesResult
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageSpoofUtils
import org.microg.gms.common.PackageUtils
import org.microg.gms.ui.UnpackingRedirectActivity
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "GoogleAuthAangService"

// Only list what IGoogleAuthAangService implements. A client that finds embedded_reauth, remove_account_api or
// commit_transient_account_api here calls methods that do not exist and never gets an answer.
private val AANG_FEATURES = arrayOf(
    Feature("google_auth_api", 1L),
    Feature("sync_account_state_api", 1L)
)

class GoogleAuthAangService : BaseService(TAG, GmsService.GOOGLE_AUTH_AANG) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, request.packageName)
            ?: run {
                callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, null)
                return
            }
        val hasAccountPermission = PackageUtils.callerHasGooglePackagePermission(this, GooglePackagePermission.ACCOUNT)
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage, hasAccountPermission=$hasAccountPermission")
        val binder = GoogleAuthAangServiceImpl(this, callingPackage, hasAccountPermission, lifecycle).asBinder()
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
    private val hasAccountPermission: Boolean,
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
                val accounts = accountsForCaller(accountType, callingPid, callingUid)
                if (accounts.isEmpty() && !hasAccountPermission && !hasGetAccountsPermission(callingPid, callingUid)) {
                    callbacks?.onFetchAccountsComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing GET_ACCOUNTS permission"),
                        null
                    )
                    return@launch
                }

                val googleAccounts = accounts.map { account ->
                    GoogleAccount(readGaiaId(account) ?: account.name, account.type, account.name)
                }
                Log.d(TAG, "fetchAccounts: caller=$callingPackage type=$accountType count=${googleAccounts.size}")
                callbacks?.onFetchAccountsComplete(Status.SUCCESS, FetchAccountsResult(googleAccounts, null))
            } catch (e: Exception) {
                Log.w(TAG, "fetchAccounts failed for $callingPackage", e)
                deliver("fetchAccounts") { callbacks?.onFetchAccountsComplete(Status.INTERNAL_ERROR, null) }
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
                deliver("getToken") {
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

                val targetPkg = checkTargetPackage(request.callingPackage, callingUid, callingPid)
                val effectiveScope = if (scope == AuthConstants.SCOPE_OAUTH2) AuthConstants.SCOPE_EM_OP_PRO else scope
                val authManager = AuthManager(context, localAccount.name, targetPkg, effectiveScope).apply {
                    setAccountType(localAccount.type)
                    setDelegation(request.delegationTypeCode, request.delegateeUserId)
                    setOauth2Foreground(if (request.handleNotification) "0" else "1")
                }
                // Request the token as the calling app, like AuthManagerServiceImpl does. With the identity of
                // Play services, Google would issue tokens to any app without asking the user.
                val res = authManager.requestAuthWithBackgroundResolution(false)
                if (!res.auth.isNullOrEmpty()) {
                    val grantedScopes = if (effectiveScope.startsWith(AuthConstants.SCOPE_OAUTH2)) {
                        (res.grantedScopes ?: effectiveScope.removePrefix(AuthConstants.SCOPE_OAUTH2))
                            .split(' ')
                            .filter { it.isNotEmpty() }
                    } else emptyList()
                    val metadata = Oauth2TokenMetadata(
                        res.expiry.takeIf { it > 0L },
                        grantedScopes
                    )
                    Log.d(TAG, "getToken: issued token for ${localAccount.name} to $targetPkg")
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status.SUCCESS,
                        GetTokenResponse(res.auth, metadata),
                        ErrorDetails(false, false)
                    )
                } else {
                    val pi = buildConsentPendingIntent(targetPkg, localAccount, effectiveScope, res.consentDataBase64, callingUid, callingPid)
                    Log.d(TAG, "getToken: NeedPermission for ${localAccount.name} / $targetPkg")
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.SIGN_IN_REQUIRED, "NeedPermission", pi),
                        null,
                        ErrorDetails(true, false)
                    )
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "getToken denied for ${targetAccount.name} / $callingPackage", e)
                deliver("getToken") {
                    callbacks?.onGetTokenWithErrorDetailsComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Access denied"),
                        null,
                        ErrorDetails(false, false)
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "getToken failed for ${targetAccount.name} / $callingPackage", e)
                deliver("getToken") {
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
                deliver("clearToken") { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing token")) }
                return@launch
            }
            try {
                accountManager.invalidateAuthToken(AuthConstants.DEFAULT_ACCOUNT_TYPE, token)
                Log.d(TAG, "clearToken: invalidated token for $callingPackage")
                callback?.onResult(Status.SUCCESS)
            } catch (e: Exception) {
                Log.w(TAG, "clearToken failed for $callingPackage", e)
                deliver("clearToken") { callback?.onResult(Status.INTERNAL_ERROR) }
            }
        }
    }

    override fun hasCapabilities(callbacks: IGoogleAuthAangCallbacks?, request: HasCapabilitiesRequest?) {
        lifecycleScope.launch(Dispatchers.IO) {
            // Same requirement as IAuthManagerService.hasCapabilities
            if (!hasAccountPermission) {
                Log.w(TAG, "hasCapabilities: denied for $callingPackage")
                deliver("hasCapabilities") {
                    callbacks?.onHasCapabilitiesComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing google package permission"),
                        HasCapabilitiesResult.VIS_DENIED
                    )
                }
                return@launch
            }
            val googleAccount = request?.account
            val capabilities = request?.capabilities?.filter { it.isNotBlank() }.orEmpty()
            if (googleAccount == null || googleAccount.name.isNullOrEmpty() || capabilities.isEmpty()) {
                deliver("hasCapabilities") {
                    callbacks?.onHasCapabilitiesComplete(
                        Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid request"),
                        HasCapabilitiesResult.UNKNOWN
                    )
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
                deliver("hasCapabilities") { callbacks?.onHasCapabilitiesComplete(Status.INTERNAL_ERROR, HasCapabilitiesResult.UNKNOWN) }
            }
        }
    }

    override fun syncAccountState(callbacks: IGoogleAuthAangCallbacks?, request: SyncAccountStateRequest?) {
        val callingPid = Binder.getCallingPid()
        val callingUid = Binder.getCallingUid()
        lifecycleScope.launch(Dispatchers.IO) {
            val googleAccount = request?.account
            if (googleAccount == null || googleAccount.name.isNullOrEmpty()) {
                deliver("syncAccountState") {
                    callbacks?.onSyncAccountStateComplete(Status(CommonStatusCodes.DEVELOPER_ERROR, "Missing account"), null)
                }
                return@launch
            }
            try {
                // An account the caller may not see gets the same answer as an account that does not exist
                val accountType = googleAccount.type?.takeIf { it.isNotEmpty() } ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
                val isKnown = accountsForCaller(accountType, callingPid, callingUid)
                    .any { it.name.equals(googleAccount.name, ignoreCase = true) }
                if (!isKnown) {
                    callbacks?.onSyncAccountStateComplete(
                        Status.SUCCESS,
                        SyncAccountStateResponse(AccountData(false, true), null)
                    )
                    return@launch
                }

                // ProfileData seems to be a message to show for a restricted account, so there is none to send
                callbacks?.onSyncAccountStateComplete(
                    Status.SUCCESS,
                    SyncAccountStateResponse(AccountData(false, false), null)
                )
            } catch (e: Exception) {
                Log.w(TAG, "syncAccountState failed for ${googleAccount.name}", e)
                deliver("syncAccountState") { callbacks?.onSyncAccountStateComplete(Status.INTERNAL_ERROR, null) }
            }
        }
    }

    /**
     * Send a result to the client. Fails if the client is gone, which must not end the service.
     */
    private inline fun deliver(method: String, call: () -> Unit) {
        runCatching(call).onFailure { Log.w(TAG, "$method: could not send the result to $callingPackage", it) }
    }

    /**
     * The package a token is issued to. The caller controls [requestedPackage], so it has to belong to the caller.
     * A patched app may also send the original name it declares as its alias. That still resolves to the real
     * package, so permission is stored for the real app and AuthManager applies the alias itself.
     */
    private fun checkTargetPackage(requestedPackage: String?, callingUid: Int, callingPid: Int): String {
        if (requestedPackage.isNullOrEmpty()) return callingPackage
        if (requestedPackage == PackageSpoofUtils.spoofPackageName(context.packageManager, callingPackage)) return callingPackage
        return PackageUtils.getAndCheckPackageWithoutSpoofing(context, requestedPackage, callingUid, callingPid)
            ?: throw SecurityException("No package found for UID [$callingUid]")
    }

    /**
     * The account type comes from the caller. Same check as in AccountContentProvider, to not hand out accounts of
     * other authenticators that are visible to microG.
     */
    private fun isGoogleAccountType(accountType: String): Boolean =
        accountType == AuthConstants.DEFAULT_ACCOUNT_TYPE || accountType.startsWith(AuthConstants.DEFAULT_ACCOUNT_TYPE + ".")

    private fun findLocalAccount(name: String?, type: String?): Account? {
        if (name.isNullOrEmpty()) return null
        val accountType = type?.takeIf { it.isNotEmpty() } ?: AuthConstants.DEFAULT_ACCOUNT_TYPE
        if (!isGoogleAccountType(accountType)) return null
        return accountManager.getAccountsByType(accountType).firstOrNull {
            it.name.equals(name, ignoreCase = true)
        }
    }

    private fun hasGetAccountsPermission(callingPid: Int, callingUid: Int): Boolean =
        context.checkPermission(Manifest.permission.GET_ACCOUNTS, callingPid, callingUid) == PackageManager.PERMISSION_GRANTED

    /**
     * The accounts the caller may know about.
     */
    private fun accountsForCaller(accountType: String, callingPid: Int, callingUid: Int): List<Account> {
        if (!isGoogleAccountType(accountType)) return emptyList()
        if (hasAccountPermission) return accountManager.getAccountsByType(accountType).toList()
        val accounts = accountManager.getAccountsByTypeForPackage(accountType, callingPackage).toList()
        if (hasGetAccountsPermission(callingPid, callingUid)) return accounts
        // getAccountsByTypeForPackage also returns accounts with VISIBILITY_USER_MANAGED_NOT_VISIBLE, which is the
        // default for every app. Without a permission, only return what the user made visible.
        if (SDK_INT < 26) return emptyList()
        return accounts.filter {
            val visibility = accountManager.getAccountVisibility(it, callingPackage)
            visibility == AccountManager.VISIBILITY_VISIBLE || visibility == AccountManager.VISIBILITY_USER_MANAGED_VISIBLE
        }
    }

    private fun readGaiaId(account: Account): String? =
        accountManager.getUserData(account, AuthConstants.GOOGLE_USER_ID)?.takeIf { it.isNotEmpty() }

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
        packageName: String,
        account: Account,
        scope: String,
        consentDataBase64: String?,
        callingUid: Int,
        callingPid: Int
    ): PendingIntent {
        val intent = Intent(context, AskPermissionActivity::class.java).apply {
            putExtra(AccountManager.KEY_ANDROID_PACKAGE_NAME, packageName)
            putExtra(AccountManager.KEY_ACCOUNT_TYPE, account.type)
            putExtra(AccountManager.KEY_ACCOUNT_NAME, account.name)
            putExtra(AccountManager.KEY_AUTHTOKEN, scope)
            putExtra(AccountManager.KEY_CALLER_UID, callingUid)
            putExtra(AccountManager.KEY_CALLER_PID, callingPid)
            putExtra(AskPermissionActivity.EXTRA_FROM_ACCOUNT_MANAGER, false)
            if (consentDataBase64 != null) {
                try {
                    putExtra(AskPermissionActivity.EXTRA_CONSENT_DATA, Base64.decode(consentDataBase64, Base64.URL_SAFE))
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Can't decode consent data", e)
                }
            }
        }
        // Must be unique, or a second request replaces the extras of a consent that is still pending
        return UnpackingRedirectActivity.createUniquePendingIntent(context, intent)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
