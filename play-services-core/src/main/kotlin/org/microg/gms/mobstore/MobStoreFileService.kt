/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.net.Uri
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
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
import org.microg.gms.BaseService
import org.microg.gms.common.Constants
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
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
        val binder = MobStoreFileServiceImpl(File(filesDir, "mobstore"), callingPackage).asBinder()
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            binder,
            ConnectionInfo().apply { features = MOBSTORE_FEATURES }
        )
    }
}

/**
 * Every calling package gets its own directory below [rootDir], so apps can not reach the files of each other.
 */
private class MobStoreFileServiceImpl(
    private val rootDir: File,
    private val callingPackage: String
) : IMobStoreFileService.Stub() {

    override fun openFileDescriptor(callbacks: IMobStoreFileCallbacks?, request: OpenFileDescriptorRequest?) {
        if (callbacks == null) return
        var opened: ParcelFileDescriptor? = null
        val status = runOperation("openFileDescriptor", request) {
            opened = open(resolve(request?.uri), request?.mode)
        }
        // Sending duplicates the descriptor, so the copy owned by this process must be closed afterwards.
        opened.use { descriptor ->
            respond { callbacks.onFileDescriptorOpened(status, descriptor?.let { OpenFileDescriptorResponse(it) }) }
        }
    }

    override fun deleteFile(callbacks: IMobStoreFileCallbacks?, request: DeleteFileRequest?) {
        if (callbacks == null) return
        val status = runOperation("deleteFile", request) {
            val target = resolve(request?.uri)
            if (!target.exists()) throw NoSuchFileException(target)
            require(!target.isDirectory) { "Uri is not a file: ${request?.uri}" }
            if (!target.delete()) throw IOException("Unable to delete $target")
        }
        respond { callbacks.onDeleted(status) }
    }

    override fun rename(callbacks: IMobStoreFileCallbacks?, request: RenameRequest?) {
        if (callbacks == null) return
        val status = runOperation("rename", request) {
            val from = resolve(request?.from)
            val to = resolve(request?.to)
            if (!from.exists()) throw NoSuchFileException(from)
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

    /**
     * Maps a MobStore uri (android://package/location/module/account/path) to a file of the calling package.
     */
    private fun resolve(uri: Uri?): File {
        require(uri != null && uri.scheme == "android") { "Expected an android uri: $uri" }
        // Patched apps use the renamed package. Files of other packages are not served by this service.
        require(uri.authority == Constants.GMS_PACKAGE_NAME || uri.authority == Constants.GOOGLE_GMS_PACKAGE_NAME) {
            "Unexpected uri package: $uri"
        }
        val segments = uri.pathSegments
        // Segments are already decoded here, so an encoded separator shows up as a slash.
        require(segments.isNotEmpty() && segments.none { it == "." || it == ".." || '/' in it }) { "Invalid uri path: $uri" }
        val callerRoot = File(rootDir, callingPackage).canonicalFile
        val target = segments.fold(callerRoot) { parent, segment -> File(parent, segment) }.canonicalFile
        require(target.path.startsWith(callerRoot.path + File.separator)) { "Invalid uri path: $uri" }
        return target
    }

    private inline fun runOperation(name: String, request: Any?, operation: () -> Unit): Status = try {
        operation()
        Log.d(TAG, "$name: $request for $callingPackage")
        Status.SUCCESS
    } catch (e: NoSuchFileException) {
        // Clients open files to check whether they exist, so this is expected.
        Log.d(TAG, "$name: file not found, $request for $callingPackage")
        Status(STATUS_FILE_NOT_FOUND, "File not found: $request")
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "$name: rejected $request for $callingPackage", e)
        Status(CommonStatusCodes.DEVELOPER_ERROR, e.message)
    } catch (e: IOException) {
        Log.w(TAG, "$name failed: $request for $callingPackage", e)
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
