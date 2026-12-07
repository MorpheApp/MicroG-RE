package org.microg.gms.common

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import org.microg.gms.base.core.BuildConfig
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * utilities to spoof package information
 *
 * An app is only presented as what it declares once the user allowed it, see [SpoofApproval].
 */
// RE changes start
object PackageSpoofUtils {
// RE changes end
    private const val TAG = "SpoofUtils"
    private const val SPOOFED_PACKAGE_NAME_SUFFIX = ".android.gms.SPOOFED_PACKAGE_NAME"
    private const val SPOOFED_PACKAGE_SIGNATURE_SUFFIX = ".android.gms.SPOOFED_PACKAGE_SIGNATURE"
    private val CANDIDATE_SPOOF_PACKAGE_NAME_KEYS = listOf(
        "${BuildConfig.BASE_PACKAGE_NAME}.android.gms.SPOOFED_PACKAGE_NAME",
        "app.morphe.android.gms.SPOOFED_PACKAGE_NAME",
        "app.revanced.android.gms.SPOOFED_PACKAGE_NAME"
    )
    private val CANDIDATE_SPOOF_PACKAGE_SIGNATURE_KEYS = listOf(
        "${BuildConfig.BASE_PACKAGE_NAME}.android.gms.SPOOFED_PACKAGE_SIGNATURE",
        "app.morphe.android.gms.SPOOFED_PACKAGE_SIGNATURE",
        "app.revanced.android.gms.SPOOFED_PACKAGE_SIGNATURE"
    )

