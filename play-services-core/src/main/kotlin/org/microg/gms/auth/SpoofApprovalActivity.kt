/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package org.microg.gms.auth

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.os.Bundle
import android.util.Log
import android.widget.Button
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.gms.R
import org.microg.gms.accountaction.cancelSpoofApprovalNotification
import org.microg.gms.common.PackageSpoofUtils
import org.microg.gms.common.SpoofApproval
import org.microg.gms.common.SpoofClaim
import org.microg.gms.ui.buildAlertDialog
import org.microg.gms.utils.getApplicationLabel

private const val TAG = "SpoofApprovalActivity"

/** How long the button that allows stays disabled once the question is in front of the user. */
private const val ALLOW_DELAY_MS = 1500L

/** The most characters of a text that comes from another app to show. */
private const val MAX_DISPLAY_LENGTH = 60

/**
 * A text that comes from another app, such as its label, as one short line: without the line
 * breaks and the invisible characters that could make it read as something this app says.
 */
internal fun CharSequence.toDisplayText(): String {
    val text = toString()
    val line = StringBuilder()
    var index = 0
    var length = 0
    while (index < text.length && length < MAX_DISPLAY_LENGTH) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        when (Character.getType(codePoint)) {
            // Invisible characters, and halves of a character that lost their other half
            Character.FORMAT.toInt(), Character.SURROGATE.toInt() -> continue
        }
        if (Character.isISOControl(codePoint) || Character.isWhitespace(codePoint)) line.append(' ') else line.appendCodePoint(codePoint)
        length++
    }
    return line.toString().trim()
}

/**
 * Asks the user whether an app may be presented as the app it declares to be, see [SpoofApproval].
 *
 * The claim is read from the installed app when the question is put, and the answer is stored
 * for that claim: a caller of this activity only names the app.
 *
 * The app that asks picks the moment the question shows, and can put a screen of its own over it
 * and take that away again. So the button that allows only works once the question was in front
 * of the user for a while, each time it gets there.
 */
class SpoofApprovalActivity : AppCompatActivity() {
    private var dialog: AlertDialog? = null
    private val allowButton: Button?
        get() = dialog?.getButton(DialogInterface.BUTTON_POSITIVE)
    private val enableAllow = Runnable { allowButton?.isEnabled = true }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A question that is on screen stays: the app this one is about is reported again
        if (dialog?.isShowing == true) return
        setIntent(intent)
        ask()
    }

    override fun onResume() {
        super.onResume()
        holdAllow()
    }

    override fun onPause() {
        disableAllow()
        super.onPause()
    }

    override fun onDestroy() {
        allowButton?.removeCallbacks(enableAllow)
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }

    private fun ask() {
        val claim = intent.data?.schemeSpecificPart?.let { PackageSpoofUtils.readClaim(packageManager, it) }
        if (claim == null || SpoofApproval.isTrusted(this, claim.packageName)) return finish()
        val decided = SpoofApproval.getState(this, claim) != SpoofApproval.State.UNDECIDED
        if (decided && intent.getBooleanExtra(EXTRA_ONLY_IF_UNDECIDED, false)) return finish()
        showDialog(claim)
    }

    private fun showDialog(claim: SpoofClaim) {
        val label = packageManager.getApplicationLabel(claim.packageName).toDisplayText()
        val target = claim.spoofedPackageName?.toDisplayText() ?: getString(R.string.spoof_approval_target_google_app)
        val installer = getInstaller(claim.packageName)?.let { "${packageManager.getApplicationLabel(it).toDisplayText()} ($it)" }
            ?: getString(R.string.spoof_approval_unknown)
        val certificates = claim.certificates.joinToString(", ") { it.uppercase().chunked(2).joinToString(":") }
            .ifEmpty { getString(R.string.spoof_approval_unknown) }

        // Plain text: the label and what the app declares come from the app that asks
        val alertDialog = buildAlertDialog()
            .setIcon(R.drawable.ic_manage_accounts)
            .setTitle(getString(R.string.spoof_approval_title, label))
            .setMessage(getString(R.string.spoof_approval_message, label, claim.packageName, target, installer, certificates))
            .setPositiveButton(R.string.allow) { _, _ -> decide(claim, SpoofApproval.State.ALLOWED) }
            .setNegativeButton(R.string.deny) { _, _ -> decide(claim, SpoofApproval.State.DENIED) }
            .setOnCancelListener { finish() }
            .create()
        alertDialog.setCanceledOnTouchOutside(false)
        if (SDK_INT >= 31) {
            // Windows that other apps draw over the screen are taken away while this shows
            try {
                alertDialog.window?.setHideOverlayWindows(true)
            } catch (e: SecurityException) {
                Log.w(TAG, "Windows of other apps are not hidden", e)
            }
        }
        alertDialog.show()
        dialog = alertDialog
        // Where such a window still is, it must not pass a touch on to the button
        allowButton?.filterTouchesWhenObscured = true
        holdAllow()
        // A window of another app can come in front without this activity being paused, as a
        // free-form window or the notification shade does
        alertDialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { hasFocus ->
            if (hasFocus) holdAllow() else disableAllow()
        }
    }

    /** Disables the button that allows, and enables it once [ALLOW_DELAY_MS] passed from now. */
    private fun holdAllow() {
        val allow = allowButton ?: return
        allow.removeCallbacks(enableAllow)
        allow.isEnabled = false
        allow.postDelayed(enableAllow, ALLOW_DELAY_MS)
    }

    /** Disables the button that allows until [holdAllow] is called. */
    private fun disableAllow() {
        val allow = allowButton ?: return
        allow.removeCallbacks(enableAllow)
        allow.isEnabled = false
    }

    private fun decide(claim: SpoofClaim, state: SpoofApproval.State) {
        try {
            SpoofApproval.setState(this, claim, state)
            cancelSpoofApprovalNotification(claim)
        } catch (e: RuntimeException) {
            // Nothing is stored, so the question is put again
            Log.w(TAG, "Could not store the decision on ${claim.packageName}", e)
        }
        finish()
    }

    /** The app that installed [packageName], which tells a fork the user patched from another. */
    private fun getInstaller(packageName: String): String? = try {
        if (SDK_INT >= 30) {
            packageManager.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstallerPackageName(packageName)
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        private const val EXTRA_ONLY_IF_UNDECIDED = "only_if_undecided"

        /**
         * @param onlyIfUndecided Whether to ask nothing once the user decided, for a question
         * that is put without the user asking for it.
         */
        fun createIntent(context: Context, packageName: String, onlyIfUndecided: Boolean): Intent =
            Intent(context, SpoofApprovalActivity::class.java).apply {
                // As the data, so that the intents for two apps are told apart where extras are not
                data = Uri.fromParts("package", packageName, null)
                putExtra(EXTRA_ONLY_IF_UNDECIDED, onlyIfUndecided)
            }
    }
}
