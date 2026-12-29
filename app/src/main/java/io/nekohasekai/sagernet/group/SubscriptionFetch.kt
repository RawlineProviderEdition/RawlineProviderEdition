package app.rawline.mobile.group

import androidx.core.net.toUri
import app.rawline.mobile.R
import app.rawline.mobile.database.SubHttpVersion
import app.rawline.mobile.database.SubUserInfo
import app.rawline.mobile.ktx.HttpGetOptions
import app.rawline.mobile.ktx.Logs
import app.rawline.mobile.ktx.app
import app.rawline.mobile.ktx.httpGet
import app.rawline.mobile.ktx.readableMessage
import app.rawline.mobile.policy.ManagedSubscriptionPolicy
import app.rawline.mobile.route.IncyAutoroutingFetcher
import java.io.ByteArrayOutputStream

/** GroupUpdater::fetch (GroupUpdater.cpp:448-463), plus the Android `content://` subscription URLs. */
object SubscriptionFetch {

    /** kMaxSubscriptionBytes (GroupUpdater.cpp:24). */
    const val MAX_BYTES = 64L * 1024 * 1024

    /** The body of an HTTP error status is logged up to this size. */
    private const val MAX_LOGGED_BODY = 4096

    /**
     * [error] is null on success; [subInfo] is what the headers and the body's head said ([SubscriptionMetadata]);
     * [routing] is the trimmed `routing` header (GroupUpdater.cpp fetch), "" when absent.
     */
    class Result(
        @JvmField val body: String,
        @JvmField val subInfo: SubUserInfo,
        @JvmField val error: String?,
        @JvmField val routing: String = "",
        /** [ProviderApps.read]: the per-app-proxy fields, "" when the subscription sends none. */
        @JvmField val apps: String = "",
        /** True when HTTP response header `hide-url: 1` (case-insensitive) was received. */
        @JvmField val hideUrl: Boolean = false,
        /** Explicit per-app-proxy parse outcome distinguishing Absent, Valid, and Invalid. */
        @JvmField val appsResult: ProviderApps.ParseResult = ProviderApps.ParseResult.Absent,
        /** Trimmed `autorouting` HTTP response header (e.g. `incy://autorouting/onadd/https://...`), "" when absent. */
        @JvmField val autorouting: String = "",
        /** INCY / Happ pre-tunnel bootstrap DNS resolution config (`server-address-resolve-*` headers). */
        @JvmField val serverAddressResolve: ServerAddressResolve.Config = ServerAddressResolve.Config(),
    )

    fun fetch(url: String, rawName: String, identity: RequestIdentity, managed: Boolean = false): Result {
        // Never log full subscription URLs (tokens/secrets) even on initial fetch before hide-url: 1 is seen.
        val isUrlName = rawName.contains("://")
        val name = when {
            managed -> rawName.takeIf { it.isNotBlank() && !isUrlName } ?: "Managed subscription"
            isUrlName -> withoutUrls(withoutUserInfo(rawName), rawName)
            else -> withoutUserInfo(rawName)
        }
        val encrypted = ProviderLinks.isEncrypted(url)
        Logs.i(">>>>>>>> " + app.getString(R.string.subs_requesting, name))
        val result = try {
            val resolved = ProviderLinks.decodeChecked(url)?.data ?: url
            if (InlineSubscriptions.isLink(resolved)) Result(resolved.trim(), SubUserInfo(), null)
            else if (!encrypted && resolved.startsWith("content://", ignoreCase = true)) readContent(resolved)
            else {
                require(SubscriptionCrypto.isHttpUrl(resolved))
                request(resolved, identity)
            }
        } catch (_: Exception) {
            Result("", SubUserInfo(), app.getString(R.string.provider_crypto_import_error))
        }
        if (result.error != null) {
            if (encrypted || managed || result.hideUrl) {
                // HTTP clients can include the URL in exceptions and providers can echo it in error bodies.
                val safeError = if (encrypted) app.getString(R.string.provider_crypto_fetch_error)
                else ManagedSubscriptionPolicy.sanitizeErrorMessage(result.error, url)
                val logName = if (managed || result.hideUrl) rawName.takeIf { it.isNotBlank() && !isUrlName } ?: "Managed subscription" else name
                Logs.w("<<<<<<<< " + app.getString(R.string.subs_request_error, logName, safeError))
                return Result("", SubUserInfo(), safeError)
            }
            val reason = withoutUrls(result.error, url)
            Logs.w("<<<<<<<< " + app.getString(R.string.subs_request_error, name, reason + "\n" + withoutUrls(result.body, url)))
            return Result("", SubUserInfo(), reason)
        }
        val finishedName = if (managed || result.hideUrl) rawName.takeIf { it.isNotBlank() && !isUrlName } ?: "Managed subscription" else name
        Logs.i("<<<<<<<< " + app.getString(R.string.subs_request_finished, finishedName))
        if (result.subInfo.serverInterval > 0) {
            Logs.i(app.getString(R.string.subs_server_interval, result.subInfo.serverInterval))
        }
        return result
    }

