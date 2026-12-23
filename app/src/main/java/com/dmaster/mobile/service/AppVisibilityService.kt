package com.dmaster.mobile.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import com.dmaster.mobile.DmasterApp

/**
 * Optional, privacy-safe AccessibilityService that ONLY checks which app package
 * is currently in the foreground (canRetrieveWindowContent = false) so the
 * hovering Dmaster logo automatically appears over Instagram and hides elsewhere.
 */
class AppVisibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return

        val settings = DmasterApp.instance.settings.current
        if (!settings.autoShowOverInstagramOnly) return
        if (!Settings.canDrawOverlays(this)) return

        // Ignore our own overlay / system UI transient windows
        if (pkg == packageName || pkg == "com.android.systemui") return

        val shouldShow = pkg == INSTAGRAM_PACKAGE || pkg == INSTAGRAM_LITE_PACKAGE
        val intent = Intent(this, OverlayService::class.java).apply {
            action = if (shouldShow) OverlayService.ACTION_SHOW else OverlayService.ACTION_HIDE_TEMP
        }
        runCatching {
            if (shouldShow) startForegroundService(intent) else startService(intent)
        }
    }

    override fun onInterrupt() = Unit

    companion object {
        const val INSTAGRAM_PACKAGE = "com.instagram.android"
        const val INSTAGRAM_LITE_PACKAGE = "com.instagram.lite"
    }
}
