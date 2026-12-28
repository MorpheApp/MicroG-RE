/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/405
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

package org.microg.gms.maps;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.microg.gms.common.Constants;

/**
 * The "Map renderer" choice from MicroG's Location settings, as the maps code sees it.
 *
 * <p>The maps code mostly runs inside the app that shows the map: its Maps SDK loads this APK's
 * code into its own process. There the settings file of this app cannot be read, so the choice
 * is asked from MicroG's read-only maps settings provider, which answers for any app.</p>
 */
public final class MapRendererSettings {
    private static final String TAG = "GmsMapSettings";

    /** Authority suffix, after MicroG's package name. */
    public static final String AUTHORITY_SUFFIX = ".microg.maps";
    /** "mapbox", "vtm", "stadia" or "hms". */
    public static final String COLUMN_ENGINE = "map_engine";
    /** The API key of the selected engine, or null when it takes none or none is set. */
    public static final String COLUMN_API_KEY = "api_key";

    public static final String ENGINE_MAPBOX = "mapbox";
    public static final String ENGINE_VTM = "vtm";
    public static final String ENGINE_STADIA = "stadia";
    public static final String ENGINE_HMS = "hms";

    private static final MapRendererSettings DEFAULT = new MapRendererSettings(ENGINE_MAPBOX, null);

    @NonNull
    public final String engine;
    @Nullable
    public final String apiKey;

    public MapRendererSettings(@NonNull String engine, @Nullable String apiKey) {
        this.engine = engine;
        this.apiKey = apiKey;
    }

    /** The current choice; the default (Mapbox, no key) when MicroG cannot be asked. */
    @NonNull
    public static MapRendererSettings get(@Nullable Context context) {
        if (context == null) return DEFAULT;
        // The APK this code came from; inside MicroG itself, its own package, which differs from
        // Constants.GMS_PACKAGE_NAME in builds with another application id.
        MapRendererSettings settings = query(context, Constants.GMS_PACKAGE_NAME);
        if (settings == null && !Constants.GMS_PACKAGE_NAME.equals(context.getPackageName())) {
            settings = query(context, context.getPackageName());
        }
        return settings != null ? settings : DEFAULT;
    }

    @Nullable
    private static MapRendererSettings query(Context context, String packageName) {
        Uri uri = Uri.parse("content://" + packageName + AUTHORITY_SUFFIX);
        try (Cursor cursor = context.getContentResolver().query(uri, new String[]{COLUMN_ENGINE, COLUMN_API_KEY}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            String engine = cursor.getString(0);
            String apiKey = cursor.getString(1);
            return new MapRendererSettings(engine != null ? engine : ENGINE_MAPBOX, apiKey != null && !apiKey.isEmpty() ? apiKey : null);
        } catch (Exception e) {
            Log.d(TAG, "Map renderer settings not available from " + packageName, e);
            return null;
        }
    }
}
