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
// RE changes start
import android.util.Xml
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
// RE changes end

class FontsProvider : ContentProvider() {

    // RE changes start
    private data class FontEntry(
        val id: Long,
        val family: String,
        val weight: Int,
        val italic: Int,
        val ttcIndex: Int,
        val variationSettings: String?,
        val fileName: String,
        val hash: String?
    )

    private data class FontQuery(
        val family: String,
        val weight: Int,
        val italic: Int,
        val bestEffort: Boolean
    )

    private val entriesById = ConcurrentHashMap<Long, FontEntry>()
    private val css2Entries = ConcurrentHashMap<String, FontEntry>()
    private val variableFontUrls = ConcurrentHashMap<String, String>()
    private val nextCss2Id = java.util.concurrent.atomic.AtomicLong(1_000_000L)
    @Volatile
    private var directoryEntries: List<FontEntry>? = null
    private val directoryLock = Any()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
    // RE changes end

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
        // RE changes start
        val rawQuery = selectionArgs?.firstOrNull().orEmpty()
        val parsed = parseFontQuery(rawQuery)

        val cursor = MatrixCursor(COLUMNS)
        val entry = parsed?.let { findBestMatch(it) }
        if (entry != null) {
            entriesById[entry.id] = entry
            cursor.addRow(
                arrayOf(
                    entry.id,
                    entry.ttcIndex,
                    entry.variationSettings,
                    entry.weight,
                    entry.italic,
                    0
                )
            )
            return cursor
        }

