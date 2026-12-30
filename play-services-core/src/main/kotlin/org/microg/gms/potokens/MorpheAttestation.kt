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

import android.os.Build
import android.os.SystemClock
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

private const val KEY_STORE = "AndroidKeyStore"
private const val KEY_ALIAS = "morphe_api_attestation"

private const val CHALLENGE = "Morphe MicroG API"
private const val SIGNED_TEXT_PREFIX = "Morphe MicroG API"

private val KEY_LIFETIME_MILLISECONDS = TimeUnit.DAYS.toMillis(7)

// Certificates from the provisioning service of Android have this extension. Only these can be replaced.
// The others are from the factory, and stay the same for each new key.
private const val PROVISIONING_INFO_OID = "1.3.6.1.4.1.11129.2.1.30"

// Replace the key if a certificate expires sooner than this. Android uses the same certificates for a new key
// until they expire in less than 1 hour, so this must be shorter.
private val CERTIFICATE_REFRESH_MILLISECONDS = TimeUnit.MINUTES.toMillis(30)

// How often to check if the key has to be replaced. Must be shorter than the time above.
private val CHECK_MILLISECONDS = TimeUnit.MINUTES.toMillis(15)

// Creating a key can fail for a short time.
private val RETRY_MILLISECONDS = TimeUnit.MINUTES.toMillis(1)

private const val TIMEOUT_MILLISECONDS = 5_000L

/** Signs the requests to the Morphe API with a key of this app. */
class MorpheAttestation {
    private class AttestedKey(val privateKey: PrivateKey, val certificates: List<String>)

    private class State(val key: Result<AttestedKey>, val refreshTime: Long)

    // Not a child of the request, as a call to the key store cannot be cancelled.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var loading: Deferred<State>? = null

    // The result of the last time the key was loaded.
    @Volatile
    private var state: State? = null

    init {
        loadKeyIfNeeded()
    }

    /** Starts to sign a request. The result is a JSON field for [addTo]. */
    fun signAsync(identifier: String, day: Int): Deferred<Pair<String, Any>> {
        val loading = loadKeyIfNeeded()
        return scope.async {
            loading.await().key.mapCatching { key ->
                val signature = Signature.getInstance("SHA256withECDSA").run {
                    initSign(key.privateKey)
                    update("$SIGNED_TEXT_PREFIX|$day|$identifier".toByteArray())
                    sign()
                }
                "attestation" to JSONObject()
                    .put("chain", JSONArray(key.certificates))
                    .put("signature", signature.toBase64())
            }.getOrElse { ex ->
                Log.w(TAG, "Request has no attestation", ex)
                error(describe(ex))
            }
        }
    }

    /** Adds the result of [signAsync] to the body of the request. */
    suspend fun addTo(body: JSONObject, signing: Deferred<Pair<String, Any>>) {
        val (name, value) = withTimeoutOrNull(TIMEOUT_MILLISECONDS) { signing.await() }
            ?: error(if (state == null) "key is not ready" else "signing timed out")
                .also { Log.w(TAG, "Request has no attestation: ${it.second}") }
        body.put(name, value)
    }

    /** The key that is loading, or the last one if it does not have to be checked again yet. */
    @Synchronized
    private fun loadKeyIfNeeded(): Deferred<State> {
        loading?.let {
            val refreshTime = state?.refreshTime
            if (it.isActive || refreshTime != null && SystemClock.elapsedRealtime() < refreshTime) return it
        }
        return scope.async {
            val key = runCatching {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                    throw UnsupportedOperationException("Key attestation needs Android 7.0")
                }
                loadOrCreateKey()
            }.onFailure { ex -> Log.w(TAG, "Could not create an attested key", ex) }

            val refreshDelay = if (key.isSuccess) CHECK_MILLISECONDS else RETRY_MILLISECONDS
            State(key, SystemClock.elapsedRealtime() + refreshDelay).also { state = it }
        }.also { loading = it }
    }

    @RequiresApi(Build.VERSION_CODES.N)
    private fun loadOrCreateKey(): AttestedKey {
        val keyStore = KeyStore.getInstance(KEY_STORE).apply { load(null) }
        val age = keyStore.getCreationDate(KEY_ALIAS)?.let { System.currentTimeMillis() - it.time }
        if (age == null || age !in 0..KEY_LIFETIME_MILLISECONDS || hasExpiringCertificate(keyStore, age)) {
            val startTime = SystemClock.elapsedRealtime()
            createKey()
            Log.d(TAG, "Created an attested key in ${SystemClock.elapsedRealtime() - startTime} ms")
        }

        return AttestedKey(
            keyStore.getKey(KEY_ALIAS, null) as PrivateKey,
            keyStore.getCertificateChain(KEY_ALIAS).map { it.encoded.toBase64() }
        )
    }

    /** If the certificates of the key expire soon, and a new key can have newer ones. */
    private fun hasExpiringCertificate(keyStore: KeyStore, age: Long): Boolean {
        // A new key does not always have newer certificates, so do not try it each time.
        if (age < CERTIFICATE_REFRESH_MILLISECONDS) return false

        val certificates = keyStore.getCertificateChain(KEY_ALIAS).orEmpty().filterIsInstance<X509Certificate>()
        if (certificates.none { it.getExtensionValue(PROVISIONING_INFO_OID) != null }) return false

        val refreshTime = System.currentTimeMillis() + CERTIFICATE_REFRESH_MILLISECONDS
        return certificates.any { it.notAfter.time < refreshTime }
    }

    /** Replaces the key if there is one already. */
    @RequiresApi(Build.VERSION_CODES.N)
    private fun createKey() {
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(CHALLENGE.toByteArray())
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEY_STORE).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    private fun error(reason: String): Pair<String, Any> =
        "attestationError" to "Android ${Build.VERSION.SDK_INT}: $reason"

    /** The type of an exception and its causes, without the messages. */
    private fun describe(ex: Throwable) = generateSequence(ex) { it.cause }.take(5).joinToString(" < ") {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && it is KeyStoreException) {
            " ${it.numericErrorCode}"
        } else ""
        it.javaClass.simpleName + code
    }

    private fun ByteArray.toBase64() = Base64.encodeToString(this, Base64.NO_WRAP)
}
