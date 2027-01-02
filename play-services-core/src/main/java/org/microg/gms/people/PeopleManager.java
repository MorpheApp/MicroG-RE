/*
 * Copyright (C) 2013-2017 microG Project Team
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

package org.microg.gms.people;

import android.accounts.Account;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.android.gms.common.Scopes;

import org.json.JSONObject;
import org.microg.gms.auth.AuthConstants;
import org.microg.gms.auth.AuthManager;
import org.microg.gms.auth.AuthResponse;
import org.microg.gms.common.Constants;
import org.microg.gms.common.Utils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;

public class PeopleManager {
    private static final String TAG = "GmsPeopleManager";
    public static final String USERINFO_SCOPE = "oauth2:" + Scopes.USERINFO_PROFILE;
    public static final String USERINFO_URL = "https://www.googleapis.com/oauth2/v1/userinfo";
    public static final String REGEX_SEARCH_USER_PHOTO = "https?\\:\\/\\/lh([0-9]*)\\.googleusercontent\\.com/";

    public static String getDisplayName(Context context, String accountName) {
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        String displayName = null;
        try {
            if (cursor.moveToNext()) {
                int idx = cursor.getColumnIndex("display_name");
                if (idx >= 0 && !cursor.isNull(idx)) displayName = cursor.getString(idx);
            }
        } finally {
            cursor.close();
            databaseHelper.close();
        }
        return displayName;
    }

    public static String getGivenName(Context context, String accountName) {
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        String displayName = null;
        try {
            if (cursor.moveToNext()) {
                int idx = cursor.getColumnIndex("given_name");
                if (idx >= 0 && !cursor.isNull(idx)) displayName = cursor.getString(idx);
            }
        } finally {
            cursor.close();
            databaseHelper.close();
        }
        return displayName;
    }

    // Morphe MicroG changes start
    private static String getOwnerAvatarUrl(Context context, String accountName) {
        DatabaseHelper databaseHelper = new DatabaseHelper(context);
        Cursor cursor = databaseHelper.getOwner(accountName);
        String url = null;
        if (cursor.moveToNext()) {
            int idx = cursor.getColumnIndex("avatar");
            if (idx >= 0 && !cursor.isNull(idx)) url = cursor.getString(idx);
        }
        cursor.close();
        databaseHelper.close();
        return url;
    }
    // Morphe MicroG changes end

    public static File getOwnerAvatarFile(Context context, String accountName, boolean network) {
        // Morphe MicroG changes start
        String url = getOwnerAvatarUrl(context, accountName);
        if (url == null && network) {
            // Only signing in and the check-in load the name and the avatar. An account that was copied from
            // the old MicroG, imported or restored from a backup does not have them yet.
            loadUserInfo(context, new Account(accountName, AuthConstants.DEFAULT_ACCOUNT_TYPE));
            url = getOwnerAvatarUrl(context, accountName);
        }
        // Morphe MicroG changes end
        if (url == null) return null;
        String urlLastPart = url.replaceFirst(REGEX_SEARCH_USER_PHOTO, "");
        File file = new File(context.getCacheDir(), urlLastPart);
        if (!file.getParentFile().mkdirs() && file.exists()) {
            return file;
        }
        if (!network) return null;
        try {
            URLConnection conn = new URL(url).openConnection();
            // Morphe MicroG changes start
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            // Morphe MicroG changes end
            conn.setDoInput(true);
            byte[] bytes = Utils.readStreamToEnd(conn.getInputStream());
            FileOutputStream outputStream = new FileOutputStream(file);
            outputStream.write(bytes);
            outputStream.close();
            return file;
        } catch (Exception e) {
            Log.w(TAG, "Could not load owner avatar");
            return null;
        }

    }

    public static Bitmap getOwnerAvatarBitmap(Context context, String accountName, boolean network) {
        File avaterFile = getOwnerAvatarFile(context, accountName, network);
        if (avaterFile == null) return null;
        return BitmapFactory.decodeFile(avaterFile.getPath());
    }

    public static void updateOwnerAvatar(Context context, String accountName, String newAvatar) {
        try (DatabaseHelper databaseHelper = new DatabaseHelper(context); SQLiteDatabase db = databaseHelper.getWritableDatabase()) {
            ContentValues contentValues = new ContentValues();
            contentValues.put("avatar", newAvatar);
            int rowsAffected = db.update(DatabaseHelper.OWNERS_TABLE, contentValues, "account_name = ?", new String[]{accountName});
            Log.d(TAG, "updateOwnerAvatar affected: " + rowsAffected);
        } catch (Exception e) {
            Log.e(TAG, "Error updating avatar");
        }
    }

    public static String loadUserInfo(Context context, Account account) {
        try {
            ContentValues values = fetchUserInfo(account, getUserInfoAuthKey(context, account));
            if (values == null) return null;
            try (DatabaseHelper db = new DatabaseHelper(context)) {
                db.putOwner(values);
            }
            return values.getAsString("gaia_id");
        } catch (Exception e) {
            Log.w(TAG, "Could not load owner information");
            return null;
        }
    }

    // Fetch separately so MDI can verify the account again before updating the People row.
    @Nullable
    static ContentValues fetchUserInfo(Context context, Account account) throws Exception {
        // MDI must not install an ID or token from an in-flight request on a replacement account.
        AuthManager authManager = new AuthManager(context, account.name, Constants.GOOGLE_GMS_PACKAGE_NAME, USERINFO_SCOPE);
        authManager.persistAuthResponse = false;
        return fetchUserInfo(account, getUserInfoAuthKey(authManager));
    }

    @Nullable
    private static ContentValues fetchUserInfo(Account account, String auth) throws Exception {
        if (auth == null || auth.isEmpty()) return null;
        HttpURLConnection conn = (HttpURLConnection) new URL(USERINFO_URL).openConnection();
        try {
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.addRequestProperty("Authorization", "Bearer " + auth);
            int responseCode = conn.getResponseCode();
            if (responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "Could not load owner information, response code " + responseCode);
                return null;
            }
            JSONObject info;
            try (InputStream input = conn.getInputStream()) {
                info = new JSONObject(new String(Utils.readStreamToEnd(input)));
            }
            ContentValues contentValues = new ContentValues();
            contentValues.put("account_name", account.name);
            if (!info.isNull("id")) contentValues.put("gaia_id", info.getString("id"));
            if (!info.isNull("picture")) contentValues.put("avatar", info.getString("picture"));
            if (!info.isNull("name")) contentValues.put("display_name", info.getString("name"));
            if (!info.isNull("given_name")) contentValues.put("given_name", info.getString("given_name"));
            if (!info.isNull("family_name")) contentValues.put("family_name", info.getString("family_name"));
            long now = System.currentTimeMillis();
            contentValues.put("last_sync_start_time", now);
            contentValues.put("last_sync_finish_time", now);
            contentValues.put("last_successful_sync_time", now);
            contentValues.put("last_full_people_sync_time", now);
            return contentValues;
        } finally {
            conn.disconnect();
        }
    }

    public static String getUserInfoAuthKey(Context context, Account account) {
        return getUserInfoAuthKey(new AuthManager(context, account.name, Constants.GOOGLE_GMS_PACKAGE_NAME, USERINFO_SCOPE));
    }

    private static String getUserInfoAuthKey(AuthManager authManager) {
        authManager.setPermitted(true);
        String result = authManager.getAuthToken();
        if (result == null) {
            try {
                AuthResponse response = authManager.requestAuthWithBackgroundResolution(false);
                result = response.auth;
            } catch (IOException e) {
                Log.w(TAG, "Owner authorization failed");
                return null;
            }
        }
        return result;
    }
}
