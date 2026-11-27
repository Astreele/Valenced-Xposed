package app.valenced.xposed.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Triggered by the Xposed module when Discord starts, or when the user taps Retry. */
class UpdateTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val state = UpdateState(context)
        when (intent.action) {
            ACTION_RETRY -> {
                state.resetCooldowns()
                UpdateScheduler.schedule(context, force = true)
            }
            UpdateTrigger.ACTION -> {
                state.setModuleActivated(true)
                if (ReleaseGuard.installedDiscordVersionCode(context) != null) {
                    UpdateScheduler.schedule(context)
                }
            }
        }
    }

    companion object {
        const val ACTION_RETRY = "app.valenced.xposed.action.RETRY_UPDATE"
    }
}
