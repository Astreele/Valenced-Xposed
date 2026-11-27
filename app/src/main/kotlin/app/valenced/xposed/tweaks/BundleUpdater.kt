package app.valenced.xposed.tweaks

import android.app.AlertDialog
import android.content.res.XModuleResources
import android.util.AtomicFile
import android.widget.Toast
import androidx.core.util.writeBytes
import app.valenced.core.ValencedJson
import app.valenced.logger
import app.valenced.plugins.BUNDLE_MANIFEST_FORMAT
import app.valenced.plugins.Version
import app.valenced.plugins.parseBundleManifest
import app.valenced.reloadApp
import app.valenced.xposed.BuildConfig
import app.valenced.xposed.ValencedConstants
import app.valenced.xposed.getWithETag
import app.valenced.xposed.httpClient
import app.valenced.xposed.tweak
import app.valenced.xposed.tweaks.base.withAppActivity
import app.valenced.xposed.tweaks.base.withAppContext
import app.valenced.xposed.tweaks.plugins.internal.showRecoveryAlert
import app.valenced.xposed.updater.ReleaseGuard
import app.valenced.xposed.updater.UpdateTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

@Serializable
data class CustomLoadUrl(
    val enabled: Boolean = false,
    val url: String = "",
    val manifestUrl: String = "",
)

@Serializable
data class LoaderConfig(
    val customLoadUrl: CustomLoadUrl = CustomLoadUrl(),
    /** Download the latest official release bundle in the background. On by default. */
    val autoUpdate: Boolean = true,
)

@Serializable
private data class BundleMetadata(
    val version: String,
    val sha256: String,
    val source: String,
    val downloadedAt: Long,
)

/** The bundle chosen for this process and the metadata that describes it. */
private data class BundleSelection(
    val file: File?,
    val version: String?,
    val manifestJson: String?,
)

/**
 * Downloads and caches the Valenced JS bundle from the latest official GitHub release.
 *
 * Release builds check the latest release on every Discord start. A downloaded bundle is used on the
 * next start, so updates are silent and never delay app startup. Debug builds can point
 * `files/valenced/loader.json` at a custom URL.
 */
object BundleUpdater {
    internal val TIMEOUT = 10.seconds
    private val TIMEOUT_CACHED = 5.seconds

    private const val ETAG_PATH = "etag.txt"
    private const val MANIFEST_ETAG_PATH = "manifest-etag.txt"
    private const val CONFIG_PATH = "loader.json"
    private const val METADATA_PATH = "update.json"
    private const val CRASH_COUNT_FILE = "recovery_crash_count"
    private const val SESSION_BUNDLE = "session-bundle.js"
    private const val DEFAULT_BUNDLE_URL =
        "https://github.com/Valenced/valenced/releases/latest/download/valenced.bundle"
    private const val DEFAULT_MANIFEST_URL =
        "https://github.com/Valenced/valenced/releases/latest/download/manifest.json"
    private const val MIN_BUNDLE_SIZE = 100_000L

    /** Hermes bytecode files start with the little-endian magic `c6 1f bc 03`. */
    private val HERMES_MAGIC = byteArrayOf(0xC6.toByte(), 0x1F, 0xBC.toByte(), 0x03)

    private val log = logger("bundleUpdater")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var config = LoaderConfig()

    private lateinit var bundle: File
    private lateinit var manifest: File
    private lateinit var etag: File
    private lateinit var manifestEtag: File
    private lateinit var configFile: File
    private lateinit var metadataFile: File
    private lateinit var preloadsDir: File

    private var shippedVersion: Version? = null

    private val downloadReady = CompletableDeferred<Unit>()

    /**
     * The bundle chosen for this process, frozen during [init]. A download that completes later in
     * the same process is written to `bundle.js` but never changes what this process injects.
     */
    @Volatile
    private var selection: BundleSelection? = null

    private val customLoadUrl get() = config.customLoadUrl.takeIf { it.enabled && it.url.isNotEmpty() }

