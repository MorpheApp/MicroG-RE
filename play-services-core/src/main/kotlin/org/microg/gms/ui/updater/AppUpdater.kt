/*
 * Copyright (C) 2026 Morphe.
 * https://github.com/MorpheApp/MicroG-RE/pull/230
 * https://github.com/MorpheApp/MicroG-RE/pull/373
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

package org.microg.gms.ui.updater

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.text.method.LinkMovementMethod
import android.util.Log
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.text.HtmlCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.BuildConfig
import com.google.android.gms.R
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.microg.gms.common.PackageUtils
import org.microg.gms.settings.GmsFileProvider
import org.microg.gms.settings.SettingsContract
import org.microg.gms.settings.SettingsContract.App
import org.microg.gms.settings.SettingsContract.Updater
import org.microg.gms.ui.MainSettingsActivity
import org.microg.gms.ui.updater.AppUpdater.UPDATE_COOLDOWN_MS
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/**
 * In-app updater for MicroG RE.
 *
 * Checks GitHub for the latest release, prompts the user on launch (or via a notification
 * when running in the background), and can download and install the new APK through the
 * system package installer.
 */
object AppUpdater {

    /** Intent extra used by the update notification to force the update prompt. */
    const val EXTRA_CHECK_UPDATE = "extra_check_update"

    /**
     * Latest release of a branch, written by the release workflow: stable releases on main,
     * pre-releases on dev. A raw file is used instead of the GitHub API, which has a low rate
     * limit for requests without a login.
     */
    private const val RELEASE_JSON_URL = "https://raw.githubusercontent.com/MorpheApp/MicroG-RE/%s/app-release.json"
    private const val STABLE_BRANCH = "main"
    private const val PRERELEASE_BRANCH = "dev"

    private var pendingAction: ((Activity) -> Unit)? = null
    private var isLifecycleRegistered = false
    private var isAbiWarningShowing = false
    private var isUpdateDialogShowing = false
    private var isDownloadInProgress = false

    private const val NOTIFICATION_CHANNEL = "updates"
    private const val NOTIFICATION_ID = 0x5555
    private const val REQUEST_NOTIFICATION_PERMISSION = 0x5556
    private const val MAX_NOTES_LENGTH = 8000
    private const val DOWNLOAD_DIR = "updater"
    private const val DOWNLOAD_FILE = "microg-re-update.apk"
    private const val USER_AGENT = "MicroG-RE-Updater"
    private const val WEBSITE_DOWNLOAD_URL = "https://morphe.software/microg"
    private const val TIMEOUT_MS = 15000
    private const val TAG = "AppUpdater"

    /** Automatic checks run at most once every [UPDATE_COOLDOWN_MS]; manual checks always run. */
    private const val UPDATE_COOLDOWN_MS = 24 * 60 * 60 * 1000L

    class UpdateInfo {
        var version: String = ""
        var releaseNotes: String? = null
        var assetName: String = ""
        var assetUrl: String = ""
        var assetSize: Long = 0
        var prerelease: Boolean = false
    }

    // -----------------------------------------------------------------------------------

