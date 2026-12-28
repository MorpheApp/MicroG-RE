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
// RE changes start
import com.google.android.gms.common.moduleinstall.ModuleAvailabilityResponse.AvailabilityStatus.STATUS_UNKNOWN_MODULE
// RE changes end
import com.google.android.gms.common.moduleinstall.ModuleInstallIntentResponse
import com.google.android.gms.common.moduleinstall.ModuleInstallResponse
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

// RE changes start
class ModuleInstallServiceImpl : IModuleInstallService.Stub() {
    override fun areModulesAvailable(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        val features = request?.features.orEmpty()
        val allAvailable = features.isNotEmpty() && features.all(::isFeatureLocallyAvailable)
        val status = if (allAvailable) STATUS_ALREADY_AVAILABLE else STATUS_UNKNOWN_MODULE
        Log.d(TAG, "areModulesAvailable: features=${features.map { "${it.name}:${it.version}" }} -> $allAvailable")
        runCatching {
            callbacks?.onModuleAvailabilityResponse(Status.SUCCESS, ModuleAvailabilityResponse(allAvailable, status))
        }
    }

    override fun installModules(
        callbacks: IModuleInstallCallbacks?,
        request: ApiFeatureRequest?,
        listener: IModuleInstallStatusListener?
    ) {
        val features = request?.features.orEmpty()
        val allAvailable = features.isNotEmpty() && features.all(::isFeatureLocallyAvailable)
        Log.d(TAG, "installModules: features=${features.map { "${it.name}:${it.version}" }} -> available=$allAvailable")
        if (allAvailable) {
            runCatching { callbacks?.onModuleInstallResponse(Status.SUCCESS, ModuleInstallResponse(0, true)) }
        } else {
            runCatching { callbacks?.onModuleInstallResponse(Status.CANCELED, ModuleInstallResponse(0, false)) }
        }
    }

    override fun getInstallModulesIntent(callbacks: IModuleInstallCallbacks?, request: ApiFeatureRequest?) {
        Log.d(TAG, "getInstallModulesIntent: features=${request?.features?.map { "${it.name}:${it.version}" }}")
        runCatching { callbacks?.onModuleInstallIntentResponse(Status.CANCELED, ModuleInstallIntentResponse(null)) }
    }

    override fun releaseModules(callback: IStatusCallback?, request: ApiFeatureRequest?) {
        Log.d(TAG, "releaseModules: features=${request?.features?.map { "${it.name}:${it.version}" }}")
        runCatching { callback?.onResult(Status.SUCCESS) }
    }

    override fun unregisterListener(callback: IStatusCallback?, listener: IModuleInstallStatusListener?) {
        Log.d(TAG, "unregisterListener")
        runCatching { callback?.onResult(Status.SUCCESS) }
    }

    private fun isFeatureLocallyAvailable(feature: Feature): Boolean {
        val moduleId = FEATURE_TO_DYNAMITE_MODULE[feature.name] ?: return false
        return runCatching {
            Class.forName("com.google.android.gms.dynamite.descriptors.$moduleId.ModuleDescriptor")
            true
        }.getOrDefault(false)
    }

    companion object {
        private val FEATURE_TO_DYNAMITE_MODULE = mapOf(
            "mlkit.barcode.ui" to "com.google.android.gms.vision.barcode",
            "vision.barcode" to "com.google.android.gms.vision.barcode",
            "vision.face" to "com.google.android.gms.vision.face",
            "vision.ica" to "com.google.android.gms.vision.dynamite"
        )
    }
}
// RE changes end
