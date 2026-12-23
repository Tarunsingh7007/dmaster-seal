package com.dmaster.mobile

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.dmaster.mobile.core.SealDownloaderEngine
import com.dmaster.mobile.data.DownloadRepository
import com.dmaster.mobile.data.SettingsStore
import com.google.android.material.color.DynamicColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class DmasterApp : Application() {

    lateinit var settings: SettingsStore
        private set
    lateinit var downloads: DownloadRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = SettingsStore(this)
        downloads = DownloadRepository(this)
        if (settings.current.dynamicColor) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }
        createNotificationChannels()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { SealDownloaderEngine.initialize(this@DmasterApp) }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return

            val overlayChannel = NotificationChannel(
                CHANNEL_OVERLAY,
                getString(R.string.notif_channel_overlay),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
                description = "Keeps the hovering Dmaster logo ready over Instagram."
            }

            val downloadChannel = NotificationChannel(
                CHANNEL_DOWNLOADS,
                getString(R.string.notif_channel_downloads),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress for active video downloads."
            }

            manager.createNotificationChannel(overlayChannel)
            manager.createNotificationChannel(downloadChannel)
        }
    }

    companion object {
        const val CHANNEL_OVERLAY = "dmaster_overlay"
        const val CHANNEL_DOWNLOADS = "dmaster_downloads"

        lateinit var instance: DmasterApp
            private set
    }
}
