/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mdisync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.os.Parcel
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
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
import org.microg.gms.common.PackageUtils
import org.microg.gms.mdisync.proto.MdiSyncMergedPerson
import org.microg.gms.mdisync.proto.MdiSyncPersonMetadata
import org.microg.gms.mdisync.proto.MdiSyncPersonName
import org.microg.gms.mdisync.proto.MdiSyncPersonPhoto
import org.microg.gms.mdisync.proto.MdiSyncPhotoMetadata
import org.microg.gms.mdisync.proto.MdiSyncProfileEntry
import org.microg.gms.mdisync.proto.MdiSyncProfileResponse
import org.microg.gms.people.OwnerProfileHelper
import org.microg.gms.people.OwnerProfileSnapshot
import org.microg.gms.utils.warnOnTransactionIssues

private const val TAG = "MdiSyncService"

private val MDI_SYNC_FEATURES = arrayOf(
    Feature("mdisync_gis_backend", 1L),
    Feature("mdisync_profile_backend", 1L)
)

class MdiSyncService : BaseService(TAG, GmsService.MDI_SYNC) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, request.packageName)
        val account = request.account
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage, account=${account?.name}")
        val binder = MdiSyncServiceImpl(this, account, lifecycle).asBinder()
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = MDI_SYNC_FEATURES }
        )
    }
}

internal class MdiSyncServiceImpl(
    private val context: Context,
    private val requestedAccount: Account?,
    override val lifecycle: Lifecycle
) : IMdiSyncService.Stub(), LifecycleOwner {

    override fun sync(callbacks: IMdiSyncCallbacks?, request: SyncRequest?, callerInfo: CallerInfo?) {
        lifecycleScope.launch(Dispatchers.IO) {
            if (callbacks == null) return@launch
            val account = resolveAccount()
            if (account == null) {
                Log.w(TAG, "sync: no matching account for requested=${requestedAccount?.name}")
                runCatching { callbacks.onSyncComplete(Status(CommonStatusCodes.SIGN_IN_REQUIRED, "No account"), null) }
                return@launch
            }

            try {
                val snapshot = OwnerProfileHelper.getOrRefreshSnapshot(context, account)
                val gaiaId = snapshot?.gaiaId
                    ?: AccountManager.get(context).getUserData(account, "GoogleUserId")?.takeIf { it.isNotEmpty() }
                val bytes = buildProfileResponseBytes(account, snapshot, gaiaId)
                Log.d(TAG, "sync: delivering ${bytes.size} bytes for ${account.name} (avatar=${!snapshot?.avatarUrl.isNullOrEmpty()})")
                callbacks.onSyncComplete(Status.SUCCESS, SyncResult(bytes))
            } catch (e: Exception) {
                Log.w(TAG, "sync failed for ${account.name}", e)
                runCatching { callbacks.onSyncComplete(Status.INTERNAL_ERROR, null) }
            }
        }
    }

    private fun resolveAccount(): Account? {
        val target = requestedAccount ?: return null
        val am = AccountManager.get(context)
        val accounts = am.getAccountsByType(target.type.ifEmpty { AuthConstants.DEFAULT_ACCOUNT_TYPE })
        return accounts.firstOrNull { it.name.equals(target.name, ignoreCase = true) }
    }

    private fun buildProfileResponseBytes(
        account: Account,
        snapshot: OwnerProfileSnapshot?,
        gaiaId: String?
    ): ByteArray {
        val displayName = snapshot?.displayName ?: account.name.substringBefore('@')
        val meta = MdiSyncPhotoMetadata(primary = true, verified = true)

        val nameProto = MdiSyncPersonName(
            metadata = meta,
            displayName = displayName,
            givenName = snapshot?.givenName,
            familyName = snapshot?.familyName
        )

        val photos = snapshot?.avatarUrl?.takeIf { it.isNotEmpty() }?.let { url ->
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
            names = listOf(nameProto),
            photos = photos
        )

        return MdiSyncProfileResponse(
            entries = listOf(MdiSyncProfileEntry(person = person))
        ).encode()
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
