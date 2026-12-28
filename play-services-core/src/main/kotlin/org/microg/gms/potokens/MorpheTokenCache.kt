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

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val PREFERENCES_NAME = "morphe_potokens"

private const val KEY_TOKEN_BYTES = "token"
private const val KEY_CREATED_TIME = "created"
private const val KEY_EXPIRES_TIME = "expires"
private const val KEY_USED_TIME = "used"

// A token with less time left is replaced, because an app can use its token for hours before it asks again.
private val MIN_REMAINING_MILLISECONDS = TimeUnit.HOURS.toMillis(4)

// An app that asks again this soon may need a new token. Must be less than 15 minutes, as YouTube asks that often
// even if its token still works.
private val REJECTED_MILLISECONDS = TimeUnit.MINUTES.toMillis(10)

// A token this new is given again until it expires. Most apps that ask again soon were only closed and opened again,
// and should not use the API each time.
private val NEW_MILLISECONDS = TimeUnit.HOURS.toMillis(3)

/** A token of the Morphe API, and when it expires in milliseconds since 1970. */
class MorpheToken(val bytes: ByteArray, val expiresTime: Long)

/** A token that was saved before, and if a new one is needed for the next time the app asks. */
class SavedToken(val bytes: ByteArray, val needsRenewal: Boolean)

/** Keeps the tokens of the Morphe API in storage, because this process can be stopped at any time. */
class MorpheTokenCache(private val preferences: SharedPreferences) {
    private class Entry(val token: MorpheToken, val createdTime: Long, val usedTime: Long) {
        fun isUsable(now: Long) =
            !isExpired(now) && (isNew(now) || token.expiresTime - now >= MIN_REMAINING_MILLISECONDS)

        fun isNew(now: Long) = now - createdTime < NEW_MILLISECONDS

        /** True also if the clock was set back to before the token was created. */
        fun isExpired(now: Long) = now !in createdTime until token.expiresTime
    }

    constructor(context: Context) : this(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))

    /**
     * The saved token of the app and identifier, or null if there is none that can be used.
     * Also given if a new one is needed, so the app does not have to wait for its token.
     */
    @Synchronized
    fun get(packageName: String, identifier: ByteArray, now: Long = System.currentTimeMillis()): SavedToken? {
        val key = entryKey(packageName, identifier)
        val entry = readEntry(key)?.takeIf { it.isUsable(now) } ?: return null

        val needsRenewal = now - entry.usedTime < REJECTED_MILLISECONDS && !entry.isNew(now)
        preferences.edit { putString(key, toJson(Entry(entry.token, entry.createdTime, now))) }
        return SavedToken(entry.token.bytes, needsRenewal)
    }

    /** The saved token if it still works, even if a new one is needed. For when there is no new one. */
    @Synchronized
    fun getUnexpired(packageName: String, identifier: ByteArray, now: Long = System.currentTimeMillis()): ByteArray? =
        readEntry(entryKey(packageName, identifier))?.takeUnless { it.isExpired(now) }?.token?.bytes

    /** Saves a new token, and removes the tokens that have expired. */
    @Synchronized
    fun put(
        packageName: String,
        identifier: ByteArray,
        token: MorpheToken,
        isGivenToApp: Boolean,
        now: Long = System.currentTimeMillis()
    ) {
        val oldKeys = preferences.all.keys.filter { readEntry(it)?.isExpired(now) != false }
        preferences.edit {
            oldKeys.forEach { remove(it) }
            putString(entryKey(packageName, identifier), toJson(Entry(token, now, if (isGivenToApp) now else 0)))
        }
    }

    private fun toJson(entry: Entry) = JSONObject()
        .put(KEY_TOKEN_BYTES, Base64.encodeToString(entry.token.bytes, Base64.NO_WRAP))
        .put(KEY_EXPIRES_TIME, entry.token.expiresTime)
        .put(KEY_CREATED_TIME, entry.createdTime)
        .put(KEY_USED_TIME, entry.usedTime)
        .toString()

    private fun readEntry(key: String): Entry? {
        val json = preferences.getString(key, null) ?: return null
        return try {
            JSONObject(json).run {
                val bytes = Base64.decode(getString(KEY_TOKEN_BYTES), Base64.NO_WRAP)
                Entry(MorpheToken(bytes, getLong(KEY_EXPIRES_TIME)), getLong(KEY_CREATED_TIME), getLong(KEY_USED_TIME))
            }
        } catch (e: JSONException) {
            Log.w(TAG, "Saved PoToken is damaged", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Saved PoToken is damaged", e)
            null
        }
    }

    /** The identifier belongs to an account, so only its hash is saved. */
    private fun entryKey(packageName: String, identifier: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$packageName|".toByteArray())
        return Base64.encodeToString(digest.digest(identifier), Base64.NO_WRAP)
    }
}