    internal fun init(dataDir: String, moduleManifestJson: String?) {
        val cacheDir = File(dataDir, ValencedConstants.CACHE_DIR).apply { mkdirs() }
        val filesDir = File(dataDir, ValencedConstants.FILES_DIR).apply { mkdirs() }

        bundle = File(cacheDir, ValencedConstants.MAIN_SCRIPT_FILE)
        manifest = File(cacheDir, ValencedConstants.BUNDLE_MANIFEST_FILE)
        etag = File(cacheDir, ETAG_PATH)
        manifestEtag = File(cacheDir, MANIFEST_ETAG_PATH)
        configFile = File(filesDir, CONFIG_PATH)
        metadataFile = File(cacheDir, METADATA_PATH)
        preloadsDir = File(filesDir, ValencedConstants.PRELOADS_DIR).apply { mkdirs() }

        shippedVersion = moduleManifestJson
            ?.let { parseBundleManifest(it) }
            ?.let { runCatching { Version.parse(it.version) }.getOrNull() }

        config = runCatching {
            if (configFile.exists()) ValencedJson.decodeFromString<LoaderConfig>(configFile.readText())
            else LoaderConfig()
        }.onFailure { log.w("Unable to read loader config", it) }.getOrDefault(LoaderConfig())

        // If the previous process crash-looped, the downloaded bundle is the most likely culprit.
        // Drop it and stop re-downloading until the user explicitly enables updates again.
        val crashCount = File(filesDir, CRASH_COUNT_FILE).takeIf { it.exists() }
            ?.readText()?.toIntOrNull() ?: 0
        if (crashCount >= 3 && bundle.exists()) {
            log.w("Detected $crashCount crashes; discarding downloaded bundle and pausing updates")
            discardDownloaded()
            config = config.copy(autoUpdate = false)
            writeConfig()
        }

        // A module update may ship a newer bundle than the one in the cache.
        val cachedVersion = readMetadata()?.version
            ?.let { runCatching { Version.parse(it) }.getOrNull() }
        val shipped = shippedVersion
        if (cachedVersion != null && shipped != null && cachedVersion < shipped) {
            log.i("Shipped bundle ($shipped) is newer than cached ($cachedVersion); discarding cache")
            discardDownloaded()
        }

        // Freeze the bundle for this process before the background download can replace it.
        if (customLoadUrl == null) selection = computeSelection()
    }

    /**
     * Checks the latest release. A downloaded bundle is used on the next start; this never blocks
     * the script loader unless a custom development URL is configured.
     */
    fun startupCheck(): Job = scope.launch {
        try {
            updateStable(userInitiated = false, showDialog = false)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            log.e("Stable bundle update failed", e)
        } finally {
            downloadReady.complete(Unit)
        }
    }

    /** Waits for a development download, then returns the cached bundle, or null to use the shipped one. */
    fun awaitBundle(): File? {
        if (customLoadUrl != null) {
            runBlocking {
                withTimeoutOrNull(TIMEOUT) { downloadReady.await() }
            }
        }
        return selection().file
    }

    /** The downloaded bundle manifest, or null to use the shipped one. */
    fun readBundleManifest(): String? =
        if (customLoadUrl != null) computeSelection().manifestJson else selection().manifestJson

    /**
     * The Valenced version of the bundle that [awaitBundle] is about to load, or null when it cannot
     * be determined (a custom development URL). Used to reject a bundle that does not belong to the
     * release whose Discord target is being enforced.
     */
    fun injectionVersion(): String? =
        if (customLoadUrl != null) null else selection().version

    private fun selection(): BundleSelection {
        selection?.let { return it }
        return synchronized(this) {
            selection ?: computeSelection().also { selection = it }
        }
    }

