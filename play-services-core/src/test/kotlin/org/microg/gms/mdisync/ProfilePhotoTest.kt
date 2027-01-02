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

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ProfilePhotoTest {
    private val url = "https://lh3.googleusercontent.com/a/sample"

    @Test
    fun onlyPublicAddressesAndControlledOrigins() {
        for (invalid in listOf("http://lh3.googleusercontent.com/a", "https://lh3.googleusercontent.com.example/",
                "https://user@lh3.googleusercontent.com/", "https://localhost/", "https://127.0.0.1/",
                "https://lh3.googleusercontent.com:444/", "https://elsewhere.googleusercontent.com/")) {
            assertFalse(ProfilePhoto.allowed(invalid.toHttpUrl()))
        }
        for (ip in listOf("127.0.0.1", "0.0.0.0", "10.0.0.1", "192.168.1.1", "172.16.0.1",
                "100.64.1.1", "169.254.169.254", "::1", "fe80::1", "fd00::1", "::ffff:127.0.0.1")) {
            assertFalse(ProfilePhoto.isPublic(InetAddress.getByName(ip)))
        }
        assertTrue(ProfilePhoto.isPublic(InetAddress.getByName("8.8.8.8")))
        assertTrue(ProfilePhoto.isPublic(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun neverFallBackToDirectWhenProxySelected() {
        val uri = URI(url)
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.invalid", 8888))
        var routes = listOf(Proxy.NO_PROXY)
        val selector = object : ProxySelector() {
            override fun select(uri: URI) = routes
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }
        assertEquals(routes, ProfilePhoto.directRoutes(uri, selector))
        routes = listOf(proxy, Proxy.NO_PROXY)
        assertThrows(IOException::class.java) { ProfilePhoto.directRoutes(uri, selector) }
        assertThrows(IOException::class.java) { ProfilePhoto.directRoutes(uri, null) }
    }

    @Test
    fun redirectsAndBodyBound() = runBlocking {
        var requests = 0
        var location = "https://localhost/private"
        var size = 10
        val client = OkHttpClient.Builder().addInterceptor {
            requests++
            val request = it.request()
            assertNull(request.header("Authorization"))
            val redirect = request.url.encodedPath != "/image"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("")
                .code(if (redirect) 302 else 200).header("Location", location)
                .body(ByteArray(size).toResponseBody()).build()
        }.build()
        assertNull(ProfilePhoto.download(url, client))
        assertEquals(1, requests)
        location = url
        assertNull(ProfilePhoto.download(url, client))
        assertEquals(4, requests)
        location = "/image"
        assertArrayEquals(ByteArray(10), ProfilePhoto.download(url, client))
        size = ProfilePhoto.MAX_BYTES + 1
        assertNull(ProfilePhoto.download(url, client))
    }
}
