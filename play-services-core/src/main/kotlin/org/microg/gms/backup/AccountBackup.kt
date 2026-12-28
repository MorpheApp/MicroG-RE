/*
 * This file contains code modified from
 * https://gitlab.e.foundation/e/os/GmsCore
 * https://gitlab.e.foundation/e/os/GmsCore/-/commit/1ef309b660ed6dfd880864236207518f672c4af4
 *
 * Modified and refactored by Morphe on September 1st 2026.
 * https://github.com/MorpheApp/morphe-microg
 */

/*
 * SPDX-FileCopyrightText: 2026 Murena SAS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.backup

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import com.google.gson.reflect.TypeToken
import org.microg.gms.auth.AuthConstants

data class AccountBackupData(
    val name: String,
    val type: String,
    val password: String?,
    val userData: Map<String, String>,
    val authTokens: Map<String, String>
)

/**
 * Serialization of microG Google accounts to/from the JSON format shared by the
 * system backup agent (GmsBackupAgent) and the manual export/import feature in
 * the account settings screen.
 */
object AccountBackup {
    const val FILE_NAME = "accounts_backup.json"

    val USER_DATA_KEYS = listOf(
        "flags",
        "services",
        "oauthAccessToken",
        "firstName",
        "lastName",
        "GoogleUserId"
    )

    val AUTH_TOKEN_KEYS = listOf(
        "SID",
        "LSID"
    )

    /** Serializes all accounts of the default account type to JSON. */
    fun serializeAccounts(context: Context): String {
        val accountManager = AccountManager.get(context)
        val accounts = accountManager.getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE)
        return Gson().toJson(accounts.map { readAccount(accountManager, it) })
    }

    /** Reads everything needed to add the account again, here or in another MicroG. */
    fun readAccount(accountManager: AccountManager, account: Account): AccountBackupData {
        val userData = USER_DATA_KEYS.mapNotNull { key ->
            accountManager.getUserData(account, key)?.let { key to it }
        }.toMap()
        val authTokens = AUTH_TOKEN_KEYS.mapNotNull { key ->
            accountManager.peekAuthToken(account, key)?.let { key to it }
        }.toMap()
        return AccountBackupData(account.name, account.type, accountManager.getPassword(account), userData, authTokens)
    }

    /** Parses the account backup JSON, or null if it is invalid or empty. */
    fun parseAccounts(json: String): List<AccountBackupData>? {
        if (json.isBlank()) return null
        return try {
            Gson().fromJson(json, object : TypeToken<List<AccountBackupData>>() {}.type)
        } catch (e: JsonSyntaxException) {
            null
        }
    }

    /**
     * Restores accounts from the backup JSON. Returns the number of accounts
     * restored, or -1 if the JSON could not be parsed.
     */
    fun restoreAccounts(context: Context, json: String): Int {
        val accountBackups = parseAccounts(json) ?: return -1
        val accountManager = AccountManager.get(context)
        return accountBackups.count { restoreAccount(accountManager, it) }
    }

    /**
     * Adds the account to this app, unless it already has it. The account type of the backup is
     * not used: backups made before MicroG 8.0 have the account type of the old package name,
     * which this app cannot add accounts to.
     *
     * @return If the account was added.
     */
    fun restoreAccount(accountManager: AccountManager, account: AccountBackupData): Boolean {
        val newAccount = Account(account.name, AuthConstants.DEFAULT_ACCOUNT_TYPE)
        if (newAccount in accountManager.getAccountsByType(newAccount.type)) return false
        if (!accountManager.addAccountExplicitly(newAccount, account.password, null)) return false
        for ((key, value) in account.userData) {
            accountManager.setUserData(newAccount, key, value)
        }
        for ((key, value) in account.authTokens) {
            accountManager.setAuthToken(newAccount, key, value)
        }
        return true
    }
}
