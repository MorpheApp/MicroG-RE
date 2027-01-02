// Morphe MicroG specific changes
/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.phenotype

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AuthenticatorException
import android.accounts.OperationCanceledException
import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
// Morphe MicroG changes start
import java.util.Locale
// Morphe MicroG changes end
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
// Morphe MicroG changes start
import org.microg.gms.checkin.LastCheckinInfo
// Morphe MicroG changes end
import org.microg.gms.profile.Build
import org.microg.gms.profile.ProfileManager
import androidx.core.content.edit
import com.google.android.gms.BuildConfig

internal class PhenotypeSyncClient(private val context: Context) {

    companion object {
        private const val TAG = "PhenotypeSyncClient"

        private const val PRIMARY_URL = "https://www.googleapis.com/experimentsandconfigs/v1/getExperimentsAndConfigs"
        private const val AUTH_SCOPE = "oauth2:https://www.googleapis.com/auth/experimentsandconfigs"
        private const val PSEUDONYMOUS_ID_PREFS = "PseudonymousIdIntentService"
        private const val PSEUDONYMOUS_ID_KEY = "pseudonymousId"

        @JvmStatic
        fun accounts(context: Context): List<Account> {
            val types = buildSet {
                if (context.packageManager.hasSystemFeature("cn.google")) add("cn.google")
                else {
                    add("com.google")
                    add("com.google.work")
                }
                add(BuildConfig.BASE_PACKAGE_NAME)
            }
            return try {
                AccountManager.get(context).accounts.filter { it.type in types }.distinctBy { it.name }
            } catch (_: SecurityException) {
                Log.w(TAG, "Device accounts are unavailable")
                emptyList()
            }
        }

        private const val TOKEN_TIMEOUT_SECONDS = 10L

        /**
         * Limits the time of the whole request, because the device stays awake for it. HttpURLConnection cannot do
         * that: it tries every address of the host in turn, each with the full timeout, which adds up to minutes
         * on a network that blocks Google.
         */
        private val httpClient by lazy {
            OkHttpClient.Builder()
                .dns(object : Dns {
                    // Two addresses of each IP version. If these do not answer, the others are most likely blocked too.
                    override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname)
                        .groupBy { it.javaClass }.values.flatMap { it.take(2) }
                })
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
        }

