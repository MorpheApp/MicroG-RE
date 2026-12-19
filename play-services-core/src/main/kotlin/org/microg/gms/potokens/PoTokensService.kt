/*
 * SPDX-FileCopyrightText: 2024 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.potokens

import android.os.Binder
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.potokens.PoToken
import com.google.android.gms.potokens.internal.IPoTokensService
import com.google.android.gms.potokens.internal.ITokenCallbacks
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.profile.ProfileManager
import org.microg.gms.utils.singleInstanceOf

private val FEATURES = arrayOf(Feature("PO_TOKENS", 1))

class PoTokensService : BaseService(TAG, GmsService.PO_TOKENS) {

    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        Log.d(TAG, "PoTokensApiService handleServiceRequest")
        // Resolve the real package while still on the incoming Binder transaction.
        val uid = Binder.getCallingUid()
        val caller = PoTokenCaller(uid, request.packageName, packageManager.getPackagesForUid(uid))
        ProfileManager.ensureInitialized(this)
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            // RE changes start
            PoTokensServiceImpl(caller, singleInstanceOf { PoTokenHelper(applicationContext) }, lifecycle),
            // RE changes end
            ConnectionInfo().apply { features = FEATURES }
        )
    }
}


internal class PoTokensServiceImpl(
    private val caller: PoTokenCaller,
    private val helper: PoTokenHelper,
    override val lifecycle: Lifecycle
) : IPoTokensService.Stub(), LifecycleOwner {

    override fun responseStatus(call: IStatusCallback, code: Int) {
        Log.e(TAG, "responseStatus success")
        call.onResult(Status.SUCCESS)
    }

    override fun responseStatusToken(call: ITokenCallbacks, i: Int, bArr: ByteArray) {
        caller.checkUid(Binder.getCallingUid())
        lifecycleScope.launchWhenStarted {
            Log.d(TAG, "responseStatusToken start")
            runCatching {
                val bytes = helper.callPoToken(caller.packageName, bArr)
                Log.d(TAG, "responseStatusToken result: ${bytes.size}")
                call.responseToken(Status.SUCCESS, PoToken(bytes))
            // RE changes start
            }.onFailure { e ->
                // Always answer, so the caller never waits forever for a token
                Log.w(TAG, "responseStatusToken failed", e)
                runCatching { call.responseToken(Status(CommonStatusCodes.INTERNAL_ERROR), null) }
            }
            // RE changes end
            Log.d(TAG, "responseStatusToken end")
        }
    }

}
