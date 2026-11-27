package app.valenced.xposed.updater

import android.content.Context

/** Small persisted state so a failed or user-pending update is not retried on every trigger. */
class UpdateState(context: Context) {
    private val prefs = context.getSharedPreferences("valenced_updater", Context.MODE_PRIVATE)

    @Synchronized
    fun shouldSkip(targetCode: Int): Boolean {
        val now = System.currentTimeMillis()
        val pendingTarget = prefs.getInt(KEY_PENDING_TARGET, 0)
        val pendingAt = prefs.getLong(KEY_PENDING_AT, 0)
        if (pendingTarget == targetCode && now - pendingAt in 0 until PENDING_RETRY_MS) return true

        val failureTarget = prefs.getInt(KEY_FAILURE_TARGET, 0)
        val failureAt = prefs.getLong(KEY_FAILURE_AT, 0)
        if (failureTarget == targetCode && now - failureAt in 0 until FAILURE_RETRY_MS) return true

        return false
    }

    @Synchronized
    fun recordPending(targetCode: Int) {
        prefs.edit()
            .putInt(KEY_PENDING_TARGET, targetCode)
            .putLong(KEY_PENDING_AT, System.currentTimeMillis())
            .remove(KEY_FAILURE_TARGET)
            .remove(KEY_FAILURE_AT)
            .apply()
    }

    @Synchronized
    fun recordFailure(targetCode: Int, message: String?) {
        prefs.edit()
            .putInt(KEY_FAILURE_TARGET, targetCode)
            .putLong(KEY_FAILURE_AT, System.currentTimeMillis())
            .putString(KEY_LAST_ERROR, message)
            .remove(KEY_PENDING_TARGET)
            .remove(KEY_PENDING_AT)
            .apply()
    }

    @Synchronized
    fun recordSuccess(targetCode: Int) {
        prefs.edit()
            .putInt(KEY_INSTALLED_TARGET, targetCode)
            .putLong(KEY_INSTALLED_AT, System.currentTimeMillis())
            .remove(KEY_PENDING_TARGET)
            .remove(KEY_PENDING_AT)
            .remove(KEY_FAILURE_TARGET)
            .remove(KEY_FAILURE_AT)
            .remove(KEY_LAST_ERROR)
            .apply()
    }

    @Synchronized
    fun resetCooldowns() {
        prefs.edit()
            .remove(KEY_FAILURE_TARGET)
            .remove(KEY_FAILURE_AT)
            .remove(KEY_PENDING_TARGET)
            .remove(KEY_PENDING_AT)
            .remove(KEY_LAST_ERROR)
            .apply()
    }

    @Synchronized
    fun isModuleActivated(): Boolean = prefs.getBoolean(KEY_MODULE_ACTIVATED, false)

    @Synchronized
    fun setModuleActivated(activated: Boolean) {
        prefs.edit().putBoolean(KEY_MODULE_ACTIVATED, activated).apply()
    }

    private companion object {
        const val KEY_MODULE_ACTIVATED = "module_activated"
        const val KEY_PENDING_TARGET = "pending_target"
        const val KEY_PENDING_AT = "pending_at"
        const val KEY_FAILURE_TARGET = "failure_target"
        const val KEY_FAILURE_AT = "failure_at"
        const val KEY_INSTALLED_TARGET = "installed_target"
        const val KEY_INSTALLED_AT = "installed_at"
        const val KEY_LAST_ERROR = "last_error"

        const val PENDING_RETRY_MS = 6 * 60 * 60 * 1000L
        const val FAILURE_RETRY_MS = 15 * 60 * 1000L
    }
}
