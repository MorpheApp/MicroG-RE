/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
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
import org.microg.gms.mdisync.proto.MdiSyncProfileInfo
import org.microg.gms.mdisync.proto.MdiSyncProfileResponse
import org.microg.gms.people.OwnerProfileHelper
import org.microg.gms.people.OwnerProfileSnapshot
import org.microg.gms.utils.warnOnTransactionIssues
import java.io.File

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
        if (!PackageUtils.callerHasGooglePackagePermission(this, GooglePackagePermission.OWNER)) {
            Log.w(TAG, "No access for $callingPackage, lacks permission.")
            callback.onPostInitComplete(ConnectionResult.API_DISABLED_FOR_CONNECTION, null, null)
            return
        }
        val account = request.account
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage, account=${account?.name}")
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
    private val callingPackage: String?,
    private val requestedAccount: Account?,
    override val lifecycle: Lifecycle
) : IMdiSyncService.Stub(), LifecycleOwner {

    override fun sync(callbacks: IMdiSyncCallbacks?, request: SyncRequest?, callerInfo: CallerInfo?) {
        if (callbacks == null) return
        if (request?.operationType != OPERATION_PROFILE_FORCE_SYNC) {
            Log.w(TAG, "Not yet implemented: sync operation ${request?.operationType}")
            callbacks.complete(Status(CommonStatusCodes.ERROR, "Operation not supported"))
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val account = resolveAccount()
            if (account == null) {
                Log.w(TAG, "sync: no matching account for requested=${requestedAccount?.name}")
                callbacks.complete(Status(CommonStatusCodes.SIGN_IN_REQUIRED, "No account"))
                return@launch
            }

            try {
                val snapshot = OwnerProfileHelper.getOrRefreshSnapshot(context, account)
                if (snapshot == null) {
                    // Clients store a successful reply, so do not make up a profile.
                    Log.w(TAG, "sync: no profile available for ${account.name}")
                    callbacks.complete(Status(CommonStatusCodes.NETWORK_ERROR, "Profile not available"))
                    return@launch
                }
                val gaiaId = snapshot.gaiaId
                    ?: AccountManager.get(context).getUserData(account, "GoogleUserId")?.takeIf { it.isNotEmpty() }
                val response = buildProfileResponse(snapshot, gaiaId)
                val bytes = response.encode()
                writeProfileInfoToMobStore(account, response)
                Log.d(TAG, "sync: delivering ${bytes.size} bytes for ${account.name} (avatar=${snapshot.avatarUrl != null})")
                callbacks.complete(Status.SUCCESS, SyncResult(bytes))
            } catch (e: Exception) {
                Log.w(TAG, "sync failed for ${account.name}", e)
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
        val accounts = am.getAccountsByType(target.type.ifEmpty { AuthConstants.DEFAULT_ACCOUNT_TYPE })
        return accounts.firstOrNull { it.name.equals(target.name, ignoreCase = true) }
    }

    private fun buildProfileResponse(snapshot: OwnerProfileSnapshot, gaiaId: String?): MdiSyncProfileResponse {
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

    private fun writeProfileInfoToMobStore(account: Account, response: MdiSyncProfileResponse) {
        val pkg = callingPackage ?: return
        runCatching {
            val target = File(
                context.filesDir,
                "mobstore/$pkg/managed/mdisync/${account.type}:${account.name}/profilesync/public/profile_info.pb"
            )
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, "${target.name}.tmp")
            temp.writeBytes(MdiSyncProfileInfo(profile = response).encode())
            if (!temp.renameTo(target)) {
                target.writeBytes(temp.readBytes())
                temp.delete()
            }
        }.onFailure {
            Log.w(TAG, "Failed writing MobStore profile_info.pb for ${account.name}", it)
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
