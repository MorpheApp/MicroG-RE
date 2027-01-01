/*
 * SPDX-FileCopyrightText: 2023 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.moduleinstall

import android.util.Log
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus.STATUS_ALREADY_AVAILABLE
// Morphe MicroG changes start
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus.STATUS_UNKNOWN_MODULE
// Morphe MicroG changes end
import com.google.android.gms.common.moduleinstall.ModuleInstallIntentResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallResponse
// Morphe MicroG changes start
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusCodes
// Morphe MicroG changes end
import com.google.android.gms.common.moduleinstall.internal.ApiFeatureRequest
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallCallbacks
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallService
import com.google.android.gms.common.moduleinstall.internal.IModuleInstallStatusListener
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService

private const val TAG = "ModuleInstall"

class ModuleInstallService : BaseService(TAG, GmsService.MODULE_INSTALL) {
    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val binder = ModuleInstallServiceImpl().asBinder()
        callback.onPostInitCompleteWithConnectionInfo(CommonStatusCodes.SUCCESS, binder, ConnectionInfo().apply {
            features = arrayOf(Feature("moduleinstall", 7))
        })
    }
}

// Morphe MicroG changes start
class ModuleInstallServiceImpl : IModuleInstallService.Stub() {
    override fun areModulesAvailable(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        val allAvailable = areFeaturesLocallyAvailable(request)
        Log.d(TAG, "areModulesAvailable: $request -> $allAvailable")
        val status = if (allAvailable) STATUS_ALREADY_AVAILABLE else STATUS_UNKNOWN_MODULE
        runCatching { callbacks?.onModuleAvailabilityResponse(Status.SUCCESS, ModuleAvailabilityResponse(allAvailable, status)) }
            .onFailure { Log.w(TAG, "areModulesAvailable callback failed", it) }
    }

    override fun installModules(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?, listener: IModuleInstallStatusListener?) {
        val status = getInstallStatus(request)
        Log.d(TAG, "installModules: $request -> $status")
        runCatching {
            if (request?.urgent == false) {
                // Sent by ModuleInstallClient.deferredInstall, which only handles onStatus
                callbacks?.onStatus(status)
            } else {
                // Nothing is ever downloaded, so the client can always drop its listener
                callbacks?.onModuleInstallResponse(status, ModuleInstallResponse(0, true))
            }
        }.onFailure { Log.w(TAG, "installModules callback failed", it) }
    }

    override fun getInstallModulesIntent(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        val status = getInstallStatus(request)
        Log.d(TAG, "getInstallModulesIntent: $request -> $status")
        // Success with a null intent means the modules are already installed
        runCatching { callbacks?.onModuleInstallIntentResponse(status, ModuleInstallIntentResponse(null)) }
            .onFailure { Log.w(TAG, "getInstallModulesIntent callback failed", it) }
    }

    override fun releaseModules(callback: IStatusCallback?, request: ApiFeatureRequest?) {
        Log.d(TAG, "releaseModules: $request")
        runCatching { callback?.onResult(Status.SUCCESS) }
            .onFailure { Log.w(TAG, "releaseModules callback failed", it) }
    }

    override fun unregisterListener(callback: IStatusCallback?, listener: IModuleInstallStatusListener?) {
        Log.d(TAG, "unregisterListener")
        runCatching { callback?.onResult(Status.SUCCESS) }
            .onFailure { Log.w(TAG, "unregisterListener callback failed", it) }
    }

    private fun getInstallStatus(request: ApiFeatureRequest?): Status =
        if (areFeaturesLocallyAvailable(request)) Status.SUCCESS
        else Status(ModuleInstallStatusCodes.UNKNOWN_MODULE, "Unknown module")

    // An empty request counts as available, same as in ModuleInstallClient
    private fun areFeaturesLocallyAvailable(request: ApiFeatureRequest?): Boolean =
        request?.features.orEmpty().all(::isFeatureLocallyAvailable)

    private fun isFeatureLocallyAvailable(feature: Feature): Boolean {
        val moduleId = FEATURE_TO_DYNAMITE_MODULE[feature.name] ?: return false
        return try {
            Class.forName("com.google.android.gms.dynamite.descriptors.$moduleId.ModuleDescriptor")
            true
        } catch (e: ClassNotFoundException) {
            Log.w(TAG, "No module descriptor for ${feature.name}", e)
            false
        }
    }

    companion object {
        // Only features that are implemented here. Image labeling (vision.ica) is not: clients load it from
        // com.google.android.gms.vision.ica, and vision.dynamite has no image labeler either.
        private val FEATURE_TO_DYNAMITE_MODULE = mapOf(
            "mlkit.barcode.ui" to "com.google.android.gms.vision.barcode",
            "vision.barcode" to "com.google.android.gms.vision.barcode",
            "vision.face" to "com.google.android.gms.vision.face"
        )
    }
}
// Morphe MicroG changes end
