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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume

internal object ProfilePhoto {
    const val MAX_BYTES = 1024 * 1024
    private const val MAX_SIDE = 1536
    private val hosts = Regex("lh[1-6]\\.googleusercontent\\.com")

    // Proxy-side DNS cannot enforce the public-address filter. Decline those requests
    // instead of bypassing a configured proxy, including on redirects and pooled connections.
    internal fun directRoutes(uri: URI, selector: ProxySelector? = ProxySelector.getDefault()): List<Proxy> {
        val routes = try {
            selector?.select(uri)
        } catch (_: RuntimeException) {
            null
        }
        if (routes.isNullOrEmpty() || routes.any { it.type() != Proxy.Type.DIRECT }) throw IOException("No direct route")
        return routes
    }

    private val directOnly = object : ProxySelector() {
        override fun select(uri: URI) = directRoutes(uri)
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .proxySelector(directOnly)
            .addInterceptor {
                directRoutes(it.request().url.toUri())
                it.proceed(it.request())
            }
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    Dns.SYSTEM.lookup(hostname).filter(::isPublic).ifEmpty { throw UnknownHostException() }
            })
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(6, SECONDS)
            .connectTimeout(3, SECONDS)
            .readTimeout(4, SECONDS)
            .build()
    }

    internal fun isPublic(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val b = ip.address.map { it.toInt() and 255 }
        if (b.size == 16) {
            // Global unicast only. Exclude transition ranges (Teredo and 6to4).
            return b[0] in 32..63 && !(b[0] == 32 && (b[1] == 2 || b[1] == 1 && b[2] == 0 && b[3] == 0))
        }
        return b[0] in 1..223 && !(b[0] == 100 && b[1] in 64..127) &&
                !(b[0] == 198 && b[1] in 18..19) && !(b[0] == 192 && b[1] == 0)
    }

    internal fun allowed(url: HttpUrl): Boolean =
        url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
                hosts.matches(url.host) && url.fragment == null

    suspend fun download(url: String, calls: Call.Factory = client): ByteArray? = withTimeoutOrNull(7_000) {
        var next = url.toHttpUrlOrNull() ?: return@withTimeoutOrNull null
        repeat(3) {
            if (!allowed(next)) return@withTimeoutOrNull null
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
            override fun onFailure(call: Call, e: IOException) = continuation.resume(null)

            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        if (it.isRedirect) return@use Result(redirect = it.header("Location"))
                        val body = it.body ?: return@use null
                        if (it.code != 200 || body.contentLength() > MAX_BYTES) return@use null
                        val source = body.source()
                        if (source.request(MAX_BYTES + 1L)) return@use null
                        Result(bytes = source.readByteArray())
                    }
                } catch (_: IOException) {
                    null
                }
                continuation.resume(result)
            }
        })
    }

    fun valid(bytes: ByteArray): Boolean = try {
        decode(bytes)
    } catch (_: IOException) {
        false
    } catch (_: RuntimeException) {
        // Platform codecs may throw on malformed input even during the bounds pass.
        false
    }

    private fun decode(bytes: ByteArray): Boolean {
        if (bytes.size !in 12..MAX_BYTES) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..MAX_SIDE || bounds.outHeight !in 1..MAX_SIDE) return false
        // BitmapFactory can return a partial bitmap on truncated input.
        val data = ByteBuffer.wrap(bytes)
        val complete = when (bounds.outMimeType) {
            "image/jpeg" -> (data.getShort(bytes.size - 2).toInt() and 0xffff) == 0xffd9
            "image/png" -> data.getLong(bytes.size - 8) == 0x49454E44AE426082L // IEND + CRC
            "image/webp" -> data.order(ByteOrder.LITTLE_ENDIAN).getInt(4) == bytes.size - 8
            else -> false
        }
        if (!complete) return false
        val bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                require(info.size.width in 1..MAX_SIDE && info.size.height in 1..MAX_SIDE && !info.isAnimated)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        }
        bitmap.recycle()
        return true
    }
}
