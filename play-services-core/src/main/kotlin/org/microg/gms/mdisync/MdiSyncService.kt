/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.os.RemoteException
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.mdisync.CallerInfo
import com.google.android.gms.mdisync.SyncRequest
import com.google.android.gms.mdisync.SyncResult
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks
import com.google.android.gms.mdisync.internal.IMdiSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.auth.AuthConstants
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageUtils
import org.microg.gms.mdisync.proto.MdiSyncFieldMetadata
import org.microg.gms.mdisync.proto.MdiSyncMergedPerson
import org.microg.gms.mdisync.proto.MdiSyncPersonMetadata
import org.microg.gms.mdisync.proto.MdiSyncPersonName
import org.microg.gms.mdisync.proto.MdiSyncPersonPhoto
import org.microg.gms.mdisync.proto.MdiSyncProfileEntry
import org.microg.gms.mdisync.proto.MdiSyncProfileResponse
import org.microg.gms.people.OwnerProfileSnapshot
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "MdiSyncService"

/**
 * [SyncRequest.operationType] of the only supported operation: load the profile of the account.
 * 2 and 3 upload a changed name or photo, 4 belongs to mdisync_gis_backend.
 */
private const val OPERATION_PROFILE_FORCE_SYNC = 1

// If a feature is missing here, clients ask to update Google Play services and wait up to two minutes
// before they give up. Both are listed, so that an unsupported operation fails right away instead.
private val MDI_SYNC_FEATURES = arrayOf(
    Feature("mdisync_gis_backend", 1L),
    Feature("mdisync_profile_backend", 1L)
)

class MdiSyncService : BaseService(TAG, GmsService.MDI_SYNC) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, request.packageName)
        if (callingPackage == null || !PackageUtils.callerHasGooglePackagePermission(this, GooglePackagePermission.OWNER)) {
            Log.w(TAG, "No access for $callingPackage, lacks permission.")
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        val account = request.account
        val binder = MdiSyncServiceImpl(this, callingPackage, account, lifecycle).asBinder()
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = MDI_SYNC_FEATURES }
        )
    }
}

internal class MdiSyncServiceImpl(
    private val context: Context,
    private val callingPackage: String,
    private val requestedAccount: Account?,
    override val lifecycle: Lifecycle,
    private val store: ProfileStore = ProfileStore.shared,
    private val callingUid: Int = Binder.getCallingUid()
) : IMdiSyncService.Stub(), LifecycleOwner {

    override fun sync(callbacks: IMdiSyncCallbacks?, request: SyncRequest?, callerInfo: CallerInfo?) {
        if (callbacks == null) return
        if (Binder.getCallingUid() != callingUid ||
            context.packageManager.getPackagesForUid(callingUid)?.contains(callingPackage) != true ||
            !PackageUtils.callerHasGooglePackagePermission(context, GooglePackagePermission.OWNER)) {
            Log.w(TAG, "sync: no access for $callingPackage")
            callbacks.complete(Status(CommonStatusCodes.DEVELOPER_ERROR))
            return
        }
        if (request?.operationType != OPERATION_PROFILE_FORCE_SYNC) {
            Log.w(TAG, "Not yet implemented: sync operation ${request?.operationType}")
            callbacks.complete(Status(CommonStatusCodes.ERROR, "Operation not supported"))
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val account = resolveAccount()
                if (account == null) {
                    Log.w(TAG, "sync: no matching account")
                    callbacks.complete(Status(CommonStatusCodes.SIGN_IN_REQUIRED, "No account"))
                    return@launch
                }
                val response = store.sync(context, callingPackage, account)
                if (response == null) {
                    Log.w(TAG, "sync: no profile available")
                    callbacks.complete(Status(CommonStatusCodes.NETWORK_ERROR, "Profile not available"))
                    return@launch
                }
                callbacks.complete(Status.SUCCESS, SyncResult(response.encode()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "sync failed for $callingPackage", e)
                callbacks.complete(Status.INTERNAL_ERROR)
            }
        }
    }

    private fun IMdiSyncCallbacks.complete(status: Status, result: SyncResult? = null) {
        try {
            onSyncComplete(status, result)
        } catch (e: RemoteException) {
            Log.w(TAG, "sync: callback failed", e)
        }
    }

    private fun resolveAccount(): Account? {
        val target = requestedAccount ?: return null
        val am = AccountManager.get(context)
        val type = target.type.ifEmpty { AuthConstants.DEFAULT_ACCOUNT_TYPE }
        if (type != AuthConstants.DEFAULT_ACCOUNT_TYPE) return null
        val accounts = am.getAccountsByType(type)
        return accounts.firstOrNull { it.name == target.name }
            ?: accounts.singleOrNull { it.name.equals(target.name, ignoreCase = true) }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}

internal fun buildProfileResponse(snapshot: OwnerProfileSnapshot): MdiSyncProfileResponse {
    val gaiaId = snapshot.gaiaId
    val meta = MdiSyncFieldMetadata(primary = true)

    val names = snapshot.displayName?.let { displayName ->
        listOf(
            MdiSyncPersonName(
                metadata = meta,
                displayName = displayName,
                givenName = snapshot.givenName,
                familyName = snapshot.familyName
            )
        )
    }.orEmpty()

    val photos = snapshot.avatarUrl?.let { url ->
        listOf(
            MdiSyncPersonPhoto(
                metadata = meta,
                url = url,
                isDefault = false
            )
        )
    }.orEmpty()

    val person = MdiSyncMergedPerson(
        personId = gaiaId,
        metadata = gaiaId?.let { MdiSyncPersonMetadata(ownerId = it) },
        names = names,
        photos = photos
    )

    return MdiSyncProfileResponse(
        entries = listOf(MdiSyncProfileEntry(person = person))
    )
}