    /**
     * Chooses the bundle for this process. A downloaded bundle is copied to a session file so a
     * concurrent update cannot swap its bytes while the script loader is reading it.
     */
    private fun computeSelection(): BundleSelection {
        if (customLoadUrl != null) {
            val file = selectedBundle()
            return BundleSelection(
                file = file,
                version = null,
                manifestJson = file?.let { manifest.takeIf { it.exists() }?.readText() },
            )
        }

        val downloaded = selectedBundle()
            ?: return BundleSelection(file = null, version = shippedVersion?.toString(), manifestJson = null)

        val metadata = readMetadata()
        if (metadata != null && metadata.sha256.isNotEmpty()) {
            val actual = runCatching { sha256(downloaded.readBytes()) }.getOrNull()
            if (actual != metadata.sha256) {
                log.w("Downloaded bundle does not match its metadata; using the shipped bundle")
                discardDownloaded()
                return BundleSelection(file = null, version = shippedVersion?.toString(), manifestJson = null)
            }
        }

        val manifestJson = manifest.takeIf { it.exists() }?.readText()
        val version = metadata?.version
            ?: manifestJson?.let { parseBundleManifest(it)?.version }

        val snapshot = File(downloaded.parentFile, SESSION_BUNDLE)
        val file = runCatching {
            downloaded.copyTo(snapshot, overwrite = true)
            snapshot
        }.onFailure {
            log.w("Unable to snapshot the downloaded bundle; loading it in place", it)
        }.getOrDefault(downloaded)

        return BundleSelection(file = file, version = version, manifestJson = manifestJson)
    }

    /** Scripts to run before the bundle, in name order. */
    fun preloads(): List<File> = preloadsDir.walk().filter { it.isFile }.sorted().toList()

    /** Extra recovery options. */
    val recoveryOptions: List<Pair<String, () -> Unit>>
        get() = listOf(
            "Check for Bundle Update" to {
                downloadScript(userInitiated = true, showDialog = true)
            },
            "Delete Downloaded Bundle" to {
                discardDownloaded()
                reloadApp()
            },
            "Disable Bundle Updates" to {
                setUpdatesEnabled(false)
                reloadApp()
            },
            "Enable Bundle Updates" to {
                setUpdatesEnabled(true)
                reloadApp()
            },
            "Reset Loader Config" to {
                resetLoaderConfig()
                reloadApp()
            },
        )

    fun resetLoaderConfig() {
        if (::configFile.isInitialized && configFile.exists()) configFile.delete()
    }

    /**
     * Downloads the latest official release bundle. If [userInitiated] is true, timeouts are
     * disabled and a result dialog is shown.
     */
    fun downloadScript(userInitiated: Boolean = false, showDialog: Boolean = true): Job = scope.launch {
        try {
            updateStable(userInitiated, showDialog)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            log.e("Failed to update bundle", e)
            if (userInitiated) showErrorDialog(e)
        }
    }