    /**
     * Detects at runtime whether the installed variant is the no-icon build.
     * Checks if the app's launcher activity can be resolved - if not, the no-icon variant is installed.
     */
    internal fun isNoIconVariantInstalled(context: Context): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        intent.package = context.packageName
        return pm.queryIntentActivities(intent, 0).isEmpty()
    }
    // Public API (Java-friendly)
    // -----------------------------------------------------------------------------------

    /** Called when the settings activity launches. Checks for updates and prompts if needed. */
    @JvmStatic
    fun checkOnLaunch(activity: Activity) {
        if (maybeWarnWrongAbiVariant(activity)) return
        val intent = activity.intent
        val force = intent?.getBooleanExtra(EXTRA_CHECK_UPDATE, false) == true
        intent?.removeExtra(EXTRA_CHECK_UPDATE)
        if (force) {
            check(activity, force = true)
            return
        }
        if (System.currentTimeMillis() - readUpdater(activity, Updater.LAST_CHECK, default = 0L) { it.getLong(0) } < UPDATE_COOLDOWN_MS) {
            return
        }
        check(activity, force = false)
    }

    /** Manual "Check for updates" action: always runs and reports the result. */
    @JvmStatic
    fun checkManually(activity: Activity) {
        check(activity, force = true, manual = true)
    }

    /** Downloads [update] and hands the APK to the system installer. */
    @JvmStatic
    fun runUpdateFlow(activity: Activity, update: UpdateInfo?) {
        val url = update?.assetUrl?.takeIf { it.isNotEmpty() } ?: run {
            showErrorDialog(activity, activity.getString(R.string.update_download_failed))
            return
        }
        if (!ensureInstallPermission(activity) { runUpdateFlow(it, update) }) return
        // No notification prompt here: settings already asks on launch, and a dialog opened
        // now would collide with the download sheet.

        isDownloadInProgress = true
        var isCancelled = false
        var activeConnection: HttpURLConnection? = null

        val dialog = DownloadProgressDialog(
            activity,
            R.string.update_downloading_title,
            "MicroG RE v${update.version}",
            update.assetSize
        ) {
            isCancelled = true
            isDownloadInProgress = false
            disconnectInBackground(activeConnection)
        }
        dialog.show()

        Thread {
            val file = downloadUrlCancellable(
                url,
                File(activity.cacheDir, "$DOWNLOAD_DIR/$DOWNLOAD_FILE"),
                { isCancelled },
                { conn -> activeConnection = conn },
                dialog::onProgress
            )
            runOnUiThread {
                dialog.dismiss()
                isDownloadInProgress = false
                if (isCancelled) return@runOnUiThread
                if (file == null) {
                    Log.e(TAG, "Update download failed: $url")
                    showErrorDialog(activity, activity.getString(R.string.update_download_failed))
                } else {
                    Log.i(TAG, "Update downloaded: ${file.length()} bytes -> ${file.absolutePath}")
                    val ctx = if (activity.isDestroyed || activity.isFinishing) activity.applicationContext else activity
                    launchInstaller(ctx, file)
                }
            }
        }.start()
    }

    /** Downloads the 'noicon' build variant and prompts the user to update the app. */
    @JvmStatic
    fun downloadAndInstallNoIconVariant(activity: Activity) {
        if (!ensureInstallPermission(activity) { downloadAndInstallNoIconVariant(it) }) return
        // No notification prompt here: settings already asks on launch, and a dialog opened
        // now would collide with the download sheet.

        isDownloadInProgress = true
        var isCancelled = false
        var activeConnection: HttpURLConnection? = null

        val dialog = DownloadProgressDialog(activity, R.string.hide_launcher_icon_updating_title, null, 0L) {
            isCancelled = true
            isDownloadInProgress = false
            disconnectInBackground(activeConnection)
        }
        dialog.show()

        Thread {
            val candidateUrls = mutableListOf<String>()

            // 1. Release assets from the latest release file
            val update = fetchLatestUpdate(
                noiconVariant = true,
                includePrerelease = includePrerelease(activity),
                strictVariantMatch = true
            )
            if (isCancelled) {
                isDownloadInProgress = false
                return@Thread
            }

            if (update?.assetUrl?.isNotEmpty() == true && update.assetName.lowercase().contains("noicon")) {
                candidateUrls.add(update.assetUrl)
            }

            // 2. Direct GitHub release asset URL fallback
            val cleanVersion = BuildConfig.VERSION_NAME.trim().removePrefix("v").removePrefix("V")
            val tag = "v$cleanVersion"
            val isArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
            val assetFileName = if (isArm64) "microg-$cleanVersion-noicon-arm64-v8a.apk" else "microg-$cleanVersion-noicon.apk"

            val directUrlTag = "https://github.com/MorpheApp/MicroG-RE/releases/download/$tag/$assetFileName"
            val directUrlLatest = "https://github.com/MorpheApp/MicroG-RE/releases/latest/download/$assetFileName"

            if (!candidateUrls.contains(directUrlTag)) candidateUrls.add(directUrlTag)
            if (!candidateUrls.contains(directUrlLatest)) candidateUrls.add(directUrlLatest)

            val targetFile = File(activity.cacheDir, "$DOWNLOAD_DIR/microg-re-noicon-update.apk")
            var downloadedFile: File? = null

            for (url in candidateUrls) {
                if (isCancelled) break
                Log.i(TAG, "Attempting to download no-icon variant from: $url")
                val file = downloadUrlCancellable(
                    url, targetFile, { isCancelled }, { conn -> activeConnection = conn }, dialog::onProgress
                )
                if (file != null && file.length() > 0L) {
                    downloadedFile = file
                    break
                }
            }

            runOnUiThread {
                dialog.dismiss()
                isDownloadInProgress = false
                if (isCancelled) return@runOnUiThread
                if (downloadedFile == null) {
                    Log.e(TAG, "No-icon variant download failed for all candidate URLs")
                    showErrorDialog(activity, activity.getString(R.string.update_download_failed))
                } else {
                    Log.i(TAG, "No-icon variant downloaded: ${downloadedFile.length()} bytes -> ${downloadedFile.absolutePath}")
                    val ctx = if (activity.isDestroyed || activity.isFinishing) activity.applicationContext else activity
                    launchInstaller(ctx, downloadedFile)
                }
            }
        }.start()
    }

    /** Posts a notification that an update is available (used by the background worker). */
    @JvmStatic
    fun postUpdateNotification(context: Context, update: UpdateInfo) {
        // On Android 13+ a background receiver cannot prompt for POST_NOTIFICATIONS; if it
        // is missing the notification would be silently dropped, so skip posting entirely.
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureNotificationChannel(context)
        val pending = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainSettingsActivity::class.java)
                .putExtra(EXTRA_CHECK_UPDATE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(context.getString(R.string.update_notification_title))
            .setContentText(context.getString(R.string.update_notification_text, update.version))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
        ContextCompat.getSystemService(context, NotificationManager::class.java)?.notify(NOTIFICATION_ID, builder.build())
    }

    /** Dismisses the "update available" notification (e.g. when the user ignores the update). */
    @JvmStatic
    fun dismissUpdateNotification(context: Context) {
        ContextCompat.getSystemService(context, NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    /** True when [update] is newer than the installed version. */
    @JvmStatic
    fun isNewerThanInstalled(update: UpdateInfo): Boolean = isNewerThanInstalled(update.version)

    @JvmStatic
    fun isNewerThanInstalled(version: String): Boolean {
        return compareVersions(version, BuildConfig.VERSION_NAME) > 0
    }

    /**
     * Keeps what a check of the [includePrerelease] channel came back with: the latest release,
     * or nothing after a failed check. The About page shows it as soon as it opens, the way
     * Morphe shows the last check it ran, and only then checks again.
     */
    @JvmStatic
    fun rememberLatest(context: Context, update: UpdateInfo?, includePrerelease: Boolean) {
        writeUpdater(context) {
            put(Updater.LATEST_SEEN, update?.version)
            put(Updater.LATEST_SEEN_PRERELEASE, includePrerelease)
        }
    }

    /** The latest release the last check of the chosen channel found, or null before one or after a failed one. */
    @JvmStatic
    fun lastSeenLatest(context: Context): String? {
        val (version, prerelease) = readUpdater(context, Updater.LATEST_SEEN, Updater.LATEST_SEEN_PRERELEASE, default = null to false) {
            it.getString(0) to (it.getInt(1) != 0)
        }
        return version.takeIf { prerelease == includePrerelease(context) }
    }

    // -----------------------------------------------------------------------------------
    // Core logic
    // -----------------------------------------------------------------------------------

    private fun check(activity: Activity, force: Boolean, manual: Boolean = false) {
        if (!force) {
            writeUpdater(activity) { put(Updater.LAST_CHECK, System.currentTimeMillis()) }
        }
        Thread {
            val update = fetchLatestUpdate(
                isNoIconVariantInstalled(activity),
                includePrerelease(activity)
            )
            rememberLatest(activity, update, includePrerelease(activity))
            runOnUiThread {
                if (update == null) {
                    if (manual) toast(activity, R.string.update_check_failed)
                    return@runOnUiThread
                }
                if (!isNewerThanInstalled(update)) {
                    if (manual) showUpToDateDialog(activity, update)
                    return@runOnUiThread
                }
                if (!force) {
                    val ignored = ignoredVersion(activity)
                    if (ignored != null && compareVersions(update.version, ignored) <= 0) {
                        return@runOnUiThread
                    }
                }
                showUpdateDialog(activity, update)
            }
        }.start()
    }

    @SuppressLint("InflateParams")
    private fun showUpdateDialog(activity: Activity, update: UpdateInfo) {
        if (isUpdateDialogShowing || isDownloadInProgress || isAbiWarningShowing) return
        isUpdateDialogShowing = true
        val sheet = BottomSheetDialog(activity)
        val view = activity.layoutInflater.inflate(R.layout.dialog_update, null)
        org.microg.tools.ui.AbstractAboutFragment.applyLogoTile(view.findViewById(R.id.update_logo))
        sheet.setContentView(view)
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.setOnDismissListener { isUpdateDialogShowing = false }
        dismissWithActivity(activity, sheet)

        var current = update
        val badge = view.findViewById<android.widget.TextView>(R.id.update_prerelease_badge)
        val versionFrom = view.findViewById<android.widget.TextView>(R.id.update_version_from)
        val versionTo = view.findViewById<android.widget.TextView>(R.id.update_version_to)
        val sizeView = view.findViewById<android.widget.TextView>(R.id.update_size)
        val sizeDivider = view.findViewById<android.view.View>(R.id.update_size_divider)
        val notesView = view.findViewById<android.widget.TextView>(R.id.update_notes)
        val notesHeader = view.findViewById<android.view.View>(R.id.update_notes_header)
        val notesCard = view.findViewById<android.view.View>(R.id.update_notes_card)

        fun refreshDialog(u: UpdateInfo) {
            badge.visibility = if (u.prerelease) android.view.View.VISIBLE else android.view.View.GONE
            versionFrom.text = activity.getString(R.string.update_version_tag, BuildConfig.VERSION_NAME)
            versionTo.text = activity.getString(R.string.update_version_tag, u.version)
            val hasSize = u.assetSize > 0
            sizeView.visibility = if (hasSize) android.view.View.VISIBLE else android.view.View.GONE
            sizeDivider.visibility = sizeView.visibility
            if (hasSize) {
                sizeView.text = activity.getString(
                    R.string.update_download_size,
                    android.text.format.Formatter.formatShortFileSize(activity, u.assetSize)
                )
            }
            val notes = u.releaseNotes?.let { renderReleaseNotes(it) }?.takeIf { it.isNotBlank() }
            val hasNotes = notes != null
            notesHeader.visibility = if (hasNotes) android.view.View.VISIBLE else android.view.View.GONE
            notesCard.visibility = notesHeader.visibility
            if (notes != null) {
                notesView.text = HtmlCompat.fromHtml(notes, HtmlCompat.FROM_HTML_MODE_COMPACT).trimEnd()
                notesView.movementMethod = LinkMovementMethod.getInstance()
            }
        }
        refreshDialog(current)

        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.update_action_update)
            .setOnClickListener {
                sheet.dismiss()
                runUpdateFlow(activity, current)
            }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.update_action_ignore)
            .setOnClickListener {
                writeUpdater(activity) { put(Updater.IGNORED_VERSION, current.version) }
                dismissUpdateNotification(activity)
                sheet.dismiss()
            }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.update_action_cancel)
            .setOnClickListener { sheet.dismiss() }

        // A dev build is always on the dev channel (forced by the version-name match) and
        // cannot be toggled off without a clean install, so only show the switch on stable
        // builds where opting in or out is meaningful.
        if (isDevBuild()) {
            view.findViewById<android.view.View>(R.id.update_prerelease_row)
                .visibility = android.view.View.GONE
        }
        val switch = view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.update_prerelease_switch)
        switch.isChecked = includePrerelease(activity)
        bindPrereleaseRow(view, R.id.update_prerelease_row, switch) { checked ->
            setPrereleasePref(activity, checked)
            Thread {
                val candidate = fetchLatestUpdate(
                    isNoIconVariantInstalled(activity),
                    checked
                )
                runOnUiThread {
                    if (candidate == null || !isNewerThanInstalled(candidate)) {
                        // Nothing newer on the newly selected channel. If the user turned the
                        // toggle off, the pre-release offer no longer applies: dismiss it.
                        if (!checked) sheet.dismiss()
                        return@runOnUiThread
                    }
                    current = candidate
                    refreshDialog(current)
                }
            }.start()
        }
        sheet.show()
    }

    /**
     * Renders GitHub-style Markdown release notes into HTML for the dialog via a real
     * CommonMark parser, turning headings, lists, code blocks, emphasis and links into
     * clickable [android.text.style.URLSpan]s through [HtmlCompat]. Instead of the old
     * hand-rolled regex "sanitizer" that mangled bullets and code blocks.
     */
    private fun renderReleaseNotes(raw: String): String {
        var s = raw.trim()
        if (s.length > MAX_NOTES_LENGTH) s = s.take(MAX_NOTES_LENGTH) + "\n\u2026"
        // Escape HTML first so raw markup in the notes is never interpreted.
        s = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val parser = org.commonmark.parser.Parser.builder().build()
        val renderer = org.commonmark.renderer.html.HtmlRenderer.builder().build()
        var html = renderer.render(parser.parse(s))
        // Bare URLs (not inside Markdown links) aren't auto-linked by plain CommonMark,
        // so wrap the remaining ones that aren't already a link's href.
        // GitHub links get short labels ("#371", "7.4.0...7.4.1") like on github.com, so the
        // generated release notes are not dominated by long wrapped URLs.
        html = html.replace(
            Regex("""(?<!["=])(https?://[^\s<>"]+)""", RegexOption.IGNORE_CASE)
        ) { match ->
            val url = match.groupValues[1]
            """<a href="$url">${shortGithubLabel(url)}</a>"""
        }
        // Headings render as emphasized body text instead of oversized h1/h2 blocks.
        html = html.replace(Regex("""<h[1-6][^>]*>""", RegexOption.IGNORE_CASE), "<p><b>")
            .replace(Regex("""</h[1-6]>""", RegexOption.IGNORE_CASE), "</b></p>")
        // Render inline code and code blocks in monospace (Html maps <font face> to a span).
        html = html.replace(
            Regex("""<code[^>]*>""", RegexOption.IGNORE_CASE),
            """<font face="monospace">"""
        ).replace("</code>", "</font>")
        // Android's HTML only draws list bullets in the margin right next to the text with
        // no gap, so turn <li> into explicit "• " text with a line break instead.
        html = html.replace("<li>", "\u2022 ")
            .replace("</li>", "<br>")
            .replace("<ul>", "")
            .replace("</ul>", "")
            .replace("<ol>", "")
            .replace("</ol>", "")
        return html
    }

    private val githubRefLink = Regex("""^https?://github\.com/[^/]+/[^/]+/(?:pull|issues)/(\d+)/?$""", RegexOption.IGNORE_CASE)
    private val githubCompareLink = Regex("""^https?://github\.com/[^/]+/[^/]+/compare/([^/?#]+)$""", RegexOption.IGNORE_CASE)

    /** "#371" for pull request / issue links, "a...b" for compare links, else the URL itself. */
    private fun shortGithubLabel(url: String): String {
        githubRefLink.find(url)?.let { return "#" + it.groupValues[1] }
        githubCompareLink.find(url)?.let { return it.groupValues[1] }
        return url
    }

    /**
     * Turns the pre-release switch into a settings style row: pressing anywhere on the row
     * toggles the switch, so the control is not a lone switch with a small touch target.
     */
    private fun bindPrereleaseRow(
        view: android.view.View,
        rowId: Int,
        switch: com.google.android.material.materialswitch.MaterialSwitch,
        onChanged: (Boolean) -> Unit
    ) {
        view.findViewById<android.view.View>(rowId).setOnClickListener { switch.toggle() }
        switch.setOnCheckedChangeListener { _, checked -> onChanged(checked) }
    }

    private fun showUpToDateDialog(activity: Activity, update: UpdateInfo) {
        if (isUpdateDialogShowing || isDownloadInProgress || isAbiWarningShowing) return
        isUpdateDialogShowing = true
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.update_up_to_date_title)
            .setMessage(activity.getString(R.string.update_up_to_date_message, update.version))
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { isUpdateDialogShowing = false }
        // Only a stable build can opt into the dev channel; on a dev build the channel is
        // forced by the version name, so the switch is left out to avoid an unchangeable toggle.
        if (isDevBuild()) {
            dismissWithActivity(activity, builder.show())
            return
        }
        // The dialog's whole content: no parent to inflate it in
        @SuppressLint("InflateParams")
        val view = activity.layoutInflater.inflate(R.layout.dialog_up_to_date, null)
        val dialog = builder.setView(view).create()
        // Let an up-to-date stable user opt into the dev channel right here: flipping the
        // switch re-checks for pre-release builds and jumps to the update dialog if one is
        // newer. Previously the toggle only existed once an update was already offered.
        val switch =
            view.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.up_to_date_prerelease_switch)
        switch.isChecked = includePrerelease(activity)
        bindPrereleaseRow(view, R.id.up_to_date_prerelease_row, switch) { checked ->
            setPrereleasePref(activity, checked)
            if (!checked) return@bindPrereleaseRow
            Thread {
                val candidate = fetchLatestUpdate(
                    isNoIconVariantInstalled(activity),
                    includePrerelease = true
                )
                runOnUiThread {
                    // Nothing newer found: leave the dialog as-is, it already states that
                    // the installed version is the latest. On fetch failure the same holds
                    // for the stable line, so stay silent there too.
                    if (candidate != null && isNewerThanInstalled(candidate)) {
                        dialog.dismiss()
                        showUpdateDialog(activity, candidate)
                    }
                }
            }.start()
        }
        dismissWithActivity(activity, dialog)
        dialog.show()
    }

    /**
     * Closes [dialog] when [activity] is destroyed, such as on rotation. A dialog that goes away
     * with its window never calls its dismiss listener, which would leave it marked as showing
     * and block it from opening again.
     */
    private fun dismissWithActivity(activity: Activity, dialog: Dialog) {
        (activity as? LifecycleOwner)?.lifecycle?.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) dialog.dismiss()
        })
    }

    /**
     * Shows an update failure. The only action opens the Morphe website, so the user can still
     * download and install the update by hand when the in-app update cannot be used.
     */
    private fun showErrorDialog(context: Context, message: String) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.update_failed_title)
            .setMessage(message)
            .setPositiveButton(R.string.update_download_from_website) { _, _ ->
                openWebsiteDownload(context)
            }
            .show()
    }

    private fun openWebsiteDownload(context: Context) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, WEBSITE_DOWNLOAD_URL.toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Opening the website download page failed", e)
        }
    }

    private fun ensureInstallPermission(activity: Activity, action: (Activity) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            pendingAction = action
            ensureLifecycleCallbacks(activity)
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_permission_required_title)
                .setMessage(R.string.update_permission_required_message)
                .setPositiveButton(R.string.update_open_settings) { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        "package:${activity.packageName}".toUri()
                    )
                    activity.startActivity(intent)
                }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    pendingAction = null
                }
                .show()
            return false
        }
        return true
    }

    private fun ensureLifecycleCallbacks(context: Context) {
        if (isLifecycleRegistered) return
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity.packageManager.canRequestPackageInstalls()) {
                    val action = pendingAction ?: return
                    pendingAction = null
                    action(activity)
                }
            }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
        isLifecycleRegistered = true
    }

    private fun launchInstaller(context: Context, file: File) {
        if (!checkSignaturesMatch(context, file)) {
            Log.e(TAG, "Signature mismatch between installed app and downloaded APK")
            showErrorDialog(context, context.getString(R.string.update_signature_mismatch))
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            if (context is Activity) {
                ensureInstallPermission(context) { launchInstaller(it, file) }
            } else {
                showErrorDialog(context, context.getString(R.string.update_download_failed))
            }
            return
        }

        try {
            val uri = FileProvider.getUriForFile(context, GmsFileProvider.authority(context), file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            Log.i(TAG, "Launching installer for $uri")
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Installer launch failed", e)
            showErrorDialog(context, context.getString(R.string.update_download_failed))
        }
    }

    private fun checkSignaturesMatch(context: Context, apkFile: File): Boolean {
        val pm = context.packageManager
        // Read the installed signature from the installed APK file, the same way as the
        // downloaded APK. ROMs with built-in signature spoofing (such as VoltageOS) return the
        // spoofed Google signature from getPackageInfo(), even when the app asks about itself,
        // so it would never match the real signature of the downloaded APK.
        val installedSignatures = context.applicationInfo.sourceDir
            ?.let { getSignatures(pm, null, it) }
            .orEmpty()
            .ifEmpty { getSignatures(pm, context.packageName, null) }
        val apkSignatures = getSignatures(pm, null, apkFile.absolutePath)

        return installedSignatures.isEmpty() || apkSignatures.isEmpty() || apkSignatures.any { apkSig ->
            installedSignatures.any { installedSig ->
                apkSig.toByteArray().contentEquals(installedSig.toByteArray())
            }
        }
    }

    private fun getSignatures(pm: PackageManager, packageName: String?, apkPath: String?): List<android.content.pm.Signature> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val pkgInfo = if (apkPath != null) {
                pm.getPackageArchiveInfo(apkPath, flags)
            } else if (packageName != null) {
                pm.getPackageInfo(packageName, flags)
            } else null
            val signingInfo = pkgInfo?.signingInfo
            return when {
                signingInfo == null -> emptyList()
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners.toList()
                else -> signingInfo.signingCertificateHistory.toList()
            }
        } else {
            @Suppress("DEPRECATION")
            val flags = PackageManager.GET_SIGNATURES
            val pkgInfo = if (apkPath != null) {
                pm.getPackageArchiveInfo(apkPath, flags)
            } else if (packageName != null) {
                pm.getPackageInfo(packageName, flags)
            } else null
            @Suppress("DEPRECATION")
            return pkgInfo?.signatures?.toList() ?: emptyList()
        }
    }

    private fun downloadUrlCancellable(
        initialUrl: String,
        target: File,
        isCancelled: () -> Boolean,
        onConnectionCreated: (HttpURLConnection) -> Unit,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null
    ): File? {
        var currentUrl = initialUrl
        var redirects = 0
        val maxRedirects = 5

        while (redirects < maxRedirects) {
            if (isCancelled()) return null
            try {
                val conn = URL(currentUrl).openConnection() as HttpURLConnection
                onConnectionCreated(conn)
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", USER_AGENT)

                val responseCode = conn.responseCode
                if (responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
                    responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
                    responseCode == HttpURLConnection.HTTP_SEE_OTHER ||
                    responseCode == 307 || responseCode == 308
                ) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (loc.isNullOrEmpty()) return null
                    currentUrl = loc
                    redirects++
                    continue
                }

                if (responseCode != HttpURLConnection.HTTP_OK) {
                    conn.disconnect()
                    return null
                }

                target.parentFile?.mkdirs()
                // Content-Length via the header: getContentLengthLong() needs API 24.
                val total = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                var downloaded = 0L
                onProgress?.invoke(0L, total)
                val input = conn.inputStream
                try {
                    FileOutputStream(target).use { out ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            if (isCancelled()) {
                                conn.disconnect()
                                target.delete()
                                return null
                            }
                            out.write(buffer, 0, bytesRead)
                            downloaded += bytesRead
                            onProgress?.invoke(downloaded, total)
                        }
                    }
                } finally {
                    try { input.close() } catch (_: Exception) {}
                    conn.disconnect()
                }

                return if (target.length() > 0L && !isCancelled()) target else null
            } catch (_: Exception) {
                target.delete()
                return null
            }
        }
        return null
    }

    /**
     * Fetches the newest releasable update from GitHub. Returns null on failure.
     *
     * With [includePrerelease] the newest of the stable and the pre-release builds is offered;
     * otherwise only the latest stable release is considered.
     */
    @JvmStatic
    @JvmOverloads
    fun fetchLatestUpdate(
        noiconVariant: Boolean,
        includePrerelease: Boolean,
        strictVariantMatch: Boolean = false
    ): UpdateInfo? {
        return fetchReleases(includePrerelease).mapNotNull {
            parseReleaseObject(it, noiconVariant, strictVariantMatch)
        }.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
    }

    /**
     * The latest stable release, and with [includePrerelease] also the latest pre-release.
     * Releases that could not be fetched are left out.
     */
    private fun fetchReleases(includePrerelease: Boolean): List<JsonObject> {
        val branches = if (includePrerelease) listOf(STABLE_BRANCH, PRERELEASE_BRANCH) else listOf(STABLE_BRANCH)
        return branches.mapNotNull { branch ->
            val text = httpGet(RELEASE_JSON_URL.format(branch)) ?: return@mapNotNull null
            try {
                Gson().fromJson(text, JsonObject::class.java)
            } catch (e: Exception) {
                Log.w(TAG, "Could not parse the $branch release", e)
                null
            }
        }.filter { release ->
            // Merging dev into main briefly brings a pre-release to main.
            val version = release.get("version")?.asString ?: return@filter false
            includePrerelease || semverParts(version).second.isEmpty()
        }
    }

    private fun parseReleaseObject(
        root: JsonObject,
        noiconVariant: Boolean,
        strictVariantMatch: Boolean = false
    ): UpdateInfo? {
        return try {
            val releaseVersion = root.get("version")?.asString ?: return null
            val assets = root.getAsJsonArray("assets") ?: return null
            val asset = pickAsset(assets, noiconVariant, strictVariantMatch) ?: return null
            UpdateInfo().apply {
                version = normalizeVersion(releaseVersion)
                releaseNotes = root.get("description")?.asString
                assetName = asset.get("name")?.asString ?: ""
                assetUrl = asset.get("download_url")?.asString ?: ""
                assetSize = asset.get("size")?.asLong ?: 0
                prerelease = semverParts(releaseVersion).second.isNotEmpty()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the release", e)
            null
        }
    }

    /**
     * Picks the APK matching the installed variant, so an update installs as an upgrade of
     * the same build: same ABI (arm64-v8a on 64-bit devices, universal otherwise) and the
     * same launcher-icon variant (normal vs -noicon).
     */
    private fun pickAsset(
        assets: JsonArray,
        noiconVariant: Boolean,
        strictVariantMatch: Boolean = false
    ): JsonObject? {
        val apks = assets.mapNotNull { it.asJsonObject }.filter { obj ->
            obj.get("name")?.asString?.lowercase()?.endsWith(".apk") == true
        }
        if (apks.isEmpty()) return null
        val arm64Preferred = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
        fun nameOf(asset: JsonObject) = asset.get("name")?.asString?.lowercase() ?: ""
        val sameAbi = apks.filter {
            nameOf(it).contains("arm64-v8a") == arm64Preferred
        }
        val exact = sameAbi.firstOrNull { nameOf(it).contains("noicon") == noiconVariant }
        if (strictVariantMatch) {
            val anyAbiMatch = apks.firstOrNull { nameOf(it).contains("noicon") == noiconVariant }
            return exact ?: anyAbiMatch
        }
        val variantFallback = sameAbi.firstOrNull { nameOf(it).contains("noicon") != noiconVariant }
        val anyAbi = apks.firstOrNull { nameOf(it).contains("noicon") == noiconVariant }
        return exact ?: variantFallback ?: anyAbi
    }

    private fun httpGet(url: String): String? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", USER_AGENT)
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            text
        } catch (_: Exception) {
            null
        }
    }

    // -----------------------------------------------------------------------------------
    // Version comparison
    // -----------------------------------------------------------------------------------

    private fun normalizeVersion(v: String): String = v.trim().removePrefix("v").removePrefix("V")

    /** Parses a version into (core numbers, pre-release identifiers) per semver. */
    private fun semverParts(v: String): Pair<List<Int>, List<String>> {
        val main = normalizeVersion(v).substringBefore("+") // drop build metadata
        val split = main.split("-", limit = 2)
        val core = split[0].split(".").mapNotNull { it.toIntOrNull() }
        val prerelease = if (split.size > 1) split[1].split(".") else emptyList()
        return Pair(core, prerelease)
    }

    /**
     * Compares two version strings semver-style ("v7.0.0" vs "7.0.0-dev.7" vs "7.0.1").
     * A pre-release of the same base version ranks below the release. Returns <0, 0 or >0.
     */
    @JvmStatic
    fun compareVersions(a: String, b: String): Int {
        val (ca, pa) = semverParts(a)
        val (cb, pb) = semverParts(b)
        for (i in 0 until maxOf(ca.size, cb.size)) {
            val x = ca.getOrElse(i) { 0 }
            val y = cb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        // Same core: a release beats its own pre-releases.
        if (pa.isEmpty() && pb.isNotEmpty()) return 1
        if (pa.isNotEmpty() && pb.isEmpty()) return -1
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { null } ?: return -1
            val y = pb.getOrElse(i) { null } ?: return 1
            val xn = x.toIntOrNull()
            val yn = y.toIntOrNull()
            val c = when {
                xn != null && yn != null -> xn.compareTo(yn)
                xn != null -> -1 // numeric identifiers sort below alphanumeric
                yn != null -> 1
                else -> x.compareTo(y)
            }
            if (c != 0) return c
        }
        return 0
    }

    // -----------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------

    /** The release the user chose to skip, or null. */
    @JvmStatic
    fun ignoredVersion(context: Context): String? =
        readUpdater(context, Updater.IGNORED_VERSION, default = null) { it.getString(0) }

    /**
     * Updater state is kept by the settings provider: the settings screens (:ui) and the
     * background check (main process) both use it, so neither may write its file itself.
     */
    private fun <T> readUpdater(context: Context, vararg keys: String, default: T, f: (Cursor) -> T): T = try {
        SettingsContract.getSettings(context, Updater.getContentUri(context), keys, f)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read updater state", e)
        default
    }

    private fun writeUpdater(context: Context, v: ContentValues.() -> Unit) {
        try {
            SettingsContract.setSettings(context, Updater.getContentUri(context), v)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save updater state", e)
        }
    }

    private fun isDevBuild(): Boolean = BuildConfig.VERSION_NAME.contains("dev", ignoreCase = true)

    /** True when the "include pre-release builds" settings toggle is enabled OR current version is a dev build. */
    @JvmStatic
    fun includePrerelease(context: Context): Boolean =
        isDevBuild() || getPrereleasePref(context) == true

    /**
     * Records that this installation is on the dev channel.
     *
     * Without this, the automatic dev opt-in (version-name based) would silently vanish
     * when the user upgrades in place to a later stable release, and they would have to
     * remember to re-enable the pre-release toggle. Persisting it once keeps dev updates
     * flowing after moving to stable; turning the toggle off explicitly still opts out.
     */
    @JvmStatic
    fun persistDevChannelIfNeeded(context: Context) {
        if (!isDevBuild()) return
        // Once is enough; every process runs this, and the main one holds the provider.
        if (!PackageUtils.isMainProcess(context)) return
        if (getPrereleasePref(context) == null) setPrereleasePref(context, true)
    }

    /**
     * The "include pre-release builds" switch, or null while the user never chose. Kept by the
     * settings provider: the switch is in the :ui process and the background check in the main
     * one, so neither may cache or write the default preferences file itself.
     */
    private fun getPrereleasePref(context: Context): Boolean? = try {
        SettingsContract.getSettings(context, App.getContentUri(context), arrayOf(App.INCLUDE_PRERELEASE)) {
            if (it.isNull(0)) null else it.getInt(0) != 0
        }
    } catch (e: Exception) {
        Log.w(TAG, "Failed to read pre-release setting", e)
        null
    }

    private fun setPrereleasePref(context: Context, value: Boolean) {
        try {
            SettingsContract.setSettings(context, App.getContentUri(context)) { put(App.INCLUDE_PRERELEASE, value) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save pre-release setting", e)
        }
    }

    /** Closes a download connection off the main thread, where disconnect() may block on the network. */
    private fun disconnectInBackground(connection: HttpURLConnection?) {
        if (connection == null) return
        Thread {
            try {
                connection.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to close download connection", e)
            }
        }.start()
    }

    private fun runOnUiThread(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post { block() }
    }

    private fun toast(context: Context, resId: Int) {
        Toast.makeText(context, context.getString(resId), Toast.LENGTH_SHORT).show()
    }


    // -----------------------------------------------------------------------------------
    // ABI mismatch: arm64-only APK on a 32-bit process
    // -----------------------------------------------------------------------------------

    /**
     * True when this process is 32-bit but the installed APK only shipped arm64
     * native libs (typical of the -arm64-v8a release on a 32-bit userspace device).
     */
    @JvmStatic
    fun isArm64OnlyOn32BitProcess(context: Context): Boolean {
        return isProcess32Bit() && isInstalledApkArm64Only(context)
    }

    private fun isProcess32Bit(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            !Process.is64Bit()
        } else {
            Build.SUPPORTED_64_BIT_ABIS.isEmpty()
        }
    }

    /**
     * Inspects the installed APK's ZIP entries directly to check if it only contains
     * arm64-v8a native libraries without any 32-bit (armeabi/armeabi-v7a) libraries.
     */
    private fun isInstalledApkArm64Only(context: Context): Boolean {
        return try {
            val apkPath = context.applicationInfo.sourceDir ?: return false
            var hasArm64 = false
            var hasArm32 = false
            ZipFile(File(apkPath)).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name.lowercase()
                    if (name.startsWith("lib/arm64") || name.contains("arm64-v8a")) {
                        hasArm64 = true
                    }
                    if (name.startsWith("lib/armeabi") || name.contains("armeabi-v7a") || name.contains("armeabi")) {
                        hasArm32 = true
                    }
                }
            }
            hasArm64 && !hasArm32
        } catch (e: Exception) {
            Log.w(TAG, "Failed to inspect APK ZIP entries", e)
            try {
                val libDir = context.applicationInfo.nativeLibraryDir ?: return false
                val path = libDir.lowercase()
                path.contains("arm64") && !path.contains("armeabi")
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Shows a non-cancelable warning on app startup when the wrong ABI variant is installed.
     * The prompt cannot be skipped or ignored since the app is missing required native libraries.
     */
    @JvmStatic
    fun maybeWarnWrongAbiVariant(activity: Activity): Boolean {
        if (isAbiWarningShowing || isDownloadInProgress || pendingAction != null) return true
        if (!isArm64OnlyOn32BitProcess(activity)) return false
        if (activity.isFinishing) return false

        isAbiWarningShowing = true
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.abi_mismatch_title)
            .setMessage(R.string.abi_mismatch_message)
            .setCancelable(false)
            .setPositiveButton(R.string.abi_mismatch_download_armv7) { _, _ ->
                isAbiWarningShowing = false
                downloadAndInstallArmv7Variant(activity)
            }
            .setOnDismissListener {
                isAbiWarningShowing = false
            }
            .show()
        dismissWithActivity(activity, dialog)
        return true
    }

    /** Downloads the armeabi-v7a build and hands it to the system installer. */
    @JvmStatic
    fun downloadAndInstallArmv7Variant(activity: Activity) {
        downloadAndInstallNamedVariant(
            activity,
            titleRes = R.string.abi_mismatch_downloading_title,
            preferredNameContains = listOf("armeabi-v7a"),
            preferNoicon = isNoIconVariantInstalled(activity),
            directFileNameBuilder = { version, noicon ->
                if (noicon) "microg-$version-noicon-armeabi-v7a.apk"
                else "microg-$version-armeabi-v7a.apk"
            }
        )
    }

    private fun downloadAndInstallNamedVariant(
        activity: Activity,
        titleRes: Int,
        preferredNameContains: List<String>,
        preferNoicon: Boolean,
        directFileNameBuilder: (version: String, noicon: Boolean) -> String
    ) {
        if (!ensureInstallPermission(activity) {
            downloadAndInstallNamedVariant(
                it, titleRes, preferredNameContains, preferNoicon, directFileNameBuilder
            )
        }) return
        // No notification prompt here: settings already asks on launch, and a dialog opened
        // now would collide with the download sheet.

        var isCancelled = false
        var activeConnection: HttpURLConnection? = null

        val dialog = DownloadProgressDialog(activity, titleRes, null, 0L) {
            isCancelled = true
            disconnectInBackground(activeConnection)
        }
        dialog.show()
        isDownloadInProgress = true

        Thread {
            val candidateUrls = mutableListOf<String>()

            fetchReleases(includePrerelease(activity)).forEach { root ->
                val assets = root.getAsJsonArray("assets") ?: return@forEach
                val match = assets.mapNotNull { it.asJsonObject }.firstOrNull { obj ->
                    val name = obj.get("name")?.asString?.lowercase() ?: return@firstOrNull false
                    if (!name.endsWith(".apk")) return@firstOrNull false
                    val hasNoicon = name.contains("noicon")
                    if (hasNoicon != preferNoicon) return@firstOrNull false
                    preferredNameContains.isEmpty() || preferredNameContains.any { name.contains(it) }
                }
                val url = match?.get("download_url")?.asString
                if (!url.isNullOrEmpty() && !candidateUrls.contains(url)) {
                    candidateUrls.add(url)
                }
            }

            val cleanVersion = BuildConfig.VERSION_NAME.trim().removePrefix("v").removePrefix("V")
                .substringBefore(" ").substringBefore("(")
            val tag = "v$cleanVersion"
            val fileName = directFileNameBuilder(cleanVersion, preferNoicon)
            listOf(
                "https://github.com/MorpheApp/MicroG-RE/releases/download/$tag/$fileName",
                "https://github.com/MorpheApp/MicroG-RE/releases/latest/download/$fileName"
            ).forEach { if (!candidateUrls.contains(it)) candidateUrls.add(it) }

            val targetFile = File(activity.cacheDir, "$DOWNLOAD_DIR/microg-re-abi-update.apk")
            var downloadedFile: File? = null
            for (url in candidateUrls) {
                if (isCancelled) break
                Log.i(TAG, "Attempting ABI variant download from: $url")
                val file = downloadUrlCancellable(
                    url, targetFile, { isCancelled }, { conn -> activeConnection = conn }, dialog::onProgress
                )
                if (file != null && file.length() > 0L) {
                    downloadedFile = file
                    break
                }
            }

            runOnUiThread {
                dialog.dismiss()
                if (isCancelled) return@runOnUiThread
                isDownloadInProgress = false
                if (downloadedFile == null) {
                    Log.e(TAG, "ABI variant download failed for all candidate URLs")
                    showErrorDialog(activity, activity.getString(R.string.update_download_failed))
                } else {
                    Log.i(TAG, "ABI variant downloaded: ${downloadedFile.length()} bytes")
                    val ctx = if (activity.isDestroyed || activity.isFinishing) activity.applicationContext else activity
                    launchInstaller(ctx, downloadedFile)
                }
            }
        }.start()
    }

    /**
     * Makes sure the update-notification permission is granted on Android 13+.
     *
     * Older Android grants it at install time. On 13+ a background receiver can never
     * prompt, so this must be asked from a foreground activity (settings open or a
     * download action). Escalates step by step: first the system prompt, then a dialog
     * explaining notifications are required for update alerts, then a deep link to the
     * app notification settings when the user checked "don't ask again". The user can
     * turn the explanation dialogs off for good.
     */
    @JvmStatic
    fun ensureUpdateNotificationPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        if (ContextCompat.checkSelfPermission(activity, permission) == PackageManager.PERMISSION_GRANTED) return

        if (readUpdater(activity, Updater.NOTIFICATION_PROMPT_DISMISSED, default = false) { it.getInt(0) != 0 }) return

        val alreadyAsked = readUpdater(activity, Updater.NOTIFICATION_PERMISSION_ASKED, default = false) { it.getInt(0) != 0 }
        val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
        when {
            // Never asked before: show the system prompt directly.
            !alreadyAsked -> {
                writeUpdater(activity) { put(Updater.NOTIFICATION_PERMISSION_ASKED, true) }
                ActivityCompat.requestPermissions(
                    activity, arrayOf(permission), REQUEST_NOTIFICATION_PERMISSION
                )
            }
            // Denied once: explain why it is needed, then ask again.
            canAskAgain -> MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_notification_permission_title)
                .setMessage(R.string.update_notification_permission_message)
                .setPositiveButton(R.string.update_notification_permission_allow) { _, _ ->
                    ActivityCompat.requestPermissions(
                        activity, arrayOf(permission), REQUEST_NOTIFICATION_PERMISSION
                    )
                }
                .setNegativeButton(R.string.update_notification_permission_not_now, null)
                .setNeutralButton(R.string.update_notification_permission_dont_show_again) { _, _ ->
                    dismissNotificationPrompt(activity)
                }
                .show()
            // Permanently denied ("don't ask again"): the system prompt is gone, so the
            // only remaining path is the per-app notification settings screen.
            else -> MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_notification_permission_title)
                .setMessage(R.string.update_notification_permission_message)
                .setPositiveButton(R.string.update_notification_permission_open_settings) { _, _ ->
                    try {
                        activity.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "Opening app notification settings failed", e)
                    }
                }
                .setNegativeButton(R.string.update_notification_permission_not_now, null)
                .setNeutralButton(R.string.update_notification_permission_dont_show_again) { _, _ ->
                    dismissNotificationPrompt(activity)
                }
                .show()
        }
    }

    private fun dismissNotificationPrompt(context: Context) {
        writeUpdater(context) { put(Updater.NOTIFICATION_PROMPT_DISMISSED, true) }
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL,
                context.getString(R.string.update_notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            manager.createNotificationChannel(channel)
        }
    }
}
