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
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.toByteString
import org.microg.gms.auth.AuthConstants
import org.microg.gms.mdisync.proto.MdiSyncPhotoUris
import org.microg.gms.mdisync.proto.MdiSyncProfileInfo
import org.microg.gms.mdisync.proto.MdiSyncProfileResponse
import org.microg.gms.mobstore.MobStorePath
import org.microg.gms.people.OwnerProfileHelper
import org.microg.gms.people.OwnerProfileSnapshot
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "ProfileStore"
internal const val PROFILE_FILE = "profile_info.pb"
private const val PHOTO_PREFIX = "avatar-"
private val PHOTO_TTL = TimeUnit.HOURS.toMillis(6)
private val PHOTO_GRACE = TimeUnit.MINUTES.toMillis(2)
private val RETRY_DELAY = TimeUnit.MINUTES.toMillis(1)

/** Both services run in the default process. Serialize snapshot, fetch and commit across Binder
 * instances and apps for the same Android user and account. Only the bytes are shared in memory.
 */
internal class ProfileStore(
    private val download: suspend (String) -> ByteArray? = { ProfilePhoto.download(it) },
    private val now: () -> Long = System::currentTimeMillis,
    private val refreshOwner: (Context, Account) -> ContentValues? = OwnerProfileHelper::fetchOwner
) {
    companion object {
        val shared = ProfileStore()
    }

    private data class Key(val root: File, val account: Account)
    private data class Photo(val source: String, val bytes: ByteArray?, val checkedAt: Long, val fresh: Boolean) {
        fun usable(now: Long) = now - checkedAt in 0 until (if (fresh) PHOTO_TTL else RETRY_DELAY)
    }
    private val photos = LruCache<Key, Photo>(4)
    private val locks = Array(16) { Mutex() }

    private fun lock(key: Key) = locks[key.hashCode() and (locks.size - 1)]

    suspend fun sync(context: Context, pkg: String, account: Account): MdiSyncProfileResponse? {
        val key = Key(context.filesDir, account)
        return lock(key).withLock {
            val path = MobStorePath(key.root, pkg, listOf("managed", "mdisync",
                "${account.type}:${account.name}", "profilesync", "public", PROFILE_FILE))
            val snapshot = snapshot(context, account, refresh = true) ?: return@withLock null
            publish(context, pkg, key, path, snapshot).profile
        }
    }

    /** Clients can open the 8.0.2 file before calling sync. Repair only an existing profile,
     * using trusted owner data, never a URL or identity taken from a client-writable file.
     */
    suspend fun open(context: Context, pkg: String, path: MobStorePath): ParcelFileDescriptor {
        val parts = path.segments
        require(path.isProfile)
        // Clients only handle a missing file, so do not reject paths that never have a profile.
        if (parts.size != 6) throw NoSuchFileException(path.file)
        val type = parts[2].substringBefore(':')
        if (type != AuthConstants.DEFAULT_ACCOUNT_TYPE) throw NoSuchFileException(path.file)
        val account = Account(parts[2].substringAfter(':', ""), type)
        val key = Key(context.filesDir, account)
        return lock(key).withLock {
            val profile = MobStorePath(key.root, pkg, parts.dropLast(1) + PROFILE_FILE)
            if (!profile.file.isFile) throw NoSuchFileException(profile.file)
            val snapshot = snapshot(context, account, refresh = false)
            if (snapshot == null) {
                if (!active(context, account)) {
                    photos.remove(key)
                    profile.file.delete()
                    prune(profile.file, null)
                }
                throw NoSuchFileException(profile.file)
            }
            if (parts.last() == PROFILE_FILE) {
                publish(context, pkg, key, profile, snapshot)
            } else {
                val source = snapshot.avatarUrl?.let { source(snapshot, it) }
                val current = source?.let { publishedPhoto(profile.file, it) }
                val previous = previousPhoto(profile.file, current)
                if (source == null || current == null || path.file != current && path.file != previous) {
                    if (current != null || source == null) prune(profile.file, current, previous)
                    throw NoSuchFileException(path.file)
                }
                if (readPhoto(path.file, source, photos.get(key)) == null) throw NoSuchFileException(path.file)
            }
            val descriptor = ParcelFileDescriptor.open(path.file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                currentCoroutineContext().ensureActive()
                if (snapshot(context, account, refresh = false) != snapshot) throw NoSuchFileException(path.file)
                descriptor
            } catch (e: Exception) {
                descriptor.close()
                throw e
            }
        }
    }

    private fun active(context: Context, account: Account) =
        account.type == AuthConstants.DEFAULT_ACCOUNT_TYPE &&
                account in AccountManager.get(context).getAccountsByType(account.type)

    private suspend fun snapshot(context: Context, account: Account, refresh: Boolean): OwnerProfileSnapshot? {
        if (!active(context, account)) return null
        val owner = if (refresh) {
            OwnerProfileHelper.getOrRefreshSnapshot(context, account, refreshOwner)
        } else {
            OwnerProfileHelper.readSnapshot(context, account.name)
        }
        if (owner == null || owner.accountName != account.name) return null
        val id = OwnerProfileHelper.currentId(context, account)
        // A newly added account can have the same name as a retained People row. Do not
        // expose that row before the authenticator has established the current identity.
        return owner.takeIf { id != null && it.gaiaId == id }
    }

    private suspend fun publish(
        context: Context, pkg: String, key: Key, profile: MobStorePath, owner: OwnerProfileSnapshot
    ): MdiSyncProfileInfo {
        val target = profile.file
        val source = owner.avatarUrl?.let { source(owner, it) }
        val old = source?.let { publishedPhoto(target, it) }
        val photo = source?.let { loadPhoto(key, old, it, checkNotNull(owner.avatarUrl)) }
        val image = photo?.bytes?.let { bytes ->
            val name = PHOTO_PREFIX + photo.source + "-" + digest(bytes)
            MobStorePath(key.root, pkg, profile.segments.dropLast(1) + name)
        }
        val uris = image?.uri()?.let { MdiSyncPhotoUris(it, it, it, it, it, it) }
        val info = MdiSyncProfileInfo(buildProfileResponse(owner), uris)
        currentCoroutineContext().ensureActive()
        if (owner.avatarUrl == null) photos.remove(key)
        // Different content always has a different name. A failed profile rename therefore
        // leaves both the previous protobuf and its image intact.
        val created = image != null && !image.file.exists()
        try {
            if (image != null) {
                replace(image.file, checkNotNull(photo.bytes))
                // Never extend a stale image's lifetime by copying it after a failed refresh.
                val stamp = if (photo.fresh) photo.checkedAt else 0L
                if (image.file.lastModified() != stamp) image.file.setLastModified(stamp)
            }
            if (snapshot(context, key.account, refresh = false) != owner) {
                photos.remove(key)
                throw IOException("Owner changed during sync")
            }
            currentCoroutineContext().ensureActive()
            replace(target, info.encode())
        } catch (e: Exception) {
            if (created) image?.file?.delete()
            throw e
        }
        val current = image?.file
        if (current != old && current != null && old != null && old.isFile) {
            // A reader may still hold the preceding protobuf. Only keep its image when
            // both generations have the same verified owner and source URL.
            try {
                replace(File(target.parentFile, ".previous"), "${current.name}\n${old.name}\n${now()}".toByteArray())
            } catch (e: IOException) {
                // The new pair has committed. An optional grace period must not undo it.
                Log.w(TAG, "Could not keep the previous photo", e)
            }
        }
        prune(target, current, previousPhoto(target, current))
        return info
    }

    private fun source(owner: OwnerProfileSnapshot, url: String) =
        digest("${owner.gaiaId}\u0000$url".toByteArray())

    private fun digest(bytes: ByteArray) = bytes.toByteString().sha256().hex()

    private fun readPhoto(file: File, source: String, cached: Photo?): ByteArray? {
        val prefix = "$PHOTO_PREFIX$source-"
        if (!file.name.startsWith(prefix) || file.canonicalFile != file ||
            !file.isFile || file.length() !in 1..ProfilePhoto.MAX_BYTES.toLong()) return null
        val bytes = file.readBytes()
        if (file.name != prefix + digest(bytes)) return null
        return bytes.takeIf { cached?.bytes?.contentEquals(it) == true || ProfilePhoto.valid(it) }
    }

    // Neither the protobuf nor the private grace marker is trusted as a filesystem path.
    private fun publishedPhoto(profile: File, source: String): File? {
        if (!profile.isFile || profile.length() !in 1..65536L) return null
        val uri = try {
            MdiSyncProfileInfo.ADAPTER.decode(profile.readBytes()).photoUris?.uri1
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the published profile", e)
            null
        } ?: return null
        val name = Uri.parse(uri).lastPathSegment ?: return null
        if (!name.matches(Regex("avatar-$source-[0-9a-f]{64}"))) return null
        return File(profile.parentFile, name)
    }

    private fun previousPhoto(profile: File, current: File?): File? {
        val marker = File(profile.parentFile, ".previous")
        if (current == null || marker.canonicalFile != marker || !marker.isFile || marker.length() !in 1..512L) return null
        val fields = try {
            marker.readLines()
        } catch (e: IOException) {
            Log.w(TAG, "Could not read the previous photo", e)
            return null
        }
        if (fields.size != 3 || fields[0] != current.name) return null
        val prefix = current.name.substringBeforeLast('-')
        if (!fields[1].matches(Regex("$prefix-[0-9a-f]{64}"))) return null
        val rotated = fields[2].toLongOrNull() ?: return null
        if (now() - rotated !in 0 until PHOTO_GRACE) return null
        return File(profile.parentFile, fields[1])
    }

    private suspend fun loadPhoto(key: Key, published: File?, source: String, url: String): Photo {
        val cached = photos.get(key)?.takeIf { it.source == source }
        if (cached?.bytes != null && cached.usable(now())) return cached
        // A new process may have a good file even when another caller already hit an outage.
        val disk = if (cached?.bytes == null && published != null) {
            val stamp = published.lastModified()
            readPhoto(published, source, null)?.let { Photo(source, it, stamp, fresh = stamp > 0) }
        } else null
        if (disk != null && disk.fresh && disk.usable(now())) return disk.also { photos.put(key, it) }
        if (cached != null && cached.usable(now())) {
            return cached.copy(bytes = disk?.bytes).also { photos.put(key, it) }
        }
        val bytes = try {
            download(url)?.takeIf(ProfilePhoto::valid)
        } catch (e: IOException) {
            Log.w(TAG, "Photo download failed", e)
            null
        }
        currentCoroutineContext().ensureActive()
        return Photo(source, bytes ?: cached?.bytes ?: disk?.bytes, now(), fresh = bytes != null)
            .also { photos.put(key, it) }
    }

    private fun replace(target: File, bytes: ByteArray) {
        if (target.canonicalFile != target) throw IOException("Unexpected profile path")
        if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) return
        val dir = checkNotNull(target.parentFile)
        if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Cannot create profile directory")
        val temp = File.createTempFile(".profile-", ".tmp", dir)
        try {
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) throw IOException("Cannot publish profile file")
        } finally {
            temp.delete()
        }
    }

    private fun prune(profile: File, keep: File?, previous: File? = null) {
        profile.parentFile?.listFiles()?.forEach {
            if (it == keep || it == previous) return@forEach
            if (it.name.startsWith(PHOTO_PREFIX) || it.name.startsWith(".profile-") ||
                it.name == ".previous" && previous == null) it.delete()
        }
    }
}