        // System / local fallback so callers never crash when offline or querying unindexed fonts
        val fallbackWeight = parsed?.weight ?: 400
        val fallbackItalic = parsed?.italic ?: 0
        val fallbackId = -((fallbackWeight.toLong() shl 1) or fallbackItalic.toLong() or 0x1000L)
        cursor.addRow(arrayOf(fallbackId, 0, null, fallbackWeight, fallbackItalic, 0))
        return cursor
        // RE changes end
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
    ): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String = "font/ttf"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        // RE changes start
        val id = uri.lastPathSegment?.toLongOrNull()
        val entry = id?.let { entriesById[it] }
        if (entry != null) {
            val cached = ensureFontDownloaded(entry)
            if (cached != null && cached.isFile) {
                return ParcelFileDescriptor.open(cached, MODE_READ_ONLY)
            }
        }
        val fallback = resolveSystemFontFallback(id)
        return ParcelFileDescriptor.open(fallback, MODE_READ_ONLY)
        // RE changes end
    }

    // RE changes start
    private fun parseFontQuery(raw: String): FontQuery? {
        if (raw.isBlank()) return null
        var family = ""
        var weight = 400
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
                    "italic" -> italic = if (value == "1" || value.equals("true", true) || (value.toFloatOrNull() ?: 0f) > 0f) 1 else 0
                    "besteffort" -> bestEffort = value.equals("true", true) || value == "1"
                }
            }
        } else {
            val colon = raw.indexOf(':')
            if (colon >= 0) {
                family = raw.substring(0, colon).trim()
                val style = raw.substring(colon + 1).trim()
                if (style.contains('i', ignoreCase = true)) italic = 1
                val digits = style.filter { it.isDigit() }
                if (digits.isNotEmpty()) weight = digits.toIntOrNull() ?: 400
            } else {
                family = raw.trim()
            }
        }

        if (family.isEmpty()) return null
        return FontQuery(family, weight.coerceIn(100, 1000), italic, bestEffort)
    }

    private fun findBestMatch(query: FontQuery): FontEntry? {
        val entries = getOrLoadDirectory().orEmpty()
        val target = normalizeFamily(query.family)
        val candidates = entries.filter { normalizeFamily(it.family) == target }
            .ifEmpty {
                if (!query.bestEffort) emptyList()
                else entries.filter { normalizeFamily(it.family).startsWith(target) }
            }
        val fromDirectory = candidates.minByOrNull { entry ->
            val italicPenalty = if (entry.italic == query.italic) 0 else 10_000
            val weightDiff = kotlin.math.abs(entry.weight - query.weight)
            italicPenalty + weightDiff
        }
        if (fromDirectory != null) return fromDirectory
        return resolveVariableFont(query) ?: resolveViaCss2(query)
    }

    private fun resolveVariableFont(query: FontQuery): FontEntry? {
        val cacheKey = "var:${normalizeFamily(query.family)}:${query.weight}:${query.italic}"
        css2Entries[cacheKey]?.let { return it }
        val urlKey = "${normalizeFamily(query.family)}:${query.italic}"
        val ttfUrl = variableFontUrls[urlKey] ?: fetchVariableFontUrl(query)?.also {
            variableFontUrls[urlKey] = it
        } ?: return null
        val entry = FontEntry(
            id = nextCss2Id.getAndIncrement(),
            family = query.family,
            weight = query.weight,
            italic = query.italic,
            ttcIndex = 0,
            variationSettings = if (query.weight != 400) "'wght' ${query.weight}" else null,
            fileName = ttfUrl,
            hash = null
        )
        css2Entries[cacheKey] = entry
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
                var bestUrl: String? = null
                for (i in 0 until fileRefs.length()) {
                    val item = fileRefs.optJSONObject(i) ?: continue
                    val name = item.optString("filename")
                    if (!name.contains("VariableFont") || !name.endsWith(".ttf", ignoreCase = true)) continue
                    val isItalicFile = name.contains("-Italic", ignoreCase = true)
                    if (isItalicFile == (query.italic == 1)) {
                        return item.optString("url").takeIf { it.isNotEmpty() }
                    }
                    if (bestUrl == null && query.italic == 0 && !isItalicFile) {
                        bestUrl = item.optString("url").takeIf { it.isNotEmpty() }
                    }
                }
                bestUrl
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchVariableFontUrl failed for ${query.family}", e)
            null
        }
    }

    private fun resolveViaCss2(query: FontQuery): FontEntry? {
        val key = "${normalizeFamily(query.family)}:${query.weight}:${query.italic}"
        css2Entries[key]?.let { return it }
        val encodedFamily = Uri.encode(query.family.replace(' ', '+'), "+")
        val url = "https://fonts.googleapis.com/css2?family=$encodedFamily:ital,wght@${query.italic},${query.weight}"
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val css = response.body?.string() ?: return null
                val match = CSS2_URL_REGEX.find(css) ?: return null
                val ttfUrl = match.groupValues[1]
                val entry = FontEntry(
                    id = nextCss2Id.getAndIncrement(),
                    family = query.family,
                    weight = query.weight,
                    italic = query.italic,
                    ttcIndex = 0,
                    variationSettings = null,
                    fileName = ttfUrl,
                    hash = null
                )
                css2Entries[key] = entry
                entry
            }
        } catch (e: Exception) {
            Log.w(TAG, "resolveViaCss2 failed for $key", e)
            null
        }
    }

    private fun normalizeFamily(name: String): String =
        name.lowercase().replace("+", " ").replace("-", " ").trim()

    private fun getOrLoadDirectory(): List<FontEntry>? {
        directoryEntries?.let { return it }
        synchronized(directoryLock) {
            directoryEntries?.let { return it }
            val cacheDir = ensureCacheDir() ?: return null
            val xmlFile = File(cacheDir, DIRECTORY_CACHE_FILE)
            val fresh = xmlFile.isFile && (System.currentTimeMillis() - xmlFile.lastModified()) < DIRECTORY_TTL_MS
            if (!fresh) {
                downloadToFile(DIRECTORY_URL, xmlFile)
            }
            if (!xmlFile.isFile) return null
            val parsed = runCatching { parseDirectoryXml(xmlFile) }.getOrNull()
            if (!parsed.isNullOrEmpty()) {
                directoryEntries = parsed
            }
            return parsed
        }
    }

    private fun parseDirectoryXml(file: File): List<FontEntry> {
        val result = ArrayList<FontEntry>(512)
        val parser = Xml.newPullParser()
        file.inputStream().use { input ->
            parser.setInput(input, "UTF-8")
            var currentFamily = ""
            var nextId = 1L
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "family" -> currentFamily = parser.getAttributeValue(null, "name").orEmpty()
                        "font" -> {
                            val weight = parser.getAttributeValue(null, "weight")?.toIntOrNull() ?: 400
                            val style = parser.getAttributeValue(null, "style")
                            val italic = if (style.equals("italic", true)) 1 else 0
                            val ttcIndex = parser.getAttributeValue(null, "ttcIndex")?.toIntOrNull() ?: 0
                            val variation = parser.getAttributeValue(null, "variationSettings")
                            val fileName = parser.getAttributeValue(null, "file")
                                ?: parser.getAttributeValue(null, "name")
                            val hash = parser.getAttributeValue(null, "hash")
                            if (currentFamily.isNotEmpty() && !fileName.isNullOrEmpty()) {
                                result.add(
                                    FontEntry(
                                        id = nextId++,
                                        family = currentFamily,
                                        weight = weight,
                                        italic = italic,
                                        ttcIndex = ttcIndex,
                                        variationSettings = variation,
                                        fileName = fileName,
                                        hash = hash
                                    )
                                )
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun ensureFontDownloaded(entry: FontEntry): File? {
        val cacheDir = ensureCacheDir() ?: return null
        val safeName = entry.fileName.replace('/', '_')
        val target = File(cacheDir, safeName)
        if (target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        val url = if (entry.fileName.startsWith("http")) entry.fileName else "$FONTS_BASE_URL${entry.fileName}"
        if (!downloadToFile(url, target, entry.hash)) {
            return null
        }
        trimCacheIfNeeded(cacheDir)
        return target
    }

    private fun downloadToFile(url: String, dest: File, expectedSha256: String? = null): Boolean {
        val temp = File(dest.parentFile, "${dest.name}.tmp")
        return try {
            val request = Request.Builder().url(url).build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val digest = if (!expectedSha256.isNullOrEmpty()) MessageDigest.getInstance("SHA-256") else null
                FileOutputStream(temp).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            digest?.update(buffer, 0, read)
                        }
                    }
                    out.fd.sync()
                }
                if (digest != null) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        temp.delete()
                        return false
                    }
                }
                if (dest.exists()) dest.delete()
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
        val dir = File(ctx.filesDir, "fonts_cache")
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

    private fun resolveSystemFontFallback(id: Long?): File {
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
    // RE changes end

    companion object {
        private const val TAG = "FontsProvider"
        // RE changes start
        private const val DIRECTORY_URL = "https://fonts.gstatic.com/s/a/directory.xml"
        private const val FONTS_BASE_URL = "https://fonts.gstatic.com/s/"
        private const val DIRECTORY_CACHE_FILE = "directory.xml"
        private const val DIRECTORY_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        private const val MAX_CACHE_BYTES = 64L * 1024L * 1024L
        private val CSS2_URL_REGEX = Regex("""src:\s*url\((https://fonts\.gstatic\.com/[^)]+\.(?:ttf|otf|ttc))\)""")
        // RE changes end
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
