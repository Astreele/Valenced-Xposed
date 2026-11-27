package app.valenced.xposed.updater

import android.content.Context
import android.content.Intent

/**
 * Asks the standalone updater app to check the latest Valenced release and, when needed, install
 * the Discord version it targets. The module runs inside Discord's process, so it cannot use the
 * updater app's root/Shizuku permissions directly.
 */
object UpdateTrigger {
    const val ACTION = "app.valenced.xposed.action.CHECK_UPDATES"

    fun request(context: Context?) {
        val ctx = context ?: return
        runCatching {
            ctx.sendBroadcast(
                Intent(ACTION)
                    .setPackage("app.valenced.xposed")
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
            )
        }
    }
}
