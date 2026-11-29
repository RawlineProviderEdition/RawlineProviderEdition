package app.rawline.mobile.group

import app.rawline.mobile.BuildConfig
import app.rawline.mobile.database.DataStore
import app.rawline.mobile.database.ProxyGroup
import app.rawline.mobile.database.SendHwid
import app.rawline.mobile.database.SubHttpVersion
import app.rawline.mobile.database.SubTlsVersion
import app.rawline.mobile.ktx.appUserAgent

/** RequestIdentity (GroupUpdater.hpp): the user agent, HWID headers and TLS / HTTP versions of a subscription request. */
class RequestIdentity(
    @JvmField val userAgent: String,
    @JvmField val sendHwid: Boolean,
    @JvmField val device: DeviceDetails,
    @JvmField val timeoutSeconds: Int = 10,
    @JvmField val sendHwidInCookie: Boolean = false,
    @JvmField val allowInsecureRequests: Boolean = false,
    @JvmField val tlsVersion: SubTlsVersion = SubTlsVersion.AUTO,
    @JvmField val httpVersion: SubHttpVersion = SubHttpVersion.AUTO,
) {

    /** identityHeaders (GroupUpdater.cpp:59-70). */
    fun headers(): List<Pair<String, String>> {
        if (!sendHwid) return emptyList()
        val headers = ArrayList<Pair<String, String>>(4)
        fun add(name: String, value: String) {
            if (usableHeaderValue(value)) headers.add(name to value)
        }
        add("x-hwid", device.hwid)
        add("x-device-os", device.os)
        add("x-ver-os", device.osVersion)
        add("x-device-model", device.model)
        if (sendHwidInCookie && usableHeaderValue(device.hwid)) {
            // Cookie values cannot contain separators even when valid as a normal HTTP header.
            val encoded = java.net.URLEncoder.encode(device.hwid, "UTF-8").replace("+", "%20")
            add("Cookie", "hwid=$encoded")
        }
        return headers
    }

    companion object {

        private const val MAX_HEADER_VALUE = 1000

        /** usableHeaderValue (GroupUpdater.cpp:40-42). */
        @JvmStatic
        fun usableHeaderValue(value: String): Boolean =
            value.isNotEmpty() && value.length < MAX_HEADER_VALUE && '\n' !in value && '\r' !in value

        /** applyCustomHwidParams (GroupUpdater.cpp:44-57): `hwid=…,os=…,osVersion=…,model=…`, keys case-insensitive. */
        @JvmStatic
        fun applyCustomHwidParams(device: DeviceDetails, params: String): DeviceDetails {
            var result = device
            for (pair in params.split(',')) {
                val trimmed = pair.trim()
                val eqPos = trimmed.indexOf('=')
                if (eqPos <= 0) continue
                val key = trimmed.substring(0, eqPos).trim().lowercase()
                val value = trimmed.substring(eqPos + 1).trim()
                if (!usableHeaderValue(value)) continue
                result = when (key) {
                    "hwid" -> result.copy(hwid = value)
                    "os" -> result.copy(os = value)
                    "osversion" -> result.copy(osVersion = value)
                    "model" -> result.copy(model = value)
                    else -> result
                }
            }
            return result
        }

        const val DEFAULT_USER_AGENT = "Happ/3.0 RWPE-7XLESLA56TXZ44HQ92"

        /** Formats the default Provider Edition User-Agent, appending `-<commitHash>` when present. */
        @JvmStatic
        fun formatDefaultUserAgent(commitHash: String = BuildConfig.BUILD_COMMIT_HASH): String {
            val suffix = commitHash.trim()
            return if (suffix.isNotEmpty()) "$DEFAULT_USER_AGENT-$suffix" else DEFAULT_USER_AGENT
        }

        /** Default User-Agent used for all subscription requests in Provider Edition. */
        @JvmStatic
        fun defaultUserAgent(): String = formatDefaultUserAgent()

        /**
         * Pure builder for the locked default subscription identity (default User-Agent, HWID sending ON,
         * device-derived HWID/OS/OS-version/model, no custom HWID cookie override).
         */
        @JvmStatic
        fun defaultIdentity(
            device: DeviceDetails,
            timeoutSeconds: Int = 10,
            tlsVersion: SubTlsVersion = SubTlsVersion.AUTO,
            httpVersion: SubHttpVersion = SubHttpVersion.AUTO,
            userAgent: String = defaultUserAgent(),
        ): RequestIdentity = RequestIdentity(
            userAgent = userAgent,
            sendHwid = true,
            device = device,
            timeoutSeconds = timeoutSeconds,
            sendHwidInCookie = false,
            allowInsecureRequests = false,
            tlsVersion = tlsVersion,
            httpVersion = httpVersion,
        )

        /**
         * ResolveIdentity: User-Agent, Send HWID, HWID, OS, OS version, Device model, and insecure-TLS flag
         * are locked to their defaults in Provider Edition; timeout, TLS version, and HTTP version still apply.
         */
        @JvmStatic
        fun resolve(group: ProxyGroup?): RequestIdentity {
            val device = DeviceDetails.get()
            var tlsVersion = SubTlsVersion.of(DataStore.subTlsVersion) ?: SubTlsVersion.AUTO
            var httpVersion = SubHttpVersion.of(DataStore.subHttpVersion) ?: SubHttpVersion.AUTO
            val timeoutSeconds = if (group != null) {
                val options = group.subOptions
                options.tlsVersion?.let { tlsVersion = it }
                options.httpVersion?.let { httpVersion = it }
                options.requestTimeoutSeconds.takeIf { it in 5..300 } ?: DataStore.subRequestTimeoutSeconds
            } else {
                DataStore.subRequestTimeoutSeconds
            }
            return defaultIdentity(
                device = device,
                timeoutSeconds = timeoutSeconds,
                tlsVersion = tlsVersion,
                httpVersion = httpVersion,
            )
        }
    }
}
