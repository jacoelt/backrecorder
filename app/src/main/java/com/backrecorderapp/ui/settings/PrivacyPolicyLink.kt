package com.backrecorderapp.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.backrecorderapp.R

// The root, not /privacy: the Render site has no rewrite rules, so the policy is privacy/index.html
// served at "/". It must match the Play Console's privacy-policy field.
const val PRIVACY_POLICY_URL = "https://back-recorder.onrender.com/"

fun openPrivacyPolicy(context: Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL))
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(
            context,
            context.getString(R.string.settings_privacy_policy_no_browser, PRIVACY_POLICY_URL),
            Toast.LENGTH_LONG
        ).show()
    }
}
