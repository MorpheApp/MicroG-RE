/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.mobstore

import android.net.Uri
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.mobstore.OpenFileDescriptorResponse
import com.google.android.gms.mobstore.internal.IMobStoreFileCallbacks
import com.google.android.gms.mobstore.internal.IMobStoreFileService
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.utils.warnOnTransactionIssues
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

private const val TAG = "MobStoreFileService"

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

private class MobStoreFileServiceImpl(
    private val rootDir: File,
    private val callingPackage: String
) : IMobStoreFileService.Stub() {

    private fun invalidArgStatus(message: String): Status =
        Status(CommonStatusCodes.DEVELOPER_ERROR, message)

    override fun openFileDescriptor(callbacks: IMobStoreFileCallbacks?, uri: Uri?, mode: Int) {
        if (callbacks == null) return
        val target = resolveTarget(uri)
        if (target == null) {
            Log.w(TAG, "openFileDescriptor: invalid uri=$uri for $callingPackage")
            runCatching { callbacks.onFileDescriptorOpened(invalidArgStatus("Invalid MobStore URI"), null) }
            return
        }

        try {
            val isWrite = mode != 0
            val pfdMode = if (isWrite) {
                target.parentFile?.mkdirs()
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE
            } else {
                if (!target.exists()) {
                    Log.d(TAG, "openFileDescriptor(READ): missing $uri for $callingPackage")
                    callbacks.onFileDescriptorOpened(Status(33500, "File not found"), null)
                    return
                }
                ParcelFileDescriptor.MODE_READ_ONLY
            }

            val pfd = ParcelFileDescriptor.open(target, pfdMode)
            Log.d(TAG, "openFileDescriptor(${if (isWrite) "WRITE" else "READ"}): $uri -> ${target.name} for $callingPackage")
            callbacks.onFileDescriptorOpened(Status.SUCCESS, OpenFileDescriptorResponse(pfd))
        } catch (e: FileNotFoundException) {
            Log.d(TAG, "openFileDescriptor: not found $uri for $callingPackage")
            runCatching { callbacks.onFileDescriptorOpened(Status(33500, e.message ?: "File not found"), null) }
        } catch (e: IOException) {
            Log.w(TAG, "openFileDescriptor failed for $uri ($callingPackage)", e)
            runCatching { callbacks.onFileDescriptorOpened(Status.INTERNAL_ERROR, null) }
        }
    }

    override fun deleteFile(callbacks: IMobStoreFileCallbacks?, uri: Uri?) {
        if (callbacks == null) return
        val target = resolveTarget(uri)
        if (target == null) {
            runCatching { callbacks.onDeleted(invalidArgStatus("Invalid MobStore URI")) }
            return
        }
        val deleted = !target.exists() || target.delete()
        Log.d(TAG, "deleteFile: $uri deleted=$deleted for $callingPackage")
        runCatching {
            callbacks.onDeleted(if (deleted) Status.SUCCESS else Status.INTERNAL_ERROR)
        }
    }

    override fun rename(callbacks: IMobStoreFileCallbacks?, fromUri: Uri?, toUri: Uri?) {
        if (callbacks == null) return
        val from = resolveTarget(fromUri)
        val to = resolveTarget(toUri)
        if (from == null || to == null) {
            runCatching { callbacks.onRenamed(invalidArgStatus("Invalid MobStore URI")) }
            return
        }
        if (!from.exists()) {
            runCatching { callbacks.onRenamed(Status(33500, "Source file not found")) }
            return
        }
        to.parentFile?.mkdirs()
        if (to.exists()) to.delete()
        val ok = from.renameTo(to)
        Log.d(TAG, "rename: $fromUri -> $toUri ok=$ok for $callingPackage")
        runCatching {
            callbacks.onRenamed(if (ok) Status.SUCCESS else Status.INTERNAL_ERROR)
        }
    }

    private fun resolveTarget(uri: Uri?): File? {
        if (uri == null || uri.scheme != "android") return null
        val segments = uri.pathSegments ?: return null
        if (segments.isEmpty()) return null
        val callerRoot = File(rootDir, sanitizeSegment(callingPackage)).canonicalFile
        var current = callerRoot
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") return null
            current = File(current, sanitizeSegment(segment))
        }
        val canonical = current.canonicalFile
        if (!canonical.path.startsWith(callerRoot.path + File.separator)) return null
        return canonical
    }

    private fun sanitizeSegment(segment: String): String =
        segment.replace('/', '_').replace('\\', '_').replace('\u0000', '_')

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        warnOnTransactionIssues(code, reply, flags, TAG) { super.onTransact(code, data, reply, flags) }
}
