package app.valenced.xposed.updater

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters

/** Background entry point that keeps Discord on the version the latest Valenced release targets. */
class UpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        trySetForeground()
        return DiscordUpdater(applicationContext).run()
    }

    private suspend fun trySetForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val notifications = UpdateNotifications(applicationContext)
            val notification = notifications.progress("Updating Discord", "Checking for updates…", 0)
            setForeground(
                ForegroundInfo(
                    UpdateNotifications.PROGRESS_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ),
            )
        }
    }
}
