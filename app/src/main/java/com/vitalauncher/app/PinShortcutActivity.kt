package com.vitalauncher.app

import android.app.Activity
import android.content.pm.LauncherApps
import android.os.Bundle
import android.widget.Toast

/**
 * Invisible entry point for "add to home screen" requests (Chrome, Maps, messaging apps, ...).
 * Accept the request without opening Home. [LauncherViewModel.syncInstalledApps] picks up
 * the shortcut the next time the launcher resumes.
 */
class PinShortcutActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val launcherApps = getSystemService(LauncherApps::class.java)
            val request = launcherApps?.getPinItemRequest(intent)
            if (request != null &&
                request.requestType == LauncherApps.PinItemRequest.REQUEST_TYPE_SHORTCUT &&
                request.isValid &&
                request.accept()
            ) {
                Toast.makeText(this, "Shortcut added to home screen", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't add shortcut", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
