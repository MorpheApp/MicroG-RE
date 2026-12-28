/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/morphe-microg/pull/373
 * https://github.com/MorpheApp/morphe-microg/pull/412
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

package org.microg.gms.ui

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * The people behind Morphe: who committed to it and who backs it, both put together by the
 * Morphe API. The same lists Morphe Manager and the patched apps show. The last answer is kept
 * on disk, so the lists show at once, are fetched again only once it has aged, and still show
 * while there is no network. The summaries of what the contributors did are in English, and are
 * swapped for the ones of the app language where the API serves a translation, kept on disk the
 * same way.
 */
object MorphePeople {
    private const val TAG = "MorphePeople"
    private const val PEOPLE_URL = "https://api.morphe.software/v2/people"
    private const val PEOPLE_SUMMARIES_URL = "https://api.morphe.software/v2/people-summaries"
    private const val CACHE_FILE = "morphe_people.json"
    private const val SUMMARIES_CACHE_FILE = "morphe_people_summaries.json"

    private const val GITHUB_HOST = "github.com"
    private const val MORPHE_GITHUB_ORG = "MorpheApp"

    // Keys of the periods in the API, which key the contributor details and their translations
    const val PERIOD_ALL_TIME = "contributors"
    const val PERIOD_6_MONTHS = "contributors_6_months"
    const val PERIOD_3_MONTHS = "contributors_3_months"

    // The lists change a few times a day at most
    private const val FETCH_INTERVAL_MILLIS = 60 * 60 * 1000L
    private const val TIMEOUT_MILLIS = 15_000

    /** Regions where Chinese is written in the Traditional script, for a locale that names no script. */
    private val TRADITIONAL_CHINESE_REGIONS = setOf("TW", "HK", "MO")

    /**
     * The languages the API serves summaries in, named as the folders of the app strings without
     * their 'r'. Kept by hand, as the API answers a missing file with a page rather than an error.
     * A language with more than one file has its default first.
     */
    private val SUMMARY_LOCALES = listOf(
        "af-ZA", "ar-SA", "az-AZ", "be-BY", "bg-BG", "bn-BD", "bs-BA", "ca-ES", "ckb-IR", "cs-CZ",
        "da-DK", "de-DE", "el-GR", "es-ES", "et-EE", "eu-ES", "fa-IR", "fi-FI", "fil-PH", "fr-FR",
        "ga-IE", "gl-ES", "hr-HR", "hu-HU", "in-ID", "is-IS", "it-IT", "iw-IL", "ja-JP", "kk-KZ",
        "kmr-TR", "ko-KR", "ky-KG", "lo-LA", "lt-LT", "lv-LV", "mk-MK", "mn-MN", "mr-IN", "ms-MY",
        "nb-NO", "nl-NL", "pl-PL", "pt-BR", "pt-PT", "ro-RO", "ru-RU", "sk-SK", "sl-SI", "sq-AL",
        "sr-SP", "sr-CS", "sv-SE", "sw-KE", "th-TH", "tr-TR", "uk-UA", "ur-IN", "uz-UZ", "vi-VN",
        "zh-CN", "zh-TW", "zu-ZA"
    )

    private val ISO_INSTANT_REGEX = Regex(
        """^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?(Z|([+-])(\d{2}):?(\d{2}))$"""
    )

    /**
     * @param contributors Everyone who committed, most first.
     * @param contributors6Months Who committed over the last 6 months.
     * @param contributors3Months Who committed over the last 3 months.
     * @param supportersTotal Every backer, including those not listed.
     * @param contributorDetails What each contributor committed, by period key and then by name.
     */
    data class People(
        val contributors: List<Person>,
        val contributors6Months: List<Person>,
        val contributors3Months: List<Person>,
        val supporters: List<Person>,
        val supportersTotal: Int,
        val contributorDetails: Map<String, Map<String, Contribution>> = emptyMap(),
    ) {
        /**
         * The lists with the summaries of [translations], by period and then by name, in place of
         * the English ones they translate. Someone with no translation keeps the English summary.
         */
        fun withSummaries(translations: Map<String, Map<String, List<String>>>): People = copy(
            contributorDetails = contributorDetails.mapValues { (period, byName) ->
                val translated = translations[period].orEmpty()
                byName.mapValues { (name, contribution) ->
                    val summary = translated[name]?.let(::summaryLines)?.takeIf { it.isNotEmpty() }
                        ?: summaryLines(contribution.summary)
                    contribution.copy(summary = summary)
                }
            }
        )
    }

