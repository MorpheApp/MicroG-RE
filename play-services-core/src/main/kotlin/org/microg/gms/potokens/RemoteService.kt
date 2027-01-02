/*
 * Copyright 2026 Morphe.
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

package org.microg.gms.potokens

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.potokens.PoTokenResultWrap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.microg.gms.common.Constants
import org.microg.gms.common.PackageSpoofUtils
import org.microg.gms.profile.Build
import org.microg.gms.ui.updater.UpdateCheckScheduler
import org.microg.gms.utils.getCertificates
import java.nio.charset.StandardCharsets
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private const val CONNECTION_TIMEOUT_SECONDS = 5L // 5 Seconds.
private const val MORPHE_API_URL = "https://api.morphe.software/v2/microg_token"
private const val DAY_MILLISECONDS = 24 * 60 * 60 * 1000L

// Sent as the X-Morphe-Key header, a visible notice that the service is not for reuse.
//
// Forks and derivative works are not allowed to use this key or the Morphe API, and must remove both.
// The API is a private service that is only for official Morphe releases. It is not part of this code, so the
// Apache License gives no right to use it. See the NOTICE file.
private const val MORPHE_API_KEY = "Only for official Morphe releases. Use by any other app or service is not permitted."

// Increase together with a change of the API.
private const val CLIENT_VERSION = 1
private const val STATUS_OUTDATED = 426

// Also used if this version is outdated, as only an update can fix that.
private val MAX_RETRY_AFTER_MILLISECONDS = TimeUnit.DAYS.toMillis(1)

private const val MAX_CERTIFICATE_NAME_LENGTH = 200

private const val YOUTUBE_PACKAGE_NAME = "com.google.android.youtube"

class RemoteService(private val context: Context) {
    init {
        System.loadLibrary("pot")
    }

    private external fun nativeMintPoToken(inputData: ByteArray): ByteArray

    private external fun nativeCompleteRequest(body: ByteArray, identifier: ByteArray, day: Int): ByteArray

    private val attestation = MorpheAttestation()
    private val cache = MorpheTokenCache(context)

    /** For each package name. Uses the time of [SystemClock.elapsedRealtime]. */
    private val retryDelays = ConcurrentHashMap<String, ApiRetryDelay>()
    private val requestMutex = Mutex()

    /** Not the scope of the app that asks, as that one ends when the app has its token. */
    private val renewalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The token of the API. If the API cannot be used, it is the saved one if it still works, or a local one for YouTube.
     * It is empty if there is none, so the app sees that it has no token and offers to spoof the video streams instead.
     */
    suspend fun callPoToken(packageName: String, statement: String, inputData: ByteArray): ByteArray {
        Log.d(TAG, "callPoToken, pkg: $packageName")

        savedPoToken(packageName, statement, inputData)?.let { return it }

        // An app can ask again while it still waits, and then gets the token of the first request.
        requestMutex.withLock {
            savedPoToken(packageName, statement, inputData)?.let { return it }
            fetchAndSave(packageName, statement, inputData, isGivenToApp = true)?.let { return it }
        }

        cache.getUnexpired(packageName, inputData)?.let { poToken ->
            Log.d(TAG, "Using the saved PoToken until it expires")
            return poToken
        }
        if (PackageSpoofUtils.spoofPackageName(context.packageManager, packageName) == YOUTUBE_PACKAGE_NAME) {
            return createLocalPoToken(packageName, inputData)
        }
        return PoTokenResultWrap().encode()
    }

    private fun savedPoToken(packageName: String, statement: String, inputData: ByteArray): ByteArray? {
        val savedToken = cache.get(packageName, inputData) ?: return null
        Log.d(TAG, "Using the saved PoToken")
        if (savedToken.needsRenewal) renew(packageName, statement, inputData)
        return savedToken.bytes
    }

    /** Gets a new token for the next time the app asks, unless there already is a request. */
    private fun renew(packageName: String, statement: String, inputData: ByteArray) {
        renewalScope.launch {
            if (!requestMutex.tryLock()) return@launch
            try {
                Log.d(TAG, "Renewing the saved PoToken")
                fetchAndSave(packageName, statement, inputData, isGivenToApp = false)
            } finally {
                requestMutex.unlock()
            }
        }
    }

    private suspend fun fetchAndSave(
        packageName: String, statement: String, inputData: ByteArray, isGivenToApp: Boolean
    ): ByteArray? =
        fetch(packageName, statement, inputData).onSuccess { poToken ->
            Log.d(TAG, "PoToken fetched successfully")
            cache.put(packageName, inputData, poToken, isGivenToApp)
        }.onFailure { error ->
            Log.w(TAG, "Failed to fetch a PoToken", error)
        }.getOrNull()?.bytes

    /** Made without the API. Does not work in YouTube Music. */
    suspend fun createLocalPoToken(packageName: String, inputData: ByteArray): ByteArray =
        withContext(Dispatchers.Default) {
            Log.d(TAG, "Creating a local PoToken, pkg: $packageName")
            nativeMintPoToken(inputData)
        }

    private suspend fun fetch(packageName: String, statement: String, inputData: ByteArray): Result<MorpheToken> {
        val retryDelay = retryDelays.getOrPut(packageName) { ApiRetryDelay() }
        val waitTime = retryDelay.remaining(SystemClock.elapsedRealtime())
        if (waitTime > 0) {
            return Result.failure(Exception("The last request failed, not using the API for $waitTime ms"))
        }
        return request(packageName, statement, inputData, retryDelay).onSuccess { retryDelay.onSuccess() }
    }

    private suspend fun request(
        packageName: String, statement: String, inputData: ByteArray, retryDelay: ApiRetryDelay
    ): Result<MorpheToken> = withContext(Dispatchers.IO) {
        val response = try {
            val client = OkHttpClient.Builder()
                .connectTimeout(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(CONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

            val identifier = String(inputData, StandardCharsets.UTF_8)
            val day = (System.currentTimeMillis() / DAY_MILLISECONDS).toInt()
            val signing = attestation.signAsync(identifier, day)
            val unfinishedBody = JSONObject().apply {
                put("clientVersion", CLIENT_VERSION)
                put("packageName", packageName)
                put("certificateName", certificateName(packageName))
                put("statement", statement)
                put("identifier", identifier)
                put("day", day)
            }
            val body = nativeCompleteRequest(unfinishedBody.toString().toByteArray(), inputData, day)
            val jsonBody = JSONObject(String(body, StandardCharsets.UTF_8))
            attestation.addTo(jsonBody, signing)

            val jsonMediaType = "application/json; charset=utf-8".toMediaType()
            val request = Request.Builder()
                .url(MORPHE_API_URL)
                .apply {
                    addHeader("User-Agent", "GmsCore/${Constants.GMS_VERSION_CODE} (${Build.DEVICE} ${Build.ID}); gzip")
                }
                .addHeader("X-Morphe-Key", MORPHE_API_KEY)
                .addHeader("Content-Type", "application/json")
                .post(jsonBody.toString().toRequestBody(jsonMediaType))
                .build()
            client.newCall(request).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            retryDelay.onNoAnswer(SystemClock.elapsedRealtime())
            return@withContext Result.failure(e)
        }
        response.use { runCatching { parseToken(it, retryDelay) } }
    }

    /** The name in the signing certificate of an installed app, such as CN=Morphe, or empty if it cannot be read. */
    private fun certificateName(packageName: String): String = try {
        context.packageManager.getCertificates(packageName).firstOrNull()?.let {
            val certificate = CertificateFactory.getInstance("X.509").generateCertificate(it.bytes.inputStream())
            (certificate as X509Certificate).subjectX500Principal.name.take(MAX_CERTIFICATE_NAME_LENGTH)
        }.orEmpty()
    } catch (e: CertificateException) {
        Log.w(TAG, "Cannot read the signing certificate of $packageName", e)
        ""
    }

    /** @throws Exception If the API did not send a token. */
    private fun parseToken(response: Response, retryDelay: ApiRetryDelay): MorpheToken {
        try {
            if (!response.isSuccessful) {
                throw Exception("API is not available (status code: ${response.code}): ${response.body.string()}")
            }

            val responseBody = response.body.string()
            val json = JSONObject(responseBody)
            val poTokenHex = json.optString("pot")
            if (poTokenHex.isEmpty()) throw Exception("Empty response: $responseBody")
            return MorpheToken(poTokenHex.hexToByteArray(), parseExpiresTime(json.optString("expiresAt")))
        } catch (e: Exception) {
            val outdated = response.code == STATUS_OUTDATED
            retryDelay.onErrorAnswer(
                SystemClock.elapsedRealtime(),
                if (outdated) MAX_RETRY_AFTER_MILLISECONDS else parseRetryAfter(response.header("Retry-After"))
            )
            if (outdated) onOutdated()
            throw e
        }
    }

    private fun onOutdated() {
        Log.w(TAG, "The Morphe API needs a newer version of MicroG")
        UpdateCheckScheduler.checkNow(context)
    }

    /** The time in milliseconds, or 0 if the API did not say how long to wait. */
    private fun parseRetryAfter(seconds: String?): Long =
        TimeUnit.SECONDS.toMillis(seconds?.toLongOrNull() ?: 0).coerceIn(0, MAX_RETRY_AFTER_MILLISECONDS)

    /** The time in milliseconds since 1970, or 0 if it is not valid so the token is not used again. */
    private fun parseExpiresTime(text: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .parse(text)?.time ?: 0
    } catch (e: ParseException) {
        Log.w(TAG, "Invalid expiresAt", e)
        0
    }
}
