package app.valenced.xposed.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Reschedules the updater after a reboot or a module update, only if Discord is installed and module was active. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                val isInstalled = ReleaseGuard.installedDiscordVersionCode(context) != null
                val isActivated = UpdateState(context).isModuleActivated()
                if (isInstalled && isActivated) {
                    UpdateScheduler.schedule(context)
                }
            }
        }
    }
}
