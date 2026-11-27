package app.valenced.xposed.updater

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * Installs split APKs through Android's PackageInstaller. The system shows its own confirmation
 * dialog, which is the fallback when the user has not granted root to the updater app.
 */
class SessionInstaller(private val context: Context) {
    fun install(apks: List<File>): InstallResult {
        if (apks.isEmpty()) return InstallResult(false, "No APKs to install")

        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setInstallScenario(PackageManager.INSTALL_SCENARIO_FAST)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setAppPackageName("com.discord")
            }
            // Attempt to allow downgrade if supported by the platform/framework
            runCatching {
                val method = javaClass.getMethod("setRequestDowngrade", Boolean::class.javaPrimitiveType)
                method.invoke(this, true)
            }
            runCatching {
                val field = javaClass.getField("installFlags")
                val flags = field.getInt(this)
                // 0x00000080: INSTALL_ALLOW_DOWNGRADE, 0x00000002: INSTALL_REPLACE_EXISTING
                field.setInt(this, flags or 0x00000080 or 0x00000002)
            }
        }

        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        try {
            sessionId = installer.createSession(params)
            val session = installer.openSession(sessionId)
            try {
                for (apk in apks) {
                    session.openWrite(apk.name, 0, apk.length()).use { out ->
                        apk.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                }

                val callback = Intent(context, InstallResultReceiver::class.java)
                    .setAction(InstallResultReceiver.ACTION)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(context, 0, callback, flags)

                session.commit(pendingIntent.intentSender)
            } finally {
                session.close()
            }

            return InstallResult(true, "Install session committed; waiting for the system prompt")
        } catch (e: SecurityException) {
            if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
            return InstallResult(
                false,
                "Android blocked the install. Allow Valenced to install unknown apps, or grant root.",
            )
        } catch (e: Throwable) {
            if (sessionId != -1) runCatching { installer.abandonSession(sessionId) }
            return InstallResult(false, e.message ?: e.toString())
        }
    }
}