    /**
     * What someone committed in a period.
     *
     * @param summary Lines summing up the work. Empty if there is no summary yet.
     * @param firstMillis UTC epoch millis of the first commit of the period, or null if unknown.
     * @param latestMillis UTC epoch millis of the latest commit of the period, or null if unknown.
     * @param repos Names of the repositories of [MORPHE_GITHUB_ORG] committed to in the period.
     */
    data class Contribution(
        val summary: List<String> = emptyList(),
        val commits: Int = 0,
        val firstMillis: Long? = null,
        val latestMillis: Long? = null,
        val repos: List<String> = emptyList(),
    ) {
        /**
         * GitHub's search for the commits of [login] in the period, newest first: in the
         * repositories committed to, or anywhere in the organization where the API does not say
         * which. The search starts the day before the first commit, so a commit made late in the
         * day in a time zone behind UTC is not left out.
         */
        fun commitSearchUrl(login: String): String {
            val terms = buildList {
                add("author:$login")
                firstMillis?.let { millis ->
                    val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
                        timeInMillis = millis
                        add(Calendar.DAY_OF_MONTH, -1)
                    }
                    add(
                        String.format(
                            Locale.US,
                            "author-date:>=%04d-%02d-%02d",
                            calendar.get(Calendar.YEAR),
                            calendar.get(Calendar.MONTH) + 1,
                            calendar.get(Calendar.DAY_OF_MONTH),
                        )
                    )
                }
                if (repos.isEmpty()) {
                    add("org:$MORPHE_GITHUB_ORG")
                } else {
                    repos.forEach { add("repo:$MORPHE_GITHUB_ORG/$it") }
                }
            }
            val query = URLEncoder.encode(terms.joinToString(" "), Charsets.UTF_8.name())
            return "https://$GITHUB_HOST/search?q=$query&type=commits&s=author-date&o=desc"
        }
    }

    /**
     * @param avatar Null for someone without a picture, who goes by an initial.
     * @param mega Whether a supporter is a Mega Supporter. Always false for a contributor.
     */
    data class Person(val name: String, val url: String, val avatar: String?, val mega: Boolean)

    private class Summaries(
        val locale: String?,
        val lines: Map<String, Map<String, List<String>>>,
    )

    @Volatile
    private var fetched: People? = null

    @Volatile
    private var summaries: Summaries? = null
    private val mutex = Mutex()

    /** What is already known, from memory or the disk cache, without touching the network. */
    suspend fun cached(context: Context, locale: Locale = Locale.getDefault()): People? = withContext(Dispatchers.IO) {
        val summaryLocale = summaryLocale(locale)
        val currentFetched = fetched ?: readCache(context)?.also { fetched = it } ?: return@withContext null
        val currentSummaries = summaries?.takeIf { it.locale == summaryLocale }
            ?: readSummariesCache(context, summaryLocale)?.also { summaries = it }
        currentFetched.withSummaries(currentSummaries?.lines.orEmpty())
    }

    /**
     * Brings the lists up to date when the cached answer has aged.
     *
     * @return The newest lists known, fresh or cached, or null where there are none.
     */
    suspend fun refresh(context: Context, locale: Locale = Locale.getDefault()): People? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val summaryLocale = summaryLocale(locale)
            if (fetched == null) fetched = readCache(context)
            // The language may have changed since, which the cache of the other one is no use for
            if (summaries?.locale != summaryLocale) summaries = readSummariesCache(context, summaryLocale)
            val file = cacheFile(context)
            val aged = System.currentTimeMillis() - file.lastModified() >= FETCH_INTERVAL_MILLIS
            val fetchedNew = if (aged) {
                fetch()?.let { (body, people) ->
                    fetched = people
                    runCatching { file.writeText(body) }.onFailure { Log.w(TAG, "Failed to cache people", it) }
                    true
                } ?: false
            } else {
                false
            }
            // Fetched with the lists, so the two stay in step, or on their own for a new language
            if (fetchedNew || summaries == null) {
                fetchSummaries(context, summaryLocale)
            }
            fetched?.withSummaries(summaries?.lines.orEmpty())
        }
    }

    /**
     * @return The name of the file of summaries in the language of [locale], or null for English,
     *   which the people themselves are summed up in, and for a language with no translation.
     */
    fun summaryLocale(locale: Locale): String? {
        val language = when (locale.language) {
            // Java has given both the current and the obsolete codes of these over the years
            "he" -> "iw"
            "id" -> "in"
            "tl" -> "fil"
            else -> locale.language
        }
        if (language == "en") return null

        val country = locale.country
        val script = locale.script
        if (language == "zh") {
            val traditional = script == "Hant" || (script.isEmpty() && country in TRADITIONAL_CHINESE_REGIONS)
            return if (traditional) "zh-TW" else "zh-CN"
        }
        if (language == "sr") {
            return if (script == "Latn") "sr-CS" else "sr-SP"
        }

        var fallback: String? = null
        for (summaryLocale in SUMMARY_LOCALES) {
            if (!summaryLocale.startsWith("$language-")) continue
            if (summaryLocale.endsWith("-$country")) return summaryLocale
            if (fallback == null) fallback = summaryLocale
        }
        return fallback
    }

    private fun fetch(): Pair<String, People>? {
        val body = fetchText(PEOPLE_URL, "people") ?: return null
        return decode(body)?.let { body to it }
    }

    /**
     * Fetches the summaries in the language of [locale], a name from [summaryLocale]. Nothing is
     * fetched for English, the language they are written in.
     */
    private fun fetchSummaries(context: Context, locale: String?) {
        if (locale == null) {
            summaries = Summaries(null, emptyMap())
            return
        }
        val body = fetchText("$PEOPLE_SUMMARIES_URL/$locale.json", "summaries") ?: return
        val raw = runCatching { JSONObject(body) }
            .onFailure { Log.w(TAG, "Failed to decode summaries for $locale", it) }
            .getOrNull() ?: return
        val lines = decodeSummaries(raw)
        summaries = Summaries(locale, lines)
        val wrapped = JSONObject().put("locale", locale).put("lines", raw).toString()
        runCatching { summariesCacheFile(context).writeText(wrapped) }
            .onFailure { Log.w(TAG, "Failed to cache summaries", it) }
    }

    private fun fetchText(url: String, what: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MILLIS
                readTimeout = TIMEOUT_MILLIS
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) {
                Log.w(TAG, "Failed to fetch $what: ${connection.responseCode}")
                return null
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch $what", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun cacheFile(context: Context) = File(context.cacheDir, CACHE_FILE)

    private fun summariesCacheFile(context: Context) = File(context.cacheDir, SUMMARIES_CACHE_FILE)

    private fun readCache(context: Context): People? {
        val file = cacheFile(context)
        if (!file.isFile) return null
        return runCatching { file.readText() }
            .onFailure { Log.w(TAG, "Failed to read cached people", it) }
            .getOrNull()?.let(::decode)
    }

    /**
     * The cached summaries, if they are in the language of [locale]. English has nothing to read,
     * and stands as it is.
     */
    private fun readSummariesCache(context: Context, locale: String?): Summaries? {
        if (locale == null) return Summaries(null, emptyMap())
        val file = summariesCacheFile(context)
        if (!file.isFile) return null
        val text = runCatching { file.readText() }
            .onFailure { Log.w(TAG, "Failed to read cached summaries", it) }
            .getOrNull() ?: return null
        return try {
            val json = JSONObject(text)
            if (json.optString("locale") != locale) return null
            val lines = decodeSummaries(json.optJSONObject("lines") ?: return null)
            Summaries(locale, lines)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode cached summaries", e)
            null
        }
    }

    private fun decode(body: String): People? = try {
        val json = JSONObject(body)
        People(
            contributors = json.persons("contributors"),
            contributors6Months = json.persons("contributors_6_months"),
            contributors3Months = json.persons("contributors_3_months"),
            supporters = json.persons("supporters"),
            supportersTotal = json.optInt("supporters_total", 0),
            contributorDetails = decodeContributorDetails(json.optJSONObject("contributor_details")),
        )
    } catch (e: Exception) {
        Log.w(TAG, "Failed to decode people", e)
        null
    }

    private fun decodeContributorDetails(details: JSONObject?): Map<String, Map<String, Contribution>> {
        if (details == null) return emptyMap()
        val result = HashMap<String, Map<String, Contribution>>()
        for (period in details.keys()) {
            val logins = details.optJSONObject(period) ?: continue
            val byLogin = HashMap<String, Contribution>()
            for (login in logins.keys()) {
                val json = logins.optJSONObject(login) ?: continue
                byLogin[login] = Contribution(
                    summary = json.stringList("summary"),
                    commits = json.optInt("commits", 0),
                    firstMillis = parseUtcIsoMillis(json.optNullableString("first")),
                    latestMillis = parseUtcIsoMillis(json.optNullableString("latest")),
                    repos = json.stringList("repos"),
                )
            }
            result[period] = byLogin
        }
        return result
    }

    private fun decodeSummaries(json: JSONObject): Map<String, Map<String, List<String>>> {
        val result = HashMap<String, Map<String, List<String>>>()
        for (period in json.keys()) {
            val logins = json.optJSONObject(period) ?: continue
            val byLogin = HashMap<String, List<String>>()
            for (login in logins.keys()) {
                val lines = summaryLines(logins.optJSONArray(login).toStringList())
                if (lines.isNotEmpty()) byLogin[login] = lines
            }
            result[period] = byLogin
        }
        return result
    }

    private fun JSONObject.persons(key: String): List<Person> {
        val array: JSONArray = optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val name = item.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Person(
                name = name,
                url = item.optString("url"),
                avatar = item.optNullableString("avatar"),
                mega = item.optBoolean("mega", false),
            )
        }
    }

    private fun JSONObject.optNullableString(key: String): String? =
        optString(key).takeIf { !isNull(key) && it.isNotBlank() }

    private fun JSONObject.stringList(key: String): List<String> = optJSONArray(key).toStringList()

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index ->
            optString(index).takeIf { !isNull(index) && it.isNotBlank() }
        }
    }

    /** [lines] without the blank ones, and without the space around the others. */
    private fun summaryLines(lines: List<String>): List<String> =
        lines.map(String::trim).filter(String::isNotEmpty)

    private fun parseUtcIsoMillis(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val match = ISO_INSTANT_REGEX.matchEntire(text.trim()) ?: return null
        return try {
            val year = match.groupValues[1].toInt()
            val month = match.groupValues[2].toInt()
            val day = match.groupValues[3].toInt()
            val hour = match.groupValues[4].toInt()
            val minute = match.groupValues[5].toInt()
            val second = match.groupValues[6].toInt()
            val fraction = match.groupValues[7]
            val millisPart = if (fraction.isEmpty()) 0 else fraction.take(3).padEnd(3, '0').toInt()
            val zone = match.groupValues[8]
            val offsetMinutes = if (zone == "Z") {
                0
            } else {
                val sign = if (match.groupValues[9] == "-") -1 else 1
                val offHours = match.groupValues[10].toInt()
                val offMins = match.groupValues[11].toInt()
                if (offHours > 23 || offMins > 59) return null
                sign * (offHours * 60 + offMins)
            }
            val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US).apply {
                gregorianChange = Date(Long.MIN_VALUE)
                isLenient = false
                clear()
                set(year, month - 1, day, hour, minute, second)
                set(Calendar.MILLISECOND, millisPart)
            }
            calendar.timeInMillis - offsetMinutes * 60_000L
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse the date $text", e)
            null
        }
    }
}
