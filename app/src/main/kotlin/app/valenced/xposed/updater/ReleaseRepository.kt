package app.valenced.xposed.updater

import app.valenced.core.ValencedJson
import app.valenced.logger
import app.valenced.xposed.ETagFetchResult
import app.valenced.xposed.getWithETag
import app.valenced.xposed.httpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.zip.ZipInputStream

@Serializable
data class ReleaseTarget(
    /** Valenced release tag/version, for example `1.3.0`. */
    val version: String,
    /** Discord version the release pins, for example `352.6 - Alpha`. */
    val targetName: String,
    /** Discord version code the release pins, for example `352206`. */
    val targetCode: Int,
    val fetchedAt: Long,
)

@Serializable
private data class BundleManifestVersion(val version: String)

/**
 * Reads the latest Valenced release and the Discord version its patch bundle is pinned to.
 *
 * The release's `manifest.json` is the authoritative Valenced version. The pinned Discord version
 * comes from the patch source at that tag, with the release's `valenced.reseam` as a fallback.
 */
object ReleaseRepository {
    private val log = logger("releaseRepository")

    private const val REPO = "Valenced/valenced"
    private const val MANIFEST_URL = "https://github.com/$REPO/releases/latest/download/manifest.json"
    private const val RESEAM_URL = "https://github.com/$REPO/releases/latest/download/valenced.reseam"
    private const val SOURCE_URL =
        "https://raw.githubusercontent.com/$REPO/%s/android/patches/apps/discord/patch/src/main/kotlin/app/valenced/patches/discord/Discord.kt"

    private const val MANIFEST_FILE = "release-manifest.json"
    private const val MANIFEST_ETAG_FILE = "release-manifest.etag"
    internal const val TARGET_FILE = "release-target.json"

    suspend fun fetch(cacheDir: File, allowStale: Boolean = true): ReleaseTarget? = withContext(Dispatchers.IO) {
        cacheDir.mkdirs()
        val manifestFile = File(cacheDir, MANIFEST_FILE)
        val etagFile = File(cacheDir, MANIFEST_ETAG_FILE)
        val targetFile = File(cacheDir, TARGET_FILE)

        val cached = readTarget(targetFile)
        val manifest = try {
            when (val result = httpClient.getWithETag(
                url = MANIFEST_URL,
                etag = etagFile.takeIf { it.exists() && manifestFile.exists() }?.readText(),
                timeoutMillis = 15_000,
            )) {
                is ETagFetchResult.Fetched -> {
                    val text = result.bytes.decodeToString()
                    manifestFile.writeText(text)
                    result.etag?.let(etagFile::writeText) ?: etagFile.delete()
                    text
                }

                ETagFetchResult.NotModified -> manifestFile.takeIf { it.exists() }?.readText()
            }
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            log.w("Unable to check the latest Valenced release", e)
            if (allowStale) manifestFile.takeIf { it.exists() }?.readText() else null
        } ?: return@withContext cached

        val version = runCatching {
            ValencedJson.decodeFromString<BundleManifestVersion>(manifest).version.takeIf { it.isNotBlank() }
        }.onFailure { log.w("Unable to parse the latest Valenced manifest", it) }.getOrNull()
            ?: return@withContext cached

        if (cached?.version == version) return@withContext cached

        val targetName = fetchTargetName(version)
        if (targetName == null) {
            log.w("Unable to determine the Discord version for Valenced $version")
            return@withContext cached
        }

        val parsed = DiscordVersion.fromVersionName(targetName)
        if (parsed == null) {
            log.w("Unrecognized Discord version for Valenced $version: $targetName")
            return@withContext cached
        }

        ReleaseTarget(
            version = version,
            targetName = targetName,
            targetCode = parsed.toVersionCode(),
            fetchedAt = System.currentTimeMillis(),
        ).also { writeTarget(targetFile, it) }
    }

    internal fun readTarget(file: File): ReleaseTarget? = runCatching {
        if (file.exists()) ValencedJson.decodeFromString<ReleaseTarget>(file.readText()) else null
    }.getOrNull()

    fun parseTarget(json: String): ReleaseTarget? = runCatching {
        ValencedJson.decodeFromString<ReleaseTarget>(json)
    }.onFailure { log.w("Unable to parse a Valenced release target", it) }.getOrNull()

    internal fun writeTarget(file: File, target: ReleaseTarget) = runCatching {
        file.writeText(ValencedJson.encodeToString(target))
    }.onFailure { log.w("Unable to cache the Valenced release target", it) }

    private suspend fun fetchTargetName(version: String): String? {
        // The patch source is tiny and names the exact Discord build.
        val sourceUrl = SOURCE_URL.format(version)
        runCatching {
            val response = httpClient.get(sourceUrl) {
                timeout { requestTimeoutMillis = 15_000 }
            }
            if (response.status == HttpStatusCode.OK) {
                parseTargetFromSource(response.bodyAsText())?.let { return it }
            }
        }.onFailure { log.w("Unable to read $sourceUrl", it) }

        // The release's Reseam bundle is authoritative if the source layout changed.
        return runCatching {
            val response = httpClient.get(RESEAM_URL) {
                timeout { requestTimeoutMillis = 120_000 }
            }
            if (response.status != HttpStatusCode.OK) return@runCatching null
            extractManifestToml(response.body<ByteArray>())?.let(::parseTargetFromReseam)
        }.onFailure { log.w("Unable to read $RESEAM_URL", it) }.getOrNull()
    }

    internal fun parseTargetFromSource(source: String): String? =
        Regex("\"com\\.discord\"\\s*\\(\\s*\"([^\"]+)\"")
            .find(source)?.groupValues?.get(1)

    internal fun parseTargetFromReseam(toml: String): String? {
        var inDiscord = false
        for (raw in toml.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("package = ")) {
                inDiscord = line == "package = \"com.discord\""
            } else if (inDiscord && line.startsWith("versions = [")) {
                return Regex("\"([^\"]+)\"").find(line)?.groupValues?.get(1)
            }
        }
        return null
    }

    private fun extractManifestToml(bytes: ByteArray): String? {
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "manifest.toml") return zip.readBytes().decodeToString()
                zip.closeEntry()
            }
        }
        return null
    }
}
