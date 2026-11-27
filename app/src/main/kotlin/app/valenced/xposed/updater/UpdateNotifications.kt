package app.valenced.xposed.updater

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** User-visible progress for the background Discord updater. */
class UpdateNotifications(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Valenced updates",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Discord version updates required by Valenced"
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    fun progress(title: String, text: String, percent: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, percent.coerceIn(0, 100), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()

    fun showProgress(title: String, text: String, percent: Int) {
        notify(PROGRESS_ID, progress(title, text, percent))
    }

    fun showInfo(title: String, text: String) {
        val builder = base(android.R.drawable.stat_sys_download, title, text)
            .setAutoCancel(true)
        pendingActivity(discordIntent(), 1)?.let(builder::setContentIntent)
        notify(INFO_ID, builder.build())
    }

    fun showSuccess(targetName: String? = null) {
        val text = if (targetName != null) {
            "Discord $targetName is installed. Open Discord to load Valenced."
        } else {
            "Discord was updated. Open Discord to load Valenced."
        }
        val builder = base(android.R.drawable.stat_sys_download_done, "Discord updated", text)
            .setAutoCancel(true)
        pendingActivity(discordIntent(), 1)?.let(builder::setContentIntent)
        notify(INFO_ID, builder.build())
    }

    fun showInstallPrompt(confirm: Intent) {
        val pending = pendingActivity(confirm, 4) ?: return
        notify(
            INFO_ID,
            base(
                android.R.drawable.stat_sys_download,
                "Confirm the Discord update",
                "Tap to open Android's install prompt.",
            )
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build(),
        )
    }

    fun showError(title: String, text: String) {
        val builder = base(android.R.drawable.stat_notify_error, title, text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .addAction(0, "Retry", retryIntent())
            .setAutoCancel(true)
        pendingActivity(appSettingsIntent(), 2)?.let(builder::setContentIntent)
        notify(ERROR_ID, builder.build())
    }

    fun cancelProgress() {
        runCatching { manager.cancel(PROGRESS_ID) }
    }

    private fun base(icon: Int, title: String, text: String): NotificationCompat.Builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_STATUS)

    private fun notify(id: Int, notification: Notification) {
        if (!canNotify()) return
        runCatching { manager.notify(id, notification) }
    }

    private fun canNotify(): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun discordIntent(): Intent =
        context.packageManager.getLaunchIntentForPackage("com.discord")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: appSettingsIntent()

    private fun appSettingsIntent(): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:app.valenced.xposed"),
    )

    /**
     * Android 12+ rejects implicit intents in PendingIntents, so resolve the target activity first.
     * Returns null instead of throwing when no activity can handle the intent.
     */
    private fun pendingActivity(intent: Intent, requestCode: Int): PendingIntent? {
        val explicit = if (intent.component != null || intent.`package` != null) {
            intent
        } else {
            context.packageManager.resolveActivity(intent, 0)?.activityInfo?.let { info ->
                Intent(intent).setClassName(info.packageName, info.name)
            }
        } ?: return null

        return runCatching {
            PendingIntent.getActivity(context, requestCode, explicit, immutableFlags())
        }.getOrNull()
    }

    private fun retryIntent(): PendingIntent {
        val intent = Intent(context, UpdateTriggerReceiver::class.java)
            .setAction(UpdateTriggerReceiver.ACTION_RETRY)
        return PendingIntent.getBroadcast(context, 3, intent, immutableFlags())
    }

    private fun immutableFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    companion object {
        const val CHANNEL_ID = "valenced_updates"
        const val PROGRESS_ID = 0x5601
        const val INFO_ID = 0x5602
        const val ERROR_ID = 0x5603
    }
}