    private suspend fun updateStable(userInitiated: Boolean, showDialog: Boolean) {
        val custom = customLoadUrl
        if (custom == null && !config.autoUpdate) {
            log.i("Bundle auto-update is disabled")
            return
        }
        if (custom == null && shippedVersion == null) {
            log.w("Shipped bundle manifest is unavailable; skipping auto-update")
            return
        }

        val bundleUrl = custom?.url ?: DEFAULT_BUNDLE_URL
        val manifestUrl = if (custom == null) DEFAULT_MANIFEST_URL else custom.manifestUrl

        log.i("Checking for bundle updates: $bundleUrl")

        var remoteManifest: String? = null
        var remoteVersion: Version? = null
        var remoteManifestEtag: String? = null

        if (manifestUrl.isNotEmpty()) {
            val result = httpClient.getWithETag(
                url = manifestUrl,
                etag = manifestEtag.takeIf { it.exists() }?.readText(),
                timeoutMillis = timeoutFor(userInitiated),
            )

            when (result) {
                is app.valenced.xposed.ETagFetchResult.Fetched -> {
                    val json = result.bytes.decodeToString()
                    val parsed = parseBundleManifest(json)
                        ?: throw IllegalArgumentException("Downloaded bundle manifest is invalid")
                    require(parsed.format == BUNDLE_MANIFEST_FORMAT) {
                        "Unsupported bundle manifest format: ${parsed.format}"
                    }
                    require(parsed.plugins.isNotEmpty()) { "Downloaded bundle manifest has no plugins" }

                    remoteManifest = json
                    remoteVersion = Version.parse(parsed.version)
                    remoteManifestEtag = result.etag
                }

                app.valenced.xposed.ETagFetchResult.NotModified -> {
                    log.i("Bundle manifest not modified")
                    if (custom == null) return
                }
            }
        }

        if (custom == null && remoteVersion != null) {
            val current = currentVersion()
            if (current != null && remoteVersion <= current) {
                remoteManifestEtag?.let(manifestEtag::writeText) ?: manifestEtag.delete()
                log.i("Bundle is up to date (remote $remoteVersion, current $current)")
                return
            }
        }

        val result = httpClient.getWithETag(
            url = bundleUrl,
            etag = etag.takeIf { it.exists() && bundle.exists() }?.readText(),
            timeoutMillis = timeoutFor(userInitiated),
        )

        when (result) {
            is app.valenced.xposed.ETagFetchResult.Fetched -> {
                if (!isValidBundle(result.bytes)) {
                    throw IllegalArgumentException("Downloaded bundle is not valid Hermes bytecode")
                }

                AtomicFile(bundle).writeBytes(result.bytes)
                result.etag?.let(etag::writeText) ?: etag.delete()

                if (remoteManifest != null) {
                    AtomicFile(manifest).writeBytes(remoteManifest.encodeToByteArray())
                    remoteManifestEtag?.let(manifestEtag::writeText) ?: manifestEtag.delete()
                }

                val version = remoteVersion?.toString() ?: "custom"
                writeMetadata(
                    BundleMetadata(
                        version = version,
                        sha256 = sha256(result.bytes),
                        source = bundleUrl,
                        downloadedAt = System.currentTimeMillis(),
                    ),
                )

                log.i("Bundle updated to $version (${result.bytes.size} bytes)")

                if (showDialog && userInitiated) showSuccessDialog(version)
            }

            app.valenced.xposed.ETagFetchResult.NotModified -> {
                if (remoteManifest != null) {
                    // The bundle bytes are unchanged, but its manifest moved to a new version.
                    AtomicFile(manifest).writeBytes(remoteManifest.encodeToByteArray())
                    remoteManifestEtag?.let(manifestEtag::writeText) ?: manifestEtag.delete()

                    val version = remoteVersion?.toString() ?: "custom"
                    writeMetadata(
                        BundleMetadata(
                            version = version,
                            sha256 = readMetadata()?.sha256 ?: sha256(bundle.readBytes()),
                            source = bundleUrl,
                            downloadedAt = System.currentTimeMillis(),
                        ),
                    )
                    log.i("Bundle manifest updated to $version")
                    if (showDialog && userInitiated) showSuccessDialog(version)
                } else {
                    log.i("Bundle not modified")
                }
            }
        }
    }

    private fun timeoutFor(userInitiated: Boolean): Long? = when {
        userInitiated -> null
        bundle.exists() -> TIMEOUT_CACHED.inWholeMilliseconds
        else -> TIMEOUT.inWholeMilliseconds
    }

    private fun selectedBundle(): File? {
        if (!bundle.exists() || bundle.length() < MIN_BUNDLE_SIZE) return null
        if (!isValidBundle(bundle)) {
            log.w("Cached bundle is invalid; discarding it")
            discardDownloaded()
            return null
        }

        val manifestJson = manifest.takeIf { it.exists() }?.readText() ?: run {
            log.w("Cached bundle has no manifest; discarding it")
            discardDownloaded()
            return null
        }
        val cachedVersion = parseBundleManifest(manifestJson)?.version
            ?.let { runCatching { Version.parse(it) }.getOrNull() }
        if (cachedVersion == null) {
            log.w("Cached bundle manifest is invalid; discarding it")
            discardDownloaded()
            return null
        }
        val shipped = shippedVersion
        if (shipped != null && cachedVersion < shipped) {
            log.i("Cached bundle ($cachedVersion) is older than shipped ($shipped); using shipped")
            discardDownloaded()
            return null
        }

        return bundle
    }

    private fun currentVersion(): Version? {
        val cached = if (selectedBundle() != null) {
            readMetadata()?.version?.let { runCatching { Version.parse(it) }.getOrNull() }
        } else null

        return listOfNotNull(cached, shippedVersion).maxOrNull()
    }

    private fun isValidBundle(file: File): Boolean {
        if (file.length() < MIN_BUNDLE_SIZE) return false
        val header = ByteArray(HERMES_MAGIC.size)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(-1)
        return read == HERMES_MAGIC.size && header.contentEquals(HERMES_MAGIC)
    }