        private const val USER_AGENT_FORMAT = "GoogleAuth/1.4 (%s %s); gzip"
    }

    data class SyncResult(
        val response: SyncResponse?,
        val retryDelaySeconds: Int,
        val httpStatusCode: Int,
        val request: SyncRequest? = null,
        val registrationRevisions: Map<String, Long> = emptyMap(),
        val users: List<String> = emptyList(),
        val unavailableAccounts: Int = 0
    ) {
        val isSuccess: Boolean get() = httpStatusCode in 200..299 && response != null
    }

    @SuppressLint("MissingPermission")
    fun sync(
        packages: List<PackageInfo>,
        reason: FetchReason,
        user: String? = null
    ): SyncResult {
        val manager = AccountManager.get(context)
        val available = if (user == "") emptyList() else accounts(context)
        val requested = if (user == null) listOf("") + available.map { it.name } else listOf(user)
        val credentials = linkedMapOf<Account, String>()
        var unavailable = 0
        for (name in requested) {
            if (name.isEmpty()) continue
            val account = available.find { it.name == name }
            val token = if (account == null) null else try {
                // Like blockingGetAuthToken(), which has no timeout
                manager.getAuthToken(account, AUTH_SCOPE, null, false, null, null)
                    .getResult(TOKEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)?.getString(AccountManager.KEY_AUTHTOKEN)
            } catch (_: IOException) {
                Log.w(TAG, "Account credential temporarily unavailable")
                null
            } catch (_: AuthenticatorException) {
                Log.w(TAG, "Account credential unavailable")
                null
            } catch (_: OperationCanceledException) {
                Log.w(TAG, "Account credential request canceled or timed out")
                null
            }
            if (token.isNullOrEmpty()) unavailable++ else credentials[requireNotNull(account)] = token
        }
        val users = requested.filter { name -> name.isEmpty() || credentials.keys.any { it.name == name } }
        if (users.isEmpty()) return SyncResult(null, 0, 401, unavailableAccounts = unavailable)
        val snapshot = buildSyncRequest(packages, reason, users)
        val request = snapshot.request
        val result = syncInternal(request, credentials.values.joinToString("+"))
        val invalid = if (result.httpStatusCode == 401) credentials.keys.toList()
        else result.response?.failedAccounts.orEmpty().mapNotNull { credentials.keys.elementAtOrNull(it) }
        for (account in invalid) {
            try {
                manager.invalidateAuthToken(account.type, credentials.getValue(account))
            } catch (_: SecurityException) {
                Log.w(TAG, "Rejected account credential could not be invalidated")
            }
        }
        return result.copy(
            request = request, registrationRevisions = snapshot.registrationRevisions,
            users = users, unavailableAccounts = unavailable
        )
    }

    private fun syncInternal(
        request: SyncRequest,
        authToken: String
    ): SyncResult {
        val fetchReason = request.fetchReason?.value ?: FetchReason.UNSPECIFIED.value
        val apiVersion = request.apiVersion ?: 0
        val body = ByteArrayOutputStream()
        GZIPOutputStream(body).use { it.write(request.encode()) }

        val httpRequest = Request.Builder()
            .url("$PRIMARY_URL?r=$fetchReason&c=$apiVersion")
            .header("Content-Encoding", "gzip")
            .header("User-Agent", USER_AGENT_FORMAT.format(Build.DEVICE, Build.ID))
            .apply { if (authToken.isNotEmpty()) header("Authorization", "Bearer $authToken") }
            .post(body.toByteArray().toRequestBody("application/x-protobuf".toMediaType()))
            .build()

        httpClient.newCall(httpRequest).execute().use { httpResponse ->
            val responseCode = httpResponse.code
            Log.d(TAG, "Response code: $responseCode")
            val retryAfter = httpResponse.header("Retry-After")?.toIntOrNull() ?: 0

            if (responseCode !in 200..299) {
                return SyncResult(null, retryAfter, responseCode)
            }

            val response = SyncResponse.ADAPTER.decode(httpResponse.body!!.source())
            updatePseudonymousId(request.clientInfo?.deviceState, response.deviceState)

            return SyncResult(
                response = response,
                retryDelaySeconds = retryAfter,
                httpStatusCode = responseCode
            )
        }
    }

    private fun buildSyncRequest(
        packages: List<PackageInfo>, fetchReason: FetchReason,
        users: List<String>
    ): PhenotypeDatabase.SyncRequestSnapshot {
        // Morphe MicroG changes start
        ProfileManager.ensureInitialized(context)
        val androidId = LastCheckinInfo.read(context).androidId
        val locale = Locale.getDefault()
        val deviceConfig = PhenotypeDeviceConfig.Builder().apply {
            if (androidId != 0L) androidId(androidId)
            sdkVersion(android.os.Build.VERSION.SDK_INT)
            model(Build.MODEL)
            product(Build.PRODUCT)
            buildId(Build.ID)
            applicationBuild("0") // Play Services sends 0 here, its version is in gmsVersionCode
            hardware(Build.HARDWARE)
            device(Build.DEVICE)
            localeLanguage(locale.language)
            localeCountry(locale.country)
            manufacturer(Build.MANUFACTURER)
            brand(Build.BRAND)
            board(Build.BOARD)
            radio(Build.RADIO)
            fingerprint(Build.FINGERPRINT)
            gmsVersionCode(getGmsVersionCode())
            buildType(Build.TYPE)
        }.build()
        // Morphe MicroG changes end

        val syncInfo = SyncInfo.Builder()
            .syncType(4)
            .deviceConfig(deviceConfig)
            .build()

        val snapshot = PhenotypeDatabase.getInstance(context).createSyncRequest(
            packages.associate { it.configPackageName to it.version }, users, fetchReason
        )
        val request = snapshot.request
        val clientInfo = requireNotNull(request.clientInfo).newBuilder()
            .syncInfo(syncInfo)
            .deviceState(readPseudonymousId())
            .build()

        return snapshot.copy(
            request = request.newBuilder()
                .clientInfo(clientInfo)
                .apiVersion(1)
                .build()
        )
    }

    private fun readPseudonymousId(): String? = context.getSharedPreferences(PSEUDONYMOUS_ID_PREFS, Context.MODE_PRIVATE)
        .getString(PSEUDONYMOUS_ID_KEY, null)?.takeIf { it.isNotEmpty() }

    private fun updatePseudonymousId(expected: String?, value: String?) {
        if (value.isNullOrEmpty()) return
        val checked = if (value.length >= 2 && value.first() == '"' && value.last() == '"')
            value.substring(1, value.lastIndex) else value
        if (checked.any { it.code !in 0x21..0x7e || it == '"' || it == ',' || it == ';' || it == '\\' }) {
            Log.w(TAG, "Ignoring invalid pseudonymous ID from server")
            return
        }
        val preferences = context.getSharedPreferences(PSEUDONYMOUS_ID_PREFS, Context.MODE_PRIVATE)
        synchronized(preferences) {
            if (preferences.getString(PSEUDONYMOUS_ID_KEY, null) == expected) {
                preferences.edit(commit = true) { putString(PSEUDONYMOUS_ID_KEY, value) }
            }
        }
    }

    data class PackageInfo(
        val configPackageName: String,
        val version: Long
    )

    private fun getGmsVersionCode(): Int {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.versionCode
        } catch (_: Exception) {
            0
        }
    }
}
