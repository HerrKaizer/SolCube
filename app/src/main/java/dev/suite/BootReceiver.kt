// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

/**
 * Brings enabled sections back after a reboot or an update of SolCube itself.
 * Direct-Boot aware: on LOCKED_BOOT_COMPLETED it immediately ensures Emergency Lock's overlay is
 * up from Device-Protected Storage without touching Credential-Encrypted storage. Once the user
 * unlocks (USER_UNLOCKED / BOOT_COMPLETED), it restores the rest of SolCube and starts SolEngine.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val action = intent.action
        try { EmergencyLock.syncOverlay(app) } catch (_: Throwable) {}

        val unlocked = runCatching {
            app.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
        }.getOrDefault(true)
        if (!unlocked || action == Intent.ACTION_LOCKED_BOOT_COMPLETED) return
        I18n.init(app)

        try { SolCubeService.sync(app) } catch (_: Exception) {}
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_USER_UNLOCKED
        if (!isBoot || !AdbEngine.isPaired(app) || Shell.state() != Shell.State.NOT_RUNNING) return
        val pending = goAsync()
        Thread {
            try {
                if (AdbEngine.start(app, "boot") == AdbEngine.Start.OK) Components.reconcile(app)
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }.start()
    }
}
