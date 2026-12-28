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

package org.microg.gms.potokens

import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.Feature
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Status
import com.google.android.gms.common.api.internal.IStatusCallback
import com.google.android.gms.common.internal.ConnectionInfo
import com.google.android.gms.common.internal.GetServiceRequest
import com.google.android.gms.common.internal.IGmsCallbacks
import com.google.android.gms.potokens.PoToken
import com.google.android.gms.potokens.internal.IPoTokensService
import com.google.android.gms.potokens.internal.ITokenCallbacks
import org.microg.gms.BaseService
import org.microg.gms.common.GmsService
import org.microg.gms.common.PackageUtils
import org.microg.gms.profile.ProfileManager
import org.microg.gms.utils.singleInstanceOf

private val FEATURES = arrayOf(Feature("PO_TOKENS", 1))

/**
 * Only apps with this package name prefix, or with one of [ORIGINAL_PACKAGE_NAMES] or [ROM_PACKAGE_NAMES],
 * can use these services.
 * The "Clone app" patch adds it to the package name of every YouTube and YouTube Music clone.
 */
private const val MORPHE_PACKAGE_NAME_PREFIX = "app.morphe."

/** The "Clone app" patch can also keep the original package name of these apps. */
private val ORIGINAL_PACKAGE_NAMES = setOf(
    "com.google.android.youtube",
    "com.google.android.apps.youtube.music"
)

/**
 * Some ROMs only turn on features for the package names of certain apps, so the "Clone app" patch can also use these.
 * Must be the same as the list of the "MicroG support" patch.
 */
private val ROM_PACKAGE_NAMES = setOf(
    "app.podcast.cosmos",
    "bubei.tingshu",
    "cmccwm.mobilemusic",
    "cn.kuwo.player",
    "cn.missevan",
    "cn.wenyu.bodian",
    "com.amazon.avod.thirdpartyclient",
    "com.android.bbkmusic",
    "com.apple.android.music",
    "com.audio.tingting",
    "com.baidu.netdisk",
    "com.crunchyroll.crunchyroid",
    "com.dragon.read",
    "com.google.android.apps.youtube.kids",
    "com.google.android.videos",
    "com.hiby.music",
    "com.hulu.plus",
    "com.imdb.mobile",
    "com.kmxs.reader",
    "com.kugou.android",
    "com.kugou.android.elder",
    "com.kugou.android.lite",
    "com.kugou.viper",
    "com.luna.music",
    "com.mxtech.videoplayer.ad",
    "com.mxtech.videoplayer.pro",
    "com.netease.cloudmusic",
    "com.netflix.mediaclient",
    "com.salt.music",
    "com.shinyv.cnr",
    "com.shuqi.controller",
    "com.spotify.music",
    "com.tencent.blackkey",
    "com.tencent.qqmusic",
    "com.tencent.qqmusiclite",
    "com.tencent.qqmusicpad",
    "com.ting.mp3.android",
    "com.vimeo.android.videoapp",
    "com.ximalaya.ting.android",
    "com.ximalaya.ting.lite",
    "com.xs.fm",
    "com.xs.fm.lite",
    "com.yibasan.lizhifm",
    "com.zhiliaoapp.musically",
    "fm.qingting.qtradio",
    "org.videolan.vlc",
    "tv.twitch.android.app"
)

private const val API_STATEMENT_KEY = "app.morphe.microg.api.statement"

private fun isAllowedPackageName(packageName: String) =
    packageName.startsWith(MORPHE_PACKAGE_NAME_PREFIX)
            || packageName in ORIGINAL_PACKAGE_NAMES
            || packageName in ROM_PACKAGE_NAMES

/** Makes the token of an identifier. */
private typealias TokenSource = suspend (ByteArray) -> ByteArray

/**
 * Gives out the tokens of the Morphe API, which work in YouTube and YouTube Music.
 *
 * The API is a private service that only the official Morphe patches may use.
 */
class MorpheApiPoTokensService : MorphePoTokensService() {
    override fun createTokenSource(callingPackage: String, request: GetServiceRequest): TokenSource? {
        val statement = request.extras?.getString(API_STATEMENT_KEY)
        if (statement.isNullOrEmpty()) {
            Log.w(TAG, "$callingPackage cannot use the Morphe API. " +
                    "It is a private service, and only for the official Morphe patches.")
            return null
        }
        return { identifier -> remoteService.callPoToken(callingPackage, statement, identifier) }
    }
}

/** Makes the tokens on the device, which only work in YouTube. */
class MorpheLocalPoTokensService : MorphePoTokensService() {
    override fun createTokenSource(callingPackage: String, request: GetServiceRequest): TokenSource =
        { identifier -> remoteService.createLocalPoToken(callingPackage, identifier) }
}

/**
 * Only used by apps that ask for one of these services by its own action,
 * while [PoTokensService] always is the service of microG.
 */
abstract class MorphePoTokensService : BaseService(TAG, GmsService.PO_TOKENS) {

    protected val remoteService: RemoteService
        get() = singleInstanceOf { RemoteService(applicationContext) }

    /** What makes the tokens of the app, or null if the app cannot use this service. */
    protected abstract fun createTokenSource(callingPackage: String, request: GetServiceRequest): TokenSource?

    override fun handleServiceRequest(callback: IGmsCallbacks, request: GetServiceRequest, service: GmsService) {
        val callingPackage = PackageUtils.getAndCheckCallingPackageWithoutSpoofing(this, null)
        if (callingPackage == null || !isAllowedPackageName(callingPackage)) {
            Log.w(TAG, "Not a Morphe app: $callingPackage")
            callback.onPostInitComplete(ConnectionResult.API_DISABLED, null, null)
            return
        }

        ProfileManager.ensureInitialized(this)
        val tokenSource = createTokenSource(callingPackage, request)
        if (tokenSource == null) {
            callback.onPostInitComplete(ConnectionResult.API_DISABLED, null, null)
            return
        }
        callback.onPostInitCompleteWithConnectionInfo(
            CommonStatusCodes.SUCCESS,
            MorphePoTokensServiceImpl(lifecycle, tokenSource),
            ConnectionInfo().apply { features = FEATURES }
        )
    }
}

private class MorphePoTokensServiceImpl(
    override val lifecycle: Lifecycle,
    private val createToken: TokenSource
) : IPoTokensService.Stub(), LifecycleOwner {

    override fun responseStatus(call: IStatusCallback, code: Int) {
        call.onResult(Status.SUCCESS)
    }

    override fun responseStatusToken(call: ITokenCallbacks, i: Int, bArr: ByteArray) {
        lifecycleScope.launchWhenStarted {
            runCatching {
                val bytes = createToken(bArr)
                Log.d(TAG, "Morphe token result: ${bytes.size}")
                call.responseToken(Status.SUCCESS, PoToken(bytes))
            }.onFailure { e ->
                // Always answer, so the caller never waits forever for a token
                Log.w(TAG, "responseStatusToken failed", e)
                runCatching { call.responseToken(Status(CommonStatusCodes.INTERNAL_ERROR), null) }
                    .onFailure { Log.w(TAG, "The app did not get the answer", it) }
            }
        }
    }
}
