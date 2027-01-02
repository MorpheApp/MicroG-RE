/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.content.Context
import android.net.Uri
import android.os.Binder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.mobstore.DeleteFileRequest
import com.google.android.gms.mobstore.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.IMobStoreFileService
import com.google.android.gms.mobstore.OpenFileDescriptorRequest
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.google.android.gms.mobstore.RenameRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.GooglePackagePermission
import org.microg.gms.common.PackageUtils
import org.microg.gms.mdisync.ProfileStore
import org.microg.gms.utils.warnOnTransactionIssues
import java.io.File
import java.io.IOException

private const val TAG = "MobStoreFileService"

/** Clients turn this status code into a FileNotFoundException. */
private const val STATUS_FILE_NOT_FOUND = 33500

private val MOBSTORE_FEATURES = arrayOf(
    Feature("mdd_download_right_now", 1L),
    Feature("mdd_delayed_download", 1L),
    Feature("mobstore_write_api", 1L),
    Feature("mobstore_rename", 1L),
    Feature("icing_get_document", 1L)
)

class MobStoreFileService : BaseService(TAG, GmsService.MOBSTORE_FILE) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, request.packageName)
            ?: run {
                callback.onPostInitComplete(CommonStatusCodes.DEVELOPER_ERROR, null, null)
                return
            }
        Log.d(TAG, "handleServiceRequest: caller=$callingPackage, features=${request.apiFeatures?.map { it.name }}")
        val binder = MobStoreFileServiceImpl(this, callingPackage, lifecycleScope).asBinder()
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = MOBSTORE_FEATURES }
        )
    }
}

internal class MobStoreFileServiceImpl(
    private val context: Context,
    private val callingPackage: String,
    private val scope: CoroutineScope,
    private val store: ProfileStore = ProfileStore.shared,
    private val callingUid: Int = Binder.getCallingUid()
) : IMobStoreFileService.Stub() {

    override fun openFileDescriptor(callbacks: IMobStoreFileCallbacks?, request: OpenFileDescriptorRequest?) {
        if (callbacks == null) return
        var opened: ParcelFileDescriptor? = null
        val status = runOperation("openFileDescriptor", request?.uri) {
            val path = resolve(request?.uri)
            if (path.isProfile) {
                // Check Binder identity before switching threads. Legacy profiles may need network I/O.
                require(request?.mode == OpenFileDescriptorRequest.MODE_READ &&
                        PackageUtils.callerHasGooglePackagePermission(context, GooglePackagePermission.OWNER))
                scope.launch(Dispatchers.IO) {
                    var profile: ParcelFileDescriptor? = null
                    val result = runOperation("openProfile", request?.uri) {
                        profile = store.open(context, callingPackage, path)
                    }
                    callbacks.opened(result, profile)
                }
                return
            }
            opened = open(path.file, request?.mode)
        }
        callbacks.opened(status, opened)
    }

    private fun IMobStoreFileCallbacks.opened(status: Status, descriptor: ParcelFileDescriptor?) {
        // Sending duplicates the descriptor, so close the service copy afterwards.
        descriptor.use { fd ->
            respond { onFileDescriptorOpened(status, fd?.let { OpenFileDescriptorResponse(it) }) }
        }
    }

    override fun deleteFile(callbacks: IMobStoreFileCallbacks?, request: DeleteFileRequest?) {
        if (callbacks == null) return
        val status = runOperation("deleteFile", request?.uri) {
            val target = writable(request?.uri).file
            if (!target.exists()) throw NoSuchFileException(target)
            require(!target.isDirectory)
            if (!target.delete()) throw IOException("Unable to delete $target")
        }
        respond { callbacks.onDeleted(status) }
    }

    override fun rename(callbacks: IMobStoreFileCallbacks?, request: RenameRequest?) {
        if (callbacks == null) return
        val status = runOperation("rename", request?.from) {
            val fromPath = writable(request?.from)
            val toPath = writable(request?.to)
            val from = fromPath.file
            val to = toPath.file
            if (!from.exists()) throw NoSuchFileException(from)
            // Moving a parent directory would bypass the protection of the profile files.
            require(from.isFile || !fromPath.isProfileParent && !toPath.isProfileParent)
            createParentDirectory(to)
            // Atomically replaces an existing target, which is left untouched if the rename fails.
            if (!from.renameTo(to)) throw IOException("Unable to rename $from to $to")
        }
        respond { callbacks.onRenamed(status) }
    }

    private fun open(target: File, mode: Int?): ParcelFileDescriptor = when (mode) {
        OpenFileDescriptorRequest.MODE_READ -> {
            if (!target.exists()) throw NoSuchFileException(target)
            ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        OpenFileDescriptorRequest.MODE_WRITE -> {
            createParentDirectory(target)
            // Writing replaces the previous content.
            ParcelFileDescriptor.open(
                target,
                ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
            )
        }

        else -> throw IllegalArgumentException("Open mode not supported: $mode")
    }

    private fun createParentDirectory(target: File) {
        val parent = target.parentFile ?: return
        if (!parent.mkdirs() && !parent.isDirectory) throw IOException("Unable to create directory $parent")
    }

    private fun resolve(uri: Uri?): MobStorePath {
        require(Binder.getCallingUid() == callingUid &&
                context.packageManager.getPackagesForUid(callingUid)?.contains(callingPackage) == true)
        return MobStorePath.resolve(context.filesDir, callingPackage, uri)
    }

    private fun writable(uri: Uri?): MobStorePath = resolve(uri).also { require(!it.isProfile) }

    /** Path of the uri for logging. The third segment is the account, which is not logged. */
    private fun describe(uri: Uri?): String? = uri?.pathSegments
        ?.mapIndexed { index, segment -> if (index == 2) "<account>" else segment }
        ?.joinToString("/")

    private inline fun runOperation(name: String, uri: Uri?, operation: () -> Unit): Status = try {
        operation()
        Log.d(TAG, "$name: ${describe(uri)} for $callingPackage")
        Status.SUCCESS
    } catch (e: NoSuchFileException) {
        // Clients open files to check whether they exist, so this is expected.
        Log.d(TAG, "$name: file not found, ${describe(uri)} for $callingPackage")
        Status(STATUS_FILE_NOT_FOUND, "File not found")
    } catch (e: CancellationException) {
        throw e
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "$name: rejected ${describe(uri)} for $callingPackage", e)
        Status(CommonStatusCodes.DEVELOPER_ERROR, "Invalid request")
    } catch (e: Exception) {
        Log.w(TAG, "$name failed: ${describe(uri)} for $callingPackage", e)
        Status.INTERNAL_ERROR
    }

    private inline fun respond(callback: () -> Unit) {
        try {
            callback()
        } catch (e: RemoteException) {
            Log.w(TAG, "Unable to send result to $callingPackage", e)
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
