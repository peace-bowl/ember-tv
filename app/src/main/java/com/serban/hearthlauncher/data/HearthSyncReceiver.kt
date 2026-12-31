package com.serban.hearthlauncher.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class HearthSyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_SYNC_DASHBOARD -> {
                val upcomingRepo = UpcomingShowsRepository(context.applicationContext)
                val weatherRepo = WeatherRepository(context.applicationContext)
                val mediaHistoryRepo = MediaHistoryRepository(context.applicationContext)
                val syncManager = DashboardSyncManager(context.applicationContext)
                syncManager.importPendingRemoteConfig(upcomingRepo, weatherRepo, mediaHistoryRepo)

                val refreshIntent = Intent(ACTION_DASHBOARD_REFRESH_REQUIRED).apply {
                    setPackage(context.packageName)
                }
                context.sendBroadcast(refreshIntent)
            }

            ACTION_RESUME_MEDIA -> {
                val mediaId = intent.getStringExtra(EXTRA_MEDIA_ID)
                val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
                val historyRepo = MediaHistoryRepository(context.applicationContext)
                val appRepo = AppRepository(context.applicationContext)
                val item = historyRepo.findItem(mediaId, packageName)
                if (item != null) {
                    historyRepo.resumeItem(item, appRepo)
                } else if (!packageName.isNullOrBlank()) {
                    appRepo.resumeOrLaunchApp(packageName)
                }
            }
        }
    }

    companion object {
        const val ACTION_SYNC_DASHBOARD = "com.serban.hearthlauncher.ACTION_SYNC_DASHBOARD"
        const val ACTION_RESUME_MEDIA = "com.serban.hearthlauncher.ACTION_RESUME_MEDIA"
        const val ACTION_DASHBOARD_REFRESH_REQUIRED = "com.serban.hearthlauncher.ACTION_DASHBOARD_REFRESH_REQUIRED"
        const val EXTRA_MEDIA_ID = "media_id"
        const val EXTRA_PACKAGE_NAME = "package_name"
    }
}
