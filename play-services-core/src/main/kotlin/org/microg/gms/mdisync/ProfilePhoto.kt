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

package org.microg.gms.mdisync

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume

private const val TAG = "ProfilePhoto"

internal object ProfilePhoto {
    const val MAX_BYTES = 1024 * 1024
    private const val MAX_SIDE = 1536
    private val hosts = Regex("lh[1-6]\\.googleusercontent\\.com")

    // Only Google image hosts are allowed and TLS verifies them, so the resolved address does not
    // matter. VPN apps often resolve hosts to a reserved address. A configured proxy is used.
    private val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(6, SECONDS)
            .connectTimeout(3, SECONDS)
            .readTimeout(4, SECONDS)
            .build()
    }

    internal fun allowed(url: HttpUrl): Boolean =
        url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
                hosts.matches(url.host) && url.fragment == null

    suspend fun download(url: String, calls: Call.Factory = client): ByteArray? = withTimeoutOrNull(7_000) {
        var next = url.toHttpUrlOrNull() ?: return@withTimeoutOrNull null
        repeat(3) {
            if (!allowed(next)) {
                Log.w(TAG, "Photo host not supported: ${next.host}")
                return@withTimeoutOrNull null
            }
            val result = fetch(calls.newCall(Request.Builder().url(next).build())) ?: return@withTimeoutOrNull null
            val redirect = result.redirect ?: return@withTimeoutOrNull result.bytes
            next = next.resolve(redirect) ?: return@withTimeoutOrNull null
        }
        null
    }

    private data class Result(val redirect: String? = null, val bytes: ByteArray? = null)

    private suspend fun fetch(call: Call): Result? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "Photo download failed", e)
                continuation.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.isRedirect) return@use Result(redirect = it.header("Location"))
                        val body = it.body ?: return@use null
                        val source = body.source()
                        if (it.code != 200 || body.contentLength() > MAX_BYTES || source.request(MAX_BYTES + 1L)) {
                            Log.w(TAG, "Photo not usable, code=${it.code} length=${body.contentLength()}")
                            return@use null
                        }
                        Result(bytes = source.readByteArray())
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "Photo download failed", e)
                    null
                }
                continuation.resume(result)
            }
        })
    }

    fun valid(bytes: ByteArray): Boolean = try {
        decode(bytes)
    } catch (e: Exception) {
        // Platform codecs may throw on malformed input even during the bounds pass.
        Log.w(TAG, "Photo is not a valid image", e)
        false
    }

    private fun decode(bytes: ByteArray): Boolean {
        if (bytes.size !in 1..MAX_BYTES) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..MAX_SIDE || bounds.outHeight !in 1..MAX_SIDE) {
            Log.w(TAG, "Photo not usable, type=${bounds.outMimeType} size=${bounds.outWidth}x${bounds.outHeight}")
            return false
        }
        // Decode everything, so a damaged image is not published. Any format the platform can
        // decode is fine, and animated profile photos show the first frame.
        val bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                require(info.size.width in 1..MAX_SIDE && info.size.height in 1..MAX_SIDE)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        }
        bitmap.recycle()
        return true
    }
}
