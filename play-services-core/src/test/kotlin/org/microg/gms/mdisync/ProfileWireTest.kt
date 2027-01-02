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

package org.microg.gms.mdisync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.microg.gms.mdisync.proto.MdiSyncProfileInfo

class ProfileWireTest {
    @Test
    fun sixLengthDelimitedPhotoStrings() {
        // Independent wire fixture. Wire also preserves unknown fields, so check the parsed values.
        val bytes = byteArrayOf(10, 0, 18, 18, 10, 1, 65, 18, 1, 66, 26, 1, 67, 34, 1, 68, 42, 1, 69, 50, 1, 70)
        val info = MdiSyncProfileInfo.ADAPTER.decode(bytes)
        assertEquals(0, info.unknownFields.size)
        val uris = info.photoUris!!
        assertEquals(listOf("A", "B", "C", "D", "E", "F"),
            listOf(uris.uri1, uris.uri2, uris.uri3, uris.uri4, uris.uri5, uris.uri6))
        assertArrayEquals(bytes, info.encode())
    }
}
