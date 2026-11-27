package app.valenced.xposed.updater

import android.content.Context
import android.os.Build
import app.valenced.logger
import app.valenced.plugins.Version
import app.valenced.xposed.tweaks.base.currentAppContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Knows which Discord version the latest Valenced release targets, and decides whether the bundle
 * should be injected into the Discord process that is currently starting.
 *
 * Running a bundle on a Discord version it was not built for is what causes errors such as
 * `TypeError: target is not an object`. Two things must line up before injection:
 *
 *  1. the bundle must come from the same Valenced release as the known target, and
 *  2. the installed Discord version code must be the one that release pins.
 *
 * When either check fails the bundle is skipped and the standalone updater is asked to install the
 * pinned Discord build instead.
 */
object ReleaseGuard {
    private val log = logger("releaseGuard")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cacheDir: File? = null

    /** The most recent target this process knows about: the cache, or the shipped fallback. */
    @Volatile
    private var latest: ReleaseTarget? = null

    /**
     * @param shippedTargetJson the `release-target.json` asset shipped in this APK, describing the
     * release whose bundle is bundled in `assets/`.
     */
    fun init(cacheDir: File, shippedTargetJson: String?) {
        this.cacheDir = cacheDir
        val shipped = shippedTargetJson?.let(ReleaseRepository::parseTarget)
        latest = ReleaseRepository.readTarget(File(cacheDir, ReleaseRepository.TARGET_FILE)) ?: shipped
    }

    /**
     * Refreshes the target in the background. Injection uses whatever was known at process start, so
     * this never delays Discord startup; a newly discovered target applies to the next start.
     */
    fun refreshAsync() {
        val dir = cacheDir ?: return
        scope.launch {
            runCatching { ReleaseRepository.fetch(dir) }
                .onSuccess { if (it != null) latest = it }
                .onFailure { log.w("Unable to refresh the Valenced release target", it) }
        }
    }

    fun latestTarget(): ReleaseTarget? = latest

    /**
     * @param bundleVersion the Valenced version of the bundle that is about to be injected, or null
     * when it cannot be determined (for example a custom development URL).
     */
    fun shouldInject(bundleVersion: String?): Boolean {
        val release = latest ?: return true
        if (bundleVersion == null) return true

        if (!sameVersion(bundleVersion, release.version)) {
            log.w(
                "Bundle $bundleVersion is not from the latest release ${release.version}; " +
                    "skipping injection",
            )
            return false
        }

        val context = currentAppContext() ?: return true
        val installed = installedDiscordVersionCode(context) ?: return true
        if (installed == release.targetCode) return true

        log.w(
            "Discord $installed does not match Valenced ${release.version} target " +
                "${release.targetCode} (${release.targetName}); skipping injection",
        )
        return false
    }

    @Suppress("DEPRECATION")
    fun installedDiscordVersionCode(context: Context): Int? = runCatching {
        val info = context.packageManager.getPackageInfo("com.discord", 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toInt()
        } else {
            info.versionCode
        }
    }.getOrNull()

    private fun sameVersion(a: String, b: String): Boolean = runCatching {
        Version.parse(a).compareTo(Version.parse(b)) == 0
    }.getOrDefault(a.trim() == b.trim())
}
