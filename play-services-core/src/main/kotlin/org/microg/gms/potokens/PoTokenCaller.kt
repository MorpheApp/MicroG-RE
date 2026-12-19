/*
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.potokens

internal class PoTokenCaller(private val uid: Int, requestedPackage: String?, uidPackages: Array<out String>?) {
    val packageName: String

    init {
        if (requestedPackage.isNullOrBlank() || requestedPackage !in uidPackages.orEmpty()) {
            throw SecurityException("PoToken package does not belong to the calling UID")
        }
        packageName = requestedPackage
    }

    // A client can pass its service binder to another process.
    fun checkUid(callingUid: Int) {
        if (callingUid != uid) throw SecurityException("PoToken caller UID changed")
    }
}
