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
import org.microg.gms.common.PackageUtils
import org.microg.gms.people.DatabaseHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage")
        val binder = InAppReachServiceImpl(this, lifecycle)
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = INAPP_REACH_FEATURES }
        )
    }
}

internal class InAppReachServiceImpl(
    private val context: Context,
    override val lifecycle: Lifecycle
) : Binder(), LifecycleOwner {

    companion object {
        private val listenersV1 = ConcurrentHashMap<String, IBinder>()
        private val listenersV2 = ConcurrentHashMap<String, IBinder>()
        private val accountResponsesV1 = ConcurrentHashMap<String, ByteArray>()
        private val accountResponsesV2 = ConcurrentHashMap<String, ByteArray>()

        private fun listenerMap(isV2: Boolean): ConcurrentHashMap<String, IBinder> =
            if (isV2) listenersV2 else listenersV1

        private fun responseMap(isV2: Boolean): ConcurrentHashMap<String, ByteArray> =
            if (isV2) accountResponsesV2 else accountResponsesV1

        private val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }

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
        runCatching { callback?.onResult(Status.SUCCESS) }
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
            map[listenerKey] = listener
            runCatching {
                listener.linkToDeath({ map.remove(listenerKey, listener) }, 0)
            }
            val responses = responseMap(isV2)
            if (responses.isNotEmpty()) {
                deliverToListener(listener, encodeAccountDataResponseStore(responses))
            }
            Log.d(TAG, "Registered InAppReach listener (v2=$isV2, key=$listenerKey, cached=${responses.size})")
        }
        runCatching { callback?.onResult(Status.SUCCESS) }
        return true
    }

    private fun handleUnregisterDataListener(data: Parcel, reply: Parcel?, isV2: Boolean): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        val listenerKey = data.readString().orEmpty()
        reply?.writeNoException()
        if (listenerKey.isNotEmpty()) {
            listenerMap(isV2).remove(listenerKey)
        }
        runCatching { callback?.onResult(Status.SUCCESS) }
        return true
    }

    private fun handleFetchData(data: Parcel, reply: Parcel?, isV2: Boolean): Boolean {
        data.enforceInterface(SERVICE_DESCRIPTOR)
        val callback = IStatusCallback.Stub.asInterface(data.readStrongBinder())
        val accountKey = data.readString().orEmpty()
        val requestBytes = data.createByteArray()
        if (isV2) data.readString()
        reply?.writeNoException()

        if (accountKey.isEmpty() || requestBytes == null) {
            runCatching { callback?.onResult(Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid request")) }
            return true
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val account = resolveAccount(accountKey)
            if (account == null) {
                Log.w(TAG, "Account not found for key=$accountKey (v2=$isV2)")
                runCatching { callback?.onResult(Status(CommonStatusCodes.SIGN_IN_REQUIRED, "Account not found")) }
                return@launch
            }
            try {
                val responseBytes = fetchNativeMobileData(account, requestBytes)
                if (responseBytes != null) {
                    val responses = responseMap(isV2)
                    responses[accountKey] = responseBytes
                    val storeBytes = encodeAccountDataResponseStore(responses)
                    val activeListeners = listenerMap(isV2).values.toList()
                    activeListeners.forEach { listener ->
                        deliverToListener(listener, storeBytes)
                    }
                    Log.d(
                        TAG,
                        "Fetched InAppReach data for ${account.name} (v2=$isV2, raw=${responseBytes.size}B, store=${storeBytes.size}B, listeners=${activeListeners.size})"
                    )
                }
                runCatching { callback?.onResult(Status.SUCCESS) }
            } catch (e: Exception) {
                Log.w(TAG, "Failed fetching InAppReach data for ${account.name}", e)
                runCatching { callback?.onResult(Status.INTERNAL_ERROR) }
            }
        }
        return true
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
        } catch (_: SecurityException) {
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

    private fun fetchNativeMobileData(account: Account, requestBytes: ByteArray): ByteArray? {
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
            .post(frame.toRequestBody("application/grpc".toMediaType()))
            .build()

        httpClient.newCall(httpRequest).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("gRPC HTTP ${response.code}")
            }
            val body = response.body?.bytes() ?: return null
            if (body.size < 5) {
                val grpcStatus = response.header("grpc-status")
                val grpcMsg = response.header("grpc-message")
                Log.w(TAG, "Empty gRPC body: grpc-status=$grpcStatus msg=$grpcMsg")
                return null
            }
            val compressed = body[0].toInt() and 0xFF
            val len = ((body[1].toInt() and 0xFF) shl 24) or
                ((body[2].toInt() and 0xFF) shl 16) or
                ((body[3].toInt() and 0xFF) shl 8) or
                (body[4].toInt() and 0xFF)
            if (len <= 0 || 5 + len > body.size) return null
            val raw = body.copyOfRange(5, 5 + len)
            return if (compressed == 1) {
                GZIPInputStream(ByteArrayInputStream(raw)).use { it.readBytes() }
            } else {
                raw
            }
        }
    }
}
