/*
 * SPDX-FileCopyrightText: 2020, microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.fonts

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.util.Log
// Morphe MicroG changes start
import android.os.SystemClock
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
// Morphe MicroG changes end

class FontsProvider : ContentProvider() {

    // Morphe MicroG changes start
    private data class FontEntry(
        val family: String,
        val weight: Int,
        val width: Float,
        val italic: Int,
        val variationSettings: String?,
        val url: String
    ) {
        // Derived from the URL and also used as the cache file name, so an id stays valid when the process restarts
        val id: Long
            get() = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(url.toByteArray())).long and Long.MAX_VALUE
    }

    private data class FontQuery(
        val family: String,
        val weight: Int,
        val width: Float,
        val italic: Int,
        val bestEffort: Boolean,
        val variable: Boolean
    )

    private val resolvedEntries = ConcurrentHashMap<FontQuery, FontEntry>()
    private val downloadLocks = ConcurrentHashMap<Long, Any>()
    @Volatile
    private var directoryEntries: List<FontEntry>? = null
    private var directoryRetryAt = 0L
    private val directoryLock = Any()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    // Morphe MicroG changes end

    override fun onCreate(): Boolean {
        Log.d(TAG, "onCreate")
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        Log.d(TAG, "call $method $arg $extras")
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        // Morphe MicroG changes start
        Log.d(TAG, "query: $uri ${selectionArgs?.toList()}")
        // Clients that apply their own variation settings ask for a variable font with a second "VF" argument
        val parsed = parseFontQuery(selectionArgs?.firstOrNull().orEmpty(), selectionArgs?.getOrNull(1) == "VF")

        val cursor = MatrixCursor(COLUMNS)
        val entry = parsed?.let { findBestMatch(it) }
        // Download before answering, so that the returned weight and style always describe the file the client opens
        if (entry != null && ensureFontDownloaded(entry)) {
            cursor.addRow(arrayOf<Any?>(entry.id, 0, entry.variationSettings, entry.weight, entry.italic, 0))
            return cursor
        }

        // We could also return an empty cursor here, but some apps have been reported to crash
        // when their expected font is not returned by Google's font provider.
        cursor.addRow(arrayOf<Any?>(FALLBACK_FILE_ID, 0, null, 400, 0, 0))
        return cursor
        // Morphe MicroG changes end
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        Log.d(TAG, "insert: $uri, $values")
        return uri
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        Log.d(TAG, "update: $uri, $values, $selection, $selectionArgs")
        return 0
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        Log.d(TAG, "delete: $uri, $selection, $selectionArgs")
        return 0
    }

    override fun getType(uri: Uri): String {
        Log.d(TAG, "getType: $uri")
        return "font/ttf"
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        Log.d(TAG, "openFile: $uri mode: $mode")
        // Morphe MicroG changes start
        val file = uri.lastPathSegment?.toLongOrNull()?.let { fontFile(it) }?.takeIf { it.isFile }
            ?: resolveSystemFontFallback()
        return ParcelFileDescriptor.open(file, MODE_READ_ONLY)
        // Morphe MicroG changes end
    }

    // Morphe MicroG changes start
    private fun parseFontQuery(raw: String, variable: Boolean): FontQuery? {
        if (raw.isBlank()) return null
        var family = ""
        var weight = 400
        var width = 100f
        var italic = 0
        var bestEffort = true

        if (raw.contains('=')) {
            for (part in raw.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = Uri.decode(part.substring(0, eq)).trim()
                val value = Uri.decode(part.substring(eq + 1)).trim()
                when (key) {
                    "name" -> family = value
                    "weight" -> weight = value.toIntOrNull() ?: 400
                    "width" -> width = value.toFloatOrNull() ?: 100f
                    "italic" -> italic = if (value == "1" || value.equals("true", true) || (value.toFloatOrNull() ?: 0f) > 0f) 1 else 0
                    "besteffort" -> bestEffort = value.equals("true", true) || value == "1"
                }
            }
        } else {
            val colon = raw.indexOf(':')
            if (colon >= 0) {
                family = raw.substring(0, colon).trim()
                val style = raw.substring(colon + 1).trim()
                if (style.endsWith("i", ignoreCase = true) || style.contains("italic", ignoreCase = true)) italic = 1
                val digits = style.filter { it.isDigit() }
                if (digits.isNotEmpty()) weight = digits.toIntOrNull() ?: 400
            } else {
                family = raw.trim()
            }
        }

        if (family.isEmpty()) return null
        return FontQuery(family, weight.coerceIn(100, 1000), width, italic, bestEffort, variable)
    }

    private fun findBestMatch(query: FontQuery): FontEntry? {
        resolvedEntries[query]?.let { return it }
        if (query.variable) resolveVariableFont(query)?.let { return it }

        val target = normalizeFamily(query.family)
        val nearest = getOrLoadDirectory().orEmpty()
            .filter { normalizeFamily(it.family) == target }
            .minByOrNull { entry ->
                val italicPenalty = if (entry.italic == query.italic) 0f else 10_000f
                val widthPenalty = kotlin.math.abs(entry.width - query.width) * 100
                italicPenalty + widthPenalty + kotlin.math.abs(entry.weight - query.weight)
            }
        if (nearest != null && nearest.italic == query.italic && nearest.width == query.width && nearest.weight == query.weight) {
            return nearest
        }

        // The directory does not list every family and weight (Google Sans is missing), but CSS2 only knows exact styles.
        // For weight=400 on families absent from directory.xml (e.g. Google Sans), prefer the variable font so
        // Typeface.create(tf, BOLD) / FontWeight.Bold can interpolate the wght axis instead of staying 400.
        if (nearest == null && query.weight == 400 && query.width == 100f) {
            resolveVariableFont(query)?.let { return it }
        }
        val axes = if (query.width == 100f) ":ital,wght@${query.italic},${query.weight}"
            else ":ital,wdth,wght@${query.italic},${query.width},${query.weight}"
        resolveViaCss2(query, axes)?.let { return it }
        if (!query.bestEffort) return null
        return nearest ?: resolveViaCss2(query, "")
    }

    private fun resolveVariableFont(query: FontQuery): FontEntry? {
        val url = fetchVariableFontUrl(query) ?: return null
        // The default instance of a variable font is not always weight 400
        val variation = if (query.weight != 400) "'wght' ${query.weight}" else null
        val entry = FontEntry(query.family, query.weight, query.width, query.italic, variation, url)
        resolvedEntries[query] = entry
        return entry
    }

    private fun fetchVariableFontUrl(query: FontQuery): String? {
        val url = "https://fonts.google.com/download/list?family=${Uri.encode(query.family)}"
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val raw = response.body?.string() ?: return null
                val jsonStart = raw.indexOf('{')
                if (jsonStart < 0) return null
                val fileRefs = JSONObject(raw.substring(jsonStart))
                    .optJSONObject("manifest")
                    ?.optJSONArray("fileRefs")
                    ?: return null
                for (i in 0 until fileRefs.length()) {
                    val item = fileRefs.optJSONObject(i) ?: continue
                    val name = item.optString("filename")
                    if (!name.contains("VariableFont") || !name.endsWith(".ttf", ignoreCase = true)) continue
                    val isItalicFile = name.contains("-Italic", ignoreCase = true)
                    if (isItalicFile == (query.italic == 1)) {
                        return item.optString("url").takeIf { it.startsWith(FONTS_BASE_URL) }
                    }
                }
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchVariableFontUrl failed for ${query.family}", e)
            null
        }
    }

    private fun resolveViaCss2(query: FontQuery, axes: String): FontEntry? {
        val encodedFamily = Uri.encode(query.family.replace(' ', '+'), "+")
        val url = "https://fonts.googleapis.com/css2?family=$encodedFamily$axes"
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val css = response.body?.string() ?: return null
                val fontUrl = CSS2_URL_REGEX.find(css)?.groupValues?.get(1) ?: return null
                // The returned style can differ from the requested one
                val weight = CSS2_WEIGHT_REGEX.find(css)?.groupValues?.get(1)?.toIntOrNull() ?: 400
                val italic = if (CSS2_ITALIC_REGEX.containsMatchIn(css)) 1 else 0
                if (!query.bestEffort && weight != query.weight) return null
                val entry = FontEntry(query.family, weight, query.width, italic, null, fontUrl)
                resolvedEntries[query] = entry
                entry
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolveViaCss2 failed: $url", e)
            null
        }
    }

    private fun normalizeFamily(name: String): String =
        name.lowercase().replace("+", " ").replace("-", " ").trim()

    private fun getOrLoadDirectory(): List<FontEntry>? {
        directoryEntries?.let { return it }
        synchronized(directoryLock) {
            directoryEntries?.let { return it }
            // Queries wait for each other here, so do not let every one of them repeat a failed download
            if (SystemClock.elapsedRealtime() < directoryRetryAt) return null
            val cacheDir = ensureCacheDir() ?: return null
            val xmlFile = File(cacheDir, DIRECTORY_CACHE_FILE)
            val fresh = xmlFile.isFile && (System.currentTimeMillis() - xmlFile.lastModified()) < DIRECTORY_TTL_MS
            if (!fresh) {
                downloadToFile(DIRECTORY_URL, xmlFile)
            }
            if (xmlFile.isFile) {
                try {
                    val parsed = parseDirectoryXml(xmlFile)
                    if (parsed.isNotEmpty()) {
                        directoryEntries = parsed
                        return parsed
                    }
                    Log.w(TAG, "No fonts found in $DIRECTORY_URL")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse $DIRECTORY_URL", e)
                }
                xmlFile.delete()
            }
            directoryRetryAt = SystemClock.elapsedRealtime() + DIRECTORY_RETRY_MS
            return null
        }
    }

    private fun parseDirectoryXml(file: File): List<FontEntry> {
        val result = ArrayList<FontEntry>(8192)
        val parser = Xml.newPullParser()
        file.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var currentFamily = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "family" -> currentFamily = parser.getAttributeValue(null, "name").orEmpty()
                        "font" -> {
                            val weight = parser.getAttributeValue(null, "weight")?.toIntOrNull() ?: 400
                            val width = parser.getAttributeValue(null, "width")?.toFloatOrNull() ?: 100f
                            val italic = if ((parser.getAttributeValue(null, "italic")?.toFloatOrNull() ?: 0f) > 0f) 1 else 0
                            // Listed without a scheme: //fonts.gstatic.com/s/a/<sha256>.ttf
                            val url = "https:${parser.getAttributeValue(null, "url").orEmpty()}"
                            if (currentFamily.isNotEmpty() && url.startsWith(FONTS_BASE_URL)) {
                                result.add(FontEntry(currentFamily, weight, width, italic, null, url))
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun fontFile(id: Long): File? = ensureCacheDir()?.let { File(it, "$id.ttf") }

    private fun ensureFontDownloaded(entry: FontEntry): Boolean {
        val target = fontFile(entry.id) ?: return false
        // The same font is often requested several times at once
        synchronized(downloadLocks.getOrPut(entry.id) { Any() }) {
            if (target.isFile && target.length() > 0L) {
                target.setLastModified(System.currentTimeMillis())
                return true
            }
            if (!downloadToFile(entry.url, target)) return false
        }
        target.parentFile?.let { trimCacheIfNeeded(it) }
        return true
    }

    private fun downloadToFile(url: String, dest: File): Boolean {
        val temp = File(dest.parentFile, "${dest.name}.tmp")
        return try {
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "downloadToFile failed: $url returned ${response.code}")
                    return false
                }
                val body = response.body ?: return false
                FileOutputStream(temp).use { out ->
                    body.byteStream().use { it.copyTo(out) }
                    out.fd.sync()
                }
                temp.renameTo(dest)
            }
        } catch (e: Exception) {
            Log.w(TAG, "downloadToFile failed: $url", e)
            temp.delete()
            false
        }
    }

    private fun ensureCacheDir(): File? {
        val ctx = context ?: return null
        val dir = File(ctx.cacheDir, "fonts")
        if (!dir.exists() && !dir.mkdirs()) return null
        return dir
    }

    private fun trimCacheIfNeeded(cacheDir: File) {
        val files = cacheDir.listFiles()?.filter { it.isFile && it.name != DIRECTORY_CACHE_FILE } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= MAX_CACHE_BYTES) break
            val len = file.length()
            if (file.delete()) total -= len
        }
    }

    private fun resolveSystemFontFallback(): File {
        val candidates = listOf(
            "/system/fonts/GoogleSansText-Regular.ttf",
            "/system/fonts/GoogleSans-Regular.ttf",
            "/system/fonts/Roboto-Regular.ttf"
        )
        for (path in candidates) {
            val file = File(path)
            if (file.isFile) return file
        }
        return File("/system/fonts/Roboto-Regular.ttf")
    }
    // Morphe MicroG changes end

    companion object {
        private const val TAG = "FontsProvider"
        // Morphe MicroG changes start
        private const val DIRECTORY_URL = "https://fonts.gstatic.com/s/a/directory.xml"
        private const val FONTS_BASE_URL = "https://fonts.gstatic.com/s/"
        private const val DIRECTORY_CACHE_FILE = "directory.xml"
        private const val DIRECTORY_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val DIRECTORY_RETRY_MS = 5L * 60L * 1000L
        private const val FALLBACK_FILE_ID = -1L
        private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
        private val CSS2_URL_REGEX = Regex("""src:\s*url\((https://fonts\.gstatic\.com/[^)]+\.(?:ttf|otf|ttc))\)""")
        private val CSS2_WEIGHT_REGEX = Regex("""font-weight:\s*(\d+)""")
        private val CSS2_ITALIC_REGEX = Regex("""font-style:\s*italic""")
        // Morphe MicroG changes end
        private val COLUMNS = arrayOf(
            "file_id",
            "font_ttc_index",
            "font_variation_settings",
            "font_weight",
            "font_italic",
            "result_code"
        )
    }
}
