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

package org.microg.gms.maps

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.util.Log
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsContract.Location

/**
 * Read-only answer to "which map renderer, with which key" for the maps code, which runs in
 * the process of whichever app shows a map (see [MapRendererSettings]). The settings provider
 * is only open to this app, so this one hands out just that, to any app.
 *
 * Only the key of the selected renderer is given. It is the key such an app would get anyway
 * once it shows a map, since the renderer uses it from inside that app.
 */
class MapRendererSettingsProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val context = context ?: return null
        val (engine, stadiaKey, hmsKey) = try {
            SettingsContract.getSettings(
                context, Location.getContentUri(context),
                arrayOf(Location.MAP_ENGINE, Location.STADIA_API_KEY, Location.HMS_API_KEY)
            ) { Triple(it.getString(0), it.getString(1), it.getString(2)) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read map renderer settings", e)
            return null
        }
        val selected = engine?.takeIf { it.isNotEmpty() } ?: MapRendererSettings.ENGINE_MAPBOX
        val apiKey = when (selected) {
            MapRendererSettings.ENGINE_STADIA -> stadiaKey
            MapRendererSettings.ENGINE_HMS -> hmsKey
            else -> null
        }
        val columns = projection ?: arrayOf(MapRendererSettings.COLUMN_ENGINE, MapRendererSettings.COLUMN_API_KEY)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    MapRendererSettings.COLUMN_ENGINE -> selected
                    MapRendererSettings.COLUMN_API_KEY -> apiKey
                    else -> null
                }
            })
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    companion object {
        private const val TAG = "MapRendererSettings"
    }
}
