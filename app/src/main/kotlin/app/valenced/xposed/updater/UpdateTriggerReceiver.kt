package app.valenced.xposed.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Triggered by the Xposed module when Discord starts, or when the user taps Retry. */
class UpdateTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val state = UpdateState(context)
        when (intent.action) {
            ACTION_RETRY -> {
                state.resetCooldowns()
                UpdateScheduler.schedule(context, force = true)
                triggerDirectRun(context)
            }
            UpdateTrigger.ACTION -> {
                state.setModuleActivated(true)
                if (ReleaseGuard.installedDiscordVersionCode(context) != null) {
                    UpdateScheduler.schedule(context, force = true)
                    triggerDirectRun(context)
                }
            }
        }
    }

    private fun triggerDirectRun(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                DiscordUpdater(context).run()
            } catch (_: Throwable) {
                // Background WorkManager is already scheduled as fallback.
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_RETRY = "app.valenced.xposed.action.RETRY_UPDATE"
    }
}
