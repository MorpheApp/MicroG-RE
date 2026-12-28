/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.inappreach

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.microg.gms.BaseService
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.common.Constants
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageUtils
import org.microg.gms.people.DatabaseHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

private const val TAG = "InAppReachService"
private const val SERVICE_DESCRIPTOR = "com.google.android.gms.inappreach.internal.IInAppReachService"
private const val LISTENER_DESCRIPTOR = "com.google.android.gms.inappreach.internal.IOnAccountDataResponseListener"
private const val GRPC_ENDPOINT =
    "https://ogads-pa.googleapis.com/google.internal.onegoogle.asyncdata.v1.AsyncDataService/GetNativeMobileData"
private const val OAUTH_SCOPE = "oauth2:https://www.googleapis.com/auth/onegoogle.api"
private const val GRPC_STATUS_OK = "0"
private const val GRPC_STATUS_UNAUTHENTICATED = "16"

private val INAPP_REACH_FEATURES = arrayOf(
    Feature("account_health_alerts", 1L),
    Feature("account_messages", 1L),
    Feature("account_data_response", 1L),
    Feature("account_data_response_v2", 1L),
    Feature("inappreach_redesign", 1L),
    Feature("inappreach_report_interaction", 1L)
)

class InAppReachService : BaseService(TAG, GmsService.INAPP_REACH) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackage(this, request.packageName)
            ?: throw IllegalArgumentException("Missing package name")
        // This service hands out account data that is fetched with the credentials of Play services
        PackageUtils.assertGooglePackagePermission(this, GooglePackagePermission.OWNER)
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage")
        val binder = InAppReachServiceImpl(this, lifecycle, Binder.getCallingUid())
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = INAPP_REACH_FEATURES }
        )
    }
}

private class DataListener(
    val binder: IBinder,
    private val onDied: (DataListener) -> Unit
) : IBinder.DeathRecipient {
    override fun binderDied() = onDied(this)
}

private class CallerData {
    val listenersV1 = ConcurrentHashMap<String, DataListener>()
    val listenersV2 = ConcurrentHashMap<String, DataListener>()
    val accountResponsesV1 = ConcurrentHashMap<String, ByteArray>()
    val accountResponsesV2 = ConcurrentHashMap<String, ByteArray>()
}

