package app.rawline.mobile.update

import android.content.Context
import android.os.Build
import app.rawline.mobile.BuildConfig
import app.rawline.mobile.R
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.USER_AGENT
import app.rawline.mobile.ktx.newHttpClient
import app.rawline.mobile.ktx.readableMessage
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * GitHub releases of RawlineForAndroid (the desktop's CheckUpdate: `allow_beta_update` admits pre-releases). A release
 * built by CI carries verification metadata in its body; legacy JSON assets remain supported.
 */
object UpdateChecker {

    const val REPOSITORY = "RawlineProviderEdition/RawlineProviderEdition"
    const val REPOSITORY_URL = "https://github.com/$REPOSITORY"
    const val RELEASES_PAGE = "$REPOSITORY_URL/releases"
    private const val RELEASES_API = "https://api.github.com/repos/$REPOSITORY/releases?per_page=20"
    private const val MANIFEST = "rawline-update.json"
    private const val MAX_MANIFESTS = 20
    private const val MAX_MANIFEST_BYTES = 256 * 1024

    private fun hasManifest(release: Release) = UpdateReleaseNotes.containsMetadata(release.body) ||
        release.assets.any { it.name == MANIFEST }

    class Asset(val name: String, val size: Long, val url: String)

    class Release(
        val tag: String,
        val htmlUrl: String,
        val body: String,
        val prerelease: Boolean,
        val assets: List<Asset>,
    )

    class ManifestAsset(val name: String, val size: Long, val sha256: String)

    /**
     * The newest eligible release. [apk] and [expected] are set when it can be installed in-app; otherwise
     * [browserReason] says why only the release page is offered.
     */
    class Offer(
        val release: Release,
        val versionName: String,
        val versionCode: Long,
        val abi: String?,
        val apk: Asset?,
        val expected: ManifestAsset?,
        val browserReason: String?,
    ) {
        val installable get() = apk != null && expected != null && browserReason == null
    }

    sealed class Result {
        object UpToDate : Result()
        class Available(val offer: Offer) : Result()
        class Failed(val message: String) : Result()
    }

    // Always verified TLS, unlike net_insecure: the downloaded APK is trusted on this channel's word.
    fun httpClient(timeoutSeconds: Long = 30): OkHttpClient =
        newHttpClient(viaProxy = true, allowInsecure = false, timeoutSeconds = timeoutSeconds)

    fun check(context: Context): Result = try {
        find(context)
    } catch (e: Exception) {
        Logs.w("Update check failed", e)
        Result.Failed(e.readableMessage)
    }

    private fun find(context: Context): Result {
        val client = httpClient()
        val allowBeta = DataStore.allowBetaUpdate
        val installed = Semver.parse(BuildConfig.VERSION_NAME)
        val candidates = fetchReleases(context, client)
            .filter { release -> allowBeta || !release.prerelease }
            .mapNotNull { release -> Semver.ofTag(release.tag)?.let { release to it } }
            .filter { (release, version) -> hasManifest(release) || installed == null || Semver.compare(version, installed) > 0 }
            .sortedWith { a, b -> Semver.compare(b.second, a.second) }
            .map { it.first }
        if (candidates.isEmpty()) return Result.UpToDate

        var best: Pair<Release, JSONObject>? = null
        // A newer release whose manifest is unreadable fails the check instead of reading as "up to date".
        var manifestError: String? = null
        for (release in candidates.filter(::hasManifest).take(MAX_MANIFESTS)) {
            val manifest = try {
                UpdateReleaseNotes.metadata(release.body) ?:
                    fetchManifest(client, release.assets.first { it.name == MANIFEST })
            } catch (e: Exception) {
                Logs.w("Update manifest of ${release.tag}: ${e.readableMessage}")
                if (manifestError == null) manifestError = "${release.tag}: ${e.readableMessage}"
                continue
            }
            if (manifest.optString("packageName") != context.packageName) continue
            val code = manifest.optLong("versionCode")
            if (code <= BuildConfig.VERSION_CODE || manifest.optInt("minSdk", 1) > Build.VERSION.SDK_INT) continue
            if (best == null || code > best.second.optLong("versionCode")) best = release to manifest
        }
        best?.let { (release, manifest) -> return Result.Available(offerOf(context, release, manifest)) }
        manifestError?.let { return Result.Failed(it) }

        // Releases without a manifest predate the in-app updater: open them in the browser.
        val legacy = candidates.firstOrNull { !hasManifest(it) } ?: return Result.UpToDate
        return Result.Available(
            Offer(
                legacy,
                legacy.tag.removePrefix(Semver.PROVIDER_TAG_PREFIX).removePrefix(Semver.TAG_PREFIX),
                0,
                null,
                null,
                null,
                context.getString(R.string.update_reason_no_manifest),
            )
        )
    }

    private fun offerOf(context: Context, release: Release, manifest: JSONObject): Offer {
        val versionName = manifest.optString("versionName").ifEmpty {
            release.tag.removePrefix(Semver.PROVIDER_TAG_PREFIX).removePrefix(Semver.TAG_PREFIX)
        }
        val versionCode = manifest.getLong("versionCode")
        val assets = manifest.optJSONObject("assets") ?: JSONObject()
        fun browserOnly(abi: String?, reason: String) = Offer(release, versionName, versionCode, abi, null, null, reason)
        if (manifest.optInt("schema") != 1) {
            return browserOnly(null, context.getString(R.string.update_reason_no_manifest))
        }
        // Never switch ABI silently: the installed split decides, the device list is only a fallback.
        val installedAbi = installedAbi(context)
        val abi = if (installedAbi != null) installedAbi.takeIf { assets.has(it) }
        else Build.SUPPORTED_ABIS.firstOrNull { assets.has(it) }
        if (abi == null) {
            val wanted = installedAbi ?: Build.SUPPORTED_ABIS.joinToString()
            return browserOnly(installedAbi, context.getString(R.string.update_reason_no_abi, wanted))
        }
        val entry = assets.getJSONObject(abi)
        val expected = ManifestAsset(entry.getString("name"), entry.getLong("size"), entry.getString("sha256").lowercase())
        val apk = release.assets.firstOrNull { it.name == expected.name && it.size == expected.size }
            ?: return browserOnly(abi, context.getString(R.string.update_reason_no_abi, abi))
        return Offer(release, versionName, versionCode, abi, apk, expected, null)
    }

    /** The ABI of the installed split: the extracted native library directory (useLegacyPackaging) names it. */
    fun installedAbi(context: Context): String? {
        return when (File(context.applicationInfo.nativeLibraryDir ?: return null).name) {
            "arm64" -> "arm64-v8a"
            "arm" -> "armeabi-v7a"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            else -> null
        }
    }

    @Volatile
    private var inFlightDirectCall: okhttp3.Call? = null

    /** Cancels an in-flight direct (non-proxied) release check so a newly connected VPN can retry immediately. */
    fun cancelDirectCheck() {
        inFlightDirectCall?.cancel()
    }

    private fun fetchReleases(context: Context, client: OkHttpClient): List<Release> {
        val cache = File(context.cacheDir, "update/releases.json")
        val cached = runCatching { JSONObject(cache.readText()) }.getOrNull()
            ?.takeIf { it.optString("repository") == REPOSITORY }
        val request = Request.Builder().url(RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .apply { cached?.optString("etag")?.takeIf { it.isNotEmpty() }?.let { header("If-None-Match", it) } }
            .build()
        val call = client.newCall(request)
        val isDirect = !DataStore.serviceState.connected
        if (isDirect) inFlightDirectCall = call
        val body = try {
            call.execute().use { response ->
                when {
                    response.code == 304 && cached != null -> cached.getString("body")
                    response.isSuccessful -> response.body?.string().orEmpty().also { body ->
                        response.header("ETag")?.let { etag -> saveCache(cache, etag, body) }
                    }
                    else -> {
                        val message = runCatching { JSONObject(response.body?.string().orEmpty()).optString("message") }
                            .getOrNull().orEmpty()
                        throw IOException("GitHub: HTTP ${response.code} $message".trim())
                    }
                }
            }
        } finally {
            if (isDirect && inFlightDirectCall === call) inFlightDirectCall = null
        }
        return parseReleases(JSONArray(body))
    }

    private fun saveCache(cache: File, etag: String, body: String) {
        runCatching {
            cache.parentFile?.mkdirs()
            val temp = File(cache.path + ".tmp")
            temp.writeText(JSONObject().put("repository", REPOSITORY).put("etag", etag).put("body", body).toString())
            if (!temp.renameTo(cache)) temp.delete()
        }
    }

    private fun parseReleases(array: JSONArray): List<Release> {
        val releases = ArrayList<Release>()
        for (i in 0 until array.length()) {
            val json = array.optJSONObject(i) ?: continue
            if (json.optBoolean("draft")) continue
            val assetsJson = json.optJSONArray("assets") ?: JSONArray()
            val assets = (0 until assetsJson.length()).mapNotNull { j ->
                val asset = assetsJson.optJSONObject(j) ?: return@mapNotNull null
                Asset(asset.optString("name"), asset.optLong("size"), asset.optString("browser_download_url"))
            }
            releases += Release(
                json.optString("tag_name"),
                json.optString("html_url").ifEmpty { RELEASES_PAGE },
                json.optString("body"),
                json.optBoolean("prerelease"),
                assets,
            )
        }
        return releases
    }

    private fun fetchManifest(client: OkHttpClient, asset: Asset): JSONObject {
        val request = Request.Builder().url(asset.url).header("User-Agent", USER_AGENT).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val stream = response.body?.byteStream() ?: throw IOException("empty response")
            return JSONObject(String(readLimited(stream, MAX_MANIFEST_BYTES)))
        }
    }

    private fun readLimited(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.write(buffer, 0, n)
            if (out.size() > max) throw IOException("manifest larger than $max bytes")
        }
        return out.toByteArray()
    }
}
