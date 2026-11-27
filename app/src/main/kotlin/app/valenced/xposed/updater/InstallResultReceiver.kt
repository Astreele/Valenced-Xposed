package app.valenced.xposed.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/** Receives the result of a PackageInstaller session started by [SessionInstaller]. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return

        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val notifications = UpdateNotifications(context)

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT) as? Intent
                if (confirm == null) {
                    notifications.showError(
                        "Discord update failed",
                        "Android did not provide an install confirmation.",
                    )
                    return
                }

                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val started = runCatching { context.startActivity(confirm) }.isSuccess
                if (!started) notifications.showInstallPrompt(confirm)
            }

            PackageInstaller.STATUS_SUCCESS -> {
                ReleaseGuard.installedDiscordVersionCode(context)?.let {
                    UpdateState(context).recordSuccess(it)
                }
                notifications.showSuccess()
            }

            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                // The user cancelled. Keep the pending window so the updater does not immediately
                // download everything again.
            }

            PackageInstaller.STATUS_FAILURE_CONFLICT -> {
                notifications.showError(
                    "Discord downgrade failed",
                    "Cannot downgrade Discord without root. Grant root to Valenced or uninstall newer Discord first.",
                )
            }

            else -> {
                val err = if (message?.contains("DOWNGRADE", ignoreCase = true) == true) {
                    "Cannot downgrade Discord without root. Grant root to Valenced or uninstall newer Discord first."
                } else {
                    message ?: "Android rejected the install."
                }
                notifications.showError(
                    "Discord update failed",
                    err,
                )
            }
        }
    }

    companion object {
        const val ACTION = "app.valenced.xposed.action.INSTALL_RESULT"
    }
}
