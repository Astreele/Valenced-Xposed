package app.valenced.xposed.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import androidx.work.ListenableWorker
import app.valenced.logger
import app.valenced.xposed.httpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipFile

/**
 * Keeps the installed Discord build in sync with the version the latest Valenced release targets.
 *
 * Discord is downloaded as official split APKs from the same mirrors Valenced Manager uses. The
 * updater prefers a silent root install; if root is unavailable it commits a PackageInstaller
 * session, so Android shows its normal confirmation dialog.
 */
class DiscordUpdater(private val context: Context) {
    private val log = logger("discordUpdater")
    private val state = UpdateState(context)
    private val notifications = UpdateNotifications(context)

    suspend fun run(): ListenableWorker.Result = withContext(Dispatchers.IO) {
        try {
            val cacheDir = File(context.cacheDir, "valenced-updater")
            val release = ReleaseRepository.fetch(cacheDir)
                ?: return@withContext ListenableWorker.Result.retry()

            val installed = ReleaseGuard.installedDiscordVersionCode(context)
            if (installed == null) {
                log.i("Discord is not installed on this device; skipping update")
                return@withContext ListenableWorker.Result.success()
            }

            if (!state.isModuleActivated()) {
                log.i("Valenced module has not been activated in Discord yet; skipping update")
                return@withContext ListenableWorker.Result.success()
            }

            log.i(
                "Latest Valenced ${release.version} targets ${release.targetName} " +
                    "(${release.targetCode}); installed Discord: $installed",
            )

            if (installed == release.targetCode) {
                state.recordSuccess(release.targetCode)
                cleanup(File(context.cacheDir, "valenced-discord/${release.targetCode}"))
                cleanupOldDownloads(release.targetCode)
                return@withContext ListenableWorker.Result.success()
            }

            if (state.shouldSkip(release.targetCode)) {
                log.i("Skipping ${release.targetName}; an attempt is already pending or recently failed")
                return@withContext ListenableWorker.Result.success()
            }

            val dir = File(context.cacheDir, "valenced-discord/${release.targetCode}")
            if (!hasEnoughSpace()) {
                val message = "Not enough free storage to download Discord ${release.targetName}."
                state.recordFailure(release.targetCode, message)
                notifications.showError("Discord update failed", message)
                return@withContext ListenableWorker.Result.failure()
            }

            val apks = downloadSplits(release.targetCode, dir)
            if (!verifyBase(apks.first(), release.targetCode)) {
                val message = "The downloaded Discord APK is invalid or has the wrong version."
                state.recordFailure(release.targetCode, message)
                notifications.showError("Discord update failed", message)
                return@withContext ListenableWorker.Result.failure()
            }

            notifications.showProgress(
                "Updating Discord",
                "Installing Discord ${release.targetName}…",
                100,
            )

            val root = RootInstaller()
            if (root.isAvailable()) {
                val result = root.install(apks)
                if (result.success) {
                    state.recordSuccess(release.targetCode)
                    notifications.cancelProgress()
                    notifications.showSuccess(release.targetName)
                    cleanup(dir)
                    cleanupOldDownloads(release.targetCode)
                    return@withContext ListenableWorker.Result.success()
                }
                log.w("Silent root install failed: ${result.message}")
            }

            val session = SessionInstaller(context).install(apks)
            if (session.success) {
                state.recordPending(release.targetCode)
                notifications.cancelProgress()
                notifications.showInfo(
                    "Confirm the Discord update",
                    "Tap Install in Android's prompt to finish updating Discord to ${release.targetName}.",
                )
                return@withContext ListenableWorker.Result.success()
            }

            state.recordFailure(release.targetCode, session.message)
            notifications.cancelProgress()
            notifications.showError("Discord update failed", session.message)
            ListenableWorker.Result.failure()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            log.e("Discord update failed", e)
            notifications.cancelProgress()
            notifications.showError(
                "Discord update failed",
                e.message ?: "Check your network connection and try again.",
            )
            ListenableWorker.Result.retry()
        }
    }

    private suspend fun downloadSplits(targetCode: Int, dir: File): List<File> {
        dir.mkdirs()
        val arch = resolveDeviceAbi()
        val splits = listOf(
            "base" to "base-$targetCode.apk",
            "config.$arch" to "config.$arch-$targetCode.apk",
            "config.en" to "config.en-$targetCode.apk",
            "config.xxhdpi" to "config.xxhdpi-$targetCode.apk",
        )

        return splits.map { (path, name) ->
            val file = File(dir, name)
            if (!isValidApk(file)) {
                file.delete()
                downloadFromMirrors("/tracker/download/$targetCode/$path", file)
            }
            file
        }
    }

