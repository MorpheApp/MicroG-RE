/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.people

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.microg.gms.auth.AuthConstants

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

    fun readSnapshot(context: Context, accountName: String): OwnerProfileSnapshot? = try {
        withDatabase(context) { readSnapshot(it, accountName) }
    } catch (e: Exception) {
        Log.w(TAG, "readSnapshot failed", e)
        null
    }

    // SQLiteOpenHelper is AutoCloseable only since API 29, use() throws a ClassCastException before that.
    private inline fun <T> withDatabase(context: Context, block: (DatabaseHelper) -> T): T {
        val helper = DatabaseHelper(context)
        try {
            return block(helper)
        } finally {
            helper.close()
        }
    }

    private fun readSnapshot(db: DatabaseHelper, accountName: String): OwnerProfileSnapshot? =
        db.getOwner(accountName).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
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

    fun fetchOwner(context: Context, account: Account): ContentValues? =
        PeopleManager.fetchUserInfo(context, account)

    fun currentId(context: Context, account: Account): String? {
        val am = AccountManager.get(context)
        if (account !in am.getAccountsByType(account.type)) return null
        return am.getUserData(account, AuthConstants.GOOGLE_USER_ID)?.takeIf { it.isNotBlank() }
    }

    suspend fun getOrRefreshSnapshot(
        context: Context, account: Account, fetch: (Context, Account) -> ContentValues?
    ): OwnerProfileSnapshot? {
        val id = currentId(context, account)
        val existing = readSnapshot(context, account.name)
        val verified = existing?.takeIf { id != null && it.gaiaId == id }
        if (verified != null && !verified.displayName.isNullOrEmpty() && !verified.avatarUrl.isNullOrEmpty()) {
            return verified
        }
        // An explicit sync can recover stale rows and accounts which have since added a photo.
        val values = try {
            fetch(context, account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Owner metadata refresh failed", e)
            null
        }
        currentCoroutineContext().ensureActive()
        var current = currentId(context, account)
        if (id != null && id != current) return null
        if (values == null) return verified
        val fetchedId = values.getAsString("gaia_id")
        if (values.getAsString("account_name") != account.name || fetchedId.isNullOrBlank()) return null
        if (current == null) {
            // Signing in normally stores the ID. If it did not, use the ID that belongs to the token
            // of this account, same as LoginActivity. Without it the account never gets a profile.
            val am = AccountManager.get(context)
            if (account !in am.getAccountsByType(account.type)) return null
            am.setUserData(account, AuthConstants.GOOGLE_USER_ID, fetchedId)
            current = fetchedId
        }
        if (fetchedId != current) return null

        withDatabase(context) { helper ->
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                // Do not overwrite a newer login or check-in that completed during the request, use its row.
                if (readSnapshot(helper, account.name) == existing) {
                    val row = db.insertWithOnConflict(DatabaseHelper.OWNERS_TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    if (row == -1L) return null
                }
                currentCoroutineContext().ensureActive()
                if (currentId(context, account) != current) return null
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return readSnapshot(context, account.name)?.takeIf { it.gaiaId == current }
    }
}