    private fun isValidBundle(bytes: ByteArray): Boolean =
        bytes.size.toLong() >= MIN_BUNDLE_SIZE &&
            bytes.size >= HERMES_MAGIC.size &&
            HERMES_MAGIC.indices.all { bytes[it] == HERMES_MAGIC[it] }

    private fun readMetadata(): BundleMetadata? = runCatching {
        if (metadataFile.exists()) {
            ValencedJson.decodeFromString<BundleMetadata>(metadataFile.readText())
        } else null
    }.getOrNull()

    private fun writeMetadata(metadata: BundleMetadata) = runCatching {
        AtomicFile(metadataFile).writeBytes(ValencedJson.encodeToString(metadata).encodeToByteArray())
    }.onFailure { log.w("Unable to write bundle metadata", it) }

    private fun writeConfig() = runCatching {
        AtomicFile(configFile).writeBytes(ValencedJson.encodeToString(config).encodeToByteArray())
    }.onFailure { log.w("Unable to write loader config", it) }

    private fun setUpdatesEnabled(enabled: Boolean) {
        config = config.copy(autoUpdate = enabled)
        writeConfig()
    }

    private fun discardDownloaded() {
        runCatching { bundle.delete() }
        runCatching { manifest.delete() }
        runCatching { etag.delete() }
        runCatching { manifestEtag.delete() }
        runCatching { metadataFile.delete() }
        runCatching { File(bundle.parentFile, SESSION_BUNDLE).delete() }
        selection = null
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun showSuccessDialog(version: String) = withAppActivity { activity ->
        activity.runOnUiThread {
            AlertDialog.Builder(activity)
                .setTitle("Valenced Update Downloaded")
                .setMessage("Bundle $version is ready. Reload Discord to apply it.")
                .setPositiveButton("Reload") { d, _ -> reloadApp(); d.dismiss() }
                .setNegativeButton("Later") { d, _ -> d.dismiss() }
                .show()
        }
    }

    private fun showErrorDialog(e: Throwable) = withAppActivity { activity ->
        activity.runOnUiThread {
            AlertDialog.Builder(activity)
                .setTitle("Valenced Update Failed")
                .setMessage(
                    """
                    Unable to download the latest Valenced bundle.
                    This is usually caused by a network problem.

                    Error: ${e.message ?: e.stackTraceToString()}
                    """.trimIndent(),
                )
                .setNegativeButton("Dismiss") { d, _ -> d.dismiss() }
                .setPositiveButton("Retry") { d, _ ->
                    downloadScript(userInitiated = true)
                    Toast.makeText(activity, "Retrying in background...", Toast.LENGTH_SHORT).show()
                    d.dismiss()
                }
                .setNeutralButton("Recovery") { d, _ -> showRecoveryAlert(activity); d.dismiss() }
                .show()
        }
    }
}

/**
 * Wires [BundleUpdater] into the lifecycle. The first check starts as soon as Discord's context is ready.
 */
val bundleUpdater by tweak {
    val resources = runCatching { XModuleResources.createInstance(modulePath, null) }.getOrNull()

    val shippedManifest = runCatching {
        resources?.assets?.open(ValencedConstants.BUNDLE_MANIFEST_FILE)?.use { it.readBytes().decodeToString() }
    }.onFailure { log.w("Unable to read the shipped bundle manifest", it) }.getOrNull()

    val shippedTarget = runCatching {
        resources?.assets?.open(ValencedConstants.RELEASE_TARGET_ASSET)?.use { it.readBytes().decodeToString() }
    }.onFailure { log.w("Unable to read the shipped release target", it) }.getOrNull()

    BundleUpdater.init(appInfo.dataDir, shippedManifest)
    ReleaseGuard.init(File(appInfo.dataDir, ValencedConstants.CACHE_DIR), shippedTarget)

    withAppContext {
        // Learn about a newer release in the background; the answer is used on the next start.
        ReleaseGuard.refreshAsync()
        BundleUpdater.startupCheck()
        // Ask the standalone updater app to check whether Discord itself needs to be moved to the
        // version the latest Valenced release targets.
        UpdateTrigger.request(it)
    }
}