    private fun resolveDeviceAbi(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            val normalized = abi.replace("-v", "_v")
            if (normalized in listOf("arm64_v8a", "armeabi_v7a", "x86_64", "x86")) {
                return normalized
            }
        }
        return "arm64_v8a"
    }

    private suspend fun downloadFromMirrors(path: String, destination: File) {
        var lastError: Throwable? = null
        for (mirror in MIRRORS) {
            val url = mirror + path
            try {
                log.i("Downloading $url")
                downloadToFile(url, destination)
                if (isValidApk(destination)) return
                destination.delete()
                lastError = IOException("Downloaded file is not a valid APK")
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                log.w("Download failed from $mirror", e)
                lastError = e
            }
        }
        throw IOException("Unable to download ${destination.name} from any mirror", lastError)
    }

    private suspend fun downloadToFile(url: String, destination: File) {
        val part = File(destination.path + ".part")
        val offset = part.takeIf { it.exists() }?.length() ?: 0L

        val response = httpClient.get(url) {
            timeout {
                requestTimeoutMillis = 30 * 60 * 1000
                socketTimeoutMillis = 60_000
            }
            if (offset > 0) header(HttpHeaders.Range, "bytes=$offset-")
        }

        if (response.status != HttpStatusCode.OK && response.status != HttpStatusCode.PartialContent) {
            throw IOException("HTTP ${response.status} for $url")
        }

        val append = response.status == HttpStatusCode.PartialContent && offset > 0
        if (!append) part.delete()

        val total = (if (append) offset else 0L) + (response.contentLength() ?: 0L)
        var copied = if (append) offset else 0L
        var lastPercent = -1
        var lastUpdate = 0L

        FileOutputStream(part, append).use { out ->
            val channel = response.bodyAsChannel()
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = channel.readAvailable(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                copied += read

                if (total > 0) {
                    val percent = ((copied * 100) / total).toInt().coerceIn(0, 100)
                    val now = System.currentTimeMillis()
                    if (percent != lastPercent && (percent % 2 == 0 || now - lastUpdate > 2_000)) {
                        lastPercent = percent
                        lastUpdate = now
                        notifications.showProgress(
                            "Updating Discord",
                            "Downloading ${destination.name} ($percent%)…",
                            percent,
                        )
                    }
                }
            }
            out.fd.sync()
        }

        if (part.length() <= 0) throw IOException("Downloaded file is empty: $url")
        destination.delete()
        if (!part.renameTo(destination)) {
            part.copyTo(destination, overwrite = true)
            part.delete()
        }
    }

    private fun verifyBase(base: File, targetCode: Int): Boolean {
        val info = context.packageManager.getPackageArchiveInfo(
            base.absolutePath,
            PackageManager.GET_META_DATA,
        ) ?: return false
        return info.packageName == "com.discord" && info.versionCodeLong() == targetCode.toLong()
    }

    private fun isValidApk(file: File): Boolean {
        if (!file.isFile || file.length() < MIN_APK_SIZE) return false
        return runCatching {
            ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
        }.getOrDefault(false)
    }

    private fun hasEnoughSpace(): Boolean {
        val stats = StatFs(context.cacheDir.path)
        return stats.availableBytes >= MIN_FREE_BYTES
    }

    private fun cleanup(dir: File) {
        runCatching { dir.deleteRecursively() }
    }

    private fun cleanupOldDownloads(keepTarget: Int) {
        val root = File(context.cacheDir, "valenced-discord")
        root.listFiles()?.forEach { dir ->
            if (dir.name != keepTarget.toString()) runCatching { dir.deleteRecursively() }
        }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCodeLong(): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()

    private companion object {
        val MIRRORS = listOf(
            "https://proxy.vd.ushie.dev",
            "https://tracker.vendetta.rocks",
        )
        // Split APKs such as config.en can be as small as ~40 KB; allow any valid APK >= 1 KB.
        const val MIN_APK_SIZE = 1024L
        const val MIN_FREE_BYTES = 500L * 1024 * 1024
    }
}
