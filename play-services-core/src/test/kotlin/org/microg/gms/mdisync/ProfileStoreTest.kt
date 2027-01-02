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

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Base64
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.internal.IGmsServiceBroker
import com.google.android.gms.mdisync.SyncRequest
import com.google.android.gms.mdisync.SyncResult
import com.google.android.gms.mdisync.internal.IMdiSyncCallbacks
import com.google.android.gms.mdisync.internal.IMdiSyncService
import com.google.android.gms.mobstore.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.IMobStoreFileService
import com.google.android.gms.mobstore.OpenFileDescriptorRequest
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.google.android.gms.mobstore.RenameRequest
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.microg.gms.BaseService
import org.microg.gms.auth.AuthConstants
import org.microg.gms.auth.AuthManager
import org.microg.gms.auth.AuthResponse
import org.microg.gms.common.Constants
import org.microg.gms.mdisync.proto.MdiSyncProfileInfo
import org.microg.gms.mdisync.proto.MdiSyncProfileResponse
import org.microg.gms.mobstore.MobStoreFileService
import org.microg.gms.mobstore.MobStoreFileServiceImpl
import org.microg.gms.mobstore.MobStorePath
import org.microg.gms.people.DatabaseHelper
import org.microg.gms.people.OwnerProfileHelper
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileStoreTest : LifecycleOwner {
    override val lifecycle = LifecycleRegistry.createUnsafe(this)
    private val account = Account("a+test@example.invalid", AuthConstants.DEFAULT_ACCOUNT_TYPE)
    private val pkg = "test.reader"
    private val url = "https://lh3.googleusercontent.com/a/sample"
    private var authorized = true
    private val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun checkCallingPermission(permission: String) =
            if (authorized && permission.endsWith(".EXTENDED_ACCESS")) PackageManager.PERMISSION_GRANTED
            else PackageManager.PERMISSION_DENIED
    }
    private val accounts = AccountManager.get(context)
    private val path = MobStorePath(context.filesDir, pkg, listOf("managed", "mdisync",
        "${account.type}:${account.name}", "profilesync", "public", PROFILE_FILE))
    private val image = bitmap(Color.GREEN)
    private var result: ByteArray? = image
    private val calls = AtomicInteger()
    private var time = 0L
    private val metadataCalls = AtomicInteger()
    private var metadata: () -> ContentValues? = { null }
    private val store = ProfileStore({ calls.incrementAndGet(); result }, { time }) { _, _ ->
        metadataCalls.incrementAndGet()
        metadata()
    }

    @Before
    fun setup() {
        lifecycle.currentState = Lifecycle.State.CREATED
        shadowOf(context.packageManager).setPackagesForUid(Binder.getCallingUid(), pkg, "test.other")
        owner()
    }

    private fun bitmap(color: Int, width: Int = 2, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(format, 90, out))
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun owner(user: Account = account, id: String = "123", photo: String? = url) {
        if (user !in accounts.accounts) accounts.addAccountExplicitly(user, null, null)
        accounts.setUserData(user, "GoogleUserId", id)
        DatabaseHelper(context).putOwner(ContentValues().apply {
            put("account_name", user.name)
            put("gaia_id", id)
            put("display_name", "Test Owner")
            put("avatar", photo)
        })
    }

    private fun sync(
        operation: Int = 1, uid: Int = Binder.getCallingUid(), requested: Account = account
    ): Pair<Int, ByteArray?> {
        val done = CompletableDeferred<Pair<Int, ByteArray?>>()
        MdiSyncServiceImpl(context, pkg, requested, lifecycle, store, uid).sync(object : IMdiSyncCallbacks.Stub() {
            override fun onSyncComplete(status: Status, result: SyncResult?) {
                done.complete(status.statusCode to result?.data)
            }
        }, SyncRequest(operation, null, null, 0), null)
        return runBlocking { withTimeout(5000) { done.await() } }
    }

    private class Callback(private val read: Boolean = true) : IMobStoreFileCallbacks.Stub() {
        val done = CompletableDeferred<Pair<Int, ByteArray?>>()
        override fun onFileDescriptorOpened(status: Status, response: OpenFileDescriptorResponse?) {
            done.complete(status.statusCode to response?.fileDescriptor?.let {
                if (read) ParcelFileDescriptor.AutoCloseInputStream(it).readBytes() else null
            })
        }
        override fun onDeleted(status: Status) { done.complete(status.statusCode to null) }
        override fun onRenamed(status: Status) { done.complete(status.statusCode to null) }
    }

    private fun open(uri: String, caller: String = pkg, mode: Int = 0, uid: Int = Binder.getCallingUid()) = runBlocking {
        val cb = Callback(mode == 0)
        MobStoreFileServiceImpl(context, caller, this, store, uid)
            .openFileDescriptor(cb, OpenFileDescriptorRequest(Uri.parse(uri), mode))
        withTimeout(5000) { cb.done.await() }
    }

    private fun info() = MdiSyncProfileInfo.ADAPTER.decode(checkNotNull(open(path.uri()).second))

    private fun connect(service: BaseService, id: Int, caller: String): IBinder? {
        var connected: IBinder? = null
        val broker = IGmsServiceBroker.Stub.asInterface(service.onBind(Intent()))
        broker.getService(object : IGmsCallbacks.Stub() {
            override fun onPostInitComplete(status: Int, binder: IBinder?, params: Bundle?) { connected = binder }
            override fun onAccountValidationComplete(status: Int, params: Bundle?) = Unit
            override fun onPostInitCompleteWithConnectionInfo(status: Int, binder: IBinder?, info: ConnectionInfo?) {
                connected = binder
            }
        }, GetServiceRequest(id).apply {
            packageName = caller
            account = this@ProfileStoreTest.account
            extras = Bundle()
        })
        return connected
    }

    @Test
    fun bindBothServicesThroughBroker() = runBlocking {
        val mdi = Robolectric.buildService(MdiSyncService::class.java).create()
        val mob = Robolectric.buildService(MobStoreFileService::class.java).create()
        val caller = Constants.GMS_PACKAGE_NAME
        val pm = shadowOf(context.packageManager)
        pm.setPackagesForUid(Binder.getCallingUid(), pkg)
        assertThrows(SecurityException::class.java) { connect(mdi.get(), 215, caller) }
        assertNull(connect(mdi.get(), 215, pkg))
        pm.setPackagesForUid(Binder.getCallingUid(), caller)
        // Seed the private directory with a fresh synthetic image. Neither service needs a network.
        time = System.currentTimeMillis()
        store.sync(context, caller, account)
        val sync = IMdiSyncService.Stub.asInterface(connect(mdi.get(), 215, caller))
        val files = IMobStoreFileService.Stub.asInterface(connect(mob.get(), 160, caller))
        val done = CompletableDeferred<Int>()
        sync.sync(object : IMdiSyncCallbacks.Stub() {
            override fun onSyncComplete(status: Status, result: SyncResult?) { done.complete(status.statusCode) }
        }, SyncRequest(1, null, null, 0), null)
        assertEquals(0, withTimeout(5000) { done.await() })
        suspend fun read(uri: String): ByteArray {
            val cb = Callback()
            files.openFileDescriptor(cb, OpenFileDescriptorRequest(Uri.parse(uri), 0))
            return withTimeout(5000) { cb.done.await() }.second!!
        }
        val profile = MdiSyncProfileInfo.ADAPTER.decode(read(path.uri()))
        assertArrayEquals(image, read(profile.photoUris!!.uri1!!))
        mdi.destroy()
        mob.destroy()
        Unit
    }

    @Test
    fun syncAndResolveAllPhotoSlots() {
        val (status, data) = sync()
        assertEquals(0, status)
        val info = info()
        assertArrayEquals(data, info.profile!!.encode())
        val person = MdiSyncProfileResponse.ADAPTER.decode(data!!).entries.single().person!!
        assertEquals("123", person.metadata!!.ownerId)
        assertEquals("Test Owner", person.names.single().displayName)
        assertEquals(url, person.photos.single().url)
        val slots = info.photoUris!!
        for (uri in listOf(slots.uri1, slots.uri2, slots.uri3, slots.uri4, slots.uri5, slots.uri6)) {
            assertTrue(uri!!.startsWith("android://${Constants.GMS_PACKAGE_NAME}/managed/mdisync/app.morphe%3Aa%2Btest%40example.invalid/"))
            assertArrayEquals(image, open(uri).second)
        }
        assertEquals(1, calls.get())
        assertEquals(CommonStatusCodes.ERROR, sync(operation = 2).first)
    }

    @Test
    fun repairBeforeSyncAndRecoverMissingOrCorruptFile() {
        path.file.parentFile!!.mkdirs()
        val owner = checkNotNull(OwnerProfileHelper.readSnapshot(context, account.name))
        val legacy = MdiSyncProfileInfo(profile = buildProfileResponse(owner))
        path.file.writeBytes(legacy.encode())
        val repaired = info()
        assertEquals(legacy.profile, repaired.profile)
        val uri = repaired.photoUris!!.uri1!!
        val file = MobStorePath.resolve(context.filesDir, pkg, Uri.parse(uri)).file
        file.writeText("corrupt")
        assertNull(open(uri).second)
        assertEquals(uri, info().photoUris!!.uri1)
        assertTrue(file.delete())
        assertEquals(uri, info().photoUris!!.uri1)
        assertArrayEquals(image, open(uri).second)
        assertEquals(1, calls.get())
    }

    @Test
    fun checkedOnEveryReadAndMutation() = runBlocking {
        store.sync(context, pkg, account)
        val uri = info().photoUris!!.uri1!!
        assertEquals(33500, open(uri, "test.other").first)
        assertEquals(33500, open(path.uri(), "test.other").first)
        assertEquals(10, open(uri, mode = 1).first)
        assertEquals(10, open(path.uri(), mode = 1).first)
        assertEquals(10, open(uri, uid = -1).first)
        assertEquals(10, sync(uid = -1).first)
        val cb = Callback()
        MobStoreFileServiceImpl(context, pkg, this, store).rename(cb, RenameRequest(Uri.parse(uri), Uri.parse("android://${Constants.GMS_PACKAGE_NAME}/other")))
        assertEquals(10, cb.done.await().first)
        authorized = false
        assertEquals(10, open(uri).first)
        assertEquals(10, open(path.uri()).first)
        assertEquals(10, sync().first)
    }

    @Test
    fun removalAndIdentityChange() = runBlocking {
        store.sync(context, pkg, account)
        val uri = info().photoUris!!.uri1!!
        accounts.removeAccountExplicitly(account)
        accounts.addAccountExplicitly(account, null, null)
        accounts.setUserData(account, "GoogleUserId", null)
        assertEquals(33500, open(path.uri()).first)
        accounts.setUserData(account, "GoogleUserId", "different")
        assertEquals(33500, open(uri).first)
        assertEquals(33500, open(path.uri()).first)
        owner(photo = null)
        assertEquals(0, sync().first)
        assertNull(info().photoUris)
        assertTrue(info().profile!!.entries.single().person!!.photos.isEmpty())
        assertEquals(33500, open(uri).first)
        assertEquals(1, calls.get())
        accounts.removeAccountExplicitly(account)
        assertEquals(33500, open(path.uri()).first)
        assertFalse(path.file.exists())
        assertEquals(CommonStatusCodes.SIGN_IN_REQUIRED, sync().first)
    }

    private fun refreshed(id: String, photo: String? = url) = ContentValues().apply {
        put("account_name", account.name)
        put("gaia_id", id)
        put("display_name", "New Owner")
        put("avatar", photo)
    }

    @Test
    fun explicitSyncRefreshesMismatchedOwnerOnce() {
        assertEquals(0, sync().first)
        val old = info().photoUris!!.uri1!!
        accounts.setUserData(account, "GoogleUserId", "456")
        assertEquals(33500, open(old).first)
        metadata = { refreshed("456") }
        assertEquals(0, sync().first)
        val person = info().profile!!.entries.single().person!!
        assertEquals("456", person.personId)
        assertEquals("New Owner", person.names.single().displayName)
        assertEquals(33500, open(old).first)
        assertEquals(0, sync().first)
        assertEquals(1, metadataCalls.get())
    }

    @Test
    fun canonicalAccountNameAndType() {
        assertEquals(0, sync(requested = Account(account.name.uppercase(), account.type)).first)
        assertTrue(path.file.isFile)
        val unrelated = Account(account.name, "other.type")
        accounts.addAccountExplicitly(unrelated, null, null)
        assertEquals(CommonStatusCodes.SIGN_IN_REQUIRED, sync(requested = unrelated).first)
        assertEquals(1, calls.get())
    }

    @Test
    fun unavailableMetadataCannotAuthorizeStaleRows() {
        accounts.setUserData(account, "GoogleUserId", "456")
        metadata = { throw IOException() }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        metadata = { refreshed("123") }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertFalse(path.file.exists())
        assertEquals(0, calls.get())
        assertEquals("Test Owner", OwnerProfileHelper.readSnapshot(context, account.name)?.displayName)
    }

    @Test
    fun missingIdIsNeverTakenFromTheCachedRow() {
        accounts.setUserData(account, "GoogleUserId", null)
        metadata = { null }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertNull(accounts.getUserData(account, "GoogleUserId"))
        assertFalse(path.file.exists())
        // A userinfo response alone is not proof that the account survived the request.
        metadata = { refreshed("789") }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertNull(accounts.getUserData(account, "GoogleUserId"))
        assertFalse(path.file.exists())
        // Independent authentication can establish an ID during the request.
        metadata = {
            accounts.setUserData(account, "GoogleUserId", "456")
            refreshed("456")
        }
        assertEquals(0, sync().first)
        assertEquals("456", info().profile!!.entries.single().person!!.personId)
    }

    @Test
    fun pendingTokenResponseCannotSetProfileIdentity() {
        accounts.setUserData(account, "GoogleUserId", null)
        val response = AuthResponse().apply { accountId = "456" }
        val lookup = AuthManager(context, account.name, pkg, "oauth2:test")
        lookup.persistAuthResponse = false
        lookup.storeResponse(response)
        assertNull(accounts.getUserData(account, "GoogleUserId"))
        AuthManager(context, account.name, pkg, "oauth2:test").storeResponse(response)
        assertEquals("456", accounts.getUserData(account, "GoogleUserId"))
    }

    @Test
    fun replacementWithoutIdCannotInheritPendingOwner() {
        assertEquals(0, sync().first)
        val oldUri = info().photoUris!!.uri1!!
        accounts.setUserData(account, "GoogleUserId", null)
        metadata = {
            check(accounts.removeAccountExplicitly(account))
            check(accounts.addAccountExplicitly(account, null, null))
            assertNull(accounts.getUserData(account, "GoogleUserId"))
            refreshed("123")
        }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertEquals(1, metadataCalls.get())
        assertNull(accounts.getUserData(account, "GoogleUserId"))
        assertEquals("Test Owner", OwnerProfileHelper.readSnapshot(context, account.name)?.displayName)
        assertEquals(33500, open(path.uri()).first)
        assertEquals(33500, open(oldUri).first)
        accounts.setUserData(account, "GoogleUserId", "456")
        metadata = { refreshed("456") }
        assertEquals(0, sync().first)
        assertEquals("456", info().profile!!.entries.single().person!!.personId)
        assertEquals(33500, open(oldUri).first)
    }

    private fun assertPrivateLogs(tag: String, marker: String) {
        val logs = ShadowLog.getLogsForTag(tag)
        assertTrue(logs.isNotEmpty())
        assertFalse(logs.any { marker in it.msg || it.throwable != null })
    }

    @Test
    fun malformedMetadataStaysPrivate() {
        owner(photo = null)
        metadata = {
            org.json.JSONObject("""{"name":"private-marker","picture":"https://example.invalid/test" """)
            null
        }
        assertEquals(0, sync().first)
        assertPrivateLogs("OwnerProfileHelper", "private-marker")
    }

    @Test
    fun failedMobStoreWriteKeepsPathPrivate() {
        val uri = "android://${Constants.GMS_PACKAGE_NAME}/managed/test/${account.name}/file"
        assertEquals(0, open(uri, mode = 1).first)
        assertNotEquals(0, open("$uri/child", mode = 1).first)
        assertPrivateLogs("MobStoreFileService", account.name)
    }

    @Test
    fun parallelMetadataRequestsCannotBootstrapFromAnUnboundResponse() = runBlocking {
        accounts.setUserData(account, "GoogleUserId", null)
        metadata = { refreshed("123") }
        val results = listOf(pkg, "test.other").map { async(Dispatchers.IO) { store.sync(context, it, account) } }
        assertTrue(results.awaitAll().all { it == null })
        assertNull(accounts.getUserData(account, "GoogleUserId"))
        assertFalse(path.file.exists())
        assertFalse(MobStorePath(context.filesDir, "test.other", path.segments).file.exists())
    }

    @Test
    fun cancelledMetadataRefreshLeavesOwnerAlone() = runBlocking {
        owner(photo = null)
        val job = launch(start = CoroutineStart.LAZY) { store.sync(context, pkg, account) }
        metadata = {
            job.cancel()
            refreshed("123")
        }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertNull(OwnerProfileHelper.readSnapshot(context, account.name)?.avatarUrl)
        assertFalse(path.file.exists())
    }

    @Test
    fun newerRowWrittenDuringMetadataRequestIsUsed() {
        owner(photo = null)
        metadata = {
            owner(photo = "$url-checkin")
            refreshed("123")
        }
        val (status, data) = sync()
        assertEquals(0, status)
        val person = MdiSyncProfileResponse.ADAPTER.decode(data!!).entries.single().person!!
        assertEquals("$url-checkin", person.photos.single().url)
    }

    @Test
    fun replacementDuringMetadataRequestDoesNotWrite() {
        accounts.setUserData(account, "GoogleUserId", "456")
        metadata = {
            accounts.removeAccountExplicitly(account)
            accounts.addAccountExplicitly(account, null, null)
            accounts.setUserData(account, "GoogleUserId", "789")
            refreshed("456")
        }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertEquals("123", OwnerProfileHelper.readSnapshot(context, account.name)?.gaiaId)
        metadata = {
            accounts.removeAccountExplicitly(account)
            refreshed("789")
        }
        assertEquals(CommonStatusCodes.NETWORK_ERROR, sync().first)
        assertEquals("123", OwnerProfileHelper.readSnapshot(context, account.name)?.gaiaId)
        assertFalse(path.file.exists())
    }

    @Test
    fun noPhotoRechecksOnSyncAndPreservesVerifiedNameOffline() {
        owner(photo = null)
        metadata = { throw IOException() }
        assertEquals(0, sync().first)
        val offline = info()
        assertNull(offline.photoUris)
        assertEquals("Test Owner", offline.profile!!.entries.single().person!!.names.single().displayName)
        assertEquals(1, metadataCalls.get())
        assertEquals(0, calls.get())
        metadata = { refreshed("123") }
        assertEquals(0, sync().first)
        val uri = info().photoUris!!.uri1!!
        assertArrayEquals(image, open(uri).second)
        assertEquals(2, metadataCalls.get())
        owner(photo = null)
        assertEquals(33500, open(uri).first)
        metadata = { refreshed("123", null) }
        assertEquals(0, sync().first)
        assertNull(info().photoUris)
        assertEquals(listOf(PROFILE_FILE), path.file.parentFile!!.list()!!.toList())
    }

    @Test
    fun identityChangeWhileFetchingImageDoesNotCommit() = runBlocking {
        val changed = ProfileStore({
            accounts.setUserData(account, "GoogleUserId", "456")
            image
        })
        assertThrows(IOException::class.java) { runBlocking { changed.sync(context, pkg, account) } }
        assertFalse(path.file.exists())
        assertTrue(path.file.parentFile!!.list()!!.isEmpty())
    }

    @Test
    fun rotationRetainsOnlyOnePreviousImageAndRevokesOnChange() {
        assertEquals(0, sync().first)
        val first = info().photoUris!!.uri1!!
        fun rotate(color: Int): String {
            time += TimeUnit.HOURS.toMillis(7)
            result = bitmap(color)
            assertEquals(0, sync().first)
            return info().photoUris!!.uri1!!
        }
        val second = rotate(Color.BLUE)
        val third = rotate(Color.RED)
        assertEquals(33500, open(first).first)
        assertArrayEquals(bitmap(Color.BLUE), open(second).second)
        assertArrayEquals(bitmap(Color.RED), open(third).second)
        val dir = path.file.parentFile!!
        assertEquals(2, dir.list()!!.count { it.startsWith("avatar-") })
        owner(photo = "$url-other")
        assertEquals(33500, open(second).first)
        assertEquals(33500, open(third).first)
        assertEquals(0, sync().first)
        assertEquals(1, dir.list()!!.count { it.startsWith("avatar-") })
        assertFalse(File(dir, ".previous").exists())
    }

    @Test
    fun corruptedResponseAndRestartDoNotPromotePreviousImage() = runBlocking {
        store.sync(context, pkg, account)
        val first = info().photoUris!!.uri1!!
        time += TimeUnit.HOURS.toMillis(7)
        result = bitmap(Color.BLUE)
        val current = info().photoUris!!.uri1!!
        assertNotEquals(first, current)
        val restarted = ProfileStore({ image.copyOf(20) }, { time })
        time += TimeUnit.HOURS.toMillis(7)
        restarted.sync(context, pkg, account)
        val persisted = MdiSyncProfileInfo.ADAPTER.decode(path.file.readBytes())
        assertEquals(current, persisted.photoUris!!.uri1)
        assertArrayEquals(result, open(current).second)
        assertEquals(33500, open(first).first)
    }

    @Test
    fun previousUriSurvivesSameSourceRotation() {
        assertEquals(0, sync().first)
        val old = info().photoUris!!.uri1!!
        time += TimeUnit.HOURS.toMillis(7)
        result = bitmap(Color.BLUE)
        assertEquals(0, sync().first)
        val current = info().photoUris!!.uri1!!
        assertNotEquals(old, current)
        assertArrayEquals(result, open(current).second)
        assertArrayEquals(image, open(old).second)
    }

    @Test
    fun refreshOutageAndRecovery() = runBlocking {
        store.sync(context, pkg, account)
        val old = info().photoUris!!.uri1!!
        time += TimeUnit.HOURS.toMillis(7)
        result = null
        assertEquals(old, info().photoUris!!.uri1)
        assertArrayEquals(image, open(old).second)
        assertEquals(2, calls.get())
        ProfileStore({ null }).sync(context, pkg, account)
        assertArrayEquals(image, open(old).second)
        time += 61000
        result = bitmap(Color.BLUE)
        val new = info().photoUris!!.uri1!!
        assertNotEquals(old, new)
        assertArrayEquals(result, open(new).second)
        assertArrayEquals(image, open(old).second)
        time += TimeUnit.MINUTES.toMillis(2)
        assertEquals(33500, open(old).first)
        assertEquals(2, path.file.parentFile!!.list()!!.size)
    }

    @Test
    fun invalidResponsesNeverProduceDanglingUris() = runBlocking {
        assertTrue(ProfilePhoto.valid(bitmap(Color.RED, format = Bitmap.CompressFormat.JPEG)))
        assertTrue(ProfilePhoto.valid(bitmap(Color.RED, format = Bitmap.CompressFormat.JPEG) + ByteArray(8)))
        assertTrue(ProfilePhoto.valid(Base64.decode("R0lGODlhAQABAIAAAP8AAP///yH5BAAAAAAALAAAAAABAAEAAAICRAEAOw==", 0)))
        for (bad in listOf(null, "invalid".toByteArray(), image.copyOf(image.size / 2),
                bitmap(Color.RED, 1537), ByteArray(ProfilePhoto.MAX_BYTES + 1))) {
            result = bad
            time += 61000
            store.sync(context, pkg, account)
            val info = info()
            assertNull(info.photoUris)
            assertEquals(url, info.profile!!.entries.single().person!!.photos.single().url)
        }
        assertEquals(5, calls.get())
    }

    @Test
    fun diskTtlAndUrlChange() = runBlocking {
        time = 10_000
        store.sync(context, pkg, account)
        val old = info().photoUris!!.uri1!!
        val restarted = ProfileStore({ calls.incrementAndGet(); image }, { time })
        restarted.sync(context, pkg, account)
        assertEquals(1, calls.get())
        owner(photo = "$url-new")
        assertEquals(33500, open(old).first)
        restarted.sync(context, pkg, account)
        assertEquals(2, calls.get())
        val changed = MdiSyncProfileInfo.ADAPTER.decode(path.file.readBytes())
        assertNotEquals(old, changed.photoUris!!.uri1)
    }

    @Test
    fun ordinaryMobStoreFilesStillWork() {
        val uri = "android://${Constants.GOOGLE_GMS_PACKAGE_NAME}/managed/test/other/file"
        assertEquals(0, open(uri, mode = 1).first)
        assertEquals(0, open(uri).first)
        assertEquals(33500, open(uri, "test.other").first)
        assertEquals(10, open(uri, "test.unrelated").first)
        assertEquals(33500, open(path.uri().replace("app.morphe", "com.google")).first)
    }

    @Test
    fun renameDirectories() = runBlocking {
        val root = "android://${Constants.GMS_PACKAGE_NAME}"
        suspend fun rename(from: String, to: String): Int {
            val cb = Callback()
            MobStoreFileServiceImpl(context, pkg, this@runBlocking, store)
                .rename(cb, RenameRequest(Uri.parse("$root/$from"), Uri.parse("$root/$to")))
            return cb.done.await().first
        }
        store.sync(context, pkg, account)
        assertEquals(0, open("$root/files/test/shared/file", mode = 1).first)
        assertEquals(0, rename("files/test", "files/renamed"))
        assertEquals(0, open("$root/files/renamed/shared/file").first)
        assertEquals(10, rename("managed", "files/moved"))
        assertEquals(10, rename("managed/mdisync", "files/moved"))
        assertEquals(10, rename("files/renamed", "managed/mdisync"))
        assertEquals(0, open(path.uri()).first)
    }

    @Test
    fun concurrentPackagesShareOneFetchAndSeparateDiskFiles() = runBlocking {
        val other = Account("b@example.invalid", account.type)
        owner(other, "456")
        val pending = CompletableDeferred<Unit>()
        val shared = ProfileStore({ calls.incrementAndGet(); pending.await(); image })
        val jobs = List(8) { async(Dispatchers.IO) { shared.sync(context, "test.app$it", account) } }
        pending.complete(Unit)
        jobs.awaitAll()
        assertEquals(1, calls.get())
        shared.sync(context, pkg, other)
        assertEquals(2, calls.get())
        assertFalse(path.file.exists())
        assertTrue(MobStorePath(context.filesDir, "test.app0", path.segments).file.isFile)
    }

    @Test
    fun staleAndCancelledDownloadsCannotPublish() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val delayed = ProfileStore({ started.complete(Unit); finish.await(); image })
        val job = launch { delayed.sync(context, pkg, account) }
        started.await()
        job.cancelAndJoin()
        assertFalse(path.file.exists())
        val changed = ProfileStore({ owner(photo = null); image })
        assertThrows(IOException::class.java) { runBlocking { changed.sync(context, pkg, account) } }
        assertFalse(path.file.exists())
    }

    @Test
    fun failedCommitLeavesNoOrphan() {
        path.file.mkdirs()
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, sync().first)
        assertTrue(path.file.isDirectory)
        assertEquals(listOf(PROFILE_FILE), path.file.parentFile!!.list()!!.toList())
    }

    @Test
    fun rejectTraversalAndSymlinks() {
        for (part in listOf("..", "%2F", "%00", "%2e%2e", "%5c")) {
            assertEquals(10, open("android://${Constants.GMS_PACKAGE_NAME}/managed/$part/file").first)
        }
        val link = File(context.filesDir, "mobstore/$pkg")
        link.parentFile!!.mkdirs()
        Files.createSymbolicLink(link.toPath(), context.cacheDir.toPath())
        assertEquals(10, open(path.uri()).first)
        assertEquals(CommonStatusCodes.INTERNAL_ERROR, sync().first)
        assertFalse(File(context.cacheDir, "managed").exists())
    }
}