internal class InAppReachServiceImpl(
    private val context: Context,
    override val lifecycle: Lifecycle,
    callingUid: Int
) : Binder(), LifecycleOwner {

    companion object {
        // Clients unbind between calls and expect their listener to stay registered, so this has to
        // outlive the service. It is kept per calling app, because the listener keys and the requests
        // are chosen by the client.
        private val callerDataByUid = ConcurrentHashMap<Int, CallerData>()

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }

    private val callerData = callerDataByUid.getOrPut(callingUid) { CallerData() }

    private fun listenerMap(isV2: Boolean): ConcurrentHashMap<String, DataListener> =
        if (isV2) callerData.listenersV2 else callerData.listenersV1

    private fun responseMap(isV2: Boolean): ConcurrentHashMap<String, ByteArray> =
        if (isV2) callerData.accountResponsesV2 else callerData.accountResponsesV1

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(SERVICE_DESCRIPTOR)
            return true
        }
        return when (code) {
            1, 7 -> handleStub(data, reply, stringCount = 1, hasBinder = true)
            2, 6, 8 -> handleStub(data, reply, stringCount = 1)
            3 -> handleStub(data, reply)
            4 -> handleStub(data, reply, stringCount = 2)
            5, 9, 10, 14, 18 -> handleStub(data, reply, hasBytes = true)
            11 -> handleRegisterDataListener(data, reply, isV2 = false)
            12 -> handleUnregisterDataListener(data, reply, isV2 = false)
            13 -> handleFetchData(data, reply, isV2 = false)
            15 -> handleRegisterDataListener(data, reply, isV2 = true)
            16 -> handleUnregisterDataListener(data, reply, isV2 = true)
            17 -> handleFetchData(data, reply, isV2 = true)
            else -> {
                Log.d(TAG, "onTransact [unknown]: code=$code")
                super.onTransact(code, data, reply, flags)
            }
        }
    }

    private fun handleStub(
        data: Parcel,
        reply: Parcel?,
        stringCount: Int = 0,
        hasBytes: Boolean = false,
        hasBinder: Boolean = false
    ): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        repeat(stringCount) { data.readString() }
        if (hasBytes) data.createByteArray()
        if (hasBinder) data.readStrongBinder()
        reply?.writeNoException()
        notifyStatus(callback, Status.SUCCESS)
        return true
    }

    private fun handleRegisterDataListener(data: Parcel, reply: Parcel?, isV2: Boolean): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        val listenerKey = data.readString().orEmpty()
        val listener = data.readStrongBinder()
        reply?.writeNoException()

        if (listener != null && listenerKey.isNotEmpty()) {
            val map = listenerMap(isV2)
            val dataListener = DataListener(listener) { map.remove(listenerKey, it) }
            try {
                listener.linkToDeath(dataListener, 0)
            } catch (e: RemoteException) {
                Log.w(TAG, "InAppReach listener is already gone (v2=$isV2, key=$listenerKey)", e)
                return true
            }
            map.put(listenerKey, dataListener)?.let { it.binder.unlinkToDeath(it, 0) }
            val responses = responseMap(isV2)
            dropRemovedAccounts(responses)
            if (responses.isNotEmpty()) {
                deliverToListener(listener, encodeAccountDataResponseStore(responses))
            }
            Log.d(TAG, "Registered InAppReach listener (v2=$isV2, key=$listenerKey, cached=${responses.size})")
        }
        notifyStatus(callback, Status.SUCCESS)
        return true
    }

    private fun handleUnregisterDataListener(data: Parcel, reply: Parcel?, isV2: Boolean): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        val listenerKey = data.readString().orEmpty()
        reply?.writeNoException()
        if (listenerKey.isNotEmpty()) {
            listenerMap(isV2).remove(listenerKey)?.let { it.binder.unlinkToDeath(it, 0) }
        }
        notifyStatus(callback, Status.SUCCESS)
        return true
    }

    private fun handleFetchData(data: Parcel, reply: Parcel?, isV2: Boolean): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        val accountKey = data.readString().orEmpty()
        val requestBytes = data.createByteArray()
        val languageTag = if (isV2) data.readString() else null
        reply?.writeNoException()

        if (accountKey.isEmpty() || requestBytes == null) {
            notifyStatus(callback, Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid request"))
            return true
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val account = resolveAccount(accountKey)
            if (account == null) {
                Log.w(TAG, "Account not found for key=$accountKey (v2=$isV2)")
                notifyStatus(callback, Status(CommonStatusCodes.SIGN_IN_REQUIRED, "Account not found"))
                return@launch
            }
            try {
                val responseBytes = fetchNativeMobileData(account, requestBytes, languageTag)
                if (responseBytes != null) {
                    val responses = responseMap(isV2)
                    responses[accountKey] = responseBytes
                    dropRemovedAccounts(responses)
                    val storeBytes = encodeAccountDataResponseStore(responses)
                    val activeListeners = listenerMap(isV2).values.toList()
                    activeListeners.forEach { listener ->
                        deliverToListener(listener.binder, storeBytes)
                    }
                    Log.d(
                        TAG,
                        "Fetched InAppReach data for ${account.name} (v2=$isV2, raw=${responseBytes.size}B, store=${storeBytes.size}B, listeners=${activeListeners.size})"
                    )
                }
                notifyStatus(callback, Status.SUCCESS)
            } catch (e: Exception) {
                Log.w(TAG, "Failed fetching InAppReach data for ${account.name}", e)
                notifyStatus(callback, Status.INTERNAL_ERROR)
            }
        }
        return true
    }

    private fun notifyStatus(callback: IStatusCallback?, status: Status) {
        try {
            callback?.onResult(status)
        } catch (e: Exception) {
            Log.w(TAG, "InAppReach status callback is unavailable", e)
        }
    }

    private fun dropRemovedAccounts(responses: MutableMap<String, ByteArray>) {
        responses.keys.removeAll { resolveAccount(it) == null }
    }

    private fun encodeAccountDataResponseStore(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((accountKey, responseBytes) in entries) {
            val keyBytes = accountKey.toByteArray(Charsets.UTF_8)
            val entryValue = ByteArrayOutputStream().apply {
                writeBytesField(1, keyBytes)
                writeBytesField(2, responseBytes)
            }.toByteArray()
            val mapEntry = ByteArrayOutputStream().apply {
                writeBytesField(1, keyBytes)
                writeBytesField(2, entryValue)
            }.toByteArray()
            out.writeBytesField(1, mapEntry)
        }
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeBytesField(fieldNumber: Int, value: ByteArray) {
        writeVarint((fieldNumber shl 3) or 2)
        writeVarint(value.size)
        write(value)
    }

    private fun ByteArrayOutputStream.writeVarint(value: Int) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        write(v and 0x7F)
    }

    private fun deliverToListener(listener: IBinder, payload: ByteArray) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInterfaceToken(LISTENER_DESCRIPTOR)
            parcel.writeByteArray(payload)
            listener.transact(1, parcel, null, FLAG_ONEWAY)
        } catch (e: Exception) {
            Log.w(TAG, "Failed delivering InAppReach payload to listener", e)
        } finally {
            parcel.recycle()
        }
    }

    private fun resolveAccount(accountOrGaia: String): Account? {
        val accounts = try {
            AccountManager.get(context).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
        } catch (e: SecurityException) {
            Log.w(TAG, "Not allowed to list accounts", e)
            emptyArray()
        }
        if ('@' in accountOrGaia) {
            return accounts.firstOrNull { it.name.equals(accountOrGaia, ignoreCase = true) }
        }
        var resolvedName: String? = null
        val db = DatabaseHelper(context)
        try {
            db.owners.use { cursor ->
                val nameIdx = cursor.getColumnIndex("account_name")
                val gaiaIdx = cursor.getColumnIndex("gaia_id")
                while (cursor.moveToNext()) {
                    if (gaiaIdx >= 0 && cursor.getString(gaiaIdx) == accountOrGaia && nameIdx >= 0) {
                        resolvedName = cursor.getString(nameIdx)
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed resolving Gaia ID from DatabaseHelper", e)
        } finally {
            db.close()
        }
        return resolvedName?.let { name ->
            accounts.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
    }

    private fun fetchNativeMobileData(account: Account, requestBytes: ByteArray, languageTag: String?): ByteArray? {
        val authManager = AuthManager(context, account.name, Constants.GMS_PACKAGE_NAME, OAUTH_SCOPE)
        authManager.packageSignature = Constants.GMS_PACKAGE_SIGNATURE_SHA1
        val token = authManager.requestAuth(false).auth
            ?: throw IllegalStateException("Missing OAuth token for $OAUTH_SCOPE")

        val frame = ByteBuffer.allocate(5 + requestBytes.size).apply {
            put(0.toByte())
            putInt(requestBytes.size)
            put(requestBytes)
        }.array()

        val httpRequest = Request.Builder()
            .url(GRPC_ENDPOINT)
            .header("Content-Type", "application/grpc")
            .header("TE", "trailers")
            .header("Authorization", "Bearer $token")
            .apply { if (!languageTag.isNullOrEmpty()) header("Accept-Language", languageTag) }
            .post(frame.toRequestBody("application/grpc".toMediaType()))
            .build()

        httpClient.newCall(httpRequest).execute().use { response ->
            val body = response.body?.bytes() ?: ByteArray(0)
            // gRPC reports errors as HTTP 200. The status is in the trailers, or in the headers if
            // there is no message.
            val grpcStatus = response.trailers()["grpc-status"] ?: response.header("grpc-status")
            if (response.code == HTTP_UNAUTHORIZED || grpcStatus == GRPC_STATUS_UNAUTHENTICATED) {
                authManager.invalidateAuthToken(token)
            }
            if (!response.isSuccessful || grpcStatus != GRPC_STATUS_OK) {
                val grpcMessage = response.trailers()["grpc-message"] ?: response.header("grpc-message")
                throw IOException("gRPC HTTP ${response.code}, grpc-status=$grpcStatus, grpc-message=$grpcMessage")
            }
            if (body.size < 5) throw IOException("gRPC response has no message")
            val compressed = body[0].toInt() and 0xFF
            val len = ByteBuffer.wrap(body, 1, 4).int
            if (len < 0 || len > body.size - 5) throw IOException("gRPC message is truncated")
            if (len == 0) return null
            val raw = body.copyOfRange(5, 5 + len)
            return if (compressed == 1) {
                GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
            } else {
                raw
            }
        }
    }
}
