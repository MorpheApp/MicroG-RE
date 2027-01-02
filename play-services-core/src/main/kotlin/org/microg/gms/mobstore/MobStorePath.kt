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

package org.microg.gms.mobstore

import android.net.Uri
import org.microg.gms.common.Constants
import java.io.File

/** The producer and the Binder reader must agree on decoded segments and the real caller's root. */
internal class MobStorePath(filesDir: File, callingPackage: String, val segments: List<String>) {
    val file: File
    val isProfile = segments.take(2) == listOf("managed", "mdisync") &&
            segments.drop(3).take(2) == listOf("profilesync", "public")

    /** If this is "managed", "managed/mdisync" or anything below it. */
    val isProfileParent = segments.zip(listOf("managed", "mdisync")).all { (a, b) -> a == b }

    init {
        require(segments.isNotEmpty())
        val base = filesDir.canonicalFile
        file = (listOf("mobstore", callingPackage) + segments).fold(base) { parent, segment ->
            require(segment.isNotEmpty() && segment != "." && segment != ".." &&
                    '/' !in segment && '\\' !in segment && '\u0000' !in segment)
            File(parent, segment).also {
                require(it.canonicalFile == it)
                // A dangling symlink may canonicalize to itself.
                if (!it.exists() && parent.list()?.contains(segment) == true) {
                    require(it.exists() && it.canonicalFile == it)
                }
            }
        }
    }

    fun uri(): String = Uri.Builder().scheme("android").authority(Constants.GMS_PACKAGE_NAME).apply {
        segments.forEach { appendPath(it) }
    }.build().toString()

    companion object {
        fun resolve(filesDir: File, callingPackage: String, uri: Uri?): MobStorePath {
            require(uri != null && uri.scheme == "android")
            require(uri.authority == Constants.GMS_PACKAGE_NAME || uri.authority == Constants.GOOGLE_GMS_PACKAGE_NAME)
            return MobStorePath(filesDir, callingPackage, uri.pathSegments)
        }
    }
}
