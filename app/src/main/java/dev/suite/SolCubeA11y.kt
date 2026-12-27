// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.UserManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * Hosts SolCube's background overlays and pill (TYPE_ACCESSIBILITY_OVERLAY) so they render above
 * system bars without triggering Android's "displaying over other apps" or "running in the
 * background" system notifications. Does not read window content or react to events.
 *
 * Marked directBootAware so EmergencyLock engages immediately after a force reboot before the
 * user unlocks Credential-Encrypted storage.
 */
class SolCubeA11y : AccessibilityService() {

    companion object {
        @Volatile var instance: SolCubeA11y? = null

        fun isEnabled(ctx: Context): Boolean = runCatching {
            Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services").orEmpty()
                .split(':').any {
                    it.equals("${ctx.packageName}/${SolCubeA11y::class.java.name}", true) ||
                        it.equals("${ctx.packageName}/.SolCubeA11y", true)
                }
        }.getOrDefault(false)
    }

    private fun userUnlocked(): Boolean = runCatching {
        getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
    }.getOrDefault(true)

    private fun handleDisconnect() {
        if (instance === this) instance = null
        EmergencyLock.onA11yDisconnected()
        if (userUnlocked()) SolCubeHost.onA11yDisconnected(this)
    }

    override fun onServiceConnected() {
        instance = this
        // Engage Emergency Lock immediately (uses Device-Protected Storage, works in Direct Boot)
        EmergencyLock.syncOverlay(this)
        if (userUnlocked()) {
            I18n.init(this)
            SolCubeHost.onA11yConnected(this)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        EmergencyLock.onConfigurationChanged()
        if (userUnlocked()) SolCubeHost.onConfigurationChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        handleDisconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handleDisconnect()
        super.onDestroy()
    }
}
