package app.valenced.xposed.updater

import app.valenced.logger
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class InstallResult(val success: Boolean, val message: String)

/**
 * Installs split APKs through `su`. This is the only silent path on a normal Android device; the
 * user grants root to this module app once, and later Discord updates need no interaction.
 */
class RootInstaller {
    private val log = logger("rootInstaller")

    fun isAvailable(): Boolean {
        // The first call may show a Magisk/KernelSU prompt; give the user time to accept it.
        val output = runCommand("id", null, 60_000) ?: return false
        return output.contains("uid=0")
    }

    fun install(apks: List<File>): InstallResult {
        if (apks.isEmpty()) return InstallResult(false, "No APKs to install")
        if (!isAvailable()) return InstallResult(false, "Root access is not available")

        // 1. Try standard root streaming install with downgrade flag -d
        var result = runInstallSession(apks)
        if (result.success) return result

        // 2. If rejected due to downgrade, use `pm uninstall -k` to remove the higher version APK
        // while preserving all user data and login credentials, then reinstall.
        if (isDowngradeError(result.message)) {
            log.i("Version downgrade blocked by Android; executing pm uninstall -k com.discord to keep user data")
            val uninstall = runCommand("pm uninstall -k com.discord", null, 30_000)
            log.i("pm uninstall -k output: $uninstall")
            result = runInstallSession(apks)
            if (result.success) return result
        }

        // 3. Fallback: direct split install via /data/local/tmp
        val directResult = installViaTempDir(apks)
        if (directResult.success) return directResult

        return result
    }

    private fun isDowngradeError(message: String): Boolean =
        message.contains("DOWNGRADE", ignoreCase = true) ||
            message.contains("INCOMPATIBLE", ignoreCase = true) ||
            message.contains("OLDER_SDK", ignoreCase = true)

    private fun runInstallSession(apks: List<File>): InstallResult {
        val total = apks.sumOf { it.length() }
        val create = runCommand("pm install-create -r -d -S $total", null, 60_000)
            ?: runCommand("pm install-create --user 0 -r -d -S $total", null, 60_000)
            ?: return InstallResult(false, "Root shell did not respond")
        val session = Regex("""\[(\d+)]""").find(create)?.groupValues?.get(1)
            ?: return InstallResult(false, "Unable to create an install session: ${create.trim()}")

        for (apk in apks) {
            val output = runCommand(
                "pm install-write -S ${apk.length()} $session ${apk.name} -",
                apk,
                10 * 60_000,
            ) ?: run {
                abandon(session)
                return InstallResult(false, "Timed out writing ${apk.name}")
            }
            if (!output.contains("Success")) {
                abandon(session)
                return InstallResult(false, "Failed to write ${apk.name}: ${output.trim()}")
            }
        }

        val commit = runCommand("pm install-commit $session", null, 5 * 60_000)
            ?: return InstallResult(false, "Timed out committing the install session")

        return if (commit.contains("Success") || commit.contains("Completed with warning")) {
            InstallResult(true, commit.trim())
        } else {
            InstallResult(false, "Package installer rejected the update: ${commit.trim()}")
        }
    }

    private fun installViaTempDir(apks: List<File>): InstallResult {
        val tmpDir = "/data/local/tmp/valenced_splits"
        runCommand("mkdir -p $tmpDir && rm -rf $tmpDir/*", null, 15_000)
        try {
            for (apk in apks) {
                val dest = "$tmpDir/${apk.name}"
                runCommand("cat > $dest", apk, 30_000)
                runCommand("chmod 644 $dest", null, 5_000)
            }
            val output = runCommand("pm install -r -d $tmpDir/*.apk", null, 60_000)
            if (output?.contains("Success") == true) {
                return InstallResult(true, output.trim())
            }
            return InstallResult(false, output ?: "Direct install failed")
        } finally {
            runCommand("rm -rf $tmpDir", null, 10_000)
        }
    }

    private fun abandon(session: String) {
        runCommand("pm install-abandon $session", null, 30_000)
    }

    private fun runCommand(command: String, input: File?, timeoutMs: Long): String? {
        val process = startSu(command) ?: return null
        val executor = Executors.newFixedThreadPool(2)
        try {
            executor.submit {
                runCatching {
                    if (input != null) {
                        process.outputStream.use { out -> input.inputStream().use { it.copyTo(out) } }
                    } else {
                        process.outputStream.close()
                    }
                }
            }

            val reader = executor.submit<String> {
                process.inputStream.bufferedReader().use { it.readText() }
            }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                log.w("Root command timed out: $command")
                process.destroyForcibly()
                return null
            }

            return runCatching { reader.get(15, TimeUnit.SECONDS) }.getOrNull()
        } catch (e: Throwable) {
            log.w("Root command failed: $command", e)
            process.destroyForcibly()
            return null
        } finally {
            executor.shutdownNow()
        }
    }

    private fun startSu(command: String): Process? {
        for (su in listOf("su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su")) {
            try {
                return ProcessBuilder(su, "-c", command)
                    .redirectErrorStream(true)
                    .start()
            } catch (_: IOException) {
                // Try the next location.
            }
        }
        return null
    }
}