    /**
     * How long a claim that was reported to [undecidedClaimListener] is not reported again, by
     * the number of times it was reported. The last of them holds from then on.
     */
    private val REPORT_INTERVALS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)

    /** When a claim was last reported, as [SystemClock.elapsedRealtime], and how many times. */
    private class Report(val time: Long, val count: Int)

    /**
     * Told of a claim the user has not decided on when an app with that claim is turned down, so
     * that the user can be asked. Told with the identity of this app, and again while the app
     * keeps being turned down: the first time may come while the app is not on screen, when the
     * user cannot be asked at once.
     */
    @JvmStatic
    @Volatile
    var undecidedClaimListener: ((Context, SpoofClaim) -> Unit)? = null

    private val reportedClaims = ConcurrentHashMap<String, Report>()

    private fun getMetadataString(meta: Bundle?, candidateKeys: List<String>, suffix: String): String? {
        if (meta == null) return null
        for (key in candidateKeys) {
            val value = meta.getString(key)
            if (!value.isNullOrEmpty()) return value
        }
        for (key in meta.keySet()) {
            if (key != null && key.endsWith(suffix)) {
                val value = meta.getString(key)
                if (!value.isNullOrEmpty()) return value
            }
        }
        return null
    }

    /**
     * spoof the package name of a package, if a spoofed name is set and the user allowed it
     *
     * @param context context used to get package information and the decisions of the user
     * @param realPackageName the real package name
     * @return either the spoofed or the real package name, depending on if the package requested spoofing
     */
    @JvmStatic
    fun spoofPackageName(
        context: Context,
        realPackageName: String?
    ): String? {
        if (realPackageName.isNullOrEmpty()) return realPackageName

        val spoofedPackageName = getApprovedClaim(context, realPackageName)?.spoofedPackageName
        return if (!spoofedPackageName.isNullOrEmpty()) {
            Log.i(TAG, "package name of $realPackageName spoofed to $spoofedPackageName")
            spoofedPackageName
        } else realPackageName
    }

    /**
     * spoof the signature of a package, if a spoofed signature is set and the user allowed it
     *
     * @param context context used to get package information and the decisions of the user
     * @param packageName name of the package to check
     * @param realSignature the real package signature
     * @return either the spoofed or the real signature, depending on if the package requested spoofing
     */
    @JvmStatic
    @JvmName("spoofStringSignature")
    fun spoofSignature(
        context: Context,
        packageName: String?,
        realSignature: String?
    ): String? {
        if (packageName.isNullOrEmpty()) return realSignature

        val spoofedSignature = getApprovedClaim(context, packageName)?.spoofedSignature
        return if (!spoofedSignature.isNullOrEmpty()) {
            Log.i(TAG, "package signature of $packageName spoofed to $spoofedSignature")
            spoofedSignature
        } else realSignature
    }

    /**
     * spoof the signature of a package, if a spoofed signature is set and the user allowed it
     *
     * @param context context used to get package information and the decisions of the user
     * @param packageName name of the package to check
     * @param realSignature the real package signature
     * @return either the spoofed or the real signature, depending on if the package requested spoofing
     */
    @JvmStatic
    @JvmName("spoofBytesSignature")
    fun spoofSignature(
        context: Context,
        packageName: String?,
        realSignature: ByteArray?
    ): ByteArray? {
        if (packageName.isNullOrEmpty()) return realSignature

        val spoofedSignatureString = getApprovedClaim(context, packageName)?.spoofedSignature
        return if (!spoofedSignatureString.isNullOrEmpty()) {
            Log.i(TAG, "package signature of $packageName spoofed to $spoofedSignatureString")

            // convert hex string to bytes
            spoofedSignatureString.chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
        } else realSignature
    }

    /**
     * the signature digest to present a package with in place of its real one, if the user
     * allowed it: the one that goes with its package name alone, see
     * [PackageUtils.implicitSignatureDigest], or else the one it declares
     *
     * A package that is not installed cannot ask for anything, so its name is all there is to go
     * by: such a name comes from this app, as the original of an allowed fork does.
     *
     * @param context context used to get package information and the decisions of the user
     * @param packageName name of the package to check
     * @return the signature digest to present the package with, or null to use its real one
     */
    @JvmStatic
    fun approvedSignatureDigest(context: Context, packageName: String?): String? {
        if (packageName.isNullOrEmpty()) return null
        val implicitSignature = PackageUtils.implicitSignatureDigest(packageName)
        val info = getPackageInfo(context.packageManager, packageName) ?: return implicitSignature
        val claim = readClaim(info)
        // The package is signed with this very signature, as the original is
        if (implicitSignature != null && claim?.implicitSignature == null) return implicitSignature
        if (claim == null || !isApproved(context, claim)) return null
        return implicitSignature ?: claim.spoofedSignature
    }

    /**
     * get what an installed package asks to be presented as
     *
     * @param packageManager manager used to get package information
     * @param packageName name of the package to get the claim of
     * @return the claim, or null if the package is not installed or asks for nothing
     */
    @JvmStatic
    fun readClaim(packageManager: PackageManager, packageName: String): SpoofClaim? =
        getPackageInfo(packageManager, packageName)?.let { readClaim(it) }

    /**
     * get what a package asks to be presented as
     *
     * @param info package information that includes the meta-data and the signatures
     * @return the claim, or null if the package asks for nothing but what it is
     */
    @JvmStatic
    fun readClaim(info: PackageInfo): SpoofClaim? {
        val packageName = info.packageName ?: return null
        @Suppress("DEPRECATION")
        val certificates = info.signatures?.map { it.toByteArray() }.orEmpty()
        val realSignature = certificates.firstOrNull()?.let { digest("SHA1", it) }
        val meta = info.applicationInfo?.metaData

        val spoofedPackageName = getMetadataString(meta, CANDIDATE_SPOOF_PACKAGE_NAME_KEYS, SPOOFED_PACKAGE_NAME_SUFFIX)
            ?.takeIf { it != packageName }
        val spoofedSignature = getMetadataString(meta, CANDIDATE_SPOOF_PACKAGE_SIGNATURE_KEYS, SPOOFED_PACKAGE_SIGNATURE_SUFFIX)
            ?.takeIf { it != realSignature }
        val implicitSignature = PackageUtils.implicitSignatureDigest(packageName)
            ?.takeIf { it != realSignature }
        if (spoofedPackageName == null && spoofedSignature == null && implicitSignature == null) return null

        return SpoofClaim(
            packageName,
            certificates.map { digest("SHA-256", it) }.sorted(),
            spoofedPackageName,
            spoofedSignature,
            implicitSignature
        )
    }

    /**
     * get the claim of a package, if it may be presented as what it asks for
     *
     * Read from the installed package every time, as an update or another app that takes over
     * the package name changes what is claimed and by whom.
     */
    private fun getApprovedClaim(context: Context, packageName: String): SpoofClaim? {
        val claim = readClaim(context.packageManager, packageName) ?: return null
        return if (isApproved(context, claim)) claim else null
    }

    private fun isApproved(context: Context, claim: SpoofClaim): Boolean {
        val state = SpoofApproval.getState(context, claim)
        if (state == SpoofApproval.State.ALLOWED) return true
        if (SpoofApproval.isTrusted(context, claim.packageName)) return true
        if (state == SpoofApproval.State.UNDECIDED) reportUndecided(context, claim)
        return false
    }

    private fun reportUndecided(context: Context, claim: SpoofClaim) {
        val listener = undecidedClaimListener ?: return
        val now = SystemClock.elapsedRealtime()
        val last = reportedClaims[claim.id]
        if (last != null && now - last.time < REPORT_INTERVALS_MS[minOf(last.count, REPORT_INTERVALS_MS.size) - 1]) return
        // Of two threads that get here at once, the one that stores its report makes it
        val report = Report(now, (last?.count ?: 0) + 1)
        val stored = if (last == null) reportedClaims.putIfAbsent(claim.id, report) == null else reportedClaims.replace(claim.id, last, report)
        if (!stored) return
        // Called while serving the app that makes the claim, whose identity must not be acted with
        val identity = Binder.clearCallingIdentity()
        try {
            listener(context, claim)
        } catch (e: RuntimeException) {
            Log.w(TAG, "failed to report the claim of ${claim.packageName}", e)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    /**
     * get package information with the meta-data and the signatures
     *
     * @param packageManager manager used to get package information
     * @param packageName name of the package to get information of
     * @return package information, or null if the package is not installed
     */
    private fun getPackageInfo(packageManager: PackageManager, packageName: String): PackageInfo? {
        return try {
            // PackageManager.getPackageInfo() has been deprecated in targetSdkVersion 30+
            // To solve this, add the QUERY_ALL_PACKAGES permission to AndroidManifest.xml
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_META_DATA or PackageManager.GET_SIGNATURES)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun digest(algorithm: String, bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }
}
