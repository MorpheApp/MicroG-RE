/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.people

import android.accounts.Account
import android.content.Context
import android.util.Log

internal data class OwnerProfileSnapshot(
    val accountName: String,
    val gaiaId: String?,
    val displayName: String?,
    val givenName: String?,
    val familyName: String?,
    val avatarUrl: String?
)

internal object OwnerProfileHelper {
    private const val TAG = "OwnerProfileHelper"

    fun readSnapshot(context: Context, accountName: String): OwnerProfileSnapshot? {
        val db = DatabaseHelper(context)
        return try {
            db.getOwner(accountName).use { cursor ->
                if (!cursor.moveToFirst()) return null
                fun colString(name: String): String? {
                    val idx = cursor.getColumnIndex(name)
                    if (idx < 0 || cursor.isNull(idx)) return null
                    return cursor.getString(idx)?.takeIf { it.isNotEmpty() }
                }
                OwnerProfileSnapshot(
                    accountName = accountName,
                    gaiaId = colString("gaia_id"),
                    displayName = colString("display_name"),
                    givenName = colString("given_name"),
                    familyName = colString("family_name"),
                    avatarUrl = colString("avatar")
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "readSnapshot failed for $accountName", e)
            null
        } finally {
            db.close()
        }
    }

    fun getOrRefreshSnapshot(context: Context, account: Account): OwnerProfileSnapshot? {
        val existing = readSnapshot(context, account.name)
        if (existing != null && !existing.displayName.isNullOrEmpty() && !existing.avatarUrl.isNullOrEmpty()) {
            return existing
        }
        runCatching {
            PeopleManager.loadUserInfo(context, account)
        }.onFailure {
            Log.w(TAG, "loadUserInfo failed for ${account.name}", it)
        }
        return readSnapshot(context, account.name) ?: existing
    }
}