    private val URL = Regex("""[A-Za-z][A-Za-z0-9+.\-]*://[^\s"'<>]+""")

    private val USER_INFO = Regex("""([A-Za-z][A-Za-z0-9+.\-]*://)[^/?#\s]*@""")

    private fun withoutUserInfo(text: String): String = USER_INFO.replace(text, "$1")

    /** withoutUrls (GroupUpdater.cpp): an HTTP error text can embed the request or redirect URL, and with it the subscription token. */
    private fun withoutUrls(text: String, url: String): String {
        fun hostOf(u: String): String = runCatching { u.toUri().host }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "\u2026"
        var redacted = text
        if (url.isNotEmpty()) redacted = redacted.replace(url, hostOf(url))
        return URL.replace(redacted) { hostOf(it.value) }
    }

    internal fun request(
        url: String,
        identity: RequestIdentity,
        execute: (String, RequestIdentity) -> Result = ::requestAs,
    ): Result {
        // Provider Edition locks the subscription User-Agent to RequestIdentity.DEFAULT_USER_AGENT;
        // never downgrade to a spoofed v2rayNG User-Agent on HTML error/decoy pages, which would
        // bypass provider User-Agent matchers and import decoy subscriptions.
        return execute(url, identity)
    }

    private fun requestAs(url: String, identity: RequestIdentity): Result {
        val response = httpGet(
            url,
            HttpGetOptions(
                userAgent = identity.userAgent,
                // turnplus.xyz and the like answer a request without Accept with their web page.
                headers = listOf("Accept" to "*/*") + identity.headers(),
                maxBytes = MAX_BYTES,
                timeoutSeconds = identity.timeoutSeconds,
                allowInsecure = identity.allowInsecureRequests,
                tlsVersion = identity.tlsVersion,
                http2 = identity.httpVersion != SubHttpVersion.HTTP11,
            ),
        )
        if (!response.ok) {
            val body = String(response.data, 0, minOf(response.data.size, MAX_LOGGED_BODY), Charsets.UTF_8)
            return Result(body, SubUserInfo(), response.error)
        }
        val body = try {
            SubscriptionCrypto.decryptResponse(response.finalUrl.ifBlank { url }, String(response.data, Charsets.UTF_8), response.header("Encrypt-Tag"), url)
        } catch (_: Exception) {
            return Result("", SubUserInfo(), app.getString(R.string.provider_crypto_response_error))
        }
        val hideUrl = ManagedSubscriptionPolicy.readHideUrl(response::header)
        val appsResult = ProviderApps.readResult(response::header, body) { listUrl ->
            ProviderApps.download(listUrl, identity)
        }
        val appsJson = (appsResult as? ProviderApps.ParseResult.Valid)?.apps?.toJson().orEmpty()
        val autorouting = IncyAutoroutingFetcher.readAutoroutingHeader(response::header)
        val serverAddressResolve = ServerAddressResolve.read(response::header, body)
        return Result(
            body = body,
            subInfo = SubscriptionMetadata.read(response::header, body),
            error = null,
            routing = response.header(SubscriptionRoute.HEADER).trim(),
            apps = appsJson,
            hideUrl = hideUrl,
            appsResult = appsResult,
            autorouting = autorouting,
            serverAddressResolve = serverAddressResolve,
        )
    }

    private fun readContent(url: String): Result = try {
        val input = app.contentResolver.openInputStream(url.toUri()) ?: error("cannot open $url")
        val out = ByteArrayOutputStream()
        input.use {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_BYTES) error(app.getString(R.string.subs_response_too_large, MAX_BYTES / (1024 * 1024)))
            }
        }
        val body = out.toString(Charsets.UTF_8.name())
        val appsResult = ProviderApps.readResult({ "" }, body)
        val appsJson = (appsResult as? ProviderApps.ParseResult.Valid)?.apps?.toJson().orEmpty()
        Result(
            body = body,
            subInfo = SubscriptionMetadata.read({ "" }, body),
            error = null,
            routing = "",
            apps = appsJson,
            hideUrl = false,
            appsResult = appsResult,
            autorouting = "",
            serverAddressResolve = ServerAddressResolve.read({ "" }, body),
        )
    } catch (e: Exception) {
        Result("", SubUserInfo(), e.readableMessage)
    }
}
